package org.frc2713.hawknet.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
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

    @Test
    fun advertisesAfterStartEvenIfADigestRefreshRanBeforeTheTransportWasReady() = runBlocking {
        lateinit var engine: MeshEngine
        val droppedBeforeReady = java.util.concurrent.CountDownLatch(1)
        val delegate = SimulatedMeshBus().registerPeer("00000031")
        // Like AndroidBleTransport, drops advertisements until start() has finished.
        val transport = object : MeshTransport by delegate {
            override fun start(callbacks: MeshTransportCallbacks): MeshTransportStartResult {
                engine.onLocalRecordsChanged()
                assertTrue(droppedBeforeReady.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return delegate.start(callbacks)
            }

            override suspend fun updateAdvertisement(serviceData: ByteArray) {
                if (delegate.isStarted) delegate.updateAdvertisement(serviceData) else droppedBeforeReady.countDown()
            }
        }
        engine = MeshEngine(PeerIdentity.fromHex("00000031"), InMemoryMeshLocalStore(), transport)
        try {
            engine.start()
            awaitUntil { delegate.lastAdvertisedServiceData != null }
        } finally {
            engine.close()
        }
    }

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

    @Test
    fun `REQUIRED_PERMISSIONS returns a fresh defensive copy on each access`() {
        val first = HawkNetClient.REQUIRED_PERMISSIONS
        val originalFirst = first[0]
        first[0] = "com.evil.MUTATED_PERMISSION"

        val second = HawkNetClient.REQUIRED_PERMISSIONS
        assertEquals(originalFirst, second[0])
        assertEquals(3, second.size)
    }

    @Test
    fun `publish throws DuplicateRecordException when uuid already exists in channel`() = kotlinx.coroutines.runBlocking {
        val engine = MeshEngine(
            identity = PeerIdentity.fromHex("00000010"),
            store = InMemoryMeshLocalStore(),
            transport = FakeTransport(MeshTransportStartResult.Started),
            powerStateProvider = StaticDevicePowerStateProvider(),
        )
        try {
            val ch = engine.createChannel(name = "Scouts")
            val uuid = "12345678-1234-1234-1234-1234567890ab"
            ch.publish("match_report", """{"match":1}""", uuid = uuid)

            var thrown: Throwable? = null
            try {
                ch.publish("match_report", """{"match":2}""", uuid = uuid)
            } catch (t: Throwable) {
                thrown = t
            }
            assertTrue(
                "Expected DuplicateRecordException, got $thrown",
                thrown is org.frc2713.hawknet.DuplicateRecordException,
            )
            val stored = ch.getLatestByType("match_report")
            assertEquals("""{"match":1}""", stored?.jsonPayload)
        } finally {
            engine.close()
        }
    }

    @Test
    fun `cold start observeRecords and awaitReady wait for persisted channels to load`() = kotlinx.coroutines.runBlocking {
        val backing = InMemoryMeshLocalStore()
        val keyBytes = org.frc2713.hawknet.protocol.HawkNetCrypto.generateChannelKey()
        val channelIdHex = org.frc2713.hawknet.protocol.HawkNetCrypto.deriveChannelIdHex(keyBytes)
        val env = org.frc2713.hawknet.protocol.HawkNetCrypto.sealEnvelope(
            keyBytes = keyBytes,
            uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
            channelId = org.frc2713.hawknet.protocol.HawkNetProtocol.fromHex(channelIdHex),
            createdAtMs = 1_000L,
            plaintext = org.frc2713.hawknet.protocol.RecordPlaintext("match_report", "00000011", """{"team":2713}"""),
        )
        backing.upsertChannel(StoredChannel(channelIdHex, keyBytes, "Persisted", 1_000L))
        backing.insertIgnore(env.toStored(receivedAtMs = 1_000L))

        val slowLoadStore = object : MeshLocalStore by backing {
            override suspend fun getAllChannels(): List<StoredChannel> {
                kotlinx.coroutines.delay(80L)
                return backing.getAllChannels()
            }
        }

        val engine = MeshEngine(
            identity = PeerIdentity.fromHex("00000011"),
            store = slowLoadStore,
            transport = FakeTransport(MeshTransportStartResult.Started),
            powerStateProvider = StaticDevicePowerStateProvider(),
        )
        try {
            // Immediately observe before slow getAllChannels() finishes: must NOT return emptyList()
            val firstEmission = engine.observeRecords(channelIdHex).first()
            assertEquals(1, firstEmission.size)
            assertEquals("""{"team":2713}""", firstEmission.single().jsonPayload)

            engine.awaitReady()
            assertEquals(channelIdHex, engine.getChannel(channelIdHex)?.channelIdHex)
        } finally {
            engine.close()
        }
    }
}
