package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.SimPosition
import org.frc2713.hawknet.sim.SimSeeds
import java.util.SplittableRandom
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where everyone is, moment to moment. People follow a path in groups: a group keeps to the right, waits for
 * stragglers, gathers in a loose cluster wherever it stops, then sets off again. People who mill about wander
 * near their own spot. Nobody follows a line exactly. Motion draws only from this crowd's own seed streams, so
 * it never shifts the Mesh's randomness.
 */
internal class StudioCrowd(private val seeds: SimSeeds) {
    class Body(val id: Int, var x: Double, var y: Double, val random: SplittableRandom) {
        var peer: StudioPeer? = null
        var group: Group? = null

        // Where this person walks relative to the group's centre, re-rolled every few seconds.
        var along = 0.0
        var side = 0.0
        var rerollAt = 0L

        // Where this person stands while the group is stopped, relative to the stop.
        var standX = 0.0
        var standY = 0.0

        var targetX = x
        var targetY = y
        var restUntil = 0L
        val position get() = SimPosition(x, y)
    }

    class Group(val random: SplittableRandom) {
        var members: List<Body> = emptyList()
        var s = 0.0
        var dir = 1
        var stopped = false
        var leaveAt = 0L
        var waitingSince = 0L
        val pace = 0.88 + random.nextDouble() * 0.24
    }

    private class Route(var path: StudioPath, var line: PathLine) {
        val groups = ArrayList<Group>()

        /** Distances along the line where groups pause. */
        fun stops(): List<Double> {
            val ends = when {
                !path.loop -> listOf(0.0, line.length)
                path.departure == StudioDeparture.MATCH -> listOf(0.0)
                else -> emptyList()
            }
            return (ends + path.stops.map { it * line.length }).distinct().sorted()
        }

        fun isTerminus(s: Double) = s < EPS || (!path.loop && s > line.length - EPS)
    }

    private val bodies = LinkedHashMap<Int, Body>()
    private val routes = LinkedHashMap<Int, Route>()

    fun position(id: Int): SimPosition = bodies.getValue(id).position

    fun line(pathId: Int): PathLine = routes.getValue(pathId).line

    fun teleport(id: Int, to: SimPosition) {
        val b = bodies.getValue(id)
        b.x = to.xM
        b.y = to.yM
        b.targetX = to.xM
        b.targetY = to.yM
    }

    /** Brings people, paths and groups in line with [scene], keeping everyone who still exists where they are. */
    fun sync(scene: StudioScene, nowMs: Long) {
        bodies.keys.retainAll(scene.peers.mapTo(HashSet()) { it.id })
        routes.keys.retainAll(scene.paths.mapTo(HashSet()) { it.id })
        for (path in scene.paths) {
            val old = routes[path.id]
            if (old == null) {
                routes[path.id] = Route(path, PathLine(path.points, path.loop))
            } else if (old.path != path) {
                val before = old.line.length
                if (old.path.points != path.points || old.path.loop != path.loop) old.line = PathLine(path.points, path.loop)
                old.groups.forEach { it.s = it.s / before * old.line.length }
                // Groups held for the next match must not stay held once the path stops waiting for matches.
                if (path.departure == StudioDeparture.ANYTIME) {
                    old.groups.forEach { if (it.leaveAt == HELD) it.leaveAt = nowMs + trickleOut(it) }
                }
                old.path = path
            }
        }
        val fresh = HashSet<Body>()
        for (p in scene.peers) {
            val b = bodies.getOrPut(p.id) {
                Body(p.id, p.home.xM, p.home.yM, seeds.splittable("studio/person/${p.id}")).also { fresh.add(it) }
            }
            if (b.peer?.home != p.home) {
                b.targetX = p.home.xM
                b.targetY = p.home.yM
            }
            b.peer = p
            b.group = null
        }
        for ((id, route) in routes) {
            val parties = scene.peers.filter { it.pathId == id }.map { bodies.getValue(it.id) }.chunked(route.path.groupSize)
            while (route.groups.size > parties.size) route.groups.removeAt(route.groups.lastIndex)
            parties.forEachIndexed { i, members ->
                val group = route.groups.getOrNull(i) ?: Group(seeds.splittable("studio/group/$id/$i")).also {
                    route.groups.add(it)
                    place(it, route, nowMs)
                }
                group.members = members
                members.forEach { it.group = group }
                members.filter { it in fresh }.forEach { b ->
                    roll(b, route.path)
                    standSpot(b, group, route)
                    target(b, group, route)
                    b.x = b.targetX
                    b.y = b.targetY
                }
            }
        }
    }

