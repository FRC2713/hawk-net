package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.engine.MeshEngineConfig
import org.frc2713.hawknet.engine.RoutingOptions
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.sim.SimPosition
import org.frc2713.hawknet.sim.SimSeeds
import org.frc2713.hawknet.sim.fast.FastPropagationNode
import org.frc2713.hawknet.sim.fast.FastPropagationSim
import org.frc2713.hawknet.sim.fast.FastSimObserver
import org.frc2713.hawknet.sim.fast.FastStoredRecord
import org.json.JSONArray
import org.json.JSONObject

/**
 * One live run of a [StudioScene] on [FastPropagationSim], editable while it runs. Virtual time only moves in
 * [STEP_MS] steps, so the same scene and seed replay the same run at any playback speed. Not thread-safe:
 * [StudioServer] confines it to one thread.
 */
internal class StudioWorld(initial: StudioScene, private val batch: Boolean = false) {
    /** A Record published in this run. [no] counts from 1. */
    class Published(val no: Int, val channel: Int, val uuid: String, val publisherId: Int, val atMs: Long, val x: Double, val y: Double)

    var scene: StudioScene = initial.copy(peers = emptyList())
        private set
    val nowMs: Long get() = sim.nowMs
    var matchesPlayed = 0
        private set
    var nextMatchEndMs = FIRST_MATCH_END_MS
        private set
    val records: List<Published> get() = published

    val large get() = scene.peers.size > 600
    var focus = initial.peers.firstNotNullOfOrNull { it.channel } ?: 1
    private val stats = StudioReport()
    private var byId = emptyMap<Int, StudioPeer>()
    private var lastReport = -1000L

    fun report(full: Boolean = true) = stats.json(nowMs, sim.metrics, nodes.values.sumOf { it.currentRelayBufferBytes() }, full)
        .put("relayCapacity", nodes.values.sumOf { it.effectiveRelayBufferConfig().maxTotalBytes })
    private fun visible(r: Published) = !large || r.channel == focus

    private val seeds = SimSeeds(initial.seed)
    private val topology = StudioTopology(initial.seed)
    private val observer = Observer()
    private val sim = FastPropagationSim(initial.seed, topology, initial.radio.build(), RoutingOptions.parse(initial.routing), observer)
    private val crowd = StudioCrowd(seeds)
    private val workload = seeds.splittable("${SimSeeds.WORKLOAD}/studio")

    private val nodes = LinkedHashMap<Int, FastPropagationNode>()
    private val idByIndex = ArrayList<Int>()
    private val published = ArrayList<Published>()
    private val recordByUuid = HashMap<String, Published>()
    private val channelIds = HashMap<Int, String>()

    // Keep subscriber arrivals even when older relay trails roll off. Only encode the requested Channel.
    private class Hop(
        val order: Long, val no: Int, val from: Int, val to: Int, val kind: Int, val hops: Int, val at: Long,
        val x1: Int, val y1: Int, val x2: Int, val y2: Int,
    ) {
        fun json() = JSONArray(listOf(no, from, to, kind, hops, at, x1, y1, x2, y2))
    }

    private var nextHop = 0L
    private val arrivals = HashMap<Int, MutableList<Hop>>()
    private val trails = HashMap<Int, ArrayDeque<Hop>>()
    private val trimmed = HashSet<Int>()
    private val open = LinkedHashSet<Pair<Int, Int>>()
    private var newSessions = ArrayList<JSONArray>()

    /** Hand-offs and removals (`[record, peer]`) in the order they happened. */
    private var newChanges = ArrayList<JSONArray>()
    private var newRecords = ArrayList<JSONObject>()
    private val sentPositions = HashMap<Int, Pair<Int, Int>>()
    private var nextTopologyMs = 0L

    init {
        update(initial)
    }

    // ---- editing ----

    /** Replaces the scene. A Peer whose role or Channel changed restarts as a freshly wiped device. */
    fun update(next: StudioScene) {
        val before = scene.peers.associateBy { it.id }
        val after = next.peers.associateBy { it.id }
        for ((id, old) in before) {
            val new = after[id]
            if (new == null || new.role != old.role || new.channel != old.channel) retire(id)
        }
        crowd.sync(next, nowMs)
        scene = next
        byId = after
        stats.update(next)
        if (next.peers.none { it.channel == focus }) focus = next.peers.firstNotNullOfOrNull { it.channel } ?: 1
        for (p in next.peers) if (p.id !in nodes) admit(p)
        nextMatchEndMs = minOf(nextMatchEndMs, nowMs + (next.matchMinutes * 60_000).toLong())
    }

    fun nextId(existing: List<Int>): Int = (existing.maxOrNull() ?: 0) + 1

    fun positionOf(id: Int): SimPosition = crowd.position(id)

    fun linkedPeers(id: Int): Set<Int> = buildSet {
        topology.forEachNeighbor(nodes.getValue(id).index, idByIndex.size) { j, _ -> add(idByIndex[j]) }
    }

