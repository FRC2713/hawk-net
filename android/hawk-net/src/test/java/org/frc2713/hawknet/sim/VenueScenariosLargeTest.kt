package org.frc2713.hawknet.sim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Large-N venue scenarios. Skipped by default so `testDebugUnitTest` stays fast; run with
 * `./gradlew :hawk-net:testDebugUnitTest -Phawknet.sim.large=true --tests 'org.frc2713.hawknet.sim.VenueScenariosLargeTest'`.
 */
class VenueScenariosLargeTest {

    @Before
    fun onlyWhenRequested() {
        assumeTrue(System.getProperty("hawknet.sim.large") == "true")
    }

    private fun run(scenario: VenueScenario, peerCount: Int, durationMs: Long? = null, radio: SimRadioConfig = SimRadioConfig.Ideal) =
        scenario.run(VenueScenarioParams(seed = 2713L, peerCount = peerCount, durationMs = durationMs, radio = radio, sampleIntervalMs = 15_000L))
            .also { println("$scenario ${radio.name} ${it.summary()}") }

    @Test
    fun staticStand500() {
        val result = run(VenueScenario.STATIC_STAND, peerCount = 500)
        assertEquals(1.0, result.deliveryRatio, 0.0)
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun manyPublishers120ForTwoHours() {
        val result = run(VenueScenario.MANY_PUBLISHERS, peerCount = 120, durationMs = 2 * 60 * 60_000L)
        assertEquals(40, result.metrics["teams"])
        assertEquals(1.0, result.deliveryRatio, 0.0)
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun relayBufferPressure100() {
        val result = run(VenueScenario.RELAY_BUFFER_PRESSURE, peerCount = 100, durationMs = 5 * 60_000L)
        assertTrue((result.metrics["maxRelayBufferBytes"] as Long) <= (result.metrics["relayBufferCapBytes"] as Long))
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun lateJoiner100AfterTwoHours() {
        val result = run(VenueScenario.LATE_JOINER, peerCount = 100, durationMs = 2 * 60 * 60_000L + 5 * 60_000L)
        assertNotNull(result.metrics["catchUpMs"])
        assertEquals(1.0, result.deliveryRatio, 0.0)
    }

    @Test
    fun sparseBridge200() {
        val result = run(VenueScenario.SPARSE_BRIDGE, peerCount = 200)
        assertEquals(1.0, result.deliveryRatio, 0.0)
        assertTrue((result.metrics["maxStoredHopCount"] as Int) <= (result.metrics["hopLimit"] as Int))
    }

    @Test
    fun denseCrowdRouting200() {
        val result = run(VenueScenario.DENSE_CROWD_ROUTING, peerCount = 200)
        assertTrue(result.metrics.containsKey("gradientRoutingConverged"))
    }

    @Test
    fun denseCrowdRouting1000SeedSweep() {
        (1L..5L).forEach { seed ->
            println(VenueScenario.DENSE_CROWD_ROUTING.run(VenueScenarioParams(seed = seed, peerCount = 1000, sampleIntervalMs = 15_000L)).summary())
        }
    }

    @Test
    fun denseCrowdRouting1000() {
        val result = run(VenueScenario.DENSE_CROWD_ROUTING, peerCount = 1000)
        assertTrue(result.metrics.containsKey("gradientRoutingConverged"))
    }

    @Test
    fun denseCrowdRouting200OnTheDenseRadio() {
        val result = run(VenueScenario.DENSE_CROWD_ROUTING, peerCount = 200, radio = SimRadioConfig.Dense())
        assertTrue(result.metrics["focusRouting"].toString(), result.metrics.containsKey("gradientRoutingConverged"))
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun denseCrowdRouting1000OnTheDenseRadio() {
        val result = run(VenueScenario.DENSE_CROWD_ROUTING, peerCount = 1000, radio = SimRadioConfig.Dense())
        assertTrue(result.metrics["focusRouting"].toString(), result.metrics.containsKey("gradientRoutingConverged"))
    }
}
