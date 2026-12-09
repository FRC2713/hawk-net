package org.frc2713.hawknet.bridge

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.RecordTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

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

    @Test
    fun defaultParserChunksLargeTbaMatchArrayUnder32KbLimit() = runBlocking {
        // Build a realistic 100-match TBA /matches/simple payload (~55 KB > 32,768 B)
        val matches = JSONArray()
        for (i in 1..100) {
            matches.put(
                JSONObject().apply {
                    put("key", "2026mawor_qm$i")
                    put("comp_level", "qm")
                    put("match_number", i)
                    put("set_number", 1)
                    put("time", 1774000000L + i * 420L)
                    put("predicted_time", 1774000060L + i * 420L)
                    put("actual_time", 1774000120L + i * 420L)
                    put("winning_alliance", if (i % 2 == 0) "red" else "blue")
                    put(
                        "alliances",
                        JSONObject().apply {
                            put(
                                "red",
                                JSONObject().apply {
                                    put("score", 80 + (i % 50))
                                    put("team_keys", JSONArray(listOf("frc2713", "frc125", "frc195")))
                                    put("dq_team_keys", JSONArray())
                                    put("surrogate_team_keys", JSONArray())
                                },
                            )
                            put(
                                "blue",
                                JSONObject().apply {
                                    put("score", 75 + (i % 45))
                                    put("team_keys", JSONArray(listOf("frc254", "frc1678", "frc2056")))
                                    put("dq_team_keys", JSONArray())
                                    put("surrogate_team_keys", JSONArray())
                                },
                            )
                        },
                    )
                },
            )
        }
        val rawBody = matches.toString()
        assertTrue("Expected test TBA payload > 32 KB, was ${rawBody.toByteArray().size}", rawBody.toByteArray().size > 32_768)

        val http = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse =
                BridgeHttpResponse(statusCode = 200, body = rawBody.toByteArray(Charsets.UTF_8))
        }
        val bridge = HawkNetDownlinkBridge(httpClient = http)
        val published = mutableListOf<PublishedItem>()
        val config = DownlinkConfig.forTba(eventKey = "2026mawor", apiKey = "tba-test-key")

        // Call pullOnce with NO custom parser (the documented TBA recipe)
        val first = bridge.pullOnce(
            config = config,
            publish = { type, payload, uuid -> published += PublishedItem(type, payload, uuid) },
        )

        assertEquals(200, first.statusCode)
        assertTrue("Expected multiple chunks, got ${published.size}", published.size >= 2)
        assertEquals(published.size, first.publishedCount)
        assertEquals(0, first.skippedCount)

        val reassembledKeys = mutableListOf<String>()
        for (item in published) {
            assertEquals(RecordTypes.SCHEDULE, item.recordType)
            val bytes = item.jsonPayload.toByteArray(Charsets.UTF_8).size
            assertTrue("Chunk exceeded 32,768 bytes: $bytes", bytes <= HawkNetDownlinkBridge.DEFAULT_MAX_RECORD_JSON_BYTES)
            val chunkArr = JSONArray(item.jsonPayload)
            assertTrue(chunkArr.length() > 0)
            for (j in 0 until chunkArr.length()) {
                reassembledKeys += chunkArr.getJSONObject(j).getString("key")
            }
        }
        assertEquals((1..100).map { "2026mawor_qm$it" }, reassembledKeys)

        // Second pull with identical payload skips all chunks via deduplication
        val second = bridge.pullOnce(
            config = config,
            publish = { type, payload, uuid -> published += PublishedItem(type, payload, uuid) },
        )
        assertEquals(0, second.publishedCount)
        assertEquals(first.publishedCount, second.skippedCount)
    }

    @Test
    fun tbaMatchesParserRejectsSingleElementExceedingLimit() {
        val oversizedElement = JSONObject().put("blob", "x".repeat(120)).toString()
        val parser = HawkNetDownlinkBridge.tbaMatchesParser(maxPayloadBytes = 64)
        assertThrows(IllegalArgumentException::class.java) {
            parser("[$oversizedElement]")
        }
    }

    @Test
    fun startPollingCatchesNonCancellationExceptionsAndContinues() = runBlocking {
        val attempt = AtomicInteger(0)
        val http = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse =
                BridgeHttpResponse(
                    statusCode = 200,
                    body = """{"seq":${attempt.incrementAndGet()}}""".toByteArray(),
                )
        }
        val bridge = HawkNetDownlinkBridge(httpClient = http)
        val published = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<Throwable>()
        val config = DownlinkConfig(endpointUrl = "https://example.org/schedule")

        val job = bridge.startPolling(
            scope = this,
            config = config,
            intervalMs = 20L,
            publish = { _, payload, _ ->
                if (payload.contains("\"seq\":1")) {
                    throw IllegalArgumentException("jsonPayload exceeds 32768 bytes")
                }
                published += payload
            },
            onError = { err -> errors += err },
        )

        val deadline = System.currentTimeMillis() + 2_000L
        while (published.isEmpty() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        job.cancel()
        job.join()

        assertEquals(1, errors.size)
        assertTrue(errors[0] is IllegalArgumentException)
        assertTrue("Expected polling to continue and publish after error", published.any { it.contains("\"seq\":2") })
    }

    @Test
    fun downlinkRethrowsCancellationAndExposesErrorDiagnostics() = runBlocking {
        val cancellingHttp = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
        }
        val cancelBridge = HawkNetDownlinkBridge(httpClient = cancellingHttp)
        var caughtCancel = false
        try {
            cancelBridge.pullOnce(
                config = DownlinkConfig(endpointUrl = "https://example.org/schedule"),
                publish = { _, _, _ -> },
            )
        } catch (_: kotlinx.coroutines.CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must be rethrown", caughtCancel)

        var step = 0
        val errorHttp = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                step++
                if (step == 1) throw java.io.IOException("timeout")
                return BridgeHttpResponse(statusCode = 403, body = "invalid api key".toByteArray())
            }
        }
        val bridge = HawkNetDownlinkBridge(httpClient = errorHttp)
        val config = DownlinkConfig(endpointUrl = "https://example.org/schedule")

        val r1 = bridge.pullOnce(config = config, publish = { _, _, _ -> })
        assertEquals(-1, r1.statusCode)
        assertTrue(r1.lastError is java.io.IOException)

        val r2 = bridge.pullOnce(config = config, publish = { _, _, _ -> })
        assertEquals(403, r2.statusCode)
        assertEquals("invalid api key", r2.errorBody)
    }
}
