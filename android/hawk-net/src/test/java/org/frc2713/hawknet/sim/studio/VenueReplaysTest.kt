package org.frc2713.hawknet.sim.studio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VenueReplaysTest {
    @Test
    fun `a bigger crowd is the smaller crowd plus more phones`() {
        val all = VenueReplays.scene(VenueReplays.RELAYS.last(), 1).peers
        for (relays in VenueReplays.RELAYS) {
            val peers = VenueReplays.scene(relays, 1).peers
            assertEquals(VenueReplays.TEAMS * 4 + relays, peers.size)
            assertEquals(all.take(peers.size), peers)
        }
    }

    @Test
    fun `a recording repeats for its seed and only hands over reports the sender holds`() {
        val recording = VenueReplays.record(5, 1)
        assertEquals(recording.toString(), VenueReplays.record(5, 1).toString())

        val reports = recording.getJSONArray("reports")
        assertEquals(VenueReplays.TEAMS, reports.length())
        val holders = List(reports.length()) { hashSetOf(reports.getJSONArray(it).getInt(2)) }
        val handOffs = recording.getJSONArray("handOffs")
        assertTrue(handOffs.length() > 0)
        var last = 0L
        for (i in 0 until handOffs.length()) {
            val h = handOffs.getJSONArray(i)
            assertTrue("hand-offs are in time order", h.getLong(0) >= last)
            last = h.getLong(0)
            assertTrue("hand-off $h comes from a holder", h.getInt(2) in holders[h.getInt(1)])
            holders[h.getInt(1)].add(h.getInt(3))
        }
    }
}
