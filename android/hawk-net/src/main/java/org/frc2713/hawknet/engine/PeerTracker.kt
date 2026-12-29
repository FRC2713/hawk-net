package org.frc2713.hawknet.engine

import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.protocol.HawkNetProtocol
import java.util.concurrent.ConcurrentHashMap

/**
 * Mutable per-Peer state shared between the BLE scan callback thread, Sync Session callbacks and
 * the scheduler coroutine. Every field is volatile for visibility; compound read-modify-write
 * updates synchronize on the instance.
 */
internal class TrackedPeer(
    val peerIdHex: String,
    @Volatile var address: String,
    @Volatile var rssi: Int,
    @Volatile var digestHex: String,
    @Volatile var lastSeenMs: Long,
    @Volatile var lastSyncAttemptMs: Long = 0L,
    @Volatile var lastSyncedRemoteDigestHex: String? = null,
    @Volatile var isSyncing: Boolean = false,
    @Volatile var remoteSubscribedChannelIds: Set<String> = emptySet(),
    @Volatile var linkHealth: PeerLinkHealth = PeerLinkHealth(),
    @Volatile var relayWillingness: RelayWillingness = RelayWillingness.NORMAL,
    @Volatile var isGattOnly: Boolean = false,
    @Volatile var mismatchSinceMs: Long? = null,
    @Volatile var lastDigestResetMs: Long = 0L,
) {
    @Volatile
    private var cachedWeInitiate: Boolean? = null

    // Keep this separate from retry backoff, which resets on digest changes.
    @Volatile var lastCompletedMs: Long? = null

    /** Cached result of `HawkNetProtocol.shouldInitiate(localPeerIdHex, peerIdHex)`; both IDs are immutable. */
    fun weInitiate(localPeerIdHex: String, localGattOnly: Boolean = false): Boolean {
        if (localGattOnly != isGattOnly) return localGattOnly && peerIdHex != localPeerIdHex
        cachedWeInitiate?.let { return it }
        return HawkNetProtocol.shouldInitiate(localPeerIdHex, peerIdHex).also { cachedWeInitiate = it }
    }
}

/** What changed when an advertisement was folded into [PeerTracker]. */
internal data class PeerAdvertisementUpdate(
    val peer: TrackedPeer,
    val isNew: Boolean,
    val digestChanged: Boolean,
    /** Anything beyond an RSSI / last-seen refresh changed, so the Peer list should publish now. */
    val structuralChange: Boolean,
    /** The Peer's State Digest differs from ours, so there is Mesh activity to react to. */
    val isMismatched: Boolean,
    /** Whether this advertisement is eligible to wake Trickle to ACTIVE mode (rate-limited for flapping peers). */
    val shouldWakeTrickle: Boolean = (isNew || digestChanged) && isMismatched,
)

/**
 * Nearby Peers seen over BLE advertisements: their latest State Digest, link health and Sync
 * Session bookkeeping, plus which Channels each one subscribes to (learned from Manifests).
 * Holds no coroutines or flows; [MeshEngine] decides when to publish.
 */
