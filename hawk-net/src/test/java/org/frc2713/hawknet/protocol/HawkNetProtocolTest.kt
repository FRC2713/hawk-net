package org.frc2713.hawknet.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class HawkNetProtocolTest {
    @Test
    fun stateDigestIsDeterministicAndChangesWithRecords() {
        val empty1 = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(emptyList()))
        val empty2 = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(emptyList()))
        assertEquals(empty1, empty2)
        assertEquals(16, empty1.length)

        val d1 = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(listOf("aaa", "bbb")))
        val d2 = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(listOf("aaa", "bbb", "ccc")))
        assertNotEquals(empty1, d1)
        assertNotEquals(d1, d2)
    }

    @Test
    fun serviceDataRoundTrip() {
        val peerId = byteArrayOf(0x1a, 0x2b, 0x3c, 0x4d)
        val digest = HawkNetProtocol.computeStateDigest(listOf("uuid-1"))
        val encoded = HawkNetProtocol.encodeServiceData(peerId, digest)
        assertEquals(12, encoded.size)

        val decoded = HawkNetProtocol.decodeServiceData(encoded)
        assertEquals("1a2b3c4d" to HawkNetProtocol.toHex(digest), decoded)
    }

    @Test
    fun deterministicTieBreaking() {
        assertTrue(HawkNetProtocol.shouldInitiate("f0000001", "0fffffff"))
        assertFalse(HawkNetProtocol.shouldInitiate("0fffffff", "f0000001"))
        assertFalse(HawkNetProtocol.shouldInitiate("12345678", "12345678"))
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
            val frames = FrameCodec.encode(HawkNetMessage.Record(env), transferId = 7, mtu = mtu)
            assertTrue("Expected at least 1 frame for MTU $mtu", frames.isNotEmpty())
            for (f in frames) {
                assertTrue("Frame exceeded ATT payload for MTU $mtu", f.size <= (mtu - 3).coerceIn(20, 512))
            }

            val reassembler = FrameReassembler()
            var result: HawkNetMessage? = null
            for (f in frames) {
                result = reassembler.onFrame(f)
            }
            assertEquals(HawkNetMessage.Record(env), result)
        }
    }

    @Test
    fun manifestAndWantRoundTrip() {
        val uuids = (1..25).map { UUID.randomUUID().toString() }
        val frames = FrameCodec.encode(HawkNetMessage.Manifest(uuids), transferId = 1, mtu = 247)
        val reassembler = FrameReassembler()
        var decoded: HawkNetMessage? = null
        for (f in frames) decoded = reassembler.onFrame(f)
        assertEquals(HawkNetMessage.Manifest(uuids), decoded)

        val doneFrames = FrameCodec.encode(HawkNetMessage.SyncDone, transferId = 2, mtu = 247)
        assertEquals(1, doneFrames.size)
        assertEquals(HawkNetMessage.SyncDone, reassembler.onFrame(doneFrames[0]))
    }
}
