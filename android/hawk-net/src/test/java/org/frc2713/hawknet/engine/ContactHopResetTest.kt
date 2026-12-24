package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.ChannelManifest
import org.junit.Assert.*
import org.junit.Test

class ContactHopResetTest {
    private val channel = "0102030405060708"
    private val reset = RoutingOptions.parse("contact-reset")
    private val skip = RoutingOptions.parse("skip-last-hop")

    private fun stored(hops: Int, maxHops: Int = 8, relay: Boolean = true) = StoredEnvelope(
        uuid = "record", channelIdHex = channel, protocolVersion = 1, flags = 0, createdAtMs = 0L, ttlSec = 3_600,
        hopCount = hops, maxHops = maxHops, payloadBytes = ByteArray(28), receivedAtMs = 100L, isRelayBuffer = relay,
    )

    private fun remote(subscribed: Boolean) =
        listOf(ChannelManifest.fromUuids(channel, subscribed, emptyList(), minHopsToSubscriber = 1, encounterScore = 200))

    private fun forwardable(env: StoredEnvelope, subscribed: Boolean, routing: RoutingOptions, firstSeenMs: Long? = null) =
        ManifestReconciler.isForwardableToRemote(env, remote(subscribed), 200L, RelayBufferConfig(), routing, firstSeenMs)

    @Test
    fun onlyAPeerFirstSeenAfterTheRecordArrivedResetsTheHopCount() {
        fun hops(stored: Int, firstSeen: Long?, routing: RoutingOptions = reset) =
            ManifestReconciler.forSending(stored(stored), routing, firstSeen).hopCount
        assertEquals(3, hops(7, 101))
        assertEquals("a lower count is kept", 2, hops(2, 101))
        assertEquals("known before the Record arrived", 7, hops(7, 100))
        assertEquals("discovery time unknown", 7, hops(7, null))
        assertEquals("off by default", 7, hops(7, 101, RoutingOptions()))
    }

    @Test
    fun aNewContactDoesNotReviveAnExpiredRecord() {
        assertTrue(forwardable(stored(7), subscribed = false, routing = reset, firstSeenMs = 101))
        val expired = ManifestReconciler.isForwardableToRemote(
            stored(7), remote(false), 3_700_000L, RelayBufferConfig(), reset, 101L,
        )
        assertFalse(expired)
    }

    @Test
    fun lastHopGoesOnlyToSubscribers() {
        assertFalse(forwardable(stored(7), subscribed = false, routing = skip))
        assertTrue(forwardable(stored(7), subscribed = true, routing = skip))
        assertTrue(forwardable(stored(6), subscribed = false, routing = skip))
        assertTrue("off by default", forwardable(stored(7), subscribed = false, routing = RoutingOptions()))
        assertTrue("the Envelope's own limit decides", forwardable(stored(7, maxHops = 10), subscribed = false, routing = skip))
    }

    @Test
    fun resetAppliesBeforeTheLastHopCheck() {
        val both = RoutingOptions.parse("skip-last-hop,contact-reset")
        assertTrue(forwardable(stored(7), subscribed = false, routing = both, firstSeenMs = 101))
        assertFalse(forwardable(stored(7), subscribed = false, routing = both, firstSeenMs = 99))
        assertEquals("contact-reset,skip-last-hop", both.flagNames())
        assertEquals(both, RoutingOptions.parse(both.flagNames()))
    }
}
