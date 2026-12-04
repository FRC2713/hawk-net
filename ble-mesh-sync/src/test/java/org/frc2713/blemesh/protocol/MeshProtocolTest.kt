package org.frc2713.blemesh.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class MeshProtocolTest {
    @Test
    fun stateDigestIsDeterministicAndChangesWithRecords() {
        val empty1 = MeshProtocol.toHex(MeshProtocol.computeStateDigest(emptyList()))
        val empty2 = MeshProtocol.toHex(MeshProtocol.computeStateDigest(emptyList()))
        assertEquals(empty1, empty2)
        assertEquals(16, empty1.length)

        val d1 = MeshProtocol.toHex(MeshProtocol.computeStateDigest(listOf("aaa", "bbb")))
        val d2 = MeshProtocol.toHex(MeshProtocol.computeStateDigest(listOf("aaa", "bbb", "ccc")))
        assertNotEquals(empty1, d1)
        assertNotEquals(d1, d2)
    }

    @Test
    fun serviceDataRoundTrip() {
        val peerId = byteArrayOf(0x1a, 0x2b, 0x3c, 0x4d)
        val digest = MeshProtocol.computeStateDigest(listOf("uuid-1"))
        val encoded = MeshProtocol.encodeServiceData(peerId, digest)
        assertEquals(12, encoded.size)

        val decoded = MeshProtocol.decodeServiceData(encoded)
        assertEquals("1a2b3c4d" to MeshProtocol.toHex(digest), decoded)
    }

    @Test
    fun deterministicTieBreaking() {
        assertTrue(MeshProtocol.shouldInitiate("f0000001", "0fffffff"))
        assertFalse(MeshProtocol.shouldInitiate("0fffffff", "f0000001"))
        assertFalse(MeshProtocol.shouldInitiate("12345678", "12345678"))
    }

    @Test
    fun chunkedRecordRoundTripAcrossSmallAndLargeMtu() {
        val bigJson = "{\"uuid\":\"${UUID.randomUUID()}\",\"notes\":\"${"x".repeat(4000)}\"}"
        val env = RecordEnvelope(
            uuid = "11111111-2222-3333-4444-555555555555",
            recordType = "super_scout_note",
            originPeerId = "a1b2c3d4",
            hopCount = 2,
            createdAtMs = 1764730000000L,
            jsonPayload = bigJson,
        )

        for (mtu in listOf(23, 185, 517)) {
            val frames = FrameCodec.encode(MeshMessage.Record(env), transferId = 7, mtu = mtu)
            assertTrue("Expected at least 1 frame for MTU $mtu", frames.isNotEmpty())
            for (f in frames) {
                assertTrue("Frame exceeded ATT payload for MTU $mtu", f.size <= (mtu - 3).coerceIn(20, 512))
            }

            val reassembler = FrameReassembler()
            var result: MeshMessage? = null
            for (f in frames) {
                result = reassembler.onFrame(f)
            }
            assertEquals(MeshMessage.Record(env), result)
        }
    }

    @Test
    fun manifestAndWantRoundTrip() {
        val uuids = (1..25).map { UUID.randomUUID().toString() }
        val frames = FrameCodec.encode(MeshMessage.Manifest(uuids), transferId = 1, mtu = 247)
        val reassembler = FrameReassembler()
        var decoded: MeshMessage? = null
        for (f in frames) decoded = reassembler.onFrame(f)
        assertEquals(MeshMessage.Manifest(uuids), decoded)

        val doneFrames = FrameCodec.encode(MeshMessage.SyncDone, transferId = 2, mtu = 247)
        assertEquals(1, doneFrames.size)
        assertEquals(MeshMessage.SyncDone, reassembler.onFrame(doneFrames[0]))
    }
}
