package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.sim.SimPosition
import org.frc2713.hawknet.sim.SimRunner
import org.frc2713.hawknet.sim.fast.FastRadioChoice
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Turns page commands into [StudioWorld] edits and plays the world at a chosen speed. Everything here runs on
 * [StudioServer]'s simulation thread.
 */
internal class StudioSession {
    var world = StudioWorld(StudioScenes["event"])
        private set
    var speed = 5.0
        private set
    var paused = false
        private set

    /** Virtual milliseconds per wall millisecond actually reached, which trails [speed] when the scene is heavy. */
    var actualSpeed = 0.0
        private set
    private var stopAtMs: Long? = null
    private var debtMs = 0.0
    private val undo = ArrayDeque<StudioScene>()
    private var lastEdit = ""
    private var lastEditAt = 0L

    enum class Changed { NOTHING, SCENE, RUN, VIEW }

    class Reply(val changed: Changed, val body: JSONObject = JSONObject())

    fun play(wallMs: Double, budgetNanos: Long = 40_000_000L) {
        if (paused) {
            actualSpeed = 0.0
            debtMs = 0.0
            return
        }
        debtMs += wallMs.coerceAtMost(250.0) * speed
        val stopAt = System.nanoTime() + budgetNanos
        var ran = 0L
        while (debtMs >= StudioWorld.STEP_MS && System.nanoTime() < stopAt) {
            world.step()
            debtMs -= StudioWorld.STEP_MS
            ran += StudioWorld.STEP_MS
            if (world.nowMs >= (stopAtMs ?: Long.MAX_VALUE)) {
                paused = true
                stopAtMs = null
                break
            }
        }
        // A scene too heavy for the asked speed runs slower; it does not store up time to race through later.
        debtMs = debtMs.coerceAtMost(StudioWorld.STEP_MS.toDouble())
        if (wallMs > 0) actualSpeed += (ran / wallMs - actualSpeed) * 0.08
    }

    fun statusJson(into: JSONObject): JSONObject =
        into.put("paused", paused).put("speed", speed).put("actual", Math.round(actualSpeed * 10) / 10.0)
            .put("canUndo", undo.isNotEmpty()).put("stopAt", stopAtMs ?: 0L)

    fun snapshot(): JSONObject = statusJson(world.snapshotJson())
        .put("venues", JSONArray(StudioScenes.titles.map { (k, v) -> JSONObject().put("key", k).put("title", v) }))
        .put("routingFlags", JSONArray(RoutingOptions.FLAGS.keys))
        .put("maxPeers", StudioScene.MAX_PEERS).put("maxChannels", StudioScene.MAX_CHANNELS)

    fun handle(c: JSONObject): Reply {
        val before = world.scene
        val reply = run(c)
        when (reply.changed) {
            Changed.NOTHING, Changed.VIEW -> Unit
            // Undo steps back through edits to one venue, not across a restart.
            Changed.RUN -> undo.clear()
            Changed.SCENE -> if (c.getString("type") != "undo") {
                // One drag sends many small edits; undo them together.
                val edit = "${c.getString("type")} ${c.opt("id")} ${c.keys().asSequence().sorted().toList()}"
                val at = System.currentTimeMillis()
                if (edit != lastEdit || at - lastEditAt > 700) undo.addLast(before)
                if (undo.size > 60) undo.removeFirst()
                lastEdit = edit
                lastEditAt = at
            }
        }
        return reply
    }