    /** A new group starts partway along, except that groups who move with matches start out waiting. */
    private fun place(g: Group, route: Route, nowMs: Long) {
        val stops = route.stops()
        if (route.path.departure == StudioDeparture.MATCH) {
            stop(g, route, nowMs)
        } else if (stops.isNotEmpty() && g.random.nextDouble() < 0.5) {
            g.s = stops[g.random.nextInt(stops.size)]
            stop(g, route, nowMs)
            g.leaveAt = nowMs + (g.random.nextDouble() * route.path.pauseSec * 1_000).toLong()
        } else {
            g.s = g.random.nextDouble() * route.line.length
            g.dir = if (route.path.loop || g.random.nextBoolean()) 1 else -1
        }
    }

    private fun stop(g: Group, route: Route, nowMs: Long) {
        g.stopped = true
        g.waitingSince = nowMs
        val terminus = route.isTerminus(g.s)
        if (terminus && !route.path.loop) g.dir = if (g.s < EPS) 1 else -1
        g.leaveAt = if (terminus && route.path.departure == StudioDeparture.MATCH) {
            HELD
        } else {
            nowMs + ((0.5 + g.random.nextDouble()) * route.path.pauseSec * 1_000).toLong()
        }
        g.members.forEach { standSpot(it, g, route) }
    }

    /** The match is over: groups waiting for it leave over the next minute or so. */
    fun onMatchEnd(nowMs: Long) {
        for (route in routes.values) {
            if (route.path.departure != StudioDeparture.MATCH) continue
            val limit = route.path.groupsPerMatch.takeIf { it > 0 } ?: Int.MAX_VALUE
            route.groups.filter { it.stopped && it.leaveAt == HELD }
                .groupBy { it.s < EPS }
                .values.forEach { waiting ->
                    waiting.sortedBy { it.waitingSince }.take(limit).forEach { it.leaveAt = nowMs + trickleOut(it) }
                }
        }
    }

    /** Everyone paused on [pathId] sets off now. */
    fun sendNow(pathId: Int, nowMs: Long) {
        routes.getValue(pathId).groups.filter { it.stopped }.forEach { it.leaveAt = nowMs + trickleOut(it) / 3 }
    }

    private fun trickleOut(g: Group) = (g.random.nextDouble() * 45_000).toLong()

    fun step(nowMs: Long, dtMs: Long) {
        val dt = dtMs / 1_000.0
        for (route in routes.values) route.groups.forEach { advance(it, route, nowMs, dt) }
        val movers = ArrayList<Body>()
        for (b in bodies.values) {
            val peer = b.peer ?: continue
            when (peer.motion) {
                StudioMotion.STILL -> if (abs(b.x - b.targetX) + abs(b.y - b.targetY) > EPS) walk(b, 1.3, dt)
                StudioMotion.MILL -> {
                    mill(b, peer.home, nowMs)
                    walk(b, 0.8, dt)
                }
                StudioMotion.PATH -> {
                    val group = b.group ?: continue
                    val route = routes.getValue(peer.pathId!!)
                    if (nowMs >= b.rerollAt) {
                        roll(b, route.path)
                        b.rerollAt = nowMs + 4_000 + b.random.nextLong(8_000)
                    }
                    target(b, group, route)
                    // Stragglers may hurry; people settling at a stop stroll.
                    walk(b, if (group.stopped) maxOf(1.0, route.path.speedMps) else route.path.speedMps * 1.6, dt)
                    movers.add(b)
                }
            }
        }
        separate(movers)
    }

    private fun advance(g: Group, route: Route, nowMs: Long, dt: Double) {
        if (g.stopped) {
            if (nowMs < g.leaveAt) return
            g.stopped = false
        }
        val lag = if (g.members.isEmpty()) 0.0 else g.members.sumOf { hypot(it.x - it.targetX, it.y - it.targetY) } / g.members.size
        val stride = route.path.speedMps * g.pace * dt * if (lag > MAX_LAG_M) 0.2 else 1.0
        if (route.path.loop) g.dir = 1
        val len = route.line.length
        val ahead = route.stops().mapNotNull { at ->
            var d = (at - g.s) * g.dir
            if (route.path.loop && d <= EPS) d += len
            if (d > EPS) at to d else null
        }.minByOrNull { it.second }
        if (ahead != null && stride >= ahead.second) {
            g.s = ahead.first
            stop(g, route, nowMs)
        } else {
            g.s += stride * g.dir
            if (route.path.loop) g.s %= len
        }
    }

