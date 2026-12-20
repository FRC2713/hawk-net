package org.frc2713.hawknet.sim

import kotlinx.coroutines.flow.first
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.engine.DevicePowerState
import org.frc2713.hawknet.engine.DevicePowerStateProvider
import org.frc2713.hawknet.engine.InMemoryMeshLocalStore
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.MeshLocalStore
import org.frc2713.hawknet.engine.RecordKey
import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.incompressiblePad
import org.frc2713.hawknet.protocol.HawkNetProtocol

/**
 * Scenario building blocks on top of [MeshSim]: Peers with controllable power state and a store that
 * watches for subscribed-Record removals, seeded Channels, scheduled publishes, a [SimFaultSchedule]
 * and delivery checks. Every check reads Peers through [org.frc2713.hawknet.engine.MeshEngine]'s
 * external API (`observeRecords`, `stats`) or the store seam.
 *
 * [radioModel] defaults to the ideal radio; pass a [DenseRadioModel] to rerun a scenario on the dense radio.
 */
internal class SimVenue(
    seed: Long,
    topology: SimTopology = SimTopology.FullMesh(),
    radioModel: SimRadioModel = IdealRadioModel(),
    faults: SimFaultSchedule = SimFaultSchedule.NONE,
    /** Metrics and invariant probes (#69): every Peer's store, including wiped replacements, is wrapped for them. */
    private val probes: List<SimProbe> = emptyList(),
    /** When set, replaces the routing options of every Peer's config (`-Prouting`, #76). */
    private val routing: RoutingOptions? = null,
) : AutoCloseable {
    val faultRuntime = SimFaultRuntime(faults, topology, radioModel)
    val sim = MeshSim(seed, faultRuntime.topology, faultRuntime.radioModel)
    val peers: List<SimPeer> get() = sim.peers

    private val _channels = ArrayList<SimVenueChannel>()
    val channels: List<SimVenueChannel> get() = _channels
    private val membership = HashMap<Int, MutableList<SimVenueChannel>>()
    private val powerStates = HashMap<Int, SimPowerState>()
    private var faultsInstalled = false

    /** Removals of subscribed (non-Relay-Buffer) Records across all Peers' stores. Must stay 0. */
    var subscribedRecordRemovals: Int = 0
        private set

    /** Relay Buffer Records removed by eviction or TTL pruning across all Peers' stores. */
    var relayRecordRemovals: Int = 0
        private set

    fun addPeers(count: Int, config: MeshEngineConfig = MeshEngineConfig()): List<SimPeer> = List(count) {
        val power = SimPowerState()
        sim.addPeer(config = routing?.let { config.copy(routing = it) } ?: config, store = watchedStore(sim.peers.size), powerStateProvider = power).also { powerStates[it.index] = power }
    }

    fun powerState(peer: SimPeer): SimPowerState = powerStates.getValue(peer.index)

    /** A Channel whose key comes from the `workload/channel/<name>` seed stream. */
    fun channel(name: String): SimVenueChannel {
        val key = ByteArray(HawkNetProtocol.CHANNEL_KEY_BYTES)
        sim.seeds.javaRandom("${SimSeeds.WORKLOAD}/channel/$name").nextBytes(key)
        return SimVenueChannel(name, key).also { _channels.add(it) }
    }

    fun join(peer: SimPeer, channel: SimVenueChannel) {
        val joined = sim.call(peer) { joinChannel(channel.keyBytes, channel.name) }
        channel.channelIdHex = joined.channelIdHex
        channel.members.add(peer)
        membership.getOrPut(peer.index) { ArrayList() }.add(channel)
    }

    fun channelsOf(peer: SimPeer): List<SimVenueChannel> = membership[peer.index].orEmpty()

    /** Schedules [peer] to publish one Record to [channel] at [atMs]; returns its UUID. */
    fun publish(peer: SimPeer, channel: SimVenueChannel, atMs: Long, payloadBytes: Int = 0, ttlSec: Int = HawkNetProtocol.DEFAULT_TTL_SEC): String {
        val uuid = peer.engine.newRecordUuid()
        val n = channel.expectedUuids.size
        channel.expectedUuids.add(uuid)
        channel.publishedAtMs[uuid] = atMs
        val pad = if (payloadBytes > 0) incompressiblePad(payloadBytes, seed = n + 31 * channels.indexOf(channel)) else ""
        val json = """{"peer":${peer.index},"n":$n,"pad":"$pad"}"""
        sim.scheduleAt(atMs, "publish ${channel.name}/$n by ${peer.index}") {
            peer.launch {
                publish(channel.requireId(), RecordTypes.MATCH_REPORT, json, uuid = uuid, ttlSec = ttlSec)
            }
        }
        return uuid
    }

    /** Installs the fault schedule (once); [eligible] limits seeded target picks. Called by [startAll] if needed. */
    fun installFaults(eligible: (SimPeer) -> Boolean = { true }) {
        check(!faultsInstalled)
        faultsInstalled = true
        faultRuntime.install(sim, object : SimFaultHooks {
            override fun eligible(peer: SimPeer) = eligible(peer)
            override fun freshStore(peer: SimPeer) = watchedStore(peer.index)
            override fun powerState(peer: SimPeer) = powerStates[peer.index]
            override fun onWiped(peer: SimPeer) {
                val rejoin = channelsOf(peer).toList()
                peer.launch { rejoin.forEach { joinChannel(it.keyBytes, it.name) } }
            }
        })
    }

    fun startAll() {
        if (!faultsInstalled) installFaults()
        peers.forEach { it.engine.start() }
    }

    fun startAt(peer: SimPeer, atMs: Long) {
        sim.scheduleAt(atMs, "start ${peer.index}") { peer.engine.start() }
    }

    fun recordUuids(peer: SimPeer, channel: SimVenueChannel): Set<String> =
        sim.call(peer) { observeRecords(channel.requireId()).first().map { it.uuid }.toSet() }

    fun recordCounts(channel: SimVenueChannel): List<Int> = peers.map { recordUuids(it, channel).size }

    /** Fraction of (member, published Record) pairs delivered on [channel]. */
    fun deliveryRatio(channel: SimVenueChannel): Double {
        val expected = channel.expectedUuids.toSet()
        if (expected.isEmpty() || channel.members.isEmpty()) return 1.0
        val delivered = channel.members.sumOf { member -> recordUuids(member, channel).count { it in expected } }
        return delivered.toDouble() / (expected.size * channel.members.size)
    }

    /** Whether every member of every Channel holds every Record scheduled for it (including future publishes). */
    fun allDelivered(channels: List<SimVenueChannel> = this.channels): Boolean = channels.all { ch ->
        ch.members.all { member -> recordUuids(member, ch).containsAll(ch.expectedUuids) }
    }

    /** Whether every member of every Channel holds every Record published so far to it. */
    fun deliveredSoFar(channels: List<SimVenueChannel> = this.channels): Boolean = channels.all { ch ->
        val due = ch.expectedUuids.filter { ch.publishedAtMs.getValue(it) <= sim.nowMs }
        ch.members.all { member -> recordUuids(member, ch).containsAll(due) }
    }

    override fun close() = sim.close()

    private fun watchedStore(peerIndex: Int): MeshLocalStore = SubscribedRemovalWatchingStore(
        if (probes.isEmpty()) InMemoryMeshLocalStore() else SimProbe.wrapStore(probes, peerIndex),
        onRelayRemoved = { relayRecordRemovals += it },
        onSubscribedRemoved = { subscribedRecordRemovals += it },
    )
}

