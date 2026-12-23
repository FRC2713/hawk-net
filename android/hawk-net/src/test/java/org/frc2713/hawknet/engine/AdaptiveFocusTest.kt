package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.*
import org.junit.Test

class AdaptiveFocusTest {
    private val tracker = PeerTracker("00000001")

    private fun see(id: String, now: Long) {
        tracker.onAdvertisement(id, id, -60, "other", RelayWillingness.NORMAL, "ours", now)
    }

    private fun mode(now: Long) = tracker.focusMode(FocusMode.ADAPTIVE, now)

    @Test
    fun onlyNewContactsAfterDiscoveryOpenTheFallbackWindow() {
        see("00000002", 0)
        see("00000003", 24_999)
        see("00000002", 25_000)
        assertEquals(FocusMode.STRICT, mode(25_000))
        see("00000004", 25_001)
        assertEquals(FocusMode.RANKED, mode(25_001))
        see("00000004", 324_000)
        assertEquals(FocusMode.RANKED, mode(325_000))
        assertEquals(FocusMode.STRICT, mode(325_001))
    }

    @Test
    fun rediscoveryExtendsWindowAndClearRestartsDiscovery() {
        see("00000002", 0)
        see("00000003", 30_000)
        tracker.pruneStale(10_000)
        see("00000002", 50_000)
        assertEquals(FocusMode.RANKED, mode(340_000))
        assertEquals(FocusMode.STRICT, tracker.focusMode(FocusMode.STRICT, 100_000))
        tracker.clear()
        see("00000004", 350_000)
        assertEquals(FocusMode.STRICT, mode(350_000))
        assertEquals(FocusMode.RANKED, tracker.focusMode(FocusMode.RANKED, 350_000))
        assertEquals(FocusMode.OFF, tracker.focusMode(FocusMode.OFF, 350_000))
        assertEquals("focus-adaptive", RoutingOptions.parse("focus-adaptive").flagNames())
    }

    @Test
    fun healthyFirstContactRanksBetweenMembersAndRepeatRelays() {
        val (knownId, freshId) = (2..100).map { "%08x".format(it) }
            .filter { HawkNetProtocol.shouldInitiate("00000001", it) }
        see(knownId, 0)
        see(freshId, 30_000)
        tracker[knownId]!!.lastCompletedMs = 10_000
        fun candidates(mode: FocusMode) = tracker.syncCandidates(
            "ours", emptySet(), RelayWillingness.NORMAL, MeshEngineConfig(routing = RoutingOptions(focus = mode)), 31_000,
        )
        assertTrue(candidates(FocusMode.STRICT).none { it.preferFirstContact })
        val scorer = LinkQualityCandidateScorer()
        val adaptive = candidates(FocusMode.ADAPTIVE).associateBy { it.peerIdHex }
        val known = adaptive.getValue(knownId).copy(rssi = -40)
        val fresh = adaptive.getValue(freshId).copy(rssi = -70)
        assertFalse(known.preferFirstContact)
        assertTrue(fresh.preferFirstContact)
        assertEquals(fresh, scorer.selectBest(listOf(known, fresh)))
        val member = known.copy(sharesSubscribedChannel = true)
        assertEquals(member, scorer.selectBest(listOf(member, fresh)))
        assertEquals(known, scorer.selectBest(listOf(known, fresh.copy(linkHealth = PeerLinkHealth(1)))))
    }

    @Test
    fun reservedModeUsesDiscoveryTimeAndTheAdaptiveWindow() {
        val routing = RoutingOptions.parse("focus-reserved")
        assertEquals("focus-reserved", routing.flagNames())
        see("00000002", 1)
        assertEquals(FocusMode.STRICT, tracker.focusMode(routing.focus, 20_000))
        see("00000003", 30_000)
        see("00000003", 50_000)
        assertEquals(30_000L, tracker["00000003"]!!.firstSeenMs)
        assertEquals(FocusMode.RESERVED, tracker.focusMode(routing.focus, 50_000))
        assertEquals(FocusMode.STRICT, tracker.focusMode(routing.focus, 330_000))
    }
}
