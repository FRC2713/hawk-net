package org.frc2713.hawknet.engine

import org.frc2713.hawknet.incompressiblePad
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordPlaintext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class MeshEngineTest {

    @Test
    fun channelLifecyclePersistsAcrossRestartAndSupportsInviteAndPassphrase() = runBlocking {
        val bus = SimulatedMeshBus()
        val storeA = InMemoryMeshLocalStore()
        val idA = PeerIdentity.fromHex("a1b2c3d4")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:A1")
        val engineA = MeshEngine(idA, storeA, transportA, config = fastTestConfig())

        val idB = PeerIdentity.fromHex("b1b2c3d4")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:B1")
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), transportB, config = fastTestConfig())

        try {
            val created = engineA.createChannel(name = "Team 2713 Scouting")
            assertEquals("Team 2713 Scouting", created.name)
            assertEquals(16, created.channelIdHex.length)
            assertEquals(listOf(created.channelIdHex), engineA.joinedChannels.value.map { it.channelIdHex })

            // Round-trip via hawknet://v1/channel?... invite URI
            val inviteUri = created.toInviteUri()
            assertTrue(inviteUri.startsWith("hawknet://v1/channel?k="))
            val joinedFromInvite = engineB.joinFromUri(inviteUri)
            assertEquals(created.channelIdHex, joinedFromInvite.channelIdHex)
            assertEquals("Team 2713 Scouting", joinedFromInvite.name)

            // Passphrase-derived channels match across Peers
            val passA = engineA.joinChannel(passphrase = "alliance-blue-2026", name = "Alliance")
            val passB = engineB.joinChannel(passphrase = "alliance-blue-2026", name = "Alliance")
            assertEquals(passA.channelIdHex, passB.channelIdHex)
            assertNotEquals(created.channelIdHex, passA.channelIdHex)

            // Publish on created channel, then simulate app restart with a fresh MeshEngine on the same store
            val pub = created.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"match":1,"team":2713}""",
                uuid = "11111111-1111-1111-1111-111111111111",
            )
            assertEquals(created.channelIdHex, pub.channelIdHex)
            assertEquals(idA.peerIdHex, pub.originPeerId)
            assertEquals(0, pub.hopCount)
            engineA.stop()

            val restartedA = MeshEngine(idA, storeA, transportA, config = fastTestConfig())
            awaitUntil { restartedA.joinedChannels.value.size == 2 }
            val restored = restartedA.getChannel(created.channelIdHex)!!
            assertEquals("Team 2713 Scouting", restored.name)
            assertEquals(listOf(pub), restored.observeRecords().first())
            assertEquals(pub, restored.getLatestByType(RecordTypes.MATCH_REPORT))

            // Leaving removes channel from joinedChannels and persistence
            restored.leave()
            assertEquals(listOf(passA.channelIdHex), restartedA.joinedChannels.value.map { it.channelIdHex })
            val publishAfterLeaveFailed = runCatching {
                restored.publish(RecordTypes.HEARTBEAT, """{"ok":true}""")
            }.isFailure
            assertTrue("Publishing on a left channel must fail", publishAfterLeaveFailed)

            // Restart again to verify leave() persisted
            val restartedAgain = MeshEngine(idA, storeA, transportA, config = fastTestConfig())
            awaitUntil { restartedAgain.joinedChannels.value.map { it.channelIdHex } == listOf(passA.channelIdHex) }
            restartedAgain.stop()
            restartedA.stop()
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun twoPeersInSameChannelSyncEncryptedRecordsWithPairwiseHashInitiator() = runBlocking {
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:01")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:02")

        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), transportA, config = fastTestConfig())
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), transportB, config = fastTestConfig())

        try {
            val chA = engineA.createChannel(name = "2713")
            val chB = engineB.joinFromUri(chA.toInviteUri())

            val recA = chA.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"from":"A","match":12}""",
                uuid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
            )
            val recB = chB.publish(
                recordType = RecordTypes.SUPER_SCOUT_NOTE,
                jsonPayload = """{"from":"B","note":"fast cycle"}""",
                uuid = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
            )

            engineA.start()
            engineB.start()

            val expectedDigest = HawkNetProtocol.toHex(
                HawkNetProtocol.computeStateDigest(listOf(recA.uuid, recB.uuid).sorted()),
            )
            awaitUntil {
                engineA.localDigestHex.value == expectedDigest &&
                    engineB.localDigestHex.value == expectedDigest &&
                    engineA.peers.value.any { it.peerIdHex == idB.peerIdHex && it.isInSync } &&
                    engineB.peers.value.any { it.peerIdHex == idA.peerIdHex && it.isInSync }
            }

            assertEquals(0, transportA.initiatedSessions)
            assertTrue("Designated pairwise-hash initiator should initiate", transportB.initiatedSessions >= 1)

            // Verify v1 12-byte Scan Response advertisement
            val adA = HawkNetProtocol.decodeServiceData(transportA.lastAdvertisedServiceData!!)!!
            assertEquals(HawkNetProtocol.PROTOCOL_VERSION, adA.protocolVersion)
            assertEquals(idA.peerIdHex, adA.peerIdHex)
            assertEquals(expectedDigest, adA.digestHex)

            val recordsOnA = chA.observeRecords().first().associateBy { it.uuid }
            val recordsOnB = chB.observeRecords().first().associateBy { it.uuid }
            assertEquals(2, recordsOnA.size)
            assertEquals(2, recordsOnB.size)

            assertEquals(0, recordsOnA.getValue(recA.uuid).hopCount)
            assertEquals(1, recordsOnA.getValue(recB.uuid).hopCount)
            assertEquals(idB.peerIdHex, recordsOnA.getValue(recB.uuid).originPeerId)
            assertEquals(RecordTypes.SUPER_SCOUT_NOTE, recordsOnA.getValue(recB.uuid).recordType)
            assertEquals(recB.jsonPayload, recordsOnA.getValue(recB.uuid).jsonPayload)

            assertEquals(0, recordsOnB.getValue(recB.uuid).hopCount)
            assertEquals(1, recordsOnB.getValue(recA.uuid).hopCount)
            assertEquals(idA.peerIdHex, recordsOnB.getValue(recA.uuid).originPeerId)
            assertEquals(RecordTypes.MATCH_REPORT, recordsOnB.getValue(recA.uuid).recordType)
            assertEquals(recA.jsonPayload, recordsOnB.getValue(recA.uuid).jsonPayload)

            // Clearing local records on A's channel triggers re-sync back from B
            val sessionsBeforeClear = transportB.initiatedSessions
            chA.clearLocalRecords()
            awaitUntil { chA.observeRecords().first().size == 2 }
            assertTrue(transportB.initiatedSessions > sessionsBeforeClear)
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun encryptedRecordRelaysAcrossNonMemberPeerWithoutExposingPlaintext() = runBlocking {
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val idC = PeerIdentity.fromHex("00000003")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:A")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")
        val transportC = bus.registerPeer(idC.peerIdHex, address = "SIM:C")
        bus.setLink(transportA.address, transportB.address, rssi = -50)
        bus.setLink(transportB.address, transportC.address, rssi = -50)

        val storeB = InMemoryMeshLocalStore()
        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), transportA, config = fastTestConfig())
        val engineB = MeshEngine(idB, storeB, transportB, config = fastTestConfig())
        val engineC = MeshEngine(idC, InMemoryMeshLocalStore(), transportC, config = fastTestConfig())

        try {
            val teamAChannelOnA = engineA.joinChannel("team-2713-secret", name = "2713")
            val teamBChannelOnB = engineB.joinChannel("team-9999-other", name = "9999")
            val teamAChannelOnC = engineC.joinChannel("team-2713-secret", name = "2713")

            engineA.start()
            engineB.start()
            engineC.start()

            val recA = teamAChannelOnA.publish(
                recordType = RecordTypes.SUPER_SCOUT_NOTE,
                jsonPayload = """{"secret":"autonomous left-side 5-piece"}""",
                uuid = "11111111-2222-3333-4444-555555555555",
            )

            awaitUntil {
                teamAChannelOnC.observeRecords().first().any { it.uuid == recA.uuid }
            }

            // Peer C (member of Team A's Channel) decrypts the Record intact with hopCount=2
            val recOnC = teamAChannelOnC.observeRecords().first().single { it.uuid == recA.uuid }
            assertEquals(2, recOnC.hopCount)
            assertEquals(idA.peerIdHex, recOnC.originPeerId)
            assertEquals(RecordTypes.SUPER_SCOUT_NOTE, recOnC.recordType)
            assertEquals(recA.jsonPayload, recOnC.jsonPayload)

            // Peer B (non-member) relayed the opaque Envelope without exposing plaintext or leaking into its own Channel
            assertTrue(teamBChannelOnB.observeRecords().first().isEmpty())
            val rawRelayedOnB = storeB.getByUuids(listOf(recA.uuid)).single()
            assertEquals(1, rawRelayedOnB.hopCount)
            val rawBytesStr = String(rawRelayedOnB.payloadBytes, Charsets.ISO_8859_1)
            assertFalse("Non-member relay must not see plaintext payload", rawBytesStr.contains("5-piece"))
            assertFalse("Non-member relay must not see plaintext recordType", rawBytesStr.contains("super_scout_note"))

            assertFalse("A and C should not directly see each other", engineA.peers.value.any { it.peerIdHex == idC.peerIdHex })
            assertFalse("C and A should not directly see each other", engineC.peers.value.any { it.peerIdHex == idA.peerIdHex })
        } finally {
            engineA.stop()
            engineB.stop()
            engineC.stop()
        }
    }

    @Test
    fun memberPeerRejectsTamperedAndTransplantedEnvelopesViaAadVerification() = runBlocking {
        val bus = SimulatedMeshBus()
        val idRogue = PeerIdentity.fromHex("00000001")
        val idMember = PeerIdentity.fromHex("00000002")
        val transportRogue = bus.registerPeer(idRogue.peerIdHex, address = "SIM:ROGUE")
        val transportMember = bus.registerPeer(idMember.peerIdHex, address = "SIM:MEMBER")

        val rogueStore = InMemoryMeshLocalStore()
        val memberStore = InMemoryMeshLocalStore()
        val engineRogue = MeshEngine(idRogue, rogueStore, transportRogue, config = fastTestConfig())
        val engineMember = MeshEngine(idMember, memberStore, transportMember, config = fastTestConfig())

        try {
            val ch1 = engineMember.createChannel(name = "Team 2713")
            val ch2 = engineMember.createChannel(name = "Alliance")
            val ch1Key = memberStore.getAllChannels().single { it.channelIdHex == ch1.channelIdHex }.keyBytes
            val ch1Id = HawkNetCrypto.deriveChannelId(ch1Key)
            val ch2Id = HawkNetProtocol.fromHex(ch2.channelIdHex)

            // 1. Valid envelope for ch1
            val validEnv = HawkNetCrypto.sealEnvelope(
                keyBytes = ch1Key,
                uuid = "11111111-1111-1111-1111-111111111111",
                channelId = ch1Id,
                createdAtMs = 1_000_000L,
                plaintext = RecordPlaintext(RecordTypes.MATCH_REPORT, idRogue.peerIdHex, """{"valid":true}"""),
            )
            // 2. Tampered AAD field (createdAtMs modified after sealing)
            val tamperedEnv = HawkNetCrypto.sealEnvelope(
                keyBytes = ch1Key,
                uuid = "22222222-2222-2222-2222-222222222222",
                channelId = ch1Id,
                createdAtMs = 1_000_000L,
                plaintext = RecordPlaintext(RecordTypes.MATCH_REPORT, idRogue.peerIdHex, """{"tampered":true}"""),
            ).copy(createdAtMs = 9_999_999L)
            // 3. Transplanted ciphertext from ch1 into ch2's channelId
            val transplantedEnv = validEnv.copy(
                uuid = "33333333-3333-3333-3333-333333333333",
                channelId = ch2Id,
            )

            rogueStore.insertIgnore(validEnv.toStored(receivedAtMs = 1_000L))
            rogueStore.insertIgnore(tamperedEnv.toStored(receivedAtMs = 1_001L))
            rogueStore.insertIgnore(transplantedEnv.toStored(receivedAtMs = 1_002L))

            engineRogue.start()
            engineMember.start()

            awaitUntil { ch1.observeRecords().first().any { it.uuid == validEnv.uuid } }
            delay(80L)

            // Only the valid record is accepted; tampered and transplanted envelopes are rejected and not stored
            assertEquals(listOf(validEnv.uuid), ch1.observeRecords().first().map { it.uuid })
            assertTrue(ch2.observeRecords().first().isEmpty())
            assertEquals(listOf(validEnv.uuid), memberStore.getAllUuidsSorted())
        } finally {
            engineRogue.stop()
            engineMember.stop()
        }
    }

    @Test
    fun schedulerPrioritizesStrongerRssiAndPrunesStalePeers() = runBlocking {
        val nowMs = AtomicLong(10_000L)
        val bus = SimulatedMeshBus()
        val idWeak = PeerIdentity.fromHex("00000001")
        val idStrong = PeerIdentity.fromHex("00000002")
        val idInitiator = PeerIdentity.fromHex("000000ff")

        val transportWeak = bus.registerPeer(idWeak.peerIdHex, address = "SIM:WEAK")
        val transportStrong = bus.registerPeer(idStrong.peerIdHex, address = "SIM:STRONG")
        val transportInit = bus.registerPeer(idInitiator.peerIdHex, address = "SIM:INIT")

        bus.setLink(transportInit.address, transportWeak.address, rssi = -92)
        bus.setLink(transportInit.address, transportStrong.address, rssi = -42)

        val config = fastTestConfig().copy(stalePeerTimeoutMs = 1_000L)
        val engineWeak = MeshEngine(idWeak, InMemoryMeshLocalStore(), transportWeak, config = config, clock = nowMs::get)
        val engineStrong = MeshEngine(idStrong, InMemoryMeshLocalStore(), transportStrong, config = config, clock = nowMs::get)
        val engineInit = MeshEngine(idInitiator, InMemoryMeshLocalStore(), transportInit, config = config, clock = nowMs::get)

        try {
            val chWeak = engineWeak.joinChannel("shared-rssi-test")
            val chStrong = engineStrong.joinChannel("shared-rssi-test")
            val chInit = engineInit.joinChannel("shared-rssi-test")

            chWeak.publish(RecordTypes.HEARTBEAT, """{"peer":"weak"}""", uuid = "11111111-0000-0000-0000-000000000001")
            chStrong.publish(RecordTypes.HEARTBEAT, """{"peer":"strong"}""", uuid = "22222222-0000-0000-0000-000000000002")

            engineWeak.start()
            engineStrong.start()
            awaitUntil {
                transportWeak.lastAdvertisedServiceData != null &&
                    transportStrong.lastAdvertisedServiceData != null
            }

            engineInit.start()
            awaitUntil { chInit.observeRecords().first().size == 2 }

            assertTrue("Expected at least 2 sessions initiated", transportInit.initiatedPeerIds.size >= 2)
            assertEquals("Stronger RSSI peer must be synced first", idStrong.peerIdHex, transportInit.initiatedPeerIds.first())

            engineWeak.stop()
            engineStrong.stop()
            nowMs.addAndGet(2_000L)
            awaitUntil { engineInit.peers.value.isEmpty() }
        } finally {
            engineWeak.stop()
            engineStrong.stop()
            engineInit.stop()
        }
    }

    @Test
    fun syncsMultiKilobyteEncryptedRecordOverMinimumBleMtu23() = runBlocking {
        val bus = SimulatedMeshBus(defaultMtu = HawkNetProtocol.DEFAULT_MTU)
        val idA = PeerIdentity.fromHex("00000010")
        val idB = PeerIdentity.fromHex("00000020")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:10")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:20")

        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), transportA, config = fastTestConfig())
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), transportB, config = fastTestConfig())

        try {
            val chA = engineA.createChannel(name = "MTU Test")
            val chB = engineB.joinFromUri(chA.toInviteUri())

            val largePayload = """{"notes":"${incompressiblePad(4096)}"}"""
            val rec = chA.publish(
                recordType = RecordTypes.SUPER_SCOUT_NOTE,
                jsonPayload = largePayload,
                uuid = "dddddddd-dddd-dddd-dddd-dddddddddddd",
            )
            engineA.start()
            engineB.start()

            awaitUntil { chB.observeRecords().first().any { it.uuid == rec.uuid } }
            val received = chB.observeRecords().first().single { it.uuid == rec.uuid }
            assertEquals(largePayload, received.jsonPayload)
            assertEquals(1, received.hopCount)
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun relaysNewRecordFromCToAWhenInitiatorBAlreadySyncedWithA() = runBlocking {
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val idC = PeerIdentity.fromHex("00000003")

        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:A")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")
        val transportC = bus.registerPeer(idC.peerIdHex, address = "SIM:C")
        bus.setLink(transportA.address, transportB.address, rssi = -50)
        bus.setLink(transportB.address, transportC.address, rssi = -50)

        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), transportA, config = fastTestConfig())
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), transportB, config = fastTestConfig())
        val engineC = MeshEngine(idC, InMemoryMeshLocalStore(), transportC, config = fastTestConfig())

        try {
            val chA = engineA.joinChannel("multi-hop-stall-regression", name = "2713")
            val chC = engineC.joinChannel("multi-hop-stall-regression", name = "2713")

            // Step 1: A publishes rec1 and B (B > A) initiates a sync with A, recording A's digest.
            val rec1 = chA.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"from":"A","seq":1}""",
                uuid = "11111111-1111-1111-1111-000000000001",
            )
            engineA.start()
            engineB.start()

            awaitUntil {
                engineB.localDigestHex.value == engineA.localDigestHex.value &&
                    transportB.initiatedSessions >= 1
            }

            // Step 2: C starts and publishes rec2. C (C > B) pushes rec2 to B; B must relay rec2 to A.
            engineC.start()
            val rec2 = chC.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"from":"C","seq":2}""",
                uuid = "22222222-2222-2222-2222-000000000002",
            )

            awaitUntil(timeoutMs = 2_000L) {
                chA.observeRecords().first().any { it.uuid == rec2.uuid }
            }
            val onA = chA.observeRecords().first().single { it.uuid == rec2.uuid }
            assertEquals(2, onA.hopCount)
            assertEquals(rec2.jsonPayload, onA.jsonPayload)
            assertTrue(chC.observeRecords().first().any { it.uuid == rec1.uuid })
        } finally {
            engineA.stop()
            engineB.stop()
            engineC.stop()
        }
    }

    @Test
    fun leavingChannelDeletesLocalRecordsUpdatesStatsAndDigest() = runBlocking {
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("00000011")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:11")
        val storeA = InMemoryMeshLocalStore()
        val engineA = MeshEngine(idA, storeA, transportA, config = fastTestConfig())

        try {
            val ch1 = engineA.createChannel(name = "Channel 1")
            val ch2 = engineA.createChannel(name = "Channel 2")
            val rec1 = ch1.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"ch":1}""",
                uuid = "11111111-0000-0000-0000-000000000001",
            )
            val rec2 = ch2.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"ch":2}""",
                uuid = "22222222-0000-0000-0000-000000000002",
            )

            engineA.start()
            val bothDigest = HawkNetProtocol.toHex(
                HawkNetProtocol.computeStateDigest(listOf(rec1.uuid, rec2.uuid).sorted()),
            )
            awaitUntil {
                engineA.localDigestHex.value == bothDigest &&
                    engineA.stats.value.subscribedRecordCount == 2
            }

            ch1.leave()

            val remainingDigest = HawkNetProtocol.toHex(
                HawkNetProtocol.computeStateDigest(listOf(rec2.uuid)),
            )
            assertEquals(emptyList<String>(), storeA.getEnvelopesByChannel(ch1.channelIdHex).map { it.uuid })
            assertEquals(listOf(rec2.uuid), engineA.observeRawEnvelopes().first().map { it.uuid })
            assertEquals(1, engineA.stats.value.subscribedRecordCount)
            assertEquals(0, engineA.stats.value.relayBufferRecordCount)
            assertEquals(remainingDigest, engineA.localDigestHex.value)

            val advertised = HawkNetProtocol.decodeServiceData(transportA.lastAdvertisedServiceData!!)!!
            assertEquals(remainingDigest, advertised.digestHex)
        } finally {
            engineA.stop()
        }
    }

    @Test
    fun multiPeerCliqueConvergesWithPairwiseHashAndZeroDualInitCollisions() = runBlocking {
        val bus = SimulatedMeshBus()
        val peerIdHexes = listOf(
            "00000001",
            "00000002",
            "01020304",
            "0fffffff",
            "11111111",
            "22222222",
            "a1b2c3d4",
            "f0000001",
        )
        val identities = peerIdHexes.map { PeerIdentity.fromHex(it) }
        val transports = identities.mapIndexed { idx, id ->
            bus.registerPeer(id.peerIdHex, address = "SIM:P$idx")
        }
        val engines = identities.mapIndexed { idx, id ->
            MeshEngine(id, InMemoryMeshLocalStore(), transports[idx], config = fastTestConfig())
        }

        try {
            val channels = engines.map { it.joinChannel("pairwise-clique-2713", name = "Clique") }
            val publishedUuids = channels.mapIndexed { idx, ch ->
                ch.publish(
                    recordType = RecordTypes.MATCH_REPORT,
                    jsonPayload = """{"peer":$idx}""",
                    uuid = "cccccccc-0000-0000-0000-${"%012d".format(idx + 1)}",
                ).uuid
            }

            engines.forEach { it.start() }

            val expectedDigest = HawkNetProtocol.toHex(
                HawkNetProtocol.computeStateDigest(publishedUuids.sorted()),
            )
            awaitUntil(timeoutMs = 5_000L) {
                engines.all { it.localDigestHex.value == expectedDigest }
            }

            for (ch in channels) {
                assertEquals(publishedUuids.toSet(), ch.observeRecords().first().map { it.uuid }.toSet())
            }

            assertEquals(
                "Zero simultaneous dual-init collisions allowed",
                0,
                bus.simultaneousDualInitCollisions,
            )

            // Strict single-initiator invariant on every undirected edge across the entire run
            for (i in peerIdHexes.indices) {
                for (j in i + 1 until peerIdHexes.size) {
                    val iInitiatedJ = peerIdHexes[j] in transports[i].initiatedPeerIds
                    val jInitiatedI = peerIdHexes[i] in transports[j].initiatedPeerIds
                    assertFalse(
                        "Both ${peerIdHexes[i]} and ${peerIdHexes[j]} initiated on the same edge",
                        iInitiatedJ && jInitiatedI,
                    )
                }
            }

            val initiatingPeerCount = transports.count { it.initiatedSessions > 0 }
            assertTrue(
                "Expected multiple Peers to initiate Sync Sessions, got $initiatingPeerCount",
                initiatingPeerCount >= 2,
            )
            val lowerInitiatedHigher = peerIdHexes.indices.any { i ->
                transports[i].initiatedPeerIds.any { targetHex -> peerIdHexes[i] < targetHex }
            }
            assertTrue(
                "Expected at least one lower Peer ID to initiate to a higher Peer ID under Pairwise-Hash",
                lowerInitiatedHigher,
            )
        } finally {
            engines.forEach { it.stop() }
        }
    }

    @Test
    fun decryptedRecordCacheNeverServesStalePlaintextForReusedUuid() = runBlocking {
        val bus = SimulatedMeshBus()
        val store = InMemoryMeshLocalStore()
        val id = PeerIdentity.fromHex("c1c2c3c4")
        val engine = MeshEngine(id, store, bus.registerPeer(id.peerIdHex, address = "SIM:C1"), config = fastTestConfig())
        val channel = engine.joinChannel(passphrase = "cache-test-passphrase", name = "Cache")
        val uuid = "cccccccc-0000-0000-0000-000000000001"

        channel.publish(RecordTypes.MATCH_REPORT, """{"v":1}""", uuid = uuid)
        assertEquals("""{"v":1}""", channel.observeRecords().first().single().jsonPayload)

        // Same UUID, different ciphertext (fresh IV) -> cache must miss and decrypt the new Envelope.
        channel.clearLocalRecords()
        val key = HawkNetCrypto.deriveKeyFromPassphrase("cache-test-passphrase")
        val replacement = HawkNetCrypto.sealEnvelope(
            keyBytes = key,
            uuid = uuid,
            channelId = HawkNetProtocol.fromHex(channel.channelIdHex),
            createdAtMs = 2_000L,
            plaintext = RecordPlaintext(RecordTypes.PIT_REPORT, id.peerIdHex, """{"v":2}"""),
        )
        store.insertIgnore(replacement.toStored(receivedAtMs = 2_000L))

        val reread = channel.observeRecords().first().single()
        assertEquals("""{"v":2}""", reread.jsonPayload)
        assertEquals(RecordTypes.PIT_REPORT, reread.recordType)
        assertEquals(reread, channel.getLatestByType(RecordTypes.PIT_REPORT))
        assertEquals(null, channel.getLatestByType(RecordTypes.MATCH_REPORT))
    }

    @Test
    fun getLatestByTypeReturnsNewestMatchingRecord() = runBlocking {
        val nowMs = AtomicLong(10_000L)
        val bus = SimulatedMeshBus()
        val id = PeerIdentity.fromHex("d1d2d3d4")
        val engine = MeshEngine(
            id,
            InMemoryMeshLocalStore(),
            bus.registerPeer(id.peerIdHex, address = "SIM:D1"),
            config = fastTestConfig(),
            clock = nowMs::get,
        )
        val channel = engine.createChannel(name = "Latest")
        channel.publish(RecordTypes.MATCH_REPORT, """{"n":1}""")
        nowMs.addAndGet(10)
        val newestMatch = channel.publish(RecordTypes.MATCH_REPORT, """{"n":2}""")
        nowMs.addAndGet(10)
        channel.publish(RecordTypes.PIT_REPORT, """{"n":3}""")

        assertEquals(newestMatch, channel.getLatestByType(RecordTypes.MATCH_REPORT))
    }

    @Test
    fun foreignEnvelopeWithSameUuidDoesNotShadowSubscribedRecord() = runBlocking {
        val bus = SimulatedMeshBus()
        val idAttacker = PeerIdentity.fromHex("00000001")
        val idVictim = PeerIdentity.fromHex("00000002")
        val idTeammate = PeerIdentity.fromHex("00000003")

        val transportAttacker = bus.registerPeer(idAttacker.peerIdHex, address = "SIM:ATTACKER")
        val transportVictim = bus.registerPeer(idVictim.peerIdHex, address = "SIM:VICTIM")
        val transportTeammate = bus.registerPeer(idTeammate.peerIdHex, address = "SIM:TEAM")

        // Phase 1: Attacker reaches Victim first; Teammate is not yet in range.
        bus.setLink(transportAttacker.address, transportVictim.address, rssi = -45)

        val attackerStore = InMemoryMeshLocalStore()
        val victimStore = InMemoryMeshLocalStore()
        val teammateStore = InMemoryMeshLocalStore()
        val engineAttacker = MeshEngine(idAttacker, attackerStore, transportAttacker, config = fastTestConfig())
        val engineVictim = MeshEngine(idVictim, victimStore, transportVictim, config = fastTestConfig())
        val engineTeammate = MeshEngine(idTeammate, teammateStore, transportTeammate, config = fastTestConfig())

        val sharedUuid = "deadbeef-1111-2222-3333-444444444444"

        try {
            val victimChannel = engineVictim.joinChannel(passphrase = "team-2713-secret", name = "2713")
            val teammateChannel = engineTeammate.joinChannel(passphrase = "team-2713-secret", name = "2713")
            val fakeChannel = engineAttacker.joinChannel(passphrase = "attacker-bogus-channel", name = "Fake")

            // Attacker publishes a foreign Record with the target UUID under an unsubscribed Channel.
            fakeChannel.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"forged":true}""",
                uuid = sharedUuid,
            )

            engineAttacker.start()
            engineVictim.start()

            // Wait until Victim relays the forged foreign Envelope in its Relay Buffer.
            awaitUntil {
                victimStore.getRelayBufferEnvelopes().any {
                    it.uuid == sharedUuid && it.channelIdHex == fakeChannel.channelIdHex
                }
            }

            // Phase 2: Teammate publishes the authentic Record with the same UUID (plus a regular Record so
            // BLE StateDigests differ and trigger a Sync Session) and comes in range of Victim.
            val authentic = teammateChannel.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"match":42,"authentic":true}""",
                uuid = sharedUuid,
            )
            teammateChannel.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"match":43,"authentic":true}""",
            )
            bus.setLink(transportTeammate.address, transportVictim.address, rssi = -45)
            engineTeammate.start()

            awaitUntil(timeoutMs = 2_000L) {
                victimChannel.observeRecords().first().any { it.uuid == sharedUuid }
            }

            val received = victimChannel.observeRecords().first().single { it.uuid == sharedUuid }
            assertEquals(authentic.jsonPayload, received.jsonPayload)
            assertEquals(idTeammate.peerIdHex, received.originPeerId)
        } finally {
            engineAttacker.stop()
            engineVictim.stop()
            engineTeammate.stop()
        }
    }

    @Test
    fun relayPeerForwardsAllChannelEnvelopesSharingUuidWithoutShadowing() = runBlocking {
        val bus = SimulatedMeshBus()
        val idRelay = PeerIdentity.fromHex("00000010")
        val idTeamA = PeerIdentity.fromHex("00000011")
        val idTeamB = PeerIdentity.fromHex("00000012")
        val idSubA = PeerIdentity.fromHex("00000013")
        val idSubB = PeerIdentity.fromHex("00000014")

        val tRelay = bus.registerPeer(idRelay.peerIdHex, address = "SIM:RELAY")
        val tTeamA = bus.registerPeer(idTeamA.peerIdHex, address = "SIM:TEAMA")
        val tTeamB = bus.registerPeer(idTeamB.peerIdHex, address = "SIM:TEAMB")
        val tSubA = bus.registerPeer(idSubA.peerIdHex, address = "SIM:SUBA")
        val tSubB = bus.registerPeer(idSubB.peerIdHex, address = "SIM:SUBB")

        val relayStore = InMemoryMeshLocalStore()
        val engineRelay = MeshEngine(idRelay, relayStore, tRelay, config = fastTestConfig())
        val engineTeamA = MeshEngine(idTeamA, InMemoryMeshLocalStore(), tTeamA, config = fastTestConfig())
        val engineTeamB = MeshEngine(idTeamB, InMemoryMeshLocalStore(), tTeamB, config = fastTestConfig())
        val engineSubA = MeshEngine(idSubA, InMemoryMeshLocalStore(), tSubA, config = fastTestConfig())
        val engineSubB = MeshEngine(idSubB, InMemoryMeshLocalStore(), tSubB, config = fastTestConfig())

        val sharedUuid = "cafebabe-1111-2222-3333-444444444444"

        try {
            val chA = engineTeamA.joinChannel(passphrase = "channel-alpha-secret", name = "Alpha")
            val chB = engineTeamB.joinChannel(passphrase = "channel-beta-secret", name = "Beta")
            val subChA = engineSubA.joinChannel(passphrase = "channel-alpha-secret", name = "Alpha")
            val subChB = engineSubB.joinChannel(passphrase = "channel-beta-secret", name = "Beta")

            chA.publish(RecordTypes.MATCH_REPORT, """{"team":"alpha"}""", uuid = sharedUuid)
            chA.publish(RecordTypes.MATCH_REPORT, """{"team":"alpha-extra"}""")
            chB.publish(RecordTypes.MATCH_REPORT, """{"team":"beta"}""", uuid = sharedUuid)
            chB.publish(RecordTypes.MATCH_REPORT, """{"team":"beta-extra"}""")

            // Both teams upload to Relay (which is subscribed to neither Channel).
            bus.setLink(tTeamA.address, tRelay.address, rssi = -45)
            bus.setLink(tTeamB.address, tRelay.address, rssi = -45)
            engineRelay.start()
            engineTeamA.start()
            engineTeamB.start()

            awaitUntil(timeoutMs = 2_000L) {
                val buffered = relayStore.getRelayBufferEnvelopes()
                buffered.any { it.channelIdHex == chA.channelIdHex && it.uuid == sharedUuid } &&
                    buffered.any { it.channelIdHex == chB.channelIdHex && it.uuid == sharedUuid }
            }

            // Subscribers for Alpha and Beta connect only to Relay.
            bus.setLink(tSubA.address, tRelay.address, rssi = -45)
            bus.setLink(tSubB.address, tRelay.address, rssi = -45)
            engineSubA.start()
            engineSubB.start()

            awaitUntil(timeoutMs = 2_000L) {
                subChA.observeRecords().first().any { it.uuid == sharedUuid } &&
                    subChB.observeRecords().first().any { it.uuid == sharedUuid }
            }

            assertEquals("""{"team":"alpha"}""", subChA.observeRecords().first().single { it.uuid == sharedUuid }.jsonPayload)
            assertEquals("""{"team":"beta"}""", subChB.observeRecords().first().single { it.uuid == sharedUuid }.jsonPayload)
        } finally {
            engineRelay.stop()
            engineTeamA.stop()
            engineTeamB.stop()
            engineSubA.stop()
            engineSubB.stop()
        }
    }

    @Test
    fun expiringForeignEnvelopeWithSameUuidDoesNotDeleteSubscribedRecord() = runBlocking {
        val nowMs = AtomicLong(100_000L)
        val bus = SimulatedMeshBus()
        val idVictim = PeerIdentity.fromHex("00000021")
        val idAttacker = PeerIdentity.fromHex("00000022")

        val tVictim = bus.registerPeer(idVictim.peerIdHex, address = "SIM:VICTIM2")
        val tAttacker = bus.registerPeer(idAttacker.peerIdHex, address = "SIM:ATTACKER2")
        bus.setLink(tVictim.address, tAttacker.address, rssi = -45)

        val shortTtlConfig = fastTestConfig().copy(
            relayBuffer = RelayBufferConfig(foreignTtlSec = 10),
        )
        val victimStore = InMemoryMeshLocalStore()
        val engineVictim = MeshEngine(idVictim, victimStore, tVictim, config = shortTtlConfig, clock = nowMs::get)
        val engineAttacker = MeshEngine(idAttacker, InMemoryMeshLocalStore(), tAttacker, config = shortTtlConfig, clock = nowMs::get)

        val sharedUuid = "feedface-1111-2222-3333-444444444444"

        try {
            val victimChannel = engineVictim.joinChannel(passphrase = "team-2713-secret", name = "2713")
            val fakeChannel = engineAttacker.joinChannel(passphrase = "attacker-foreign", name = "Fake")

            val subscribed = victimChannel.publish(RecordTypes.MATCH_REPORT, """{"keep":true}""", uuid = sharedUuid)
            fakeChannel.publish(RecordTypes.MATCH_REPORT, """{"ephemeral":true}""", uuid = sharedUuid)
            fakeChannel.publish(RecordTypes.MATCH_REPORT, """{"ephemeral":2}""")

            engineVictim.start()
            engineAttacker.start()

            awaitUntil(timeoutMs = 2_000L) {
                victimStore.getRelayBufferEnvelopes().any {
                    it.channelIdHex == fakeChannel.channelIdHex && it.uuid == sharedUuid
                }
            }

            // Disconnect attacker, advance clock past foreign TTL, and trigger digest refresh / pruning.
            bus.removeLink(tVictim.address, tAttacker.address)
            nowMs.addAndGet(20_000L)
            engineVictim.onLocalRecordsChanged()

            awaitUntil(timeoutMs = 2_000L) {
                victimStore.getRelayBufferEnvelopes().none { it.uuid == sharedUuid }
            }

            val remaining = victimChannel.observeRecords().first().single { it.uuid == sharedUuid }
            assertEquals(subscribed.jsonPayload, remaining.jsonPayload)
        } finally {
            engineVictim.stop()
            engineAttacker.stop()
        }
    }

    @Test
    fun unverifiedRelayEntryUnderSubscribedChannelDoesNotBlockVerifiedRecord() = runBlocking {
        val bus = SimulatedMeshBus()
        val idVictim = PeerIdentity.fromHex("00000031")
        val idTeammate = PeerIdentity.fromHex("00000032")

        val tVictim = bus.registerPeer(idVictim.peerIdHex, address = "SIM:VICTIM3")
        val tTeammate = bus.registerPeer(idTeammate.peerIdHex, address = "SIM:TEAM3")
        bus.setLink(tVictim.address, tTeammate.address, rssi = -45)

        val victimStore = InMemoryMeshLocalStore()
        val engineVictim = MeshEngine(idVictim, victimStore, tVictim, config = fastTestConfig())
        val engineTeammate = MeshEngine(idTeammate, InMemoryMeshLocalStore(), tTeammate, config = fastTestConfig())

        val sharedUuid = "b00b0000-1111-2222-3333-444444444444"

        try {
            val victimChannel = engineVictim.joinChannel(passphrase = "team-2713-secret", name = "2713")
            val teammateChannel = engineTeammate.joinChannel(passphrase = "team-2713-secret", name = "2713")

            // Seed an unverified isRelayBuffer=true row under the subscribed channelIdHex with garbage ciphertext.
            victimStore.insertIgnore(
                StoredEnvelope(
                    uuid = sharedUuid,
                    channelIdHex = victimChannel.channelIdHex,
                    protocolVersion = HawkNetProtocol.PROTOCOL_VERSION,
                    flags = 0,
                    createdAtMs = 1_000L,
                    ttlSec = 3600,
                    hopCount = 1,
                    maxHops = 5,
                    payloadBytes = ByteArray(40) { 0x7f },
                    receivedAtMs = 1_000L,
                    isRelayBuffer = true,
                ),
            )

            // Teammate publishes the authentic Record with the same UUID plus another Record so StateDigests differ.
            val authentic = teammateChannel.publish(RecordTypes.MATCH_REPORT, """{"verified":true}""", uuid = sharedUuid)
            teammateChannel.publish(RecordTypes.MATCH_REPORT, """{"verified":"extra"}""")

            engineVictim.start()
            engineTeammate.start()

            awaitUntil(timeoutMs = 2_000L) {
                victimChannel.observeRecords().first().any { it.uuid == sharedUuid }
            }

            val received = victimChannel.observeRecords().first().single { it.uuid == sharedUuid }
            assertEquals(authentic.jsonPayload, received.jsonPayload)
            assertTrue(victimStore.getRelayBufferEnvelopes().none { it.uuid == sharedUuid })
        } finally {
            engineVictim.stop()
            engineTeammate.stop()
        }
    }

    @Test
    fun publishCustomTtlSecIsStoredAndHonoredByRelayPeer() = runBlocking {
        val bus = SimulatedMeshBus()
        val now = AtomicLong(1_700_000_000_000L)
        val idPub = PeerIdentity.fromHex("10000001")
        val idRelay = PeerIdentity.fromHex("10000002")
        val storePub = InMemoryMeshLocalStore()
        val storeRelay = InMemoryMeshLocalStore()
        val enginePub = MeshEngine(
            identity = idPub,
            store = storePub,
            transport = bus.registerPeer(idPub.peerIdHex, "SIM:PUB"),
            config = fastTestConfig(),
            clock = now::get,
        )
        val engineRelay = MeshEngine(
            identity = idRelay,
            store = storeRelay,
            transport = bus.registerPeer(idRelay.peerIdHex, "SIM:RLY"),
            config = fastTestConfig().copy(
                relayBuffer = RelayBufferConfig(foreignTtlSec = 86_400),
            ),
            clock = now::get,
        )

        try {
            val channel = enginePub.createChannel(name = "2713")
            channel.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"match":42}""",
                uuid = "cccccccc-cccc-cccc-cccc-cccccccccccc",
                ttlSec = 43_200,
            )

            enginePub.start()
            engineRelay.start()

            awaitUntil { storeRelay.getRelayBufferEnvelopes().size == 1 }
            val relayed = storeRelay.getRelayBufferEnvelopes().single()
            assertEquals(43_200, relayed.ttlSec)

            // Advance 3 hours (past default 2h TTL, well inside 12h custom TTL): still retained!
            now.addAndGet(3L * 3_600_000L)
            delay(50)
            assertEquals(1, storeRelay.getRelayBufferEnvelopes().size)
        } finally {
            enginePub.stop()
            engineRelay.stop()
        }
    }

    @Test
    fun setRelayRoleUpdatesWillingnessLiveAndClearRelayBufferKeepsSubscribed() = runBlocking {
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("20000001")
        val idB = PeerIdentity.fromHex("20000002")
        val storeA = InMemoryMeshLocalStore()
        val storeB = InMemoryMeshLocalStore()
        val engineA = MeshEngine(
            identity = idA,
            store = storeA,
            transport = bus.registerPeer(idA.peerIdHex, "SIM:A2"),
            config = fastTestConfig().copy(relayRole = HawkNetRelayRole.PREFERRED),
        )
        val engineB = MeshEngine(
            identity = idB,
            store = storeB,
            transport = bus.registerPeer(idB.peerIdHex, "SIM:B2"),
            config = fastTestConfig(),
        )

        try {
            val chA = engineA.createChannel(name = "A")
            val chB = engineB.createChannel(name = "B")
            chA.publish(RecordTypes.HEARTBEAT, """{"peer":"A"}""", uuid = "aaaa0000-0000-0000-0000-000000000001")
            chB.publish(RecordTypes.HEARTBEAT, """{"peer":"B"}""", uuid = "bbbb0000-0000-0000-0000-000000000001")

            engineA.start()
            engineB.start()

            assertEquals(RelayWillingness.PREFERRED, engineA.stats.value.localRelayWillingness)
            awaitUntil { engineA.stats.value.relayBufferRecordCount == 1 }

            // Live role switch without stopping Mesh
            engineA.setRelayRole(HawkNetRelayRole.BACKBONE)
            assertEquals(RelayWillingness.BACKBONE, engineA.stats.value.localRelayWillingness)
            awaitUntil { engineB.peers.value.any { it.peerIdHex == idA.peerIdHex && it.relayWillingness == RelayWillingness.BACKBONE } }

            // Clear Relay Buffer removes foreign Record while keeping subscribed Record intact
            engineB.stop()
            engineA.clearRelayBuffer()
            awaitUntil { engineA.stats.value.relayBufferRecordCount == 0 }
            assertEquals(1, engineA.stats.value.subscribedRecordCount)
            assertEquals(1, chA.observeRecords().first().size)
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    private fun fastTestConfig() = MeshEngineConfig(
        schedulerIntervalMs = 15L,
        stalePeerTimeoutMs = 5_000L,
        syncRetryCooldownMs = 40L,
        digestDebounceMs = 10L,
        sessionTimeoutMs = 5_000L,
    )
}
