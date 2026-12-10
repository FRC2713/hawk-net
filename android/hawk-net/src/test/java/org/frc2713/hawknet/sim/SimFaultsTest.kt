package org.frc2713.hawknet.sim

import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.engine.DevicePowerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimFaultsTest {

    /** [peerCount] Peers on one shared Channel; Peer 0 publishes [records] Records at 1 s. */
    private fun sharedChannelVenue(seed: Long, peerCount: Int, faults: SimFaultSchedule, records: Int = 3): Pair<SimVenue, SimVenueChannel> {
        val venue = SimVenue(seed = seed, faults = faults)
        val peers = venue.addPeers(peerCount)
        val channel = venue.channel("team")
        peers.forEach { venue.join(it, channel) }
        repeat(records) { venue.publish(peers[0], channel, atMs = 1_000L + it) }
        venue.startAll()
        return venue to channel
    }

    @Test
    fun restartWithPersistedStoreKeepsRecordsAndWipeLosesThemUntilResync() {
        val faults = SimFaultSchedule(
            SimFault.Churn(SimFault.ChurnMode.RESTART, SimTargets.Peers(1), SimWhen.At(30_000L), downtimeMs = 5_000L),
            SimFault.Churn(SimFault.ChurnMode.WIPE, SimTargets.Peers(2), SimWhen.At(30_000L), downtimeMs = 5_000L),
        )
        val (venue, channel) = sharedChannelVenue(seed = 11L, peerCount = 3, faults = faults)
        venue.use {
            venue.sim.runFor(30_000L)
            assertEquals(listOf(3, 3, 3), venue.recordCounts(channel))

            // Just after the restart, before any Sync Session could run.
            venue.sim.runFor(5_001L)
            val afterRestart = venue.recordCounts(channel)
            assertEquals("restarted Peer keeps its persisted Records", 3, afterRestart[1])
            assertEquals("wiped Peer starts empty", 0, afterRestart[2])

            assertTrue("wiped Peer re-syncs", venue.sim.runUntil(60_000L) { venue.recordCounts(channel) == listOf(3, 3, 3) })
            assertEquals(0, venue.subscribedRecordRemovals)
        }
    }

    private class FaultCounts : SimObserver {
        var framesDropped = 0
        var severed = 0
        var adsLost = 0
        var connectFailures = 0
        override fun onEvent(event: SimEvent) {
            when (event) {
                is SimEvent.FrameDropped -> framesDropped++
                is SimEvent.ConnectionClosed -> if (event.by == -1) severed++
                is SimEvent.AdvertisementLost -> adsLost++
                is SimEvent.ConnectFailed -> connectFailures++
                else -> Unit
            }
        }
    }

    @Test
    fun seededFrameLossAndReorderingStillConverge() {
        val faults = SimFaultSchedule(
            SimFault.FrameLoss(dropProbability = 0.05, reorderProbability = 0.1, reorderDelayMs = 300L, window = SimWindow(0L, 120_000L)),
        )
        val (venue, channel) = sharedChannelVenue(seed = 12L, peerCount = 4, faults = faults, records = 10)
        venue.use {
            val counts = FaultCounts().also { venue.sim.addObserver(it) }
            assertTrue(venue.sim.runUntil(300_000L, stepMs = 1_000L) { venue.allDelivered() })
            assertTrue("frames were dropped", counts.framesDropped > 0)
            assertTrue("frames were reordered", venue.faultRuntime.framesReordered > 0)
        }
    }

    @Test
    fun midSessionDisconnectsSeverLinksButPeersStillConverge() {
        val faults = SimFaultSchedule(
            SimFault.MidSessionDisconnect(probability = 0.5, maxDelayMs = 0L, window = SimWindow(0L, 60_000L)),
        )
        val (venue, channel) = sharedChannelVenue(seed = 13L, peerCount = 4, faults = faults, records = 40)
        venue.use {
            val counts = FaultCounts().also { venue.sim.addObserver(it) }
            assertTrue(venue.sim.runUntil(300_000L, stepMs = 1_000L) { venue.allDelivered() })
            assertTrue("links were severed", counts.severed > 0)
            assertEquals(listOf(40, 40, 40, 40), venue.recordCounts(channel))
        }
    }

    /** Peer 0 publishes one Record at 10 s. */
    private fun lateRecordVenue(seed: Long, faults: SimFaultSchedule): Pair<SimVenue, SimVenueChannel> {
        val venue = SimVenue(seed = seed, faults = faults)
        val peers = venue.addPeers(4)
        val channel = venue.channel("team")
        peers.forEach { venue.join(it, channel) }
        venue.publish(peers[0], channel, atMs = 10_000L)
        venue.startAll()
        return venue to channel
    }

    @Test
    fun partitionBlocksDeliveryAcrossTheCutUntilItHeals() {
        val faults = SimFaultSchedule(
            SimFault.Partition(sideA = SimTargets.Peers(0, 1), at = SimWhen.At(5_000L), healAfterMs = 60_000L),
        )
        val (venue, channel) = lateRecordVenue(seed = 14L, faults = faults)
        venue.use {
            venue.sim.runFor(60_000L)
            assertEquals(listOf(1, 1, 0, 0), venue.recordCounts(channel))
            assertTrue(venue.sim.runUntil(60_000L) { venue.allDelivered() })
            assertTrue("healed at 65 s", venue.sim.nowMs >= 65_000L)
        }
    }

    @Test
    fun interferenceBurstBlocksTheRadioUntilItEnds() {
        val faults = SimFaultSchedule(
            SimFault.InterferenceBurst(at = SimWhen.At(5_000L), durationMs = 40_000L, lossProbability = 1.0),
        )
        val (venue, channel) = lateRecordVenue(seed = 15L, faults = faults)
        venue.use {
            val counts = FaultCounts().also { venue.sim.addObserver(it) }
            venue.sim.runFor(44_000L)
            assertEquals(listOf(1, 0, 0, 0), venue.recordCounts(channel))
            assertTrue("advertisements were lost", counts.adsLost > 0)
            assertTrue(venue.sim.runUntil(60_000L) { venue.allDelivered() })
        }
    }

    @Test
    fun powerStateAndRelayRoleChangesReachTheEngine() {
        val faults = SimFaultSchedule(
            SimFault.PowerStateChange(SimTargets.Peers(1), SimWhen.At(5_000L), DevicePowerState(batteryPercent = 10)),
            SimFault.PowerStateChange(SimTargets.Peers(2), SimWhen.At(5_000L), DevicePowerState(isCharging = true)),
            SimFault.RelayRoleChange(SimTargets.Peers(3), SimWhen.At(5_000L), HawkNetRelayRole.BACKBONE),
        )
        val (venue, _) = lateRecordVenue(seed = 16L, faults = faults)
        venue.use {
            venue.sim.runFor(10_000L)
            val willingness = venue.peers.map { it.engine.stats.value.localRelayWillingness }
            assertEquals(
                listOf(RelayWillingness.NORMAL, RelayWillingness.MINIMAL, RelayWillingness.PREFERRED, RelayWillingness.BACKBONE),
                willingness,
            )
        }
    }

    private fun seededFaultRun(seed: Long): Pair<List<String>, String> {
        val faults = SimFaultSchedule(
            SimFault.FrameLoss(dropProbability = 0.05, reorderProbability = 0.05),
            SimFault.MidSessionDisconnect(probability = 0.2),
            SimFault.Partition(sideA = SimTargets.Fraction(0.5), at = SimWhen.Within(5_000L, 30_000L), healAfterMs = 20_000L),
            SimFault.Churn(SimFault.ChurnMode.STOP_START, SimTargets.Random(1), SimWhen.Within(5_000L, 60_000L), downtimeMs = 10_000L),
            SimFault.Churn(SimFault.ChurnMode.RESTART, SimTargets.Random(1), SimWhen.Within(5_000L, 60_000L), downtimeMs = 10_000L),
            SimFault.Churn(SimFault.ChurnMode.WIPE, SimTargets.Random(1), SimWhen.Within(5_000L, 60_000L), downtimeMs = 10_000L),
            SimFault.InterferenceBurst(at = SimWhen.Within(5_000L, 60_000L), durationMs = 5_000L, lossProbability = 0.5),
            SimFault.PowerStateChange(SimTargets.Random(2), SimWhen.Within(0L, 60_000L), DevicePowerState(batteryPercent = 5)),
            SimFault.RelayRoleChange(SimTargets.Random(1), SimWhen.Within(0L, 60_000L), HawkNetRelayRole.BACKBONE),
        )
        val (venue, _) = sharedChannelVenue(seed = seed, peerCount = 6, faults = faults, records = 5)
        return venue.use {
            venue.sim.runFor(120_000L)
            assertTrue(venue.allDelivered())
            venue.faultRuntime.timeline.toList() to venue.sim.traceHash
        }
    }

    @Test
    fun faultsComeFromTheRunSeedAndReplayExactly() {
        val first = seededFaultRun(seed = 2713L)
        val second = seededFaultRun(seed = 2713L)
        val other = seededFaultRun(seed = 2714L)

        assertTrue(first.first.size >= 10)
        assertEquals(first, second)
        assertNotEquals(first.first, other.first)
    }

    @Test
    fun aScheduleEndsWhenItsLastFaultCanStillBeActive() {
        assertEquals(0L, SimFaultSchedule.NONE.endMs)
        val schedule = SimFaultSchedule(
            SimFault.Partition(SimTargets.Peers(0), SimWhen.At(20_000L), healAfterMs = 60_000L),
            SimFault.Churn(SimFault.ChurnMode.RESTART, SimTargets.Random(1), SimWhen.Within(10_000L, 90_000L), downtimeMs = 5_000L),
            SimFault.FrameLoss(dropProbability = 0.1, window = SimWindow(0L, 70_000L)),
        )
        // The churn may fire as late as 89,999 ms and stays down 5 s.
        assertEquals(94_999L, schedule.endMs)
    }

    @Test
    fun aScheduleWithAFaultThatNeverStopsHasNoEnd() {
        assertNull(SimFaultSchedule(SimFault.FrameLoss(dropProbability = 0.01)).endMs)
        assertNull(SimFaultSchedule(SimFault.MidSessionDisconnect(probability = 0.1)).endMs)
    }
}
