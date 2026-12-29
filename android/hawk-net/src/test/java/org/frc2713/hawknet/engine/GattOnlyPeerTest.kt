package org.frc2713.hawknet.engine

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GATT-only Peers (PROTOCOL.md §2): Apple devices can't put Service Data in a Scan Response, so they
 * advertise only the Primary Service UUID and initiate every Sync Session with Service-Data Peers.
 */
class GattOnlyPeerTest {

    /**
     * Models CoreBluetooth: the Peer scans and serves GATT normally, but its advertisement carries no
     * Service Data, so other Peers never get its Beacon from a scan.
     */
    private class NoServiceDataTransport(private val delegate: SimulatedMeshTransport) : MeshTransport by delegate {
        @Volatile
        var lastBeacon: ByteArray? = null
            private set

        override suspend fun updateAdvertisement(serviceData: ByteArray) {
            lastBeacon = serviceData.copyOf()
        }
    }

    @Test
    fun gattOnlyPeerInitiatesEvenWhenPairwiseHashPicksTheAndroidPeer() = runBlocking {
        runTwoPeerSync(beaconVisibleToAndroid = false)
    }

    @Test
    fun androidPeerDefersToGattOnlyPeerWhoseBeaconItCanSee() = runBlocking {
        runTwoPeerSync(beaconVisibleToAndroid = true)
    }

    private suspend fun runTwoPeerSync(beaconVisibleToAndroid: Boolean) {
        val bus = SimulatedMeshBus()
        // Pairwise-Hash alone makes 00000002 the initiator for this pair (conformance tiebreak.json).
        val appleId = PeerIdentity.fromHex("00000001")
        val androidId = PeerIdentity.fromHex("00000002")
        assertTrue(HawkNetProtocol.shouldInitiate(androidId.peerIdHex, appleId.peerIdHex))

        val appleSim = bus.registerPeer(appleId.peerIdHex, address = "SIM:APPLE")
        val appleTransport: MeshTransport = if (beaconVisibleToAndroid) appleSim else NoServiceDataTransport(appleSim)
        val androidTransport = bus.registerPeer(androidId.peerIdHex, address = "SIM:ANDROID")

        val apple = MeshEngine(appleId, InMemoryMeshLocalStore(), appleTransport, config = fastTestConfig(gattOnly = true))
        val android = MeshEngine(androidId, InMemoryMeshLocalStore(), androidTransport, config = fastTestConfig())

        try {
            val chApple = apple.createChannel(name = "2713")
            val chAndroid = android.joinFromUri(chApple.toInviteUri())
            val recApple = chApple.publish(RecordTypes.MATCH_REPORT, """{"from":"iphone"}""", uuid = "aaaaaaaa-0000-0000-0000-000000000001")
            val recAndroid = chAndroid.publish(RecordTypes.MATCH_REPORT, """{"from":"tablet"}""", uuid = "bbbbbbbb-0000-0000-0000-000000000002")

            apple.start()
            android.start()

            val expectedDigest = HawkNetProtocol.toHex(
                HawkNetProtocol.computeStateDigest(listOf(recApple.uuid, recAndroid.uuid).sorted()),
            )
            awaitUntil(timeoutMs = 5_000L) {
                apple.localDigestHex.value == expectedDigest && android.localDigestHex.value == expectedDigest
            }

            assertTrue("GATT-only Peer must initiate", appleSim.initiatedSessions >= 1)
            assertEquals("Service-Data Peer must never initiate toward a GATT-only Peer", 0, androidTransport.initiatedSessions)
            assertEquals(0, bus.simultaneousDualInitCollisions)
            assertEquals(2, chApple.observeRecords().first().size)
            assertEquals(2, chAndroid.observeRecords().first().size)

            // The Beacon a GATT-only Peer serves has flags bit 2 set.
            val beacon = when (appleTransport) {
                is NoServiceDataTransport -> appleTransport.lastBeacon
                else -> appleSim.lastAdvertisedServiceData
            }
            val decoded = HawkNetProtocol.decodeServiceData(beacon!!)!!
            assertTrue(decoded.isGattOnly)
            assertEquals(appleId.peerIdHex, decoded.peerIdHex)

            val androidSeesApple = android.peers.value.any { it.peerIdHex == appleId.peerIdHex }
            assertEquals(beaconVisibleToAndroid, androidSeesApple)
            if (androidSeesApple) {
                assertEquals(false, android.peers.value.single { it.peerIdHex == appleId.peerIdHex }.weInitiate)
            }
            assertEquals(true, apple.peers.value.single { it.peerIdHex == androidId.peerIdHex }.weInitiate)
        } finally {
            apple.stop()
            android.stop()
        }
    }

    private fun fastTestConfig(gattOnly: Boolean = false) = MeshEngineConfig(
        schedulerIntervalMs = 15L,
        stalePeerTimeoutMs = 5_000L,
        syncRetryCooldownMs = 40L,
        digestDebounceMs = 10L,
        sessionTimeoutMs = 5_000L,
        gattOnly = gattOnly,
    )
}