    private fun run(c: JSONObject): Reply {
        val s = world.scene
        fun edit(next: StudioScene, body: JSONObject = JSONObject()): Reply {
            world.update(next)
            return Reply(Changed.SCENE, body)
        }
        fun restart(next: StudioScene): Reply {
            world = StudioWorld(next)
            stopAtMs = null
            actualSpeed = 0.0
            debtMs = 0.0
            return Reply(Changed.RUN)
        }
        fun ids(key: String = "ids"): Set<Int> = c.getJSONArray(key).let { a -> List(a.length()) { a.getInt(it) } }.toSet()
        fun path(): StudioPath = c.getInt("id").let { id -> requireNotNull(s.paths.firstOrNull { it.id == id }) { "No such path" } }
        // People leaving a path stay where they are standing.
        fun offPath(p: StudioPeer) = p.copy(motion = StudioMotion.STILL, pathId = null, home = world.positionOf(p.id))

        return when (val type = c.getString("type")) {
            "play" -> Reply(Changed.NOTHING).also {
                if (c.has("paused")) stopAtMs = null
                paused = c.optBoolean("paused", paused)
                speed = StudioScene.number(c, "speed", speed).coerceIn(0.5, 120.0)
            }
            "championship" -> restart(championship(c)).also { paused = true }
            "focus" -> {
                val channel = c.getInt("channel")
                require(s.peers.any { it.channel == channel }) { "No subscribers on that Channel" }
                world.focus = channel
                Reply(Changed.VIEW)
            }
            "report" -> Reply(Changed.NOTHING, world.report().put("layout", s.toJson()))
            "replay" -> {
                val seconds = c.getLong("seconds")
                require(seconds in 0..86400) { "Choose a time within 24 hours" }
                val focus = world.focus
                restart(s).also {
                    world.focus = focus
                    paused = seconds == 0L
                    if (!paused) stopAtMs = seconds * 1000
                }
            }
            "restart" -> restart(s)
            "venue" -> restart(StudioScenes[c.getString("key")])
            "load" -> restart(
                try {
                    StudioScene.fromJson(c.getJSONObject("scene"))
                } catch (e: org.json.JSONException) {
                    throw IllegalArgumentException("That file is not a saved layout (${e.message})", e)
                },
            ).also { if (c.optBoolean("pause")) paused = true }
            "settings" -> {
                val next = s.copy(
                    matchMinutes = StudioScene.number(c, "matchMinutes", s.matchMinutes),
                    seed = c.optLong("seed", s.seed),
                    radio = FastRadioChoice.named(c.optString("radio", s.radio.cliName)),
                    routing = c.optString("routing", s.routing),
                )
                if (next.copy(matchMinutes = s.matchMinutes) == s) edit(next) else restart(next)
            }
            "undo" -> {
                lastEdit = ""
                edit(requireNotNull(undo.removeLastOrNull()) { "Nothing to undo" })
            }
            "endMatch" -> Reply(Changed.NOTHING).also { world.endMatch() }
            "publish" -> {
                val record = world.publish(c.getInt("id"))
                val switch = world.large && record.channel != world.focus
                if (switch) world.focus = record.channel
                Reply(if (switch) Changed.VIEW else Changed.NOTHING, JSONObject().put("no", record.no))
            }
            "addPeers" -> {
                val first = world.nextId(s.peers.map { it.id })
                val points = StudioScene.pointsFromJson(c.getJSONArray("points"))
                val role = StudioRole.valueOf(c.getString("role"))
                val added = points.mapIndexed { i, p ->
                    // One scout per group is enough; the rest are teammates.
                    val r = if (role == StudioRole.SCOUT && i > 0) StudioRole.MEMBER else role
                    StudioPeer(first + i, s.clamp(p), r, if (r.subscribed) c.getInt("channel") else null, StudioMotion.valueOf(c.optString("motion", "STILL")))
                }
                edit(s.copy(peers = s.peers + added), JSONObject().put("ids", JSONArray(added.map { it.id })))
            }
            "updatePeers" -> {
                val chosen = ids()
                edit(s.copy(peers = s.peers.map { old ->
                    if (old.id !in chosen) return@map old
                    var p = old
                    if (c.has("role")) {
                        val role = StudioRole.valueOf(c.getString("role"))
                        p = p.copy(role = role, channel = if (role.subscribed) p.channel ?: c.optInt("channel", 1) else null)
                    }
                    if (c.has("channel") && p.role.subscribed) p = p.copy(channel = c.getInt("channel"))
                    if (c.has("motion")) {
                        val motion = StudioMotion.valueOf(c.getString("motion"))
                        if (motion == StudioMotion.PATH) {
                            p = p.copy(motion = motion, pathId = c.getInt("pathId"))
                        } else {
                            p = (if (p.pathId != null) offPath(p) else p).copy(motion = motion)
                        }
                    }
                    p
                }))
            }
            "movePeers" -> {
                val a = c.getJSONArray("moves")
                val moves = List(a.length()) { a.getJSONArray(it) }.associate { it.getInt(0) to SimPosition(it.getDouble(1), it.getDouble(2)) }
                require(moves.values.all { it.xM.isFinite() && it.yM.isFinite() }) { "Position is not a number" }
                world.movePeers(moves)
                Reply(Changed.SCENE)
            }
            "deletePeers" -> ids().let { gone -> edit(s.copy(peers = s.peers.filter { it.id !in gone })) }
            "addPath" -> {
                val id = world.nextId(s.paths.map { it.id })
                val raw = StudioScene.pointsFromJson(c.getJSONArray("points"))
                require(raw.size in 2..20_000) { "Draw a longer path" }
                var points = PathLine.simplify(raw.map(s::clamp))
                val length = points.zipWithNext { a, b -> a.distanceTo(b) }.sum()
                require(length >= 3) { "Draw a longer path" }
                // A stroke that comes back to where it started is a loop.
                val loop = points.size > 3 && length > 15 && points.first().distanceTo(points.last()) < 4
                if (loop) points = points.dropLast(1)
                val people = c.optInt("people", 0)
                val made = StudioPath(id, "Path $id", points, loop)
                edit(withPeople(s.copy(paths = s.paths + made), made, people), JSONObject().put("id", id))
            }
            "updatePath" -> {
                val old = path()
                val merged = s.toJson().getJSONArray("paths").let { a -> List(a.length()) { a.getJSONObject(it) } }.first { it.getInt("id") == old.id }
                for (key in listOf("name", "points", "loop", "stops", "groupSize", "speedMps", "pauseSec", "spreadM", "departure", "groupsPerMatch")) {
                    if (c.has(key)) merged.put(key, c.get(key))
                }
                val new = StudioScene.pathFromJson(merged, old.id, s)
                edit(s.copy(paths = s.paths.map { if (it.id == old.id) new else it }))
            }
            "pathPeople" -> edit(withPeople(s, path(), c.getInt("count")))
            "sendNow" -> Reply(Changed.NOTHING).also { world.sendNow(path().id) }
            "deletePath" -> {
                val gone = path().id
                edit(s.copy(paths = s.paths.filter { it.id != gone }, peers = s.peers.map { if (it.pathId == gone) offPath(it) else it }))
            }
            "addArea" -> {
                val id = world.nextId(s.areas.map { it.id })
                edit(s.copy(areas = s.areas + StudioScene.areaFromJson(c, id, s)), JSONObject().put("id", id))
            }
            "updateArea" -> {
                val id = c.getInt("id")
                require(s.areas.any { it.id == id }) { "No such area" }
                edit(s.copy(areas = s.areas.map { if (it.id == id) StudioScene.areaFromJson(c, id, s) else it }))
            }
            "deleteArea" -> c.getInt("id").let { id -> edit(s.copy(areas = s.areas.filter { it.id != id })) }
            else -> throw IllegalArgumentException("Unknown command '$type'")
        }
    }

