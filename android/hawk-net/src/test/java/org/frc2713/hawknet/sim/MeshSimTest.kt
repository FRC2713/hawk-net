package org.frc2713.hawknet.sim

import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshSimTest {

    @Test
    fun twoPeersOnOneChannelConvergeInVirtualTime() {
        val result = MeshSimScenario(
            seed = 1L,
            peerCount = 2,
            topology = SimTopology.FullMesh(),
            durationMs = 60_000L,
            workload = SimWorkload.SharedChannel(publishers = 2, recordsPerPublisher = 1),
        ).run()

        assertNotNull("Peers never converged", result.convergedAtMs)
        assertEquals(1, result.finalDigests.distinct().size)
        assertTrue(result.subscribedRecordCounts.all { it == 2 })
    }

    @Test
    fun fiftyPeerFullMeshConvergesAndRunsTenVirtualMinutesFast() {
        val result = MeshSimScenario(
            seed = 50L,
            peerCount = 50,
            durationMs = 10 * 60_000L + 1_000L,
            workload = SimWorkload.SharedChannel(publishers = 10, recordsPerPublisher = 2),
        ).run()
        println("MeshSim 50 peers: virtual=${result.virtualMs}ms wall=${result.wallMs}ms events=${result.eventCount} converged@${result.convergedAtMs}ms")

        assertNotNull("50 Peers never converged", result.convergedAtMs)
        assertEquals(1, result.finalDigests.distinct().size)
        assertTrue(result.subscribedRecordCounts.all { it == 20 })
        assertTrue(result.virtualMs > 10 * 60_000L)
        assertTrue("50-Peer run took ${result.wallMs}ms wall", result.wallMs < 20_000L)
    }

    private fun smallRun(seed: Long) = MeshSimScenario(
        seed = seed,
        peerCount = 8,
        durationMs = 120_000L,
        workload = SimWorkload.SharedChannel(publishers = 4, recordsPerPublisher = 3),
    ).run()

    @Test
    fun sameSeedReplaysAnIdenticalEventTrace() {
        val first = smallRun(seed = 2713L)
        val second = smallRun(seed = 2713L)

        assertTrue(first.eventCount > 1_000L)
        assertEquals(first.eventCount, second.eventCount)
        assertEquals(first.traceHash, second.traceHash)
        assertEquals(first.finalDigests, second.finalDigests)
    }

    @Test
    fun differentSeedsExploreDifferentEventOrderings() {
        val hashes = (1L..4L).map { smallRun(seed = it).traceHash }.toSet()

        assertEquals(4, hashes.size)
    }

    private fun sameInstantOrder(seed: Long): List<Int> = MeshSim(seed).use { sim ->
        val order = ArrayList<Int>()
        repeat(10) { i -> sim.schedule(delayMs = 1_000L, label = "e$i") { order.add(i) } }
        sim.runFor(1_000L)
        order
    }

    @Test
    fun eventsDueAtTheSameInstantRunInSeedOrder() {
        assertEquals((0 until 10).toList(), sameInstantOrder(seed = 1L).sorted())
        assertEquals(sameInstantOrder(seed = 1L), sameInstantOrder(seed = 1L))
        assertNotEquals(sameInstantOrder(seed = 1L), sameInstantOrder(seed = 2L))
    }

    @Test
    fun frameInterceptorCanDropRecordFramesSoPeersNeverConverge() {
        var dropped = 0
        val result = MeshSimScenario(
            seed = 3L,
            peerCount = 2,
            durationMs = 60_000L,
            workload = SimWorkload.SharedChannel(publishers = 1, recordsPerPublisher = 1),
            configure = { sim ->
                sim.frameInterceptor = SimFrameInterceptor { _, _, _, frame ->
                    if (frame[1] == HawkNetProtocol.FRAME_RECORD) SimFrameFate.Drop else SimFrameFate.Deliver
                }
                sim.addObserver { event -> if (event is SimEvent.FrameDropped) dropped++ }
            },
        ).run()

        assertNull(result.convergedAtMs)
        assertTrue(dropped > 0)
    }
}
