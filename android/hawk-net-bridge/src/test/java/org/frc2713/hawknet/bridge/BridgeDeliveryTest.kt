package org.frc2713.hawknet.bridge

import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.HawkNetRecord
import org.frc2713.hawknet.RecordTypes
import org.junit.Assert.assertEquals
import org.junit.Test

class BridgeDeliveryTest {
    private val config = DownlinkConfig("https://example.org")
    private val schedule = listOf(DownlinkRecord("a", "{}"), DownlinkRecord("b", "{}"))

    private fun server(withEtag: Boolean = true) = object : BridgeHttpClient {
        override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse =
            if (request.headers["If-None-Match"] == "\"v1\"") {
                BridgeHttpResponse(304)
            } else {
                BridgeHttpResponse(
                    statusCode = 200,
                    headers = if (withEtag) mapOf("ETag" to "\"v1\"") else emptyMap(),
                    body = "[]".toByteArray(),
                )
            }
    }

    @Test
    fun retryAfterPartialPublicationRecoversMissingRecord() = runBlocking {
        val bridge = HawkNetDownlinkBridge(server())
        val published = mutableListOf<String>()
        val failure = IllegalStateException("offline")
        repeat(2) { attempt ->
            try {
                bridge.pullOnce(config, publish = { type, _, _ ->
                    if (type == "b" && attempt == 0) throw failure
                    published += type
                }, parser = { schedule })
            } catch (e: IllegalStateException) {
                if (e !== failure) throw e
            }
        }
        assertEquals(listOf("a", "b"), published)
    }

    @Test
    fun sameEndpointHasIndependentDestinations() = runBlocking {
        for (withEtag in listOf(true, false)) {
            val bridge = HawkNetDownlinkBridge(server(withEtag))
            val counts = listOf("one", "two", "one").map { id ->
                bridge.pullForDestination(id, config, { _, _, _ -> }, { schedule }).publishedCount
            }
            assertEquals(listOf(2, 2, 0), counts)
        }
    }

    @Test
    fun successfulUuidIsOnlyPostedOncePerBatch() = runBlocking {
        var calls = 0
        val bridge = HawkNetUplinkBridge(object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                calls++
                return BridgeHttpResponse(200)
            }
        })
        val match1 = HawkNetRecord(
            uuid = "rec-001",
            channelIdHex = "0123456789abcdef",
            recordType = RecordTypes.MATCH_REPORT,
            jsonPayload = """{"match":1,"team":2713,"score":42}""",
            originPeerId = "aabbccdd",
            hopCount = 1,
            createdAtMs = 1_700_000_000_000L,
            receivedAtMs = 1_700_000_001_000L,
        )
        val result = bridge.uploadRecords(listOf(match1, match1), UplinkConfig(config.endpointUrl))
        assertEquals(1, calls)
        assertEquals(1, result.skippedDuplicateCount)
    }
}
