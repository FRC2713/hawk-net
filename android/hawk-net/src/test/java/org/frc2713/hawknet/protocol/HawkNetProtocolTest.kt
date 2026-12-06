package org.frc2713.hawknet.protocol

import org.frc2713.hawknet.incompressiblePad
import org.frc2713.hawknet.RelayWillingness
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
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
    fun serviceDataRoundTripsAllRelayWillingnessLevelsWithoutTouchingVersionOrReservedBits() {
        val peerId = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val digest = HawkNetProtocol.computeStateDigest(listOf("uuid-willingness"))

        val expectedWireValues = listOf(
            RelayWillingness.MINIMAL to 0,
            RelayWillingness.NORMAL to 1,
            RelayWillingness.PREFERRED to 2,
            RelayWillingness.BACKBONE to 3,
        )

        for ((willingness, wireValue) in expectedWireValues) {
            assertEquals(wireValue, willingness.wireValue)

            // Default reserved bits (2..3 = 0)
            val encodedDefault = HawkNetProtocol.encodeServiceData(
                peerIdBytes = peerId,
                stateDigest = digest,
                flags = HawkNetProtocol.encodeScanFlags(willingness),
            )
            assertEquals(12, encodedDefault.size)
            assertEquals(((1 shl 4) or wireValue).toByte(), encodedDefault[0])

            val decodedDefault = HawkNetProtocol.decodeServiceData(encodedDefault)!!
            assertEquals(HawkNetProtocol.PROTOCOL_VERSION, decodedDefault.protocolVersion)
            assertEquals(wireValue, decodedDefault.flags)
            assertEquals(willingness, decodedDefault.relayWillingness)

            // GATT-only (bit 2) plus reserved bit 3 are preserved and do not affect willingness decoding
            val flagsWithReserved = HawkNetProtocol.encodeScanFlags(willingness, gattOnly = true, reservedFlags = 0x08)
            val encodedReserved = HawkNetProtocol.encodeServiceData(
                peerIdBytes = peerId,
                stateDigest = digest,
                flags = flagsWithReserved,
            )
            assertEquals(((1 shl 4) or 0x0C or wireValue).toByte(), encodedReserved[0])

            val decodedReserved = HawkNetProtocol.decodeServiceData(encodedReserved)!!
            assertEquals(HawkNetProtocol.PROTOCOL_VERSION, decodedReserved.protocolVersion)
            assertEquals(0x0C or wireValue, decodedReserved.flags)
            assertEquals(willingness, decodedReserved.relayWillingness)
            assertTrue(decodedReserved.isGattOnly)
            assertFalse(decodedDefault.isGattOnly)
        }
    }

    @Test
    fun pairwiseHashTieBreakingMatchesKnownSha256TestVectors() {
        // SHA-256(00000001 || 00000002)[0] = 0x0f -> bit 0 is 1 -> higher Peer ID (00000002) initiates
        assertTrue(HawkNetProtocol.shouldInitiate("00000002", "00000001"))
        assertFalse(HawkNetProtocol.shouldInitiate("00000001", "00000002"))

        // SHA-256(0fffffff || f0000001)[0] = 0xa4 -> bit 0 is 0 -> lower Peer ID (0fffffff) initiates
        assertTrue(HawkNetProtocol.shouldInitiate("0fffffff", "f0000001"))
        assertFalse(HawkNetProtocol.shouldInitiate("f0000001", "0fffffff"))

        // Anti-reflexive: identical Peer IDs never initiate
        assertFalse(HawkNetProtocol.shouldInitiate("12345678", "12345678"))
        assertFalse(HawkNetProtocol.shouldInitiate("a1b2c3d4", "A1B2C3D4"))
    }

    @Test
    fun pairwiseHashTieBreakingIsSymmetricAndAntiReflexiveAcrossManyPeerIds() {
        val rng = Random(2713L)
        val peerIds = LinkedHashSet<String>(256)
        while (peerIds.size < 256) {
            val bytes = ByteArray(HawkNetProtocol.PEER_ID_BYTES)
            rng.nextBytes(bytes)
            peerIds.add(HawkNetProtocol.toHex(bytes))
        }
        val list = peerIds.toList()

        for (i in list.indices) {
            assertFalse("Peer must never initiate with itself", HawkNetProtocol.shouldInitiate(list[i], list[i]))
            for (j in i + 1 until list.size) {
                val aToB = HawkNetProtocol.shouldInitiate(list[i], list[j])
                val bToA = HawkNetProtocol.shouldInitiate(list[j], list[i])
                assertTrue(
                    "Exactly one Peer must initiate on edge (${list[i]}, ${list[j]})",
                    aToB xor bToA,
                )
            }
        }
    }

    @Test
    fun pairwiseHashTieBreakingDistributesOutDegreeAcrossClique() {
        val rng = Random(27132026L)
        val cliqueSize = 64
        val peerIds = LinkedHashSet<String>(cliqueSize)
        while (peerIds.size < cliqueSize) {
            val bytes = ByteArray(HawkNetProtocol.PEER_ID_BYTES)
            rng.nextBytes(bytes)
            peerIds.add(HawkNetProtocol.toHex(bytes))
        }
        val peers = peerIds.toList().sorted()
        val outDegrees = IntArray(cliqueSize)
        var higherInitiatesCount = 0
        var totalEdges = 0

        for (i in peers.indices) {
            for (j in i + 1 until peers.size) {
                totalEdges++
                if (HawkNetProtocol.shouldInitiate(peers[i], peers[j])) {
                    outDegrees[i]++
                } else {
                    outDegrees[j]++
                    higherInitiatesCount++
                }
            }
        }

        val maxPossible = cliqueSize - 1
        for (i in peers.indices) {
            assertTrue(
                "Peer ${peers[i]} out-degree ${outDegrees[i]} should be > 0",
                outDegrees[i] > 0,
            )
            assertTrue(
                "Peer ${peers[i]} out-degree ${outDegrees[i]} should be < $maxPossible",
                outDegrees[i] < maxPossible,
            )
            // Expected mean is 31.5, stddev ~3.97; every Peer in a 64-Peer clique should be well balanced.
            assertTrue(
                "Peer ${peers[i]} out-degree ${outDegrees[i]} outside balanced range [15, 48]",
                outDegrees[i] in 15..48,
            )
        }
        val higherFraction = higherInitiatesCount.toDouble() / totalEdges
        assertTrue(
            "Higher-ID initiation fraction $higherFraction should be near 0.5",
            higherFraction in 0.45..0.55,
        )
    }

    @Test
    fun binaryEnvelopeRoundTripAndChunkedTransferAcrossSmallAndLargeMtu() {
        val key = HawkNetCrypto.generateChannelKey()
        val channelId = HawkNetCrypto.deriveChannelId(key)
        val bigJson = "{\"uuid\":\"${UUID.randomUUID()}\",\"notes\":\"${incompressiblePad(4000)}\"}"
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
        val chSubscribed = ChannelManifest.fromUuids(
            channelIdHex = "0102030405060708",
            isSubscribed = true,
            uuids = (1..10).map { UUID.randomUUID().toString() },
        )
        val chSubscribedEmpty = ChannelManifest.fromUuids(
            channelIdHex = "aabbccddeeff0011",
            isSubscribed = true,
            uuids = emptyList(),
        )
        val chRelaying = ChannelManifest.fromUuids(
            channelIdHex = "fedcba9876543210",
            isSubscribed = false,
            uuids = (1..5).map { UUID.randomUUID().toString() },
        )
        val chBucketed = ChannelManifest.fromUuids(
            channelIdHex = "1122334455667788",
            isSubscribed = true,
            uuids = (1..40).map { "aaaaaaaa-0000-0000-0000-${"%012d".format(it)}" },
        )
        assertFalse(chSubscribed.isBucketed)
        assertFalse(chSubscribedEmpty.isBucketed)
        assertFalse(chRelaying.isBucketed)
        assertTrue(chBucketed.isBucketed)
        assertEquals(HawkNetProtocol.MANIFEST_BUCKET_COUNT, chBucketed.bucketHashes.size)
        assertTrue(chBucketed.uuids.isEmpty())

        val manifest = HawkNetMessage.Manifest(listOf(chSubscribed, chSubscribedEmpty, chRelaying, chBucketed))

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

    @Test
    fun bucketedManifestBinaryLayoutAndBoundaryAt32Records() {
        val uuids32 = (1..32).map { "bbbbbbbb-0000-0000-0000-${"%012d".format(it)}" }
        val inlineAt32 = ChannelManifest.fromUuids("0102030405060708", isSubscribed = true, uuids = uuids32)
        assertFalse("32 records must remain inline", inlineAt32.isBucketed)
        assertEquals(32, inlineAt32.uuids.size)

        val uuids33 = uuids32 + "bbbbbbbb-0000-0000-0000-000000000033"
        val bucketedAt33 = ChannelManifest.fromUuids("0102030405060708", isSubscribed = true, uuids = uuids33)
        assertTrue("33 records must switch to bucketed mode", bucketedAt33.isBucketed)
        assertTrue(bucketedAt33.uuids.isEmpty())

        // Exact raw wire size for 1 bucketed channel:
        // 2B count + 8B channelId + 1B flags + 1B minHops + 1B encounterScore + 8B digest + 64B buckets = 85 bytes
        val rawBucketed = ManifestCodec.encode(listOf(bucketedAt33))
        assertEquals(2 + 8 + 1 + 2 + 8 + 64, rawBucketed.size)
        // flags byte at offset 2 + 8 = 10: bit 0 (isSubscribed=1) | bit 1 (isBucketed=1) = 0x03
        assertEquals(0x03.toByte(), rawBucketed[10])
        // Subscribed channel gradient at offsets 11..12: minHopsToSubscriber=0, encounterScore=255
        assertEquals(0x00.toByte(), rawBucketed[11])
        assertEquals(0xFF.toByte(), rawBucketed[12])
        assertEquals(listOf(bucketedAt33), ManifestCodec.decode(rawBucketed))

        // Foreign bucketed channel has flags = 0x02 (isSubscribed=0, isBucketed=1), unknown gradient (255, 0)
        val foreignBucketed = ChannelManifest.fromUuids("fedcba9876543210", isSubscribed = false, uuids = uuids33)
        val rawForeign = ManifestCodec.encode(listOf(foreignBucketed))
        assertEquals(0x02.toByte(), rawForeign[10])
        assertEquals(0xFF.toByte(), rawForeign[11])
        assertEquals(0x00.toByte(), rawForeign[12])
        assertEquals(listOf(foreignBucketed), ManifestCodec.decode(rawForeign))
    }

    @Test
    fun manifestBinaryCodecRoundTripsMinHopsAndEncounterScore() {
        val subscribed = ChannelManifest.fromUuids(
            channelIdHex = "0102030405060708",
            isSubscribed = true,
            uuids = listOf("11111111-0000-0000-0000-000000000001"),
        )
        val directEncounter = ChannelManifest.fromUuids(
            channelIdHex = "1122334455667788",
            isSubscribed = false,
            uuids = emptyList(),
            minHopsToSubscriber = 1,
            encounterScore = 191,
        )
        val transitiveBucketed = ChannelManifest.fromUuids(
            channelIdHex = "8877665544332211",
            isSubscribed = false,
            uuids = (1..35).map { "aaaaaaaa-0000-0000-0000-${"%012d".format(it)}" },
            minHopsToSubscriber = 3,
            encounterScore = 72,
        )
        val unknownGradient = ChannelManifest.fromUuids(
            channelIdHex = "fedcba9876543210",
            isSubscribed = false,
            uuids = listOf("22222222-0000-0000-0000-000000000002"),
            minHopsToSubscriber = HawkNetProtocol.UNKNOWN_HOPS,
            encounterScore = 0,
        )

        val entries = listOf(subscribed, directEncounter, transitiveBucketed, unknownGradient)
        val raw = ManifestCodec.encode(entries)
        val decodedRaw = ManifestCodec.decode(raw)
        assertEquals(entries, decodedRaw)
        assertEquals(0, decodedRaw[0].minHopsToSubscriber)
        assertEquals(255, decodedRaw[0].encounterScore)
        assertEquals(1, decodedRaw[1].minHopsToSubscriber)
        assertEquals(191, decodedRaw[1].encounterScore)
        assertEquals(3, decodedRaw[2].minHopsToSubscriber)
        assertEquals(72, decodedRaw[2].encounterScore)
        assertEquals(255, decodedRaw[3].minHopsToSubscriber)
        assertEquals(0, decodedRaw[3].encounterScore)

        // Frame-level round-trip over MTU 23 and MTU 247
        val msg = HawkNetMessage.Manifest(entries)
        for (mtu in listOf(23, 247)) {
            val frames = FrameCodec.encode(msg, transferId = 42, mtu = mtu)
            val reassembler = FrameReassembler()
            var decoded: HawkNetMessage? = null
            for (f in frames) decoded = reassembler.onFrame(f)
            assertEquals(msg, decoded)
        }
    }

    @Test
    fun bucketReqAndBucketUuidsFrameRoundTrip() {
        val reqMsg = HawkNetMessage.BucketReq(
            listOf(
                ChannelBucketRequest(channelIdHex = "0102030405060708", bucketBitmask = 0x0005),
                ChannelBucketRequest(channelIdHex = "fedcba9876543210", bucketBitmask = HawkNetProtocol.ALL_BUCKETS_MASK),
            ),
        )
        // Raw wire size: 2B channelCount + 2 * (8B channelId + 2B uint16 mask) = 22 bytes
        val rawReq = BucketCodec.encodeRequest(reqMsg.requests)
        assertEquals(2 + 2 * (8 + 2), rawReq.size)
        assertEquals(reqMsg.requests, BucketCodec.decodeRequest(rawReq))

        for (mtu in listOf(23, 247)) {
            val frames = FrameCodec.encode(reqMsg, transferId = 10, mtu = mtu)
            assertEquals(HawkNetProtocol.FRAME_BUCKET_REQ, frames[0][1])
            val reassembler = FrameReassembler()
            var decoded: HawkNetMessage? = null
            for (f in frames) decoded = reassembler.onFrame(f)
            assertEquals(reqMsg, decoded)
        }

        val uuidsMsg = HawkNetMessage.BucketUuids(
            listOf(
                ChannelBucketUuids(
                    channelIdHex = "0102030405060708",
                    uuids = (1..12).map { "cccccccc-0000-0000-0000-${"%012d".format(it)}" },
                ),
                ChannelBucketUuids(
                    channelIdHex = "fedcba9876543210",
                    uuids = emptyList(),
                ),
            ),
        )
        val rawUuids = BucketCodec.encodeUuids(uuidsMsg.channels)
        assertEquals(uuidsMsg.channels, BucketCodec.decodeUuids(rawUuids))

        for (mtu in listOf(23, 247)) {
            val frames = FrameCodec.encode(uuidsMsg, transferId = 11, mtu = mtu)
            assertEquals(HawkNetProtocol.FRAME_BUCKET_UUIDS, frames[0][1])
            val reassembler = FrameReassembler()
            var decoded: HawkNetMessage? = null
            for (f in frames) decoded = reassembler.onFrame(f)
            assertEquals(uuidsMsg, decoded)
        }
    }

    @Test
    fun channelDigestAndBucketHashesAreDeterministicAndClockIndependent() {
        // Empty channel digest is first 8 bytes of SHA-256("") = e3b0c44298fc1c14
        val emptyChannelDigest = HawkNetProtocol.toHex(HawkNetProtocol.computeChannelDigest(emptyList()))
        assertEquals("e3b0c44298fc1c14", emptyChannelDigest)

        // Empty bucket hash is first 4 bytes of SHA-256("") = 0xe3b0c442
        val emptyBuckets = HawkNetProtocol.computeBucketHashes(emptyList())
        assertEquals(HawkNetProtocol.MANIFEST_BUCKET_COUNT, emptyBuckets.size)
        val expectedEmptyBucketHash = 0xe3b0c442.toInt()
        for (h in emptyBuckets) {
            assertEquals(expectedEmptyBucketHash, h)
        }

        // Order-independence: channelDigest and bucketHashes depend only on the UUID set
        val uuids = listOf(
            "00000000-0000-0000-0000-000000000003",
            "00000000-0000-0000-0000-000000000001",
            "00000000-0000-0000-0000-000000000002",
        )
        assertArrayEquals(
            HawkNetProtocol.computeChannelDigest(uuids),
            HawkNetProtocol.computeChannelDigest(uuids.reversed()),
        )
        assertEquals(
            HawkNetProtocol.computeBucketHashes(uuids),
            HawkNetProtocol.computeBucketHashes(uuids.reversed()),
        )

        // Every UUID maps to a bucket in 0..15 and changes only its own bucket hash
        val singleUuid = "11111111-2222-3333-4444-555555555555"
        val bucketIdx = HawkNetProtocol.bucketForUuid(singleUuid)
        assertTrue("Bucket index $bucketIdx must be in 0..15", bucketIdx in 0..15)
        val singleBuckets = HawkNetProtocol.computeBucketHashes(listOf(singleUuid))
        for (i in 0 until HawkNetProtocol.MANIFEST_BUCKET_COUNT) {
            if (i == bucketIdx) {
                assertNotEquals(expectedEmptyBucketHash, singleBuckets[i])
            } else {
                assertEquals(expectedEmptyBucketHash, singleBuckets[i])
            }
        }
    }

    @Test
    fun recordFrameBodyIsCrcPlusRawEnvelopeWithoutGzip() {
        val key = HawkNetCrypto.generateChannelKey()
        val env = HawkNetCrypto.sealEnvelope(
            keyBytes = key,
            uuid = "33333333-2222-3333-4444-555555555555",
            channelId = HawkNetCrypto.deriveChannelId(key),
            createdAtMs = 1764730000000L,
            plaintext = RecordPlaintext("match_report", "a1b2c3d4", """{"team_number":2713}"""),
        )
        val frames = FrameCodec.encode(HawkNetMessage.Record(env), transferId = 1, mtu = 517)
        assertEquals(1, frames.size)
        val body = frames[0].copyOfRange(HawkNetProtocol.FRAME_HEADER_BYTES, frames[0].size)
        val wire = env.toWireBytes()
        assertEquals(4 + wire.size, body.size)
        assertArrayEquals(wire, body.copyOfRange(4, body.size))
        assertEquals(HawkNetProtocol.crc32(wire), java.nio.ByteBuffer.wrap(body, 0, 4).int)

        // A corrupted body byte must fail the CRC check rather than decode.
        val corrupted = frames[0].copyOf().apply { this[size - 1] = (this[size - 1].toInt() xor 0x01).toByte() }
        try {
            FrameReassembler().onFrame(corrupted)
            throw AssertionError("Expected CRC32 mismatch")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("CRC32"))
        }
    }

    @Test
    fun frameReassemblerBoundsInFlightTransfersAndEvictsOldest() {
        val reassembler = FrameReassembler()
        val manifests = (0 until 20).map { i ->
            FrameCodec.encode(HawkNetMessage.Want((0 until 50).map { "uuid-$i-$it" }), transferId = i, mtu = 23)
        }
        manifests.forEach { frames ->
            assertTrue(frames.size > 1)
            assertNull(reassembler.onFrame(frames[0]))
        }
        assertEquals(HawkNetProtocol.MAX_IN_FLIGHT_TRANSFERS, reassembler.inFlightCount)

        // The most recent transfer still completes; the evicted oldest one cannot.
        val newest = manifests.last()
        var result: HawkNetMessage? = null
        for (f in newest.drop(1)) result = reassembler.onFrame(f)
        assertEquals(HawkNetMessage.Want((0 until 50).map { "uuid-19-$it" }), result)

        var oldestResult: HawkNetMessage? = null
        for (f in manifests.first().drop(1)) oldestResult = reassembler.onFrame(f)
        assertNull(oldestResult)
    }

    @Test
    fun frameReassemblerDropsTransfersExceedingBodyCap() {
        val reassembler = FrameReassembler()
        val chunk = ByteArray(504)
        val totalChunks = HawkNetProtocol.MAX_REASSEMBLED_BODY_BYTES / chunk.size + 2
        var dropped = false
        for (i in 0 until totalChunks) {
            val frame = ByteArray(HawkNetProtocol.FRAME_HEADER_BYTES + chunk.size)
            java.nio.ByteBuffer.wrap(frame)
                .put(HawkNetProtocol.PROTOCOL_VERSION.toByte())
                .put(HawkNetProtocol.FRAME_WANT)
                .putShort(9)
                .putShort(i.toShort())
                .putShort(totalChunks.toShort())
            assertNull(reassembler.onFrame(frame))
            if (reassembler.inFlightCount == 0) {
                dropped = true
                break
            }
        }
        assertTrue("Oversized transfer must be dropped once it exceeds the body cap", dropped)
    }

    @Test
    fun hexHelpersRoundTripMixedCaseAndRejectGarbage() {
        val bytes = byteArrayOf(0x00, 0x7F, 0x80.toByte(), 0xFF.toByte(), 0x2A)
        assertEquals("007f80ff2a", HawkNetProtocol.toHex(bytes))
        assertEquals("80ff", HawkNetProtocol.toHex(bytes, 2, 2))
        assertArrayEquals(bytes, HawkNetProtocol.fromHex("007F80fF2a"))
        try {
            HawkNetProtocol.fromHex("zz")
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun beaconReadResponseServesSameBytesAsServiceDataAndHonorsOffset() {
        val beacon = HawkNetProtocol.encodeServiceData(
            peerIdBytes = HawkNetProtocol.fromHex("a1b2c3d4"),
            stateDigest = HawkNetProtocol.computeStateDigest(listOf("uuid-1")),
            flags = HawkNetProtocol.encodeScanFlags(RelayWillingness.NORMAL, gattOnly = true),
        )
        assertArrayEquals(beacon, HawkNetProtocol.beaconReadResponse(beacon, 0))
        assertArrayEquals(beacon.copyOfRange(5, 12), HawkNetProtocol.beaconReadResponse(beacon, 5))
        assertArrayEquals(ByteArray(0), HawkNetProtocol.beaconReadResponse(beacon, 12))
        assertNull(HawkNetProtocol.beaconReadResponse(beacon, 13))
        assertNull(HawkNetProtocol.beaconReadResponse(beacon, -1))
        assertEquals(0x15, beacon[0].toInt() and 0xFF)
    }

    @Test
    fun gattOnlyPeerInitiatesRegardlessOfPairwiseHash() {
        // Pairwise-Hash alone picks 00000002 for this pair.
        assertTrue(HawkNetProtocol.shouldInitiate("00000002", "00000001"))
        assertFalse(HawkNetProtocol.shouldInitiate("00000001", "00000002"))

        // 00000001 is GATT-only, 00000002 is not: the GATT-only Peer initiates.
        assertTrue(HawkNetProtocol.shouldInitiate("00000001", "00000002", localGattOnly = true, remoteGattOnly = false))
        assertFalse(HawkNetProtocol.shouldInitiate("00000002", "00000001", localGattOnly = false, remoteGattOnly = true))

        // Both GATT-only: Pairwise-Hash again.
        assertTrue(HawkNetProtocol.shouldInitiate("00000002", "00000001", localGattOnly = true, remoteGattOnly = true))
        assertFalse(HawkNetProtocol.shouldInitiate("00000001", "00000002", localGattOnly = true, remoteGattOnly = true))

        // Never with ourselves.
        assertFalse(HawkNetProtocol.shouldInitiate("00000001", "00000001", localGattOnly = true, remoteGattOnly = false))
    }
}
