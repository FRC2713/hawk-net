package org.frc2713.hawknet.sim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SimReportTest {

    private fun runJson(seed: Long = 1L, scenario: String = "dense-crowd-routing"): String =
        checkNotNull(SimRunner.run(SimRunRequest(scenario = scenario, seed = seed, durationMs = 120_000L)).metricsJson)

    @Test
    fun aSingleRunReportStatesItsRunParametersAndFetchesNothing() {
        val html = SimReport.render(runJson())

        assertTrue(html.startsWith("<!doctype html>"))
        listOf("dense-crowd-routing", "Peers", "Seed", "Radio", "Commit", "Options").forEach {
            assertTrue("report names $it", it in html)
        }
        assertFalse("offline: no external URLs", Regex("""(src|href)\s*=\s*["']?(https?:)?//""").containsMatchIn(html))
        assertFalse("offline: no fetch", "fetch(" in html || "XMLHttpRequest" in html)
        assertTrue("trace data embedded", "\"routingTrace\"" in html)
    }

    @Test
    fun compareModeEmbedsBothRuns() {
        val html = SimReport.render(runJson(), baseline = runJson())

        assertEquals(2, Regex("""<script type="application/json" id="run-(a|b)">""").findAll(html).count())
    }

    @Test
    fun compareModeRefusesRunsOfADifferentScenarioOrSeed() {
        val run = runJson(seed = 1L)

        assertThrows(IllegalArgumentException::class.java) { SimReport.render(run, baseline = runJson(seed = 2L)) }
        assertThrows(IllegalArgumentException::class.java) {
            SimReport.render(run, baseline = runJson(scenario = "stands-to-pit"))
        }
    }
}
