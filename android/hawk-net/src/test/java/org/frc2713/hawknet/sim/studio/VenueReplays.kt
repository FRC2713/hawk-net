package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.SimPosition
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.pow

/**
 * The venue behind the website's simulator page: eight teams, and a chosen number of extra phones running
 * HawkNet Relay. Every team has a scout and a teammate in the stands, one device in the pits, and one student who
 * walks between them now and then. The stands and the pits are too far apart for radio.
 *
 * Extra phones are added in a fixed order, so the 20-phone venue is the 10-phone venue plus ten more people.
 */
internal object VenueReplays {
    const val TEAMS = 8
    val RELAYS = listOf(0, 5, 10, 20, 40, 80)
    const val MATCH_MINUTES = 7.0
    val SEEDS = 1L..40L
    private const val MATCHES = 3
    private const val DEADLINE_S = 240
    private const val SECONDS = 290
    private const val SAMPLE_S = 2

    /** Scouts publish within this long after a match ([StudioWorld.endMatch]). */
    private const val LAST_PUBLISH_MS = 43_000L

    fun pitDevice(team: Int) = 200 + team
    fun scout(team: Int) = 100 + team

    private fun matchEnd(match: Int) = StudioWorld.FIRST_MATCH_END_MS + (match * MATCH_MINUTES * 60_000).toLong()

    private fun at(x: Double, y: Double) = SimPosition(x, y)

    fun scene(relays: Int, seed: Long): StudioScene {
        require(relays in 0..200)
        val peers = ArrayList<StudioPeer>()
        val teammates = StudioPath(
            1, "Teammates", listOf(at(30.0, 44.0), at(48.0, 47.0), at(68.0, 45.0), at(84.0, 39.0), at(97.0, 31.0)),
            groupSize = 1, pauseSec = 600, spreadM = 3.0,
        )
        val crowd = StudioPath(
            2, "Stands to pits", listOf(at(30.0, 16.0), at(48.0, 13.0), at(68.0, 15.0), at(84.0, 21.0), at(98.0, 29.0), at(112.0, 30.0)),
            groupSize = 2, pauseSec = 240, spreadM = 3.0,
        )
        val pits = StudioPath(
            3, "Pit visitors", listOf(at(96.0, 12.0), at(110.0, 11.0), at(122.0, 14.0), at(123.0, 30.0), at(121.0, 46.0), at(108.0, 49.0), at(96.0, 46.0), at(95.0, 30.0)),
            loop = true, stops = listOf(0.05, 0.25, 0.5, 0.75), groupSize = 2, speedMps = 1.0, pauseSec = 60,
        )
        val food = StudioPath(
            4, "Concessions", listOf(at(22.0, 52.0), at(42.0, 55.0), at(60.0, 54.0), at(72.0, 53.0)),
            groupSize = 2, pauseSec = 150, spreadM = 2.0,
        )
        for (t in 1..TEAMS) {
            val x = 9.0 + (t - 1) % 2 * 13.0
            val y = 12.0 + (t - 1) / 2 * 11.0
            peers.add(StudioPeer(scout(t), at(x, y), StudioRole.SCOUT, t))
            peers.add(StudioPeer(300 + t, at(x + 1.6, y + 1.8), StudioRole.MEMBER, t))
            peers.add(StudioPeer(pitDevice(t), at(99.0 + (t - 1) % 4 * 7.0, if (t <= 4) 20.0 else 40.0), StudioRole.MEMBER, t))
            peers.add(StudioPeer(400 + t, teammates.points.first(), StudioRole.MEMBER, t, StudioMotion.PATH, 1))
        }
        for (i in 0 until relays) {
            val id = 1000 + i
            val n = i / 3
            when (i % 3) {
                0 -> peers.add(StudioPeer(id, crowd.points.first(), StudioRole.RELAY, null, StudioMotion.PATH, 2))
                // Each seat lands in the emptiest part of the stands, so any crowd is spread out.
                1 -> peers.add(StudioPeer(id, at(6.0 + (0.5 + n * 0.7549) % 1.0 * 28.0, 9.0 + (0.5 + n * 0.5698) % 1.0 * 42.0), StudioRole.RELAY, null))
                else -> peers.add(StudioPeer(id, food.points.first(), StudioRole.RELAY, null, StudioMotion.PATH, if (n % 2 == 0) 3 else 4))
            }
        }
        return StudioScene(
            "Venue", 130.0, 60.0, peers, listOf(teammates, crowd, pits, food),
            listOf(
                StudioArea(1, "Stands", 4.0, 7.0, 32.0, 46.0), StudioArea(2, "Field", 47.0, 22.0, 9.0, 16.5),
                StudioArea(3, "Concessions", 62.0, 48.0, 16.0, 10.0), StudioArea(4, "Pits", 92.0, 7.0, 34.0, 46.0),
            ),
            matchMinutes = MATCH_MINUTES, seed = seed,
        )
    }