    /** Puts people down somewhere else at once. Anyone not on a path stays there. */
    fun movePeers(moves: Map<Int, SimPosition>) {
        update(scene.copy(peers = scene.peers.map { p -> moves[p.id]?.let { p.copy(home = scene.clamp(it)) } ?: p }))
        for ((id, to) in moves) {
            if (id !in nodes) continue
            crowd.teleport(id, scene.clamp(to))
            topology.move(nodes.getValue(id).index, crowd.position(id))
        }
    }

    fun sendNow(pathId: Int) = crowd.sendNow(pathId, nowMs)

    fun publish(peerId: Int): Published {
        val peer = requireNotNull(byId[peerId]) { "No such Peer" }
        val channel = requireNotNull(peer.channel) { "Relay Peers have no Channel to publish to" }
        val node = nodes.getValue(peerId)
        val uuid = sim.newRecordUuid(node.index)
        val at = crowd.position(peerId)
        val record = Published(published.size + 1, channel, uuid, peerId, nowMs, at.xM, at.yM)
        published.add(record)
        recordByUuid[uuid] = record
        stats.publish(record, ::positionOf)
        if (!batch && visible(record)) newRecords.add(recordJson(record))
        node.publish(channelIdHex(channel), uuid, payloadBytes = 2_048 + workload.nextInt(2_049))
        return record
    }

    private fun admit(p: StudioPeer) {
        val role = if (p.role == StudioRole.BACKBONE) HawkNetRelayRole.BACKBONE else HawkNetRelayRole.AUTO
        val node = sim.addPeer(MeshEngineConfig(relayRole = role))
        idByIndex.add(p.id)
        nodes[p.id] = node
        topology.add(node.index, crowd.position(p.id))
        stats.locate(node.index, crowd.position(p.id))
        p.channel?.let { node.joinChannel(channelIdHex(it)) }
        node.start()
    }

    private fun retire(id: Int) {
        val node = nodes.remove(id) ?: return
        node.stop()
        topology.remove(node.index)
        sentPositions.remove(id)
        open.removeAll { it.first == id || it.second == id }
        published.forEach { r -> if (visible(r) && node.hasRecord(channelIdHex(r.channel), r.uuid)) newChanges.add(JSONArray(listOf(r.no, id))) }
    }

    private fun channelIdHex(channel: Int): String = channelIds.getOrPut(channel) {
        val key = ByteArray(HawkNetProtocol.CHANNEL_KEY_BYTES)
        seeds.javaRandom("${SimSeeds.WORKLOAD}/channel/team-$channel").nextBytes(key)
        HawkNetCrypto.deriveChannelIdHex(key)
    }

    // ---- time ----

    fun step() {
        if (nowMs >= nextMatchEndMs) endMatch()
        crowd.step(nowMs, STEP_MS)
        if (nowMs >= nextTopologyMs) {
            nextTopologyMs = nowMs + TOPOLOGY_MS
            for ((id, node) in nodes) {
                val position = crowd.position(id)
                topology.move(node.index, position)
                stats.locate(node.index, position)
            }
        }
        sim.runFor(STEP_MS)
    }

    fun runFor(ms: Long) {
        val end = nowMs + ms
        while (nowMs < end) step()
    }

    /** Scouts submit their reports over the minute after a match; the crowd starts moving. */
    fun endMatch() {
        matchesPlayed++
        nextMatchEndMs = nowMs + (scene.matchMinutes * 60_000).toLong()
        crowd.onMatchEnd(nowMs)
        for (p in scene.peers) {
            if (p.role != StudioRole.SCOUT) continue
            val node = nodes.getValue(p.id)
            sim.scheduleAt(nowMs + 3_000 + workload.nextLong(40_000)) {
                if (nodes[p.id] === node) publish(p.id)
            }
        }
    }

    /** `subscribed`, `relay`, or null when [peerId] does not hold [record]. */
    fun holding(peerId: Int, record: Published): String? =
        nodes[peerId]?.storedRecord(channelIdHex(record.channel), record.uuid)?.let { if (it.isRelayBuffer) "relay" else "subscribed" }

    // ---- what the page sees ----

