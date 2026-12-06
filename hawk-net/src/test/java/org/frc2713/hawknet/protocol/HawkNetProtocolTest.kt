package org.frc2713.hawknet.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class HawkNetProtocolTest {
    @Test
    fun stateDigestIsDeterministic7BytesAndChangesWithRecords() {
        val empty1 = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(emptyList()))
        val empty2 = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(emptyList()))
        assertEquals(empty1, empty2)
        assertEquals(14, empty1.length) // 7 bytes = 14 hex chars

        val d1 = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(listOf("aaa", "bbb")))
        val d2 = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(listOf("aaa", "bbb", "ccc")))
        assertNotEquals(empty1, d1)
        assertNotEquals(d1, d2)
    }

    @Test
    fun v1ServiceData12ByteRoundTripAndVersionRejection() {
        val peerId = byteArrayOf(0x1a, 0x2b, 0x3c, 0x4d)
        val digest = HawkNetProtocol.computeStateDigest(listOf("uuid-1"))
        val encoded = HawkNetProtocol.encodeServiceData(peerId, digest, flags = 0x05)
        assertEquals(12, encoded.size)
        // Byte 0: high nibble = protocolVersion (1), low nibble = flags (5) -> 0x15
        assertEquals(0x15.toByte(), encoded[0])

        val decoded = HawkNetProtocol.decodeServiceData(encoded)
        assertEquals(
            ServiceData(
                protocolVersion = HawkNetProtocol.PROTOCOL_VERSION,
                flags = 0x05,
                peerIdHex = "1a2b3c4d",
                digestHex = HawkNetProtocol.toHex(digest),
            ),
            decoded,
        )

        // Wrong protocol version (e.g. v0 or v2) is rejected
        val v0 = encoded.copyOf().apply { this[0] = 0x00 }
        val v2 = encoded.copyOf().apply { this[0] = 0x20 }
        assertNull(HawkNetProtocol.decodeServiceData(v0))
        assertNull(HawkNetProtocol.decodeServiceData(v2))
        assertNull(HawkNetProtocol.decodeServiceData(encoded.copyOf(11)))
    }

    @Test
    fun deterministicTieBreaking() {
        assertTrue(HawkNetProtocol.shouldInitiate("f0000001", "0fffffff"))
        assertFalse(HawkNetProtocol.shouldInitiate("0fffffff", "f0000001"))
        assertFalse(HawkNetProtocol.shouldInitiate("12345678", "12345678"))
    }

    @Test
    fun binaryEnvelopeRoundTripAndChunkedTransferAcrossSmallAndLargeMtu() {
        val key = HawkNetCrypto.generateChannelKey()
        val channelId = HawkNetCrypto.deriveChannelId(key)
        val bigJson = "{\"uuid\":\"${UUID.randomUUID()}\",\"notes\":\"${"x".repeat(4000)}\"}"
        val env = HawkNetCrypto.sealEnvelope(
            keyBytes = key,
            uuid = "11111111-2222-3333-4444-555555555555",
            channelId = channelId,
            createdAtMs = 1764730000000L,
            ttlSec = HawkNetProtocol.DEFAULT_TTL_SEC,
            maxHops = HawkNetProtocol.DEFAULT_MAX_HOPS,
            plaintext = RecordPlaintext(
                recordType = "super_scout_note",
                originPeerId = "a1b2c3d4",
                jsonPayload = bigJson,
            ),
        ).copy(hopCount = 2)

        // Direct binary round-trip
        val wireBytes = env.toWireBytes()
        val parsed = RecordEnvelope.fromWireBytes(wireBytes)
        assertEquals(env, parsed)
        assertArrayEquals(env.aadBytes(), parsed.aadBytes())

        // Chunked frame round-trip across MTU 23, 185, 517
        for (mtu in listOf(23, 185, 517)) {
            val frames = FrameCodec.encode(HawkNetMessage.Record(env), transferId = 7, mtu = mtu)
            assertTrue("Expected at least 1 frame for MTU $mtu", frames.isNotEmpty())
            for (f in frames) {
                assertTrue("Frame exceeded ATT payload for MTU $mtu", f.size <= (mtu - 3).coerceIn(20, 512))
                assertEquals(
                    "First byte of every v1 frame must be protocolVersion",
                    HawkNetProtocol.PROTOCOL_VERSION.toByte(),
                    f[0],
                )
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
    fun frameReassemblerRejectsUnsupportedProtocolVersion() {
        val doneFrames = FrameCodec.encode(HawkNetMessage.SyncDone, transferId = 2, mtu = 247)
        val tampered = doneFrames[0].copyOf().apply { this[0] = 0x02 }
        assertNull(FrameReassembler().onFrame(tampered))
    }

    @Test
    fun manifestAndWantRoundTrip() {
        val chSubscribed = ChannelManifest(
            channelIdHex = "0102030405060708",
            isSubscribed = true,
            uuids = (1..10).map { UUID.randomUUID().toString() },
        )
        val chSubscribedEmpty = ChannelManifest(
            channelIdHex = "aabbccddeeff0011",
            isSubscribed = true,
            uuids = emptyList(),
        )
        val chRelaying = ChannelManifest(
            channelIdHex = "fedcba9876543210",
            isSubscribed = false,
            uuids = (1..5).map { UUID.randomUUID().toString() },
        )
        val manifest = HawkNetMessage.Manifest(listOf(chSubscribed, chSubscribedEmpty, chRelaying))

        for (mtu in listOf(23, 247)) {
            val frames = FrameCodec.encode(manifest, transferId = 1, mtu = mtu)
            val reassembler = FrameReassembler()
            var decoded: HawkNetMessage? = null
            for (f in frames) decoded = reassembler.onFrame(f)
            assertEquals(manifest, decoded)
        }

        val wantUuids = (1..15).map { UUID.randomUUID().toString() }
        val wantFrames = FrameCodec.encode(HawkNetMessage.Want(wantUuids), transferId = 2, mtu = 247)
        val wantReassembler = FrameReassembler()
        var decodedWant: HawkNetMessage? = null
        for (f in wantFrames) decodedWant = wantReassembler.onFrame(f)
        assertEquals(HawkNetMessage.Want(wantUuids), decodedWant)

        val doneFrames = FrameCodec.encode(HawkNetMessage.SyncDone, transferId = 3, mtu = 247)
        assertEquals(1, doneFrames.size)
        assertEquals(HawkNetMessage.SyncDone, FrameReassembler().onFrame(doneFrames[0]))
    }
}
