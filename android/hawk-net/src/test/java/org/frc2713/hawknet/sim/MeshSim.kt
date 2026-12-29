package org.frc2713.hawknet.sim

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.frc2713.hawknet.engine.DevicePowerStateProvider
import org.frc2713.hawknet.engine.InMemoryMeshLocalStore
import org.frc2713.hawknet.engine.MeshEngine
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.MeshLocalStore
import org.frc2713.hawknet.engine.PeerIdentity
import org.frc2713.hawknet.engine.StaticDevicePowerStateProvider
import org.frc2713.hawknet.protocol.HawkNetProtocol

/**
 * Deterministic, single-threaded Mesh simulator. Every Peer runs a real [MeshEngine] on its own
 * test dispatcher over one shared [TestCoroutineScheduler]; the clock is virtual. All randomness
 * (Peer IDs, engine randomness, radio decisions, same-instant ordering) derives from [seed].
 *
 * Not thread-safe: drive it from one thread with [runFor] / [runUntil] / [call].
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class MeshSim(
    val seed: Long,
    val topology: SimTopology = SimTopology.FullMesh(),
    val radioModel: SimRadioModel = IdealRadioModel(),
) : AutoCloseable {
    val seeds = SimSeeds(seed)
    val scheduler = TestCoroutineScheduler()
    internal val loop = SimEventLoop(scheduler, seeds.splittable(SimSeeds.TIES))
    internal val radioRandom = seeds.splittable(SimSeeds.RADIO)
    internal val transportRandom = seeds.splittable(SimSeeds.TRANSPORT)

    private val _peers = ArrayList<SimPeer>()
    val peers: List<SimPeer> get() = _peers
    private val peersByAddress = HashMap<String, SimPeer>()
    private val usedPeerIds = HashSet<String>()

    private val observers = ArrayList<SimObserver>()
    private val trace = SimTraceHasher().also { observers.add(it) }

    private val _openLinks = LinkedHashMap<Long, SimLink>()
    val openLinks: Collection<SimLink> get() = _openLinks.values
    private var nextLinkId = 1L

    /** Links whose connection attempts always fail (compatible with `SimulatedMeshBus.setLinkConnectFailure`). */
    private val failingLinks = HashSet<Pair<Int, Int>>()

    private var holdingAdvertisements = false
    private val heldAdvertisements = ArrayList<() -> Unit>()

    /** Fault hook for frames on open links; see [SimFrameInterceptor]. */
    var frameInterceptor: SimFrameInterceptor = SimFrameInterceptor.DeliverAll

    /** Virtual ms since the run started. */
    val nowMs: Long get() = scheduler.currentTime

    /** What every engine's `clock()` returns: a fixed epoch plus virtual time (engines treat 0 as "never"). */
    val epochNowMs: Long get() = EPOCH_MS + scheduler.currentTime

    val traceHash: String get() = trace.hashHex()
    val eventCount: Long get() = trace.eventCount

    init {
        radioModel.attach(this)
    }

    fun addObserver(observer: SimObserver) {
        observers.add(observer)
    }

    fun addPeer(
        config: MeshEngineConfig = MeshEngineConfig(),
        store: MeshLocalStore = InMemoryMeshLocalStore(),
        powerStateProvider: DevicePowerStateProvider = StaticDevicePowerStateProvider(),
        identity: PeerIdentity? = null,
    ): SimPeer {
        val index = _peers.size
        val id = identity ?: seededIdentity(index)
        require(usedPeerIds.add(id.peerIdHex)) { "Duplicate Peer ID ${id.peerIdHex}" }
        val transport = SimTransport(this, "SIM:${id.peerIdHex}")
        val engine = buildEngine(index, id, store, transport, config, powerStateProvider, SimSeeds.peerRandom(index))
        val peer = SimPeer(this, index, id, store, transport, engine, config, powerStateProvider)
        transport.peer = peer
        _peers.add(peer)
        peersByAddress[transport.address] = peer
        return peer
    }

    private fun buildEngine(
        index: Int,
        id: PeerIdentity,
        store: MeshLocalStore,
        transport: SimTransport,
        config: MeshEngineConfig,
        powerStateProvider: DevicePowerStateProvider,
        randomLabel: String,
    ) = MeshEngine(
        identity = id,
        store = store,
        transport = transport,
        config = config,
        clock = { EPOCH_MS + scheduler.currentTime },
        dispatcher = StandardTestDispatcher(scheduler, name = "peer-$index"),
        powerStateProvider = powerStateProvider,
        random = seeds.javaRandom(randomLabel),
    )

    /**
     * Cold-restarts [peer]: closes its engine, drops its open links and builds a new, stopped [MeshEngine]
     * with the same identity and radio. [store] = the persisted store (default) or a fresh one (wipe).
     * The new engine's randomness comes from `peer/<i>/random/restart/<n>`.
     */
    fun restartPeer(peer: SimPeer, store: MeshLocalStore = peer.store) {
        peer.engine.close()
        severLinks(peer)
        peer.restarts++
        peer.store = store
        peer.engine = buildEngine(
            peer.index, peer.identity, store, peer.transport, peer.config, peer.powerStateProvider,
            "${SimSeeds.peerRandom(peer.index)}/restart/${peer.restarts}",
        )
    }

    /** Drops every open link [peer] is an end of (radio off, out of range). */
    fun severLinks(peer: SimPeer) {
        openLinks.filter { it.client === peer || it.server === peer }.forEach { it.sever() }
    }

    private fun seededIdentity(index: Int): PeerIdentity {
        var attempt = 0
        while (true) {
            val bytes = ByteArray(HawkNetProtocol.PEER_ID_BYTES)
            seeds.javaRandom(SimSeeds.peerIdentity(index, attempt++)).nextBytes(bytes)
            val id = PeerIdentity.fromBytes(bytes)
            if (id.peerIdHex !in usedPeerIds) return id
        }
    }

    /** Schedules a scenario or fault action [delayMs] from now. It is traced under [label]. */
    fun schedule(delayMs: Long, label: String, action: () -> Unit) {
        loop.schedule(delayMs) {
            emit(SimEvent.Action(nowMs, label))
            action()
        }
    }

    fun scheduleAt(atMs: Long, label: String, action: () -> Unit) = schedule(atMs - nowMs, label, action)

    /** Advances virtual time by [durationMs], running every engine coroutine and simulator event due. */
    fun runFor(durationMs: Long) {
        scheduler.advanceTimeBy(durationMs)
        scheduler.runCurrent()
        loop.failure?.let { throw AssertionError("Simulator event failed at ${nowMs}ms (seed=$seed)", it) }
    }

    /**
     * Advances in [stepMs] steps until [condition] holds or [timeoutMs] of virtual time passes.
     * Returns whether the condition held. Never uses `advanceUntilIdle`: engine schedulers never idle.
     */
    fun runUntil(timeoutMs: Long, stepMs: Long = 100L, condition: () -> Boolean): Boolean {
        val deadline = nowMs + timeoutMs
        scheduler.runCurrent()
        while (!condition()) {
            if (nowMs >= deadline) return false
            runFor(minOf(stepMs, deadline - nowMs))
        }
        return true
    }

    /**
     * Runs a suspend [block] against [peer]'s engine on that Peer's dispatcher and returns its result,
     * advancing virtual time (up to [timeoutMs]) only if the block suspends on a timer.
     */
    fun <T> call(peer: SimPeer, timeoutMs: Long = 60_000L, block: suspend MeshEngine.() -> T): T {
        val deferred = peer.scope.async(start = CoroutineStart.DEFAULT) { peer.engine.block() }
        check(runUntil(timeoutMs, stepMs = 10L) { deferred.isCompleted }) {
            "call on peer ${peer.index} did not finish within ${timeoutMs}ms virtual"
        }
        @Suppress("OPT_IN_USAGE")
        return deferred.getCompleted()
    }

    fun setLinkConnectFailure(a: SimPeer, b: SimPeer, fail: Boolean) {
        if (fail) {
            failingLinks.add(a.index to b.index)
            failingLinks.add(b.index to a.index)
        } else {
            failingLinks.remove(a.index to b.index)
            failingLinks.remove(b.index to a.index)
        }
    }

    /** Queue advertisement deliveries instead of scheduling them (compatible with `SimulatedMeshBus`). */
    fun holdAdvertisements() {
        holdingAdvertisements = true
    }

    /** Deliver every held advertisement as one same-instant batch (seed-ordered). */
    fun flushHeldAdvertisements() {
        holdingAdvertisements = false
        val pending = heldAdvertisements.toList()
        heldAdvertisements.clear()
        pending.forEach { it() }
    }

    fun allDigestsEqual(): Boolean = _peers.map { it.engine.localDigestHex.value }.distinct().size == 1

    override fun close() {
        _peers.forEach { it.engine.close() }
        loop.scope.cancel()
        _peers.forEach { it.scope.cancel() }
        scheduler.runCurrent()
    }

    // ---- transport plumbing ----

    internal fun emit(event: SimEvent) {
        for (i in observers.indices) observers[i].onEvent(event)
    }

    internal fun onTransportStarted(transport: SimTransport) {
        // A newly started Peer hears every reachable Peer's current advertisement.
        val listener = transport.peer
        for (other in _peers) {
            if (other === listener) continue
            val ad = other.transport.lastAdvertisedServiceData ?: continue
            if (!other.transport.isStarted) continue
            scheduleAdvertisement(other, listener, ad)
        }
    }

    internal fun broadcastAdvertisement(sender: SimTransport, serviceData: ByteArray) {
        val from = sender.peer
        for (to in _peers) {
            if (to === from || !to.transport.isStarted) continue
            scheduleAdvertisement(from, to, serviceData)
        }
    }

    // Approximate a UUID-only discovery followed by a successful read. The radio still models
    // the subsequent Sync Session. Probe setup airtime and failures are not modeled here.
    private val probes = mutableMapOf<Int, MutableMap<Int, Long>>()
    var beaconReads = 0
        private set

    private fun readBeacon(from: SimPeer, to: SimPeer): Boolean {
        if (!from.config.gattOnly) return true
        if (!to.config.gattOnly) return false
        val recent = probes.getOrPut(to.index) { mutableMapOf() }
        recent.entries.removeIf { nowMs - it.value >= 60_000L }
        if (from.index in recent || recent.size >= 6) return false
        recent[from.index] = nowMs
        beaconReads++
        return true
    }

    private fun scheduleAdvertisement(from: SimPeer, to: SimPeer, serviceData: ByteArray) {
        val rssi = topology.rssi(from, to) ?: return
        val delay = radioModel.advertisementDelayMs(from, to, rssi, radioRandom)
        if (delay == null) {
            emit(SimEvent.AdvertisementLost(nowMs, from.index, to.index))
            return
        }
        val deliver = {
            loop.schedule(delay) {
                if (to.transport.isStarted && readBeacon(from, to)) {
                    emit(SimEvent.AdvertisementDelivered(nowMs, from.index, to.index, rssi, HawkNetProtocol.toHex(serviceData)))
                    to.transport.deliverAdvertisement(from.transport.address, rssi, serviceData)
                }
            }
        }
        if (holdingAdvertisements) heldAdvertisements.add(deliver) else deliver()
    }

    internal fun openConnection(client: SimTransport, serverAddress: String, onResult: (SimConnection?) -> Unit) {
        val clientPeer = client.peer
        val serverPeer = peersByAddress[serverAddress]
        emit(SimEvent.ConnectAttempt(nowMs, clientPeer.index, serverPeer?.index))
        val rssi = serverPeer?.let { topology.rssi(clientPeer, it) }
        if (serverPeer == null || rssi == null) {
            loop.schedule(0L) {
                emit(SimEvent.ConnectFailed(nowMs, clientPeer.index, serverPeer?.index, "unreachable"))
                onResult(null)
            }
            return
        }
        val outcome = if ((clientPeer.index to serverPeer.index) in failingLinks) {
            SimConnectOutcome.Failed(0L, "forced")
        } else {
            radioModel.connect(clientPeer, serverPeer, rssi, radioRandom)
        }
        loop.schedule(outcome.latencyMs) {
            val serverCallbacks = serverPeer.transport.callbacks
            val failure = when {
                outcome is SimConnectOutcome.Failed -> outcome.reason
                !client.isStarted -> "client stopped"
                !serverPeer.transport.isStarted || serverCallbacks == null -> "server stopped"
                topology.rssi(clientPeer, serverPeer) == null -> "unreachable"
                else -> null
            }
            if (failure != null) {
                emit(SimEvent.ConnectFailed(nowMs, clientPeer.index, serverPeer.index, failure))
                onResult(null)
                return@schedule
            }
            val link = SimLink(this, nextLinkId++, clientPeer, serverPeer)
            _openLinks[link.id] = link
            emit(SimEvent.Connected(nowMs, link.id, clientPeer.index, serverPeer.index))
            serverCallbacks!!.onIncomingConnection(link.serverEnd)
            onResult(link.clientEnd)
        }
    }

    internal fun onLinkClosed(link: SimLink) {
        _openLinks.remove(link.id)
    }

    companion object {
        /** Virtual time 0 maps to this wall-clock epoch (2023-11-14) so "0 = never" checks in the engine hold. */
        const val EPOCH_MS = 1_700_000_000_000L
    }
}

