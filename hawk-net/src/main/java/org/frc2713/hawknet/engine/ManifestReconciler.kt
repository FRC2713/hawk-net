package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.ChannelBucketRequest
import org.frc2713.hawknet.protocol.ChannelBucketUuids
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetProtocol

internal data class LocalManifestSnapshot(
    val manifest: List<ChannelManifest>,
    val uuidsByChannel: Map<String, List<String>>,
) {
    fun uuidsForBucketRequests(requests: List<ChannelBucketRequest>): List<ChannelBucketUuids> {
        return requests.map { req ->
            val channelUuids = uuidsByChannel[req.channelIdHex].orEmpty()
            val matching = if (req.bucketBitmask == HawkNetProtocol.ALL_BUCKETS_MASK) {
                channelUuids
            } else {
                channelUuids.filter { uuid ->
                    val bucket = HawkNetProtocol.bucketForUuid(uuid)
                    ((req.bucketBitmask ushr bucket) and 1) != 0
                }
            }
            ChannelBucketUuids(
                channelIdHex = req.channelIdHex,
                uuids = matching,
            )
        }
    }
}

internal object ManifestReconciler {

    fun isForeignExpired(
        createdAtMs: Long,
        receivedAtMs: Long,
        ttlSec: Int,
        nowMs: Long,
        config: RelayBufferConfig,
    ): Boolean {
        val effectiveTtlSec = minOf(ttlSec, config.foreignTtlSec)
        if (effectiveTtlSec <= 0) return true
        val effectiveTtlMs = effectiveTtlSec.toLong() * 1_000L
        val maxHoldMs = config.foreignTtlSec.toLong() * 1_000L
        return (nowMs - createdAtMs) >= effectiveTtlMs || (nowMs - receivedAtMs) >= maxHoldMs
    }

    fun isForwardable(
        envelope: StoredEnvelope,
        nowMs: Long,
        config: RelayBufferConfig,
    ): Boolean {
        val effectiveMaxHops = minOf(envelope.maxHops, config.maxHops)
        if (envelope.hopCount >= effectiveMaxHops) return false
        if (envelope.isRelayBuffer && isForeignExpired(
                createdAtMs = envelope.createdAtMs,
                receivedAtMs = envelope.receivedAtMs,
                ttlSec = envelope.ttlSec,
                nowMs = nowMs,
                config = config,
            )
        ) {
            return false
        }
        return true
    }

    /**
     * Builds per-Channel Manifests tagged with Subscribed vs. Relaying status and inline vs. bucketed mode,
     * alongside the newest-first UUID snapshot per Channel for answering Round 2 bucket requests.
     */
    fun buildLocalManifestSnapshot(
        subscribedChannelIds: Set<String>,
        envelopes: List<StoredEnvelope>,
        nowMs: Long,
        config: RelayBufferConfig,
        inlineThreshold: Int = HawkNetProtocol.MANIFEST_INLINE_THRESHOLD,
    ): LocalManifestSnapshot {
        val grouped = HashMap<String, MutableList<StoredEnvelope>>()
        for (env in envelopes) {
            val isSubscribed = env.channelIdHex in subscribedChannelIds
            if (!isSubscribed) {
                if (!isForwardable(env, nowMs, config)) continue
            }
            grouped.getOrPut(env.channelIdHex) { ArrayList() }.add(env)
        }

        val newestFirst = compareByDescending<StoredEnvelope> { it.createdAtMs }
            .thenByDescending { it.receivedAtMs }
            .thenBy { it.uuid }

        val uuidsByChannel = HashMap<String, List<String>>()

        val subscribedManifests = subscribedChannelIds.sorted().map { channelId ->
            val uuids = grouped[channelId]?.sortedWith(newestFirst)?.map { it.uuid }.orEmpty()
            uuidsByChannel[channelId] = uuids
            ChannelManifest.fromUuids(
                channelIdHex = channelId,
                isSubscribed = true,
                uuids = uuids,
                inlineThreshold = inlineThreshold,
            )
        }

        val relayingManifests = grouped.keys
            .filter { it !in subscribedChannelIds }
            .sorted()
            .mapNotNull { channelId ->
                val uuids = grouped[channelId]?.sortedWith(newestFirst)?.map { it.uuid }.orEmpty()
                if (uuids.isEmpty()) {
                    null
                } else {
                    uuidsByChannel[channelId] = uuids
                    ChannelManifest.fromUuids(
                        channelIdHex = channelId,
                        isSubscribed = false,
                        uuids = uuids,
                        inlineThreshold = inlineThreshold,
                    )
                }
            }

        return LocalManifestSnapshot(
            manifest = subscribedManifests + relayingManifests,
            uuidsByChannel = uuidsByChannel,
        )
    }

    fun buildLocalManifest(
        subscribedChannelIds: Set<String>,
        envelopes: List<StoredEnvelope>,
        nowMs: Long,
        config: RelayBufferConfig,
    ): List<ChannelManifest> = buildLocalManifestSnapshot(
        subscribedChannelIds = subscribedChannelIds,
        envelopes = envelopes,
        nowMs = nowMs,
        config = config,
    ).manifest

