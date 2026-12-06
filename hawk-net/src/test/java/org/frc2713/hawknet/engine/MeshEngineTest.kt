package org.frc2713.hawknet.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class MeshEngineTest {

    @Test
    fun startPublishAndClearUpdatesLocalStoreDigestAndAdvertisement() = runBlocking {
        val bus = SimulatedMeshBus()
        val store = InMemoryMeshLocalStore()
        val identity = PeerIdentity.fromHex("a1b2c3d4")
        val transport = bus.registerPeer(identity.peerIdHex, address = "SIM:A1")
        val engine = MeshEngine(
            identity = identity,
            store = store,
            transport = transport,
            config = fastTestConfig(),
        )

        val emptyDigestHex = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(emptyList()))

        try {
            assertFalse(engine.isRunning.value)
            engine.start()
            awaitUntil { engine.isRunning.value && engine.localDigestHex.value == emptyDigestHex }

            val initialAd = transport.lastAdvertisedServiceData
            assertEquals(identity.peerIdHex to emptyDigestHex, initialAd?.let(HawkNetProtocol::decodeServiceData))

            val published = engine.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"match":1,"team":2713}""",
                uuid = "11111111-1111-1111-1111-111111111111",
            )
            assertEquals("11111111-1111-1111-1111-111111111111", published.uuid)
            assertEquals(identity.peerIdHex, published.originPeerId)
            assertEquals(0, published.hopCount)

            val expectedDigestHex = HawkNetProtocol.toHex(
                HawkNetProtocol.computeStateDigest(listOf(published.uuid)),
            )
            awaitUntil { engine.localDigestHex.value == expectedDigestHex }
            assertNotEquals(emptyDigestHex, engine.localDigestHex.value)
            assertEquals(
                identity.peerIdHex to expectedDigestHex,
                transport.lastAdvertisedServiceData?.let(HawkNetProtocol::decodeServiceData),
            )
            assertEquals(listOf(published), engine.observeRecords().first())
            assertEquals(published, engine.getLatestByType(RecordTypes.MATCH_REPORT))

            engine.clearLocalRecords()
            awaitUntil { engine.localDigestHex.value == emptyDigestHex }
            assertTrue(engine.observeRecords().first().isEmpty())
            assertEquals(
                identity.peerIdHex to emptyDigestHex,
                transport.lastAdvertisedServiceData?.let(HawkNetProtocol::decodeServiceData),
            )
        } finally {
            engine.stop()
        }
    }

    @Test
    fun twoPeersDiscoverAndSyncBidirectionallyWithHigherPeerIdInitiating() = runBlocking {
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:01")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:02")

        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), transportA, config = fastTestConfig())
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), transportB, config = fastTestConfig())

        try {
            val recA = engineA.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"from":"A","match":12}""",
                uuid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
            )
            val recB = engineB.publish(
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
            assertTrue("Higher peer ID should initiate", transportB.initiatedSessions >= 1)

            val recordsOnA = engineA.observeRecords().first().associateBy { it.uuid }
            val recordsOnB = engineB.observeRecords().first().associateBy { it.uuid }
            assertEquals(2, recordsOnA.size)
            assertEquals(2, recordsOnB.size)

            assertEquals(0, recordsOnA.getValue(recA.uuid).hopCount)
            assertEquals(1, recordsOnA.getValue(recB.uuid).hopCount)
            assertEquals(idB.peerIdHex, recordsOnA.getValue(recB.uuid).originPeerId)
            assertEquals(recB.jsonPayload, recordsOnA.getValue(recB.uuid).jsonPayload)

            assertEquals(0, recordsOnB.getValue(recB.uuid).hopCount)
            assertEquals(1, recordsOnB.getValue(recA.uuid).hopCount)
            assertEquals(idA.peerIdHex, recordsOnB.getValue(recA.uuid).originPeerId)
            assertEquals(recA.jsonPayload, recordsOnB.getValue(recA.uuid).jsonPayload)

            val peerBonA = engineA.peers.value.single { it.peerIdHex == idB.peerIdHex }
            val peerAonB = engineB.peers.value.single { it.peerIdHex == idA.peerIdHex }
            assertFalse(peerBonA.weInitiate)
            assertTrue(peerAonB.weInitiate)
        } finally {
            engineA.stop()
            engineB.stop()
        }
    }

    @Test
    fun recordRelaysAcrossMultipleHopsInIndirectTopology() = runBlocking {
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
            engineA.start()
            engineB.start()
            engineC.start()

            val recA = engineA.publish(
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"match":42,"team":2713}""",
                uuid = "11111111-2222-3333-4444-555555555555",
            )

            awaitUntil {
                engineC.observeRecords().first().any { it.uuid == recA.uuid }
            }

            val recOnB = engineB.observeRecords().first().single { it.uuid == recA.uuid }
            val recOnC = engineC.observeRecords().first().single { it.uuid == recA.uuid }
            assertEquals(1, recOnB.hopCount)
            assertEquals(2, recOnC.hopCount)
            assertEquals(idA.peerIdHex, recOnC.originPeerId)
            assertEquals(recA.jsonPayload, recOnC.jsonPayload)

            assertFalse("A and C should not directly see each other", engineA.peers.value.any { it.peerIdHex == idC.peerIdHex })
            assertFalse("C and A should not directly see each other", engineC.peers.value.any { it.peerIdHex == idA.peerIdHex })
        } finally {
            engineA.stop()
            engineB.stop()
            engineC.stop()
        }
    }

    @Test
    fun idleSyncedPeersStaySilentAndClearingLocalRecordsTriggersResync() = runBlocking {
        val bus = SimulatedMeshBus()
        val idA = PeerIdentity.fromHex("00000001")
        val idB = PeerIdentity.fromHex("00000002")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:A")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:B")

        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), transportA, config = fastTestConfig())
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), transportB, config = fastTestConfig())

        try {
            val rec = engineB.publish(
                recordType = RecordTypes.SCHEDULE,
                jsonPayload = """{"event":"2026mawor"}""",
                uuid = "cccccccc-cccc-cccc-cccc-cccccccccccc",
            )
            engineA.start()
            engineB.start()

            awaitUntil {
                engineA.observeRecords().first().any { it.uuid == rec.uuid } &&
                    engineB.peers.value.any { it.peerIdHex == idA.peerIdHex && it.isInSync }
            }

            val sessionsAfterConverge = transportB.initiatedSessions
            delay(120L)
            assertEquals("Idle synced peers must not reopen sessions", sessionsAfterConverge, transportB.initiatedSessions)

            // Wipe A locally; B should detect digest change and re-sync the record back to A.
            engineA.clearLocalRecords()
            awaitUntil {
                engineA.observeRecords().first().any { it.uuid == rec.uuid }
            }
            assertTrue("B should have initiated a new session after A cleared", transportB.initiatedSessions > sessionsAfterConverge)
        } finally {
            engineA.stop()
            engineB.stop()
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
            engineWeak.publish(RecordTypes.HEARTBEAT, """{"peer":"weak"}""", uuid = "11111111-0000-0000-0000-000000000001")
            engineStrong.publish(RecordTypes.HEARTBEAT, """{"peer":"strong"}""", uuid = "22222222-0000-0000-0000-000000000002")

            engineWeak.start()
            engineStrong.start()
            // Wait until both non-initiators have published their advertisements before starting initiator.
            awaitUntil {
                transportWeak.lastAdvertisedServiceData != null &&
                    transportStrong.lastAdvertisedServiceData != null
            }

            engineInit.start()
            awaitUntil { engineInit.observeRecords().first().size == 2 }

            assertTrue("Expected at least 2 sessions initiated", transportInit.initiatedPeerIds.size >= 2)
            assertEquals("Stronger RSSI peer must be synced first", idStrong.peerIdHex, transportInit.initiatedPeerIds.first())

            // Peers leave BLE range (stop advertising), then virtual clock advances past stalePeerTimeoutMs.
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
    fun syncsMultiKilobyteRecordOverMinimumBleMtu23() = runBlocking {
        val bus = SimulatedMeshBus(defaultMtu = HawkNetProtocol.DEFAULT_MTU)
        val idA = PeerIdentity.fromHex("00000010")
        val idB = PeerIdentity.fromHex("00000020")
        val transportA = bus.registerPeer(idA.peerIdHex, address = "SIM:10")
        val transportB = bus.registerPeer(idB.peerIdHex, address = "SIM:20")

        val engineA = MeshEngine(idA, InMemoryMeshLocalStore(), transportA, config = fastTestConfig())
        val engineB = MeshEngine(idB, InMemoryMeshLocalStore(), transportB, config = fastTestConfig())

        try {
            val largePayload = """{"notes":"${"z".repeat(4096)}"}"""
            val rec = engineA.publish(
                recordType = RecordTypes.SUPER_SCOUT_NOTE,
                jsonPayload = largePayload,
                uuid = "dddddddd-dddd-dddd-dddd-dddddddddddd",
            )
            engineA.start()
            engineB.start()

            awaitUntil { engineB.observeRecords().first().any { it.uuid == rec.uuid } }
            val received = engineB.observeRecords().first().single { it.uuid == rec.uuid }
            assertEquals(largePayload, received.jsonPayload)
            assertEquals(1, received.hopCount)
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
