package org.frc2713.hawknet.sim

import org.json.JSONObject
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
    ) { p, _ ->
        RunnableSimScenario(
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
            invariants = listOf(StandardInvariants.BoundedConvergence(boundMs = 30_000L)),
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
        val sweep = SimRunner.sweep(SimRunRequest("self-test-records-lost", peers = 3, seed = 1L), seeds = 1L..3L)

        assertEquals(listOf(1L, 2L, 3L), sweep.failures.map { it.params.seed })
        assertTrue(sweep.summary().contains("failing seeds: 1, 2, 3"))
    }

    @Test
    fun aSeedSweepOfAHealthyScenarioPasses() {
        val sweep = SimRunner.sweep(SimRunRequest("fully-connected", peers = 6, seed = 1L, durationMs = 60_000L), seeds = 1L..5L)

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

    @Test
    fun theRadioFlagRunsAScenarioOnTheDenseRadioAndTheReplayKeepsIt() {
        val ideal = SimRunner.run(SimRunRequest(scenario = "fully-connected", peers = 8, seed = 3L, durationMs = 120_000L))
        val dense = SimRunner.run(SimRunRequest(scenario = "fully-connected", peers = 8, seed = 3L, durationMs = 120_000L, radio = "dense"))

        assertEquals("dense", JSONObject(dense.metricsJson).getJSONObject("run").getString("radio"))
        assertEquals("ideal", JSONObject(ideal.metricsJson).getJSONObject("run").getString("radio"))
        assertNotEquals(ideal.traceHash, dense.traceHash)
        // Dense connects take time; ideal ones are instant.
        val sessionMs = { r: SimRunReport -> JSONObject(r.metricsJson).getJSONObject("syncSessions").getJSONObject("durationMs").getDouble("mean") }
        assertTrue(sessionMs(dense) > sessionMs(ideal))
        assertTrue(dense.replayCommand, dense.replayCommand.contains("-Pradio=dense"))

        val replayed = SimRunner.run(SimRunner.parseRequest(SimRunner.parseArgs(dense.replayCommand.split(" "))))
        assertEquals(dense.traceHash, replayed.traceHash)
    }

    @Test
    fun denseCrowdRoutingOnTheDenseRadioReportsWhetherFocusRoutingConverged() {
        val report = SimRunner.run(SimRunRequest(scenario = "dense-crowd-routing", seed = 68L, radio = "dense"))

        assertTrue(report.summary(), report.passed)
        val scenario = JSONObject(report.metricsJson).getJSONObject("scenarioMetrics")
        assertTrue(scenario.toString(), scenario.getString("focusRouting").matches(Regex("(converged|not converged): .*\\d.*")))
        assertTrue(report.summary(), report.summary().contains("focusRouting="))
    }

    @Test
    fun theFaultsFlagRunsTheScenariosDefaultFaultScheduleAndTheReplayKeepsIt() {
        val report = SimRunner.run(SimRunRequest(scenario = "sparse-bridge", seed = 68L, faults = true))

        assertTrue(report.summary(), report.passed)
        val json = JSONObject(report.metricsJson)
        assertTrue(json.getJSONObject("run").getBoolean("faults"))
        assertTrue(json.getJSONObject("run").getJSONObject("violations").has("bounded-convergence"))
        val timeline = json.getJSONObject("scenarioMetrics").getJSONArray("faultTimeline").toString()
        assertTrue(timeline, timeline.contains("partition") && timeline.contains("heal"))
        assertTrue(report.replayCommand.contains("-Pfaults=true"))
    }

    @Test
    fun everyRegisteredScenarioHasADefaultFaultSchedule() {
        SimScenarios.names.filterNot { it.startsWith("self-test") }.forEach { name ->
            val spec = SimScenarios[name]
            val params = SimRunParams(seed = 1L, peers = spec.defaultPeers, durationMs = spec.defaultDurationMs, faults = true)
            assertTrue(name, spec.faultsFor(params).faults.isNotEmpty())
            assertNotNull(name, spec.faultsFor(params).endMs)
        }
    }
}
