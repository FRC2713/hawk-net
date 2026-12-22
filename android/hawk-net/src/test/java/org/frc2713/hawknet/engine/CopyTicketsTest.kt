package org.frc2713.hawknet.engine

import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.RecordEnvelope
import org.junit.Assert.*
import org.junit.Test

class CopyTicketsTest {
    private val key = RecordKey("11".repeat(8), "r")
    private val publisher = CopyTickets().apply { publish(key) }

    @Test
    fun binarySplitsConserveFourTicketsAndStopAtOne() {
        val relay = CopyTickets()
        val share = publisher.outgoing(key, null, null)!!
        assertEquals(2, share)
        relay.received(key, share)
        for (holder in listOf(publisher, relay)) {
            assertEquals(1, holder.outgoing(key, null, null))
            assertNull(holder.outgoing(key, null, null))
        }
        assertNull(CopyTickets().outgoing(key, null, null))
    }

    @Test
    fun routesSuppressSprayAndDirectedCopiesCannotMintTickets() {
        val local = ChannelGradient(2, 80)
        val blind = ChannelManifest.fromUuids(key.channelIdHex, false, emptyList())
        val routed = blind.copy(minHopsToSubscriber = 1, encounterScore = 100)
        assertNull(publisher.outgoing(key, local, blind))
        assertEquals(0, publisher.outgoing(key, local, routed))
        assertEquals(0, publisher.outgoing(key, null, routed))
        assertEquals(0, publisher.outgoing(key, null, blind.copy(isSubscribed = true)))
        assertEquals(2, publisher.outgoing(key, null, blind))
        publisher.retain(emptySet())
        assertNull(publisher.outgoing(key, null, blind))
    }

    @Test
    fun ticketModeReplacesTheHopBasedSprayException() {
        val route = ChannelManifest.fromUuids(key.channelIdHex, false, emptyList(),
            minHopsToSubscriber = 2, encounterScore = 100)
        val strict = FocusSession(FocusMode.STRICT, FocusHistory(), "peer", listOf(route), listOf(route))
        assertTrue(strict.allow(key, 0))
        assertFalse(strict.allow(key, 0, share = 0))
        val blind = FocusSession(FocusMode.STRICT, FocusHistory(), "peer", emptyList(), emptyList())
        assertTrue(blind.allow(key, 5, share = 1))
    }

    @Test
    fun ticketTailIsOptInAndOutsideAad() {
        assertFalse(RoutingOptions().copyTickets)
        assertEquals("copy-tickets", RoutingOptions.parse("copy-tickets").flagNames())
        val v1 = RecordEnvelope(channelId = ByteArray(8), uuid = "r", createdAtMs = 1, payloadBytes = byteArrayOf(7))
        assertEquals(v1, RecordEnvelope.fromWireBytes(v1.toWireBytes()))
        for (n in 0..4) {
            val record = v1.copy(hopCount = 5, copyTickets = n)
            assertArrayEquals(v1.aadBytes(), record.aadBytes())
            val bytes = record.toWireBytes()
            assertEquals(v1.toWireBytes().size + 1, bytes.size)
            assertEquals(record, RecordEnvelope.fromWireBytes(bytes, withTickets = true))
            assertThrows(IllegalArgumentException::class.java) { RecordEnvelope.fromWireBytes(bytes) }
            bytes[v1.aadBytes().size + 1] = 5
            assertThrows(IllegalArgumentException::class.java) { RecordEnvelope.fromWireBytes(bytes, true) }
        }
    }
}
