package org.frc2713.hawknet.sim

import java.util.BitSet

/**
 * Optimistic time-ordered reachability for the stands-to-pit workload. At every
 * position update, flood each connected component instantly and retain all copies
 * across updates. No scan loss, connection limits, airtime, hop limits or eviction.
 */
internal object WalkerCoverage {
    data class Result(val pairs: Int, val reached: Int, val onTime: Int, val worstMs: Long?)

    private class Components(private val parent: IntArray) {
        fun root(i: Int): Int {
            if (parent[i] != i) parent[i] = root(parent[i])
            return parent[i]
        }

        fun link(i: Int, j: Int) {
            parent[root(i)] = root(j)
        }
    }

    fun measure(seed: Long, staggered: Boolean, stride: Int = 1): Result {
        val duration = VenueScenario.STANDS_TO_PIT.defaultDurationMs
        val layout = StandsToPitLayout.seeded(300, duration, seed, staggered)
        require(stride > 0 && layout.walkers.size % stride == 0)
        val active = layout.walkers.filterIndexed { i, _ -> i % stride == 0 }.map { it.peer }
        val topology = PlacedTopology(layout.positions, seed = seed)
        val n = layout.peerCount
        val fixed = 0 until layout.walkers.first().peer
        val baseline = IntArray(n) { it }
        val stationary = Components(baseline)
        for (i in fixed) for (j in 0 until i) {
            if (topology.rssi(i, j) != null) stationary.link(i, j)
        }

        val random = SimSeeds(seed).splittable("${SimSeeds.WORKLOAD}/publish")
        data class Publish(val team: Int, val at: Long)
        val records = buildList {
            repeat(layout.teams) { team ->
                forEachTeamPublish(random, duration) { at, _ -> add(Publish(team, at)) }
            }
        }.sortedBy { it.at }
        val held = Array(n) { BitSet(records.size) }
        val pending = records.map { layout.far[it.team].toMutableSet() }
        val pairs = pending.sumOf { it.size }
        var reached = 0
        var onTime = 0
        var worst: Long? = null
        var next = 0
        val step = VenueScenario.WALK_STEP_MS
        for (now in 0L until duration step step) {
            if (reached == pairs) break
            layout.moveWalkers(now)
            val links = Components(baseline.copyOf())
            for (i in active) {
                for (j in fixed) if (topology.rssi(i, j) != null) links.link(i, j)
                for (j in active) if (j < i && topology.rssi(i, j) != null) links.link(i, j)
            }
            // Positions are constant until the next tick, including at publication.
            while (next < records.size && records[next].at < now + step) {
                held[layout.near[records[next].team].first()].set(next++)
            }
            for (i in held.indices) held[links.root(i)].or(held[i])
            for (i in held.indices) held[i].or(held[links.root(i)])
            for (id in 0 until next) {
                pending[id].removeAll { peer ->
                    if (!held[peer][id]) return@removeAll false
                    val latency = (now - records[id].at).coerceAtLeast(0)
                    reached++
                    if (latency <= VenueScenario.DELIVERY_DEADLINE_MS) onTime++
                    worst = maxOf(worst ?: 0L, latency)
                    true
                }
            }
        }
        return Result(pairs, reached, onTime, worst)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        println("schedule,walkers,seed,pairs,reached,onTime,worstReachedMs")
        for (stride in listOf(1, 2)) for (staggered in listOf(false, true)) for (seed in 1L..20L) {
            val result = measure(seed, staggered, stride)
            val name = if (staggered) "staggered" else "random"
            println("$name,${6 / stride},$seed,${result.pairs},${result.reached},${result.onTime},${result.worstMs}")
        }
    }
}
