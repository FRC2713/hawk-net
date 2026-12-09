package org.frc2713.hawknet.engine

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.protocol.FrameReassembler
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal class SimulatedMeshBus(
    private val defaultRssi: Int = -55,
    private val defaultMtu: Int = HawkNetProtocol.REQUESTED_MTU,
) {
    private val peersByAddress = ConcurrentHashMap<String, SimulatedMeshTransport>()
    private val links = ConcurrentHashMap<Pair<String, String>, Int>()
    private val failingLinks = ConcurrentHashMap<Pair<String, String>, Boolean>()
    private val frameSendHooks = ConcurrentHashMap<Pair<String, String>, () -> Unit>()
    private val activeEdges = ConcurrentHashMap<Pair<String, String>, AtomicInteger>()
    private val dualInitCollisions = AtomicInteger(0)
    private val _frameCountsByType = ConcurrentHashMap<Byte, AtomicInteger>()
    private val _wireBytesByFrameType = ConcurrentHashMap<Byte, AtomicLong>()
    private val _decodedMessages = CopyOnWriteArrayList<HawkNetMessage>()
    private var explicitTopology = false
    private val adHoldLock = Any()
    private var holdAdvertisements: Boolean = false
    private val heldAdvertisements = mutableListOf<() -> Unit>()

    val simultaneousDualInitCollisions: Int
        get() = dualInitCollisions.get()

    val frameCountsByType: Map<Byte, Int>
        get() = _frameCountsByType.mapValues { it.value.get() }

    val wireBytesByFrameType: Map<Byte, Long>
        get() = _wireBytesByFrameType.mapValues { it.value.get() }

    val totalWireBytes: Long
        get() = _wireBytesByFrameType.values.sumOf { it.get() }

    val decodedMessages: List<HawkNetMessage>
        get() = _decodedMessages.toList()

    fun resetTelemetry() {
        _frameCountsByType.clear()
        _wireBytesByFrameType.clear()
        _decodedMessages.clear()
    }

    internal fun recordFrame(frame: ByteArray, reassembler: FrameReassembler) {
        if (frame.size >= HawkNetProtocol.FRAME_HEADER_BYTES) {
            val frameType = frame[1]
            _frameCountsByType.computeIfAbsent(frameType) { AtomicInteger(0) }.incrementAndGet()
            _wireBytesByFrameType.computeIfAbsent(frameType) { AtomicLong(0L) }.addAndGet(frame.size.toLong())
            runCatching { reassembler.onFrame(frame) }.getOrNull()?.let { msg ->
                _decodedMessages.add(msg)
            }
        }
    }

    fun registerPeer(peerIdHex: String, address: String = "SIM:$peerIdHex"): SimulatedMeshTransport {
        val transport = SimulatedMeshTransport(this, address)
        peersByAddress[address] = transport
        return transport
    }

    fun setLink(addressA: String, addressB: String, rssi: Int = defaultRssi) {
        explicitTopology = true
        links[addressA to addressB] = rssi
        links[addressB to addressA] = rssi
        val peerA = peersByAddress[addressA]
        val peerB = peersByAddress[addressB]
        if (peerA != null && peerB != null && peerA.isStarted && peerB.isStarted) {
            peerA.lastAdvertisedServiceData?.let { adA ->
                peerB.deliverAdvertisement(peerA.address, rssi, adA.copyOf())
            }
            peerB.lastAdvertisedServiceData?.let { adB ->
                peerA.deliverAdvertisement(peerB.address, rssi, adB.copyOf())
            }
        }
    }

    fun removeLink(addressA: String, addressB: String) {
        explicitTopology = true
        links.remove(addressA to addressB)
        links.remove(addressB to addressA)
    }

    fun setLinkConnectFailure(addressA: String, addressB: String, fail: Boolean) {
        if (fail) {
            failingLinks[addressA to addressB] = true
            failingLinks[addressB to addressA] = true
        } else {
            failingLinks.remove(addressA to addressB)
            failingLinks.remove(addressB to addressA)
        }
    }

    fun setLinkFrameHook(addressA: String, addressB: String, onFrameSent: (() -> Unit)?) {
        if (onFrameSent != null) {
            frameSendHooks[addressA to addressB] = onFrameSent
            frameSendHooks[addressB to addressA] = onFrameSent
        } else {
            frameSendHooks.remove(addressA to addressB)
            frameSendHooks.remove(addressB to addressA)
        }
    }

    internal fun onPeerStarted(peer: SimulatedMeshTransport) {
        // Deliver existing advertisements from reachable peers to the newly started peer.
        for (other in peersByAddress.values) {
            if (other.address == peer.address) continue
            val ad = other.lastAdvertisedServiceData ?: continue
            val rssi = rssiBetween(other.address, peer.address) ?: continue
            peer.deliverAdvertisement(other.address, rssi, ad.copyOf())
        }
    }

    fun holdAdvertisements() {
        synchronized(adHoldLock) {
            holdAdvertisements = true
        }
    }

    fun flushHeldAdvertisements() {
        val pending = synchronized(adHoldLock) {
            holdAdvertisements = false
            val copy = heldAdvertisements.toList()
            heldAdvertisements.clear()
            copy
        }
        pending.forEach { it() }
    }

    internal fun broadcastAdvertisement(sender: SimulatedMeshTransport, serviceData: ByteArray) {
        val toDeliverNow = mutableListOf<() -> Unit>()
        for (other in peersByAddress.values) {
            if (other.address == sender.address) continue
            val rssi = rssiBetween(sender.address, other.address) ?: continue
            val copy = serviceData.copyOf()
            val action = { other.deliverAdvertisement(sender.address, rssi, copy) }
            synchronized(adHoldLock) {
                if (holdAdvertisements) {
                    heldAdvertisements.add(action)
                } else {
                    toDeliverNow.add(action)
                }
            }
        }
        toDeliverNow.forEach { it() }
    }

    internal fun openConnection(client: SimulatedMeshTransport, targetAddress: String): MeshConnection? {
        val server = peersByAddress[targetAddress] ?: return null
        if (!server.isStarted) return null
        if (rssiBetween(client.address, server.address) == null) return null
        if (failingLinks[client.address to server.address] == true) return null

        val edge = client.address to server.address
        val reverseEdge = server.address to client.address
        activeEdges.computeIfAbsent(edge) { AtomicInteger(0) }.incrementAndGet()
        if ((activeEdges[reverseEdge]?.get() ?: 0) > 0) {
            dualInitCollisions.incrementAndGet()
        }

        val edgeClosed = AtomicBoolean(false)
        val releaseEdge = {
            if (edgeClosed.compareAndSet(false, true)) {
                activeEdges[edge]?.decrementAndGet()
            }
        }

        val clientToServer = Channel<ByteArray>(Channel.UNLIMITED)
        val serverToClient = Channel<ByteArray>(Channel.UNLIMITED)
        val mtu = minOf(client.maxMtu, server.maxMtu, defaultMtu)

        val clientConn = SimulatedMeshConnection(
            remoteAddress = server.address,
            mtu = mtu,
            outbound = clientToServer,
            inbound = serverToClient,
            onFrameSent = { frame, reassembler ->
                frameSendHooks[edge]?.invoke()
                recordFrame(frame, reassembler)
            },
            onClose = releaseEdge,
        )
        val serverConn = SimulatedMeshConnection(
            remoteAddress = client.address,
            mtu = mtu,
            outbound = serverToClient,
            inbound = clientToServer,
            onFrameSent = { frame, reassembler ->
                frameSendHooks[reverseEdge]?.invoke()
                recordFrame(frame, reassembler)
            },
            onClose = releaseEdge,
        )
        server.deliverIncomingConnection(serverConn)
        return clientConn
    }

    private fun rssiBetween(a: String, b: String): Int? {
        if (!explicitTopology) return defaultRssi
        return links[a to b]
    }
}

