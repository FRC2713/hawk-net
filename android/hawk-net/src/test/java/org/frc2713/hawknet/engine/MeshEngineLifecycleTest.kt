package org.frc2713.hawknet.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import org.frc2713.hawknet.HawkNetClient
import org.frc2713.hawknet.HawkNetErrorReason
import org.frc2713.hawknet.HawkNetStartResult
import org.frc2713.hawknet.HawkNetState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class MeshEngineLifecycleTest {

    private class FakeTransport(
        var startResult: MeshTransportStartResult = MeshTransportStartResult.Started,
    ) : MeshTransport {
        var startCalls = 0
        var stopCalls = 0

        override fun start(callbacks: MeshTransportCallbacks): MeshTransportStartResult {
            startCalls++
            return startResult
        }

        override fun stop() {
            stopCalls++
        }

        override suspend fun updateAdvertisement(serviceData: ByteArray) {}

        override suspend fun openSession(peerAddress: String, peerIdHex: String): MeshConnection? = null
    }

    private class TrackingPowerProvider : DevicePowerStateProvider {
        var observing = false
        var closed = false

        override fun currentState(): DevicePowerState = DevicePowerState()

        override fun startObserving(onStateChanged: (DevicePowerState) -> Unit) {
            observing = true
        }

        override fun stopObserving() {
            observing = false
        }

        override fun close() {
            stopObserving()
            closed = true
        }
    }

    private fun createEngine(
        transport: MeshTransport = FakeTransport(),
        powerProvider: DevicePowerStateProvider = TrackingPowerProvider(),
    ): MeshEngine = MeshEngine(
        identity = PeerIdentity.fromHex("a1b2c3d4"),
        store = InMemoryMeshLocalStore(),
        transport = transport,
        dispatcher = Dispatchers.Unconfined,
        powerStateProvider = powerProvider,
    )

    @Test
    fun `start returns Started then AlreadyRunning and stop returns to Stopped`() {
        val transport = FakeTransport()
        val engine = createEngine(transport = transport)

        assertEquals(HawkNetState.Stopped, engine.state.value)
        assertFalse(engine.isRunning.value)

        assertEquals(HawkNetStartResult.Started, engine.start())
        assertEquals(HawkNetState.Running, engine.state.value)
        assertTrue(engine.isRunning.value)

        assertEquals(HawkNetStartResult.AlreadyRunning, engine.start())
        assertEquals(1, transport.startCalls)

        engine.stop()
        assertEquals(HawkNetState.Stopped, engine.state.value)
        assertFalse(engine.isRunning.value)
        assertEquals(1, transport.stopCalls)
    }

    @Test
    fun `start surfaces typed Failure and Error state when transport fails`() {
        val power = TrackingPowerProvider()
        val transport = FakeTransport(
            startResult = MeshTransportStartResult.Failed(
                reason = HawkNetErrorReason.BLUETOOTH_DISABLED,
                message = "Bluetooth is off",
            ),
        )
        val engine = createEngine(transport = transport, powerProvider = power)

        val result = engine.start()
        assertEquals(
            HawkNetStartResult.Failure(HawkNetErrorReason.BLUETOOTH_DISABLED, "Bluetooth is off"),
            result,
        )
        assertEquals(
            HawkNetState.Error(HawkNetErrorReason.BLUETOOTH_DISABLED, "Bluetooth is off"),
            engine.state.value,
        )
        assertFalse(engine.isRunning.value)
        assertFalse(power.observing)

        // Recovery on subsequent successful start
        transport.startResult = MeshTransportStartResult.Started
        assertEquals(HawkNetStartResult.Started, engine.start())
        assertEquals(HawkNetState.Running, engine.state.value)
        assertTrue(engine.isRunning.value)
    }

    @Test
    fun `close stops transport, closes power provider, cancels scope, is idempotent, and rejects start`() {
        val transport = FakeTransport()
        val power = TrackingPowerProvider()
        val engine = createEngine(transport = transport, powerProvider = power)

        assertEquals(HawkNetStartResult.Started, engine.start())
        assertTrue(power.observing)

        engine.close()
        assertFalse(engine.isRunning.value)
        assertEquals(HawkNetState.Stopped, engine.state.value)
        assertEquals(1, transport.stopCalls)
        assertFalse(power.observing)
        assertTrue(power.closed)
        assertFalse(engine.isScopeActiveForTest())

        // Idempotent second close
        engine.close()
        assertEquals(1, transport.stopCalls)

        // Start after close returns CLIENT_CLOSED failure
        val afterClose = engine.start()
        assertTrue(afterClose is HawkNetStartResult.Failure)
        assertEquals(HawkNetErrorReason.CLIENT_CLOSED, (afterClose as HawkNetStartResult.Failure).reason)
        assertTrue(engine.state.value is HawkNetState.Error)
        assertEquals(HawkNetErrorReason.CLIENT_CLOSED, (engine.state.value as HawkNetState.Error).reason)
        assertFalse(engine.isRunning.value)
    }

    @Test
    fun `HawkNetClient guards against duplicate live clients for the same serviceUuid until closed`() {
        val uuidA = UUID.randomUUID()
        val uuidB = UUID.randomUUID()

        val first = HawkNetClient.registerLiveClientForTest(uuidA)
        try {
            assertThrows(IllegalStateException::class.java) {
                HawkNetClient.registerLiveClientForTest(uuidA)
            }
            val other = HawkNetClient.registerLiveClientForTest(uuidB)
            other.close()
        } finally {
            first.close()
        }

        // Re-registering after close succeeds
        val replacement = HawkNetClient.registerLiveClientForTest(uuidA)
        replacement.close()
    }
}
