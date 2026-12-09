package org.frc2713.hawknet.sim

import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.engine.MeshConnection
import org.frc2713.hawknet.engine.MeshScanMode
import org.frc2713.hawknet.engine.MeshTransport
import org.frc2713.hawknet.engine.MeshTransportCallbacks
import org.frc2713.hawknet.engine.MeshTransportStartResult
import org.frc2713.hawknet.protocol.HawkNetProtocol
import kotlin.coroutines.resume

/**
 * One Peer's radio in the simulator. Every cross-Peer effect (advertisement delivery, connection
 * set-up, frame delivery, close) becomes a delayed event on the [MeshSim] event loop; nothing calls
 * another Peer's engine synchronously.
 */
internal class SimTransport(
    private val sim: MeshSim,
    val address: String,
) : MeshTransport {
    lateinit var peer: SimPeer
        internal set

    var isStarted: Boolean = false
        private set
    var lastAdvertisedServiceData: ByteArray? = null
        private set
    var currentRadioMode: HawkNetRadioMode = HawkNetRadioMode.ACTIVE
        private set
    var currentScanMode: MeshScanMode = MeshScanMode.LOW_LATENCY
        private set
    var deniedScanModeChanges: Int = 0
        private set

    private val _initiatedPeerIds = ArrayList<String>()
    val initiatedPeerIds: List<String> get() = _initiatedPeerIds.toList()
    val initiatedSessions: Int get() = _initiatedPeerIds.size

    internal var callbacks: MeshTransportCallbacks? = null
        private set
    private var readvertiseJob: Job? = null

    override fun start(callbacks: MeshTransportCallbacks): MeshTransportStartResult {
        this.callbacks = callbacks
        isStarted = true
        sim.emit(SimEvent.PeerStarted(sim.nowMs, peer.index))
        sim.onTransportStarted(this)
        readvertiseJob = sim.loop.scope.launch {
            val interval = sim.channelModel.readvertiseIntervalMs(peer)
            // Seeded phase so Peers do not all re-advertise on the same tick.
            delay(1L + sim.transportRandom.nextLong(interval))
            while (isStarted) {
                lastAdvertisedServiceData?.let { sim.broadcastAdvertisement(this@SimTransport, it) }
                delay(interval)
            }
        }
        return MeshTransportStartResult.Started
    }

    override fun stop() {
        if (!isStarted) return
        isStarted = false
        callbacks = null
        lastAdvertisedServiceData = null
        readvertiseJob?.cancel()
        readvertiseJob = null
        sim.emit(SimEvent.PeerStopped(sim.nowMs, peer.index))
    }

    override suspend fun updateAdvertisement(serviceData: ByteArray) {
        val copy = serviceData.copyOf()
        lastAdvertisedServiceData = copy
        if (isStarted) sim.broadcastAdvertisement(this, copy)
    }

    override fun updateRadioMode(radioMode: HawkNetRadioMode) {
        currentRadioMode = radioMode
        sim.emit(SimEvent.RadioModeChanged(sim.nowMs, peer.index, radioMode.name))
    }

    override fun updateScanMode(scanMode: MeshScanMode) {
        val allowed = sim.channelModel.allowScanModeChange(peer, sim.nowMs)
        if (allowed) currentScanMode = scanMode else deniedScanModeChanges++
        sim.emit(SimEvent.ScanModeChanged(sim.nowMs, peer.index, scanMode.name, allowed))
    }

    override suspend fun openSession(peerAddress: String, peerIdHex: String): MeshConnection? {
        if (!isStarted) return null
        _initiatedPeerIds.add(peerIdHex)
        return suspendCancellableCoroutine { cont ->
            sim.openConnection(this, peerAddress) { connection ->
                if (cont.isActive) {
                    cont.resume(connection)
                } else {
                    connection?.close()
                }
            }
        }
    }

    internal fun deliverAdvertisement(fromAddress: String, rssi: Int, serviceData: ByteArray) {
        if (!isStarted) return
        callbacks?.onAdvertisementReceived(fromAddress, rssi, serviceData)
    }
}

