package org.frc2713.hawknet.sim.fast

import org.frc2713.hawknet.sim.PlacedTopology
import org.frc2713.hawknet.sim.StandsToPitLayout
import org.frc2713.hawknet.sim.VenueScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastWalkingTopologyTest {
    @Test
    fun walkerGainsAndLosesLinksOnTheFullVenueRoute() {
        val duration = VenueScenario.STANDS_TO_PIT.defaultDurationMs
        val layout = StandsToPitLayout.seeded(40, duration, 1)
        val topology = FastWalkingTopology(layout, 1)
        val reference = StandsToPitLayout.seeded(40, duration, 1)
        val placed = PlacedTopology(reference.positions, seed = 1)
        val walker = reference.walkers.first()
        val before = mutableSetOf<Int>()
        val after = mutableSetOf<Int>()
        for ((time, neighbors) in listOf(0L to before, walker.atMs[2] to after)) {
            topology.move(time)
            reference.moveWalkers(time)
            topology.forEachNeighbor(walker.peer, layout.peerCount) { peer, rssi ->
                neighbors.add(peer)
                assertEquals(placed.rssi(walker.peer, peer), rssi)
            }
            for (peer in layout.positions.indices) {
                val expected = if (peer == walker.peer) null else placed.rssi(peer, walker.peer)
                assertEquals(expected, topology.rssi(peer, walker.peer))
                assertEquals(expected != null, peer in neighbors)
            }
        }
        assertTrue((before - after).isNotEmpty())
        assertTrue((after - before).isNotEmpty())
    }

    @Test
    fun denseReplayCountsOnlyNonPublisherDeliveries() {
        fun run() = FastSimRunner.run("stands-to-pit", seed = 1, peers = 40, radio = "dense")
        val first = run()
        assertTrue(first.passed)
        val metrics = first.scenarioMetrics
        assertEquals(metrics, run().scenarioMetrics)
        val near = metrics["near"] as Map<*, *>
        val far = metrics["far"] as Map<*, *>
        assertEquals(1.0, near["deliveryRatio"])
        assertTrue((far["delivered"] as Int) > 0)
        assertTrue((far["deliveredWithinDeadlineRatio"] as Double) <= (far["deliveryRatio"] as Double))
        val delivered = (near["delivered"] as Int) + (far["delivered"] as Int)
        assertEquals(first.metrics.subscribedDeliveries, delivered.toLong())
        assertEquals(first.metrics.modeledWireBytes.toDouble() / delivered, metrics["bytesPerDeliveredRecord"])
        assertTrue(((metrics["relayBufferPeerBytes"] as Map<*, *>)["p95"] as Double) > 0)
    }

    @Test
    fun noPublishesBeforeDeadlineLeavesRatiosUndefined() {
        val run = FastSimRunner.run("stands-to-pit", seed = 2, peers = 40, durationMs = 60_000)
        assertNull((run.scenarioMetrics["far"] as Map<*, *>)["deliveryRatio"])
        assertNull(run.scenarioMetrics["bytesPerDeliveredRecord"])
    }
}