internal class PeerTracker(
    private val localPeerIdHex: String,
    private val maxPeers: Int = DEFAULT_MAX_PEERS,
    private val digestResetCooldownMs: Long = DEFAULT_DIGEST_RESET_COOLDOWN_MS,
    private val localGattOnly: Boolean = false,
) {
    private val peers = ConcurrentHashMap<String, TrackedPeer>()
    private val capacityLock = Any()
    // Access-ordered LRU mirror of [peers], guarded by [capacityLock], for O(1) eviction above [maxPeers].
    private val lruOrder = LinkedHashMap<String, TrackedPeer>(maxPeers + 16, 0.75f, true)

    // Subscriptions arrive in Manifests keyed by connection address, possibly before an advertisement names the Peer.
    private val remoteSubscribedByAddress = ConcurrentHashMap<String, Set<String>>()

    operator fun get(peerIdHex: String): TrackedPeer? = peers[peerIdHex]

    // A new neighbour after initial discovery can be a short-lived bridge. Use only
    // locally observed advertisements, never positions or simulator roles.
    private var firstContactMs: Long? = null
    @Volatile private var rankedUntilMs = 0L

    fun focusMode(mode: FocusMode, nowMs: Long): FocusMode = when {
        mode != FocusMode.ADAPTIVE -> mode
        nowMs < rankedUntilMs -> FocusMode.RANKED
        else -> FocusMode.STRICT
    }

    fun snapshot(): List<TrackedPeer> = peers.values.toList()

    fun anchorResolver(routing: RoutingOptions): ((String) -> String)? = when {
        routing.sharedAnchors -> ::anchorOwner
        routing.anchors -> { _ -> localPeerIdHex }
        else -> null
    }

    /**
     * Elect only directly observed subscribers. Never re-elect a neighbour's advertised
     * group tag: doing so would propagate it beyond one hop and outlive its owner.
     */
    fun anchorOwner(channelId: String): String {
        var owner = localPeerIdHex
        for (peer in peers.values) {
            if (peer.peerIdHex < owner && channelId in peer.remoteSubscribedChannelIds) owner = peer.peerIdHex
        }
        return owner
    }

    fun activeAddresses(): Set<String> = peers.values.mapTo(HashSet()) { it.address }

    fun clear() {
        synchronized(capacityLock) {
            firstContactMs = null
            rankedUntilMs = 0L
            peers.clear()
            lruOrder.clear()
        }
        remoteSubscribedByAddress.clear()
    }

    fun onAdvertisement(
        peerIdHex: String,
        address: String,
        rssi: Int,
        digestHex: String,
        willingness: RelayWillingness,
        localDigestHex: String,
        nowMs: Long,
        gattOnly: Boolean = false,
    ): PeerAdvertisementUpdate {
        val mismatched = localDigestHex.isNotEmpty() && digestHex != localDigestHex
        val existing = peers[peerIdHex] ?: run {
            val created = TrackedPeer(
                peerIdHex = peerIdHex,
                address = address,
                rssi = rssi,
                digestHex = digestHex,
                lastSeenMs = nowMs,
                remoteSubscribedChannelIds = remoteSubscribedByAddress[address].orEmpty(),
                relayWillingness = willingness,
                isGattOnly = gattOnly,
                mismatchSinceMs = if (mismatched) nowMs else null,
            )
            val insertedOrExisting = synchronized(capacityLock) {
                val already = peers[peerIdHex]
                if (already != null) {
                    already
                } else {
                    if (peers.size >= maxPeers) {
                        var victim: TrackedPeer? = null
                        val iter = lruOrder.entries.iterator()
                        while (iter.hasNext()) {
                            val candidate = iter.next().value
                            if (!candidate.isSyncing) {
                                victim = candidate
                                iter.remove()
                                break
                            }
                        }
                        if (victim != null) {
                            peers.remove(victim.peerIdHex, victim)
                        } else {
                            return PeerAdvertisementUpdate(
                                peer = created,
                                isNew = false,
                                digestChanged = false,
                                structuralChange = false,
                                isMismatched = false,
                                shouldWakeTrickle = false,
                            )
                        }
                    }
                    val start = firstContactMs
                    if (start == null) firstContactMs = nowMs
                    else if (nowMs - start >= 25_000L) rankedUntilMs = nowMs + 300_000L
                    lruOrder[peerIdHex] = created
                    peers.putIfAbsent(peerIdHex, created)
                }
            }
            insertedOrExisting ?: return PeerAdvertisementUpdate(
                peer = created,
                isNew = true,
                digestChanged = false,
                structuralChange = true,
                isMismatched = mismatched,
                shouldWakeTrickle = mismatched,
            )
        }

        // Touch in access order so eviction picks the least recently advertised Peer (same order as lastSeenMs).
        synchronized(capacityLock) { lruOrder[peerIdHex] }

        synchronized(existing) {
            val digestChanged = existing.digestHex != digestHex
            val addressChanged = !existing.isSyncing && existing.address != address
            val structuralChange = digestChanged ||
                addressChanged ||
                existing.relayWillingness != willingness || existing.isGattOnly != gattOnly
            existing.isGattOnly = gattOnly
            if (!existing.isSyncing) {
                existing.address = address
            }
            existing.rssi = rssi
            existing.digestHex = digestHex
            existing.lastSeenMs = nowMs
            existing.relayWillingness = willingness
            if (localDigestHex.isNotEmpty() && digestHex == localDigestHex) {
                existing.mismatchSinceMs = null
            } else if (digestChanged && existing.mismatchSinceMs == null) {
                existing.mismatchSinceMs = nowMs
            }
            val canResetDigest = digestChanged && (
                existing.lastDigestResetMs == 0L ||
                    (nowMs - existing.lastDigestResetMs) >= digestResetCooldownMs
                )
            if (canResetDigest) {
                existing.lastDigestResetMs = nowMs
                existing.lastSyncAttemptMs = 0L
            }
            return PeerAdvertisementUpdate(
                peer = existing,
                isNew = false,
                digestChanged = digestChanged,
                structuralChange = structuralChange,
                isMismatched = mismatched,
                shouldWakeTrickle = canResetDigest && mismatched,
            )
        }
    }

    /** Drops Peers not seen since [staleCutoffMs] (never mid-sync). Returns `true` if any were removed. */
    fun pruneStale(staleCutoffMs: Long): Boolean {
        val removed = synchronized(capacityLock) {
            val didRemove = peers.entries.removeIf { it.value.lastSeenMs < staleCutoffMs && !it.value.isSyncing }
            if (didRemove) {
                lruOrder.entries.removeIf { !peers.containsKey(it.key) }
            }
            didRemove
        }
        if (removed) {
            val activeAddresses = peers.values.mapTo(HashSet()) { it.address }
            remoteSubscribedByAddress.keys.removeIf { it !in activeAddresses }
        }
        return removed
    }

    /**
     * After our own State Digest changed: Peers that now differ get a fresh mismatch timestamp,
     * halved backoff and a cleared "already synced this digest" marker so they become eligible again.
     */
    fun onLocalDigestChanged(localDigestHex: String, nowMs: Long) {
        peers.values.forEach { peer ->
            synchronized(peer) {
                if (peer.digestHex != localDigestHex) {
                    if (peer.mismatchSinceMs == null) peer.mismatchSinceMs = nowMs
                    if (!peer.isSyncing) {
                        val updatedHealth = peer.linkHealth.halveBackoff()
                        peer.linkHealth = updatedHealth
                        if (updatedHealth.consecutiveFailures == 0) peer.lastSyncAttemptMs = 0L
                        peer.lastSyncedRemoteDigestHex = null
                    }
                } else {
                    peer.mismatchSinceMs = null
                }
            }
        }
    }

    /** New Records landed locally: idle, healthy Peers are worth re-syncing even if their digest is unchanged. */
    fun onLocalRecordsReceived() {
        peers.values.forEach { peer ->
            synchronized(peer) {
                if (!peer.isSyncing) {
                    if (peer.linkHealth.consecutiveFailures == 0) peer.lastSyncAttemptMs = 0L
                    peer.lastSyncedRemoteDigestHex = null
                }
            }
        }
    }

    fun recordRemoteSubscriptions(peerIdHex: String?, remoteAddress: String, subscribedChannelIds: Set<String>) {
        if (remoteSubscribedByAddress.size >= maxPeers * 2 && !remoteSubscribedByAddress.containsKey(remoteAddress)) {
            val active = activeAddresses()
            remoteSubscribedByAddress.keys.removeIf { it !in active }
        }
        if (remoteSubscribedByAddress.size < maxPeers * 2 || remoteSubscribedByAddress.containsKey(remoteAddress)) {
            remoteSubscribedByAddress[remoteAddress] = subscribedChannelIds
        }
        val peer = if (peerIdHex != null) peers[peerIdHex] else peers.values.firstOrNull { it.address == remoteAddress }
        peer?.remoteSubscribedChannelIds = subscribedChannelIds
    }

    /**
     * Peers this node should open a Sync Session with now: digest differs from ours and from the last
     * one we synced, we are the deterministic initiator, the retry backoff has elapsed, and (for
     * low-willingness nodes) a healthy Backbone / Preferred relay nearby hasn't been given first claim.
     */
    fun syncCandidates(
        localDigestHex: String,
        localSubscribedChannelIds: Set<String>,
        localWillingness: RelayWillingness,
        config: MeshEngineConfig,
        nowMs: Long,
    ): List<SyncCandidate> {
        val allPeers = snapshot()
        allPeers.forEach { peer ->
            if (peer.digestHex == localDigestHex) {
                peer.mismatchSinceMs = null
            } else if (peer.digestHex != peer.lastSyncedRemoteDigestHex && peer.mismatchSinceMs == null) {
                peer.mismatchSinceMs = nowMs
            }
        }
        val localIsNonBackbone = localWillingness.isLow()
        val hasHealthyBackboneOrPreferredNearby = allPeers.any { peer ->
            !peer.relayWillingness.isLow() && peer.linkHealth.consecutiveFailures == 0
        }
        return allPeers
            .filter { peer ->
                val cooldownMs = LinkQualityCandidateScorer.retryCooldownMs(
                    consecutiveFailures = peer.linkHealth.consecutiveFailures,
                    baseCooldownMs = config.syncRetryCooldownMs,
                    maxBackoffMs = config.maxSyncRetryBackoffMs,
                )
                val pastCooldown = peer.lastSyncAttemptMs == 0L || (nowMs - peer.lastSyncAttemptMs) >= cooldownMs
                val sharesSubscribed = peer.remoteSubscribedChannelIds.any { it in localSubscribedChannelIds }
                val lastCompleted = peer.lastCompletedMs
                val batching = config.routing.coalesceSync && !sharesSubscribed &&
                    lastCompleted != null && nowMs - lastCompleted < 30_000L
                val mismatchElapsedMs = (nowMs - (peer.mismatchSinceMs ?: nowMs)).coerceAtLeast(0L)
                val deferredByBackbone = localIsNonBackbone &&
                    hasHealthyBackboneOrPreferredNearby &&
                    !sharesSubscribed &&
                    peer.relayWillingness.isLow() &&
                    mismatchElapsedMs < config.backboneDeferralWindowMs
                peer.digestHex != localDigestHex &&
                    peer.digestHex != peer.lastSyncedRemoteDigestHex &&
                    peer.weInitiate(localPeerIdHex, localGattOnly) &&
                    pastCooldown &&
                    !batching &&
                    !deferredByBackbone
            }
            .map { peer ->
                SyncCandidate(
                    peerIdHex = peer.peerIdHex,
                    rssi = peer.rssi,
                    sharesSubscribedChannel = peer.remoteSubscribedChannelIds.any { it in localSubscribedChannelIds },
                    preferFirstContact = config.routing.focus == FocusMode.ADAPTIVE &&
                        nowMs < rankedUntilMs && peer.lastCompletedMs == null,
                    lastSyncAttemptMs = peer.lastSyncAttemptMs,
                    linkHealth = peer.linkHealth,
                    relayWillingness = peer.relayWillingness,
                )
            }
    }

    fun toPeerList(localDigestHex: String): List<HawkNetPeer> = peers.values
        .sortedBy { it.peerIdHex }
        .map { p ->
            HawkNetPeer(
                peerIdHex = p.peerIdHex,
                address = p.address,
                rssi = p.rssi,
                digestHex = p.digestHex,
                isInSync = p.digestHex == localDigestHex,
                isSyncing = p.isSyncing,
                weInitiate = p.weInitiate(localPeerIdHex, localGattOnly),
                lastSeenMs = p.lastSeenMs,
                relayWillingness = p.relayWillingness,
            )
        }

    private fun RelayWillingness.isLow(): Boolean =
        this == RelayWillingness.MINIMAL || this == RelayWillingness.NORMAL

    companion object {
        const val DEFAULT_MAX_PEERS = 256
        const val DEFAULT_DIGEST_RESET_COOLDOWN_MS = 10_000L
    }
}