    /** Adds Relay Peers to [path], or takes the most recently added people off the floor, until it has [count]. */
    private fun withPeople(s: StudioScene, path: StudioPath, count: Int): StudioScene {
        require(count in 0..StudioScene.MAX_PEERS) { "A path takes 0 to 10,000 people" }
        val on = s.peers.filter { it.pathId == path.id }
        if (count <= on.size) {
            val gone = on.drop(count).map { it.id }.toSet()
            return s.copy(peers = s.peers.filter { it.id !in gone })
        }
        val first = world.nextId(s.peers.map { it.id })
        return s.copy(peers = s.peers + List(count - on.size) {
            StudioPeer(first + it, path.points.first(), StudioRole.RELAY, null, StudioMotion.PATH, path.id)
        })
    }
}

/**
 * The `simStudio` web server: static files, `GET /events` (server-sent events) and `POST /command`. It binds to
 * loopback only and is built on [ServerSocket] because Android's unit-test classpath has no HTTP server.
 */
internal class StudioServer(port: Int) : AutoCloseable {
    private val socket = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort
    private val session = StudioSession()
    private val simThread = Executors.newSingleThreadScheduledExecutor { Thread(it, "studio-sim") }
    private val connections = Executors.newCachedThreadPool { Thread(it, "studio-http").apply { isDaemon = true } }
    private val viewers = CopyOnWriteArrayList<Viewer>()
    private var lastTick = System.nanoTime()
    private var lastLinks = 0L
    private var lastFrame = 0L