internal class SimVenueChannel(val name: String, val keyBytes: ByteArray) {
    var channelIdHex: String? = null
        internal set
    val members = ArrayList<SimPeer>()
    val expectedUuids = ArrayList<String>()
    val publishedAtMs = HashMap<String, Long>()

    fun requireId(): String = checkNotNull(channelIdHex) { "Channel $name has no members yet" }
}

/** Controllable [DevicePowerStateProvider]: faults push battery / charging changes through the engine's seam. */
internal class SimPowerState(initial: DevicePowerState = DevicePowerState()) : DevicePowerStateProvider {
    private var state = initial
    private var listener: ((DevicePowerState) -> Unit)? = null

    override fun currentState() = state
    override fun startObserving(onStateChanged: (DevicePowerState) -> Unit) {
        listener = onStateChanged
    }

    override fun stopObserving() {
        listener = null
    }

    fun set(newState: DevicePowerState) {
        state = newState
        listener?.invoke(newState)
    }
}

/**
 * Store decorator that reports removals of subscribed and Relay Buffer Records. Relay Buffer eviction and TTL pruning go
 * through [deleteByKeys]; any subscribed key in such a call breaks the two-tier storage guarantee.
 */
internal class SubscribedRemovalWatchingStore(
    private val inner: MeshLocalStore,
    private val onRelayRemoved: (Int) -> Unit = {},
    private val onSubscribedRemoved: (Int) -> Unit,
) : MeshLocalStore by inner {
    override suspend fun deleteByKeys(keys: List<RecordKey>) {
        if (keys.isNotEmpty()) {
            val wanted = keys.toSet()
            val hit = inner.getAllRecordKeys().filter { RecordKey(it.channelIdHex, it.uuid) in wanted }
            val subscribed = hit.count { !it.isRelayBuffer }
            if (subscribed > 0) onSubscribedRemoved(subscribed)
            if (hit.size > subscribed) onRelayRemoved(hit.size - subscribed)
        }
        inner.deleteByKeys(keys)
    }

    override suspend fun deleteByChannel(channelIdHex: String) {
        val subscribed = inner.getAllRecordKeys().count { !it.isRelayBuffer && it.channelIdHex == channelIdHex }
        if (subscribed > 0) onSubscribedRemoved(subscribed)
        inner.deleteByChannel(channelIdHex)
    }

    override suspend fun deleteAll() {
        val subscribed = inner.getAllRecordKeys().count { !it.isRelayBuffer }
        if (subscribed > 0) onSubscribedRemoved(subscribed)
        inner.deleteAll()
    }
}
