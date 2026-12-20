package org.frc2713.hawknet.sim

import kotlinx.coroutines.flow.first
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.protocol.HawkNetProtocol
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Inputs every venue scenario takes. [durationMs] null = the scenario's [VenueScenario.defaultDurationMs]. */
internal data class VenueScenarioParams(
    val seed: Long,
    val peerCount: Int,
    val durationMs: Long? = null,
    /** The radio; each run builds a fresh model from it. */
    val radio: SimRadioConfig = SimRadioConfig.Ideal,
    val faults: SimFaultSchedule = SimFaultSchedule.NONE,
    /** How often (virtual ms) the run samples delivery for [VenueScenarioResult.convergedAtMs]. */
    val sampleIntervalMs: Long = 5_000L,
    /** Metrics and invariant probes (#69), attached once the scenario has added its Peers. */
    val probes: List<SimProbe> = emptyList(),
    /** Experimental routing options every Peer runs with (`-Prouting`, #76). */
    val routing: RoutingOptions = RoutingOptions(),
)

/** What a venue run measured. The run's identity and wall time belong to the caller ([SimRunReport] for runner runs). */
internal data class VenueScenarioResult(
    /** Peers actually placed (a seating grid can round the requested count up). */
    val peerCount: Int,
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
    /** Everything above except the trace, for the runner's `scenarioMetrics`. */
    fun toMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "peerCount" to peerCount,
        "deliveryRatio" to deliveryRatio,
        "convergedAtMs" to convergedAtMs,
        "subscribedRecordRemovals" to subscribedRecordRemovals,
    ) + metrics + ("faultTimeline" to faultTimeline)

    fun summary(): String =
        "peers=$peerCount events=$eventCount delivery=${"%.3f".format(deliveryRatio)} converged@$convergedAtMs " +
            "subscribedRemovals=$subscribedRecordRemovals faults=${faultTimeline.size} metrics=$metrics"
}

/**
 * The six venue scenarios from #64. Each is parameterized by Peer count and seed ([VenueScenarioParams]),
 * says what it stresses, which [SimInvariant]s a registered run checks ([invariants]) and which seeded
 * faults it runs with `-Pfaults=true` ([defaultFaults]). Each scenario's KDoc lists its metrics keys and
 * the scenario-specific checks its tests make. Default sizes are the small-N unit-test sizes.
 */
internal enum class VenueScenario(val stresses: String, val defaultPeers: Int, private val defaultMinutes: Int) {
    /**
     * A stand seating grid (each Peer hears Peers up to 3 seats away). One team (10% of Peers) sits in a near-square block
     * and two of its scouts publish a match Record every match (7 min cadence). Everyone else is a Relay Peer.
     * Tests check delivery ratio 1.0 to team members and convergence after the last publish.
     * Default faults: two seeded restarts and one interference burst in the first half of the run.
     * Metrics: `teamSize`, `records`.
     */
    STATIC_STAND("delivery to every subscribed Peer of one Channel inside a dense, static stand", 30, defaultMinutes = 30) {
        override fun run(params: VenueScenarioParams): VenueScenarioResult {
            val grid = SimSeatingGrid.forPeerCount(params.peerCount, rangeSeats = 3)
            return params.execute(this, grid) { venue, duration ->
                val peers = venue.addPeers(params.peerCount, engineConfig)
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
                VenueScenarioHooks(eligible = { it !in scouts }) { mapOf("teamSize" to teamSize, "records" to channel.expectedUuids.size) }
            }
        }

        override fun defaultFaults(peers: Int, durationMs: Long) = SimFaultSchedule(
            SimFault.Churn(SimFault.ChurnMode.RESTART, SimTargets.Random(2), firstHalf(durationMs), downtimeMs = 30_000L),
            SimFault.InterferenceBurst(firstHalf(durationMs), durationMs = 20_000L, lossProbability = 0.5),
        )
    },

