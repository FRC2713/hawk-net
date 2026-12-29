package org.frc2713.hawknet.engine

import org.frc2713.hawknet.incompressiblePad
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordPlaintext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class RelayBufferAndSyncTest {

    @Test
    fun rejectedAdmissionReportsExpiredDeletion() = runBlocking {
        val store = InMemoryMeshLocalStore()
        val live = StoredEnvelope("a", "high", 1, 0, 1000L, 60, 1, 8, ByteArray(100), 1000L, true)
        val expired = live.copy(uuid = "b", ttlSec = 1, payloadBytes = ByteArray(1))
        store.insertIgnore(live)
        store.insertIgnore(expired)
        val cap = (live.wireSizeBytes() + expired.wireSizeBytes()).toLong()
        val manager = RelayBufferManager(store, RelayBufferConfig(cap, cap)) { id, _ ->
            if (id == "high") 100 else 0
        }
        val result = manager.storeForeignEnvelope(live.copy(channelIdHex = "low"), 3000L)
        assertFalse(result.inserted)
        assertTrue(result.changed)
        assertEquals(listOf("a"), store.getAllUuidsSorted())
    }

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
            val sub1 = chSubR.publish(RecordTypes.MATCH_REPORT, """{"sub":1,"pad":"${incompressiblePad(1400)}"}""", uuid = "00000000-0000-0000-0000-000000000001")
            nowMs.addAndGet(100L)
            val sub2 = chSubR.publish(RecordTypes.MATCH_REPORT, """{"sub":2,"pad":"${incompressiblePad(1400)}"}""", uuid = "00000000-0000-0000-0000-000000000002")

            // Peer F2 publishes 3 foreign records (~1.5 KB each = ~4.8 KB, fits within 5 KB per-channel cap)
            val f2Uuids = (1..3).map { idx ->
                nowMs.addAndGet(100L)
                chForeign2.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"f2":$idx,"pad":"${incompressiblePad(1400)}"}""",
                    uuid = "22222222-0000-0000-0000-${"%012d".format(idx)}",
                ).uuid
            }

            // Peer F1 floods 8 foreign records (~1.5 KB each = ~13 KB, far exceeding 5 KB per-channel cap)
            val f1Uuids = (1..8).map { idx ->
                nowMs.addAndGet(100L)
                chForeign1.publish(
                    RecordTypes.MATCH_REPORT,
                    """{"f1":$idx,"pad":"${incompressiblePad(1400)}"}""",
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
            val chAOnA = engineA.joinChannel("team-a-ttl-passphrase", name = "Team A")
            val chBOnB = engineB.joinChannel("team-b-ttl-passphrase", name = "Team B")
            val chAOnC = engineC.joinChannel("team-a-ttl-passphrase", name = "Team A")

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

    @Test
    fun encounterTableAppliesDirectTransitiveUpdates15MinHalfLifeDecayPruningAnd128EntryCap() {
        val table = EncounterTable()
        var nowMs = 1_000_000L
        val chDirect = "0000000000000001"
        val chTransitive = "0000000000000002"
        val chLocalSub = "0000000000000003"

        // Direct subscriber encounter: P_new = 0 + 1 * 0.75 = 0.75 -> 191, minHops = 1
        // Transitive encounter (remote minHops=2, score=200): P_new = (200/255)*0.5 -> 100, minHops = 3
        // Local subscribed channel must be ignored in foreign encounter table
        table.recordRemoteManifest(
            remoteManifest = listOf(
                ChannelManifest.fromUuids(chDirect, isSubscribed = true, uuids = emptyList()),
                ChannelManifest.fromUuids(
                    chTransitive,
                    isSubscribed = false,
                    uuids = emptyList(),
                    minHopsToSubscriber = 2,
                    encounterScore = 200,
                ),
                ChannelManifest.fromUuids(chLocalSub, isSubscribed = true, uuids = emptyList()),
            ),
            localSubscribedChannelIds = setOf(chLocalSub),
            nowMs = nowMs,
        )

        val direct = table.gradientFor(chDirect, nowMs)!!
        assertEquals(1, direct.minHopsToSubscriber)
        assertEquals(191, direct.encounterScore)

        val transitive = table.gradientFor(chTransitive, nowMs)!!
        assertEquals(3, transitive.minHopsToSubscriber)
        assertEquals(100, transitive.encounterScore)

        assertEquals(0, table.scoreFor(chLocalSub, nowMs))
        assertEquals(2, table.size(nowMs))

        // Advance virtual clock by 15 minutes (1 half-life): 191 -> ~96, 100 -> ~50
        nowMs += EncounterTable.HALF_LIFE_MS
        assertEquals(96, table.scoreFor(chDirect, nowMs))
        assertEquals(50, table.scoreFor(chTransitive, nowMs))

        // Advance another 75 minutes (total 90 min = 6 half-lives): 191 * 0.5^6 = 2.98 < 5 -> pruned
        nowMs += 5 * EncounterTable.HALF_LIFE_MS
        assertEquals(0, table.scoreFor(chDirect, nowMs))
        assertEquals(0, table.scoreFor(chTransitive, nowMs))
        assertFalse(table.hasPositiveGradient(chDirect, nowMs))
        assertEquals(0, table.size(nowMs))

        // Inserting 200 foreign channels caps the table at 128, keeping highest-score entries
        val many = (1..200).map { idx ->
            val id = "%016x".format(idx)
            // First 72 have lower transitive scores; last 128 have higher scores
            val remoteScore = if (idx <= 72) 40 else 240
            ChannelManifest.fromUuids(
                channelIdHex = id,
                isSubscribed = false,
                uuids = emptyList(),
                minHopsToSubscriber = 1,
                encounterScore = remoteScore,
            )
        }
        table.recordRemoteManifest(many, localSubscribedChannelIds = emptySet(), nowMs = nowMs)
        assertEquals(EncounterTable.MAX_ENTRIES, table.size(nowMs))
        // Lowest-score channels (1..72) were evicted; highest-score channels (73..200) survived
        assertEquals(0, table.scoreFor("%016x".format(1), nowMs))
        assertEquals(120, table.scoreFor("%016x".format(200), nowMs))
    }

    @Test
    fun encounterTableEvictsOldestEncounteredEntryWhenScoresTie() {
        val table = EncounterTable()
        val t1 = 1_000_000L
        val oldestChannel = "ffffffffffffffff" // Lexicographically largest, so key tie-breaker would spare it

        // At t1: oldestChannel gets transitive score (200 / 255) * 0.5 * 255 = 100.0
        table.recordRemoteManifest(
            remoteManifest = listOf(
                ChannelManifest.fromUuids(
                    channelIdHex = oldestChannel,
                    isSubscribed = false,
                    uuids = emptyList(),
                    minHopsToSubscriber = 1,
                    encounterScore = 200,
                ),
            ),
            localSubscribedChannelIds = emptySet(),
            nowMs = t1,
        )

        // Exactly 1 half-life later (t2): oldestChannel decays to exactly 50.0.
        // Insert 128 newer channels (0000..0001 to 0000..0080) each with score (100 / 255) * 0.5 * 255 = 50.0.
        val t2 = t1 + EncounterTable.HALF_LIFE_MS
        val newerChannels = (1..EncounterTable.MAX_ENTRIES).map { idx ->
            ChannelManifest.fromUuids(
                channelIdHex = "%016x".format(idx),
                isSubscribed = false,
                uuids = emptyList(),
                minHopsToSubscriber = 1,
                encounterScore = 100,
            )
        }
        table.recordRemoteManifest(
            remoteManifest = newerChannels,
            localSubscribedChannelIds = emptySet(),
            nowMs = t2,
        )

        assertEquals(EncounterTable.MAX_ENTRIES, table.size(t2))
        assertEquals(
            "Oldest-encountered entry must be evicted first when scores are equal",
            0,
            table.scoreFor(oldestChannel, t2),
        )
        assertEquals(
            "Newer equal-score entry with smaller lexicographical key must survive",
            50,
            table.scoreFor("%016x".format(1), t2),
        )
    }

    @Test
    fun coldStartSprayRelaysHopZeroForeignRecordTwoHopsWithZeroEncounterScore() = runBlocking {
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

        val storeA = InMemoryMeshLocalStore()
        val storeB = InMemoryMeshLocalStore()
        val storeC = InMemoryMeshLocalStore()

        val engineA = MeshEngine(idA, storeA, tA, config = fastTestConfig(), clock = nowMs::get)
        val engineB = MeshEngine(idB, storeB, tB, config = fastTestConfig(), clock = nowMs::get)
        val engineC = MeshEngine(idC, storeC, tC, config = fastTestConfig(), clock = nowMs::get)

        try {
            // None of A, B, C are subscribed to foreignKey (so all have encounterScore == 0)
            val foreignKey = HawkNetCrypto.generateChannelKey()
            val foreignChannelId = HawkNetCrypto.deriveChannelId(foreignKey)
            val recUuid = "aaaaaaaa-1111-2222-3333-000000000001"
            val env = HawkNetCrypto.sealEnvelope(
                keyBytes = foreignKey,
                uuid = recUuid,
                channelId = foreignChannelId,
                createdAtMs = nowMs.get(),
                plaintext = RecordPlaintext(RecordTypes.MATCH_REPORT, "deadbeef", """{"spray":true}"""),
            )
            storeA.insertIgnore(env.toStored(receivedAtMs = nowMs.get(), hopCountOverride = 0, isRelayBuffer = true))

            engineA.start()
            engineB.start()
            engineC.start()

            // Spray must carry the hopCount=0 record A -> B (hop 1) -> C (hop 2) despite zero encounterScore
            awaitUntil { storeB.getRelayBufferEnvelopes().any { it.uuid == recUuid } }
            awaitUntil { storeC.getRelayBufferEnvelopes().any { it.uuid == recUuid } }

            assertEquals(1, storeB.getRelayBufferEnvelopes().single { it.uuid == recUuid }.hopCount)
            assertEquals(2, storeC.getRelayBufferEnvelopes().single { it.uuid == recUuid }.hopCount)
        } finally {
            engineA.stop()
            engineB.stop()
            engineC.stop()
        }
    }

    @Test
    fun focusSuppressionBlocksHopThreeForeignRecordForZeroGradientPeerAndAllowsGradientPeer() = runBlocking {
        val nowMs = AtomicLong(2_000_000L)
        val bus = SimulatedMeshBus()

        val idSub = PeerIdentity.fromHex("00000001")
        val idHolder = PeerIdentity.fromHex("00000002")
        val idDeadEnd = PeerIdentity.fromHex("00000003")
        val idWarm = PeerIdentity.fromHex("00000004")

        val tSub = bus.registerPeer(idSub.peerIdHex, address = "SIM:SUB")
        val tHolder = bus.registerPeer(idHolder.peerIdHex, address = "SIM:HLD")
        val tDeadEnd = bus.registerPeer(idDeadEnd.peerIdHex, address = "SIM:DED")
        val tWarm = bus.registerPeer(idWarm.peerIdHex, address = "SIM:WRM")

        val storeHolder = InMemoryMeshLocalStore()
        val storeDeadEnd = InMemoryMeshLocalStore()
        val storeWarm = InMemoryMeshLocalStore()

        val engineSub = MeshEngine(idSub, InMemoryMeshLocalStore(), tSub, config = fastTestConfig(), clock = nowMs::get)
        val engineHolder = MeshEngine(idHolder, storeHolder, tHolder, config = fastTestConfig(), clock = nowMs::get)
        val engineDeadEnd = MeshEngine(idDeadEnd, storeDeadEnd, tDeadEnd, config = fastTestConfig(), clock = nowMs::get)
        val engineWarm = MeshEngine(idWarm, storeWarm, tWarm, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chSub = engineSub.joinChannel("team-2713-focus-test", name = "2713")
            val chKey = HawkNetCrypto.deriveKeyFromPassphrase("team-2713-focus-test")
            val chIdBytes = HawkNetCrypto.deriveChannelId(chKey)

            // Publish 1 record on Sub so Sub & Warm have differing digests and run a Sync Session
            val subRec = chSub.publish(
                RecordTypes.HEARTBEAT,
                """{"from":"sub"}""",
                uuid = "bbbbbbbb-0000-0000-0000-000000000001",
            )

            // Seed Holder's Relay Buffer with a hopCount=3 foreign record for the same Channel
            val hop3Uuid = "bbbbbbbb-0000-0000-0000-000000000003"
            val hop3Env = HawkNetCrypto.sealEnvelope(
                keyBytes = chKey,
                uuid = hop3Uuid,
                channelId = chIdBytes,
                createdAtMs = nowMs.get(),
                plaintext = RecordPlaintext(RecordTypes.MATCH_REPORT, "cafebabe", """{"hop":3}"""),
            )
            storeHolder.insertIgnore(hop3Env.toStored(receivedAtMs = nowMs.get(), hopCountOverride = 3, isRelayBuffer = true))

            // 1. DeadEnd (encounterScore == 0) meets Holder -> must NOT pull hopCount=3 record
            bus.setLink(tHolder.address, tDeadEnd.address, rssi = -50)
            engineHolder.start()
            engineDeadEnd.start()

            // Wait for sync session between Holder and DeadEnd to complete
            awaitUntil { bus.frameCountsByType[HawkNetProtocol.FRAME_SYNC_DONE] != null }
            delay(100L)
            assertTrue(
                "Dead-end Peer with encounterScore == 0 must NOT pull hopCount=3 foreign record",
                storeDeadEnd.getRelayBufferEnvelopes().none { it.uuid == hop3Uuid },
            )
            assertEquals(
                "Holder must not waste airtime sending FRAME_RECORD for hopCount=3 to zero-gradient Peer",
                0,
                bus.frameCountsByType[HawkNetProtocol.FRAME_RECORD] ?: 0,
            )

            // 2. Warm meets Sub first -> builds encounterScore > 0 for Team 2713's Channel
            bus.setLink(tSub.address, tWarm.address, rssi = -50)
            engineSub.start()
            engineWarm.start()
            awaitUntil { storeWarm.getRelayBufferEnvelopes().any { it.uuid == subRec.uuid } }

            // Warm walks out of range of Sub and into range of Holder
            bus.removeLink(tSub.address, tWarm.address)
            bus.setLink(tHolder.address, tWarm.address, rssi = -50)

            // Warm has encounterScore > 0 -> MUST pull the hopCount=3 record (stored at hopCount=4)
            awaitUntil { storeWarm.getRelayBufferEnvelopes().any { it.uuid == hop3Uuid } }
            assertEquals(4, storeWarm.getRelayBufferEnvelopes().single { it.uuid == hop3Uuid }.hopCount)
        } finally {
            engineSub.stop()
            engineHolder.stop()
            engineDeadEnd.stop()
            engineWarm.stop()
        }
    }

    @Test
    fun dataMulePrioritizesHighGradientChannelUnder64RecordCapAndDeliversToSubscriber() = runBlocking {
        val nowMs = AtomicLong(3_000_000L)
        val bus = SimulatedMeshBus()

        val idStandsA = PeerIdentity.fromHex("00000001")
        val idMule = PeerIdentity.fromHex("00000002")
        val idPitsRelay = PeerIdentity.fromHex("00000003")
        val idPitsA = PeerIdentity.fromHex("00000004")

        val tStandsA = bus.registerPeer(idStandsA.peerIdHex, address = "SIM:STA")
        val tMule = bus.registerPeer(idMule.peerIdHex, address = "SIM:MULE")
        val tPitsRelay = bus.registerPeer(idPitsRelay.peerIdHex, address = "SIM:PREL")
        val tPitsA = bus.registerPeer(idPitsA.peerIdHex, address = "SIM:PITA")

        val storeMule = InMemoryMeshLocalStore()
        val storePitsRelay = InMemoryMeshLocalStore()

        val engineStandsA = MeshEngine(idStandsA, InMemoryMeshLocalStore(), tStandsA, config = fastTestConfig(), clock = nowMs::get)
        val engineMule = MeshEngine(idMule, storeMule, tMule, config = fastTestConfig(), clock = nowMs::get)
        val enginePitsRelay = MeshEngine(idPitsRelay, storePitsRelay, tPitsRelay, config = fastTestConfig(), clock = nowMs::get)
        val enginePitsA = MeshEngine(idPitsA, InMemoryMeshLocalStore(), tPitsA, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chStandsA = engineStandsA.joinChannel("team-2713-mule-a", name = "Team A")
            val chPitsA = enginePitsA.joinChannel("team-2713-mule-a", name = "Team A")

            val keyA = HawkNetCrypto.deriveKeyFromPassphrase("team-2713-mule-a")
            val idBytesA = HawkNetCrypto.deriveChannelId(keyA)
            val hexA = HawkNetProtocol.toHex(idBytesA)

            val keyB = HawkNetCrypto.deriveKeyFromPassphrase("team-9999-mule-b")
            val idBytesB = HawkNetCrypto.deriveChannelId(keyB)
            val hexB = HawkNetProtocol.toHex(idBytesB)

            // 1. Stands Team A subscriber publishes a heartbeat; Mule syncs in the stands and builds high encounterScore for Team A
            val standsRec = chStandsA.publish(
                RecordTypes.HEARTBEAT,
                """{"loc":"stands"}""",
                uuid = "cccccccc-0000-0000-0000-000000000001",
            )
            bus.setLink(tStandsA.address, tMule.address, rssi = -50)
            engineStandsA.start()
            engineMule.start()
            awaitUntil { storeMule.getRelayBufferEnvelopes().any { it.uuid == standsRec.uuid } }

            // 2. Seed PitsRelay with 50 Team A records + 50 newer Team B records (100 total > 64-record cap)
            val teamAUuids = (1..50).map { idx ->
                nowMs.addAndGet(10L)
                val uuid = "dddddddd-aaaa-0000-0000-${"%012d".format(idx)}"
                val env = HawkNetCrypto.sealEnvelope(
                    keyBytes = keyA,
                    uuid = uuid,
                    channelId = idBytesA,
                    createdAtMs = nowMs.get(),
                    plaintext = RecordPlaintext(RecordTypes.MATCH_REPORT, "11223344", """{"team":"A","seq":$idx}"""),
                )
                storePitsRelay.insertIgnore(env.toStored(receivedAtMs = nowMs.get(), hopCountOverride = 1, isRelayBuffer = true))
                uuid
            }.toSet()

            (1..50).forEach { idx ->
                nowMs.addAndGet(10L)
                val uuid = "dddddddd-bbbb-0000-0000-${"%012d".format(idx)}"
                val env = HawkNetCrypto.sealEnvelope(
                    keyBytes = keyB,
                    uuid = uuid,
                    channelId = idBytesB,
                    createdAtMs = nowMs.get(),
                    plaintext = RecordPlaintext(RecordTypes.MATCH_REPORT, "55667788", """{"team":"B","seq":$idx}"""),
                )
                storePitsRelay.insertIgnore(env.toStored(receivedAtMs = nowMs.get(), hopCountOverride = 1, isRelayBuffer = true))
            }

            // Mule walks out of range of stands and meets PitsRelay
            bus.removeLink(tStandsA.address, tMule.address)
            bus.setLink(tMule.address, tPitsRelay.address, rssi = -50)
            enginePitsRelay.start()

            // Mule pulls 64 records total (1 standsRec already held + 64 pulled = 65 in Relay Buffer)
            awaitUntil(timeoutMs = 5_000L) { storeMule.getRelayBufferEnvelopes().size == 65 }

            val muleRelay = storeMule.getRelayBufferEnvelopes()
            val muleTeamA = muleRelay.filter { it.channelIdHex == hexA }.map { it.uuid }.toSet()
            val muleTeamB = muleRelay.filter { it.channelIdHex == hexB }

            assertTrue(
                "Data mule must prioritize ALL 50 high-gradient Team A records ahead of zero-gradient Team B",
                muleTeamA.containsAll(teamAUuids),
            )
            assertEquals("Remaining 14 slots of 64-record cap go to Team B", 14, muleTeamB.size)

            // 3. Mule walks to Team A Peer in the pits and delivers all 50 Team A records + stands heartbeat
            bus.removeLink(tMule.address, tPitsRelay.address)
            bus.setLink(tMule.address, tPitsA.address, rssi = -50)
            enginePitsA.start()

            awaitUntil(timeoutMs = 5_000L) { chPitsA.observeRecords().first().size == 51 }
            val deliveredUuids = chPitsA.observeRecords().first().map { it.uuid }.toSet()
            assertTrue(deliveredUuids.containsAll(teamAUuids))
            assertTrue(standsRec.uuid in deliveredUuids)
        } finally {
            engineStandsA.stop()
            engineMule.stop()
            enginePitsRelay.stop()
            enginePitsA.stop()
        }
    }

    @Test
    fun relayBufferEvictsZeroGradientForeignRecordsBeforeHighGradientAndNeverSubscribed() = runBlocking {
        val nowMs = AtomicLong(4_000_000L)
        val bus = SimulatedMeshBus()

        val idHighSub = PeerIdentity.fromHex("00000001")
        val idZeroRelay = PeerIdentity.fromHex("00000002")
        val idReceiver = PeerIdentity.fromHex("000000ff")

        val tHighSub = bus.registerPeer(idHighSub.peerIdHex, address = "SIM:HS")
        val tZeroRelay = bus.registerPeer(idZeroRelay.peerIdHex, address = "SIM:ZR")
        val tReceiver = bus.registerPeer(idReceiver.peerIdHex, address = "SIM:RX")

        val storeZeroRelay = InMemoryMeshLocalStore()
        val storeReceiver = InMemoryMeshLocalStore()

        // Cap fits ~3 records of ~1.5 KB (~4.8 KB), NOT 4 records (~6.4 KB)
        val tightConfig = RelayBufferConfig(
            maxTotalBytes = 5_500L,
            maxPerChannelBytes = 5_500L,
            foreignTtlSec = 7_200,
            maxHops = 8,
            maxForeignPullPerSession = 64,
        )

        val engineHighSub = MeshEngine(idHighSub, InMemoryMeshLocalStore(), tHighSub, config = fastTestConfig(), clock = nowMs::get)
        val engineZeroRelay = MeshEngine(idZeroRelay, storeZeroRelay, tZeroRelay, config = fastTestConfig(), clock = nowMs::get)
        val engineReceiver = MeshEngine(idReceiver, storeReceiver, tReceiver, config = fastTestConfig(tightConfig), clock = nowMs::get)

        try {
            val chSubR = engineReceiver.joinChannel("team-2713-evict-sub", name = "2713")
            val chHigh = engineHighSub.joinChannel("team-5555-high-grad", name = "5555")

            val subRec = chSubR.publish(
                RecordTypes.MATCH_REPORT,
                """{"sub":true,"pad":"${incompressiblePad(1400)}"}""",
                uuid = "eeeeeeee-0000-0000-0000-000000000001",
            )

            // 1. HighSub publishes 2 older records (~1.5 KB each = ~3.1 KB); Receiver syncs -> builds high encounterScore
            val high1 = chHigh.publish(
                RecordTypes.MATCH_REPORT,
                """{"high":1,"pad":"${incompressiblePad(1400)}"}""",
                uuid = "eeeeeeee-1111-0000-0000-000000000001",
            )
            nowMs.addAndGet(100L)
            val high2 = chHigh.publish(
                RecordTypes.MATCH_REPORT,
                """{"high":2,"pad":"${incompressiblePad(1400)}"}""",
                uuid = "eeeeeeee-1111-0000-0000-000000000002",
            )

            bus.setLink(tHighSub.address, tReceiver.address, rssi = -50)
            engineHighSub.start()
            engineReceiver.start()
            awaitUntil {
                val ids = storeReceiver.getRelayBufferEnvelopes().map { it.uuid }.toSet()
                high1.uuid in ids && high2.uuid in ids
            }

            // 2. ZeroRelay holds 2 NEWER zero-gradient foreign records (~1.5 KB each) and syncs with Receiver
            val zeroKey = HawkNetCrypto.generateChannelKey()
            val zeroChannelId = HawkNetCrypto.deriveChannelId(zeroKey)
            val zeroChannelHex = HawkNetProtocol.toHex(zeroChannelId)
            val zeroUuids = (1..2).map { idx ->
                nowMs.addAndGet(500L)
                val uuid = "eeeeeeee-2222-0000-0000-${"%012d".format(idx)}"
                val env = HawkNetCrypto.sealEnvelope(
                    keyBytes = zeroKey,
                    uuid = uuid,
                    channelId = zeroChannelId,
                    createdAtMs = nowMs.get(),
                    plaintext = RecordPlaintext(RecordTypes.MATCH_REPORT, "99887766", """{"zero":$idx,"pad":"${incompressiblePad(1400)}"}"""),
                )
                storeZeroRelay.insertIgnore(env.toStored(receivedAtMs = nowMs.get(), hopCountOverride = 1, isRelayBuffer = true))
                uuid
            }

            bus.setLink(tZeroRelay.address, tReceiver.address, rssi = -50)
            engineZeroRelay.start()
            // Receiver can fit at most 1 of the 2 zero-gradient records alongside the 2 high-gradient records
            awaitUntil { storeReceiver.getRelayBufferEnvelopes().any { it.channelIdHex == zeroChannelHex } }
            delay(100L)

            val relayAfterZero = storeReceiver.getRelayBufferEnvelopes().map { it.uuid }.toSet()
            assertTrue("High-gradient record 1 must survive zero-gradient arrival", high1.uuid in relayAfterZero)
            assertTrue("High-gradient record 2 must survive zero-gradient arrival", high2.uuid in relayAfterZero)
            assertEquals("Only 1 zero-gradient record fits without evicting high-gradient", 1, relayAfterZero.count { it in zeroUuids })

            // 3. HighSub publishes a 3rd high-gradient record -> must evict the zero-gradient record first!
            nowMs.addAndGet(500L)
            val high3 = chHigh.publish(
                RecordTypes.MATCH_REPORT,
                """{"high":3,"pad":"${incompressiblePad(1400)}"}""",
                uuid = "eeeeeeee-1111-0000-0000-000000000003",
            )
            // A session may have started just before this publish. Its retry cooldown runs on this clock, so keep it moving.
            awaitUntil {
                nowMs.addAndGet(10L)
                storeReceiver.getRelayBufferEnvelopes().any { it.uuid == high3.uuid }
            }

            val relayFinal = storeReceiver.getRelayBufferEnvelopes()
            val relayFinalUuids = relayFinal.map { it.uuid }.toSet()
            assertEquals(
                "All 3 high-gradient records must be retained and zero-gradient record evicted",
                setOf(high1.uuid, high2.uuid, high3.uuid),
                relayFinalUuids,
            )
            // Subscribed record is never evicted
            assertEquals(listOf(subRec.uuid), chSubR.observeRecords().first().map { it.uuid })
        } finally {
            engineHighSub.stop()
            engineZeroRelay.stop()
            engineReceiver.stop()
        }
    }

    @Test
    fun zeroGradientServerDoesNotEchoClientGradientOrAdmitHopThreeRecord() = runBlocking {
        val nowMs = AtomicLong(4_000_000L)
        val bus = SimulatedMeshBus()

        val idSub = PeerIdentity.fromHex("00000001")
        val idHolder = PeerIdentity.fromHex("00000002")
        // Pick a DeadEnd Peer ID such that Holder initiates (Holder = Client, DeadEnd = Server)
        val deadEndHex = (3..255)
            .map { "%08x".format(it) }
            .first { HawkNetProtocol.shouldInitiate(idHolder.peerIdHex, it) }
        val probeHex = (3..255)
            .map { "%08x".format(it) }
            .first { it != deadEndHex && HawkNetProtocol.shouldInitiate(idHolder.peerIdHex, it) }
        val idDeadEnd = PeerIdentity.fromHex(deadEndHex)
        val idProbe = PeerIdentity.fromHex(probeHex)

        val tSub = bus.registerPeer(idSub.peerIdHex, address = "SIM:SUB")
        val tHolder = bus.registerPeer(idHolder.peerIdHex, address = "SIM:HLD")
        val tDeadEnd = bus.registerPeer(idDeadEnd.peerIdHex, address = "SIM:DED")
        val tProbe = bus.registerPeer(idProbe.peerIdHex, address = "SIM:PRB")

        val storeHolder = InMemoryMeshLocalStore()
        val storeDeadEnd = InMemoryMeshLocalStore()
        val storeProbe = InMemoryMeshLocalStore()

        val engineSub = MeshEngine(idSub, InMemoryMeshLocalStore(), tSub, config = fastTestConfig(), clock = nowMs::get)
        val engineHolder = MeshEngine(idHolder, storeHolder, tHolder, config = fastTestConfig(), clock = nowMs::get)
        val engineDeadEnd = MeshEngine(idDeadEnd, storeDeadEnd, tDeadEnd, config = fastTestConfig(), clock = nowMs::get)
        val engineProbe = MeshEngine(idProbe, storeProbe, tProbe, config = fastTestConfig(), clock = nowMs::get)

        try {
            val chSub = engineSub.joinChannel("team-2713-echo-test", name = "2713")
            val chKey = HawkNetCrypto.deriveKeyFromPassphrase("team-2713-echo-test")
            val chIdBytes = HawkNetCrypto.deriveChannelId(chKey)
            val chIdHex = HawkNetProtocol.toHex(chIdBytes)

            // 1. Holder meets Sub -> builds direct encounterScore = 191 (minHops = 1)
            val subRec = chSub.publish(
                RecordTypes.HEARTBEAT,
                """{"from":"sub"}""",
                uuid = "ffffffff-0000-0000-0000-000000000001",
            )
            bus.setLink(tSub.address, tHolder.address, rssi = -50)
            engineSub.start()
            engineHolder.start()
            awaitUntil { storeHolder.getRelayBufferEnvelopes().any { it.uuid == subRec.uuid } }

            // Disconnect Holder from Sub and replace Holder's buffer with a hopCount=3 record for the same Channel
            bus.removeLink(tSub.address, tHolder.address)
            storeHolder.deleteByKeys(listOf(RecordKey(chSub.channelIdHex, subRec.uuid)))
            val hop3Uuid = "ffffffff-0000-0000-0000-000000000003"
            val hop3Env = HawkNetCrypto.sealEnvelope(
                keyBytes = chKey,
                uuid = hop3Uuid,
                channelId = chIdBytes,
                createdAtMs = nowMs.get(),
                plaintext = RecordPlaintext(RecordTypes.MATCH_REPORT, "cafebabe", """{"hop":3}"""),
            )
            storeHolder.insertIgnore(hop3Env.toStored(receivedAtMs = nowMs.get(), hopCountOverride = 3, isRelayBuffer = true))
            engineHolder.onLocalRecordsChanged()
            delay(50L)

            // 2. Holder (Client, encounterScore=191) meets DeadEnd (Server, encounterScore=0)
            bus.resetTelemetry()
            val holderInitiationsBefore = tHolder.initiatedSessions
            bus.setLink(tHolder.address, tDeadEnd.address, rssi = -50)
            engineDeadEnd.start()

            awaitUntil {
                tHolder.initiatedSessions > holderInitiationsBefore &&
                    (bus.frameCountsByType[HawkNetProtocol.FRAME_SYNC_DONE] ?: 0) >= 2
            }
            delay(100L)

            // (a) DeadEnd's Round-1 Manifest must NOT echo Holder's gradient back
            val sessionManifests = bus.decodedMessages.filterIsInstance<HawkNetMessage.Manifest>()
            assertTrue("Expected at least 2 Manifests (Client + Server)", sessionManifests.size >= 2)
            val clientManifestCh = sessionManifests[0].channels.single { it.channelIdHex == chIdHex }
            assertEquals("Holder should advertise its direct encounterScore=191", 191, clientManifestCh.encounterScore)
            val serverEchoScore = sessionManifests[1].channels
                .firstOrNull { it.channelIdHex == chIdHex }
                ?.encounterScore ?: 0
            assertEquals("Zero-gradient Server must NOT echo Client's gradient in Round-1 Manifest", 0, serverEchoScore)

            // (b) DeadEnd Server must NOT receive the hopCount=3 Record
            assertTrue(
                "Zero-gradient Server must NOT receive hopCount=3 Record from Client",
                storeDeadEnd.getRelayBufferEnvelopes().none { it.uuid == hop3Uuid },
            )

            // (c) Holder's encounterScore must NOT self-amplify after syncing with DeadEnd
            bus.removeLink(tHolder.address, tDeadEnd.address)
            bus.resetTelemetry()
            val holderInitiationsBeforeProbe = tHolder.initiatedSessions
            bus.setLink(tHolder.address, tProbe.address, rssi = -50)
            engineProbe.start()

            awaitUntil {
                tHolder.initiatedSessions > holderInitiationsBeforeProbe &&
                    (bus.frameCountsByType[HawkNetProtocol.FRAME_SYNC_DONE] ?: 0) >= 2
            }
            val probeManifests = bus.decodedMessages.filterIsInstance<HawkNetMessage.Manifest>()
            val holderScoreAfterDeadEnd = probeManifests.first().channels
                .single { it.channelIdHex == chIdHex }
                .encounterScore
            assertEquals(
                "Client encounterScore must NOT self-amplify after syncing with a zero-gradient Server",
                191,
                holderScoreAfterDeadEnd,
            )
        } finally {
            engineSub.stop()
            engineHolder.stop()
            engineDeadEnd.stop()
            engineProbe.stop()
        }
    }

    @Test
    fun relayBufferRejectsSpoofedFutureCreatedAtMsAndPreventsWantStarvation() = runBlocking {
        val nowMs = 10_000_000L
        val store = InMemoryMeshLocalStore()
        val config = RelayBufferConfig()
        val manager = RelayBufferManager(store, config)

        fun foreignEnv(uuid: String, createdAtMs: Long) = StoredEnvelope(
            uuid = uuid,
            channelIdHex = "1122334455667788",
            protocolVersion = HawkNetProtocol.PROTOCOL_VERSION,
            flags = 0,
            createdAtMs = createdAtMs,
            ttlSec = config.foreignTtlSec,
            hopCount = 1,
            maxHops = config.maxHops,
            payloadBytes = ByteArray(32) { 1 },
            receivedAtMs = nowMs,
            isRelayBuffer = true,
        )

        val spoofed = foreignEnv("00000000-0000-0000-0000-000000000001", Long.MAX_VALUE)
        val tooFarFuture = foreignEnv("00000000-0000-0000-0000-000000000002", nowMs + RelayBufferManager.MAX_FUTURE_CLOCK_SKEW_MS + 1L)
        val withinSkew = foreignEnv("00000000-0000-0000-0000-000000000003", nowMs + RelayBufferManager.MAX_FUTURE_CLOCK_SKEW_MS)
        val legitimate = foreignEnv("00000000-0000-0000-0000-000000000004", nowMs - 1_000L)

        assertFalse("Long.MAX_VALUE createdAtMs must be rejected", manager.storeForeignEnvelope(spoofed, nowMs).inserted)
        assertFalse("createdAtMs beyond max future skew must be rejected", manager.storeForeignEnvelope(tooFarFuture, nowMs).inserted)
        assertTrue("createdAtMs within max future skew must be accepted", manager.storeForeignEnvelope(withinSkew, nowMs).inserted)
        assertTrue("Normal foreign record must be accepted", manager.storeForeignEnvelope(legitimate, nowMs).inserted)

        // Even if a future-timestamped foreign envelope was already present in storage,
        // ManifestReconciler must clamp its sort timestamp so it does not sort ahead of newer valid records.
        val legacyFuture = foreignEnv("00000000-0000-0000-0000-000000000099", Long.MAX_VALUE).copy(receivedAtMs = nowMs - 60_000L)
        val freshLegit = foreignEnv("00000000-0000-0000-0000-000000000098", nowMs + RelayBufferManager.MAX_FUTURE_CLOCK_SKEW_MS).copy(receivedAtMs = nowMs)
        val snapshot = ManifestReconciler.buildLocalManifestSnapshot(
            subscribedChannelIds = emptySet(),
            envelopes = listOf(legacyFuture, freshLegit),
            nowMs = nowMs,
            config = config,
        )
        assertEquals(
            listOf(freshLegit.uuid, legacyFuture.uuid),
            snapshot.uuidsByChannel["1122334455667788"],
        )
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
