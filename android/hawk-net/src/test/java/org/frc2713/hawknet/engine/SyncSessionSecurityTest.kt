package org.frc2713.hawknet.engine

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.protocol.ChannelBucketRequest
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.FrameCodec
import org.frc2713.hawknet.protocol.FrameReassembler
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordEnvelope
import org.frc2713.hawknet.protocol.RecordPlaintext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SyncSessionSecurityTest {

    private class ScriptedMeshConnection(
        override val remoteAddress: String = "SIM:ATTACKER",
        override val mtu: Int = HawkNetProtocol.REQUESTED_MTU,
    ) : MeshConnection {
        private val inbound = Channel<ByteArray>(Channel.UNLIMITED)
        override val incomingFrames: ReceiveChannel<ByteArray> = inbound

        val sentMessages = mutableListOf<HawkNetMessage>()
        private val reassembler = FrameReassembler()
        private val transferId = AtomicInteger(1)
        val closed = AtomicBoolean(false)

        fun pushFromRemote(message: HawkNetMessage) {
            val frames = FrameCodec.encode(message, transferId.getAndIncrement(), mtu)
            for (f in frames) {
                inbound.trySend(f)
            }
        }

        fun closeInbound() {
            inbound.close()
        }

        override suspend fun sendFrame(frame: ByteArray) {
            if (closed.get()) error("Connection closed")
            reassembler.onFrame(frame)?.let { sentMessages.add(it) }
        }

        override fun close() {
            closed.set(true)
            inbound.close()
        }
    }

    private fun sampleEnvelope(uuid: String, channelKey: ByteArray = HawkNetCrypto.generateChannelKey()): RecordEnvelope {
        val channelId = HawkNetCrypto.deriveChannelId(channelKey)
        return HawkNetCrypto.sealEnvelope(
            keyBytes = channelKey,
            uuid = uuid,
            channelId = channelId,
            createdAtMs = 1_000L,
            plaintext = RecordPlaintext(RecordTypes.MATCH_REPORT, "aaaaaaaa", """{"m":1}"""),
        )
    }

    @Test
    fun unsolicitedRecordNotInWantIsRejected() = runBlocking {
        val conn = ScriptedMeshConnection()
        val received = mutableListOf<RecordEnvelope>()
        val wantedUuid = "11111111-1111-1111-1111-111111111111"
        val unsolicitedUuid = "22222222-2222-2222-2222-222222222222"
        val chKey = HawkNetCrypto.generateChannelKey()
        val chIdHex = HawkNetCrypto.deriveChannelIdHex(chKey)

        val callbacks = MeshSyncCallbacks(
            getLocalManifestSnapshot = { LocalManifestSnapshot(emptyList(), emptyMap()) },
            computeWantedUuids = { listOf(wantedUuid) },
            getForwardableEnvelopes = { _, _ -> emptyList() },
            onRecordReceived = { env ->
                received.add(env)
                true
            },
            log = {},
        )

        val serverJob = launch {
            MeshSyncSession.runServer(conn, callbacks)
        }

        conn.pushFromRemote(
            HawkNetMessage.Manifest(
                listOf(
                    ChannelManifest.fromUuids(
                        channelIdHex = chIdHex,
                        isSubscribed = true,
                        uuids = listOf(wantedUuid),
                    ),
                ),
            ),
        )
        conn.pushFromRemote(HawkNetMessage.Record(sampleEnvelope(unsolicitedUuid, chKey)))
        conn.pushFromRemote(HawkNetMessage.Record(sampleEnvelope(wantedUuid, chKey)))
        // Duplicate of already-received wantedUuid must also be rejected
        conn.pushFromRemote(HawkNetMessage.Record(sampleEnvelope(wantedUuid, chKey)))
        conn.pushFromRemote(HawkNetMessage.Want(emptyList()))
        conn.pushFromRemote(HawkNetMessage.SyncDone)
        conn.closeInbound()
        serverJob.join()

        assertEquals(
            "Only the single requested UUID should be accepted",
            listOf(wantedUuid),
            received.map { it.uuid },
        )
    }

    @Test
    fun duplicateManifestAbortsSessionAndClosesConnection() = runBlocking {
        val conn = ScriptedMeshConnection()
        val manifestCalls = AtomicInteger(0)
        val callbacks = MeshSyncCallbacks(
            getLocalManifestSnapshot = { LocalManifestSnapshot(emptyList(), emptyMap()) },
            computeWantedUuids = { emptyList() },
            getForwardableEnvelopes = { _, _ -> emptyList() },
            onRemoteManifest = { manifestCalls.incrementAndGet() },
            onRecordReceived = { true },
            log = {},
        )

        val serverJob = launch {
            MeshSyncSession.runServer(conn, callbacks)
        }

        conn.pushFromRemote(HawkNetMessage.Manifest(emptyList()))
        conn.pushFromRemote(HawkNetMessage.Manifest(emptyList()))
        withTimeout(2_000L) { serverJob.join() }

        assertEquals("Second MANIFEST must not invoke onRemoteManifest", 1, manifestCalls.get())
        assertTrue("Connection must be closed after protocol violation", conn.closed.get())
    }

    @Test
    fun wantBeforeManifestAbortsSessionAndClosesConnection() = runBlocking {
        val conn = ScriptedMeshConnection()
        val forwardCalls = AtomicInteger(0)
        val callbacks = MeshSyncCallbacks(
            getLocalManifestSnapshot = { LocalManifestSnapshot(emptyList(), emptyMap()) },
            computeWantedUuids = { emptyList() },
            getForwardableEnvelopes = { _, _ ->
                forwardCalls.incrementAndGet()
                emptyList()
            },
            onRecordReceived = { true },
            log = {},
        )

        val serverJob = launch {
            MeshSyncSession.runServer(conn, callbacks)
        }

        conn.pushFromRemote(HawkNetMessage.Want(listOf("11111111-1111-1111-1111-111111111111")))
        withTimeout(2_000L) { serverJob.join() }

        assertEquals("WANT before MANIFEST must not forward records", 0, forwardCalls.get())
        assertTrue("Connection must be closed after out-of-order WANT", conn.closed.get())
    }

    @Test
    fun unsolicitedBucketUuidsAbortsSession() = runBlocking {
        val conn = ScriptedMeshConnection()
        val callbacks = MeshSyncCallbacks(
            getLocalManifestSnapshot = { LocalManifestSnapshot(emptyList(), emptyMap()) },
            computeWantedUuids = { emptyList() },
            getForwardableEnvelopes = { _, _ -> emptyList() },
            onRecordReceived = { true },
            log = {},
        )

        val serverJob = launch {
            MeshSyncSession.runServer(conn, callbacks)
        }

        conn.pushFromRemote(HawkNetMessage.Manifest(emptyList()))
        conn.pushFromRemote(HawkNetMessage.BucketUuids(emptyList()))
        withTimeout(2_000L) { serverJob.join() }

        assertTrue("Unsolicited BUCKET_UUIDS must close connection", conn.closed.get())
    }

    @Test
    fun duplicateChannelIdsInSingleManifestDoNotInflateEncounterScore() {
        val table = EncounterTable()
        val fakeChannelId = "0102030405060708"
        val repeated = List(50) {
            ChannelManifest.fromUuids(
                channelIdHex = fakeChannelId,
                isSubscribed = true,
                uuids = emptyList(),
            )
        }

        table.recordRemoteManifest(
            remoteManifest = repeated,
            localSubscribedChannelIds = emptySet(),
            nowMs = 10_000L,
        )

        // Single direct encounter: round(0.75 * 255) = 191, NOT 255 from 50x compounding.
        assertEquals(191, table.scoreFor(fakeChannelId, 10_000L))
    }

    @Test
    fun duplicateUuidsInWantDoNotAmplifyForwardedRecords() = runBlocking {
        val store = InMemoryMeshLocalStore()
        val chKey = HawkNetCrypto.generateChannelKey()
        val chIdHex = HawkNetCrypto.deriveChannelIdHex(chKey)
        val uuid = "33333333-3333-3333-3333-333333333333"
        val env = sampleEnvelope(uuid, chKey)
        store.insertIgnore(env.toStored(receivedAtMs = 1_000L))

        val transport = SimulatedMeshBus().registerPeer("00000001")
        val engine = MeshEngine(
            identity = PeerIdentity.fromHex("00000001"),
            store = store,
            transport = transport,
            clock = { 2_000L },
        )

        val conn = ScriptedMeshConnection()
        val serverJob = launch {
            // Invoke via MeshSyncSession using MeshEngine's callbacks indirectly via transport
            val callbacks = MeshSyncCallbacks(
                getLocalManifestSnapshot = { LocalManifestSnapshot(emptyList(), emptyMap()) },
                computeWantedUuids = { emptyList() },
                getForwardableEnvelopes = { uuids, _ ->
                    // Mirror MeshEngine.getForwardableEnvelopesInOrder behavior via store
                    val byUuid = store.getByUuids(uuids).associateBy { it.uuid }
                    uuids.mapNotNull { byUuid[it] }
                },
                onRecordReceived = { true },
                log = {},
            )
            MeshSyncSession.runServer(conn, callbacks)
        }

        // Send a WANT repeating the same UUID 100 times
        conn.pushFromRemote(HawkNetMessage.Manifest(emptyList()))
        conn.pushFromRemote(HawkNetMessage.Want(List(100) { uuid }))
        conn.pushFromRemote(HawkNetMessage.SyncDone)
        conn.closeInbound()
        serverJob.join()
        engine.stop()

        val sentRecords = conn.sentMessages.filterIsInstance<HawkNetMessage.Record>()
        assertEquals("Duplicate UUIDs in WANT must only send each record once", 1, sentRecords.size)
    }

    @Test
    fun duplicateChannelIdsInBucketReqAreDeduplicated() {
        val chId = "aaaaaaaaaaaaaaaa"
        val snapshot = LocalManifestSnapshot(
            manifest = emptyList(),
            uuidsByChannel = mapOf(chId to listOf("11111111-1111-1111-1111-111111111111")),
        )
        val repeatedReqs = List(50) {
            ChannelBucketRequest(chId, HawkNetProtocol.ALL_BUCKETS_MASK)
        }

        val response = snapshot.uuidsForBucketRequests(repeatedReqs)
        assertEquals("Duplicate channelIdHex in BUCKET_REQ must be deduplicated", 1, response.size)
    }
}
