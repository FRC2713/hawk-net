package org.frc2713.hawknet.bridge

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class BridgeSecurityTest {

    private data class RawHttpRequest(
        val path: String,
        val headers: Map<String, String>,
    )

    private fun withLocalHttpServer(
        respond: (RawHttpRequest) -> ByteArray,
        block: suspend (baseUrl: String) -> Unit,
    ) = runBlocking {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                try {
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                        val requestLine = reader.readLine() ?: return@use
                        val path = requestLine.split(" ").getOrNull(1) ?: "/"
                        val headers = LinkedHashMap<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                headers[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                            }
                        }
                        val responseBytes = respond(RawHttpRequest(path, headers))
                        s.getOutputStream().write(responseBytes)
                        s.getOutputStream().flush()
                    }
                } catch (_: IOException) {
                    // Client disconnected early (e.g. bounded reader aborted)
                }
            }
        }
        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            block(baseUrl)
        } finally {
            server.close()
            worker.join(1_000L)
        }
    }

    @Test
    fun urlConnectionClientRejectsCleartextHttpByDefaultAndNonHttpSchemes() = runBlocking {
        val client = UrlConnectionBridgeHttpClient()

        try {
            client.execute(BridgeHttpRequest(url = "http://example.com/api", method = "GET"))
            fail("Expected cleartext http:// to be rejected by default")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        try {
            client.execute(BridgeHttpRequest(url = "file:///etc/hosts", method = "GET"))
            fail("Expected file:// scheme to be rejected with IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun urlConnectionClientRejectsCrlfInHeaders() = runBlocking {
        val client = UrlConnectionBridgeHttpClient(allowInsecureHttp = true)

        try {
            client.execute(
                BridgeHttpRequest(
                    url = "http://127.0.0.1:1/test",
                    method = "GET",
                    headers = mapOf("X-Test" to "ok\r\nInjected: evil"),
                ),
            )
            fail("Expected CR/LF in header value to be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun urlConnectionClientDoesNotFollowRedirects() {
        val redirectedAuth = AtomicReference<String?>(null)
        withLocalHttpServer(
            respond = { req ->
                if (req.path == "/start") {
                    ("HTTP/1.1 302 Found\r\nLocation: /target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.ISO_8859_1)
                } else {
                    redirectedAuth.set(req.headers["Authorization"])
                    val body = "secret"
                    ("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
                        .toByteArray(Charsets.ISO_8859_1)
                }
            },
        ) { baseUrl ->
            val client = UrlConnectionBridgeHttpClient(allowInsecureHttp = true)
            val response = client.execute(
                BridgeHttpRequest(
                    url = "$baseUrl/start",
                    method = "GET",
                    headers = mapOf("Authorization" to "Bearer top-secret"),
                ),
            )
            assertEquals(302, response.statusCode)
            assertNull("Redirect target must never be hit or receive Authorization header", redirectedAuth.get())
        }
    }

    @Test
    fun urlConnectionClientCapsResponseBodySize() {
        val oversizedBody = "A".repeat(2048)
        withLocalHttpServer(
            respond = { req ->
                if (req.path == "/big") {
                    // Omit Content-Length to ensure streaming cap works even when server omits it.
                    ("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n$oversizedBody")
                        .toByteArray(Charsets.ISO_8859_1)
                } else {
                    ("HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello")
                        .toByteArray(Charsets.ISO_8859_1)
                }
            },
        ) { baseUrl ->
            val client = UrlConnectionBridgeHttpClient(
                allowInsecureHttp = true,
                maxResponseBytes = 1024,
            )

            val ok = client.execute(BridgeHttpRequest(url = "$baseUrl/ok", method = "GET"))
            assertEquals(200, ok.statusCode)
            assertEquals("hello", ok.bodyAsString())

            try {
                client.execute(BridgeHttpRequest(url = "$baseUrl/big", method = "GET"))
                fail("Expected IOException when response exceeds maxResponseBytes")
            } catch (_: IOException) {
                // Expected
            }
        }
    }

    @Test
    fun downlinkForTbaRejectsPathTraversalAndInjection() {
        val badEventKeys = listOf("", "../other", "2026mawor/../../secret", "2026mawor?foo=bar", "2026 mawor")
        for (bad in badEventKeys) {
            assertTrue(
                "Expected bad eventKey '$bad' to fail",
                runCatching { DownlinkConfig.forTba(eventKey = bad, apiKey = "valid-key") }.isFailure,
            )
        }

        val badSuffixes = listOf("", "../matches", "matches/../secret", "matches?foo=1", "matches#frag")
        for (bad in badSuffixes) {
            assertTrue(
                "Expected bad endpointSuffix '$bad' to fail",
                runCatching { DownlinkConfig.forTba(eventKey = "2026mawor", apiKey = "valid-key", endpointSuffix = bad) }.isFailure,
            )
        }

        // Valid TBA config still succeeds
        val valid = DownlinkConfig.forTba(eventKey = "2026mawor", apiKey = "tba-key-123")
        assertEquals("https://www.thebluealliance.com/api/v3/event/2026mawor/matches/simple", valid.endpointUrl)
    }

    @Test
    fun downlinkBridgeDropsUnsafeOrOversizedEtagBeforeReplaying() = runBlocking {
        val sentHeaders = mutableListOf<Map<String, String>>()
        var callCount = 0
        val fakeClient = object : BridgeHttpClient {
            override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse {
                sentHeaders.add(request.headers)
                callCount++
                val badEtag = if (callCount == 1) "\"ok\"\r\nX-Injected: 1" else "W/\"${"a".repeat(300)}\""
                return BridgeHttpResponse(
                    statusCode = 200,
                    body = """{"match":$callCount}""".toByteArray(),
                    headers = mapOf("ETag" to badEtag),
                )
            }
        }

        val bridge = HawkNetDownlinkBridge(httpClient = fakeClient)
        val config = DownlinkConfig(endpointUrl = "https://example.com/matches")

        bridge.pullOnce(config = config, publish = { _, _, _ -> })
        bridge.pullOnce(config = config, publish = { _, _, _ -> })
        bridge.pullOnce(config = config, publish = { _, _, _ -> })

        assertFalse("CRLF ETag must not be replayed in If-None-Match", sentHeaders[1].containsKey("If-None-Match"))
        assertFalse("Oversized ETag must not be replayed in If-None-Match", sentHeaders[2].containsKey("If-None-Match"))
    }

    @Test
    fun bridgeConfigsAndRequestToStringRedactHeadersAndQuerySecrets() {
        val secretToken = "super-secret-bearer-token-999"
        val secretQuery = "api_key=very-secret-query-param"

        val uplink = UplinkConfig(
            endpointUrl = "https://example.com/ingest?$secretQuery",
            headers = mapOf("Authorization" to "Bearer $secretToken"),
        )
        assertFalse(uplink.toString().contains(secretToken))
        assertFalse(uplink.toString().contains(secretQuery))
        assertTrue(uplink.toString().contains("Authorization=<redacted>"))

        val downlink = DownlinkConfig.forTba(eventKey = "2026mawor", apiKey = secretToken)
        assertFalse(downlink.toString().contains(secretToken))
        assertTrue(downlink.toString().contains("X-TBA-Auth-Key=<redacted>"))

        val request = BridgeHttpRequest(
            url = "https://example.com/data?$secretQuery",
            method = "POST",
            headers = mapOf("X-TBA-Auth-Key" to secretToken),
            body = """{"secret":"payload"}""".toByteArray(),
        )
        assertFalse(request.toString().contains(secretToken))
        assertFalse(request.toString().contains(secretQuery))
        assertTrue(request.toString().contains("X-TBA-Auth-Key=<redacted>"))
    }
}
