package org.frc2713.hawknet.sim

import kotlinx.coroutines.flow.first
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.protocol.HawkNetProtocol
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Inputs every venue scenario takes. [durationMs] null = the scenario's own default.
 * [channelModel] is a factory because a model attaches to one [MeshSim]; pass #67's dense model here.
 */
internal data class VenueScenarioParams(
    val seed: Long,
    val peerCount: Int,
    val durationMs: Long? = null,
    val channelModel: () -> SimChannelModel = { IdealChannelModel() },
    val faults: SimFaultSchedule = SimFaultSchedule.NONE,
    /** How often (virtual ms) the run samples delivery for [VenueScenarioResult.convergedAtMs]. */
    val sampleIntervalMs: Long = 5_000L,
    /** Metrics and invariant probes (#69), attached once the scenario has added its Peers. */
    val probes: List<SimProbe> = emptyList(),
)

internal data class VenueScenarioResult(
    val scenario: String,
    val seed: Long,
    val peerCount: Int,
    val virtualMs: Long,
    val wallMs: Long,
    val traceHash: String,
    val eventCount: Long,
    /** Delivered (member, Record) pairs over expected pairs, across every Channel, at the end of the run. */
    val deliveryRatio: Double,
    /** First sample after the last publish at which every member held every Record, or null. */
    val convergedAtMs: Long?,
    /** Subscribed Records removed from any store (two-tier storage guarantee: must be 0). */
    val subscribedRecordRemovals: Int,
    val faultTimeline: List<String>,
    /** Scenario-specific measurements, documented on each [VenueScenario]. */
    val metrics: Map<String, Any?>,
) {
    fun summary(): String =
        "$scenario seed=$seed peers=$peerCount virtual=${virtualMs}ms wall=${wallMs}ms events=$eventCount " +
            "delivery=${"%.3f".format(deliveryRatio)} converged@$convergedAtMs subscribedRemovals=$subscribedRecordRemovals " +
            "faults=${faultTimeline.size} metrics=$metrics"
}

/**
 * The six venue scenarios from #64. Each is parameterized by Peer count and seed ([VenueScenarioParams]),
 * says what it stresses and which invariants its tests check. Metrics keys are listed per scenario.
 */
internal enum class VenueScenario(val stresses: String, val invariants: List<String>) {
    /**
     * A stand seating grid (each Peer hears Peers up to 3 seats away). One team (10% of Peers) sits in a near-square block
     * and two of its scouts publish a match Record every match (7 min cadence). Everyone else is a Relay Peer.
     * Metrics: `teamSize`, `records`.
     */
    STATIC_STAND(
        stresses = "delivery to every subscribed Peer of one Channel inside a dense, static stand",
        invariants = listOf("delivery ratio 1.0 to team members", "convergence after the last publish", "no subscribed eviction"),
    ) {
        override fun run(params: VenueScenarioParams) = params.execute(this, defaultDurationMs = 30 * MINUTE) { venue, duration ->
            val grid = SimSeatingGrid.forPeerCount(params.peerCount, rangeSeats = 3)
            venue.useTopology(grid)
            val peers = venue.addPeers(params.peerCount)
            // The team sits together in a near-square block of seats at a seeded spot in the stand.
            val teamSize = max(3, params.peerCount / 10)
            val blockWidth = minOf(grid.columns, ceil(sqrt(teamSize.toDouble())).toInt())
            val blockRows = minOf(grid.rows, ceil(teamSize.toDouble() / blockWidth).toInt())
            val random = venue.sim.seeds.splittable("${SimSeeds.WORKLOAD}/team")
            val left = random.nextInt(grid.columns - blockWidth + 1)
            val top = random.nextInt(grid.rows - blockRows + 1)
            val team = (0 until blockRows).flatMap { r -> (0 until blockWidth).map { c -> grid.indexOf(left + c, top + r) } }
                .filter { it < peers.size }
                .take(teamSize)
                .map { peers[it] }
            val channel = venue.channel("team")
            team.forEach { venue.join(it, channel) }
            val scouts = team.take(2)
            var matchAt = MINUTE
            while (matchAt <= duration - 3 * MINUTE) {
                scouts.forEach { venue.publish(it, channel, atMs = matchAt + 1_000L * it.index % 30_000L) }
                matchAt += MATCH_CADENCE_MS
            }
            ScenarioSetup(eligible = { it !in scouts }) { mapOf("teamSize" to teamSize, "records" to channel.expectedUuids.size) }
        }
    },

