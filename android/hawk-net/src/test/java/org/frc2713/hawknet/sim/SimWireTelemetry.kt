package org.frc2713.hawknet.sim

import org.frc2713.hawknet.protocol.FrameReassembler
import org.frc2713.hawknet.protocol.HawkNetMessage
import org.frc2713.hawknet.protocol.HawkNetProtocol

/**
 * Wire telemetry with the same surface as `SimulatedMeshBus` (frame counts and bytes by frame type,
 * reassembled messages), built as a [SimObserver] on [SimEvent.FrameSent]. Install with
 * `sim.addObserver(telemetry)`.
 */
internal class SimWireTelemetry : SimObserver {
    private val counts = HashMap<Byte, Int>()
    private val bytes = HashMap<Byte, Long>()
    private val messages = ArrayList<HawkNetMessage>()
    private val reassemblers = HashMap<Pair<Long, Int>, FrameReassembler>()

    val frameCountsByType: Map<Byte, Int> get() = counts.toMap()
    val wireBytesByFrameType: Map<Byte, Long> get() = bytes.toMap()
    val totalWireBytes: Long get() = bytes.values.sum()
    val decodedMessages: List<HawkNetMessage> get() = messages.toList()

    fun reset() {
        counts.clear()
        bytes.clear()
        messages.clear()
    }

    override fun onEvent(event: SimEvent) {
        if (event !is SimEvent.FrameSent) return
        val frame = event.frame
        if (frame.size < HawkNetProtocol.FRAME_HEADER_BYTES) return
        val type = frame[1]
        counts[type] = (counts[type] ?: 0) + 1
        bytes[type] = (bytes[type] ?: 0L) + frame.size
        val reassembler = reassemblers.getOrPut(event.connectionId to event.from) { FrameReassembler(allowAnchors = true) }
        runCatching { reassembler.onFrame(frame) }.getOrNull()?.let { messages.add(it) }
    }
}