    /** Seconds from publishing to the team's pit device for every report in the first [matches] matches, or null if it never got there. */
    fun arrivals(relays: Int, seed: Long, matches: Int = MATCHES): List<Double?> {
        val world = StudioWorld(scene(relays, seed), batch = true)
        val seen = HashMap<Int, Double>()
        while (world.nowMs < matchEnd(matches - 1) + LAST_PUBLISH_MS + DEADLINE_S * 1_000) {
            world.runFor(500)
            for (r in world.records) if (r.no !in seen && world.holding(pitDevice(r.channel), r) != null) seen[r.no] = (world.nowMs - r.atMs) / 1000.0
        }
        return world.records.take(matches * TEAMS).map { seen[it.no] }
    }

    /**
     * One match (0 is the first), from the moment it ends, as the website plays it back. Positions are decimetres sampled every
     * [SAMPLE_S] seconds: `[x, y]` for people who stay put, then a step per sample for people who move. Each hand-off is
     * `[tenths of a second, report, from, to]`, in order, with Peers and reports as list positions.
     */
    fun record(relays: Int, seed: Long, match: Int = 0): JSONObject {
        val scene = scene(relays, seed)
        val world = StudioWorld(scene)
        val index = scene.peers.withIndex().associate { (i, p) -> p.id to i }
        val tracks = scene.peers.map { ArrayList<Int>() }
        val last = Array(scene.peers.size) { 0 to 0 }
        val handOffs = JSONArray()
        val start = matchEnd(match)
        val reports = match * TEAMS until (match + 1) * TEAMS
        world.runFor(start)
        for (t in 0..SECONDS step SAMPLE_S) {
            for ((i, p) in scene.peers.withIndex()) {
                val at = world.positionOf(p.id)
                val x = Math.round(at.xM * 10).toInt()
                val y = Math.round(at.yM * 10).toInt()
                if (t == 0 || p.motion != StudioMotion.STILL) {
                    tracks[i].add(x - last[i].first)
                    tracks[i].add(y - last[i].second)
                }
                last[i] = x to y
            }
            world.runFor(SAMPLE_S * 1_000L)
            val changes = world.frameJson(withLinks = false).optJSONArray("changes") ?: continue
            for (c in 0 until changes.length()) {
                val h = changes.getJSONArray(c)
                if (h.length() < 6) continue // A copy that was dropped, not handed over.
                val report = h.getInt(0) - 1
                if (report !in reports) continue // From an earlier match.
                handOffs.put(JSONArray(listOf((h.getLong(5) - start) / 100, report - reports.first, index.getValue(h.getInt(1)), index.getValue(h.getInt(2)))))
            }
        }
        return JSONObject()
            .put("relays", relays).put("seconds", SECONDS).put("sample", SAMPLE_S)
            .put("peers", JSONArray(scene.peers.map { p ->
                JSONArray(listOf(if (p.id in 200..299) "pit" else if (p.role == StudioRole.SCOUT) "scout" else if (p.role == StudioRole.RELAY) "relay" else "team", p.channel ?: 0))
            }))
            .put("tracks", JSONArray(tracks.map { JSONArray(it) }))
            .put("reports", JSONArray(world.records.slice(reports).map { JSONArray(listOf(it.channel, (it.atMs - start) / 100, index.getValue(it.publisherId))) }))
            .put("handOffs", handOffs)
    }

    /** Runs every venue size over [SEEDS], then records the match closest to the average at every size. */
    @JvmStatic
    fun main(args: Array<String>) {
        val out = File(args.firstOrNull { it.startsWith("-Pout=") }?.removePrefix("-Pout=") ?: "../../site/src/data/simulator")
        out.mkdirs()
        val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
        val jobs = RELAYS.map { n -> SEEDS.map { s -> pool.submit(Callable { arrivals(n, s) }) } }
        val runs = jobs.map { row -> row.map { it.get() } }
        pool.shutdown()
        fun share(times: List<Double?>, seconds: Int) = times.count { it != null && it <= seconds }.toDouble() / times.size
        val sweep = JSONArray()
        for ((i, n) in RELAYS.withIndex()) {
            val all = runs[i].flatten()
            sweep.put(JSONObject().put("relays", n).put("reports", all.size)
                .put("within2", Math.round(share(all, 120) * 1000) / 10.0).put("within4", Math.round(share(all, DEADLINE_S) * 1000) / 10.0))
        }
        val averages = runs.map { it.flatten() }
        val (typical, match) = SEEDS.flatMap { seed -> (0 until MATCHES).map { seed to it } }.minByOrNull { (seed, match) ->
            RELAYS.indices.sumOf { i ->
                val mine = runs[i][(seed - SEEDS.first).toInt()].drop(match * TEAMS).take(TEAMS)
                // Squared, so one crowd size that is far off counts for more than several that are a little off.
                listOf(120, DEADLINE_S).sumOf { (share(mine, it) - share(averages[i], it)).pow(2) }
            }
        }!!
        val scene = scene(0, typical)
        val summary = JSONObject().put("teams", TEAMS).put("runs", SEEDS.count()).put("seed", typical).put("match", match + 1)
            .put("width", scene.width).put("height", scene.height).put("sweep", sweep)
            .put("areas", JSONArray(scene.areas.map { JSONObject().put("name", it.name).put("x", it.x).put("y", it.y).put("w", it.w).put("h", it.h) }))
        File(out, "summary.json").writeText(summary.toString(2) + "\n")
        for (n in RELAYS) File(out, "relays-$n.json").writeText(record(n, typical, match).toString() + "\n")
        println(summary.toString(2))
    }
}