    private inner class Observer : FastSimObserver {
        private fun live(index: Int) = idByIndex[index].takeIf { nodes[it]?.index == index }

        override fun onAdvertisement(receiver: Int, lost: Boolean) = stats.advertisement(receiver, lost)

        override fun onSessionOpened(clientIndex: Int, serverIndex: Int) {
            val a = live(clientIndex) ?: return
            val b = live(serverIndex) ?: return
            val p = crowd.position(a)
            stats.session(p.xM, p.yM)
            if (batch) return
            open.add(a to b)
            if (!large) newSessions.add(JSONArray(listOf(a, b)))
        }

        override fun onSessionClosed(clientIndex: Int, serverIndex: Int, completed: Boolean) {
            if (!batch) open.remove(idByIndex[clientIndex] to idByIndex[serverIndex])
        }

        override fun onRecordStored(fromIndex: Int, toIndex: Int, record: FastStoredRecord) {
            val from = live(fromIndex) ?: return
            val to = live(toIndex) ?: return
            val no = recordByUuid[record.uuid]?.no ?: return
            if (!record.isRelayBuffer) stats.received(no, to, nowMs)
            if (batch) return
            val a = crowd.position(from)
            val b = crowd.position(to)
            val kind = if (record.isRelayBuffer) KIND_RELAY else KIND_SUBSCRIBED
            val r = published[no - 1]
            val hop = Hop(nextHop++, no, from, to, kind, record.hopCount, nowMs, cm(a.xM), cm(a.yM), cm(b.xM), cm(b.yM))
            if (visible(r)) newChanges.add(hop.json())
            if (record.isRelayBuffer) {
                val trail = trails.getOrPut(r.channel) { ArrayDeque() }
                trail.addLast(hop)
                val limit = if (large) 4096 else MAX_HANDOFFS / channelIds.size
                while (trail.size > limit) {
                    trail.removeFirst()
                    trimmed.add(r.channel)
                }
            } else arrivals.getOrPut(r.channel) { ArrayList() }.add(hop)
        }

        override fun onRecordRemoved(peerIndex: Int, record: FastStoredRecord) {
            val id = live(peerIndex) ?: return
            val no = recordByUuid[record.uuid]?.no ?: return
            if (!batch && visible(published[no - 1])) newChanges.add(JSONArray(listOf(no, id)))
        }
    }

    fun sceneJson(): JSONObject {
        val lines = JSONObject()
        for (p in scene.paths) lines.put(p.id.toString(), StudioScene.pointsJson(crowd.line(p.id).points))
        return scene.toJson().put("lines", lines)
    }

    /** Everything a page needs to draw this run from scratch. */
    fun snapshotJson(): JSONObject {
        val holds = JSONArray()
        val shown = published.filter(::visible)
        for (r in shown) for ((id, _) in nodes) {
            val h = holding(id, r) ?: continue
            holds.put(JSONArray(listOf(r.no, id, if (h == "relay") KIND_RELAY else KIND_SUBSCRIBED)))
        }
        val channels = shown.mapTo(LinkedHashSet()) { it.channel }
        val events = channels.flatMap { arrivals[it].orEmpty() + trails[it].orEmpty() }.sortedBy { it.order }
        return clockJson()
            .put("trimmed", channels.any { it in trimmed })
            .put("scene", sceneJson()).put("stats", report(false))
            .put("records", JSONArray(shown.map(::recordJson)))
            .put("holds", holds)
            .put("handoffs", JSONArray(events.map { it.json() }))
            .put("p", positionsJson(all = true))
            .put("links", linksJson())
    }

    /** Changes since the last call. Positions are centimetres; [withLinks] adds every pair in radio range. */
    fun frameJson(withLinks: Boolean): JSONObject {
        val o = clockJson()
            .put("p", positionsJson(all = false))
            .put("open", JSONArray(open.map { JSONArray(listOf(it.first, it.second)) }))
        if (nowMs - lastReport >= 1000 || newRecords.isNotEmpty()) {
            o.put("stats", report(false))
            lastReport = nowMs
        }
        if (newSessions.isNotEmpty()) o.put("sessions", JSONArray(newSessions))
        if (newRecords.isNotEmpty()) o.put("records", JSONArray(newRecords))
        if (newChanges.isNotEmpty()) o.put("changes", JSONArray(newChanges))
        if (withLinks && !large) o.put("links", linksJson())
        clearPending()
        return o
    }

    fun clearPending() {
        newSessions = ArrayList()
        newRecords = ArrayList()
        newChanges = ArrayList()
    }

    private fun clockJson() = JSONObject().put("focus", if (large) focus else 0).put("now", nowMs).put("match", matchesPlayed).put("nextMatch", nextMatchEndMs)

    private fun recordJson(r: Published) = JSONObject().put("no", r.no).put("channel", r.channel)
        .put("from", r.publisherId).put("at", r.atMs).put("x", cm(r.x)).put("y", cm(r.y))

    private fun positionsJson(all: Boolean): JSONArray {
        val out = JSONArray()
        for (id in nodes.keys) {
            val p = crowd.position(id)
            val at = cm(p.xM) to cm(p.yM)
            if (sentPositions.put(id, at) != at || all) out.put(id).put(at.first).put(at.second)
        }
        return out
    }

    private fun linksJson(): JSONArray {
        val out = JSONArray()
        if (large) return out
        for ((id, node) in nodes) topology.forEachNeighbor(node.index, idByIndex.size) { j, _ ->
            if (j > node.index) out.put(id).put(idByIndex[j])
        }
        return out
    }

    companion object {
        const val STEP_MS = 100L
        const val FIRST_MATCH_END_MS = 30_000L
        const val KIND_RELAY = 1
        const val KIND_SUBSCRIBED = 2
        private const val TOPOLOGY_MS = 1_000L
        private const val MAX_HANDOFFS = 60_000

        private fun cm(m: Double) = Math.round(m * 100).toInt()
    }
}