    /** One open page. A page that stops reading is dropped; its EventSource reconnects and gets a new snapshot. */
    private inner class Viewer(private val connection: Socket) {
        private val outbox = ArrayBlockingQueue<String>(400)

        fun send(event: String, data: JSONObject) {
            if (!outbox.offer("event: $event\ndata: $data\n\n")) close()
        }

        fun close() {
            viewers.remove(this)
            runCatching { connection.close() }
        }

        fun pump() {
            val out = connection.getOutputStream()
            try {
                while (!connection.isClosed) {
                    out.write((outbox.poll(5, TimeUnit.SECONDS) ?: ": still here\n\n").toByteArray())
                    if (outbox.isEmpty()) out.flush()
                }
            } finally {
                close()
            }
        }
    }

    fun start() {
        simThread.scheduleWithFixedDelay({ runCatching(::tick).onFailure { it.printStackTrace() } }, 0, TICK_MS, TimeUnit.MILLISECONDS)
        thread(name = "studio-accept") {
            while (!socket.isClosed) {
                val connection = runCatching { socket.accept() }.getOrNull() ?: continue
                connections.execute { runCatching { serve(connection) }; runCatching { connection.close() } }
            }
        }
    }

    private fun tick() {
        val now = System.nanoTime()
        val wallMs = (now - lastTick) / 1e6
        lastTick = now
        // Nobody is watching, so hold the clock rather than run on unseen.
        if (viewers.isEmpty()) return
        session.play(wallMs)
        if (session.world.large && now - lastFrame < 100_000_000L && !session.paused) return
        lastFrame = now
        val links = now - lastLinks > 500_000_000L
        if (links) lastLinks = now
        broadcast("frame", session.statusJson(session.world.frameJson(withLinks = links)))
    }

    private fun broadcast(event: String, data: JSONObject) = viewers.forEach { it.send(event, data) }

