package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.sim.SimPosition
import org.frc2713.hawknet.sim.fast.FastRadioChoice
import org.json.JSONArray
import org.json.JSONObject

/** What a Peer does in the Mesh. */
internal enum class StudioRole {
    /** Subscribed to its Channel and publishes one Record after every match. */
    SCOUT,

    /** Subscribed to its Channel. */
    MEMBER,

    /** Relay Peer: no Channel, carries Envelopes for everyone. */
    RELAY,

    /** Relay Peer pinned to Relay Willingness `BACKBONE`, such as a plugged-in tablet. */
    BACKBONE,
    ;

    val subscribed: Boolean get() = this == SCOUT || this == MEMBER
}

/** How the person holding a Peer moves. */
internal enum class StudioMotion { STILL, MILL, PATH }

/** When a group standing at the end of a path sets off again. */
internal enum class StudioDeparture { ANYTIME, MATCH }

internal data class StudioPeer(
    val id: Int,
    val home: SimPosition,
    val role: StudioRole,
    /** Channel number from 1, or null for Relay Peers. */
    val channel: Int?,
    val motion: StudioMotion = StudioMotion.STILL,
    val pathId: Int? = null,
) {
    init {
        require(role.subscribed == (channel != null)) { "A $role Peer ${if (role.subscribed) "needs" else "cannot have"} a Channel" }
        require(channel == null || channel in 1..StudioScene.MAX_CHANNELS) { "Channel must be 1 to ${StudioScene.MAX_CHANNELS}" }
        require((motion == StudioMotion.PATH) == (pathId != null)) { "Only a Peer following a path has a pathId" }
    }
}

/** A route people generally follow: a smooth curve through [points]. */
internal data class StudioPath(
    val id: Int,
    val name: String,
    val points: List<SimPosition>,
    val loop: Boolean = false,
    /** Extra places people pause, as fractions 0..1 of the path length. Open paths also pause at both ends. */
    val stops: List<Double> = emptyList(),
    val groupSize: Int = 2,
    val speedMps: Double = 1.3,
    val pauseSec: Int = 120,
    /** How far people stray from the line, in metres. */
    val spreadM: Double = 1.5,
    val departure: StudioDeparture = StudioDeparture.ANYTIME,
    /** With [StudioDeparture.MATCH]: groups that leave each end after a match, longest waiting first. 0 means all. */
    val groupsPerMatch: Int = 0,
) {
    init {
        require(points.size in 2..StudioScene.MAX_PATH_POINTS) { "A path needs 2 to ${StudioScene.MAX_PATH_POINTS} points" }
        require(stops.size <= 20 && stops.all { it in 0.0..1.0 }) { "A path takes up to 20 stops, each between 0 and 1" }
        require(groupSize in 1..12) { "Group size must be 1 to 12" }
        require(speedMps in 0.2..4.0) { "Walking speed must be 0.2 to 4 m/s" }
        require(pauseSec in 0..3_600) { "Pause must be 0 to 3600 seconds" }
        require(spreadM in 0.0..10.0) { "Spread must be 0 to 10 m" }
        require(groupsPerMatch in 0..100) { "Groups per match must be 0 to 100" }
    }
}

/** A labelled part of the venue floor. Scenery only: it does not block radio. */
internal data class StudioArea(val id: Int, val name: String, val x: Double, val y: Double, val w: Double, val h: Double)

