package org.frc2713.hawknet.protocol

import org.frc2713.hawknet.engine.RoutingOptions
import org.junit.Assert.*
import org.junit.Test

class CompactWantTest {
    private val id = "03a9d82d-9f94-41d1-b24b-26da2cbafacf"

    @Test
    fun roundTripsEmptyPackedMixedAndCompressedAcrossFrames() {
        for (ids in listOf(emptyList(), listOf(id), listOf(id, id.uppercase(), "北", "x".repeat(64), id),
            List(200) { "team-2713-match-$it" })) {
            val message = HawkNetMessage.Want(ids)
            val frames = FrameCodec.encode(message, 1, 23, compactWant = true)
            val receiver = FrameReassembler(compactWant = true)
            assertEquals(message, frames.mapNotNull(receiver::onFrame).single())
            if (ids.size <= 1) {
                val legacy = FrameCodec.encode(message, 1, 23)
                assertTrue(frames.sumOf { it.size } < legacy.sumOf { it.size })
                assertEquals(message, legacy.mapNotNull(FrameReassembler()::onFrame).single())
            }
        }
    }

    @Test
    fun indexedWantPreservesOrderAndFallsBackForBucketIds() {
        val channels = listOf(
            ChannelManifest.fromUuids("11".repeat(8), true, listOf("first", id)),
            ChannelManifest.fromUuids("22".repeat(8), false, listOf("last")),
        )
        for (ids in listOf(emptyList(), listOf("last", id, "first", id), listOf("from-bucket", id))) {
            val message = HawkNetMessage.Want(ids)
            val frame = FrameCodec.encode(message, 1, 512, compactWant = true, remoteManifest = channels).single()
            assertEquals("from-bucket" !in ids, frame[HawkNetProtocol.FRAME_HEADER_BYTES].toInt() == 2)
            val receiver = FrameReassembler(compactWant = true) { channels }
            assertEquals(message, receiver.onFrame(frame))
            if ("last" in ids) {
                val wrong = FrameReassembler(compactWant = true) { channels.take(1) }
                assertThrows(IllegalArgumentException::class.java) { wrong.onFrame(frame) }
            }
        }
    }

    @Test
    fun flagsAreIndependentAndCorruptionIsRejected() {
        assertEquals("none", RoutingOptions().flagNames())
        val options = RoutingOptions.parse("compact-want,coalesce-sync")
        assertEquals(options, RoutingOptions.parse(options.flagNames()))
        assertFalse(options.compactManifest)
        val frame = FrameCodec.encode(HawkNetMessage.Want(listOf(id)), 1, 512, compactWant = true).single()
        frame[frame.lastIndex] = (frame.last().toInt() xor 1).toByte()
        assertThrows(IllegalArgumentException::class.java) { FrameReassembler(compactWant = true).onFrame(frame) }
    }
}
