package org.frc2713.hawknet.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Subscribers reset the Foreign Hop Count (#80): with [RoutingOptions.subscriberHopReset] on, a subscriber sends its
 * Channel's Records with at most the reset hop count, so the hop limit counts only hops since the last subscriber.
 */
class ForeignHopResetTest {

    private val resetToZero = RoutingOptions(subscriberHopReset = 0)

    @Test
    fun hopLimitCountsOnlyHopsSinceTheLastSubscriber() = runBlocking {
        // sub - non - sub - non - sub with maxHops = 2. P2 stores the Record at hop count 2 (the limit).
        val onP4 = runChain(resetToZero, subscribed = listOf(true, false, true, false, true))
        assertEquals("P2 resets to 0, so P3 stores 1 and P4 stores 2", 2, onP4)
    }

    @Test
    fun withResetOffTheRecordStopsAtTheMiddleSubscriber() = runBlocking {
        val onP4 = runChain(RoutingOptions(), subscribed = listOf(true, false, true, false, true))
        assertNull("v1: P2 holds the Record at the hop limit and cannot pass it on", onP4)
    }

    @Test
    fun sendHopCountResetsOnlySubscribedRecords() {
        val focus = RoutingOptions(subscriberHopReset = HawkNetProtocol.SPRAY_MAX_HOPS + 1)
        assertEquals(3, ManifestReconciler.sendHopCount(7, senderSubscribed = true, routing = focus))
        assertEquals("a publisher's own Records still Spray", 0, ManifestReconciler.sendHopCount(0, senderSubscribed = true, routing = focus))
        assertEquals(2, ManifestReconciler.sendHopCount(2, senderSubscribed = true, routing = focus))
        assertEquals("Relay Buffer copies keep their count", 7, ManifestReconciler.sendHopCount(7, senderSubscribed = false, routing = focus))
        assertEquals(0, ManifestReconciler.sendHopCount(7, senderSubscribed = true, routing = resetToZero))
        assertEquals(7, ManifestReconciler.sendHopCount(7, senderSubscribed = true, routing = RoutingOptions()))
    }

    @Test
    fun hopLimitOverrideAppliesToConfigAndPublishedEnvelopes() = runBlocking {
        val routing = RoutingOptions(hopLimit = 10)
        assertEquals(10, routing.applyTo(RelayBufferConfig()).maxHops)
        assertEquals(RelayBufferConfig(), RoutingOptions().applyTo(RelayBufferConfig()))

        val bus = SimulatedMeshBus()
        val id = PeerIdentity.fromHex("00000080")
        val store = InMemoryMeshLocalStore()
        val engine = MeshEngine(id, store, bus.registerPeer(id.peerIdHex), config = MeshEngineConfig(routing = routing))
        val channel = engine.joinChannel("hop-limit-override", name = "2713")
        val rec = channel.publish(RecordTypes.MATCH_REPORT, """{"match":80}""")
        assertEquals(10, store.getByUuids(listOf(rec.uuid)).single().maxHops)
    }

    @Test
    fun routingFlagsParseAndPrint() {
        assertEquals(RoutingOptions(subscriberHopReset = 3), RoutingOptions.parse("hop-reset"))
        assertEquals(resetToZero, RoutingOptions.parse("hop-reset-0"))
        assertEquals(RoutingOptions(hopLimit = 6), RoutingOptions.parse("hop-limit-6"))
        val all = RoutingOptions.parse("member-sync,hop-reset,hop-limit-10")
        assertEquals(RoutingOptions(memberSyncIgnoresHopLimit = true, subscriberHopReset = 3, hopLimit = 10), all)
        assertEquals("member-sync,hop-reset,hop-limit-10", all.flagNames())
        assertEquals(all, RoutingOptions.parse(all.flagNames()))
        assertThrows(IllegalArgumentException::class.java) { RoutingOptions.parse("hop-limit-99") }
        assertThrows(IllegalArgumentException::class.java) { RoutingOptions.parse("hop-reset-9") }
    }

    /**
     * A chain P0 - P1 - ... with maxHops = 2. P0 publishes; [subscribed] says which Peers join the Channel.
     * Returns the hop count the last Peer stores, or null if it never gets the Record.
     */
    private suspend fun runChain(routing: RoutingOptions, subscribed: List<Boolean>): Int? {
        val bus = SimulatedMeshBus()
        val ids = subscribed.indices.map { PeerIdentity.fromHex("0000008$it") }
        val transports = ids.mapIndexed { i, id -> bus.registerPeer(id.peerIdHex, address = "SIM:$i") }
        for (i in 0 until ids.size - 1) bus.setLink(transports[i].address, transports[i + 1].address, rssi = -50)
        val config = MeshEngineConfig(
            schedulerIntervalMs = 15L,
            stalePeerTimeoutMs = 5_000L,
            syncRetryCooldownMs = 40L,
            digestDebounceMs = 10L,
            sessionTimeoutMs = 5_000L,
            relayBuffer = RelayBufferConfig(maxHops = 2),
            routing = routing,
        )
        val engines = ids.indices.map { i -> MeshEngine(ids[i], InMemoryMeshLocalStore(), transports[i], config = config) }
        try {
            val channels = engines.mapIndexed { i, e -> if (subscribed[i]) e.joinChannel("foreign-hop-reset", name = "2713") else null }
            val rec = channels[0]!!.publish(RecordTypes.MATCH_REPORT, """{"match":80}""", uuid = "80808080-0000-0000-0000-000000000001")
            engines.forEach { it.start() }
            val last = channels.last()!!
            val deadline = System.currentTimeMillis() + if (routing.subscriberHopReset != null) 5_000L else 1_000L
            while (System.currentTimeMillis() < deadline) {
                last.observeRecords().first().singleOrNull { it.uuid == rec.uuid }?.let { return it.hopCount }
                delay(20L)
            }
            return null
        } finally {
            engines.forEach { it.stop() }
        }
    }
}
