package org.frc2713.hawknet.sim.fast

import org.frc2713.hawknet.sim.SimJson
import kotlin.math.ceil

/**
 * Lightweight propagation-focused metrics collector for [FastPropagationSim].
 * Tracks delivery latency, hop counts, sync sessions, relay buffer activity, and modeled wire bytes
 * with zero per-event allocations or trace hashing.
 */
internal class FastSimMetrics {
    private val latenciesMs = ArrayList<Long>()
    private val hops = ArrayList<Int>()

    var recordsPublished: Long = 0L
        internal set
    var subscribedDeliveries: Long = 0L
        internal set
    var subscribedRemovals: Int = 0
        internal set
    var relayStores: Long = 0L
        internal set
    var relayEvictions: Long = 0L
        internal set
    var relayExpirations: Long = 0L
        internal set
    var maxRelayBufferBytes: Long = 0L
        internal set

    var advertisementsDelivered: Long = 0L
        internal set
    var advertisementsLost: Long = 0L
        internal set

    var syncAttempts: Long = 0L
        internal set
    var syncCompleted: Long = 0L
        internal set
    var syncConnectFailures: Long = 0L
        internal set
    var syncConnectCapDenials: Long = 0L
        internal set
    var syncIncomplete: Long = 0L
        internal set
    var bucketedSyncChannels: Long = 0L
        internal set
    var modeledWireBytes: Long = 0L
        internal set
    var estimatedAirtimeMs: Long = 0L
        internal set

    private var sessionsPerPeer = IntArray(0)

    internal fun onPublish() {
        recordsPublished++
    }

    internal fun onSubscribedDelivery(latencyMs: Long, hopCount: Int) {
        subscribedDeliveries++
        latenciesMs.add(latencyMs.coerceAtLeast(0L))
        hops.add(hopCount)
    }

    internal fun onRelayStored(peerRelayBytes: Long) {
        relayStores++
        if (peerRelayBytes > maxRelayBufferBytes) maxRelayBufferBytes = peerRelayBytes
    }

    internal fun onRelayEvicted(count: Int) {
        relayEvictions += count
    }

    internal fun onRelayExpired(count: Int) {
        relayExpirations += count
    }

    internal fun onSessionCompleted(clientIndex: Int, serverIndex: Int, wireBytes: Long, transferMs: Long) {
        syncCompleted++
        modeledWireBytes += wireBytes
        estimatedAirtimeMs += transferMs
        incPeerSessions(clientIndex)
        incPeerSessions(serverIndex)
    }

    private fun incPeerSessions(peerIndex: Int) {
        if (peerIndex >= sessionsPerPeer.size) {
            sessionsPerPeer = sessionsPerPeer.copyOf(maxOf(peerIndex + 1, sessionsPerPeer.size * 2))
        }
        sessionsPerPeer[peerIndex]++
    }

    fun toMap(
        runInfo: Map<String, Any?>,
        peerCount: Int,
        deliveryRatio: Double,
        convergedAtMs: Long?,
        processedEvents: Long,
        scenarioMetrics: Map<String, Any?>,
    ): Map<String, Any?> {
        val sortedLatencies = latenciesMs.sorted()
        val sortedHops = hops.sorted()
        val peerSessions = IntArray(peerCount) { i -> if (i < sessionsPerPeer.size) sessionsPerPeer[i] else 0 }.sorted()
        val meanHops = if (sortedHops.isEmpty()) null else sortedHops.sum().toDouble() / sortedHops.size

        return linkedMapOf<String, Any?>(
            "simulator" to "fast-propagation",
            "run" to runInfo,
            "events" to processedEvents,
            "records" to linkedMapOf(
                "published" to recordsPublished,
                "subscribedDeliveries" to subscribedDeliveries,
                "deliveryRatio" to deliveryRatio,
                "convergedAtMs" to convergedAtMs,
                "subscribedRemovals" to subscribedRemovals,
                "latencyMs" to percentileMapLong(sortedLatencies),
                "hops" to (percentileMapInt(sortedHops) + ("mean" to meanHops)),
            ),
            "sessions" to linkedMapOf(
                "attempts" to syncAttempts,
                "completed" to syncCompleted,
                "connectFailures" to syncConnectFailures,
                "connectCapDenials" to syncConnectCapDenials,
                "incomplete" to syncIncomplete,
                "bucketedChannels" to bucketedSyncChannels,
                "perPeer" to percentileMapInt(peerSessions),
            ),
            "wire" to linkedMapOf(
                "modeledBytes" to modeledWireBytes,
                "bytesPerDeliveredRecord" to if (subscribedDeliveries > 0) modeledWireBytes / subscribedDeliveries else null,
                "estimatedAirtimeMs" to estimatedAirtimeMs,
                "advertisementsDelivered" to advertisementsDelivered,
                "advertisementsLost" to advertisementsLost,
            ),
            "relayBuffer" to linkedMapOf(
                "stored" to relayStores,
                "evictions" to relayEvictions,
                "expirations" to relayExpirations,
                "maxPeerBytes" to maxRelayBufferBytes,
            ),
            "scenarioMetrics" to scenarioMetrics,
        )
    }

    fun toJson(
        runInfo: Map<String, Any?>,
        peerCount: Int,
        deliveryRatio: Double,
        convergedAtMs: Long?,
        processedEvents: Long,
        scenarioMetrics: Map<String, Any?>,
    ): String = SimJson.write(
        toMap(runInfo, peerCount, deliveryRatio, convergedAtMs, processedEvents, scenarioMetrics),
    )

    companion object {
        private fun percentileMapLong(sorted: List<Long>): Map<String, Any?> {
            if (sorted.isEmpty()) return mapOf("p50" to null, "p90" to null, "p99" to null, "max" to null)
            return linkedMapOf(
                "p50" to pct(sorted, 0.50),
                "p90" to pct(sorted, 0.90),
                "p99" to pct(sorted, 0.99),
                "max" to sorted.last(),
            )
        }

        private fun percentileMapInt(sorted: List<Int>): Map<String, Any?> {
            if (sorted.isEmpty()) return mapOf("p50" to null, "p90" to null, "p99" to null, "max" to null)
            return linkedMapOf(
                "p50" to pct(sorted, 0.50),
                "p90" to pct(sorted, 0.90),
                "p99" to pct(sorted, 0.99),
                "max" to sorted.last(),
            )
        }

        private fun <T> pct(sorted: List<T>, p: Double): T {
            val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
            return sorted[idx]
        }
    }
}