    /**
     * One section (full mesh) with up to 40 teams, each on its own Channel, each with one publisher posting at
     * match cadence with a seeded phase. Use `durationMs = 8 h` for a full event day.
     * Metrics: `teams`, `records`, `minChannelDelivery`, `wireBytes`.
     */
    MANY_PUBLISHERS(
        stresses = "steady-state load from many Channels publishing at match cadence",
        invariants = listOf("delivery ratio 1.0 on every Channel", "convergence after the last publish", "no subscribed eviction"),
    ) {
        override fun run(params: VenueScenarioParams) = params.execute(this, defaultDurationMs = 30 * MINUTE) { venue, duration ->
            val peers = venue.addPeers(params.peerCount)
            val teams = (params.peerCount / 3).coerceIn(2, 40)
            val random = venue.sim.seeds.splittable("${SimSeeds.WORKLOAD}/phase")
            val channels = (0 until teams).map { t ->
                val channel = venue.channel("team-$t")
                val members = peers.filterIndexed { i, _ -> i % teams == t }
                members.forEach { venue.join(it, channel) }
                var at = random.nextLong(MATCH_CADENCE_MS)
                while (at <= duration - 3 * MINUTE) {
                    venue.publish(members.first(), channel, atMs = at)
                    at += MATCH_CADENCE_MS
                }
                channel
            }
            val wire = SimFrameCounter().also { venue.sim.addObserver(it) }
            ScenarioSetup {
                mapOf(
                    "teams" to teams,
                    "records" to channels.sumOf { it.expectedUuids.size },
                    "minChannelDelivery" to channels.minOf { venue.deliveryRatio(it) },
                    "wireBytes" to wire.totalBytes,
                )
            }
        }
    },

    /**
     * Full mesh with a small Relay Buffer (16 KB total, 8 KB per Channel). Half the Peers share a home Channel;
     * the other half are publishers on four foreign Channels pushing 1 KB Records far past the caps.
     * Metrics: `relayBufferCapBytes`, `maxRelayBufferBytes`, `relayEvictions`.
     */
    RELAY_BUFFER_PRESSURE(
        stresses = "Relay Buffer eviction when foreign traffic exceeds the caps",
        invariants = listOf("no subscribed eviction", "Relay Buffer bytes never exceed the cap", "home Channel delivery 1.0"),
    ) {
        override fun run(params: VenueScenarioParams) = params.execute(
            this,
            defaultDurationMs = 10 * MINUTE,
            engineConfig = MeshEngineConfig(relayBuffer = RelayBufferConfig(maxTotalBytes = 16 * 1024L, maxPerChannelBytes = 8 * 1024L)),
        ) { venue, _ ->
            val peers = venue.addPeers(params.peerCount)
            val home = venue.channel("home")
            val (homeMembers, others) = peers.partition { it.index % 2 == 0 }
            homeMembers.forEach { venue.join(it, home) }
            homeMembers.take(2).forEach { p -> repeat(5) { n -> venue.publish(p, home, atMs = 30_000L + n * 20_000L, payloadBytes = 1024) } }
            val foreign = (0 until 4).map { venue.channel("foreign-$it") }
            others.forEachIndexed { i, p ->
                val ch = foreign[i % foreign.size]
                venue.join(p, ch)
                repeat(20) { n -> venue.publish(p, ch, atMs = 10_000L + n * 5_000L + p.index, payloadBytes = 1024) }
            }
            var maxRelayBytes = 0L
            ScenarioSetup(
                sample = { maxRelayBytes = max(maxRelayBytes, venue.peers.maxOf { it.engine.stats.value.relayBufferBytes }) },
            ) {
                mapOf(
                    "relayBufferCapBytes" to 16 * 1024L,
                    "maxRelayBufferBytes" to maxRelayBytes,
                    "relayEvictions" to venue.relayRecordRemovals,
                    "homeDelivery" to venue.deliveryRatio(home),
                )
            }
        }
    },