/** Everything the user lays out, in metres. A run starts from a scene; the scene never holds Records. */
internal data class StudioScene(
    val name: String,
    val width: Double,
    val height: Double,
    val peers: List<StudioPeer> = emptyList(),
    val paths: List<StudioPath> = emptyList(),
    val areas: List<StudioArea> = emptyList(),
    val matchMinutes: Double = 7.0,
    val seed: Long = 1L,
    val radio: FastRadioChoice = FastRadioChoice.DENSE,
    /** Comma-separated experimental routing options, as in `-Prouting`. Blank means v1. */
    val routing: String = "",
) {
    init {
        require(width in 10.0..500.0 && height in 10.0..500.0) { "The venue must be 10 to 500 m on each side" }
        require(peers.size <= MAX_PEERS) { "A scene holds at most $MAX_PEERS Peers" }
        require(paths.size <= 40 && areas.size <= 60) { "A scene holds at most 40 paths and 60 areas" }
        require(matchMinutes in 1.0..60.0) { "Minutes between matches must be 1 to 60" }
        require(peers.distinctBy { it.id }.size == peers.size) { "Duplicate Peer id" }
        require(paths.distinctBy { it.id }.size == paths.size) { "Duplicate path id" }
        require(areas.distinctBy { it.id }.size == areas.size) { "Duplicate area id" }
        val pathIds = paths.map { it.id }.toSet()
        require(peers.all { it.pathId == null || it.pathId in pathIds }) { "A Peer follows a path that does not exist" }
        RoutingOptions.parse(routing)
    }

    fun clamp(p: SimPosition) = SimPosition(p.xM.coerceIn(0.0, width), p.yM.coerceIn(0.0, height))

    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("width", width).put("height", height)
        .put("matchMinutes", matchMinutes).put("seed", seed).put("radio", radio.cliName).put("routing", routing)
        .put("peers", JSONArray(peers.map { p ->
            JSONObject().put("id", p.id).put("x", p.home.xM).put("y", p.home.yM).put("role", p.role.name)
                .put("motion", p.motion.name).putOpt("channel", p.channel).putOpt("pathId", p.pathId)
        }))
        .put("paths", JSONArray(paths.map { p ->
            JSONObject().put("id", p.id).put("name", p.name).put("points", JSONArray(p.points.map { JSONArray(listOf(it.xM, it.yM)) })).put("loop", p.loop)
                .put("stops", JSONArray(p.stops)).put("groupSize", p.groupSize).put("speedMps", p.speedMps)
                .put("pauseSec", p.pauseSec).put("spreadM", p.spreadM).put("departure", p.departure.name)
                .put("groupsPerMatch", p.groupsPerMatch)
        }))
        .put("areas", JSONArray(areas.map { a ->
            JSONObject().put("id", a.id).put("name", a.name).put("x", a.x).put("y", a.y).put("w", a.w).put("h", a.h)
        }))

    companion object {
        const val MAX_PEERS = 10_000
        const val MAX_CHANNELS = 1_000
        const val MAX_PATH_POINTS = 400
        private const val MAX_NAME = 60

        fun fromJson(o: JSONObject): StudioScene {
            val size = StudioScene(name = name(o, "Venue"), width = number(o, "width"), height = number(o, "height"))
            return size.copy(
                matchMinutes = number(o, "matchMinutes", 7.0),
                seed = o.optLong("seed", 1L),
                radio = FastRadioChoice.named(o.optString("radio", "dense")),
                routing = o.optString("routing", ""),
                paths = objects(o, "paths").map { pathFromJson(it, it.getInt("id"), size) },
                areas = objects(o, "areas").map { areaFromJson(it, it.getInt("id"), size) },
                peers = objects(o, "peers").map { p ->
                    StudioPeer(
                        id = p.getInt("id"),
                        home = size.clamp(SimPosition(number(p, "x"), number(p, "y"))),
                        role = StudioRole.valueOf(p.getString("role")),
                        channel = if (p.isNull("channel")) null else p.getInt("channel"),
                        motion = StudioMotion.valueOf(p.optString("motion", "STILL")),
                        pathId = if (p.isNull("pathId")) null else p.getInt("pathId"),
                    )
                },
            )
        }

        fun pathFromJson(o: JSONObject, id: Int, scene: StudioScene): StudioPath {
            val d = StudioPath(id, "", listOf(SimPosition(0.0, 0.0), SimPosition(1.0, 0.0)))
            return StudioPath(
                id = id,
                name = name(o, "Path $id"),
                points = pointsFromJson(o.getJSONArray("points")).map(scene::clamp),
                loop = o.optBoolean("loop", false),
                stops = o.optJSONArray("stops")?.let { a -> List(a.length()) { a.getDouble(it) } }.orEmpty().sorted(),
                groupSize = o.optInt("groupSize", d.groupSize),
                speedMps = number(o, "speedMps", d.speedMps),
                pauseSec = o.optInt("pauseSec", d.pauseSec),
                spreadM = number(o, "spreadM", d.spreadM),
                departure = StudioDeparture.valueOf(o.optString("departure", d.departure.name)),
                groupsPerMatch = o.optInt("groupsPerMatch", d.groupsPerMatch),
            )
        }

        fun areaFromJson(o: JSONObject, id: Int, scene: StudioScene): StudioArea {
            val a = scene.clamp(SimPosition(number(o, "x"), number(o, "y")))
            val b = scene.clamp(SimPosition(a.xM + number(o, "w"), a.yM + number(o, "h")))
            return StudioArea(id, name(o, "Area"), a.xM, a.yM, b.xM - a.xM, b.yM - a.yM)
        }

        fun pointsFromJson(a: JSONArray): List<SimPosition> = List(a.length()) { i ->
            val p = a.getJSONArray(i)
            val x = p.getDouble(0)
            val y = p.getDouble(1)
            require(x.isFinite() && y.isFinite()) { "Point $i is not a number" }
            SimPosition(x, y)
        }

        fun pointsJson(points: List<SimPosition>) = JSONArray(points.map { JSONArray(listOf(cm(it.xM), cm(it.yM))) })

        fun number(o: JSONObject, key: String, default: Double? = null): Double {
            val v = if (default == null) o.getDouble(key) else o.optDouble(key, default)
            require(v.isFinite()) { "$key is not a number" }
            return v
        }

        private fun cm(v: Double) = Math.round(v * 100) / 100.0
        private fun name(o: JSONObject, default: String) = o.optString("name", "").trim().take(MAX_NAME).ifEmpty { default }
        private fun objects(o: JSONObject, key: String): List<JSONObject> =
            o.optJSONArray(key)?.let { a -> List(a.length()) { a.getJSONObject(it) } }.orEmpty()
    }
}
