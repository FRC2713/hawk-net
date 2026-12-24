package org.frc2713.hawknet.engine

import org.frc2713.hawknet.incompressiblePad
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.HawkNetStats
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.RelayBufferConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class HawkNetStatsTest {

    @Test
    fun incomingBurstUsesMetadataAndFlushesCountsBeforeDigestDebounce() = runBlocking {
        val bus = SimulatedMeshBus()
        val backing = InMemoryMeshLocalStore()
        val counts = AtomicLong()
        val snapshots = AtomicLong()
        val receiverStore = object : MeshLocalStore by backing {
            override suspend fun getAllEnvelopes(): List<StoredEnvelope> = error("Full payload scan")
            override suspend fun getManifestMetadata(): List<EnvelopeMetadata> {
                snapshots.incrementAndGet()
                return backing.getManifestMetadata()
            }

            override suspend fun countSubscribedRecords(subscribedChannelIds: Set<String>): Int {
                counts.incrementAndGet()
                return backing.countSubscribedRecords(subscribedChannelIds)
            }
        }
        val config = fastTestConfig().copy(digestDebounceMs = 10_000L)
        val sender = MeshEngine(PeerIdentity.fromHex("00000001"), InMemoryMeshLocalStore(),
            bus.registerPeer("00000001", address = "SIM:A"), config = config)
        val receiver = MeshEngine(PeerIdentity.fromHex("00000002"), receiverStore,
            bus.registerPeer("00000002", address = "SIM:B"), config = config)
        try {
            bus.setLink("SIM:A", "SIM:B")
            val channel = sender.createChannel("Stats")
            receiver.joinFromUri(channel.toInviteUri())
            repeat(50) { channel.publish(RecordTypes.MATCH_REPORT, "{}") }
            counts.set(0)
            sender.start()
            receiver.start()
            awaitUntil { receiver.stats.value.subscribedRecordCount == 50 }
            assertTrue(snapshots.get() > 0)
            assertTrue("Unexpected aggregate count: ${counts.get()}", counts.get() < 10)
        } finally {
            sender.close()
            receiver.close()
        }
    }

    @Test
    fun localPublishAndClearUpdateSubscribedRecordCount() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("0000000a")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:A")
        val engineA = MeshEngine(
            identity = idA,
            store = InMemoryMeshLocalStore(),
            transport = transportA,
            config = fastTestConfig(),
            clock = nowMs::get,
        )

        assertEquals(HawkNetStats(), engineA.stats.value)
        assertEquals(RelayBufferConfig.DEFAULT_MAX_TOTAL_BYTES, engineA.stats.value.relayBufferMaxBytes)

        val backboneEngine = MeshEngine(
            identity = PeerIdentity.fromHex("0000000b"),
            store = InMemoryMeshLocalStore(),
            transport = bus.registerPeer("0000000b", address = "SIM:BB"),
            config = fastTestConfig().copy(relayRole = org.frc2713.hawknet.HawkNetRelayRole.BACKBONE),
            clock = nowMs::get,
        )
        assertEquals(RelayBufferConfig.BACKBONE_MAX_TOTAL_BYTES, backboneEngine.stats.value.relayBufferMaxBytes)
        backboneEngine.close()

        val chA = engineA.joinChannel("team-2713-stats", name = "2713")
        assertEquals(0, engineA.stats.value.subscribedRecordCount)

        chA.publish(RecordTypes.MATCH_REPORT, """{"match":1}""")
        chA.publish(RecordTypes.MATCH_REPORT, """{"match":2}""")

        assertEquals(2, engineA.stats.value.subscribedRecordCount)
        assertEquals(0, engineA.stats.value.relayBufferRecordCount)
        assertEquals(0L, engineA.stats.value.relayBufferBytes)
        assertEquals(0L, engineA.stats.value.recordsRelayedForOthers)

        chA.clearLocalRecords()
        assertEquals(0, engineA.stats.value.subscribedRecordCount)
    }

    @Test
    fun nearbyPeersAndSameChannelPeersAreComputedPrivatelyAndExpireWhenStale() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()

        val idA1 = PeerIdentity.fromHex("00000001")
        val idA2 = PeerIdentity.fromHex("00000002")
        val idB = PeerIdentity.fromHex("00000003")

        val tA1 = bus.registerPeer(idA1.peerIdHex, address = "SIM:A1")
        val tA2 = bus.registerPeer(idA2.peerIdHex, address = "SIM:A2")
        val tB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")

        val engineA1 = MeshEngine(idA1, InMemoryMeshLocalStore(), tA1, config = fastTestConfig(), clock = nowMs::get)
        val engineA2 = MeshEngine(idA2, InMemoryMeshLocalStore(), tA2, config = fastTestConfig(), clock = nowMs::get)
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), tB, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chA1 = engineA1.joinChannel("team-2713-alpha", name = "Team 2713 Alpha")
            val chA2 = engineA2.joinChannel("team-2713-alpha", name = "Team 2713 Alpha")
            val chB = engineB.joinChannel("team-9999-other", name = "Team 9999 Other")

            chA1.publish(RecordTypes.MATCH_REPORT, """{"team":2713,"match":1}""")
            chB.publish(RecordTypes.MATCH_REPORT, """{"team":9999,"match":1}""")

            engineA1.start()
            engineA2.start()

            // Wait for A1 and A2 to sync directly first so both exchange Manifests
            awaitUntil {
                engineA1.stats.value.nearbySameChannelPeers == 1 &&
                    engineA2.stats.value.nearbySameChannelPeers == 1
            }

            // Now bring foreign Peer B into the venue
            engineB.start()

            awaitUntil {
                engineA1.stats.value.nearbyPeersTotal == 2 &&
                    engineA2.stats.value.nearbyPeersTotal == 2 &&
                    engineB.stats.value.nearbyPeersTotal == 2
            }

            // B shares no subscribed channel with A1 or A2
            assertEquals(0, engineB.stats.value.nearbySameChannelPeers)
            assertEquals(2, engineB.stats.value.nearbyPeersTotal)

            // Privacy check: BLE advertisements must never contain channel IDs or human channel names
            val adA1 = tA1.lastAdvertisedServiceData!!
            val adA1Hex = adA1.joinToString("") { "%02x".format(it) }
            val adA1Ascii = String(adA1, Charsets.ISO_8859_1)
            assertEquals(12, adA1.size)
            assertTrue("BLE ad must not contain channel ID", !adA1Hex.contains(chA1.channelIdHex))
            assertTrue("BLE ad must not contain team/channel name", !adA1Ascii.contains("2713"))
            assertTrue("BLE ad must not contain channel name", !adA1Ascii.contains("Alpha"))

            // Leaving the shared channel immediately drops nearbySameChannelPeers to 0 on A2
            chA2.leave()
            assertEquals(0, engineA2.stats.value.nearbySameChannelPeers)

            // Peers stop advertising; advancing clock past stalePeerTimeoutMs drops nearbyPeersTotal and nearbySameChannelPeers on A1
            engineA2.stop()
            engineB.stop()
            nowMs.addAndGet(10_000L)
            awaitUntil {
                engineA1.stats.value.nearbyPeersTotal == 0 &&
                    engineA1.stats.value.nearbySameChannelPeers == 0
            }
        } finally {
            engineA1.stop()
            engineA2.stop()
            engineB.stop()
        }
    }

    @Test
    fun multiHopForeignRelayTracksRelayBufferAndRecordsRelayedForOthers() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()

        val idA1 = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val idA2 = PeerIdentity.fromHex("00000003")

        val tA1 = bus.registerPeer(idA1.peerIdHex, address = "SIM:A1")
        val tB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")
        val tA2 = bus.registerPeer(idA2.peerIdHex, address = "SIM:A2")

        // A1 <-> B <-> A2 (no direct link between A1 and A2)
        bus.setLink("SIM:A1", "SIM:B")
        bus.setLink("SIM:B", "SIM:A2")

        val storeB = InMemoryMeshLocalStore()
        val engineA1 = MeshEngine(idA1, InMemoryMeshLocalStore(), tA1, config = fastTestConfig(), clock = nowMs::get)
        val engineB = MeshEngine(idB, storeB, tB, config = fastTestConfig(), clock = nowMs::get)
        val engineA2 = MeshEngine(idA2, InMemoryMeshLocalStore(), tA2, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chA1 = engineA1.joinChannel("team-2713-relay", name = "2713")
            engineB.joinChannel("team-4909-relay", name = "4909")
            val chA2 = engineA2.joinChannel("team-2713-relay", name = "2713")

            chA1.publish(RecordTypes.MATCH_REPORT, """{"team":2713,"match":10}""")
            chA1.publish(RecordTypes.MATCH_REPORT, """{"team":2713,"match":11}""")

            engineA1.start()
            engineB.start()
            engineA2.start()

            // Wait for both records to hop A1 -> B -> A2
            awaitUntil {
                engineA2.stats.value.subscribedRecordCount == 2 &&
                    engineB.stats.value.recordsRelayedForOthers == 2L
            }

            val expectedRelayBytes = storeB.getRelayBufferEnvelopes().sumOf { it.wireSizeBytes().toLong() }
            assertTrue("Relay buffer bytes must be > 0", expectedRelayBytes > 0L)

            val statsB = engineB.stats.value
            assertEquals(2, statsB.nearbyPeersTotal)
            assertEquals(0, statsB.nearbySameChannelPeers)
            assertEquals(0, statsB.subscribedRecordCount)
            assertEquals(2, statsB.relayBufferRecordCount)
            assertEquals(expectedRelayBytes, statsB.relayBufferBytes)
            assertEquals(2L, statsB.recordsRelayedForOthers)

            val statsA1 = engineA1.stats.value
            assertEquals(1, statsA1.nearbyPeersTotal)
            assertEquals(0, statsA1.nearbySameChannelPeers)
            assertEquals(2, statsA1.subscribedRecordCount)
            assertEquals(0, statsA1.relayBufferRecordCount)
            assertEquals(0L, statsA1.relayBufferBytes)
            assertEquals(0L, statsA1.recordsRelayedForOthers)

            val statsA2 = engineA2.stats.value
            assertEquals(1, statsA2.nearbyPeersTotal)
            assertEquals(0, statsA2.nearbySameChannelPeers)
            assertEquals(2, statsA2.subscribedRecordCount)
            assertEquals(0, statsA2.relayBufferRecordCount)
            assertEquals(0L, statsA2.relayBufferBytes)
            assertEquals(0L, statsA2.recordsRelayedForOthers)

            // If B later joins Channel A, buffered records promote to subscribed storage
            engineB.joinChannel("team-2713-relay", name = "2713")
            val statsBAfterJoin = engineB.stats.value
            assertEquals(2, statsBAfterJoin.subscribedRecordCount)
            assertEquals(0, statsBAfterJoin.relayBufferRecordCount)
            assertEquals(0L, statsBAfterJoin.relayBufferBytes)
            assertEquals(2, statsBAfterJoin.nearbySameChannelPeers)
            assertEquals(2L, statsBAfterJoin.recordsRelayedForOthers)
        } finally {
            engineA1.stop()
            engineB.stop()
            engineA2.stop()
        }
    }

    @Test
    fun relayBufferEvictionsAndTtlExpiryAreReflectedInStats() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()

        val idFlood = PeerIdentity.fromHex("00000001")
        val idReceiver = PeerIdentity.fromHex("000000ff")

        val tFlood = bus.registerPeer(idFlood.peerIdHex, address = "SIM:F")
        val tReceiver = bus.registerPeer(idReceiver.peerIdHex, address = "SIM:R")

        val relayConfig = RelayBufferConfig(
            maxTotalBytes = 10_000L,
            maxPerChannelBytes = 5_000L,
            foreignTtlSec = 120,
            maxHops = 8,
            maxForeignPullPerSession = 64,
        )

        val storeReceiver = InMemoryMeshLocalStore()
        val engineF = MeshEngine(idFlood, InMemoryMeshLocalStore(), tFlood, config = fastTestConfig(), clock = nowMs::get)
        val engineR = MeshEngine(
            idReceiver,
            storeReceiver,
            tReceiver,
            config = fastTestConfig(relayBuffer = relayConfig),
            clock = nowMs::get,
        )

        try {
            val chSubR = engineR.joinChannel("team-2713-local", name = "2713")
            val chForeign = engineF.joinChannel("team-9001-flood", name = "9001")

            chSubR.publish(RecordTypes.MATCH_REPORT, """{"sub":1}""")
            chSubR.publish(RecordTypes.MATCH_REPORT, """{"sub":2}""")

            repeat(8) { idx ->
                nowMs.addAndGet(50L)
                chForeign.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"flood":$idx,"pad":"${incompressiblePad(1400)}"}""",
                )
            }

            engineF.start()
            engineR.start()

            // Wait for R to receive and evict foreign records down to per-channel cap
            awaitUntil {
                engineR.stats.value.relayBufferRecordCount > 0 &&
                    engineR.peers.value.any { it.peerIdHex == idFlood.peerIdHex && !it.isSyncing }
            }
            delay(100L)

            val relayEnvelopes = storeReceiver.getRelayBufferEnvelopes()
            val expectedBytes = relayEnvelopes.sumOf { it.wireSizeBytes().toLong() }

            val statsAfterFlood = engineR.stats.value
            assertEquals(2, statsAfterFlood.subscribedRecordCount)
            assertEquals(relayEnvelopes.size, statsAfterFlood.relayBufferRecordCount)
            assertTrue("Eviction must have capped foreign records (< 8)", statsAfterFlood.relayBufferRecordCount in 1..4)
            assertEquals(expectedBytes, statsAfterFlood.relayBufferBytes)
            assertTrue("Relay buffer bytes must stay within per-channel cap", statsAfterFlood.relayBufferBytes <= relayConfig.maxPerChannelBytes)

            // Advance clock past foreignTtlSec (120s) -> scheduler prunes expired foreign records
            nowMs.addAndGet(125_000L)
            awaitUntil {
                engineR.stats.value.relayBufferRecordCount == 0 &&
                    engineR.stats.value.relayBufferBytes == 0L
            }

            // Subscribed records remain untouched after foreign TTL expiry
            assertEquals(2, engineR.stats.value.subscribedRecordCount)
        } finally {
            engineF.stop()
            engineR.stop()
        }
    }

    private fun fastTestConfig(relayBuffer: RelayBufferConfig = RelayBufferConfig()) = MeshEngineConfig(
        schedulerIntervalMs = 20L,
        stalePeerTimeoutMs = 5_000L,
        syncRetryCooldownMs = 40L,
        digestDebounceMs = 15L,
        sessionTimeoutMs = 10_000L,
        relayBuffer = relayBuffer,
    )

    private suspend fun awaitUntil(timeoutMs: Long = 5_000L, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(15L)
        }
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", condition())
    }
}