    /**
     * Full mesh on one Channel builds hours of history (default 20 virtual minutes, 3 Records per minute,
     * well over the inline Manifest threshold), then one more Peer starts.
     * Metrics: `historyRecords`, `catchUpMs` (late start to holding every Record), `bucketRequests`.
     */
    LATE_JOINER(
        stresses = "catch-up through bucketed Manifests after a long history",
        invariants = listOf("late joiner catches up within the run", "delivery ratio 1.0", "no subscribed eviction"),
    ) {
        override fun run(params: VenueScenarioParams) = params.execute(this, defaultDurationMs = 25 * MINUTE) { venue, duration ->
            val peers = venue.addPeers(params.peerCount)
            val late = peers.last()
            val channel = venue.channel("event")
            peers.forEach { venue.join(it, channel) }
            val historyMs = duration - 5 * MINUTE
            val publishers = peers.dropLast(1).take(3)
            var at = 1_000L
            var n = 0
            while (at < historyMs) {
                venue.publish(publishers[n++ % publishers.size], channel, atMs = at)
                at += 20_000L
            }
            val wire = SimFrameCounter().also { venue.sim.addObserver(it) }
            var caughtUpAt: Long? = null
            ScenarioSetup(
                eligible = { it !== late },
                deferredStarts = mapOf(late to historyMs),
                sample = {
                    if (caughtUpAt == null && venue.sim.nowMs >= historyMs &&
                        venue.recordUuids(late, channel).containsAll(channel.expectedUuids)
                    ) {
                        caughtUpAt = venue.sim.nowMs
                    }
                },
            ) {
                mapOf(
                    "historyRecords" to channel.expectedUuids.size,
                    "catchUpMs" to caughtUpAt?.let { it - historyMs },
                    "bucketRequests" to wire.countsByType[HawkNetProtocol.FRAME_BUCKET_REQ],
                )
            }
        }
    },

    /**
     * Two dense clusters (full mesh inside each) joined by a corridor of four Relay Peers in a chain. The
     * shortest path from the publisher to the far side of cluster B is 7 hops; a Record whose first copy
     * takes a detour inside cluster A arrives at exactly the default hop limit (8). (With a five-Peer
     * corridor, such detours leave part of cluster B without some Records: hop count is the first arrival's
     * path length, not the shortest path.)
     * Metrics: `corridorLength`, `maxStoredHopCount`, `hopLimit`.
     */
    SPARSE_BRIDGE(
        stresses = "multi-hop relay through a thin corridor and the hop limit",
        invariants = listOf("delivery ratio 1.0 across the bridge", "no Envelope stored past the hop limit", "no subscribed eviction"),
    ) {
        override fun run(params: VenueScenarioParams) = params.execute(this, defaultDurationMs = 10 * MINUTE) { venue, _ ->
            val corridorLength = 4
            val clusterSize = max(2, (params.peerCount - corridorLength) / 2)
            val topology = SimTopology.Explicit()
            venue.useTopology(topology)
            val peers = venue.addPeers(clusterSize * 2 + corridorLength)
            val a = peers.subList(0, clusterSize)
            val corridor = peers.subList(clusterSize, clusterSize + corridorLength)
            val b = peers.subList(clusterSize + corridorLength, peers.size)
            for (cluster in listOf(a, b)) for (i in cluster.indices) for (j in i + 1 until cluster.size) topology.setLink(cluster[i], cluster[j], rssi = -50)
            val chain = listOf(a.last()) + corridor + listOf(b.first())
            chain.zipWithNext().forEach { (x, y) -> topology.setLink(x, y, rssi = -80) }
            val channel = venue.channel("team")
            (a + b).forEach { venue.join(it, channel) }
            repeat(5) { n -> venue.publish(a.first(), channel, atMs = 10_000L + n * 10_000L) }
            ScenarioSetup(eligible = { it !== a.first() }) {
                val maxHop = venue.peers.maxOf { p -> venue.sim.call(p) { observeRawEnvelopes().first().maxOfOrNull { it.hopCount } ?: 0 } }
                mapOf(
                    "corridorLength" to corridorLength,
                    "maxStoredHopCount" to maxHop,
                    "hopLimit" to HawkNetProtocol.DEFAULT_MAX_HOPS,
                )
            }
        }
    },

