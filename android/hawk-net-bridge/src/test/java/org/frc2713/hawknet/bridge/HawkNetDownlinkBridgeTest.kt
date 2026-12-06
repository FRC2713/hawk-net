package org.frc2713.hawknet.bridge

import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class HawkNetDownlinkBridgeTest {

    private data class PublishedItem(
        val recordType: String,
        val jsonPayload: String,
        val uuid: String,
    )

    @Test
    fun tbaDownlinkInjectsScheduleSupportsEtagAndDeduplicatesUnchangedContent() = runBlocking {
        val requests = CopyOnWriteArrayList<BridgeHttpRequest>()
        val responses = ArrayDeque(
            listOf(
                BridgeHttpResponse(
                    statusCode = 200,
                    body = """[{"key":"2026necmp_qm1","match_number":1}]""".toByteArray(),
                    headers = mapOf("ETag" to "\"v1\""),
                ),
                BridgeHttpResponse(
                    statusCode = 304,
                ),
                BridgeHttpResponse(
                    statusCode = 200,
                    body = """[{"key":"2026necmp_qm1","match_number":1}]""".toByteArray(),
                    headers = mapOf("ETag" to "\"v1-reissued\""),
                ),
                BridgeHttpResponse(
                    statusCode = 200,
                    body = """[{"key":"2026necmp_qm1","match_number":1},{"key":"2026necmp_qm2","match_number":2}]""".toByteArray(),
                    headers = mapOf("ETag" to "\"v2\""),
                ),
            ),
        )
        val http = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                requests += request
                return responses.removeFirst()
            }
        }
        val bridge = HawkNetDownlinkBridge(httpClient = http)
        val published = mutableListOf<PublishedItem>()
        val sink: suspend (String, String, String) -> Unit = { type, payload, uuid ->
            published += PublishedItem(type, payload, uuid)
        }

        val config = DownlinkConfig.forTba(
            eventKey = "2026necmp",
            apiKey = "tba-test-key",
        )

        // 1. Initial pull publishes schedule Record
        val first = bridge.pullOnce(config = config, publish = sink)
        assertEquals(200, first.statusCode)
        assertEquals(1, first.fetchedCount)
        assertEquals(1, first.publishedCount)
        assertEquals(0, first.skippedCount)
        assertEquals("GET", requests[0].method)
        assertEquals("https://www.thebluealliance.com/api/v3/event/2026necmp/matches/simple", requests[0].url)
        assertEquals("tba-test-key", requests[0].headers["X-TBA-Auth-Key"])
        assertEquals(1, published.size)
        assertEquals(RecordTypes.SCHEDULE, published[0].recordType)
        assertEquals("""[{"key":"2026necmp_qm1","match_number":1}]""", published[0].jsonPayload)

        // 2. Second pull sends If-None-Match ETag and handles 304 Not Modified cleanly
        val second = bridge.pullOnce(config = config, publish = sink)
        assertEquals(304, second.statusCode)
        assertEquals(0, second.publishedCount)
        assertEquals("\"v1\"", requests[1].headers["If-None-Match"])
        assertEquals(1, published.size)

        // 3. Third pull gets 200 OK with identical JSON body -> skipped as unchanged
        val third = bridge.pullOnce(config = config, publish = sink)
        assertEquals(200, third.statusCode)
        assertEquals(1, third.fetchedCount)
        assertEquals(0, third.publishedCount)
        assertEquals(1, third.skippedCount)
        assertEquals(1, published.size)

        // 4. Fourth pull gets updated schedule -> publishes new Record with a new UUID
        val fourth = bridge.pullOnce(config = config, publish = sink)
        assertEquals(200, fourth.statusCode)
        assertEquals(1, fourth.fetchedCount)
        assertEquals(1, fourth.publishedCount)
        assertEquals(2, published.size)
        assertNotEquals(published[0].uuid, published[1].uuid)
    }

    @Test
    fun downlinkSupportsCustomMultiRecordParserAndIgnoresHttpErrors() = runBlocking {
        var fail = false
        val http = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                return if (fail) {
                    BridgeHttpResponse(statusCode = 500, body = "server error".toByteArray())
                } else {
                    BridgeHttpResponse(
                        statusCode = 200,
                        body = """[{"scout":"Alice","match":1},{"scout":"Bob","match":2}]""".toByteArray(),
                    )
                }
            }
        }
        val bridge = HawkNetDownlinkBridge(httpClient = http)
        val published = mutableListOf<PublishedItem>()
        val config = DownlinkConfig(
            endpointUrl = "https://pit.team2713.org/assignments.json",
            defaultRecordType = RecordTypes.ASSIGNMENT,
        )

        val parser: (String) -> List<DownlinkRecord> = { body ->
            val arr = JSONArray(body)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                DownlinkRecord(
                    recordType = RecordTypes.ASSIGNMENT,
                    jsonPayload = obj.toString(),
                    uuid = "assign-${obj.getInt("match")}",
                )
            }
        }

        val okResult = bridge.pullOnce(
            config = config,
            publish = { type, payload, uuid -> published += PublishedItem(type, payload, uuid) },
            parser = parser,
        )
        assertEquals(200, okResult.statusCode)
        assertEquals(2, okResult.fetchedCount)
        assertEquals(2, okResult.publishedCount)
        assertEquals(listOf("assign-1", "assign-2"), published.map { it.uuid })

        fail = true
        val errResult = bridge.pullOnce(
            config = config,
            publish = { type, payload, uuid -> published += PublishedItem(type, payload, uuid) },
            parser = parser,
        )
        assertEquals(500, errResult.statusCode)
        assertEquals(0, errResult.publishedCount)
        assertEquals(2, published.size)
    }

    @Test
    fun dedupFingerprintsAreBoundedPerEndpointWithLruEviction() = runBlocking {
        var body = ""
        val http = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse =
                BridgeHttpResponse(statusCode = 200, body = body.toByteArray())
        }
        val bridge = HawkNetDownlinkBridge(httpClient = http, maxFingerprintsPerEndpoint = 2)
        val published = mutableListOf<String>()
        val sink: suspend (String, String, String) -> Unit = { _, payload, _ -> published += payload }
        val config = DownlinkConfig(endpointUrl = "https://example.org/assignments")

        suspend fun pull(payload: String): DownlinkResult {
            body = payload
            return bridge.pullOnce(config = config, publish = sink)
        }

        assertEquals(1, pull("""{"v":"a"}""").publishedCount)
        assertEquals(1, pull("""{"v":"b"}""").publishedCount)
        assertEquals(1, pull("""{"v":"a"}""").skippedCount) // refreshes "a"
        assertEquals(1, pull("""{"v":"c"}""").publishedCount) // evicts least-recent "b"
        assertEquals(1, pull("""{"v":"a"}""").skippedCount)
        assertEquals(1, pull("""{"v":"b"}""").publishedCount) // forgotten -> republished
        assertEquals(listOf("""{"v":"a"}""", """{"v":"b"}""", """{"v":"c"}""", """{"v":"b"}"""), published)
    }
}
