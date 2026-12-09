package org.frc2713.hawknet.sim

import java.util.SplittableRandom

/**
 * Radio behaviour behind the transport seam. [MeshSim] asks the model about every advertisement,
 * connection attempt and frame; the model answers with delays or loss. All randomness must come from
 * the `random` argument (the run's `channel` seed stream), never from a model-owned source.
 *
 * Implementations may read live simulator state (for example advertisers in range) through [attach].
 */
internal interface SimChannelModel {
    fun attach(sim: MeshSim) {}

    /** Virtual ms until [to] hears [from]'s advertisement, or null when this advertisement is lost. */
    fun advertisementDelayMs(from: SimPeer, to: SimPeer, rssi: Int, random: SplittableRandom): Long?

    /** How often a started Peer re-broadcasts its current advertisement (scanner refresh). */
    fun readvertiseIntervalMs(peer: SimPeer): Long

    /** Outcome of a GATT connect from [client] to [server], decided when the attempt starts. */
    fun connect(client: SimPeer, server: SimPeer, rssi: Int, random: SplittableRandom): SimConnectOutcome

    /**
     * Air time in virtual ms of one frame on [from] -> [to]. Frames on one direction are serialised:
     * each frame is delivered at `max(now, previousDelivery) + frameTxMs`, in send order.
     */
    fun frameTxMs(from: SimPeer, to: SimPeer, sizeBytes: Int, random: SplittableRandom): Long

    /** Whether [peer] may switch scan mode now (Android scan-start throttle). Denied switches are counted. */
    fun allowScanModeChange(peer: SimPeer, nowMs: Long): Boolean = true
}

internal sealed interface SimConnectOutcome {
    val latencyMs: Long

    data class Connected(override val latencyMs: Long) : SimConnectOutcome
    data class Failed(override val latencyMs: Long, val reason: String) : SimConnectOutcome
}

/** Lossless, zero-latency radio: reproduces the old `SimulatedMeshBus` behaviour on virtual time. */
internal class IdealChannelModel(
    private val readvertiseIntervalMs: Long = 5_000L,
) : SimChannelModel {
    override fun advertisementDelayMs(from: SimPeer, to: SimPeer, rssi: Int, random: SplittableRandom): Long = 0L

    override fun readvertiseIntervalMs(peer: SimPeer): Long = readvertiseIntervalMs

    override fun connect(client: SimPeer, server: SimPeer, rssi: Int, random: SplittableRandom): SimConnectOutcome =
        SimConnectOutcome.Connected(latencyMs = 0L)

    override fun frameTxMs(from: SimPeer, to: SimPeer, sizeBytes: Int, random: SplittableRandom): Long = 0L
}
