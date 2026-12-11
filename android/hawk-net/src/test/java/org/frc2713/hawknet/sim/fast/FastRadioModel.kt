package org.frc2713.hawknet.sim.fast

import org.frc2713.hawknet.sim.DenseRadioParams
import org.frc2713.hawknet.sim.DenseRadioTelemetry
import java.util.SplittableRandom
import kotlin.math.exp
import kotlin.math.ln

internal sealed interface FastConnectOutcome {
    val latencyMs: Long

    data class Connected(override val latencyMs: Long) : FastConnectOutcome
    data class Failed(override val latencyMs: Long, val reason: String) : FastConnectOutcome
}

/**
 * Radio model for [FastPropagationSim]. Models advertisement collision/delay, GATT connect
 * success/latency/cap, link throughput airtime, mid-session disconnects, and scan-start limits
 * without per-frame wire chunking.
 */
internal interface FastRadioModel {
    fun attach(sim: FastPropagationSim) {}

    fun advertisementDelayMs(from: FastPropagationNode, to: FastPropagationNode, rssi: Int, random: SplittableRandom): Long?

    fun readvertiseIntervalMs(peer: FastPropagationNode): Long

    fun connect(client: FastPropagationNode, server: FastPropagationNode, rssi: Int, random: SplittableRandom): FastConnectOutcome

    fun transferMs(wireBytes: Int): Long

    /** Returns disconnect time in ms from session start if the link drops mid-session, or null. */
    fun midSessionDisconnectAtMs(sessionDurationMs: Long, random: SplittableRandom): Long? = null

    fun allowScanModeChange(peerIndex: Int, nowMs: Long): Boolean = true

    fun onPeerStarted(peerIndex: Int, nowMs: Long) {}
    fun onConnectPendingResolved(clientIndex: Int, serverIndex: Int, connected: Boolean) {}
    fun onSessionClosed(clientIndex: Int, serverIndex: Int) {}
}

internal class FastIdealRadio(
    private val readvertiseIntervalMs: Long = 5_000L,
) : FastRadioModel {
    override fun advertisementDelayMs(
        from: FastPropagationNode,
        to: FastPropagationNode,
        rssi: Int,
        random: SplittableRandom,
    ): Long = 0L

    override fun readvertiseIntervalMs(peer: FastPropagationNode): Long = readvertiseIntervalMs

    override fun connect(
        client: FastPropagationNode,
        server: FastPropagationNode,
        rssi: Int,
        random: SplittableRandom,
    ): FastConnectOutcome = FastConnectOutcome.Connected(0L)

    override fun transferMs(wireBytes: Int): Long = 0L
}

/**
 * Fast implementation of [org.frc2713.hawknet.sim.DenseRadioModel] using the exact same
 * [DenseRadioParams] equations, with O(degree) density caching and O(1) connection-cap tracking.
 */