internal class SimulatedMeshTransport(
    private val bus: SimulatedMeshBus,
    val address: String,
    var maxMtu: Int = HawkNetProtocol.REQUESTED_MTU,
) : MeshTransport {
    @Volatile
    var lastAdvertisedServiceData: ByteArray? = null
        private set

    @Volatile
    var isStarted: Boolean = false
        private set

    private val initiatedCount = AtomicInteger(0)
    val initiatedSessions: Int
        get() = initiatedCount.get()

    val initiatedPeerIds: List<String>
        get() = _initiatedPeerIds.toList()
    private val _initiatedPeerIds = CopyOnWriteArrayList<String>()

    val radioModeUpdates: List<HawkNetRadioMode>
        get() = _radioModeUpdates.toList()
    private val _radioModeUpdates = CopyOnWriteArrayList<HawkNetRadioMode>()

    val scanModeUpdates: List<MeshScanMode>
        get() = _scanModeUpdates.toList()
    private val _scanModeUpdates = CopyOnWriteArrayList<MeshScanMode>()

    @Volatile
    var currentRadioMode: HawkNetRadioMode = HawkNetRadioMode.ACTIVE
        private set

    @Volatile
    var currentScanMode: MeshScanMode = MeshScanMode.LOW_LATENCY
        private set

    @Volatile
    private var callbacks: MeshTransportCallbacks? = null

    override fun start(callbacks: MeshTransportCallbacks): MeshTransportStartResult {
        this.callbacks = callbacks
        this.isStarted = true
        bus.onPeerStarted(this)
        return MeshTransportStartResult.Started
    }

    override fun stop() {
        this.isStarted = false
        this.callbacks = null
        this.lastAdvertisedServiceData = null
    }

    override suspend fun updateAdvertisement(serviceData: ByteArray) {
        val copy = serviceData.copyOf()
        lastAdvertisedServiceData = copy
        if (isStarted) {
            bus.broadcastAdvertisement(this, copy)
        }
    }

    override fun updateRadioMode(radioMode: HawkNetRadioMode) {
        currentRadioMode = radioMode
        _radioModeUpdates.add(radioMode)
    }

    override fun updateScanMode(scanMode: MeshScanMode) {
        currentScanMode = scanMode
        _scanModeUpdates.add(scanMode)
    }

    override suspend fun openSession(peerAddress: String, peerIdHex: String): MeshConnection? {
        if (!isStarted) return null
        initiatedCount.incrementAndGet()
        _initiatedPeerIds.add(peerIdHex)
        return bus.openConnection(this, peerAddress)
    }

    internal fun deliverAdvertisement(fromAddress: String, rssi: Int, serviceData: ByteArray) {
        if (!isStarted) return
        callbacks?.onAdvertisementReceived(fromAddress, rssi, serviceData)
    }

    internal fun deliverIncomingConnection(connection: MeshConnection) {
        if (!isStarted) {
            connection.close()
            return
        }
        callbacks?.onIncomingConnection(connection)
    }
}

private class SimulatedMeshConnection(
    override val remoteAddress: String,
    override val mtu: Int,
    private val outbound: Channel<ByteArray>,
    private val inbound: Channel<ByteArray>,
    private val onFrameSent: (ByteArray, FrameReassembler) -> Unit = { _, _ -> },
    private val onClose: () -> Unit = {},
) : MeshConnection {
    private val outboundReassembler = FrameReassembler()
    override val incomingFrames: ReceiveChannel<ByteArray> = inbound

    override suspend fun sendFrame(frame: ByteArray) {
        val copy = frame.copyOf()
        onFrameSent(copy, outboundReassembler)
        outbound.send(copy)
    }

    override fun close() {
        onClose()
        outbound.close()
        inbound.close()
    }
}

internal suspend fun awaitUntil(
    timeoutMs: Long = 3_000L,
    pollIntervalMs: Long = 10L,
    condition: suspend () -> Boolean,
) {
    withTimeout(timeoutMs) {
        while (!condition()) {
            delay(pollIntervalMs)
        }
    }
}