/** One open GATT link between two Peers; holds both directions. */
internal class SimLink(
    private val sim: MeshSim,
    val id: Long,
    val client: SimPeer,
    val server: SimPeer,
    mtu: Int = HawkNetProtocol.REQUESTED_MTU,
) {
    internal inner class Direction(val from: SimPeer, val to: SimPeer) {
        val channel = Channel<ByteArray>(Channel.UNLIMITED)
        val inFlight = ArrayDeque<ByteArray?>() // null = close marker
        var busyUntilMs = 0L
        var remoteClosed = false
    }

    private val up = Direction(client, server)
    private val down = Direction(server, client)

    val clientEnd: SimConnection = SimConnection(this, server.transport.address, mtu, out = up, inbound = down, local = client)
    val serverEnd: SimConnection = SimConnection(this, client.transport.address, mtu, out = down, inbound = up, local = server)

    var isOpen = true
        private set

    internal fun send(dir: Direction, frame: ByteArray) {
        sim.emit(SimEvent.FrameSent(sim.nowMs, id, dir.from.index, dir.to.index, frame))
        when (val fate = sim.frameInterceptor.intercept(this, dir.from, dir.to, frame)) {
            SimFrameFate.Deliver -> enqueue(dir, frame)
            SimFrameFate.Drop -> sim.emit(SimEvent.FrameDropped(sim.nowMs, id, dir.from.index, dir.to.index, frame.size))
            is SimFrameFate.DeliverOutOfOrder -> sim.loop.schedule(fate.delayMs) { deliver(dir, frame) }
        }
    }

    private fun enqueue(dir: Direction, frame: ByteArray?) {
        val tx = if (frame == null) 0L else sim.channelModel.frameTxMs(dir.from, dir.to, frame.size, sim.channelRandom)
        val at = maxOf(sim.nowMs, dir.busyUntilMs) + tx
        dir.busyUntilMs = at
        dir.inFlight.addLast(frame)
        // Events pop the head of the direction's queue, so same-instant tie shuffling never reorders a link.
        sim.loop.scheduleAt(at) {
            if (dir.inFlight.isEmpty()) return@scheduleAt // sever() already discarded this frame
            val next = dir.inFlight.removeFirst()
            if (next == null) {
                dir.remoteClosed = true
                dir.channel.close()
            } else {
                deliver(dir, next)
            }
        }
    }

    private fun deliver(dir: Direction, frame: ByteArray) {
        if (dir.channel.trySend(frame).isSuccess) {
            sim.emit(SimEvent.FrameDelivered(sim.nowMs, id, dir.from.index, dir.to.index, frame[1], frame.size))
        } else {
            sim.emit(SimEvent.FrameDropped(sim.nowMs, id, dir.from.index, dir.to.index, frame.size))
        }
    }

    /** Local close by [by]: stop reading now, and tell the remote after frames already in flight. */
    internal fun closeFrom(by: SimPeer, out: Direction, inbound: Direction) {
        inbound.channel.close()
        if (!out.remoteClosed) enqueue(out, null)
        if (isOpen) {
            isOpen = false
            sim.onLinkClosed(this)
        }
        sim.emit(SimEvent.ConnectionClosed(sim.nowMs, id, by.index))
    }

    /** Fault hook: the radio link drops. Both ends see their incoming frames end immediately. */
    fun sever() {
        if (!isOpen) return
        clientEnd.markClosed()
        serverEnd.markClosed()
        up.channel.close()
        down.channel.close()
        up.inFlight.clear()
        down.inFlight.clear()
        isOpen = false
        sim.onLinkClosed(this)
        sim.emit(SimEvent.ConnectionClosed(sim.nowMs, id, -1))
    }
}

internal class SimConnection(
    private val link: SimLink,
    override val remoteAddress: String,
    override val mtu: Int,
    private val out: SimLink.Direction,
    private val inbound: SimLink.Direction,
    private val local: SimPeer,
) : MeshConnection {
    private var closed = false
    override val incomingFrames: ReceiveChannel<ByteArray> = inbound.channel

    override suspend fun sendFrame(frame: ByteArray) {
        if (closed) throw ClosedSendChannelException("SimConnection closed")
        link.send(out, frame.copyOf())
    }

    override fun close() {
        if (closed) return
        closed = true
        link.closeFrom(local, out, inbound)
    }

    internal fun markClosed() {
        closed = true
    }
}

/** Fault hook for frames on an open link (#68: loss and reordering). Default delivers everything in order. */
internal fun interface SimFrameInterceptor {
    fun intercept(link: SimLink, from: SimPeer, to: SimPeer, frame: ByteArray): SimFrameFate

    companion object {
        val DeliverAll = SimFrameInterceptor { _, _, _, _ -> SimFrameFate.Deliver }
    }
}

internal sealed interface SimFrameFate {
    data object Deliver : SimFrameFate
    data object Drop : SimFrameFate

    /** Deliver outside the link's FIFO after [delayMs], so later frames can overtake it. */
    data class DeliverOutOfOrder(val delayMs: Long) : SimFrameFate
}