internal class FastDenseRadio(
    val params: DenseRadioParams = DenseRadioParams(),
) : FastRadioModel {
    var telemetry = DenseRadioTelemetry()
        private set

    private lateinit var sim: FastPropagationSim
    private var activeConnections = IntArray(0)
    private var loadCacheTime = LongArray(0)
    private var loadCacheValue = DoubleArray(0)
    private val scanStarts = HashMap<Int, ArrayDeque<Long>>()
    private val deafUntilMs = HashMap<Int, Long>()

    override fun attach(sim: FastPropagationSim) {
        this.sim = sim
        telemetry = DenseRadioTelemetry()
        scanStarts.clear()
        deafUntilMs.clear()
        ensureCapacity(maxOf(16, sim.peers.size))
    }

    private fun ensureCapacity(size: Int) {
        if (size <= activeConnections.size) return
        val newSize = maxOf(size, activeConnections.size * 2)
        activeConnections = activeConnections.copyOf(newSize)
        val oldLen = loadCacheTime.size
        loadCacheTime = loadCacheTime.copyOf(newSize)
        loadCacheValue = loadCacheValue.copyOf(newSize)
        for (i in oldLen until newSize) loadCacheTime[i] = Long.MIN_VALUE / 2
    }

    override fun onPeerStarted(peerIndex: Int, nowMs: Long) {
        ensureCapacity(peerIndex + 1)
        recordScanStart(peerIndex, nowMs)
    }

    override fun advertisementDelayMs(
        from: FastPropagationNode,
        to: FastPropagationNode,
        rssi: Int,
        random: SplittableRandom,
    ): Long? {
        if (sim.nowMs < (deafUntilMs[to.index] ?: 0L)) {
            telemetry.advertisementsLost++
            return null
        }
        val otherLoad = otherAdvertisersLoad(from, to)
        val pAdv = (1.0 - params.scannerDropProbability) * exp(-2.0 * otherLoad * params.advertisingCollisionWindowMs)
        val pScan = exp(-2.0 * otherLoad * params.scanResponseCollisionWindowMs)
        val p = pAdv * pScan
        val interval = params.advertisingIntervalMs(from.radioMode)
        val phase = random.nextLong(interval)
        for (attempt in 0 until params.advertisingAttemptsPerReport) {
            if (random.nextDouble() < p) {
                telemetry.advertisementsDelivered++
                return attempt * interval + phase
            }
        }
        telemetry.advertisementsLost++
        return null
    }

    private fun otherAdvertisersLoad(from: FastPropagationNode, to: FastPropagationNode): Double {
        ensureCapacity(maxOf(from.index, to.index) + 1)
        val now = sim.nowMs
        val total = if (now - loadCacheTime[to.index] < params.densityRefreshMs) {
            loadCacheValue[to.index]
        } else {
            var sum = 0.0
            val peers = sim.peers
            sim.topology.forEachNeighbor(to.index, peers.size) { neighborIdx, _ ->
                val neighbor = peers[neighborIdx]
                if (neighbor.isStarted) {
                    sum += 1.0 / params.advertisingIntervalMs(neighbor.radioMode)
                }
            }
            loadCacheTime[to.index] = now
            loadCacheValue[to.index] = sum
            sum
        }
        val own = if (from.isStarted && sim.topology.rssi(from.index, to.index) != null) {
            1.0 / params.advertisingIntervalMs(from.radioMode)
        } else {
            0.0
        }
        return (total - own).coerceAtLeast(0.0)
    }

    override fun readvertiseIntervalMs(peer: FastPropagationNode): Long = params.readvertiseIntervalMs

    override fun connect(
        client: FastPropagationNode,
        server: FastPropagationNode,
        rssi: Int,
        random: SplittableRandom,
    ): FastConnectOutcome {
        ensureCapacity(maxOf(client.index, server.index) + 1)
        telemetry.connectAttempts++
        if (activeConnections[client.index] >= params.maxConcurrentConnections ||
            activeConnections[server.index] >= params.maxConcurrentConnections
        ) {
            telemetry.connectCapDenials++
            return FastConnectOutcome.Failed(params.connectCapRejectLatencyMs, CAP_REASON)
        }
        return if (random.nextDouble() < params.connectFailureProbability) {
            telemetry.connectFailures++
            FastConnectOutcome.Failed(params.connectFailureLatencyMs, "radio")
        } else {
            activeConnections[client.index]++
            activeConnections[server.index]++
            val extra = (-ln(1.0 - random.nextDouble()) * params.connectLatencyMeanExtraMs).toLong()
            FastConnectOutcome.Connected(params.connectLatencyMinMs + extra)
        }
    }

    override fun onConnectPendingResolved(clientIndex: Int, serverIndex: Int, connected: Boolean) {
        if (!connected) {
            activeConnections[clientIndex] = (activeConnections[clientIndex] - 1).coerceAtLeast(0)
            activeConnections[serverIndex] = (activeConnections[serverIndex] - 1).coerceAtLeast(0)
        }
    }

    override fun onSessionClosed(clientIndex: Int, serverIndex: Int) {
        activeConnections[clientIndex] = (activeConnections[clientIndex] - 1).coerceAtLeast(0)
        activeConnections[serverIndex] = (activeConnections[serverIndex] - 1).coerceAtLeast(0)
    }

    override fun transferMs(wireBytes: Int): Long {
        if (wireBytes <= 0) return 1L
        return maxOf(1L, (wireBytes * 1_000L + params.sessionThroughputBytesPerSec - 1) / params.sessionThroughputBytesPerSec)
    }

    override fun midSessionDisconnectAtMs(sessionDurationMs: Long, random: SplittableRandom): Long? {
        val mean = params.meanTimeBetweenDisconnectsMs ?: return null
        val after = maxOf(1L, (-ln(1.0 - random.nextDouble()) * mean).toLong())
        return if (after < sessionDurationMs) {
            telemetry.midSessionDisconnects++
            after
        } else {
            null
        }
    }

    override fun allowScanModeChange(peerIndex: Int, nowMs: Long): Boolean {
        val starts = scanStarts.getOrPut(peerIndex) { ArrayDeque() }
        while (starts.isNotEmpty() && starts.first() <= nowMs - params.scanStartWindowMs) starts.removeFirst()
        if (starts.size >= params.maxScanStartsPerWindow) {
            telemetry.scanStartDenials++
            deafUntilMs[peerIndex] = starts.first() + params.scanStartWindowMs
            return false
        }
        recordScanStart(peerIndex, nowMs)
        return true
    }

    private fun recordScanStart(peerIndex: Int, nowMs: Long) {
        scanStarts.getOrPut(peerIndex) { ArrayDeque() }.addLast(nowMs)
        deafUntilMs.remove(peerIndex)
    }

    companion object {
        const val CAP_REASON = "cap"
    }
}
