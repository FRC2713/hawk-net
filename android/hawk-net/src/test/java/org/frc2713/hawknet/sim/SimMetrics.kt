package org.frc2713.hawknet.sim

import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.engine.ManifestReconciler
import org.frc2713.hawknet.engine.MeshLocalStore
import org.frc2713.hawknet.engine.RecordKey
import org.frc2713.hawknet.engine.StoredEnvelope
import org.frc2713.hawknet.protocol.HawkNetProtocol

/**
 * Run metrics, emitted as JSON by [toJson] (schema: `docs/simulation-metrics.md`, version [SCHEMA_VERSION]).
 *
 * Sources, all outside the engine: [SimEvent]s (Sync Sessions, wire frames), the per-Peer [SimStoreTap]
 * (Records entering and leaving each store), and `MeshEngine.stats` / `joinedChannels` / the workload's
 * convergence check sampled every sample interval.
 */
internal class SimMetrics(
    private val relayConfig: RelayBufferConfig = RelayBufferConfig(),
) : SimProbe, SimObserver, SimStoreListener {
    private lateinit var sim: MeshSim

    // Records
    private val origins = HashMap<RecordKey, Int>()
    private val held = HashMap<Int, HashSet<RecordKey>>()
    private val latenciesMs = ArrayList<Long>()
    private val hops = ArrayList<Int>()
    private var relayStores = 0L

    // Relay Buffer
    private var relayEvictions = 0L
    private var relayExpirations = 0L
    private val relaySamples = ArrayList<LongArray>() // [atMs, totalRecords, totalBytes, maxPeerRecords]
    private val peerRelayBytes = ArrayList<Double>() // each Peer's Relay Buffer bytes at each sample

    // Convergence
    private var convergedAtMs: Long? = null
    private var convergedAtEnd = false

    // Sync Sessions
    private class OpenSession(val client: Int, val server: Int, val openedAtMs: Long) {
        var sentRecord = false
        val syncDoneFrom = HashSet<Int>(2)
    }

    /** Per-Peer counter that grows with the Peer index (Peers may be added after [attach]). */
    private class PerPeer {
        var values = IntArray(0)
            private set

        operator fun get(i: Int) = if (i < values.size) values[i] else 0
        fun inc(i: Int) {
            if (i >= values.size) values = values.copyOf(maxOf(i + 1, values.size * 2))
            values[i]++
        }

        fun sum() = values.sum()
        fun toArray(size: Int) = IntArray(size) { get(it) }
    }

    private var completedWithoutRecords = 0
    private val openSessions = HashMap<Long, OpenSession>()
    private val attempts = PerPeer()
    private val connectFailures = PerPeer()
    private val initiated = PerPeer()
    private val accepted = PerPeer()
    private val completed = PerPeer()
    private val incomplete = PerPeer()

    // Radio limits (only a radio model with limits, such as DenseRadioModel, produces these)
    private var connectCapDenials = 0L
    private var scanStartDenials = 0L
    private val sessionDurationsMs = ArrayList<Long>()

    // Wire
    private val framesByType = sortedMapOf<Int, Long>()
    private val bytesByType = sortedMapOf<Int, Long>()
    private var airtimeUs = 0L
    private var advertisementsDelivered = 0L
    private var advertisementsLost = 0L

    override fun attach(sim: MeshSim) {
        this.sim = sim
        sim.addObserver(this)
    }

    /** Store callbacks can arrive while a scenario sets up, before [attach]. */
    private fun epochNowMs() = if (::sim.isInitialized) sim.epochNowMs else MeshSim.EPOCH_MS

    /** A new store for [peerIndex] (first start, or a wipe replacing it): it holds nothing yet. */
    override fun wrapStore(peerIndex: Int, store: MeshLocalStore): MeshLocalStore {
        held.remove(peerIndex)
        return store
    }

    // ---- store tap ----

    override fun onStored(peerIndex: Int, envelope: StoredEnvelope, promoted: Boolean) {
        val key = RecordKey(envelope.channelIdHex, envelope.uuid)
        if (envelope.isRelayBuffer) {
            relayStores++
            return
        }
        held.getOrPut(peerIndex) { HashSet() }.add(key)
        if (!promoted && envelope.hopCount == 0) {
            origins.putIfAbsent(key, peerIndex)
            return
        }
        val arrivedAt = if (promoted) epochNowMs() else envelope.receivedAtMs
        latenciesMs.add(arrivedAt - envelope.createdAtMs)
        hops.add(envelope.hopCount)
    }

    override fun onRemoved(peerIndex: Int, envelope: StoredEnvelope, cause: SimRemovalCause) {
        if (!envelope.isRelayBuffer) {
            held[peerIndex]?.remove(RecordKey(envelope.channelIdHex, envelope.uuid))
            return
        }
        if (cause != SimRemovalCause.DELETED_BY_KEY) return
        val expired = ManifestReconciler.isForeignExpired(
            createdAtMs = envelope.createdAtMs,
            receivedAtMs = envelope.receivedAtMs,
            ttlSec = envelope.ttlSec,
            nowMs = epochNowMs(),
            config = relayConfig,
        )
        if (expired) relayExpirations++ else relayEvictions++
    }

    // ---- events ----

    override fun onEvent(event: SimEvent) {
        when (event) {
            is SimEvent.ConnectAttempt -> attempts.inc(event.client)
            is SimEvent.ConnectFailed -> {
                connectFailures.inc(event.client)
                if (event.reason == DenseRadioModel.CAP_REASON) connectCapDenials++
            }
            is SimEvent.ScanModeChanged -> if (!event.allowed) scanStartDenials++
            is SimEvent.Connected -> {
                initiated.inc(event.client)
                accepted.inc(event.server)
                openSessions[event.connectionId] = OpenSession(event.client, event.server, event.atMs)
            }
            is SimEvent.FrameSent -> {
                val frame = event.frame
                if (frame.size < HawkNetProtocol.FRAME_HEADER_BYTES) return
                val type = frame[1].toInt()
                framesByType.merge(type, 1L, Long::plus)
                bytesByType.merge(type, frame.size.toLong(), Long::plus)
                airtimeUs += estimateGattAirtimeUs(frame.size)
                if (frame[1] == HawkNetProtocol.FRAME_RECORD) openSessions[event.connectionId]?.sentRecord = true
                if (frame[1] == HawkNetProtocol.FRAME_SYNC_DONE) openSessions[event.connectionId]?.syncDoneFrom?.add(event.from)
            }
            is SimEvent.ConnectionClosed -> {
                val session = openSessions.remove(event.connectionId) ?: return
                sessionDurationsMs.add(event.atMs - session.openedAtMs)
                if (session.syncDoneFrom.size == 2 && !session.sentRecord) completedWithoutRecords++
                val counts = if (session.syncDoneFrom.size == 2) completed else incomplete
                counts.inc(session.client)
                counts.inc(session.server)
            }
            is SimEvent.AdvertisementDelivered -> advertisementsDelivered++
            is SimEvent.AdvertisementLost -> advertisementsLost++
            else -> Unit
        }
    }

    // ---- sampling ----

    override fun onSample(sim: MeshSim, plan: SimWorkloadPlan) {
        val converged = plan.isConverged(sim)
        if (converged && convergedAtMs == null) convergedAtMs = sim.nowMs
        convergedAtEnd = converged
        var records = 0L
        var bytes = 0L
        var maxPeer = 0L
        for (peer in sim.peers) {
            val stats = peer.engine.stats.value
            records += stats.relayBufferRecordCount
            bytes += stats.relayBufferBytes
            maxPeer = maxOf(maxPeer, stats.relayBufferRecordCount.toLong())
            peerRelayBytes.add(stats.relayBufferBytes.toDouble())
        }
        relaySamples.add(longArrayOf(sim.nowMs, records, bytes, maxPeer))
    }

    // ---- report ----

    /** Delivered (Peer, Record) pairs per Channel against Channel members at the end of the run. */
    private data class ChannelDelivery(val channelIdHex: String, val records: Int, val members: Int, val expected: Long, val delivered: Long)

    private fun channelDeliveries(): List<ChannelDelivery> {
        val byChannel = origins.entries.groupBy({ it.key.channelIdHex }, { it })
        return byChannel.keys.sorted().map { ch ->
            val records = byChannel.getValue(ch)
            val members = sim.peers.filter { p -> p.engine.joinedChannels.value.any { it.channelIdHex == ch } }.map { it.index }
            val memberSet = members.toHashSet()
            var expected = 0L
            var delivered = 0L
            for ((key, origin) in records) {
                expected += members.size - (if (origin in memberSet) 1 else 0)
                for (m in members) if (m != origin && held[m]?.contains(key) == true) delivered++
            }
            ChannelDelivery(ch, records.size, members.size, expected, delivered)
        }
    }

    fun toJson(run: Map<String, Any?>): String = SimJson.write(toMap(run))

    fun toMap(run: Map<String, Any?>): Map<String, Any?> {
        val channels = channelDeliveries()
        val totalDelivered = channels.sumOf { it.delivered }
        val totalExpected = channels.sumOf { it.expected }
        val totalBytes = bytesByType.values.sum()
        val peerCount = sim.peers.size
        val sessionsPerPeer = IntArray(peerCount) { initiated[it] + accepted[it] }
        val failuresPerPeer = IntArray(peerCount) { connectFailures[it] + incomplete[it] }
        return linkedMapOf(
            "schemaVersion" to SCHEMA_VERSION,
            "run" to run + mapOf(
                "virtualMs" to sim.nowMs,
                "eventCount" to sim.eventCount,
                "traceHash" to sim.traceHash,
            ),
            "delivery" to linkedMapOf(
                "deliveryRatio" to ratio(totalDelivered, totalExpected),
                "channels" to channels.map {
                    linkedMapOf(
                        "channelIdHex" to it.channelIdHex,
                        "records" to it.records,
                        "members" to it.members,
                        "expectedDeliveries" to it.expected,
                        "deliveries" to it.delivered,
                        "deliveryRatio" to ratio(it.delivered, it.expected),
                    )
                },
            ),
            "latency" to linkedMapOf(
                "arrivals" to latenciesMs.size,
                "propagationMs" to percentiles(latenciesMs.map { it.toDouble() }),
                "hops" to percentiles(hops.map { it.toDouble() }),
                "hopHistogram" to hops.groupingBy { it }.eachCount().toSortedMap().mapKeys { it.key.toString() },
            ),
            "convergence" to linkedMapOf(
                "convergedAtMs" to convergedAtMs,
                "convergedAtEnd" to convergedAtEnd,
            ),
            "syncSessions" to linkedMapOf(
                "connectAttempts" to attempts.sum(),
                "connectFailures" to connectFailures.sum(),
                "sessions" to initiated.sum(),
                "completedWithoutRecords" to completedWithoutRecords,
                "completed" to completed.sum() / 2,
                "incomplete" to incomplete.sum() / 2,
                "openAtEnd" to openSessions.size,
                "durationMs" to percentiles(sessionDurationsMs.map { it.toDouble() }),
                "sessionsPerPeer" to percentiles(sessionsPerPeer.map { it.toDouble() }),
                "failuresPerPeer" to percentiles(failuresPerPeer.map { it.toDouble() }),
                "perPeer" to linkedMapOf(
                    "initiated" to initiated.toArray(peerCount),
                    "accepted" to accepted.toArray(peerCount),
                    "completed" to completed.toArray(peerCount),
                    "connectFailures" to connectFailures.toArray(peerCount),
                    "incomplete" to incomplete.toArray(peerCount),
                ),
            ),
            "wire" to linkedMapOf(
                "totalBytes" to totalBytes,
                "byFrameType" to framesByType.keys.associate { t ->
                    frameTypeName(t) to linkedMapOf("frames" to framesByType.getValue(t), "bytes" to bytesByType.getValue(t))
                },
                "bytesPerDeliveredRecord" to if (totalDelivered == 0L) null else totalBytes.toDouble() / totalDelivered,
                "estimatedGattAirtimeMs" to airtimeUs / 1_000.0,
                "advertisementsDelivered" to advertisementsDelivered,
                "advertisementsLost" to advertisementsLost,
            ),
            "radioLimits" to linkedMapOf(
                "connectCapDenials" to connectCapDenials,
                "scanStartDenials" to scanStartDenials,
            ),
            "relayBuffer" to linkedMapOf(
                "stored" to relayStores,
                "evictions" to relayEvictions,
                "expirations" to relayExpirations,
                "maxTotalRecords" to (relaySamples.maxOfOrNull { it[1] } ?: 0L),
                "maxTotalBytes" to (relaySamples.maxOfOrNull { it[2] } ?: 0L),
                "maxPeerRecords" to (relaySamples.maxOfOrNull { it[3] } ?: 0L),
                "peerBytes" to percentiles(peerRelayBytes),
                "timeline" to downsample(relaySamples, MAX_TIMELINE_POINTS).let { points ->
                    linkedMapOf(
                        "atMs" to points.map { it[0] },
                        "records" to points.map { it[1] },
                        "bytes" to points.map { it[2] },
                        "maxPeerRecords" to points.map { it[3] },
                    )
                },
            ),
        )
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_TIMELINE_POINTS = 60

        /** LE 1M PHY: 1 µs per bit. Per LL data PDU: 10 B overhead (preamble, access address, header, CRC). */
        private const val LL_OVERHEAD_BYTES = 10
        private const val LL_MAX_PAYLOAD_BYTES = 251 // Data Length Extension
        private const val L2CAP_ATT_HEADER_BYTES = 7 // 4 L2CAP + 3 ATT write/notify
        private const val IFS_PLUS_EMPTY_ACK_US = 150 + 80 + 150 // T_IFS, empty PDU reply, T_IFS

        /**
         * Rough air time of one HawkNet frame sent as one ATT write/notification on LE 1M PHY with DLE:
         * split into LL PDUs, each with LL overhead plus an inter-frame space and empty acknowledgement.
         * Ignores retransmissions and connection-event scheduling; good for comparing runs, not absolute.
         */
        fun estimateGattAirtimeUs(frameBytes: Int): Long {
            val l2cap = frameBytes + L2CAP_ATT_HEADER_BYTES
            val pdus = (l2cap + LL_MAX_PAYLOAD_BYTES - 1) / LL_MAX_PAYLOAD_BYTES
            val onAirBytes = l2cap + pdus * LL_OVERHEAD_BYTES
            return onAirBytes * 8L + pdus * IFS_PLUS_EMPTY_ACK_US.toLong()
        }

        fun frameTypeName(type: Int): String = when (type.toByte()) {
            HawkNetProtocol.FRAME_MANIFEST -> "MANIFEST"
            HawkNetProtocol.FRAME_WANT -> "WANT"
            HawkNetProtocol.FRAME_RECORD -> "RECORD"
            HawkNetProtocol.FRAME_SYNC_DONE -> "SYNC_DONE"
            HawkNetProtocol.FRAME_BUCKET_REQ -> "BUCKET_REQ"
            HawkNetProtocol.FRAME_BUCKET_UUIDS -> "BUCKET_UUIDS"
            else -> "0x%02x".format(type)
        }

        private fun ratio(num: Long, den: Long): Double? = if (den == 0L) null else num.toDouble() / den

        /** Nearest-rank percentiles; all null when [values] is empty. */
        fun percentiles(values: List<Double>): Map<String, Double?> {
            if (values.isEmpty()) return linkedMapOf("p50" to null, "p90" to null, "p95" to null, "p99" to null, "max" to null, "mean" to null)
            val sorted = values.sorted()
            fun rank(p: Double) = sorted[(kotlin.math.ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)]
            return linkedMapOf(
                "p50" to rank(0.50),
                "p90" to rank(0.90),
                "p95" to rank(0.95),
                "p99" to rank(0.99),
                "max" to sorted.last(),
                "mean" to sorted.sum() / sorted.size,
            )
        }

        private fun <T> downsample(items: List<T>, max: Int): List<T> {
            if (items.size <= max) return items
            val step = (items.size + max - 1) / max
            return items.filterIndexed { i, _ -> i % step == 0 || i == items.size - 1 }
        }
    }
}
