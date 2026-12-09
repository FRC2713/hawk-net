package org.frc2713.hawknet.sim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlacedTopologyTest {

    private val noShadowing = DenseChannelParams(shadowingSigmaDb = 0.0)

    private fun <T> placed(
        positions: List<SimPosition>,
        params: DenseChannelParams = noShadowing,
        seed: Long = 1L,
        block: (MeshSim, PlacedTopology) -> T,
    ): T {
        val topology = PlacedTopology(positions, params, seed)
        return MeshSim(seed, topology).use { sim ->
            repeat(positions.size) { sim.addPeer() }
            block(sim, topology)
        }
    }

    @Test
    fun rssiFollowsLogDistancePathLossWithBodyShadowing() {
        // rssi = -59 - 10 * 2.5 * log10(d) - 6 dB body shadowing beyond 1 m.
        val positions = listOf(SimPosition(0.0, 0.0), SimPosition(0.5, 0.0), SimPosition(10.0, 0.0))
        placed(positions) { sim, topology ->
            val (a, b, c) = sim.peers
            assertEquals(-51, topology.rssi(a, b)) // 0.5 m, line of sight: -59 + 7.5
            assertEquals(-90, topology.rssi(a, c)) // 10 m: -59 - 25 - 6
            assertEquals(topology.rssi(a, c), topology.rssi(c, a))
        }
    }

    @Test
    fun peersBeyondScannerSensitivityAreOutOfRange() {
        // -59 - 25*log10(d) - 6 < -95  <=>  d > 10^(30/25) ≈ 15.8 m
        val positions = listOf(SimPosition(0.0, 0.0), SimPosition(15.0, 0.0), SimPosition(17.0, 0.0))
        placed(positions) { sim, topology ->
            val (a, near, far) = sim.peers
            assertNotNull(topology.rssi(a, near))
            assertNull(topology.rssi(a, far))
        }
    }

    @Test
    fun shadowingIsSeededPerLinkAndSymmetric() {
        val row = (0 until 20).map { SimPosition(it * 0.6, 0.0) }
        val shadowed = DenseChannelParams()
        fun allRssi(seed: Long) = placed(row, shadowed, seed) { sim, topology ->
            sim.peers.flatMap { from -> sim.peers.filter { it !== from }.map { to -> topology.rssi(from, to) } }
        }
        val first = allRssi(seed = 7L)

        assertEquals(first, allRssi(seed = 7L))
        assertTrue(first != allRssi(seed = 8L))
        placed(row, shadowed, seed = 7L) { sim, topology ->
            sim.peers.forEach { a -> sim.peers.forEach { b -> assertEquals(topology.rssi(a, b), topology.rssi(b, a)) } }
        }
    }

    @Test
    fun standGridSeatsPeersRowByRow() {
        val seats = SimPosition.standGrid(count = 7, seatsPerRow = 3, seatSpacingM = 0.5, rowSpacingM = 0.9)

        assertEquals(7, seats.size)
        assertEquals(SimPosition(0.0, 0.0), seats[0])
        assertEquals(SimPosition(1.0, 0.0), seats[2])
        assertEquals(SimPosition(0.0, 0.9), seats[3])
        assertEquals(SimPosition(0.0, 1.8), seats[6])
    }

    @Test
    fun aStandOfPeersOnTheDenseChannelStillConverges() {
        val seats = SimPosition.standGrid(count = 12, seatsPerRow = 4, seatSpacingM = 0.6, rowSpacingM = 0.9)
        val model = DenseChannelModel()
        val result = MeshSimScenario(
            seed = 21L,
            peerCount = seats.size,
            topology = PlacedTopology(seats, model.params, seed = 21L),
            durationMs = 5 * 60_000L,
            workload = SimWorkload.SharedChannel(publishers = 3, recordsPerPublisher = 2),
            channelModel = model,
        ).run()

        assertNotNull("stand never converged", result.convergedAtMs)
        assertTrue(model.telemetry.advertisementsDelivered > 0)
    }
}
