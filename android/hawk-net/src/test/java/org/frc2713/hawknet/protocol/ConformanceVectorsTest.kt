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
