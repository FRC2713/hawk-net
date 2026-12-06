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
    @Volatile var mismatchSinceMs: Long? = null,
    /** The Peer's Beacon has the GATT-only flag: it initiates toward us, never the other way round. */
    @Volatile var isGattOnly: Boolean = false,
)

/** What changed when an advertisement was folded into [PeerTracker]. */
internal data class PeerAdvertisementUpdate(
    val peer: TrackedPeer,
    val isNew: Boolean,
    val digestChanged: Boolean,
    /** Anything beyond an RSSI / last-seen refresh changed, so the Peer list should publish now. */
    val structuralChange: Boolean,
    /** The Peer's State Digest differs from ours, so there is Mesh activity to react to. */
    val isMismatched: Boolean,
)

/**
 * Nearby Peers seen over BLE advertisements: their latest State Digest, link health and Sync
 * Session bookkeeping, plus which Channels each one subscribes to (learned from Manifests).
 * Holds no coroutines or flows; [MeshEngine] decides when to publish.
 */
internal class PeerTracker(
    private val localPeerIdHex: String,
    /** Whether this Peer advertises its Beacon only over GATT (see [HawkNetProtocol.shouldInitiate]). */
    private val localGattOnly: Boolean = false,
) {
    private val peers = ConcurrentHashMap<String, TrackedPeer>()

    // Subscriptions arrive in Manifests keyed by connection address, possibly before an advertisement names the Peer.
    private val remoteSubscribedByAddress = ConcurrentHashMap<String, Set<String>>()

    operator fun get(peerIdHex: String): TrackedPeer? = peers[peerIdHex]

    fun snapshot(): List<TrackedPeer> = peers.values.toList()

    fun clear() {
        peers.clear()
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
                mismatchSinceMs = if (mismatched) nowMs else null,
                isGattOnly = gattOnly,
            )
            val raced = peers.putIfAbsent(peerIdHex, created)
                ?: return PeerAdvertisementUpdate(
                    peer = created,
                    isNew = true,
                    digestChanged = false,
                    structuralChange = true,
                    isMismatched = mismatched,
                )
            raced
        }

        synchronized(existing) {
            val digestChanged = existing.digestHex != digestHex
            val structuralChange = digestChanged ||
                existing.address != address ||
                existing.relayWillingness != willingness ||
                existing.isGattOnly != gattOnly
            existing.address = address
            existing.isGattOnly = gattOnly
            existing.rssi = rssi
            existing.digestHex = digestHex
            existing.lastSeenMs = nowMs
            existing.relayWillingness = willingness
            if (localDigestHex.isNotEmpty() && digestHex == localDigestHex) {
                existing.mismatchSinceMs = null
            } else if (digestChanged && existing.mismatchSinceMs == null) {
                existing.mismatchSinceMs = nowMs
            }
            if (digestChanged) {
                existing.lastSyncAttemptMs = 0L
                existing.linkHealth = existing.linkHealth.resetBackoff()
            }
            return PeerAdvertisementUpdate(
                peer = existing,
                isNew = false,
                digestChanged = digestChanged,
                structuralChange = structuralChange,
                isMismatched = mismatched,
            )
        }
    }

    /** Drops Peers not seen since [staleCutoffMs] (never mid-sync). Returns `true` if any were removed. */
    fun pruneStale(staleCutoffMs: Long): Boolean {
        val removed = peers.entries.removeIf { it.value.lastSeenMs < staleCutoffMs && !it.value.isSyncing }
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
        remoteSubscribedByAddress[remoteAddress] = subscribedChannelIds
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
                val mismatchElapsedMs = (nowMs - (peer.mismatchSinceMs ?: nowMs)).coerceAtLeast(0L)
                val deferredByBackbone = localIsNonBackbone &&
                    hasHealthyBackboneOrPreferredNearby &&
                    !sharesSubscribed &&
                    peer.relayWillingness.isLow() &&
                    mismatchElapsedMs < config.backboneDeferralWindowMs
                peer.digestHex != localDigestHex &&
                    peer.digestHex != peer.lastSyncedRemoteDigestHex &&
                    weInitiate(peer) &&
                    pastCooldown &&
                    !deferredByBackbone
            }
            .map { peer ->
                SyncCandidate(
                    peerIdHex = peer.peerIdHex,
                    rssi = peer.rssi,
                    sharesSubscribedChannel = peer.remoteSubscribedChannelIds.any { it in localSubscribedChannelIds },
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
                weInitiate = weInitiate(p),
                lastSeenMs = p.lastSeenMs,
                relayWillingness = p.relayWillingness,
            )
        }

    private fun weInitiate(peer: TrackedPeer): Boolean =
        HawkNetProtocol.shouldInitiate(localPeerIdHex, peer.peerIdHex, localGattOnly, peer.isGattOnly)

    private fun RelayWillingness.isLow(): Boolean =
        this == RelayWillingness.MINIMAL || this == RelayWillingness.NORMAL
}
