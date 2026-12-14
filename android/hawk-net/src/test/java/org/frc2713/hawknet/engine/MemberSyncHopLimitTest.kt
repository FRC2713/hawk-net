package org.frc2713.hawknet.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Member Sync ignores the hop limit (#79): with [RoutingOptions.memberSyncIgnoresHopLimit] on, a Record moves
 * between two subscribers of its Channel at any hop count, while Foreign Carriage keeps the hop limit.
 */
class MemberSyncHopLimitTest {

    private val memberSync = RoutingOptions(memberSyncIgnoresHopLimit = true)
    private val channelId = "0123456789abcdef"

    @Test
    fun subscriberPassesHopLimitRecordToFellowSubscriber() = runBlocking {
        val onP3 = runChain(routing = memberSync, subscribed = listOf(true, true, true, true))
        assertEquals("P3 gets the Record one hop past maxHops=2", 3, onP3.subscribedHopCount)
    }

    @Test
    fun withOptionOffSubscribersStillStopAtHopLimit() = runBlocking {
        val onP3 = runChain(routing = RoutingOptions(), subscribed = listOf(true, true, true, true))
        assertEquals("v1: a subscriber at maxHops cannot serve a fellow subscriber", null, onP3.subscribedHopCount)
    }

    @Test
    fun nonMemberStillRefusesHopLimitRecord() = runBlocking {
        // P2 is the last subscriber and holds the Record at hopCount 2 (= maxHops). P3 is not subscribed.
        val onP3 = runChain(routing = memberSync, subscribed = listOf(true, true, true, false))
        assertEquals(null, onP3.subscribedHopCount)
        assertFalse("A non-member must not carry a Record at the hop limit", onP3.heldAnyCopy)
    }

    @Test
    fun serveRuleAppliesOnlyToSubscribedRecordsForSubscribedRemotes() {
        val config = RelayBufferConfig(maxHops = 2)
        val now = 1_000_000L
        val subscribedAtLimit = stored(hopCount = 2, isRelayBuffer = false)
        val relayAtLimit = stored(hopCount = 2, isRelayBuffer = true)
        val remoteMember = listOf(ChannelManifest.fromUuids(channelId, isSubscribed = true, uuids = emptyList()))
        val remoteNonMember = listOf(
            ChannelManifest.fromUuids(
                channelId,
                isSubscribed = false,
                uuids = emptyList(),
                minHopsToSubscriber = 1,
                encounterScore = 200,
            ),
        )

        fun serves(env: StoredEnvelope, remote: List<ChannelManifest>, routing: RoutingOptions) =
            ManifestReconciler.isForwardableToRemote(env, remote, now, config, routing)

        assertTrue(serves(subscribedAtLimit, remoteMember, memberSync))
        assertFalse(serves(subscribedAtLimit, remoteMember, RoutingOptions()))
        assertFalse(serves(subscribedAtLimit, remoteNonMember, memberSync))
        assertFalse(serves(relayAtLimit, remoteMember, memberSync))
        assertFalse(serves(subscribedAtLimit, emptyList(), memberSync))
    }

    @Test
    fun receiptRuleSkipsHopLimitOnlyForSubscribedReceivers() {
        assertFalse(ManifestReconciler.checksHopLimitOnReceipt(receiverSubscribed = true, routing = memberSync))
        assertTrue(ManifestReconciler.checksHopLimitOnReceipt(receiverSubscribed = false, routing = memberSync))
        assertTrue(ManifestReconciler.checksHopLimitOnReceipt(receiverSubscribed = true, routing = RoutingOptions()))
    }

    @Test
    fun routingFlagsParseAndPrint() {
        assertEquals(RoutingOptions(), RoutingOptions.parse(null))
        assertEquals(RoutingOptions(), RoutingOptions.parse("none"))
        assertEquals(memberSync, RoutingOptions.parse("member-sync"))
        assertEquals("none", RoutingOptions().flagNames())
        assertEquals("member-sync", memberSync.flagNames())
        assertThrows(IllegalArgumentException::class.java) { RoutingOptions.parse("teleport") }
    }

    private class ChainResult(val subscribedHopCount: Int?, val heldAnyCopy: Boolean)

    /**
     * A 4-Peer chain P0 - P1 - P2 - P3 with maxHops = 2. P0 publishes; [subscribed] says which Peers join the
     * Channel. Returns what P3 ends up holding.
     */
    private suspend fun runChain(routing: RoutingOptions, subscribed: List<Boolean>): ChainResult {
        val bus = SimulatedMeshBus()
        val ids = (1..4).map { PeerIdentity.fromHex("0000000$it") }
        val transports = ids.mapIndexed { i, id -> bus.registerPeer(id.peerIdHex, address = "SIM:$i") }
        for (i in 0 until 3) bus.setLink(transports[i].address, transports[i + 1].address, rssi = -50)
        val config = fastTestConfig(routing)
        val stores = ids.map { InMemoryMeshLocalStore() }
        val engines = ids.indices.map { i -> MeshEngine(ids[i], stores[i], transports[i], config = config) }
        try {
            val channels = engines.mapIndexed { i, e -> if (subscribed[i]) e.joinChannel("member-sync-hops", name = "2713") else null }
            val rec = channels[0]!!.publish(RecordTypes.MATCH_REPORT, """{"match":79}""", uuid = "79797979-0000-0000-0000-000000000001")
            engines.forEach { it.start() }

            awaitUntil { channels[2]?.observeRecords()?.first()?.any { it.uuid == rec.uuid } ?: true }
            val p3Channel = channels[3]
            if (p3Channel != null && routing.memberSyncIgnoresHopLimit) {
                awaitUntil { p3Channel.observeRecords().first().any { it.uuid == rec.uuid } }
            } else {
                delay(300L)
            }
            val onP3 = p3Channel?.observeRecords()?.first()?.singleOrNull { it.uuid == rec.uuid }
            val held = stores[3].getAllRecordKeys().any { it.key.uuid == rec.uuid }
            return ChainResult(onP3?.hopCount, held)
        } finally {
            engines.forEach { it.stop() }
        }
    }

    private fun stored(hopCount: Int, isRelayBuffer: Boolean) = StoredEnvelope(
        uuid = "79797979-0000-0000-0000-000000000002",
        channelIdHex = channelId,
        protocolVersion = HawkNetProtocol.PROTOCOL_VERSION,
        flags = 0,
        createdAtMs = 999_000L,
        ttlSec = HawkNetProtocol.DEFAULT_TTL_SEC,
        hopCount = hopCount,
        maxHops = HawkNetProtocol.DEFAULT_MAX_HOPS,
        payloadBytes = ByteArray(40),
        receivedAtMs = 999_500L,
        isRelayBuffer = isRelayBuffer,
    )

    private fun fastTestConfig(routing: RoutingOptions) = MeshEngineConfig(
        schedulerIntervalMs = 15L,
        stalePeerTimeoutMs = 5_000L,
        syncRetryCooldownMs = 40L,
        digestDebounceMs = 10L,
        sessionTimeoutMs = 5_000L,
        relayBuffer = RelayBufferConfig(maxHops = 2),
        routing = routing,
    )

    private suspend fun awaitUntil(timeoutMs: Long = 5_000L, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(20L)
        }
        throw AssertionError("Condition not met within ${timeoutMs}ms")
    }
}