    /**
     * One section (full mesh) with up to 40 teams, each on its own Channel, each with one publisher posting at
     * match cadence with a seeded phase. Use `durationMs = 8 h` for a full event day.
     * Tests check delivery ratio 1.0 on every Channel. Default faults: 2% frame loss and mid-session
     * disconnects in the first half of the run.
     * Metrics: `teams`, `records`, `minChannelDelivery`, `wireBytes`.
     */
    MANY_PUBLISHERS("steady-state load from many Channels publishing at match cadence", 12, defaultMinutes = 30) {
        override fun run(params: VenueScenarioParams) = params.execute(this) { venue, duration ->
            val peers = venue.addPeers(params.peerCount, engineConfig)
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
            VenueScenarioHooks {
                mapOf(
                    "teams" to teams,
                    "records" to channels.sumOf { it.expectedUuids.size },
                    "minChannelDelivery" to channels.minOf { venue.deliveryRatio(it) },
                    "wireBytes" to wire.totalBytes,
                )
            }
        }

        override fun defaultFaults(peers: Int, durationMs: Long) = SimFaultSchedule(
            SimFault.FrameLoss(dropProbability = 0.02, window = SimWindow(0L, durationMs / 2)),
            SimFault.MidSessionDisconnect(probability = 0.1, maxDelayMs = 2_000L, window = SimWindow(0L, durationMs / 2)),
        )
    },

    /**
     * Full mesh with a small Relay Buffer (16 KB total, 8 KB per Channel). Half the Peers share a home Channel;
     * the other half are publishers on four foreign Channels pushing 1 KB Records far past the caps.
     * Tests check that Relay Buffer bytes never exceed the cap and home Channel delivery is 1.0.
     * Default faults: frame loss and reordering in the first half of the run.
     * Metrics: `relayBufferCapBytes`, `maxRelayBufferBytes`, `relayEvictions`, `homeDelivery`.
     */
    RELAY_BUFFER_PRESSURE("Relay Buffer eviction when foreign traffic exceeds the caps", 10, defaultMinutes = 10) {
        override val engineConfig: MeshEngineConfig
            get() = MeshEngineConfig(relayBuffer = RelayBufferConfig(maxTotalBytes = RELAY_CAP_BYTES, maxPerChannelBytes = RELAY_CAP_BYTES / 2))

        override fun run(params: VenueScenarioParams) = params.execute(this) { venue, _ ->
            val peers = venue.addPeers(params.peerCount, engineConfig)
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
            VenueScenarioHooks(
                sample = { maxRelayBytes = max(maxRelayBytes, venue.peers.maxOf { it.engine.stats.value.relayBufferBytes }) },
            ) {
                mapOf(
                    "relayBufferCapBytes" to RELAY_CAP_BYTES,
                    "maxRelayBufferBytes" to maxRelayBytes,
                    "relayEvictions" to venue.relayRecordRemovals,
                    "homeDelivery" to venue.deliveryRatio(home),
                )
            }
        }

        override fun defaultFaults(peers: Int, durationMs: Long) = SimFaultSchedule(
            SimFault.FrameLoss(dropProbability = 0.02, reorderProbability = 0.02, window = SimWindow(0L, durationMs / 2)),
        )
    },

