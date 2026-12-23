package org.frc2713.hawknet.sim

import org.frc2713.hawknet.engine.RecordKey
import org.frc2713.hawknet.engine.StoredEnvelope
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.FrameReassembler
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol

/**
 * With Copy Tickets a positive share marks Spray. Otherwise v1 uses the sent hop count.
 * Member Sync takes precedence in both modes.
 */
internal enum class SimHopKind(val jsonName: String) {
    /** The publisher's own copy. */
    ORIGIN("origin"),

    /** Sender and receiver both subscribe to the Record's Channel. */
    MEMBER_SYNC("memberSync"),

    /** Positive ticket share, or a v1 send within [HawkNetProtocol.SPRAY_MAX_HOPS]. */
    SPRAY("spray"),

    /** Directed transfer to a subscriber or a Peer advertising a gradient. */
    FOCUS("focus"),

    /** A Relay Buffer copy that became subscribed when its Peer joined the Channel. */
    PROMOTED("promoted"),

    /** Stored with no matching RECORD delivery seen (should not happen; kept so a gap shows instead of hiding). */
    UNKNOWN("unknown"),
}

/** A Peer's Routing Gradient for one Channel, as it advertised it in its Manifest on the link. */
internal data class SimGradient(val minHopsToSubscriber: Int, val encounterScore: Int) {
    fun toMap() = linkedMapOf("minHopsToSubscriber" to minHopsToSubscriber, "encounterScore" to encounterScore)

    companion object {
        /** The Channel was missing from the Manifest: no gradient (255 hops, score 0 on the wire). */
        val NONE = SimGradient(HawkNetProtocol.UNKNOWN_HOPS, 0)

        fun of(manifest: ChannelManifest?) = manifest?.let { SimGradient(it.minHopsToSubscriber, it.encounterScore) } ?: NONE
    }
}

/**
 * One Record arriving in one Peer's store. [hopCount] is the stored hop count. [prev] is the sender's copy
 * at the moment it sent, so following [prev] walks the path back to the publisher. Gradients are set on
 * [SimHopKind.FOCUS] hops only.
 */
internal class SimArrival(
    val peer: Int,
    val atMs: Long,
    val from: Int?,
    val kind: SimHopKind,
    val hopCount: Int,
    val relay: Boolean,
    val senderGradient: SimGradient?,
    val receiverGradient: SimGradient?,
    val prev: SimArrival?,
) {
    /** Hops from the publisher to this copy, oldest first (the origin itself is not a hop). */
    fun path(): List<SimArrival> = generateSequence(this) { it.prev }.takeWhile { it.from != null }.toList().reversed()

    /** Whether [path] reaches back to the publisher's copy. */
    fun reachesOrigin(): Boolean = generateSequence(this) { it.prev }.last().kind == SimHopKind.ORIGIN
}

/**
 * A subscriber's delivered copy with its path. [hopDistance] is null when no path existed at publish time.
 * [complete] is false when the path could not be followed back to the publisher (a hop with no matching
 * delivery, or a promoted copy whose Relay Buffer copy was gone); such copies have no [stretch].
 */
internal class SimCopyTrace(
    val key: RecordKey,
    val to: Int,
    val deliveredAtMs: Long,
    val latencyMs: Long,
    val hopDistance: Int?,
    val hops: List<SimArrival>,
    val complete: Boolean,
) {
    val pathLength: Int get() = hops.size
    val stretch: Int? get() = if (complete) hopDistance?.let { pathLength - it } else null
}

/**
 * Traces how every copy of every Record travelled (#87). For each Record it keeps every arrival (subscribed
 * and Relay Buffer copies), each linked to the sender's copy, so each subscriber's delivered copy has an
 * explicit hop-by-hop path: Spray, Focus or Member Sync per hop, and at each Focus hop the sender's and
 * receiver's Routing Gradient as they advertised it in that Sync Session's Manifests.
 *
 * Everything comes from outside the engine: RECORD and MANIFEST frames on the wire ([SimEvent]s), the store
 * tap, `joinedChannels`, and the topology (for the shortest hop distance at publish time). The trace is a
 * pure function of the event order, so the same seed and commit give the same trace.
 */
internal class SimPathTracer : SimProbe, SimObserver, SimStoreListener {
    private lateinit var sim: MeshSim