    /**
     * Research finding 7: a static concert crowd where PRoPHET delivered nothing above 100 nodes and
     * Spray-and-Focus only reached the source's direct range. A seating grid where each Peer hears only its
     * 8 neighbours; one publisher at the left edge; subscribers placed at every hop distance 1..7 (inside the
     * default hop limit); every other Peer is a Relay Peer. Spray carries foreign Records 2 hops, so
     * subscribers beyond hop distance [SPRAY_REACH] need gradient (focus) routing.
     * Metrics: `deliveryByHopDistance` (Map<Int, Double>), `gradientRoutingConverged` (every subscriber
     * beyond spray reach got every Record), `beyondSprayDelivery`, `firstBeyondSprayDeliveryMs`,
     * `maxHopCountByHopDistance` (path stretch: stored hop count vs seat distance).
     */
    DENSE_CROWD_ROUTING(
        stresses = "PRoPHET Spray-and-Focus gradient convergence in a static dense crowd",
        invariants = listOf("spray-range subscribers get every Record", "reports whether focus routing converges", "no subscribed eviction"),
    ) {
        override fun run(params: VenueScenarioParams) = params.execute(this, defaultDurationMs = 15 * MINUTE) { venue, _ ->
            val grid = SimSeatingGrid.forPeerCount(params.peerCount, rangeSeats = 1)
            venue.useTopology(grid)
            val peers = venue.addPeers(grid.seats)
            val publisher = peers[grid.indexOf(column = 0, row = grid.rows / 2)]
            val random = venue.sim.seeds.splittable("${SimSeeds.WORKLOAD}/subscribers")
            val maxDistance = minOf(grid.columns - 1, HawkNetProtocol.DEFAULT_MAX_HOPS - 1)
            val perDistance = max(1, grid.rows / 6)
            val subscribersByDistance = (1..maxDistance).associateWith { d ->
                // Column d, any row within d of the publisher's row: Chebyshev (hop) distance is exactly d.
                val rows = (0 until grid.rows).filter { abs(it - grid.rows / 2) <= d }
                SimTargets.pick(rows.map { peers[grid.indexOf(d, it)] }, perDistance, random)
            }
            val channel = venue.channel("team")
            venue.join(publisher, channel)
            subscribersByDistance.values.flatten().forEach { venue.join(it, channel) }
            repeat(5) { n -> venue.publish(publisher, channel, atMs = 30_000L + n * 30_000L) }
            var firstBeyond: Long? = null
            val beyond = subscribersByDistance.filterKeys { it > SPRAY_REACH }.values.flatten()
            ScenarioSetup(
                eligible = { it !== publisher },
                sample = {
                    if (firstBeyond == null && beyond.any { venue.recordUuids(it, channel).isNotEmpty() }) firstBeyond = venue.sim.nowMs
                },
            ) {
                val expected = channel.expectedUuids.toSet()
                fun ratio(subs: List<SimPeer>) =
                    subs.sumOf { s -> venue.recordUuids(s, channel).count { it in expected } }.toDouble() / (subs.size * expected.size)
                mapOf(
                    "grid" to "${grid.columns}x${grid.rows}",
                    "deliveryByHopDistance" to subscribersByDistance.mapValues { (_, subs) -> ratio(subs) },
                    "beyondSprayDelivery" to if (beyond.isEmpty()) null else ratio(beyond),
                    "gradientRoutingConverged" to (beyond.isNotEmpty() && ratio(beyond) == 1.0),
                    "firstBeyondSprayDeliveryMs" to firstBeyond,
                    "maxHopCountByHopDistance" to subscribersByDistance.mapValues { (_, subs) ->
                        subs.maxOf { s -> venue.sim.call(s) { observeRecords(channel.requireId()).first().maxOfOrNull { it.hopCount } ?: 0 } }
                    },
                )
            }
        }
    };