    /**
     * Full mesh on one Channel builds hours of history (default 20 virtual minutes, 3 Records per minute,
     * well over the inline Manifest threshold), then one more Peer starts.
     * Tests check that the late joiner catches up within the run. Default faults: mid-session
     * disconnects during the first two minutes of catch-up.
     * Metrics: `historyRecords`, `catchUpMs` (late start to holding every Record), `bucketRequests`.
     */
    LATE_JOINER("catch-up through bucketed Manifests after a long history", 6, defaultMinutes = 25) {
        override fun run(params: VenueScenarioParams) = params.execute(this) { venue, duration ->
            val peers = venue.addPeers(params.peerCount, engineConfig)
            val late = peers.last()
            val channel = venue.channel("event")
            peers.forEach { venue.join(it, channel) }
            val historyMs = historyMs(duration)
            val publishers = peers.dropLast(1).take(3)
            var at = 1_000L
            var n = 0
            while (at < historyMs) {
                venue.publish(publishers[n++ % publishers.size], channel, atMs = at)
                at += 20_000L
            }
            val wire = SimFrameCounter().also { venue.sim.addObserver(it) }
            var caughtUpAt: Long? = null
            VenueScenarioHooks(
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

        override fun defaultFaults(peers: Int, durationMs: Long): SimFaultSchedule {
            val history = historyMs(durationMs)
            return SimFaultSchedule(
                SimFault.MidSessionDisconnect(probability = 0.1, maxDelayMs = 2_000L, window = SimWindow(history, history + 2 * MINUTE)),
            )
        }

        private fun historyMs(durationMs: Long) = max(MINUTE, durationMs - 5 * MINUTE)
    },

    /**
     * Two dense clusters (full mesh inside each) joined by a corridor of four Relay Peers in a chain. The
     * shortest path from the publisher to the far side of cluster B is 7 hops; a Record whose first copy
     * takes a detour inside cluster A arrives at exactly the default hop limit (8). (With a five-Peer
     * corridor, such detours leave part of cluster B without some Records: hop count is the first arrival's
     * path length, not the shortest path.)
     * Tests check delivery ratio 1.0 across the bridge with no Envelope stored past the hop limit.
     * Default faults: cluster A is partitioned from the corridor from 35 s to 75 s, after the first Records have
     * crossed and while it keeps publishing. (A partition from 20 s, before any Record has crossed, leaves
     * cluster B without Records for the rest of the run: after the heal, Relay Peers spray a Record only 2
     * hops into the corridor and no gradient towards cluster B has formed.)
     * Metrics: `corridorLength`, `maxStoredHopCount`, `hopLimit`.
     */
    SPARSE_BRIDGE("multi-hop relay through a thin corridor and the hop limit", 11, defaultMinutes = 10) {
        override fun run(params: VenueScenarioParams): VenueScenarioResult {
            val topology = SimTopology.Explicit()
            return params.execute(this, topology) { venue, _ ->
                val clusterSize = bridgeClusterSize(params.peerCount)
                val peers = venue.addPeers(clusterSize * 2 + CORRIDOR_LENGTH, engineConfig)
                val a = peers.subList(0, clusterSize)
                val corridor = peers.subList(clusterSize, clusterSize + CORRIDOR_LENGTH)
                val b = peers.subList(clusterSize + CORRIDOR_LENGTH, peers.size)
                for (cluster in listOf(a, b)) for (i in cluster.indices) for (j in i + 1 until cluster.size) topology.setLink(cluster[i], cluster[j], rssi = -50)
                val chain = listOf(a.last()) + corridor + listOf(b.first())
                chain.zipWithNext().forEach { (x, y) -> topology.setLink(x, y, rssi = -80) }
                val channel = venue.channel("team")
                (a + b).forEach { venue.join(it, channel) }
                repeat(5) { n -> venue.publish(a.first(), channel, atMs = 10_000L + n * 10_000L) }
                VenueScenarioHooks(eligible = { it !== a.first() }) {
                    val maxHop = venue.peers.maxOf { p -> venue.sim.call(p) { observeRawEnvelopes().first().maxOfOrNull { it.hopCount } ?: 0 } }
                    mapOf(
                        "corridorLength" to CORRIDOR_LENGTH,
                        "maxStoredHopCount" to maxHop,
                        "hopLimit" to (params.routing.hopLimit ?: HawkNetProtocol.DEFAULT_MAX_HOPS),
                    )
                }
            }
        }

        override fun defaultFaults(peers: Int, durationMs: Long) = SimFaultSchedule(
            SimFault.Partition(
                sideA = SimTargets.Peers(*IntArray(bridgeClusterSize(peers)) { it }),
                at = SimWhen.At(35_000L),
                healAfterMs = 40_000L,
            ),
        )

        private fun bridgeClusterSize(peers: Int) = max(2, (peers - CORRIDOR_LENGTH) / 2)
    },

    /**
     * Research finding 7: a static concert crowd where PRoPHET delivered nothing above 100 nodes and
     * Spray-and-Focus only reached the source's direct range. A seating grid where each Peer hears only its
     * 8 neighbours; one publisher at the left edge; subscribers placed at every hop distance 1..7 (inside the
     * default hop limit); every other Peer is a Relay Peer. Spray carries foreign Records 2 hops, so
     * subscribers beyond hop distance [SPRAY_REACH] need gradient (focus) routing.
     *
     * Whether focus routing converges is what this scenario measures, so [invariants] leaves out bounded
     * convergence. Tests check that spray-range subscribers get every Record.
     * Default faults: a 30 s interference burst at 60 s.
     * Metrics: `focusRouting` ("converged: ..." or "not converged: ..." with the beyond-spray delivery count),
     * `deliveryByHopDistance` (Map<Int, Double>), `gradientRoutingConverged` (every subscriber beyond spray
     * reach got every Record), `beyondSprayDelivery`, `firstBeyondSprayDeliveryMs`,
     * `maxHopCountByHopDistance` (path stretch: stored hop count vs seat distance).
     */
    DENSE_CROWD_ROUTING("PRoPHET Spray-and-Focus gradient convergence in a static dense crowd", 24, defaultMinutes = 15) {
        override fun invariants(faults: SimFaultSchedule) =
            super.invariants(faults).filterNot { it is StandardInvariants.BoundedConvergence }

        override fun run(params: VenueScenarioParams): VenueScenarioResult {
            val grid = SimSeatingGrid.forPeerCount(params.peerCount, rangeSeats = 1)
            return params.execute(this, grid) { venue, _ ->
                val peers = venue.addPeers(grid.seats, engineConfig)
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
                VenueScenarioHooks(
                    eligible = { it !== publisher },
                    sample = {
                        if (firstBeyond == null && beyond.any { venue.recordUuids(it, channel).isNotEmpty() }) firstBeyond = venue.sim.nowMs
                    },
                ) {
                    val expected = channel.expectedUuids.toSet()
                    fun delivered(subs: List<SimPeer>) = subs.sumOf { s -> venue.recordUuids(s, channel).count { it in expected } }
                    fun ratio(subs: List<SimPeer>) = delivered(subs).toDouble() / (subs.size * expected.size)
                    val beyondDelivered = delivered(beyond)
                    val beyondPairs = beyond.size * expected.size
                    val converged = beyond.isNotEmpty() && beyondDelivered == beyondPairs
                    mapOf(
                        "grid" to "${grid.columns}x${grid.rows}",
                        "layout" to grid.layout(),
                        "focusRouting" to when {
                            beyond.isEmpty() -> "not measured: no subscriber beyond spray reach $SPRAY_REACH on a ${grid.columns}-column grid"
                            else -> "${if (converged) "converged" else "not converged"}: $beyondDelivered/$beyondPairs " +
                                "beyond-spray deliveries to ${beyond.size} subscribers, first at ${firstBeyond?.let { "${it}ms" } ?: "never"}"
                        },
                        "deliveryByHopDistance" to subscribersByDistance.mapValues { (_, subs) -> ratio(subs) },
                        "beyondSprayDelivery" to if (beyond.isEmpty()) null else ratio(beyond),
                        "gradientRoutingConverged" to converged,
                        "firstBeyondSprayDeliveryMs" to firstBeyond,
                        "maxHopCountByHopDistance" to subscribersByDistance.mapValues { (_, subs) ->
                            subs.maxOf { s -> venue.sim.call(s) { observeRecords(channel.requireId()).first().maxOfOrNull { it.hopCount } ?: 0 } }
                        },
                    )
                }
            }
        }

        override fun defaultFaults(peers: Int, durationMs: Long) = SimFaultSchedule(
            SimFault.InterferenceBurst(SimWhen.At(60_000L), durationMs = 30_000L, lossProbability = 0.3),
        )
    },

    /**
     * How teams actually use HawkNet (#78): 30-60 Channels (teams) at venue scale, each with 6-10 subscribers. Most of
     * a team sits together in the stands, and 1-3 of its members are in the pit, [StandsToPitLayout.PIT_GAP_M] away
     * and out of radio range. A few unsubscribed walkers move between the stands and the pit; they are the only
     * way across. Each team's first in-group subscriber publishes a 2-4 KB Record at match cadence with a seeded
     * phase. Spectators (unsubscribed) fill the stands between team blocks. Layout: [StandsToPitLayout].
     *
     * Today's single per-Channel gradient points to the nearest subscriber, which near the stands group is the group
     * itself, never the pit: `far` delivery is what this scenario measures, so [invariants] leaves out bounded
     * convergence. Tests check in-group delivery and the metric shape.
     * Default faults: one 20 s interference burst in the first half of the run.
     * Metrics: `teams`, `walkers`, `spectators`, `records`, `deliveryDeadlineMs`, `near` and `far` (each
     * `{subscribers, pairs, delivered, deliveryRatio, deliveredWithinDeadlineRatio, latencyMs}`),
     * `bytesPerDeliveredRecord`, `relayBufferPeerBytes` (percentiles over every Peer at every sample, with `p95`),
     * and `layout` (positions, roles and walker routes for the HTML report).
     */
    STANDS_TO_PIT("delivery from team groups in the stands to their members in the pit, carried by walkers", 40, defaultMinutes = 20) {
        override fun invariants(faults: SimFaultSchedule) =
            super.invariants(faults).filterNot { it is StandardInvariants.BoundedConvergence }

        override fun run(params: VenueScenarioParams): VenueScenarioResult {
            val duration = params.durationMs ?: defaultDurationMs
            val layout = StandsToPitLayout.build(params.peerCount, duration, SimSeeds(params.seed).splittable("${SimSeeds.WORKLOAD}/layout"))
            val topology = MovingPlacedTopology(layout.positions, layout.walkers.map { it.peer }.toSet(), params.seed)
            return params.execute(this, topology) { venue, _ ->
                val peers = venue.addPeers(layout.peerCount, engineConfig)
                val random = venue.sim.seeds.splittable("${SimSeeds.WORKLOAD}/publish")
                val channels = (0 until layout.teams).map { t ->
                    val channel = venue.channel("team-$t")
                    (layout.near[t] + layout.far[t]).forEach { venue.join(peers[it], channel) }
                    var at = MINUTE + random.nextLong(MATCH_CADENCE_MS)
                    while (at <= duration - DELIVERY_DEADLINE_MS) {
                        venue.publish(peers[layout.near[t].first()], channel, atMs = at, payloadBytes = 2_048 + random.nextInt(2_049))
                        at += MATCH_CADENCE_MS
                    }
                    channel
                }
                fun walk() {
                    layout.moveWalkers(venue.sim.nowMs)
                    venue.sim.schedule(WALK_STEP_MS, "walk") { walk() }
                }
                walk()
                val wire = SimFrameCounter().also { venue.sim.addObserver(it) }
                val relayBytes = ArrayList<Double>()
                VenueScenarioHooks(
                    eligible = { p -> layout.near.none { it.first() == p.index } },
                    sample = { venue.peers.forEach { relayBytes.add(it.engine.stats.value.relayBufferBytes.toDouble()) } },
                ) {
                    fun group(members: List<List<Int>>): Map<String, Any?> {
                        val latencies = ArrayList<Double>()
                        var pairs = 0
                        channels.forEachIndexed { t, ch ->
                            val expected = ch.expectedUuids.toSet()
                            members[t].forEach { m ->
                                pairs += expected.size
                                venue.sim.call(peers[m]) { observeRecords(ch.requireId()).first() }
                                    .filter { it.uuid in expected }
                                    .forEach { latencies.add((it.receivedAtMs - it.createdAtMs).toDouble()) }
                            }
                        }
                        return linkedMapOf(
                            "subscribers" to members.sumOf { it.size },
                            "pairs" to pairs,
                            "delivered" to latencies.size,
                            "deliveryRatio" to if (pairs == 0) null else latencies.size.toDouble() / pairs,
                            "deliveredWithinDeadlineRatio" to if (pairs == 0) null else latencies.count { it <= DELIVERY_DEADLINE_MS }.toDouble() / pairs,
                            "latencyMs" to SimMetrics.percentiles(latencies),
                        )
                    }
                    val near = group(layout.near.map { it.drop(1) })
                    val far = group(layout.far)
                    val delivered = (near["delivered"] as Int) + (far["delivered"] as Int)
                    mapOf(
                        "teams" to layout.teams,
                        "walkers" to layout.walkers.size,
                        "spectators" to layout.spectators.size,
                        "records" to channels.sumOf { it.expectedUuids.size },
                        "deliveryDeadlineMs" to DELIVERY_DEADLINE_MS,
                        "near" to near,
                        "far" to far,
                        "bytesPerDeliveredRecord" to if (delivered == 0) null else wire.totalBytes.toDouble() / delivered,
                        "relayBufferPeerBytes" to SimMetrics.percentiles(relayBytes),
                        "layout" to layout.toMap(),
                    )
                }
            }
        }

        override fun defaultFaults(peers: Int, durationMs: Long) = SimFaultSchedule(
            SimFault.InterferenceBurst(firstHalf(durationMs), durationMs = 20_000L, lossProbability = 0.3),
        )
    };

    abstract fun run(params: VenueScenarioParams): VenueScenarioResult

    val defaultDurationMs: Long get() = defaultMinutes * MINUTE

    /** Engine config every Peer runs with. */
    open val engineConfig: MeshEngineConfig get() = MeshEngineConfig()

    /** The invariants a registered run checks: the standard set, bounded convergence measured from the end of [faults]. */
    open fun invariants(faults: SimFaultSchedule): List<SimInvariant> = StandardInvariants.all(engineConfig.relayBuffer, faults)

    /** Seeded faults for a run of [peers] Peers over [durationMs]. They stop before the run ends. */
    abstract fun defaultFaults(peers: Int, durationMs: Long): SimFaultSchedule

    companion object {
        const val MINUTE = 60_000L
        const val MATCH_CADENCE_MS = 7 * MINUTE
        const val RELAY_CAP_BYTES = 16 * 1024L
        const val CORRIDOR_LENGTH = 4

        /** `stands-to-pit`: a Record delivered within this long counts as on time; the last publish leaves this long. */
        const val DELIVERY_DEADLINE_MS = 5 * MINUTE

        /** `stands-to-pit`: how often walkers' positions update (1.4 m/s, so 2.8 m per step). */
        const val WALK_STEP_MS = 2_000L

        /** Hop distance reachable without a gradient: foreign hops 0..2 spray, and a member always accepts. */
        const val SPRAY_REACH = HawkNetProtocol.SPRAY_MAX_HOPS + 2

        /** A seeded time in the first half of the run, after its first tenth. */
        private fun firstHalf(durationMs: Long) = SimWhen.Within(durationMs / 10, durationMs / 2)
    }
}

/** Hooks a venue scenario's set-up hands back to the shared run loop. */
internal class VenueScenarioHooks(
    /** Peers seeded fault targets may pick. */
    val eligible: (SimPeer) -> Boolean = { true },
    /** Peers that start later than t=0, with their start time. */
    val deferredStarts: Map<SimPeer, Long> = emptyMap(),
    /** Called at every sample. */
    val sample: () -> Unit = {},
    /** Scenario metrics, computed at the end of the run. */
    val metrics: () -> Map<String, Any?>,
)

/** Builds the venue on [topology], lets the scenario set it up, then runs it to the end and measures. */
private fun VenueScenarioParams.execute(
    scenario: VenueScenario,
    topology: SimTopology = SimTopology.FullMesh(),
    setUp: (SimVenue, durationMs: Long) -> VenueScenarioHooks,
): VenueScenarioResult {
    val duration = durationMs ?: scenario.defaultDurationMs
    SimVenue(seed, topology, radio.build(), faults, probes, routing).use { venue ->
        val hooks = setUp(venue, duration)
        venue.installFaults(hooks.eligible)
        venue.peers.forEach { if (it !in hooks.deferredStarts) it.engine.start() }
        hooks.deferredStarts.forEach { (peer, at) -> venue.startAt(peer, at) }
        val lastPublish = venue.channels.flatMap { it.publishedAtMs.values }.maxOrNull() ?: 0L
        val plan = VenuePlan(venue, lastPublish)
        probes.forEach { it.attach(venue.sim) }
        var convergedAtMs: Long? = null
        while (venue.sim.nowMs < duration) {
            venue.sim.runFor(minOf(sampleIntervalMs, duration - venue.sim.nowMs))
            hooks.sample()
            if (convergedAtMs == null && plan.isConverged(venue.sim)) convergedAtMs = venue.sim.nowMs
            probes.forEach { it.onSample(venue.sim, plan) }
        }
        probes.forEach { it.finish(venue.sim, plan) }
        val pairs = venue.channels.sumOf { it.members.size * it.expectedUuids.size }
        val delivered = venue.channels.sumOf { ch ->
            val expected = ch.expectedUuids.toSet()
            ch.members.sumOf { m -> venue.recordUuids(m, ch).count { it in expected } }
        }
        return VenueScenarioResult(
            peerCount = venue.peers.size,
            traceHash = venue.sim.traceHash,
            eventCount = venue.sim.eventCount,
            deliveryRatio = if (pairs == 0) 1.0 else delivered.toDouble() / pairs,
            convergedAtMs = convergedAtMs,
            subscribedRecordRemovals = venue.subscribedRecordRemovals,
            faultTimeline = venue.faultRuntime.timeline.toList(),
            metrics = hooks.metrics(),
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
 * Stand seating: Peer i sits at column `i % columns`, row `i / columns`, one seat apart. A Peer hears every
 * Peer within [rangeSeats] seats in both directions (Chebyshev distance), so hop distance = seat distance
 * when [rangeSeats] is 1. RSSI falls 4 dB per seat from -50 dBm (a placeholder; [PlacedTopology] is the path-loss model).
 */
internal class SimSeatingGrid(val columns: Int, val rows: Int, private val rangeSeats: Int) : SimTopology {
    val seats: Int get() = columns * rows

    fun indexOf(column: Int, row: Int) = row * columns + column

    /** `scenarioMetrics.layout` for the HTML report: seat column and row of every Peer. */
    fun layout(): Map<String, Any?> = linkedMapOf(
        "units" to "seat",
        "x" to (0 until seats).map { it % columns },
        "y" to (0 until seats).map { it / columns },
    )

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