    private fun serve(connection: Socket) {
        connection.soTimeout = 15_000
        connection.tcpNoDelay = true
        val input = BufferedInputStream(connection.getInputStream())
        val request = readLine(input).split(' ')
        if (request.size < 3) return
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            if (headers.size > 100) return
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
        }
        val method = request[0]
        val path = request[1].substringBefore('?')
        // Only pages this server sent may use it: refuse rebound DNS names and other sites' requests.
        val host = headers["host"].orEmpty()
        val origin = headers["origin"]
        if (host !in setOf("localhost:$port", "127.0.0.1:$port") || (origin != null && origin != "http://$host")) {
            return respond(connection, 403, "text/plain", "Forbidden".toByteArray())
        }
        when {
            method == "GET" && path == "/events" -> stream(connection)
            method == "GET" -> file(connection, path)
            method == "POST" && path == "/command" -> {
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                if (length !in 1..MAX_BODY) return respond(connection, 413, "text/plain", "Too large".toByteArray())
                if (headers["content-type"]?.startsWith("application/json") != true) {
                    return respond(connection, 415, "text/plain", "Send JSON".toByteArray())
                }
                val body = ByteArray(length)
                var got = 0
                while (got < length) got += input.read(body, got, length - got).also { if (it < 0) return }
                command(connection, String(body, Charsets.UTF_8))
            }
            else -> respond(connection, 405, "text/plain", "Not allowed".toByteArray())
        }
    }

    private fun command(connection: Socket, text: String) {
        val (status, body) = try {
            200 to simThread.submit(Callable { apply(JSONObject(text)) }).get()
        } catch (e: ExecutionException) {
            val bad = e.cause is IllegalArgumentException || e.cause is org.json.JSONException
            if (!bad) e.printStackTrace()
            (if (bad) 400 else 500) to JSONObject().put("error", if (bad) e.cause?.message else "The simulator hit an error. See the terminal.")
        }
        respond(connection, status, "application/json", body.toString().toByteArray())
    }

    private fun apply(command: JSONObject): JSONObject {
        val previousFocus = session.world.focus
        val large = session.world.large
        val reply = session.handle(command)
        when (reply.changed) {
            StudioSession.Changed.NOTHING -> Unit
            StudioSession.Changed.SCENE -> {
                if (large != session.world.large || previousFocus != session.world.focus) {
                    broadcast("snapshot", session.snapshot())
                    session.world.clearPending()
                } else broadcast("scene", session.world.sceneJson())
            }
            StudioSession.Changed.VIEW,
            StudioSession.Changed.RUN -> {
                broadcast("snapshot", session.snapshot())
                session.world.clearPending()
            }
        }
        return reply.body
    }

    private fun stream(connection: Socket) {
        connection.getOutputStream().write(
            "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray(),
        )
        val viewer = Viewer(connection)
        simThread.submit {
            // Flush what happened before this page arrived to the others, so its snapshot and next frame line up.
            broadcast("frame", session.statusJson(session.world.frameJson(withLinks = false)))
            viewer.send("snapshot", session.snapshot())
            viewers.add(viewer)
        }.get()
        viewer.pump()
    }

    private fun file(connection: Socket, path: String) {
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        val type = TYPES[name.substringAfterLast('.')]
        val bytes = if (type == null || ".." in name) null else javaClass.getResourceAsStream("/sim-studio/$name")?.use { it.readBytes() }
        if (bytes == null) respond(connection, 404, "text/plain", "Not found".toByteArray()) else respond(connection, 200, type!!, bytes)
    }

    private fun respond(connection: Socket, status: Int, type: String, body: ByteArray) {
        val out = connection.getOutputStream()
        out.write(
            ("HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").toByteArray(),
        )
        out.write(body)
        out.flush()
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            require(sb.length < 8_192) { "Header too long" }
        }
        return sb.toString()
    }

    override fun close() {
        socket.close()
        simThread.shutdownNow()
        viewers.forEach { it.close() }
        connections.shutdownNow()
    }

    companion object {
        private const val TICK_MS = 50L
        private const val MAX_BODY = 4_000_000
        private val TYPES = mapOf(
            "html" to "text/html; charset=utf-8",
            "css" to "text/css; charset=utf-8",
            "js" to "text/javascript; charset=utf-8",
            "svg" to "image/svg+xml",
            "ttf" to "font/ttf",
            "woff2" to "font/woff2",
        )

        /** CLI entry point for `./gradlew :hawk-net:simStudio [-Pport=2713]`. */
        @JvmStatic
        fun main(argv: Array<String>) {
            val port = SimRunner.parseArgs(argv.toList())["port"]?.toInt() ?: 2713
            val server = StudioServer(port)
            server.start()
            println("HawkNet Sim Studio is running at http://localhost:${server.port} (Ctrl+C stops it)")
        }
    }
}
