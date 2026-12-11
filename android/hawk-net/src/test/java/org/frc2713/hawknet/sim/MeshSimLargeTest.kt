package org.frc2713.hawknet.sim

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Large-N smoke runs. Skipped by default so `testDebugUnitTest` stays fast; run with
 * `./gradlew :hawk-net:testDebugUnitTest -Phawknet.sim.large=true --tests 'org.frc2713.hawknet.sim.MeshSimLargeTest'`.
 */
class MeshSimLargeTest {

    @Before
    fun onlyWhenRequested() {
        assumeTrue(System.getProperty("hawknet.sim.large") == "true")
    }

    @Test
    fun fiveHundredPeerSmokeRunConvergesWithinWallClockBudget() {
        val result = MeshSimScenario(
            seed = 500L,
            peerCount = 500,
            durationMs = 2 * 60_000L,
            workload = SimWorkload.SharedChannel(publishers = 20, recordsPerPublisher = 2),
        ).run()
        println("MeshSim 500 peers: virtual=${result.virtualMs}ms wall=${result.wallMs}ms events=${result.eventCount} converged@${result.convergedAtMs}ms")

        assertNotNull("500 Peers never converged", result.convergedAtMs)
        assertTrue(result.subscribedRecordCounts.all { it == 40 })
        assertTrue("500-Peer smoke run took ${result.wallMs}ms wall", result.wallMs < FIVE_HUNDRED_PEER_BUDGET_MS)
    }

    companion object {
        /** Wall-clock budget for the 500-Peer, 2-virtual-minute smoke run (documented in the PR). */
        const val FIVE_HUNDRED_PEER_BUDGET_MS = 180_000L
    }
}