    abstract fun run(params: VenueScenarioParams): VenueScenarioResult

    companion object {
        const val MINUTE = 60_000L
        const val MATCH_CADENCE_MS = 7 * MINUTE

        /** Hop distance reachable without a gradient: foreign hops 0..2 spray, and a member always accepts. */
        const val SPRAY_REACH = HawkNetProtocol.SPRAY_MAX_HOPS + 2
    }
}

/** What a scenario's set-up hands back to the shared runner. */
internal class ScenarioSetup(
    /** Peers seeded fault targets may pick. */
    val eligible: (SimPeer) -> Boolean = { true },
    /** Peers that start later than t=0, with their start time. */
    val deferredStarts: Map<SimPeer, Long> = emptyMap(),
    /** Called at every sample. */
    val sample: () -> Unit = {},
    /** Scenario metrics, computed at the end of the run. */
    val metrics: () -> Map<String, Any?>,
)

private fun VenueScenarioParams.execute(
    scenario: VenueScenario,
    defaultDurationMs: Long,
    engineConfig: MeshEngineConfig = MeshEngineConfig(),
    setUp: (ScenarioVenue, Long) -> ScenarioSetup,
): VenueScenarioResult {
    val wallStart = System.nanoTime()
    val duration = durationMs ?: defaultDurationMs
    val builder = ScenarioVenue(this, engineConfig)
    val setup = setUp(builder, duration)
    val venue = builder.venue
    venue.use {
        venue.installFaults(setup.eligible)
        venue.peers.forEach { if (it !in setup.deferredStarts) it.engine.start() }
        setup.deferredStarts.forEach { (peer, at) -> venue.startAt(peer, at) }
        val lastPublish = venue.channels.flatMap { it.publishedAtMs.values }.maxOrNull() ?: 0L
        val plan = VenuePlan(venue, lastPublish)
        probes.forEach { it.attach(venue.sim) }
        var convergedAtMs: Long? = null
        while (venue.sim.nowMs < duration) {
            venue.sim.runFor(minOf(sampleIntervalMs, duration - venue.sim.nowMs))
            setup.sample()
            if (convergedAtMs == null && plan.isConverged(venue.sim)) convergedAtMs = venue.sim.nowMs
            probes.forEach { it.onSample(venue.sim, plan) }
        }
        probes.forEach { it.finish(venue.sim, plan) }
        val pairs = venue.channels.sumOf { it.members.size * it.expectedUuids.size }
        val delivered = venue.channels.sumOf { ch ->
            val expected = ch.expectedUuids.toSet()
            ch.members.sumOf { m -> venue.recordUuids(m, ch).count { it in expected } }
        }
        val metrics = setup.metrics()
        return VenueScenarioResult(
            scenario = scenario.name,
            seed = seed,
            peerCount = venue.peers.size,
            virtualMs = venue.sim.nowMs,
            wallMs = (System.nanoTime() - wallStart) / 1_000_000L,
            traceHash = venue.sim.traceHash,
            eventCount = venue.sim.eventCount,
            deliveryRatio = if (pairs == 0) 1.0 else delivered.toDouble() / pairs,
            convergedAtMs = convergedAtMs,
            subscribedRecordRemovals = venue.subscribedRecordRemovals,
            faultTimeline = venue.faultRuntime.timeline.toList(),
            metrics = metrics,
        )
    }
}

