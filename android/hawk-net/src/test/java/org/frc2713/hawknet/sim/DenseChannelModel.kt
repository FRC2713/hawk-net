package org.frc2713.hawknet.sim

import java.util.SplittableRandom
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Density-aware BLE radio. Advertisements collide more as advertisers crowd in, GATT connects fail and
 * take time, each Peer has a connection cap, links have finite throughput and drop mid-session, and scan
 * starts are rate limited. All parameters live in [params]; see [DenseChannelParams.SOURCES].
 *
 * One instance can serve several runs: [attach] resets its state and [telemetry].
 */
internal class DenseChannelModel(
    val params: DenseChannelParams = DenseChannelParams(),
) : SimChannelModel {
    var telemetry = DenseChannelTelemetry()
        private set

    private lateinit var sim: MeshSim

    /** Per receiver: (virtual ms counted at, Σ window/interval over every started advertiser in range). */
    private val loadCache = HashMap<Int, Pair<Long, Double>>()

    /** Connects the model accepted that have not yet become links or failed: (client, server). */
    private val pendingConnects = ArrayList<Pair<Int, Int>>()

    /** Per Peer: virtual ms of each scan start inside the current window, oldest first. */
    private val scanStarts = HashMap<Int, ArrayDeque<Long>>()

    /** Per Peer: virtual ms until which a throttled scanner is not scanning. */
    private val deafUntilMs = HashMap<Int, Long>()

    override fun attach(sim: MeshSim) {
        this.sim = sim
        telemetry = DenseChannelTelemetry()
        loadCache.clear()
        pendingConnects.clear()
        scanStarts.clear()
        deafUntilMs.clear()
        sim.addObserver { event ->
            when (event) {
                is SimEvent.PeerStarted -> recordScanStart(event.peer, event.atMs)
                is SimEvent.Connected -> {
                    pendingConnects.remove(event.client to event.server)
                    scheduleDisconnect(event.connectionId)
                }
                is SimEvent.ConnectFailed -> if (event.server != null) pendingConnects.remove(event.client to event.server)
                else -> Unit
            }
        }
    }

    // ---- advertisements ----

    /** Probability that one advertising packet from [from] reaches [to]'s scanner (collisions + scanner drop). */
    fun advertisingPacketDeliveryProbability(from: SimPeer, to: SimPeer): Double =
        (1.0 - params.scannerDropProbability) * exp(-2.0 * otherAdvertisersLoad(from, to) * params.advertisingCollisionWindowMs)

    /** Probability that the scan request and the scan response carrying the service data both get through. */
    fun scanResponseDeliveryProbability(from: SimPeer, to: SimPeer): Double =
        exp(-2.0 * otherAdvertisersLoad(from, to) * params.scanResponseCollisionWindowMs)

    /** Probability that [to] hears one of [from]'s advertising events within [DenseChannelParams.advertisingAttemptsPerReport]. */
    fun advertisementDeliveryProbability(from: SimPeer, to: SimPeer): Double =
        1.0 - (1.0 - eventSuccessProbability(from, to)).pow(params.advertisingAttemptsPerReport)

    private fun eventSuccessProbability(from: SimPeer, to: SimPeer): Double =
        advertisingPacketDeliveryProbability(from, to) * scanResponseDeliveryProbability(from, to)

    override fun advertisementDelayMs(from: SimPeer, to: SimPeer, rssi: Int, random: SplittableRandom): Long? {
        if (sim.nowMs < (deafUntilMs[to.index] ?: 0L)) {
            telemetry.advertisementsLost++
            return null
        }
        val p = eventSuccessProbability(from, to)
        val interval = params.advertisingIntervalMs(from.transport.currentRadioMode)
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

    /** Σ (1 / interval) over started advertisers in range of [to], other than [to] and [from]. Units: 1/ms. */
    private fun otherAdvertisersLoad(from: SimPeer, to: SimPeer): Double {
        val now = sim.nowMs
        val cached = loadCache[to.index]
        val total = if (cached != null && now - cached.first < params.densityRefreshMs) {
            cached.second
        } else {
            var sum = 0.0
            for (other in sim.peers) {
                if (other === to || !other.transport.isStarted) continue
                if (sim.topology.rssi(other, to) == null) continue
                sum += 1.0 / params.advertisingIntervalMs(other.transport.currentRadioMode)
            }
            loadCache[to.index] = now to sum
            sum
        }
        val own = if (from.transport.isStarted && sim.topology.rssi(from, to) != null) {
            1.0 / params.advertisingIntervalMs(from.transport.currentRadioMode)
        } else {
            0.0
        }
        return (total - own).coerceAtLeast(0.0)
    }

    override fun readvertiseIntervalMs(peer: SimPeer): Long = params.readvertiseIntervalMs

    // ---- connections ----

    override fun connect(client: SimPeer, server: SimPeer, rssi: Int, random: SplittableRandom): SimConnectOutcome {
        telemetry.connectAttempts++
        if (connectionsOf(client) >= params.maxConcurrentConnections || connectionsOf(server) >= params.maxConcurrentConnections) {
            telemetry.connectCapDenials++
            return SimConnectOutcome.Failed(params.connectCapRejectLatencyMs, CAP_REASON)
        }
        return if (random.nextDouble() < params.connectFailureProbability) {
            telemetry.connectFailures++
            SimConnectOutcome.Failed(params.connectFailureLatencyMs, "radio")
        } else {
            val extra = (-ln(1.0 - random.nextDouble()) * params.connectLatencyMeanExtraMs).toLong()
            pendingConnects.add(client.index to server.index)
            SimConnectOutcome.Connected(params.connectLatencyMinMs + extra)
        }
    }

    /** Open links plus accepted, still pending connects that involve [peer] in either role. */
    private fun connectionsOf(peer: SimPeer): Int =
        sim.openLinks.count { it.client === peer || it.server === peer } +
            pendingConnects.count { it.first == peer.index || it.second == peer.index }

    private fun scheduleDisconnect(connectionId: Long) {
        val mean = params.meanTimeBetweenDisconnectsMs ?: return
        val after = maxOf(1L, (-ln(1.0 - sim.channelRandom.nextDouble()) * mean).toLong())
        sim.loop.schedule(after) {
            val link = sim.openLinks.firstOrNull { it.id == connectionId } ?: return@schedule
            telemetry.midSessionDisconnects++
            link.sever()
        }
    }

    // ---- scanning ----

    /** A scan-mode switch is a scan stop + start on Android, so it counts against the scan-start limit. */
    override fun allowScanModeChange(peer: SimPeer, nowMs: Long): Boolean {
        val starts = scanStarts.getOrPut(peer.index) { ArrayDeque() }
        while (starts.isNotEmpty() && starts.first() <= nowMs - params.scanStartWindowMs) starts.removeFirst()
        if (starts.size >= params.maxScanStartsPerWindow) {
            telemetry.scanStartDenials++
            // The stop went through but the start was refused: deaf until the window frees a start.
            deafUntilMs[peer.index] = starts.first() + params.scanStartWindowMs
            return false
        }
        recordScanStart(peer.index, nowMs)
        return true
    }

    private fun recordScanStart(peer: Int, nowMs: Long) {
        scanStarts.getOrPut(peer) { ArrayDeque() }.addLast(nowMs)
        deafUntilMs.remove(peer)
    }

    override fun frameTxMs(from: SimPeer, to: SimPeer, sizeBytes: Int, random: SplittableRandom): Long =
        maxOf(1L, (sizeBytes * 1_000L + params.sessionThroughputBytesPerSec - 1) / params.sessionThroughputBytesPerSec)

    companion object {
        /** [SimEvent.ConnectFailed.reason] of a connect refused by the connection cap. */
        const val CAP_REASON = "cap"
    }
}

/** What [DenseChannelModel] did during one run. */
internal class DenseChannelTelemetry {
    var advertisementsDelivered = 0L
        internal set
    var advertisementsLost = 0L
        internal set
    var connectAttempts = 0L
        internal set

    /** Connects that failed for radio reasons ([DenseChannelParams.connectFailureProbability]). */
    var connectFailures = 0L
        internal set

    /** Connects refused because client or server was at [DenseChannelParams.maxConcurrentConnections]. */
    var connectCapDenials = 0L
        internal set
    var midSessionDisconnects = 0L
        internal set

    /** Scan starts refused by the scan-start rate limit. */
    var scanStartDenials = 0L
        internal set
}