    private class RecordTrace(val key: RecordKey, val origin: Int, val publishedAtMs: Long, val shortest: ShortestPaths) {
        val hopDistances: IntArray get() = shortest.distance
        val arrivals = ArrayList<SimArrival>()
        val current = HashMap<Int, SimArrival>()
    }

    private class Pending(
        val from: Int,
        val spray: Boolean,
        val sender: SimGradient?,
        val receiver: SimGradient?,
    )

    // A close at one end still allows queued frames to reach the other. Keep both Manifests
    // until the second close, then retain only the scalar gradients on pending deliveries.
    private inner class LinkManifests {
        val frames = HashMap<Int, ArrayList<ByteArray>>()
        val decoded = HashMap<Int, Map<String, ChannelManifest>>()

        fun gradient(peer: Int, channel: String): SimGradient {
            val manifest = decoded.getOrPut(peer) {
                val reassembler = FrameReassembler(allowAnchors = true, compactManifest = sim.peers[peer].config.routing.compactManifest)
                var last: List<ChannelManifest> = emptyList()
                frames[peer].orEmpty().forEach { frame ->
                    (runCatching { reassembler.onFrame(frame) }.getOrNull() as? HawkNetMessage.Manifest)?.let { last = it.channels }
                }
                last.associateBy { it.channelIdHex }
            }
            return SimGradient.of(manifest[channel])
        }
    }

    private val records = LinkedHashMap<RecordKey, RecordTrace>()
    private val pending = HashMap<Pair<Int, RecordKey>, Pending>()
    private val recordReassemblers = HashMap<Pair<Long, Int>, FrameReassembler>()
    private val closedLinks = HashSet<Long>()
    private val manifests = HashMap<Long, LinkManifests>()
    private var blindRelayCopies = 0
    private val deliveredCopies = ArrayList<SimCopyTrace>()

    private var adjacency: Array<IntArray>? = null
    private var adjacencyAtMs = Long.MIN_VALUE

    val copies: List<SimCopyTrace> get() = deliveredCopies
    internal val retainedManifestLinks: Int get() = manifests.size

    override fun attach(sim: MeshSim) {
        this.sim = sim
        sim.addObserver(this)
    }

    // ---- wire ----

    override fun onEvent(event: SimEvent) {
        when (event) {
            is SimEvent.FrameSent -> if (event.frameType == HawkNetProtocol.FRAME_MANIFEST) {
                val link = manifests.getOrPut(event.connectionId) { LinkManifests() }
                link.frames.getOrPut(event.from) { ArrayList() }.add(event.frame)
                link.decoded.remove(event.from)
            }
            is SimEvent.FrameDelivered -> if (event.frameType == HawkNetProtocol.FRAME_RECORD) {
                val link = event.connectionId to event.from
                val reassembler = recordReassemblers.getOrPut(link) {
                    FrameReassembler(allowAnchors = true, withTickets = sim.peers[event.from].config.routing.copyTickets)
                }
                val message = runCatching { reassembler.onFrame(event.frame) }.getOrNull()
                if (event.connectionId in closedLinks && reassembler.inFlightCount == 0) recordReassemblers.remove(link)
                val env = (message as? HawkNetMessage.Record)?.envelope ?: return
                val spray = env.copyTickets?.let { it > 0 } ?: (env.hopCount <= HawkNetProtocol.SPRAY_MAX_HOPS)
                val routes = manifests[event.connectionId]
                pending[event.to to RecordKey(env.channelIdHex, env.uuid)] = Pending(
                    event.from, spray,
                    if (spray) null else routes?.gradient(event.from, env.channelIdHex),
                    routes?.gradient(event.to, env.channelIdHex),
                )
            }
            // Chunks already sent are still delivered after a close, so keep a reassembler until its transfer finishes.
            is SimEvent.ConnectionClosed -> {
                val finished = event.by == -1 || !closedLinks.add(event.connectionId)
                if (finished) {
                    manifests.remove(event.connectionId)
                    closedLinks.remove(event.connectionId)
                }
                recordReassemblers.entries.removeAll { (link, reassembler) ->
                    link.first == event.connectionId && (finished || reassembler.inFlightCount == 0)
                }
            }
            else -> Unit
        }
    }

    // ---- store tap ----

