package org.frc2713.hawknet.bridge

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.HawkNetEnvelope
import org.frc2713.hawknet.HawkNetRecord
import org.frc2713.hawknet.RecordTypes
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class HawkNetUplinkBridgeTest {

    @Test
    fun decryptedUplinkDeduplicatesByUuidRetriesOnFailureAndFiltersRecordTypes() = runBlocking {
        val requests = CopyOnWriteArrayList<BridgeHttpRequest>()
        var failNext = false
        val http = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                requests += request
                return if (failNext) {
                    failNext = false
                    BridgeHttpResponse(statusCode = 503, body = "unavailable".toByteArray())
                } else {
                    BridgeHttpResponse(statusCode = 200, body = """{"ok":true}""".toByteArray())
                }
            }
        }
        val uploadedStore = InMemoryUploadedRecordStore()
        val bridge = HawkNetUplinkBridge(httpClient = http, uploadedStore = uploadedStore)

        val config = UplinkConfig(
            endpointUrl = "https://scouting.team2713.org/api/webhook",
            headers = mapOf("Authorization" to "Bearer secret-token"),
            recordTypes = setOf(RecordTypes.MATCH_REPORT),
        )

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
        val heartbeat = HawkNetRecord(
            uuid = "rec-hb",
            channelIdHex = "0123456789abcdef",
            recordType = RecordTypes.HEARTBEAT,
            jsonPayload = """{"battery":88}""",
            originPeerId = "aabbccdd",
            hopCount = 0,
            createdAtMs = 1_700_000_002_000L,
            receivedAtMs = 1_700_000_002_000L,
        )
        val match2 = HawkNetRecord(
            uuid = "rec-002",
            channelIdHex = "0123456789abcdef",
            recordType = RecordTypes.MATCH_REPORT,
            jsonPayload = """{"match":2,"team":2713,"score":55}""",
            originPeerId = "11223344",
            hopCount = 0,
            createdAtMs = 1_700_000_003_000L,
            receivedAtMs = 1_700_000_003_500L,
        )

        // First upload: match1 succeeds, heartbeat is filtered out
        val r1 = bridge.uploadRecords(listOf(match1, heartbeat), config)
        assertEquals(1, r1.uploadedCount)
        assertEquals(0, r1.skippedDuplicateCount)
        assertEquals(0, r1.failedCount)
        assertEquals(1, requests.size)

        val req1 = requests[0]
        assertEquals("POST", req1.method)
        assertEquals("https://scouting.team2713.org/api/webhook", req1.url)
        assertEquals("Bearer secret-token", req1.headers["Authorization"])
        assertEquals("application/json; charset=utf-8", req1.headers["Content-Type"])
        val json1 = JSONObject(req1.body!!.toString(Charsets.UTF_8))
        assertEquals("decrypted", json1.getString("mode"))
        assertEquals("rec-001", json1.getString("uuid"))
        assertEquals("0123456789abcdef", json1.getString("channelIdHex"))
        assertEquals(RecordTypes.MATCH_REPORT, json1.getString("recordType"))
        assertEquals("aabbccdd", json1.getString("originPeerId"))
        assertEquals(1, json1.getInt("hopCount"))
        assertEquals(42, json1.getJSONObject("payload").getInt("score"))

        // Second upload with match1 (duplicate) + match2 (fails with 503)
        failNext = true
        val r2 = bridge.uploadRecords(listOf(match1, match2), config)
        assertEquals(0, r2.uploadedCount)
        assertEquals(1, r2.skippedDuplicateCount)
        assertEquals(1, r2.failedCount)
        assertEquals(2, requests.size)

        // Reactive flow retry: match1 stays skipped, failed match2 is uploaded and then deduplicated
        val flow = MutableStateFlow(listOf(match1, match2))
        val job = bridge.startDecryptedUplink(this, flow, config)
        try {
            awaitUntil { requests.size == 3 }
            // Re-emitting the same list must not trigger any additional HTTP POST
            flow.value = listOf(match2, match1)
            delay(80L)
            assertEquals(3, requests.size)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun blindEnvelopeUplinkForwardsOpaqueCiphertextDeduplicatesAndIsolatesEndpoints() = runBlocking {
        val requests = CopyOnWriteArrayList<BridgeHttpRequest>()
        val http = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                requests += request
                return BridgeHttpResponse(statusCode = 202)
            }
        }
        val uploadedStore = InMemoryUploadedRecordStore()
        val bridge = HawkNetUplinkBridge(httpClient = http, uploadedStore = uploadedStore)

        val ciphertext = byteArrayOf(0x01, 0x23, 0x45, 0x67, -12, -34, 0x56, 0x78)
        val foreignEnvelope = HawkNetEnvelope(
            uuid = "env-foreign-001",
            channelIdHex = "fedcba9876543210",
            protocolVersion = 1,
            flags = 0,
            createdAtMs = 1_700_000_010_000L,
            ttlSec = 7_200,
            hopCount = 2,
            maxHops = 8,
            payloadBytes = ciphertext,
            receivedAtMs = 1_700_000_011_000L,
            isRelayBuffer = true,
        )

        val relayEndpoint = UplinkConfig(endpointUrl = "https://relay.example.org/envelopes")
        val backupEndpoint = UplinkConfig(endpointUrl = "https://backup.example.org/envelopes")

        val flow = MutableStateFlow(listOf(foreignEnvelope))
        val job = bridge.startBlindEnvelopeUplink(this, flow, relayEndpoint)
        try {
            awaitUntil { requests.size == 1 }
            // Re-emitting does not re-upload
            flow.value = listOf(foreignEnvelope)
            delay(60L)
            assertEquals(1, requests.size)
        } finally {
            job.cancel()
        }

        val req = requests[0]
        assertEquals("POST", req.method)
        assertEquals("https://relay.example.org/envelopes", req.url)
        val json = JSONObject(req.body!!.toString(Charsets.UTF_8))
        assertEquals("encrypted_envelope", json.getString("mode"))
        assertEquals(1, json.getInt("protocolVersion"))
        assertEquals("env-foreign-001", json.getString("uuid"))
        assertEquals("fedcba9876543210", json.getString("channelIdHex"))
        assertEquals(0, json.getInt("flags"))
        assertEquals(1_700_000_010_000L, json.getLong("createdAtMs"))
        assertEquals(7_200, json.getInt("ttlSec"))
        assertEquals(2, json.getInt("hopCount"))
        assertEquals(8, json.getInt("maxHops"))
        assertTrue(json.getBoolean("isRelayBuffer"))
        val decodedCiphertext = Base64.getDecoder().decode(json.getString("payloadBase64"))
        assertArrayEquals(ciphertext, decodedCiphertext)

        // Independent endpoint uploads the same Envelope once, then deduplicates
        val backupFirst = bridge.uploadEnvelopes(listOf(foreignEnvelope), backupEndpoint)
        assertEquals(1, backupFirst.uploadedCount)
        assertEquals(0, backupFirst.skippedDuplicateCount)

        val backupSecond = bridge.uploadEnvelopes(listOf(foreignEnvelope), backupEndpoint)
        assertEquals(0, backupSecond.uploadedCount)
        assertEquals(1, backupSecond.skippedDuplicateCount)
        assertEquals(2, requests.size)
    }

    @Test
    fun uploadPassPersistsDedupStateInOneBatchedWrite() = runBlocking {
        val http = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse =
                BridgeHttpResponse(statusCode = 200, body = ByteArray(0))
        }
        val singleWrites = java.util.concurrent.atomic.AtomicInteger()
        val batchWrites = CopyOnWriteArrayList<Collection<String>>()
        val store = object : UploadedRecordStore {
            val delegate = InMemoryUploadedRecordStore()
            override suspend fun isUploaded(endpointKey: String, uuid: String) = delegate.isUploaded(endpointKey, uuid)
            override suspend fun markUploaded(endpointKey: String, uuid: String) {
                singleWrites.incrementAndGet()
                delegate.markUploaded(endpointKey, uuid)
            }
            override suspend fun markUploaded(endpointKey: String, uuids: Collection<String>) {
                batchWrites += uuids.toList()
                delegate.markUploaded(endpointKey, uuids)
            }
            override suspend fun clear(endpointKey: String?) = delegate.clear(endpointKey)
        }
        val bridge = HawkNetUplinkBridge(httpClient = http, uploadedStore = store)
        val config = UplinkConfig(endpointUrl = "https://example.org/records")
        val records = (1..25).map { i ->
            HawkNetRecord(
                uuid = "batch-$i",
                channelIdHex = "0123456789abcdef",
                recordType = RecordTypes.MATCH_REPORT,
                jsonPayload = """{"i":$i}""",
                originPeerId = "aabbccdd",
                hopCount = 0,
                createdAtMs = i.toLong(),
                receivedAtMs = i.toLong(),
            )
        }

        assertEquals(25, bridge.uploadRecords(records, config).uploadedCount)
        assertEquals(0, singleWrites.get())
        assertEquals(1, batchWrites.size)
        assertEquals(25, batchWrites.single().size)
        assertEquals(25, bridge.uploadRecords(records, config).skippedDuplicateCount)
    }

    @Test
    fun uplinkRethrowsCancellationExposesDiagnosticsAndRetriesWithBackoff() = runBlocking {
        // 1. CancellationException is rethrown, not swallowed
        val cancellingHttp = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
        }
        val cancelBridge = HawkNetUplinkBridge(httpClient = cancellingHttp)
        val record = HawkNetRecord(
            uuid = "cancel-1",
            channelIdHex = "0123456789abcdef",
            recordType = RecordTypes.MATCH_REPORT,
            jsonPayload = """{"ok":1}""",
            originPeerId = "aabbccdd",
            hopCount = 0,
            createdAtMs = 1L,
            receivedAtMs = 1L,
        )
        var caughtCancel = false
        try {
            cancelBridge.uploadRecords(listOf(record), UplinkConfig(endpointUrl = "https://example.org/ingest"))
        } catch (_: kotlinx.coroutines.CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must be rethrown", caughtCancel)

        // 2. HTTP error diagnostics & exception diagnostics + automatic backoff retry in startDecryptedUplink
        var attempt = 0
        val flakyHttp = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                attempt++
                return when (attempt) {
                    1 -> throw java.io.IOException("network offline")
                    2 -> BridgeHttpResponse(statusCode = 502, body = "bad gateway".toByteArray())
                    else -> BridgeHttpResponse(statusCode = 200, body = "ok".toByteArray())
                }
            }
        }
        val results = CopyOnWriteArrayList<UplinkResult>()
        val errors = CopyOnWriteArrayList<Throwable>()
        val retryBridge = HawkNetUplinkBridge(httpClient = flakyHttp)
        val flow = MutableStateFlow(listOf(record))
        val job = retryBridge.startDecryptedUplink(
            scope = this,
            records = flow,
            config = UplinkConfig(endpointUrl = "https://example.org/ingest"),
            initialRetryDelayMs = 20L,
            maxRetryDelayMs = 80L,
            onResult = { results += it },
            onError = { errors += it },
        )
        try {
            awaitUntil { results.size >= 3 }
            assertEquals(1, results[0].failedCount)
            assertTrue(results[0].lastError is java.io.IOException)
            assertEquals(1, errors.size)

            assertEquals(1, results[1].failedCount)
            assertEquals(502, results[1].lastErrorStatusCode)
            assertEquals("bad gateway", results[1].lastErrorBody)

            assertEquals(1, results[2].uploadedCount)
            assertEquals(0, results[2].failedCount)
        } finally {
            job.cancel()
        }
    }

    private suspend fun awaitUntil(timeoutMs: Long = 3_000L, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(15L)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", condition())
    }
}
