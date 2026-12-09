package org.frc2713.hawknet.bridge

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL

data class BridgeHttpRequest(
    val url: String,
    val method: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BridgeHttpRequest) return false
        return url == other.url &&
            method == other.method &&
            headers == other.headers &&
            (body == null && other.body == null || (body != null && other.body != null && body.contentEquals(other.body)))
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + method.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + (body?.contentHashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "BridgeHttpRequest(url=${redactUrlForLog(url)}, method=$method, headers=${redactHeadersForLog(headers)}, body=${body?.let { "${it.size} bytes" } ?: "null"})"
}

data class BridgeHttpResponse(
    val statusCode: Int,
    val body: ByteArray = ByteArray(0),
    val headers: Map<String, String> = emptyMap(),
) {
    val isSuccessful: Boolean
        get() = statusCode in 200..299

    fun bodyAsString(): String = body.toString(Charsets.UTF_8)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BridgeHttpResponse) return false
        return statusCode == other.statusCode &&
            body.contentEquals(other.body) &&
            headers == other.headers
    }

    override fun hashCode(): Int {
        var result = statusCode
        result = 31 * result + body.contentHashCode()
        result = 31 * result + headers.hashCode()
        return result
    }
}

/**
 * Pluggable HTTP transport seam for `:hawk-net-bridge`.
 *
 * Production apps can use [UrlConnectionBridgeHttpClient] (zero third-party dependencies)
 * or wrap OkHttp/Ktor; unit tests supply an in-memory mock implementation.
 */
interface BridgeHttpClient {
    suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse
}

internal fun redactUrlForLog(url: String): String {
    val base = url.substringBefore('?').substringBefore('#')
    return if ('?' in url) "$base?<redacted>" else base
}

internal fun redactHeadersForLog(headers: Map<String, String>): String =
    headers.keys.joinToString(prefix = "{", postfix = "}") { "$it=<redacted>" }

internal fun validateHttpHeaders(headers: Map<String, String>) {
    for ((key, value) in headers) {
        require(key.isNotBlank()) { "HTTP header name must not be blank" }
        require(key.none { it == '\r' || it == '\n' || it == '\u0000' || it == ':' }) {
            "HTTP header name contains illegal characters: $key"
        }
        require(value.none { it == '\r' || it == '\n' || it == '\u0000' }) {
            "HTTP header value for '$key' contains illegal control characters"
        }
    }
}

/**
 * Default [BridgeHttpClient] backed by JDK's [HttpURLConnection].
 *
 * Enforces `https://` by default (set [allowInsecureHttp] = `true` only for local development),
 * disables automatic redirects to prevent cross-origin auth header leakage, and caps response
 * body reads at [maxResponseBytes].
 */
class UrlConnectionBridgeHttpClient(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 15_000,
    private val maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
    private val allowInsecureHttp: Boolean = false,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BridgeHttpClient {

    init {
        require(maxResponseBytes > 0) { "maxResponseBytes must be > 0" }
    }

    override suspend fun execute(request: BridgeHttpRequest): BridgeHttpResponse = withContext(dispatcher) {
        val uri = try {
            URI(request.url)
        } catch (e: URISyntaxException) {
            throw IllegalArgumentException("Invalid URL: ${request.url}", e)
        }
        val scheme = uri.scheme?.lowercase()
        when (scheme) {
            "https" -> Unit
            "http" -> require(allowInsecureHttp) {
                "Cleartext http:// URLs are blocked by default; use https:// or opt in with allowInsecureHttp = true"
            }
            else -> throw IllegalArgumentException("Unsupported URL scheme: ${uri.scheme}")
        }
        validateHttpHeaders(request.headers)

        val rawConnection = URL(request.url).openConnection()
        val connection = (rawConnection as? HttpURLConnection)
            ?: throw IllegalArgumentException("URL did not resolve to an HTTP connection: ${request.url}")
        connection.apply {
            requestMethod = request.method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            useCaches = false
            instanceFollowRedirects = false
            for ((key, value) in request.headers) {
                setRequestProperty(key, value)
            }
            if (request.body != null) {
                doOutput = true
            }
        }

        try {
            if (request.body != null) {
                connection.outputStream.use { out ->
                    out.write(request.body)
                    out.flush()
                }
            }

            val statusCode = connection.responseCode
            val contentLength = connection.contentLengthLong
            if (contentLength > maxResponseBytes.toLong()) {
                throw IOException("HTTP response Content-Length ($contentLength) exceeds maxResponseBytes ($maxResponseBytes)")
            }
            val stream = try {
                if (statusCode in 200..399) connection.inputStream else connection.errorStream
            } catch (_: IOException) {
                connection.errorStream
            }
            val responseBytes = stream?.use { readBounded(it, maxResponseBytes) } ?: ByteArray(0)
            val responseHeaders = buildMap {
                connection.headerFields.forEach { (key, values) ->
                    if (key != null && !values.isNullOrEmpty()) {
                        put(key, values.joinToString(", "))
                    }
                }
            }
            BridgeHttpResponse(
                statusCode = statusCode,
                body = responseBytes,
                headers = responseHeaders,
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        var total = 0
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("HTTP response body exceeded maxResponseBytes ($maxBytes)")
            }
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        const val DEFAULT_MAX_RESPONSE_BYTES = 4 * 1024 * 1024 // 4 MB
    }
}
