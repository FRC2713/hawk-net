package org.frc2713.hawknet.sim

import org.frc2713.hawknet.protocol.HawkNetProtocol
import java.security.MessageDigest

/** Everything the simulator does, in the order it happens. [atMs] is virtual ms since the run started. */
internal sealed class SimEvent {
    abstract val atMs: Long

    /** Canonical one-line form fed to the trace hash. Must not include wall time or log text. */
    abstract fun traceLine(): String

    data class PeerStarted(override val atMs: Long, val peer: Int) : SimEvent() {
        override fun traceLine() = "$atMs start $peer"
    }

    data class PeerStopped(override val atMs: Long, val peer: Int) : SimEvent() {
        override fun traceLine() = "$atMs stop $peer"
    }

    data class AdvertisementDelivered(
        override val atMs: Long,
        val from: Int,
        val to: Int,
        val rssi: Int,
        val serviceDataHex: String,
    ) : SimEvent() {
        override fun traceLine() = "$atMs ad $from>$to $rssi $serviceDataHex"
    }

    data class AdvertisementLost(override val atMs: Long, val from: Int, val to: Int) : SimEvent() {
        override fun traceLine() = "$atMs adlost $from>$to"
    }

    data class ConnectAttempt(override val atMs: Long, val client: Int, val server: Int?) : SimEvent() {
        override fun traceLine() = "$atMs connect? $client>$server"
    }

    data class Connected(override val atMs: Long, val connectionId: Long, val client: Int, val server: Int) : SimEvent() {
        override fun traceLine() = "$atMs connected #$connectionId $client>$server"
    }

    data class ConnectFailed(override val atMs: Long, val client: Int, val server: Int?, val reason: String) : SimEvent() {
        override fun traceLine() = "$atMs connectfail $client>$server $reason"
    }

    /** A frame handed to the radio. [frame] is a private copy: observers may keep it. */
    class FrameSent(
        override val atMs: Long,
        val connectionId: Long,
        val from: Int,
        val to: Int,
        val frame: ByteArray,
    ) : SimEvent() {
        val frameType: Byte get() = if (frame.size > 1) frame[1] else 0
        override fun traceLine() = "$atMs sent #$connectionId $from>$to t$frameType ${frame.size}"
    }

    /** A frame handed to the receiving Peer. [frame] is the same private copy [FrameSent] carried. */
    class FrameDelivered(
        override val atMs: Long,
        val connectionId: Long,
        val from: Int,
        val to: Int,
        val frame: ByteArray,
    ) : SimEvent() {
        val frameType: Byte get() = if (frame.size > 1) frame[1] else 0
        val size: Int get() = frame.size
        override fun traceLine() = "$atMs recv #$connectionId $from>$to t$frameType $size"
    }

    data class FrameDropped(override val atMs: Long, val connectionId: Long, val from: Int, val to: Int, val size: Int) :
        SimEvent() {
        override fun traceLine() = "$atMs drop #$connectionId $from>$to $size"
    }

    data class ConnectionClosed(override val atMs: Long, val connectionId: Long, val by: Int) : SimEvent() {
        override fun traceLine() = "$atMs closed #$connectionId by $by"
    }

    data class RadioModeChanged(override val atMs: Long, val peer: Int, val mode: String) : SimEvent() {
        override fun traceLine() = "$atMs radio $peer $mode"
    }

    data class ScanModeChanged(override val atMs: Long, val peer: Int, val mode: String, val allowed: Boolean) : SimEvent() {
        override fun traceLine() = "$atMs scan $peer $mode $allowed"
    }

    /** A scenario or fault action scheduled through [MeshSim.schedule]. */
    data class Action(override val atMs: Long, val label: String) : SimEvent() {
        override fun traceLine() = "$atMs action $label"
    }
}

/** Telemetry / trace hook. Called synchronously on the simulator thread for every [SimEvent]. */
internal fun interface SimObserver {
    fun onEvent(event: SimEvent)
}

/** Ordered SHA-256 over every event's [SimEvent.traceLine]. Same seed + same commit -> same hash. */
internal class SimTraceHasher : SimObserver {
    private val sha = MessageDigest.getInstance("SHA-256")
    var eventCount = 0L
        private set

    override fun onEvent(event: SimEvent) {
        sha.update(event.traceLine().toByteArray(Charsets.UTF_8))
        sha.update('\n'.code.toByte())
        eventCount++
    }

    /** Hash of the trace so far. Does not reset the running hash. */
    fun hashHex(): String = HawkNetProtocol.toHex((sha.clone() as MessageDigest).digest())
}
