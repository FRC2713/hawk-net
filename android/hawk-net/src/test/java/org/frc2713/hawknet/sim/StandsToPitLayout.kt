package org.frc2713.hawknet.sim

import java.util.SplittableRandom
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Where everyone is in the `stands-to-pit` venue (#78), in metres. Channels are teams. Each team has a block of
 * seats in the stands holding its in-group subscribers ([near]) and a pit stall [PIT_GAP_M] further back holding
 * its 1-3 far subscribers ([far]). Spectators are unsubscribed Peers scattered between team blocks. Walkers are
 * unsubscribed Peers who dwell in the stands or the pit and walk between them, the only link across the gap.
 *
 * Peer indices: every team's near subscribers, then spectators, then every team's far subscribers, then walkers.
 * Everything derives from [random] (the scenario's workload seed stream), so the layout replays per seed.
 */
internal class StandsToPitLayout private constructor(
    val positions: MutableList<SimPosition>,
    /** Per team: Peer indices of its in-group subscribers in the stands; the first one publishes. */
    val near: List<List<Int>>,
    /** Per team: Peer indices of its pit subscribers. */
    val far: List<List<Int>>,
    val spectators: List<Int>,
    val walkers: List<Walker>,
    val standsDepthM: Double,
) {
    val peerCount: Int get() = positions.size
    val teams: Int get() = near.size

    /** A walker's route as keyframes: it is at `points[i]` at `atMs[i]` and moves in a straight line between them. */
    class Walker(val peer: Int, val atMs: LongArray, val points: List<SimPosition>) {
        fun positionAt(nowMs: Long): SimPosition {
            val i = atMs.indexOfLast { it <= nowMs }
            if (i < 0) return points.first()
            if (i == atMs.size - 1) return points.last()
            val f = (nowMs - atMs[i]).toDouble() / (atMs[i + 1] - atMs[i])
            val a = points[i]
            val b = points[i + 1]
            return SimPosition(a.xM + (b.xM - a.xM) * f, a.yM + (b.yM - a.yM) * f)
        }
    }

    /** Moves every walker to where its route puts it at [nowMs]. */
    fun moveWalkers(nowMs: Long) = walkers.forEach { positions[it.peer] = it.positionAt(nowMs) }

    /** Peer roles for reports: `near`, `far`, `spectator` or `walker`, indexed by Peer. */
    fun roles(): List<String> {
        val roles = Array(peerCount) { "spectator" }
        near.flatten().forEach { roles[it] = "near" }
        far.flatten().forEach { roles[it] = "far" }
        walkers.forEach { roles[it.peer] = "walker" }
        return roles.toList()
    }

    /** `scenarioMetrics.layout` for the HTML report: start positions, roles and walker routes. */
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "units" to "m",
        "x" to positions.indices.map { start(it).xM },
        "y" to positions.indices.map { start(it).yM },
        "role" to roles(),
        // The empty band between the stands and the pit; the report draws it collapsed.
        "gapY" to listOf(standsDepthM, standsDepthM + PIT_GAP_M),
        "walkers" to walkers.map { w ->
            linkedMapOf("peer" to w.peer, "atMs" to w.atMs, "x" to w.points.map { it.xM }, "y" to w.points.map { it.yM })
        },
    )

    private val startPositions = positions.toList()
    private fun start(i: Int) = startPositions[i]

    companion object {
        const val SEAT_SPACING_M = 0.8
        const val CELL_PITCH_X_M = 4.0
        const val CELL_PITCH_Y_M = 3.0
        const val STALL_PITCH_M = 5.0

        /** Stands to pit: far beyond radio range (about 16 m median, under 50 m even with +3 sigma shadowing). */
        const val PIT_GAP_M = 100.0
        const val WALK_SPEED_M_PER_S = 1.4
        const val MIN_DWELL_MS = 3 * 60_000L
        const val MAX_DWELL_MS = 8 * 60_000L

        fun teamsFor(peerCount: Int) = (peerCount / 9).coerceIn(2, 60)
        fun walkersFor(peerCount: Int) = max(2, peerCount / 50)

        fun seeded(peerCount: Int, durationMs: Long, seed: Long, staggered: Boolean = false) =
            build(peerCount, durationMs, SimSeeds(seed).splittable("${SimSeeds.WORKLOAD}/layout"), staggered)

        fun build(peerCount: Int, durationMs: Long, random: SplittableRandom, staggered: Boolean = false): StandsToPitLayout {
            val walkerCount = walkersFor(peerCount)
            var teams = teamsFor(peerCount)
            // Per team: 6-10 subscribers, 1-3 of them in the pit. Drop teams until they fit.
            var sizes: List<Pair<Int, Int>>
            while (true) {
                sizes = List(teams) { 6 + random.nextInt(5) to 1 + random.nextInt(3) }
                if (sizes.sumOf { it.first } + walkerCount <= peerCount || teams == 2) break
                teams--
            }
            require(sizes.sumOf { it.first } + walkerCount <= peerCount) { "stands-to-pit needs at least ${sizes.sumOf { it.first } + walkerCount} Peers" }

            var next = 0
            val near = sizes.map { (total, far) -> List(total - far) { next++ } }
            val spectators = List(peerCount - walkerCount - sizes.sumOf { it.first }) { next++ }
            val far = sizes.map { (_, f) -> List(f) { next++ } }
            val walkerPeers = List(walkerCount) { next++ }
            val positions = MutableList(peerCount) { SimPosition(0.0, 0.0) }

            // Stands: a grid of cells (team blocks and single spectators) in seeded order.
            val cells: MutableList<List<Int>> = (near + spectators.map { listOf(it) }).toMutableList()
            for (i in cells.indices.reversed()) {
                val j = random.nextInt(i + 1)
                cells[i] = cells[j].also { cells[j] = cells[i] }
            }
            val cellColumns = ceil(sqrt(cells.size * 2.0)).toInt()
            cells.forEachIndexed { c, members ->
                val x0 = (c % cellColumns) * CELL_PITCH_X_M
                val y0 = (c / cellColumns) * CELL_PITCH_Y_M
                members.forEachIndexed { k, p -> positions[p] = SimPosition(x0 + (k % 4) * SEAT_SPACING_M, y0 + (k / 4) * SEAT_SPACING_M) }
            }
            val standsWidth = cellColumns * CELL_PITCH_X_M
            val standsDepth = ceil(cells.size.toDouble() / cellColumns) * CELL_PITCH_Y_M

            // Pit: one stall per team, on a grid behind the gap.
            val pitTop = standsDepth + PIT_GAP_M
            val stallColumns = ceil(sqrt(teams * 2.0)).toInt()
            far.forEachIndexed { t, members ->
                val x0 = (t % stallColumns) * STALL_PITCH_M
                val y0 = pitTop + (t / stallColumns) * STALL_PITCH_M
                members.forEachIndexed { k, p -> positions[p] = SimPosition(x0 + k * SEAT_SPACING_M, y0) }
            }
            val pitWidth = stallColumns * STALL_PITCH_M
            val pitDepth = ceil(teams.toDouble() / stallColumns) * STALL_PITCH_M

            fun pointIn(pit: Boolean) = if (pit) {
                SimPosition(random.nextDouble() * pitWidth, pitTop + random.nextDouble() * pitDepth)
            } else {
                SimPosition(random.nextDouble() * standsWidth, random.nextDouble() * standsDepth)
            }

            // Start the cycle before t=0 so a short run also sees walkers in both zones.
            // Each leg starts seven minutes after the last. Travel time comes out of dwell.
            fun shuttle(index: Int, peer: Int): Walker {
                val leg = VenueScenario.MATCH_CADENCE_MS
                val cycle = 2 * leg
                var departure = cycle * index / walkerCount - cycle
                var inPit = false
                var here = pointIn(false)
                val times = arrayListOf(departure)
                val points = arrayListOf(here)
                while (departure < durationMs) {
                    inPit = !inPit
                    val there = pointIn(inPit)
                    val travel = ceil(here.distanceTo(there) * 1000 / WALK_SPEED_M_PER_S).toLong()
                    check(leg - travel in MIN_DWELL_MS..MAX_DWELL_MS)
                    times.add(departure + travel)
                    points.add(there)
                    departure += leg
                    times.add(departure)
                    points.add(there)
                    here = there
                }
                val route = Walker(peer, times.toLongArray(), points)
                positions[peer] = route.positionAt(0)
                val first = times.indexOfFirst { it > 0 }
                return Walker(peer, longArrayOf(0L) + times.drop(first).toLongArray(), listOf(positions[peer]) + points.drop(first))
            }

            val walkers = if (staggered) walkerPeers.mapIndexed(::shuttle) else walkerPeers.map { peer ->
                var inPit = random.nextBoolean()
                var here = pointIn(inPit)
                var at = 0L
                val times = arrayListOf(0L)
                val points = arrayListOf(here)
                while (at < durationMs) {
                    at += MIN_DWELL_MS + random.nextLong(MAX_DWELL_MS - MIN_DWELL_MS)
                    times.add(at)
                    points.add(here)
                    inPit = !inPit
                    val there = pointIn(inPit)
                    at += (here.distanceTo(there) / WALK_SPEED_M_PER_S * 1_000).toLong()
                    times.add(at)
                    points.add(there)
                    here = there
                }
                positions[peer] = points.first()
                Walker(peer, times.toLongArray(), points)
            }
            return StandsToPitLayout(positions, near, far, spectators, walkers, standsDepth)
        }
    }
}

/**
 * [PlacedTopology] over positions that change while the run goes on (walkers). Links between two Peers that
 * never move are computed once and cached; links to a moving Peer are computed from its current position.
 */
internal class MovingPlacedTopology(
    private val positions: List<SimPosition>,
    private val moving: Set<Int>,
    seed: Long,
    params: DenseRadioParams = DenseRadioParams(),
) : SimTopology {
    private val placed = PlacedTopology(positions, params, seed)
    private val n = positions.size
    private val cache = IntArray(n * n) { UNSET }

    override fun rssi(from: SimPeer, to: SimPeer): Int? {
        if (from.index in moving || to.index in moving) return placed.rssi(from, to)
        val slot = from.index * n + to.index
        var value = cache[slot]
        if (value == UNSET) {
            value = placed.rssi(from, to) ?: OUT_OF_RANGE
            cache[slot] = value
        }
        return if (value == OUT_OF_RANGE) null else value
    }

    private companion object {
        const val UNSET = Int.MIN_VALUE
        const val OUT_OF_RANGE = Int.MAX_VALUE
    }
}

/** One team's schedule. Both engines consume one shared publish stream in team order. */
internal fun forEachTeamPublish(random: SplittableRandom, durationMs: Long, publish: (Long, Int) -> Unit) {
    var at = VenueScenario.MINUTE + random.nextLong(VenueScenario.MATCH_CADENCE_MS)
    while (at <= durationMs - VenueScenario.DELIVERY_DEADLINE_MS) {
        publish(at, 2_048 + random.nextInt(2_049))
        at += VenueScenario.MATCH_CADENCE_MS
    }
}

/** Common scoring for the two engines. Each team's first near subscriber is the publisher. */
internal fun StandsToPitLayout.deliveryMetrics(
    records: List<Int>,
    bytes: Long,
    relayBytes: List<Double>,
    anchorCounts: List<Double> = emptyList(),
    latenciesFor: (team: Int, peer: Int) -> List<Double>,
): Map<String, Any?> {
    fun group(members: List<List<Int>>): Map<String, Any?> {
        val latencies = ArrayList<Double>()
        var pairs = 0
        members.forEachIndexed { t, subscribers ->
            pairs += subscribers.size * records[t]
            subscribers.forEach { latencies.addAll(latenciesFor(t, it)) }
        }
        return linkedMapOf(
            "subscribers" to members.sumOf { it.size },
            "pairs" to pairs,
            "delivered" to latencies.size,
            "deliveryRatio" to if (pairs == 0) null else latencies.size.toDouble() / pairs,
            "deliveredWithinDeadlineRatio" to if (pairs == 0) null else latencies.count { it <= VenueScenario.DELIVERY_DEADLINE_MS }.toDouble() / pairs,
            "latencyMs" to SimMetrics.percentiles(latencies),
        )
    }
    val stands = group(near.map { it.drop(1) })
    val pit = group(far)
    val delivered = (stands["delivered"] as Int) + (pit["delivered"] as Int)
    return mapOf(
        "teams" to teams,
        "walkers" to walkers.size,
        "spectators" to spectators.size,
        "records" to records.sum(),
        "deliveryDeadlineMs" to VenueScenario.DELIVERY_DEADLINE_MS,
        "near" to stands,
        "far" to pit,
        "bytesPerDeliveredRecord" to if (delivered == 0) null else bytes.toDouble() / delivered,
        "relayBufferPeerBytes" to SimMetrics.percentiles(relayBytes),
        "anchorsPerRelay" to SimMetrics.percentiles(anchorCounts),
    )
}