/** A simulated tablet: one [MeshEngine], its store and its radio. */
internal class SimPeer(
    val sim: MeshSim,
    val index: Int,
    val identity: PeerIdentity,
    store: MeshLocalStore,
    val transport: SimTransport,
    engine: MeshEngine,
    val config: MeshEngineConfig = MeshEngineConfig(),
    val powerStateProvider: DevicePowerStateProvider = StaticDevicePowerStateProvider(),
) {
    /** Replaced by [MeshSim.restartPeer]. */
    var store: MeshLocalStore = store
        internal set
    var engine: MeshEngine = engine
        internal set
    var restarts: Int = 0
        internal set

    /** Scope on this Peer's dispatcher for scenario coroutines (publish, join, ...). */
    internal val scope = CoroutineScope(
        SupervisorJob() +
            StandardTestDispatcher(sim.scheduler, name = "peer-$index-script") +
            CoroutineExceptionHandler { _, t -> sim.loop.recordFailure(t) },
    )

    /** Fire-and-forget [block] on this Peer's engine (publish, join, leave...). Failures fail the run. */
    fun launch(block: suspend MeshEngine.() -> Unit): Job = scope.launch { engine.block() }

    val peerIdHex: String get() = identity.peerIdHex
    val digestHex: String get() = engine.localDigestHex.value

    override fun toString(): String = "SimPeer($index, $peerIdHex)"
}
