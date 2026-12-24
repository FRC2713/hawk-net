package org.frc2713.hawknet.engine

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.frc2713.hawknet.ble.ServerConnectionRegistry
import org.frc2713.hawknet.protocol.FrameReassembler
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

class ServerSessionAndReassemblerSecurityTest {

    private class IdleMeshConnection(
        override val remoteAddress: String = "SIM:IDLE",
        override val mtu: Int = HawkNetProtocol.REQUESTED_MTU,
    ) : MeshConnection {
        private val inbound = Channel<ByteArray>(Channel.UNLIMITED)
        override val incomingFrames: ReceiveChannel<ByteArray> = inbound
        val closed = AtomicBoolean(false)

        fun pushRawFrame(frame: ByteArray) {
            inbound.trySend(frame)
        }

        override suspend fun sendFrame(frame: ByteArray) = Unit

        override fun close() {
            closed.set(true)
            inbound.close()
        }
    }

    @Test
    fun runServerEnforcesSessionTimeoutAndClosesIdleConnection() = runBlocking {
        val conn = IdleMeshConnection()
        val callbacks = MeshSyncCallbacks(
            getLocalManifestSnapshot = { LocalManifestSnapshot(emptyList(), emptyMap()) },
            computeWantedUuids = { emptyList() },
            getForwardableEnvelopes = { _, _ -> emptyFlow() },
            onRecordReceived = { true },
            log = {},
        )

        withTimeout(2_000L) {
            MeshSyncSession.runServer(
                connection = conn,
                callbacks = callbacks,
                timeoutMs = 150L,
                idleFrameTimeoutMs = 5_000L,
            )
        }

        assertTrue("Idle server session must close connection on session timeout", conn.closed.get())
    }

    @Test
    fun runServerEnforcesIdleFrameTimeoutEvenWhenSessionTimeoutIsLonger() = runBlocking {
        val conn = IdleMeshConnection()
        val callbacks = MeshSyncCallbacks(
            getLocalManifestSnapshot = { LocalManifestSnapshot(emptyList(), emptyMap()) },
            computeWantedUuids = { emptyList() },
            getForwardableEnvelopes = { _, _ -> emptyFlow() },
            onRecordReceived = { true },
            log = {},
        )

        withTimeout(2_000L) {
            MeshSyncSession.runServer(
                connection = conn,
                callbacks = callbacks,
                timeoutMs = 10_000L,
                idleFrameTimeoutMs = 120L,
            )
        }

        assertTrue("Idle server session must close connection on per-frame idle timeout", conn.closed.get())
    }

    @Test
    fun frameReassemblerRejectsTotalChunksAboveCap() {
        val reassembler = FrameReassembler()
        val frame = ByteBuffer.allocate(HawkNetProtocol.FRAME_HEADER_BYTES + 4)
            .order(ByteOrder.BIG_ENDIAN)
            .put(HawkNetProtocol.PROTOCOL_VERSION.toByte())
            .put(HawkNetProtocol.FRAME_MANIFEST)
            .putShort(1) // transferId
            .putShort(0) // chunkIndex
            .putShort(65_535.toShort()) // oversized totalChunks
            .putInt(0)
            .array()

        assertNull(reassembler.onFrame(frame))
        assertEquals(
            "Frame with totalChunks exceeding cap must not create an in-flight entry",
            0,
            reassembler.inFlightCount,
        )
    }

    @Test
    fun serverConnectionRegistryCapsConcurrentConnectionsAndAllowsCleanup() {
        val registry = ServerConnectionRegistry<String>(maxConnections = 3)
        assertNotNull(registry.getOrCreate("AA:01") { "conn1" })
        assertNotNull(registry.getOrCreate("AA:02") { "conn2" })
        assertNotNull(registry.getOrCreate("AA:03") { "conn3" })

        // Existing address still resolves even at cap
        val existing = registry.getOrCreate("AA:02") { "should-not-create" }
        assertNotNull(existing)
        assertEquals("conn2", existing!!.connection)
        assertEquals(false, existing.created)

        // New address beyond cap is rejected
        assertNull(registry.getOrCreate("AA:04") { "conn4" })
        assertEquals(3, registry.size)

        // Closing/removing frees a slot
        assertTrue(registry.removeIfSame("AA:01", "conn1"))
        assertEquals(2, registry.size)
        val created = registry.getOrCreate("AA:04") { "conn4" }
        assertNotNull(created)
        assertEquals(true, created!!.created)
    }
}
