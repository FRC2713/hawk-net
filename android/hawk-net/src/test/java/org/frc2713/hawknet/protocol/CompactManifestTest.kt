package org.frc2713.hawknet.protocol

import org.frc2713.hawknet.engine.RoutingOptions
import org.junit.Assert.*
import org.junit.Test

class CompactManifestTest {
    private val id = "11".repeat(8)
    private val uuid = "03a9d82d-9f94-41d1-b24b-26da2cbafacf"

    @Test
    fun onlyCanonicalUuidTextIsPackedAndIdentityIsExact() {
        val ids = listOf(uuid, uuid.uppercase(), "2713-match", "北", "x".repeat(36))
        val channels = listOf(ChannelManifest.fromUuids(id, true, ids))
        val compact = ManifestCodec.encode(channels, compact = true)
        assertEquals(20, ManifestCodec.encode(channels).size - compact.size)
        assertEquals(channels, ManifestCodec.decode(compact, compact = true))
        assertThrows(IllegalArgumentException::class.java) { ManifestCodec.decode(compact) }
        val single = ManifestCodec.encode(listOf(ChannelManifest.fromUuids(id, true, listOf(uuid))), compact = true)
        assertThrows(IllegalArgumentException::class.java) {
            ManifestCodec.decode(single.copyOf(single.size - 1), compact = true)
        }
    }

    @Test
    fun rawAndCompressedFramesKeepAnchorsBucketsAndCrc() {
        val short = ChannelManifest.fromUuids(id, true, listOf(uuid)).copy(
            anchors = listOf(AnchorGradient(123, 0, 255)),
        )
        val bucketed = ChannelManifest.fromUuids("22".repeat(8), false, List(40) { "r$it" })
        val repeated = ChannelManifest.fromUuids("33".repeat(8), true, List(32) { "x".repeat(50) + it })
        for ((marker, channels) in listOf(listOf(short), listOf(short, bucketed, repeated)).withIndex()) {
            val message = HawkNetMessage.Manifest(channels)
            val frames = FrameCodec.encode(message, 1, 32, compactManifest = true)
            assertEquals(marker, frames.first()[HawkNetProtocol.FRAME_HEADER_BYTES].toInt())
            val receiver = FrameReassembler(allowAnchors = true, compactManifest = true)
            assertEquals(message, frames.mapNotNull(receiver::onFrame).single())
            if (marker == 0) {
                val last = frames.last()
                last[last.lastIndex] = (last.last().toInt() xor 1).toByte()
                assertThrows(IllegalArgumentException::class.java) { frames.forEach { receiver.onFrame(it) } }
            }
        }
    }

    @Test
    fun defaultFramesStayOnV1AndOnlyManifestsChange() {
        assertFalse(RoutingOptions().compactManifest)
        assertEquals("compact-manifest", RoutingOptions.parse("compact-manifest").flagNames())
        val want = HawkNetMessage.Want(listOf(uuid))
        assertArrayEquals(FrameCodec.encode(want, 1, 512).single(), FrameCodec.encode(want, 1, 512, true).single())
        val msg = HawkNetMessage.Manifest(listOf(ChannelManifest.fromUuids(id, true, listOf(uuid))))
        val legacy = FrameCodec.encode(msg, 1, 512).single()
        assertEquals(msg, FrameReassembler().onFrame(legacy))
        assertTrue(FrameCodec.encode(msg, 1, 512, true).single().size < legacy.size)
    }
}
