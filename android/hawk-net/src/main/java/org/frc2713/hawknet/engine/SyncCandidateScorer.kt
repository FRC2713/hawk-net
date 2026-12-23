package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayWillingness

/**
 * Per-Peer local link-health metrics tracked across Sync Session attempts.
 * Starts fresh whenever a Peer is first discovered or rediscovered after stale expiry.
 */
internal data class PeerLinkHealth(
    val consecutiveFailures: Int = 0,
    val successRateEwma: Double = 1.0,
    val throughputEwmaKBps: Double? = null,
) {
    fun recordSuccess(observedThroughputKBps: Double? = null): PeerLinkHealth {
        val nextSuccess = EWMA_ALPHA * 1.0 + (1.0 - EWMA_ALPHA) * successRateEwma
        val nextThroughput = when {
            observedThroughputKBps == null || observedThroughputKBps <= 0.0 -> throughputEwmaKBps
            throughputEwmaKBps == null -> observedThroughputKBps
            else -> EWMA_ALPHA * observedThroughputKBps + (1.0 - EWMA_ALPHA) * throughputEwmaKBps
        }
        return copy(
            consecutiveFailures = 0,
            successRateEwma = nextSuccess,
            throughputEwmaKBps = nextThroughput,
        )
    }

    fun recordFailure(): PeerLinkHealth = copy(
        consecutiveFailures = consecutiveFailures + 1,
        successRateEwma = (1.0 - EWMA_ALPHA) * successRateEwma,
    )

    fun resetBackoff(): PeerLinkHealth = copy(consecutiveFailures = 0)

    fun halveBackoff(): PeerLinkHealth = copy(consecutiveFailures = consecutiveFailures / 2)

    companion object {
        const val EWMA_ALPHA: Double = 0.3
    }
}

/**
 * Immutable snapshot of an eligible Peer candidate presented to [SyncCandidateScorer].
 * Downstream routing policies (such as Backbone / Multipoint Relay election) can extend or wrap
 * [SyncCandidateScorer] using this seam without modifying [MeshEngine]'s scheduler loop.
 */
internal data class SyncCandidate(
    val peerIdHex: String,
    val rssi: Int,
    val sharesSubscribedChannel: Boolean,
    val lastSyncAttemptMs: Long,
    val linkHealth: PeerLinkHealth,
    val relayWillingness: RelayWillingness = RelayWillingness.NORMAL,
    val preferFirstContact: Boolean = false,
)

/**
 * Seam for selecting the next Sync Session target from eligible Peers.
 */
internal fun interface SyncCandidateScorer {
    fun selectBest(candidates: List<SyncCandidate>): SyncCandidate?
}

/**
 * Default local link-quality candidate scorer and exponential backoff policy.
 */
internal class LinkQualityCandidateScorer : SyncCandidateScorer {
    override fun selectBest(candidates: List<SyncCandidate>): SyncCandidate? =
        candidates.minWithOrNull(comparator())

    fun priorityTier(candidate: SyncCandidate): Int =
        when {
            candidate.linkHealth.consecutiveFailures > 0 -> 0
            candidate.sharesSubscribedChannel -> 2
            candidate.preferFirstContact -> 1
            else -> 0
        }

    fun effectiveScore(candidate: SyncCandidate): Double {
        val etxPenalty = (1.0 - candidate.linkHealth.successRateEwma.coerceIn(0.0, 1.0)) * ETX_PENALTY_DB
        val throughputBonus = (candidate.linkHealth.throughputEwmaKBps?.coerceIn(0.0, MAX_THROUGHPUT_BONUS_KBPS) ?: 0.0) *
            THROUGHPUT_BONUS_PER_KBPS
        val willingnessBonus = if (candidate.sharesSubscribedChannel) {
            0.0
        } else {
            foreignWillingnessBonusDb(candidate.relayWillingness)
        }
        return candidate.rssi.toDouble() - etxPenalty + throughputBonus + willingnessBonus
    }

    fun foreignWillingnessBonusDb(willingness: RelayWillingness): Double = when (willingness) {
        RelayWillingness.MINIMAL -> -6.0
        RelayWillingness.NORMAL -> 0.0
        RelayWillingness.PREFERRED -> 8.0
        RelayWillingness.BACKBONE -> 16.0
    }

    fun comparator(): Comparator<SyncCandidate> =
        compareByDescending<SyncCandidate> { priorityTier(it) }
            .thenByDescending { effectiveScore(it) }
            .thenBy { it.lastSyncAttemptMs }
            .thenBy { it.peerIdHex }

    companion object {
        const val ETX_PENALTY_DB: Double = 30.0
        const val MAX_THROUGHPUT_BONUS_KBPS: Double = 50.0
        const val THROUGHPUT_BONUS_PER_KBPS: Double = 0.1
        fun retryCooldownMs(
            consecutiveFailures: Int,
            baseCooldownMs: Long,
            maxBackoffMs: Long,
        ): Long {
            val effectiveBase = baseCooldownMs.coerceAtLeast(0L)
            val effectiveMax = maxOf(effectiveBase, maxBackoffMs)
            if (consecutiveFailures <= 1) return effectiveBase
            val shift = (consecutiveFailures - 1).coerceAtMost(20)
            val multiplier = 1L shl shift
            val scaled = if (effectiveBase > 0L && multiplier > Long.MAX_VALUE / effectiveBase) {
                effectiveMax
            } else {
                effectiveBase * multiplier
            }
            return scaled.coerceAtMost(effectiveMax)
        }
    }
}