    override fun onStored(peerIndex: Int, envelope: StoredEnvelope, promoted: Boolean) {
        if (!::sim.isInitialized) return
        val key = RecordKey(envelope.channelIdHex, envelope.uuid)
        val now = sim.nowMs
        if (!promoted && envelope.hopCount == 0 && key !in records) {
            val trace = RecordTrace(key, peerIndex, now, shortestPathsFrom(peerIndex))
            records[key] = trace
            trace.add(
                SimArrival(
                    peer = peerIndex, atMs = now, from = null, kind = SimHopKind.ORIGIN, hopCount = 0, relay = envelope.isRelayBuffer,
                    senderGradient = null, receiverGradient = null, prev = null,
                ),
            )
            return
        }
        val trace = records[key] ?: return
        val arrival = if (promoted) {
            val relayCopy = trace.current[peerIndex]
            SimArrival(
                peer = peerIndex, atMs = now, from = relayCopy?.from, kind = SimHopKind.PROMOTED, hopCount = envelope.hopCount,
                relay = false, senderGradient = null, receiverGradient = null, prev = relayCopy?.prev,
            )
        } else {
            arrive(trace, peerIndex, envelope, now)
        }
        trace.add(arrival)
        if (!arrival.relay && peerIndex != trace.origin) {
            val distance = trace.hopDistances.getOrElse(peerIndex) { -1 }
            deliveredCopies.add(
                SimCopyTrace(
                    key = key, to = peerIndex, deliveredAtMs = now, latencyMs = now - trace.publishedAtMs,
                    hopDistance = distance.takeIf { it >= 0 }, hops = arrival.path(), complete = arrival.reachesOrigin(),
                ),
            )
        }
    }

    private fun arrive(trace: RecordTrace, peer: Int, envelope: StoredEnvelope, now: Long): SimArrival {
        val sent = pending.remove(peer to trace.key)
            ?: return SimArrival(
                peer = peer, atMs = now, from = null, kind = SimHopKind.UNKNOWN, hopCount = envelope.hopCount,
                relay = envelope.isRelayBuffer, senderGradient = null, receiverGradient = null, prev = null,
            )
        val channel = trace.key.channelIdHex
        val kind = when {
            isMember(sent.from, channel) && isMember(peer, channel) -> SimHopKind.MEMBER_SYNC
            sent.spray -> SimHopKind.SPRAY
            else -> SimHopKind.FOCUS
        }
        // Use the same definition in both modes. A v1 short hop can already have a route.
        val receiver = sent.receiver
        if (envelope.isRelayBuffer && receiver != null &&
            (receiver.encounterScore == 0 || receiver.minHopsToSubscriber == HawkNetProtocol.UNKNOWN_HOPS)
        ) blindRelayCopies++
        val focus = kind == SimHopKind.FOCUS
        return SimArrival(
            peer = peer,
            atMs = now,
            from = sent.from,
            kind = kind,
            hopCount = envelope.hopCount,
            relay = envelope.isRelayBuffer,
            senderGradient = if (focus) sent.sender ?: SimGradient.NONE else null,
            receiverGradient = if (focus) sent.receiver ?: SimGradient.NONE else null,
            prev = trace.current[sent.from],
        )
    }

    private fun RecordTrace.add(arrival: SimArrival) {
        arrivals.add(arrival)
        current[arrival.peer] = arrival
    }

    override fun onRemoved(peerIndex: Int, envelope: StoredEnvelope, cause: SimRemovalCause) {
        if (cause == SimRemovalCause.RELAY_REPLACED) return // the subscribed copy replaces it in the same step
        records[RecordKey(envelope.channelIdHex, envelope.uuid)]?.current?.remove(peerIndex)
    }

    private fun isMember(peer: Int, channelIdHex: String) =
        sim.peers[peer].engine.joinedChannels.value.any { it.channelIdHex == channelIdHex }

    // ---- topology ----

    /** BFS tree from one publisher: hop [distance] (-1 = unreachable) and the [parent] on one shortest path (-1 = none). */
    private class ShortestPaths(val distance: IntArray, val parent: IntArray)

