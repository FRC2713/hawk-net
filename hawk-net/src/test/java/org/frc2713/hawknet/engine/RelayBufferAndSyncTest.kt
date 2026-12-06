package org.frc2713.hawknet.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.RelayBufferConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class RelayBufferAndSyncTest {

    @Test
    fun defaultRelayBufferConfigMatchesSpecGuardrails() {
        val defaults = RelayBufferConfig()
        assertEquals(4L * 1024L * 1024L, defaults.maxTotalBytes)
        assertEquals(512L * 1024L, defaults.maxPerChannelBytes)
        assertEquals(7_200, defaults.foreignTtlSec)
        assertEquals(8, defaults.maxHops)
        assertEquals(64, defaults.maxForeignPullPerSession)
    }

    @Test
    fun relayBufferConfigEnforcesSafeUpperCeilings() {
        val atCeiling = RelayBufferConfig(
            maxTotalBytes = RelayBufferConfig.MAX_TOTAL_BYTES_CEILING,
            maxPerChannelBytes = RelayBufferConfig.MAX_PER_CHANNEL_BYTES_CEILING,
            foreignTtlSec = RelayBufferConfig.MAX_FOREIGN_TTL_SEC_CEILING,
            maxHops = RelayBufferConfig.MAX_HOPS_CEILING,
            maxForeignPullPerSession = RelayBufferConfig.MAX_FOREIGN_PULL_CEILING,
        )
        assertEquals(32L * 1024L * 1024L, atCeiling.maxTotalBytes)
        assertEquals(4L * 1024L * 1024L, atCeiling.maxPerChannelBytes)
        assertEquals(86_400, atCeiling.foreignTtlSec)
        assertEquals(32, atCeiling.maxHops)
        assertEquals(256, atCeiling.maxForeignPullPerSession)

        assertTrue(
            runCatching {
                RelayBufferConfig(maxTotalBytes = RelayBufferConfig.MAX_TOTAL_BYTES_CEILING + 1L)
            }.exceptionOrNull() is IllegalArgumentException,
        )
        assertTrue(
            runCatching {
                RelayBufferConfig(
                    maxTotalBytes = RelayBufferConfig.MAX_TOTAL_BYTES_CEILING,
                    maxPerChannelBytes = RelayBufferConfig.MAX_PER_CHANNEL_BYTES_CEILING + 1L,
                )
            }.exceptionOrNull() is IllegalArgumentException,
        )
        assertTrue(
            runCatching {
                RelayBufferConfig(foreignTtlSec = RelayBufferConfig.MAX_FOREIGN_TTL_SEC_CEILING + 1)
            }.exceptionOrNull() is IllegalArgumentException,
        )
        assertTrue(
            runCatching {
                RelayBufferConfig(maxHops = RelayBufferConfig.MAX_HOPS_CEILING + 1)
            }.exceptionOrNull() is IllegalArgumentException,
        )
        assertTrue(
            runCatching {
                RelayBufferConfig(maxForeignPullPerSession = RelayBufferConfig.MAX_FOREIGN_PULL_CEILING + 1)
            }.exceptionOrNull() is IllegalArgumentException,
        )
    }

    @Test
    fun relayBufferEnforcesPerChannelAndTotalLruCapsWithoutEvictingSubscribedRecords() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()

        val idFlood1 = PeerIdentity.fromHex("00000001")
        val idFlood2 = PeerIdentity.fromHex("00000002")
        val idReceiver = PeerIdentity.fromHex("000000ff")

        val tFlood1 = bus.registerPeer(idFlood1.peerIdHex, address = "SIM:F1")
        val tFlood2 = bus.registerPeer(idFlood2.peerIdHex, address = "SIM:F2")
        val tReceiver = bus.registerPeer(idReceiver.peerIdHex, address = "SIM:R")

        val storeReceiver = InMemoryMeshLocalStore()
        val relayConfig = RelayBufferConfig(
            maxTotalBytes = 10_000L,
            maxPerChannelBytes = 5_000L,
            foreignTtlSec = 7_200,
            maxHops = 8,
            maxForeignPullPerSession = 64,
        )

        val engineF1 = MeshEngine(idFlood1, InMemoryMeshLocalStore(), tFlood1, config = fastTestConfig(), clock = nowMs::get)
        val engineF2 = MeshEngine(idFlood2, InMemoryMeshLocalStore(), tFlood2, config = fastTestConfig(), clock = nowMs::get)
        val engineR = MeshEngine(
            idReceiver,
            storeReceiver,
            tReceiver,
            config = fastTestConfig(relayBuffer = relayConfig),
            clock = nowMs::get,
        )

        try {
            val chSubR = engineR.joinChannel("team-2713-subscribed", name = "2713")
            val chForeign1 = engineF1.joinChannel("team-9001-flood", name = "9001")
            val chForeign2 = engineF2.joinChannel("team-9002-normal", name = "9002")

            // Publish 2 durable subscribed records on R (~1.5 KB each)
            val sub1 = chSubR.publish(RecordTypes.MATCH_REPORT, """{"sub":1,"pad":"${"s".repeat(1400)}"}""", uuid = "00000000-0000-0000-0000-000000000001")
            nowMs.addAndGet(100L)
            val sub2 = chSubR.publish(RecordTypes.MATCH_REPORT, """{"sub":2,"pad":"${"s".repeat(1400)}"}""", uuid = "00000000-0000-0000-0000-000000000002")

            // Peer F2 publishes 3 foreign records (~1.5 KB each = ~4.8 KB, fits within 5 KB per-channel cap)
            val f2Uuids = (1..3).map { idx ->
                nowMs.addAndGet(100L)
                chForeign2.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"f2":$idx,"pad":"${"b".repeat(1400)}"}""",
                    uuid = "22222222-0000-0000-0000-${"%012d".format(idx)}",
                ).uuid
            }

            // Peer F1 floods 8 foreign records (~1.5 KB each = ~13 KB, far exceeding 5 KB per-channel cap)
            val f1Uuids = (1..8).map { idx ->
                nowMs.addAndGet(100L)
                chForeign1.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"f1":$idx,"pad":"${"a".repeat(1400)}"}""",
                    uuid = "11111111-0000-0000-0000-${"%012d".format(idx)}",
                ).uuid
            }

            engineF1.start()
            engineF2.start()
            engineR.start()

            // Wait for R to sync with both F1 and F2
            awaitUntil {
                val all = storeReceiver.getAllEnvelopes()
                all.any { it.channelIdHex == chForeign1.channelIdHex } &&
                    all.any { it.channelIdHex == chForeign2.channelIdHex }
            }
            delay(100L)

            // 1. Subscribed records must NEVER be evicted and must not be marked as relay buffer
            val subRecordsOnR = chSubR.observeRecords().first().map { it.uuid }.toSet()
            assertEquals(setOf(sub1.uuid, sub2.uuid), subRecordsOnR)
            val subEnvelopes = storeReceiver.getEnvelopesByChannel(chSubR.channelIdHex)
            assertTrue(subEnvelopes.all { !it.isRelayBuffer })

            // 2. Foreign channel 1 must be capped at maxPerChannelBytes (5_000L)
            val relayEnvelopes = storeReceiver.getRelayBufferEnvelopes()
            val f1Stored = relayEnvelopes.filter { it.channelIdHex == chForeign1.channelIdHex }
            val f2Stored = relayEnvelopes.filter { it.channelIdHex == chForeign2.channelIdHex }
            val f1Bytes = f1Stored.sumOf { it.wireSizeBytes().toLong() }
            val f2Bytes = f2Stored.sumOf { it.wireSizeBytes().toLong() }
            val totalRelayBytes = relayEnvelopes.sumOf { it.wireSizeBytes().toLong() }

            assertTrue("Foreign channel 1 must be non-empty", f1Stored.isNotEmpty())
            assertTrue("Foreign channel 1 bytes ($f1Bytes) must be <= 5000", f1Bytes <= relayConfig.maxPerChannelBytes)
            assertTrue("Foreign channel 1 must have evicted older records (${f1Stored.size} < ${f1Uuids.size})", f1Stored.size < f1Uuids.size)
            assertTrue("Foreign channel 2 bytes ($f2Bytes) must be <= 5000", f2Bytes <= relayConfig.maxPerChannelBytes)
            assertTrue("Foreign channel 2 must retain records despite F1 flooding", f2Stored.isNotEmpty())
            assertTrue("Total relay buffer bytes ($totalRelayBytes) must be <= 10000", totalRelayBytes <= relayConfig.maxTotalBytes)
            assertFalse("All foreign records must be flagged isRelayBuffer=true", relayEnvelopes.any { !it.isRelayBuffer })
        } finally {
            engineF1.stop()
            engineF2.stop()
            engineR.stop()
        }
    }

    @Test
    fun expiredForeignRecordsArePrunedAndNeverForwardedWhileSubscribedRecordsPersist() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()

        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val idC = PeerIdentity.fromHex("00000003")

        val tA = bus.registerPeer(idA.peerIdHex, address = "SIM:A")
        val tB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")
        val tC = bus.registerPeer(idC.peerIdHex, address = "SIM:C")
        bus.setLink(tA.address, tB.address, rssi = -50)
        bus.setLink(tB.address, tC.address, rssi = -50)

        val storeB = InMemoryMeshLocalStore()
        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), tA, config = fastTestConfig(), clock = nowMs::get)
        val engineB = MeshEngine(idB, storeB, tB, config = fastTestConfig(), clock = nowMs::get)
        val engineC = MeshEngine(idC, InMemoryMeshLocalStore(), tC, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chAOnA = engineA.joinChannel("team-a-ttl", name = "Team A")
            val chBOnB = engineB.joinChannel("team-b-ttl", name = "Team B")
            val chAOnC = engineC.joinChannel("team-a-ttl", name = "Team A")

            val recA = chAOnA.publish(RecordTypes.MATCH_REPORT, """{"team":"A"}""", uuid = "aaaa0000-0000-0000-0000-000000000001")
            val recB = chBOnB.publish(RecordTypes.MATCH_REPORT, """{"team":"B"}""", uuid = "bbbb0000-0000-0000-0000-000000000001")

            engineA.start()
            engineB.start()

            // B receives A's foreign record into its Relay Buffer
            awaitUntil { storeB.getRelayBufferEnvelopes().any { it.uuid == recA.uuid } }

            // A leaves range, and 2 hours + 1 second pass
            engineA.stop()
            nowMs.addAndGet((RelayBufferConfig.DEFAULT_FOREIGN_TTL_SEC + 1) * 1_000L)

            // B must prune the expired foreign record while preserving its own Subscribed record
            awaitUntil { storeB.getRelayBufferEnvelopes().isEmpty() }
            assertEquals(listOf(recB.uuid), chBOnB.observeRecords().first().map { it.uuid })

            // C (Team A) joins range and syncs with B -> must NOT receive expired recA
            engineC.start()
            delay(120L)
            assertTrue("Expired foreign record must never be forwarded", chAOnC.observeRecords().first().isEmpty())
        } finally {
            engineA.stop()
            engineB.stop()
            engineC.stop()
        }
    }

    @Test
    fun foreignPullCapAndAntiLoopSuppressionHoldUntilRemoteDigestChanges() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()

        val idFlood = PeerIdentity.fromHex("00000001")
        val idRelay = PeerIdentity.fromHex("000000ff")
        val tFlood = bus.registerPeer(idFlood.peerIdHex, address = "SIM:FLOOD")
        val tRelay = bus.registerPeer(idRelay.peerIdHex, address = "SIM:RELAY")

        val storeRelay = InMemoryMeshLocalStore()
        val engineFlood = MeshEngine(idFlood, InMemoryMeshLocalStore(), tFlood, config = fastTestConfig(), clock = nowMs::get)
        val engineRelay = MeshEngine(idRelay, storeRelay, tRelay, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chFlood = engineFlood.joinChannel("team-9999-flood", name = "9999")
            val publishedUuids = (1..80).map { idx ->
                nowMs.addAndGet(10L)
                chFlood.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"seq":$idx}""",
                    uuid = "33333333-0000-0000-0000-${"%012d".format(idx)}",
                ).uuid
            }

            engineFlood.start()
            engineRelay.start()

            // Wait for the first sync session to pull the 64 newest foreign records
            awaitUntil { storeRelay.getRelayBufferEnvelopes().size == 64 }

            // Digests remain unequal (64 vs 80), yet re-sync must be suppressed well past retry cooldown (40ms)
            repeat(5) {
                nowMs.addAndGet(200L)
                delay(40L)
            }
            assertEquals("Must not loop when digests differ due to pull cap", 1, tRelay.initiatedSessions)
            assertEquals(64, storeRelay.getRelayBufferEnvelopes().size)

            // Verify the 64 newest records (#17..#80) were pulled
            val expectedNewest64 = publishedUuids.takeLast(64).toSet()
            val actualPulled = storeRelay.getRelayBufferEnvelopes().map { it.uuid }.toSet()
            assertEquals(expectedNewest64, actualPulled)

            // Once remote Peer publishes a new record, its advertised digest changes -> prompt re-sync
            nowMs.addAndGet(10L)
            val rec81 = chFlood.publish(
                RecordTypes.MATCH_REPORT,
                """{"seq":81}""",
                uuid = "33333333-0000-0000-0000-000000000081",
            )
            awaitUntil { storeRelay.getRelayBufferEnvelopes().any { it.uuid == rec81.uuid } }
            repeat(4) {
                nowMs.addAndGet(200L)
                delay(40L)
            }
            assertEquals("Should re-sync once after remote digest changes, then suppress again", 2, tRelay.initiatedSessions)
        } finally {
            engineFlood.stop()
            engineRelay.stop()
        }
    }

    @Test
    fun maxHopsStopsForwardingBeyondConfiguredLimit() = runBlocking {
        val bus = SimulatedMeshBus()
        val id0 = PeerIdentity.fromHex("00000001")
        val id1 = PeerIdentity.fromHex("00000002")
        val id2 = PeerIdentity.fromHex("00000003")
        val id3 = PeerIdentity.fromHex("00000004")

        val t0 = bus.registerPeer(id0.peerIdHex, address = "SIM:0")
        val t1 = bus.registerPeer(id1.peerIdHex, address = "SIM:1")
        val t2 = bus.registerPeer(id2.peerIdHex, address = "SIM:2")
        val t3 = bus.registerPeer(id3.peerIdHex, address = "SIM:3")
        bus.setLink(t0.address, t1.address, rssi = -50)
        bus.setLink(t1.address, t2.address, rssi = -50)
        bus.setLink(t2.address, t3.address, rssi = -50)

        val hopConfig = RelayBufferConfig(maxHops = 2)
        val engine0 = MeshEngine(id0, InMemoryMeshLocalStore(), t0, config = fastTestConfig(hopConfig))
        val engine1 = MeshEngine(id1, InMemoryMeshLocalStore(), t1, config = fastTestConfig(hopConfig))
        val engine2 = MeshEngine(id2, InMemoryMeshLocalStore(), t2, config = fastTestConfig(hopConfig))
        val engine3 = MeshEngine(id3, InMemoryMeshLocalStore(), t3, config = fastTestConfig(hopConfig))

        try {
            val ch0 = engine0.joinChannel("team-2713-hops", name = "2713")
            val ch2 = engine2.joinChannel("team-2713-hops", name = "2713")
            val ch3 = engine3.joinChannel("team-2713-hops", name = "2713")

            val rec = ch0.publish(
                RecordTypes.MATCH_REPORT,
                """{"match":42}""",
                uuid = "44444444-0000-0000-0000-000000000001",
            )

            engine0.start()
            engine1.start()
            engine2.start()
            engine3.start()

            // P2 (2 hops away) receives and decrypts the record at hopCount == 2
            awaitUntil { ch2.observeRecords().first().any { it.uuid == rec.uuid } }
            val onP2 = ch2.observeRecords().first().single { it.uuid == rec.uuid }
            assertEquals(2, onP2.hopCount)

            // P3 (3 hops away) must NEVER receive it because P2 is already at maxHops=2
            delay(200L)
            assertTrue("Record at hopCount >= maxHops must not be forwarded further", ch3.observeRecords().first().isEmpty())
        } finally {
            engine0.stop()
            engine1.stop()
            engine2.stop()
            engine3.stop()
        }
    }

    @Test
    fun syncSessionTransfersMutuallySubscribedChannelsBeforeForeignRelayBuffer() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val bus = SimulatedMeshBus()

        val idSender = PeerIdentity.fromHex("00000001")
        val idReceiver = PeerIdentity.fromHex("000000ff")
        val tSender = bus.registerPeer(idSender.peerIdHex, address = "SIM:S")
        val tReceiver = bus.registerPeer(idReceiver.peerIdHex, address = "SIM:R")

        val receivedOrder = java.util.concurrent.CopyOnWriteArrayList<String>()
        val backingReceiverStore = InMemoryMeshLocalStore()
        val recordingReceiverStore = object : MeshLocalStore by backingReceiverStore {
            override suspend fun insertIgnore(envelope: StoredEnvelope): Boolean {
                val inserted = backingReceiverStore.insertIgnore(envelope)
                if (inserted) receivedOrder.add(envelope.uuid)
                return inserted
            }
        }

        val engineSender = MeshEngine(idSender, InMemoryMeshLocalStore(), tSender, config = fastTestConfig(), clock = nowMs::get)
        val engineReceiver = MeshEngine(idReceiver, recordingReceiverStore, tReceiver, config = fastTestConfig(), clock = nowMs::get)

        try {
            val sharedSender = engineSender.joinChannel("team-2713-shared", name = "2713")
            val sharedReceiver = engineReceiver.joinChannel("team-2713-shared", name = "2713")
            val foreignSender = engineSender.joinChannel("team-8888-foreign", name = "8888")

            // Publish 3 older records on the mutually Subscribed channel
            val subscribedUuids = (1..3).map { idx ->
                nowMs.addAndGet(10L)
                sharedSender.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"sub":$idx}""",
                    uuid = "55555555-0000-0000-0000-${"%012d".format(idx)}",
                ).uuid
            }.toSet()

            // Publish 10 newer records on the foreign channel (even though they are newer, Subscribed must go first!)
            val foreignUuids = (1..10).map { idx ->
                nowMs.addAndGet(10L)
                foreignSender.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"foreign":$idx}""",
                    uuid = "66666666-0000-0000-0000-${"%012d".format(idx)}",
                ).uuid
            }.toSet()

            engineSender.start()
            engineReceiver.start()

            awaitUntil { receivedOrder.size == subscribedUuids.size + foreignUuids.size }

            val firstThree = receivedOrder.take(subscribedUuids.size).toSet()
            assertEquals(
                "All mutually Subscribed records must transfer before any foreign Relay Buffer records",
                subscribedUuids,
                firstThree,
            )
            assertEquals(subscribedUuids, sharedReceiver.observeRecords().first().map { it.uuid }.toSet())
            assertEquals(foreignUuids, backingReceiverStore.getRelayBufferEnvelopes().map { it.uuid }.toSet())
        } finally {
            engineSender.stop()
            engineReceiver.stop()
        }
    }

    @Test
    fun teamAToTeamBToTeamARelayPreservesConfidentialityAndUsesRelayBuffer() = runBlocking {
        val bus = SimulatedMeshBus()
        val idA1 = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val idA2 = PeerIdentity.fromHex("00000003")

        val tA1 = bus.registerPeer(idA1.peerIdHex, address = "SIM:A1")
        val tB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")
        val tA2 = bus.registerPeer(idA2.peerIdHex, address = "SIM:A2")
        bus.setLink(tA1.address, tB.address, rssi = -50)
        bus.setLink(tB.address, tA2.address, rssi = -50)

        val storeB = InMemoryMeshLocalStore()
        val engineA1 = MeshEngine(idA1, InMemoryMeshLocalStore(), tA1, config = fastTestConfig())
        val engineB = MeshEngine(idB, storeB, tB, config = fastTestConfig())
        val engineA2 = MeshEngine(idA2, InMemoryMeshLocalStore(), tA2, config = fastTestConfig())

        try {
            val chA1 = engineA1.createChannel(name = "Team 2713 Private")
            val chA2 = engineA2.joinFromUri(chA1.toInviteUri())
            val chB = engineB.createChannel(name = "Team 9999 Private")

            engineA1.start()
            engineB.start()
            engineA2.start()

            val rec = chA1.publish(
                recordType = RecordTypes.SUPER_SCOUT_NOTE,
                jsonPayload = """{"team":2713,"strategy":"secret-climb-path"}""",
                uuid = "77777777-0000-0000-0000-000000000001",
            )

            awaitUntil { chA2.observeRecords().first().any { it.uuid == rec.uuid } }

            // Team A2 decrypts intact at hopCount=2
            val onA2 = chA2.observeRecords().first().single { it.uuid == rec.uuid }
            assertEquals(2, onA2.hopCount)
            assertEquals(RecordTypes.SUPER_SCOUT_NOTE, onA2.recordType)
            assertEquals(rec.jsonPayload, onA2.jsonPayload)

            // Team B holds the opaque record in its Relay Buffer only, with zero plaintext or team leakage
            assertTrue(chB.observeRecords().first().isEmpty())
            val relayedOnB = storeB.getRelayBufferEnvelopes().single { it.uuid == rec.uuid }
            assertTrue(relayedOnB.isRelayBuffer)
            assertEquals(1, relayedOnB.hopCount)
            val wireStr = String(relayedOnB.toRecordEnvelope().toWireBytes(), Charsets.ISO_8859_1)
            assertFalse("Wire bytes must not leak payload", wireStr.contains("secret-climb-path"))
            assertFalse("Wire bytes must not leak recordType", wireStr.contains(RecordTypes.SUPER_SCOUT_NOTE))
            assertFalse("Wire bytes must not leak team number/name", wireStr.contains("2713"))
            assertFalse("Opaque channelId must not contain team number", relayedOnB.channelIdHex.contains("2713"))
        } finally {
            engineA1.stop()
            engineB.stop()
            engineA2.stop()
        }
    }

    private fun fastTestConfig(relayBuffer: RelayBufferConfig = RelayBufferConfig()) = MeshEngineConfig(
        schedulerIntervalMs = 15L,
        stalePeerTimeoutMs = 5_000L,
        syncRetryCooldownMs = 40L,
        digestDebounceMs = 10L,
        sessionTimeoutMs = 5_000L,
        relayBuffer = relayBuffer,
    )
}
