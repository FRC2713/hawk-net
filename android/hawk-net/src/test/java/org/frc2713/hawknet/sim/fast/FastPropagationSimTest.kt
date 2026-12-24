package org.frc2713.hawknet.sim.fast

import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.sim.MeshSimScenario
import org.frc2713.hawknet.sim.SimTopology
import org.frc2713.hawknet.sim.SimWorkload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastPropagationSimTest {
    @Test
    fun staggeredArrivalsWaitForTheLastDigestDeadline() {
        val sim = FastPropagationSim(1)
        val receiver = sim.addPeer()
        val sender = sim.addPeer()
        val id = "0123456789abcdef"
        sender.joinChannel(id)
        receiver.joinChannel(id)
        receiver.start()
        val before = receiver.localDigestHex
        fun receive(uuid: String) {
            assertTrue(receiver.receiveRecord(sender.publish(id, uuid), sender.peerIdHex, emptyMap()))
        }
        receive("first")
        sim.runFor(100)
        receive("second")
        sim.runUntil(249)
        assertEquals(before, receiver.localDigestHex)
        sim.runUntil(250)
        assertTrue(before != receiver.localDigestHex)
    }

    @Test
    fun interruptionDuringFirstRecordPreservesSecondSprayBudget() {
        val sim = FastPropagationSim(1, routing = RoutingOptions(copyTickets = true))
        val sender = sim.addPeer()
        val id = "0123456789abcdef"
        sender.joinChannel(id)
        val ids = listOf("first", "second")
        ids.forEach { sender.publish(id, it) }
        fun plan() = sender.getForwardableRecords(ids, emptyList(), null, emptyMap())
        val records = plan()
        assertEquals(listOf(2, 2), records.map { it.copyTickets })
        sender.chargeAttempts(records, byteBudget = 1)
        assertEquals(listOf(1, 2), plan().map { it.copyTickets })
    }


    @Test
    fun `same seed produces identical deterministic results`() {
        val a = FastSimRunner.run(scenario = "fully-connected", seed = 42L, peers = 40, durationMs = 60_000L, radio = "dense")
        val b = FastSimRunner.run(scenario = "fully-connected", seed = 42L, peers = 40, durationMs = 60_000L, radio = "dense")

        assertTrue(a.passed)
        assertEquals(a.deliveryRatio, b.deliveryRatio, 0.0)
        assertEquals(a.convergedAtMs, b.convergedAtMs)
        assertEquals(a.processedEvents, b.processedEvents)
        assertEquals(a.metrics.syncCompleted, b.metrics.syncCompleted)
        assertEquals(a.metrics.syncConnectFailures, b.metrics.syncConnectFailures)
        assertEquals(a.metrics.modeledWireBytes, b.metrics.modeledWireBytes)
    }

    @Test
    fun `all registered scenarios pass at small scale on ideal radio`() {
        val smallSizes = mapOf(
            "fully-connected" to 30,
            "static-stand" to 30,
            "many-publishers" to 18,
            "relay-buffer-pressure" to 12,
            "late-joiner" to 8,
            "sparse-bridge" to 12,
            "dense-crowd-routing" to 40,
            "stands-to-pit" to 40,
            "stands-to-pit-staggered" to 40,
        )
        for (name in FastSimScenarios.names) {
            val outcome = FastSimRunner.run(
                scenario = name,
                seed = 1L,
                peers = smallSizes[name],
                radio = "ideal",
            )
            assertTrue("Scenario $name failed: ${outcome.failureReason}", outcome.passed)
            assertEquals("Two-tier violation in $name", 0, outcome.metrics.subscribedRemovals)
        }
    }

    @Test
    fun `dense radio converges on static-stand and tracks radio stats`() {
        val outcome = FastSimRunner.run(
            scenario = "static-stand",
            seed = 7L,
            peers = 40,
            durationMs = 15 * 60_000L,
            radio = "dense",
        )
        assertTrue("Expected pass: ${outcome.failureReason}", outcome.passed)
        assertEquals(1.0, outcome.deliveryRatio, 0.0)
        assertNotNull(outcome.convergedAtMs)
        assertTrue(outcome.metrics.syncCompleted > 0)
        assertTrue(outcome.metrics.modeledWireBytes > 0)
    }

    @Test
    fun `relay buffer pressure enforces cap and triggers evictions without losing home records`() {
        val outcome = FastSimRunner.run(
            scenario = "relay-buffer-pressure",
            seed = 3L,
            peers = 12,
            durationMs = 10 * 60_000L,
            radio = "ideal",
        )
        assertTrue("Expected pass: ${outcome.failureReason}", outcome.passed)
        assertEquals(0, outcome.metrics.subscribedRemovals)
        assertTrue("Expected relay evictions under pressure", outcome.metrics.relayEvictions > 0)
        assertEquals(1.0, outcome.scenarioMetrics["homeDelivery"] as Double, 0.0)
    }

    @Test
    fun `dense-crowd-routing reaches subscribers beyond spray range via PRoPHET focus routing`() {
        val outcome = FastSimRunner.run(
            scenario = "dense-crowd-routing",
            seed = 1L,
            peers = 120,
            durationMs = 15 * 60_000L,
            radio = "ideal",
        )
        assertTrue("Expected pass: ${outcome.failureReason}", outcome.passed)
        val beyondDelivery = outcome.scenarioMetrics["beyondSprayDelivery"] as? Double
        assertNotNull("Expected beyond-spray subscribers on 120-peer grid", beyondDelivery)
        assertTrue("Expected focus routing to deliver beyond spray reach, got $beyondDelivery", beyondDelivery!! > 0.5)
    }

    @Test
    fun `cross-validates convergence against full MeshSim on shared channel`() {
        val full = MeshSimScenario(
            seed = 11L,
            peerCount = 25,
            topology = SimTopology.FullMesh(),
            durationMs = 60_000L,
            workload = SimWorkload.SharedChannel(publishers = 3, recordsPerPublisher = 2),
        ).run()
        val fast = FastSimRunner.run(
            scenario = "fully-connected",
            seed = 11L,
            peers = 25,
            durationMs = 60_000L,
            radio = "ideal",
        )

        assertNotNull("Full sim should converge", full.convergedAtMs)
        assertNotNull("Fast sim should converge", fast.convergedAtMs)
        assertEquals(1.0, fast.deliveryRatio, 0.0)
        // Both should converge within a few seconds of the 10s publish window
        assertTrue("Full converged at ${full.convergedAtMs}ms", full.convergedAtMs!! <= 20_000L)
        assertTrue("Fast converged at ${fast.convergedAtMs}ms", fast.convergedAtMs!! <= 20_000L)
    }
}
