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
}
