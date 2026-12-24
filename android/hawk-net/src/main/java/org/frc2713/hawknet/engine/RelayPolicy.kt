package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayBufferConfig

/** A rejection can still prune expired Records, but must never evict live ones. */
internal data class RelayPlan(
    val accepted: Boolean,
    val expired: List<RecordKey>,
    val evicted: List<RecordKey>,
)

internal object RelayPolicy {
    private val oldestFirst = compareBy<RelayMetadata> { it.receivedAtMs }
        .thenBy { it.createdAtMs }
        .thenBy { it.uuid }

    fun eligible(envelope: EnvelopeMetadata, bytes: Int, nowMs: Long, config: RelayBufferConfig): Boolean =
        bytes <= config.maxPerChannelBytes && bytes <= config.maxTotalBytes &&
            envelope.createdAtMs <= nowMs + RelayBufferManager.MAX_FUTURE_CLOCK_SKEW_MS &&
            ManifestReconciler.isForwardable(envelope, nowMs, config)

    fun plan(
        channelId: String,
        incomingBytes: Long,
        existingRelay: List<RelayMetadata>,
        nowMs: Long,
        config: RelayBufferConfig,
        encounterScoreProvider: (String, Long) -> Int,
    ): RelayPlan {
        val expiredToDelete = ArrayList<RecordKey>()
        val live = ArrayList<RelayMetadata>(existingRelay.size)

        var totalBytes = 0L
        var channelBytes = 0L
        for (item in existingRelay) {
            if (ManifestReconciler.isForeignExpired(
                    createdAtMs = item.createdAtMs,
                    receivedAtMs = item.receivedAtMs,
                    ttlSec = item.ttlSec,
                    nowMs = nowMs,
                    config = config,
                )
            ) {
                expiredToDelete.add(item.key)
            } else {
                live.add(item)
                totalBytes += item.wireSizeBytes
                if (item.channelIdHex == channelId) channelBytes += item.wireSizeBytes
            }
        }

        val evictionDeletes = ArrayList<RecordKey>()
        // Sorting is only needed when the incoming Record would exceed a cap.
        if (channelBytes + incomingBytes > config.maxPerChannelBytes) {
            live.sortWith(oldestFirst)
            val iter = live.iterator()
            while (iter.hasNext() && channelBytes + incomingBytes > config.maxPerChannelBytes) {
                val victim = iter.next()
                if (victim.channelIdHex == channelId) {
                    val sz = victim.wireSizeBytes.toLong()
                    evictionDeletes.add(victim.key)
                    iter.remove()
                    channelBytes -= sz
                    totalBytes -= sz
                }
            }
        }

        // 2. Enforce total Relay Buffer cap (evict lowest encounterScore first, LRU within same score tier;
        // never evict higher-score records to admit a lower-score record)
        if (totalBytes + incomingBytes > config.maxTotalBytes) {
            val incomingScore = encounterScoreProvider(channelId, nowMs)
            val scoreCache = HashMap<String, Int>()
            fun scoreOf(channelIdHex: String): Int =
                scoreCache.getOrPut(channelIdHex) { encounterScoreProvider(channelIdHex, nowMs) }

            live.sortWith(
                compareBy<RelayMetadata> { scoreOf(it.channelIdHex) }
                    .then(oldestFirst),
            )

            val iter = live.iterator()
            while (iter.hasNext() && totalBytes + incomingBytes > config.maxTotalBytes) {
                val victim = iter.next()
                if (scoreOf(victim.channelIdHex) > incomingScore) {
                    break
                }
                val sz = victim.wireSizeBytes.toLong()
                evictionDeletes.add(victim.key)
                iter.remove()
                totalBytes -= sz
            }
        }

        val accepted = totalBytes + incomingBytes <= config.maxTotalBytes
        return RelayPlan(accepted, expiredToDelete, if (accepted) evictionDeletes else emptyList())
    }
}
