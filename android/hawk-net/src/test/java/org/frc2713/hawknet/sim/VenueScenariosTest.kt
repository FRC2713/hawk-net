package org.frc2713.hawknet.sim

import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Small-N runs of every venue scenario; the large-N versions live in [VenueScenariosLargeTest]. */
class VenueScenariosTest {

    private fun run(
        scenario: VenueScenario,
        peerCount: Int,
        seed: Long = 68L,
        faults: SimFaultSchedule = SimFaultSchedule.NONE,
        durationMs: Long? = null,
        radio: SimRadioConfig = SimRadioConfig.Ideal,
    ) = scenario.run(VenueScenarioParams(seed = seed, peerCount = peerCount, durationMs = durationMs, faults = faults, radio = radio))
        .also { println(it.summary()) }

    @Test
    fun staticDenseCrowdRoutingReportsWhetherGradientRoutingConverges() {
        val result = run(VenueScenario.DENSE_CROWD_ROUTING, peerCount = 24)

        @Suppress("UNCHECKED_CAST")
        val byDistance = result.metrics.getValue("deliveryByHopDistance") as Map<Int, Double>
        assertEquals((1..7).toList(), byDistance.keys.sorted())
        (1..SPRAY_REACH).forEach { d -> assertEquals("spray reaches hop distance $d", 1.0, byDistance.getValue(d), 0.0) }
        assertTrue(result.metrics.containsKey("gradientRoutingConverged"))
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun staticStandDeliversEveryMatchRecordToEveryTeamMember() {
        val result = run(VenueScenario.STATIC_STAND, peerCount = 30)

        assertEquals(1.0, result.deliveryRatio, 0.0)
        assertNotNull(result.convergedAtMs)
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun manyPublishersDeliverEveryChannelInSteadyState() {
        val result = run(VenueScenario.MANY_PUBLISHERS, peerCount = 12)

        assertEquals(4, result.metrics["teams"])
        assertEquals(1.0, result.metrics["minChannelDelivery"] as Double, 0.0)
        assertNotNull(result.convergedAtMs)
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun relayBufferPressureEvictsForeignRecordsButNeverSubscribedOnes() {
        val result = run(VenueScenario.RELAY_BUFFER_PRESSURE, peerCount = 10, durationMs = 3 * 60_000L)

        assertTrue("foreign traffic forced evictions", (result.metrics["relayEvictions"] as Int) > 0)
        assertTrue((result.metrics["maxRelayBufferBytes"] as Long) <= (result.metrics["relayBufferCapBytes"] as Long))
        assertEquals(1.0, result.metrics["homeDelivery"] as Double, 0.0)
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun lateJoinerCatchesUpOnTheWholeHistory() {
        val result = run(VenueScenario.LATE_JOINER, peerCount = 6)

        assertTrue((result.metrics["historyRecords"] as Int) > HawkNetProtocol.MANIFEST_INLINE_THRESHOLD)
        assertNotNull("late joiner never caught up", result.metrics["catchUpMs"])
        assertEquals(1.0, result.deliveryRatio, 0.0)
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun sparseBridgeCarriesRecordsAcrossTheCorridorWithinTheHopLimit() {
        val result = run(VenueScenario.SPARSE_BRIDGE, peerCount = 11)

        assertEquals(1.0, result.deliveryRatio, 0.0)
        assertTrue((result.metrics["maxStoredHopCount"] as Int) <= (result.metrics["hopLimit"] as Int))
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun scenariosReplayExactlyAndRunUnderSeededFaults() {
        val faults = SimFaultSchedule(
            SimFault.FrameLoss(dropProbability = 0.02),
            SimFault.Churn(SimFault.ChurnMode.RESTART, SimTargets.Random(2), SimWhen.Within(60_000L, 600_000L), downtimeMs = 30_000L),
            SimFault.InterferenceBurst(SimWhen.Within(60_000L, 600_000L), durationMs = 20_000L, lossProbability = 0.5),
        )
        val first = run(VenueScenario.STATIC_STAND, peerCount = 30, seed = 9L, faults = faults)
        val second = run(VenueScenario.STATIC_STAND, peerCount = 30, seed = 9L, faults = faults)

        assertEquals(first.traceHash, second.traceHash)
        assertEquals(first.faultTimeline, second.faultTimeline)
        assertTrue(first.faultTimeline.isNotEmpty())
        assertEquals(1.0, first.deliveryRatio, 0.0)
    }

    @Test
    fun standsToPitReportsInGroupAndPitSubscribersSeparately() {
        val result = run(VenueScenario.STANDS_TO_PIT, peerCount = 40)

        @Suppress("UNCHECKED_CAST")
        val near = result.metrics.getValue("near") as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        val far = result.metrics.getValue("far") as Map<String, Any?>
        assertEquals("in-group subscribers share the stands with their publisher", 1.0, near["deliveryRatio"] as Double, 0.0)
        assertTrue((far["pairs"] as Int) > 0)
        listOf("delivered", "deliveryRatio", "deliveredWithinDeadlineRatio", "latencyMs").forEach {
            assertTrue("far.$it", far.containsKey(it))
        }
        assertNotNull(result.metrics["bytesPerDeliveredRecord"])
        @Suppress("UNCHECKED_CAST")
        val relay = result.metrics.getValue("relayBufferPeerBytes") as Map<String, Any?>
        assertTrue(relay.containsKey("p95"))
        assertEquals(0, result.subscribedRecordRemovals)
    }

    @Test
    fun standsToPitReplaysExactlyOnBothRadios() {
        for (radio in listOf(SimRadioConfig.Ideal, SimRadioConfig.Dense())) {
            val first = run(VenueScenario.STANDS_TO_PIT, peerCount = 40, seed = 3L, radio = radio)
            val second = run(VenueScenario.STANDS_TO_PIT, peerCount = 40, seed = 3L, radio = radio)
            assertEquals(radio.name, first.traceHash, second.traceHash)
            assertEquals(radio.name, SimJson.write(first.metrics), SimJson.write(second.metrics))
        }
    }

    companion object {
        /** Subscribers this many hops out get Records without any gradient (hops 0..2 spray, members always accept). */
        const val SPRAY_REACH = 4
    }
}