    /**
     * Computes Round 2 bucket requests for any remote bucketed Channel whose [ChannelManifest.channelDigestHex]
     * differs from the local Channel. Returns an empty list when Round 2 can be skipped completely.
     */
    fun computeBucketRequests(
        localSnapshot: LocalManifestSnapshot,
        remoteManifest: List<ChannelManifest>,
    ): List<ChannelBucketRequest> {
        val localByChannel = localSnapshot.manifest.associateBy { it.channelIdHex }
        val requests = ArrayList<ChannelBucketRequest>()
        for (remote in remoteManifest) {
            if (!remote.isBucketed) continue
            val local = localByChannel[remote.channelIdHex]
            if (local != null && local.channelDigestHex == remote.channelDigestHex) {
                continue
            }
            val localUuids = localSnapshot.uuidsByChannel[remote.channelIdHex]
            val mask = if (local == null || localUuids.isNullOrEmpty()) {
                HawkNetProtocol.ALL_BUCKETS_MASK
            } else {
                val localBuckets = if (local.isBucketed) {
                    local.bucketHashes
                } else {
                    HawkNetProtocol.computeBucketHashes(localUuids)
                }
                var m = 0
                for (i in 0 until HawkNetProtocol.MANIFEST_BUCKET_COUNT) {
                    if (localBuckets[i] != remote.bucketHashes[i]) {
                        m = m or (1 shl i)
                    }
                }
                if (m == 0) HawkNetProtocol.ALL_BUCKETS_MASK else m
            }
            requests.add(ChannelBucketRequest(remote.channelIdHex, mask))
        }
        return requests
    }

    /**
     * Merges Round 2 bucket UUID responses into the Round 1 remote Manifest so [computeWantedUuids]
     * can run its standard Subscribed-first reconciliation across inline and resolved bucketed Channels.
     */
    fun resolveRemoteManifest(
        remoteManifest: List<ChannelManifest>,
        bucketUuids: List<ChannelBucketUuids>,
    ): List<ChannelManifest> {
        if (bucketUuids.isEmpty()) return remoteManifest
        val byChannel = bucketUuids.associateBy { it.channelIdHex }
        return remoteManifest.map { ch ->
            val resolved = byChannel[ch.channelIdHex]
            if (resolved != null) {
                ChannelManifest(
                    channelIdHex = ch.channelIdHex,
                    isSubscribed = ch.isSubscribed,
                    channelDigestHex = ch.channelDigestHex,
                    uuids = resolved.uuids,
                )
            } else {
                ch
            }
        }
    }

    /**
     * Computes the ordered list of missing Record UUIDs to request from a remote Peer:
     * 1. Mutually Subscribed Channels (uncapped, newest-first)
     * 2. Locally Subscribed Channels that the remote Peer is Relaying (uncapped, newest-first)
     * 3. Foreign Channels for our Relay Buffer (round-robin newest-first across foreign channels,
     *    capped at [maxForeignPullPerSession]).
     */
    fun computeWantedUuids(
        localSubscribedChannelIds: Set<String>,
        localKnownUuids: Set<String>,
        remoteManifest: List<ChannelManifest>,
        maxForeignPullPerSession: Int,
    ): List<String> {
        val wanted = ArrayList<String>()
        val seen = HashSet<String>()

        fun addUnique(uuid: String) {
            if (uuid !in localKnownUuids && seen.add(uuid)) {
                wanted.add(uuid)
            }
        }

        // Tier 1: Mutually Subscribed Channels
        for (ch in remoteManifest) {
            if (ch.channelIdHex in localSubscribedChannelIds && ch.isSubscribed) {
                for (uuid in ch.uuids) addUnique(uuid)
            }
        }

        // Tier 2: Locally Subscribed Channels relayed by remote Peer
        for (ch in remoteManifest) {
            if (ch.channelIdHex in localSubscribedChannelIds && !ch.isSubscribed) {
                for (uuid in ch.uuids) addUnique(uuid)
            }
        }

        // Tier 3: Foreign Channels (capped at maxForeignPullPerSession, round-robin newest-first)
        if (maxForeignPullPerSession > 0) {
            val foreignQueues = remoteManifest
                .filter { it.channelIdHex !in localSubscribedChannelIds }
                .map { ch ->
                    ArrayDeque(ch.uuids.filter { it !in localKnownUuids && it !in seen })
                }
                .filter { it.isNotEmpty() }

            var pulledForeign = 0
            while (pulledForeign < maxForeignPullPerSession) {
                var progressed = false
                for (queue in foreignQueues) {
                    while (queue.isNotEmpty()) {
                        val candidate = queue.removeFirst()
                        if (seen.add(candidate)) {
                            wanted.add(candidate)
                            pulledForeign++
                            progressed = true
                            break
                        }
                    }
                    if (pulledForeign >= maxForeignPullPerSession) break
                }
                if (!progressed) break
            }
        }

        return wanted
    }
}
