package org.frc2713.hawknet.sim

import java.util.SplittableRandom
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt

/** A Peer's place in the venue, in metres. */
internal data class SimPosition(val xM: Double, val yM: Double) {
    fun distanceTo(other: SimPosition): Double = hypot(xM - other.xM, yM - other.yM)

    companion object {
        /** [count] seats filled row by row: [seatsPerRow] per row along x, rows [rowSpacingM] apart along y. */
        fun standGrid(count: Int, seatsPerRow: Int, seatSpacingM: Double = 0.5, rowSpacingM: Double = 0.9): List<SimPosition> =
            (0 until count).map { i -> SimPosition((i % seatsPerRow) * seatSpacingM, (i / seatsPerRow) * rowSpacingM) }
    }
}

/**
 * Peers placed in 2D. RSSI follows log-distance path loss, a fixed body-shadowing loss on links longer
 * than [DenseRadioParams.bodyShadowingMinDistanceM], and a seeded log-normal shadowing term fixed per
 * link (symmetric). Links weaker than [DenseRadioParams.scannerSensitivityDbm] are out of range.
 * [positions] is indexed by [SimPeer.index]; [seed] should be the run seed (stream `topology`).
 */
internal class PlacedTopology(
    val positions: List<SimPosition>,
    val params: DenseRadioParams = DenseRadioParams(),
    seed: Long,
) : SimTopology {
    private val shadowingSeed = SimSeeds(seed).stream(SimSeeds.TOPOLOGY)

    override fun rssi(from: SimPeer, to: SimPeer): Int? = rssi(from.index, to.index)

    fun rssi(from: Int, to: Int): Int? {
        val distance = maxOf(0.1, positions[from].distanceTo(positions[to]))
        var rssi = params.rssiAt1mDbm - 10.0 * params.pathLossExponent * log10(distance)
        if (distance > params.bodyShadowingMinDistanceM) rssi -= params.bodyShadowingDb
        if (params.shadowingSigmaDb > 0.0) rssi += params.shadowingSigmaDb * linkShadowing(from, to)
        return if (rssi < params.scannerSensitivityDbm) null else rssi.roundToInt()
    }

    /** Standard-normal draw fixed per unordered Peer pair. */
    private fun linkShadowing(a: Int, b: Int): Double {
        val pair = (minOf(a, b).toLong() shl 32) or maxOf(a, b).toLong()
        return SplittableRandom(shadowingSeed xor (pair * -0x61c8864680b583ebL)).nextGaussian()
    }
}
