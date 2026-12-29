package org.frc2713.hawknet.protocol

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Runs the language-neutral vectors in the repo's `conformance/vectors/` folder against this library.
 * Every HawkNet implementation (Android, Apple, Windows, third-party) is expected to pass the same files.
 */
class ConformanceVectorsTest {

    private fun cases(file: String): List<JSONObject> {
        val dir = System.getProperty("hawknet.conformanceDir")
            ?: error("hawknet.conformanceDir is not set; run through Gradle")
        val json = JSONObject(File(dir, file).readText())
        val array = json.getJSONArray("cases")
        return (0 until array.length()).map { array.getJSONObject(it) }.also {
            assertTrue("$file has no cases", it.isNotEmpty())
        }
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }

    @Test
    fun stateDigest() {
        for (case in cases("state-digest.json")) {
            val uuids = case.getJSONArray("uuids").strings().sorted()
            assertEquals(
                case.getString("name"),
                case.getString("stateDigest"),
                HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(uuids)),
            )
        }
    }

    @Test
    fun channelDigestAndBucketHashes() {
        for (case in cases("channel-digest.json")) {
            val name = case.getString("name")
            val uuids = case.getJSONArray("uuids").strings()
            assertEquals(name, case.getString("channelDigest"), HawkNetProtocol.toHex(HawkNetProtocol.computeChannelDigest(uuids)))
            val actualBuckets = HawkNetProtocol.computeBucketHashes(uuids).map { "%08x".format(it) }
            assertEquals(name, case.getJSONArray("bucketHashes").strings(), actualBuckets)
        }
    }

    @Test
    fun bucketIndex() {
        for (case in cases("bucket-index.json")) {
            val uuid = case.getString("uuid")
            assertEquals(uuid, case.getInt("bucket"), HawkNetProtocol.bucketForUuid(uuid))
        }
    }

    @Test
    fun serviceDataEncodesAndDecodes() {
        for (case in cases("service-data.json")) {
            val name = case.getString("name")
            val peerId = case.getString("peerId")
            val digest = case.getString("stateDigest")
            val flags = case.getInt("flags")
            val expected = case.getString("serviceData")

            val encoded = HawkNetProtocol.encodeServiceData(
                HawkNetProtocol.fromHex(peerId),
                HawkNetProtocol.fromHex(digest),
                flags,
            )
            assertEquals(name, expected, HawkNetProtocol.toHex(encoded))

            val decoded = HawkNetProtocol.decodeServiceData(HawkNetProtocol.fromHex(expected))
            assertNotNull(name, decoded)
            assertEquals(name, peerId, decoded!!.peerIdHex)
            assertEquals(name, digest, decoded.digestHex)
            assertEquals(name, flags, decoded.flags)
            assertEquals(name, (flags and 0x04) != 0, decoded.isGattOnly)
        }
    }

    @Test
    fun pairwiseHashTieBreak() {
        for (case in cases("tiebreak.json")) {
            val a = case.getString("peerA")
            val b = case.getString("peerB")
            if (case.isNull("initiator")) {
                assertFalse("$a vs $b", HawkNetProtocol.shouldInitiate(a, b))
                assertFalse("$b vs $a", HawkNetProtocol.shouldInitiate(b, a))
            } else {
                val initiator = case.getString("initiator")
                val other = if (initiator == a) b else a
                assertTrue("$initiator should initiate with $other", HawkNetProtocol.shouldInitiate(initiator, other))
                assertFalse("$other should wait for $initiator", HawkNetProtocol.shouldInitiate(other, initiator))
            }
        }
    }

    @Test
    fun recordMessageEncodesAndDecodes() {
        for (case in cases("record-message.json")) {
            val name = case.getString("name")
            val envelope = RecordEnvelope(
                flags = case.getInt("envelopeFlags"),
                channelId = HawkNetProtocol.fromHex(case.getString("channelId")),
                uuid = case.getString("uuid"),
                createdAtMs = case.getLong("createdAtMs"),
                ttlSec = case.getInt("ttlSec"),
                maxHops = case.getInt("maxHops"),
                hopCount = case.getInt("hopCount"),
                payloadBytes = HawkNetProtocol.fromHex(case.getString("payload")),
            )
            val expectedFrames = case.getJSONArray("frames").strings()
            assertEquals(name, case.getString("envelope"), HawkNetProtocol.toHex(envelope.toWireBytes()))
            assertEquals(
                name,
                expectedFrames,
                FrameCodec.encode(HawkNetMessage.Record(envelope), case.getInt("transferId"), case.getInt("mtu"))
                    .map(HawkNetProtocol::toHex),
            )

            val reassembler = FrameReassembler()
            val decoded = expectedFrames.mapNotNull { reassembler.onFrame(HawkNetProtocol.fromHex(it)) }.single()
            assertEquals(name, HawkNetMessage.Record(envelope), decoded)
        }
    }

    @Test
    fun passphraseKdf() {
        for (case in cases("passphrase-kdf.json")) {
            val passphrase = case.getString("passphrase")
            val key = HawkNetCrypto.deriveKeyFromPassphrase(passphrase)
            assertEquals(passphrase, case.getString("keyHex"), HawkNetProtocol.toHex(key))
            assertEquals(passphrase, case.getString("channelIdHex"), HawkNetCrypto.deriveChannelIdHex(key))
        }
    }

    @Test
    fun initiatorWithGattOnlyFlag() {
        for (case in cases("initiator.json")) {
            val a = case.getString("peerA")
            val b = case.getString("peerB")
            val aGattOnly = (case.getInt("flagsA") and HawkNetProtocol.SCAN_FLAG_GATT_ONLY) != 0
            val bGattOnly = (case.getInt("flagsB") and HawkNetProtocol.SCAN_FLAG_GATT_ONLY) != 0
            val aInitiates = HawkNetProtocol.shouldInitiate(a, b, aGattOnly, bGattOnly)
            val bInitiates = HawkNetProtocol.shouldInitiate(b, a, bGattOnly, aGattOnly)
            if (case.isNull("initiator")) {
                assertFalse("$a vs $b", aInitiates)
                assertFalse("$b vs $a", bInitiates)
            } else {
                val initiator = case.getString("initiator")
                assertEquals("$a vs $b", initiator == a, aInitiates)
                assertEquals("$b vs $a", initiator == b, bInitiates)
            }
        }
    }
}
