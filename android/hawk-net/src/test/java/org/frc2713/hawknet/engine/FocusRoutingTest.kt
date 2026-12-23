package org.frc2713.hawknet.engine

import org.frc2713.hawknet.protocol.ChannelManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusRoutingTest {
    private val a = "a".repeat(16)
    private val b = "b".repeat(16)
    private val c = "c".repeat(16)
    private val history = FocusHistory()
    private val key = RecordKey(a, "one")

    private fun channel(id: String, hops: Int) = ChannelManifest.fromUuids(
        id, hops == 0, listOf(id), minHopsToSubscriber = hops, encounterScore = 100,
    )

    private fun session(peer: String, distance: Int = 2, mode: FocusMode = FocusMode.RANKED) =
        FocusSession(mode, history, peer, listOf(channel(a, 2)), listOf(channel(a, distance)))

    @Test
    fun progressPrecedesEncounterScoreBeforePullCapAndSubscriberStaysFirst() {
        val local = listOf(channel(a, 2), channel(b, 1), channel(c, 0))
        val remote = listOf(channel(a, 2), channel(b, 3), channel(c, 1))
        val focus = FocusSession(FocusMode.RANKED, history, "holder", local, remote)
        fun want(policy: FocusSession?) = ManifestReconciler.computeWantedUuids(
            setOf(c), emptySet(), emptySet(), remote, 1, mapOf(a to 255, b to 1), policy,
        )
        assertEquals(listOf(c, a), want(null))
        assertEquals(listOf(c, b), want(focus))
        val sender = FocusSession(FocusMode.RANKED, history, "receiver", remote, local)
        assertEquals(listOf(c, b, a), listOf(a, b, c).sortedBy(sender::priority))
    }

    @Test
    fun threeDistinctRecipientsPerRecordWithProgressAndSubscriberExemptions() {
        for (peer in listOf("1", "2", "1", "3")) {
            val exchange = session(peer)
            assertTrue(exchange.allow(key, 3))
            exchange.sent(key)
        }
        assertFalse(session("4").allow(key, 3))
        assertTrue(session("4", 1).allow(key, 3))
        assertTrue(session("5", 0).allow(key, 3))
        assertTrue(session("6").allow(key, 2))
        assertTrue(session("7").allow(RecordKey(b, "one"), 3))
        assertTrue(session("8").allow(RecordKey(a, "two"), 3))
        history.retain(emptySet())
        assertTrue(session("4").allow(key, 3))
    }

    @Test
    fun concurrentReservationsCountAndFailedTransfersReleaseSlots() {
        val sessions = (1..3).map { session(it.toString()) }
        sessions.forEach { assertTrue(it.allow(key, 3)) }
        assertFalse(session("4").allow(key, 3))
        sessions.first().finish(sent = false)
        assertTrue(session("4").allow(key, 3))
    }

    @Test
    fun strictFiltersOnlyNonProgressFocusAndFlagsReplay() {
        assertEquals(FocusMode.OFF, RoutingOptions().focus)
        for (flags in listOf("focus-strict", "member-sync,hop-reset,focus-ranked")) {
            assertEquals(flags, RoutingOptions.parse(flags).flagNames())
        }
        val strict = session("1", mode = FocusMode.STRICT)
        assertFalse(strict.allow(key, 3))
        assertTrue(strict.allow(key, 2))
        assertTrue(session("2", 1, FocusMode.STRICT).allow(key, 3))
    }

    @Test
    fun lastFallbackRequiresLaterDiscoveryAndStillCountsPendingReservations() {
        fun contact(id: String, firstSeen: Long?, hops: Int = 2) = FocusSession(
            FocusMode.RESERVED, history, id, listOf(channel(a, 2)), listOf(channel(a, hops)), firstSeen,
        )
        fun FocusSession.send() = allow(key, 3, share = 0, receivedAtMs = 100L)
        for (id in listOf("1", "2")) {
            val current = contact(id, 50)
            assertTrue(current.send())
            current.sent(key)
        }
        assertTrue(contact("1", 50).send())
        assertFalse(contact("3", 100).send())
        assertFalse(contact("4", null).send())
        val pending = contact("5", 101)
        assertTrue(pending.send())
        assertFalse(contact("6", 110).send())
        pending.finish(sent = false)
        val later = contact("6", 110)
        assertTrue(later.send())
        later.sent(key)
        assertFalse(contact("7", 120).send())
        assertTrue(contact("8", 50, hops = 1).send())
        assertTrue(contact("9", 50, hops = 0).send())
        assertTrue(contact("10", 50).allow(key, 3, share = 1, receivedAtMs = 100))
    }

    @Test
    fun subscribedHolderKeepsAllThreeFallbackSlotsForKnownNeighbours() {
        for (i in 1..4) {
            val current = FocusSession(
                FocusMode.RESERVED, history, "peer$i",
                listOf(channel(a, 2), channel(b, 0)), listOf(channel(a, 2)), firstSeenMs = 10,
            )
            assertEquals(i <= 3, current.allow(key, 3, share = 0, receivedAtMs = 100))
            current.sent(key)
        }
    }
}