/** Venue convergence for probes: after the last publish, every member holds every Record (cached per instant). */
private class VenuePlan(private val venue: SimVenue, override val quietAfterMs: Long) : SimWorkloadPlan {
    private var cachedAtMs = -1L
    private var cached = false

    override fun isConverged(sim: MeshSim): Boolean {
        if (sim.nowMs != cachedAtMs) {
            cachedAtMs = sim.nowMs
            cached = sim.nowMs > quietAfterMs && venue.allDelivered()
        }
        return cached
    }

    override fun subscribedRecordCount(sim: MeshSim, peer: SimPeer): Int =
        venue.channels.filter { peer in it.members }.sumOf { venue.recordUuids(peer, it).size }
}

/**
 * Lets a scenario pick its topology before the [SimVenue] (and its [MeshSim]) exists; the venue is built
 * on first use. Delegates the venue API scenarios use.
 */
internal class ScenarioVenue(private val params: VenueScenarioParams, private val engineConfig: MeshEngineConfig) {
    private var topology: SimTopology = SimTopology.FullMesh()
    private var built: SimVenue? = null

    val venue: SimVenue
        get() = built ?: SimVenue(params.seed, topology, params.channelModel(), params.faults, params.probes).also { built = it }

    fun useTopology(topology: SimTopology) {
        check(built == null) { "Pick the topology before adding Peers" }
        this.topology = topology
    }

    val sim: MeshSim get() = venue.sim
    val peers: List<SimPeer> get() = venue.peers
    val relayRecordRemovals: Int get() = venue.relayRecordRemovals

    fun addPeers(count: Int) = venue.addPeers(count, engineConfig)
    fun channel(name: String) = venue.channel(name)
    fun join(peer: SimPeer, channel: SimVenueChannel) = venue.join(peer, channel)
    fun publish(peer: SimPeer, channel: SimVenueChannel, atMs: Long, payloadBytes: Int = 0) = venue.publish(peer, channel, atMs, payloadBytes)
    fun recordUuids(peer: SimPeer, channel: SimVenueChannel) = venue.recordUuids(peer, channel)
    fun deliveryRatio(channel: SimVenueChannel) = venue.deliveryRatio(channel)
}

/**
 * Stand seating: Peer i sits at column `i % columns`, row `i / columns`, one seat apart. A Peer hears every
 * Peer within [rangeSeats] seats in both directions (Chebyshev distance), so hop distance = seat distance
 * when [rangeSeats] is 1. RSSI falls 4 dB per seat from -50 dBm (placeholder until #67's path-loss model).
 */
internal class SimSeatingGrid(val columns: Int, val rows: Int, private val rangeSeats: Int) : SimTopology {
    val seats: Int get() = columns * rows

    fun indexOf(column: Int, row: Int) = row * columns + column

    fun seatDistance(a: Int, b: Int) = max(abs(a % columns - b % columns), abs(a / columns - b / columns))

    override fun rssi(from: SimPeer, to: SimPeer): Int? {
        val d = seatDistance(from.index, to.index)
        return if (d in 1..rangeSeats) -50 - 4 * d else null
    }

    companion object {
        /** A grid about twice as wide as deep, with at least [peerCount] seats and at least 3 rows. */
        fun forPeerCount(peerCount: Int, rangeSeats: Int): SimSeatingGrid {
            val rows = max(3, sqrt(peerCount / 2.0).roundToInt())
            val columns = ceil(peerCount.toDouble() / rows).toInt()
            return SimSeatingGrid(columns, rows, rangeSeats)
        }
    }
}

/** Counts frames and wire bytes by frame type without keeping decoded messages (cheap at large N). */
internal class SimFrameCounter : SimObserver {
    private val counts = HashMap<Byte, Int>()
    var totalBytes = 0L
        private set
    val countsByType: Map<Byte, Int> get() = counts

    override fun onEvent(event: SimEvent) {
        if (event !is SimEvent.FrameSent || event.frame.size < 2) return
        counts.merge(event.frame[1], 1, Int::plus)
        totalBytes += event.frame.size
    }
}
