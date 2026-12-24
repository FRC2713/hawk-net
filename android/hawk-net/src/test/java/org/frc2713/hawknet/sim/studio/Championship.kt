package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.SimPosition
import org.json.JSONObject
import java.io.File
import java.util.SplittableRandom
import kotlin.math.ceil
import kotlin.math.sqrt

/** One Mesh across all fields. Every team scouts its assigned field on the same match clock. */
internal fun championship(options: JSONObject): StudioScene {
    val teams = options.optInt("teams", 500)
    val scouts = options.optInt("scouts", 6)
    val members = options.optInt("members", 8)
    val walkers = options.optInt("walkers", 2500)
    val backbones = options.optInt("backbones", 500)
    val fields = options.optInt("fields", 8)
    val seed = options.optLong("seed", 1)
    require(teams in 1..StudioScene.MAX_CHANNELS && fields in 1..10) { "Choose 1–1000 teams and 1–10 fields" }
    require(scouts > 0 && minOf(members, walkers, backbones) >= 0) { "Each team needs a scout and counts must be nonnegative" }
    val count = teams * (scouts.toLong() + members) + walkers + backbones
    require(count <= StudioScene.MAX_PEERS) { "$count Peers exceeds the 10,000 Peer limit" }
    val random = SplittableRandom(seed)
    val peers = ArrayList<StudioPeer>()
    val areas = ArrayList<StudioArea>()
    val paths = ArrayList<StudioPath>()
    val columns = ceil(sqrt(fields * 1.5)).toInt().coerceAtMost(fields)
    val rows = (fields + columns - 1) / columns
    val w = 500.0 / columns
    val h = 500.0 / rows
    repeat(fields) { f ->
        val x = f % columns * w
        val y = f / columns * h
        fun point(u: Double, v: Double) = SimPosition(x + u * w, y + v * h)
        fun area(name: String, top: Double, height: Double) {
            areas.add(StudioArea(areas.size + 1, "$name ${f + 1}", x + w * .03, y + h * top, .94 * w, height * h))
        }
        area("Field", .02, .10)
        area("Stands", .14, .32)
        area("Pits", .64, .34)
        repeat(4) { lane ->
            val u = (lane + .5) / 4
            val id = paths.size + 1
            paths.add(StudioPath(id, "Aisle $id", listOf(point(u, .18), point(u, .55), point(u, .94)), pauseSec = 10, spreadM = 5.0))
        }
        val teamCount = (teams + fields - 1 - f) / fields
        val across = ceil(sqrt(teamCount * w / (.32 * h))).toInt().coerceIn(1, maxOf(1, teamCount))
        repeat(teamCount) { i ->
            val channel = f + 1 + fields * i
            repeat(scouts + members) { j ->
                val scout = j < scouts
                val u = (i % across + random.nextDouble(.15, .85)) / across
                val v = (i / across + random.nextDouble(.15, .85)) / ((teamCount + across - 1) / across)
                val at = point(.03 + .94 * u, (if (scout) .14 else .64) + .32 * v)
                peers.add(StudioPeer(peers.size + 1, at, if (scout) StudioRole.SCOUT else StudioRole.MEMBER, channel))
            }
        }
    }
    repeat(walkers) {
        val path = paths[it % paths.size]
        peers.add(StudioPeer(peers.size + 1, path.points.first(), StudioRole.RELAY, null, StudioMotion.PATH, path.id))
    }
    repeat(backbones) {
        val at = SimPosition(random.nextDouble(500.0), random.nextDouble(500.0))
        peers.add(StudioPeer(peers.size + 1, at, StudioRole.BACKBONE, null))
    }
    return StudioScene("Championship · $teams teams", 500.0, 500.0, peers, paths, areas, seed = seed)
}

internal object StudioBatch {
    @JvmStatic fun main(args: Array<String>) {
        val options = JSONObject()
        for (key in listOf("teams", "scouts", "members", "walkers", "backbones", "fields", "seed")) {
            System.getProperty(key)?.let { options.put(key, if (key == "seed") it.toLong() else it.toInt()) }
        }
        val layout = System.getProperty("layout")?.let { path ->
            val data = JSONObject(File(path).readText())
            StudioScene.fromJson(data.optJSONObject("layout") ?: data)
        } ?: championship(options)
        val scene = layout.copy(seed = options.optLong("seed", layout.seed), routing = System.getProperty("routing") ?: layout.routing)
        val seconds = System.getProperty("seconds")?.toInt() ?: 120
        require(seconds > 0)
        val start = System.nanoTime()
        val world = StudioWorld(scene, batch = true)
        val ready = System.nanoTime()
        println("Loaded ${scene.peers.size} Peers in ${(ready - start) / 1e9}s")
        repeat(seconds) {
            world.runFor(1000)
            world.clearPending()
            if (it % 10 == 9 || it == seconds - 1) {
                val elapsed = (System.nanoTime() - ready) / 1e9
                println("${it + 1}s simulated in ${elapsed}s, ${(it + 1) / elapsed}x, ${world.records.size} Records")
            }
        }

        val report = world.report().put("scene", scene.name).put("peers", scene.peers.size)
            .put("seed", scene.seed).put("routing", scene.routing).put("radio", scene.radio.cliName)
            .put("elapsedSeconds", (System.nanoTime() - ready) / 1e9)
        val output = System.getProperty("output")
        if (output == null) println(report) else {
            File(output).writeText(report.put("layout", scene.toJson()).toString())
            println("Saved report and replay layout to $output")
        }
    }
}