    /** Shortest paths from [origin] to every Peer on the topology now. Neighbours are visited in index order. */
    private fun shortestPathsFrom(origin: Int): ShortestPaths {
        val adj = adjacency()
        val distance = IntArray(adj.size) { -1 }
        val parent = IntArray(adj.size) { -1 }
        distance[origin] = 0
        val queue = ArrayDeque<Int>().apply { add(origin) }
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            for (q in adj[p]) if (distance[q] < 0) {
                distance[q] = distance[p] + 1
                parent[q] = p
                queue.addLast(q)
            }
        }
        return ShortestPaths(distance, parent)
    }

    /** Who hears whom, rebuilt at most every [ADJACENCY_REFRESH_MS] (topologies with walkers or partitions move). */
    private fun adjacency(): Array<IntArray> {
        val cached = adjacency
        if (cached != null && cached.size == sim.peers.size && sim.nowMs - adjacencyAtMs < ADJACENCY_REFRESH_MS) return cached
        val peers = sim.peers
        val built = Array(peers.size) { i ->
            peers.indices.filter { j -> j != i && sim.topology.rssi(peers[i], peers[j]) != null }.toIntArray()
        }
        adjacency = built
        adjacencyAtMs = sim.nowMs
        return built
    }

    // ---- report ----

    /** The `routingTrace` section of the metrics JSON (schema: `docs/simulation-metrics.md`). */
    fun toMap(): Map<String, Any?> {
        val channels = records.keys.map { it.channelIdHex }.distinct()
        return linkedMapOf(
            "kinds" to SimHopKind.entries.map { it.jsonName },
            "channels" to channels.map { ch ->
                linkedMapOf("channelIdHex" to ch, "members" to sim.peers.indices.filter { isMember(it, ch) })
            },
            "blindRelayCopies" to blindRelayCopies,
            "incompletePaths" to deliveredCopies.count { !it.complete },
            "stretchByHopDistance" to stretchByHopDistance(),
            "copies" to deliveredCopies.map { copy ->
                linkedMapOf(
                    "channelIdHex" to copy.key.channelIdHex,
                    "uuid" to copy.key.uuid,
                    "to" to copy.to,
                    "deliveredAtMs" to copy.deliveredAtMs,
                    "latencyMs" to copy.latencyMs,
                    "hopDistance" to copy.hopDistance,
                    "pathLength" to copy.pathLength,
                    "complete" to copy.complete,
                    "stretch" to copy.stretch,
                    "hops" to copy.hops.map { hop ->
                        linkedMapOf<String, Any?>(
                            "from" to hop.from,
                            "to" to hop.peer,
                            "atMs" to hop.atMs,
                            "kind" to hop.kind.jsonName,
                            "hopCount" to hop.hopCount,
                        ).apply {
                            hop.senderGradient?.let { put("sender", it.toMap()) }
                            hop.receiverGradient?.let { put("receiver", it.toMap()) }
                        }
                    },
                )
            },
            "records" to records.values.map { r ->
                linkedMapOf(
                    "channelIdHex" to r.key.channelIdHex,
                    "uuid" to r.key.uuid,
                    "origin" to r.origin,
                    "publishedAtMs" to r.publishedAtMs,
                    "hopDistance" to r.hopDistances,
                    // One shortest path per Peer at publish time: follow parents back to the origin (-1 = none).
                    "shortestParent" to r.shortest.parent,
                    // Columnar (one entry per arrival, in order) to keep 1,000-Peer reports small.
                    "arrivals" to linkedMapOf(
                        "peer" to r.arrivals.map { it.peer },
                        "atMs" to r.arrivals.map { it.atMs },
                        "from" to r.arrivals.map { it.from ?: -1 },
                        "kind" to r.arrivals.map { it.kind.ordinal },
                        "hopCount" to r.arrivals.map { it.hopCount },
                        "relay" to r.arrivals.map { if (it.relay) 1 else 0 },
                    ),
                )
            },
        )
    }

    /** Per shortest hop distance: delivered copies, path length and stretch, and hops by kind. Unreachable = "none". */
    private fun stretchByHopDistance(): Map<String, Any?> =
        deliveredCopies.groupBy { it.hopDistance }
            .toSortedMap(nullsLast(naturalOrder()))
            .entries.associate { (distance, copies) ->
                (distance?.toString() ?: "none") to linkedMapOf(
                    "copies" to copies.size,
                    "pathLength" to SimMetrics.percentiles(copies.map { it.pathLength.toDouble() }),
                    "stretch" to if (distance == null) null else SimMetrics.percentiles(copies.mapNotNull { it.stretch?.toDouble() }),
                    "latencyMs" to SimMetrics.percentiles(copies.map { it.latencyMs.toDouble() }),
                    "hopsByKind" to SimHopKind.entries.associate { k ->
                        k.jsonName to copies.sumOf { c -> c.hops.count { it.kind == k } }
                    }.filterValues { it > 0 },
                )
            }

    companion object {
        const val ADJACENCY_REFRESH_MS = 5_000L
    }
}
