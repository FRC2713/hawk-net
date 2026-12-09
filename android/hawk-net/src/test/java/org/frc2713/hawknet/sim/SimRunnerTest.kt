package org.frc2713.hawknet.sim

import org.json.JSONObject
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SimRunnerTest {

    @Test
    fun runsARegisteredScenarioByNameAndReportsFullDelivery() {
        val report = SimRunner.run(SimRunRequest(scenario = "fully-connected", peers = 8, seed = 1L))

        assertTrue(report.violations.toString(), report.passed)
        val json = JSONObject(report.metricsJson)
        val run = json.getJSONObject("run")
        assertEquals("fully-connected", run.getString("scenario"))
        assertEquals(8, run.getInt("peers"))
        val channels = json.getJSONObject("delivery").getJSONArray("channels")
        assertEquals(1, channels.length())
        assertEquals(1.0, channels.getJSONObject(0).getDouble("deliveryRatio"), 1e-9)
    }

    /** A registered scenario that breaks convergence on purpose: every Record frame is lost. */
    private val brokenScenario = SimScenarioSpec(
        name = "self-test-records-lost",
        description = "Test only: drops every Record frame so bounded convergence fails.",
        defaultPeers = 4,
        defaultDurationMs = 60_000L,
    ) { p ->
        SimScenarioSetup(
            scenario = MeshSimScenario(
                seed = p.seed,
                peerCount = p.peers,
                durationMs = p.durationMs,
                configure = { sim ->
                    sim.frameInterceptor = SimFrameInterceptor { _, _, _, frame ->
                        if (frame[1] == HawkNetProtocol.FRAME_RECORD) SimFrameFate.Drop else SimFrameFate.Deliver
                    }
                },
            ),
            invariants = listOf(SimInvariants.BoundedConvergence(boundMs = 30_000L)),
        )
    }

    @Test
    fun aFailingRunPrintsItsSeedAndAReplayCommandThatReproducesTheFailure() {
        SimScenarios.registerIfAbsent(brokenScenario)
        val failed = SimRunner.run(SimRunRequest(scenario = "self-test-records-lost", seed = 99L))

        assertFalse(failed.passed)
        val summary = failed.summary()
        assertTrue(summary, summary.contains("seed: 99"))
        assertTrue(summary, summary.contains(failed.replayCommand))
        assertTrue(failed.replayCommand.startsWith("cd android && ./gradlew :hawk-net:simRun "))

        val replayed = SimRunner.run(SimRunner.parseRequest(SimRunner.parseArgs(failed.replayCommand.split(" "))))

        assertFalse(replayed.passed)
        assertEquals(failed.violations, replayed.violations)
        assertEquals(failed.traceHash, replayed.traceHash)
    }

    @Test
    fun aSeedSweepListsEveryFailingSeed() {
        SimScenarios.registerIfAbsent(brokenScenario)
        val sweep = SimRunner.sweep("self-test-records-lost", peers = 3, seeds = 1L..3L)

        assertEquals(listOf(1L, 2L, 3L), sweep.failures.map { it.seed })
        assertTrue(sweep.summary().contains("failing seeds: 1, 2, 3"))
    }

    @Test
    fun aSeedSweepOfAHealthyScenarioPasses() {
        val sweep = SimRunner.sweep("fully-connected", peers = 6, seeds = 1L..5L, durationMs = 60_000L)

        assertTrue(sweep.summary(), sweep.passed)
        assertEquals(5, sweep.runs.size)
        assertEquals(5, sweep.runs.map { it.traceHash }.toSet().size)
    }

    @Test
    fun unknownScenarioNamesAreRejectedWithTheKnownNames() {
        val error = runCatching { SimRunner.run(SimRunRequest(scenario = "no-such-scenario", seed = 1L)) }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertTrue(error!!.message!!.contains("fully-connected"))
    }

    @Test
    fun venueScenariosAreRegisteredByName() {
        assertTrue(
            SimScenarios.names.containsAll(
                listOf("static-stand", "many-publishers", "relay-buffer-pressure", "late-joiner", "sparse-bridge", "dense-crowd-routing"),
            ),
        )
    }

    @Test
    fun aVenueScenarioRunsThroughTheRunnerWithMetricsAndInvariants() {
        val report = SimRunner.run(SimRunRequest(scenario = "static-stand", peers = 30, seed = 68L))

        assertTrue(report.summary(), report.passed)
        val json = JSONObject(report.metricsJson)
        assertEquals(5, json.getJSONObject("run").getJSONObject("violations").length())
        assertEquals(1.0, json.getJSONObject("delivery").getDouble("deliveryRatio"), 1e-9)
        assertFalse(json.getJSONObject("convergence").isNull("convergedAtMs"))
    }
}
