package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.ChannelManifest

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
     * Builds per-Channel Manifests tagged with Subscribed vs. Relaying status.
     * Each Channel's UUIDs are ordered newest-first so receivers pulling within-quota
     * foreign Records always prioritize the newest Records.
     */
    fun buildLocalManifest(
        subscribedChannelIds: Set<String>,
        envelopes: List<StoredEnvelope>,
        nowMs: Long,
        config: RelayBufferConfig,
    ): List<ChannelManifest> {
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

        val subscribedManifests = subscribedChannelIds.sorted().map { channelId ->
            val uuids = grouped[channelId]?.sortedWith(newestFirst)?.map { it.uuid }.orEmpty()
            ChannelManifest(
                channelIdHex = channelId,
                isSubscribed = true,
                uuids = uuids,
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
                    ChannelManifest(
                        channelIdHex = channelId,
                        isSubscribed = false,
                        uuids = uuids,
                    )
                }
            }

        return subscribedManifests + relayingManifests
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