    private fun roll(b: Body, path: StudioPath) {
        b.along = (b.random.nextDouble() - 0.5) * 1.6
        b.side = (b.random.nextDouble() - 0.5) * path.spreadM
    }

    /** Groups at a stop spread over a patch that grows with how many people use the path; each group stays together. */
    private fun standSpot(b: Body, g: Group, route: Route) {
        val people = route.groups.sumOf { it.members.size }.coerceAtLeast(1)
        val patch = 0.5 * route.path.spreadM + 0.4 * sqrt(people.toDouble())
        // One draw per stop for the whole group, so its members agree on where to stand.
        val shared = SplittableRandom(g.waitingSince * 31 + (g.pace * 1e9).toLong())
        val a = shared.nextDouble() * 2 * PI
        val r = patch * sqrt(shared.nextDouble())
        val a2 = b.random.nextDouble() * 2 * PI
        val r2 = 0.35 + 0.25 * sqrt(g.members.size.toDouble()) * b.random.nextDouble()
        b.standX = cos(a) * r + cos(a2) * r2
        b.standY = sin(a) * r + sin(a2) * r2
    }

    private fun target(b: Body, g: Group, route: Route) {
        if (g.stopped) {
            val at = route.line.offset(g.s, 0.0)
            b.targetX = at.xM + b.standX
            b.targetY = at.yM + b.standY
        } else {
            val lane = if (route.path.loop) 0.0 else route.path.spreadM * 0.4
            val at = route.line.offset(g.s + b.along * g.dir, g.dir * (lane + b.side))
            b.targetX = at.xM
            b.targetY = at.yM
        }
    }

    private fun mill(b: Body, home: SimPosition, nowMs: Long) {
        if (nowMs < b.restUntil || hypot(b.x - b.targetX, b.y - b.targetY) > 0.1) return
        val a = b.random.nextDouble() * 2 * PI
        val r = MILL_RADIUS_M * sqrt(b.random.nextDouble())
        b.targetX = home.xM + cos(a) * r
        b.targetY = home.yM + sin(a) * r
        b.restUntil = nowMs + 8_000 + b.random.nextLong(40_000)
    }

    private fun walk(b: Body, speed: Double, dt: Double) {
        val dx = b.targetX - b.x
        val dy = b.targetY - b.y
        val d = hypot(dx, dy)
        if (d < 1e-6) return
        val f = minOf(1.0, speed * dt / d)
        b.x += dx * f
        b.y += dy * f
    }

    /** People do not walk through each other. */
    private fun separate(movers: List<Body>) {
        // Large crowds use a local collision pass. Each pair is considered once per step.
        if (movers.size > 600) {
            val cells = HashMap<Int, MutableList<Body>>()
            for (b in movers) {
                val x = kotlin.math.floor(b.x / PERSONAL_M).toInt()
                val y = kotlin.math.floor(b.y / PERSONAL_M).toInt()
                for (u in x - 1..x + 1) for (v in y - 1..y + 1) {
                    for (a in cells[u * 4096 + v] ?: continue) separatePair(a, b)
                }
                cells.getOrPut(x * 4096 + y) { ArrayList() }.add(b)
            }
            return
        }
        for (i in movers.indices) {
            val a = movers[i]
            for (j in i + 1 until movers.size) {
                val b = movers[j]
                separatePair(a, b)
            }
        }
    }

    private fun separatePair(a: Body, b: Body) {
        val dx = b.x - a.x
        if (abs(dx) > PERSONAL_M) return
        val dy = b.y - a.y
        if (abs(dy) > PERSONAL_M) return
        val d = hypot(dx, dy)
        if (d >= PERSONAL_M || d < 1e-6) return
        val push = (PERSONAL_M - d) * 0.15 / d
        a.x -= dx * push
        a.y -= dy * push
        b.x += dx * push
        b.y += dy * push
    }

    private companion object {
        const val EPS = 1e-3
        const val HELD = Long.MAX_VALUE
        const val MAX_LAG_M = 3.0
        const val PERSONAL_M = 0.5
        const val MILL_RADIUS_M = 2.0
    }
}
