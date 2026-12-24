package org.frc2713.hawknet.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.frc2713.hawknet.HawkNetChannel
import org.frc2713.hawknet.RecordTypes
import org.json.JSONArray
import java.security.MessageDigest
import java.util.UUID

data class DownlinkRecord(
    val recordType: String,
    val jsonPayload: String,
    val uuid: String = UUID.randomUUID().toString(),
)

data class DownlinkConfig(
    val endpointUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val defaultRecordType: String = RecordTypes.SCHEDULE,
    val deduplicateUnchanged: Boolean = true,
) {
    init {
        require(endpointUrl.isNotBlank()) { "endpointUrl must not be blank" }
        require(defaultRecordType.isNotBlank()) { "defaultRecordType must not be blank" }
        validateHttpHeaders(headers)
    }

    override fun toString(): String =
        "DownlinkConfig(endpointUrl=${redactUrlForLog(endpointUrl)}, headers=${redactHeadersForLog(headers)}, defaultRecordType=$defaultRecordType, deduplicateUnchanged=$deduplicateUnchanged)"

    companion object {
        const val TBA_BASE_URL = "https://www.thebluealliance.com/api/v3"
        private val TBA_EVENT_KEY_REGEX = Regex("^[a-zA-Z0-9_-]+$")
        private val TBA_ENDPOINT_SUFFIX_REGEX = Regex("^[a-zA-Z0-9_-]+(?:/[a-zA-Z0-9_-]+)*$")

        /**
         * Builds a [DownlinkConfig] preconfigured for The Blue Alliance v3 API.
         */
        fun forTba(
            eventKey: String,
            apiKey: String,
            endpointSuffix: String = "matches/simple",
            recordType: String = RecordTypes.SCHEDULE,
            baseUrl: String = TBA_BASE_URL,
            deduplicateUnchanged: Boolean = true,
        ): DownlinkConfig {
            val cleanBase = baseUrl.trimEnd('/')
            val cleanEvent = eventKey.trim()
            val cleanSuffix = endpointSuffix.trim().trimStart('/').trimEnd('/')
            require(TBA_EVENT_KEY_REGEX.matches(cleanEvent)) {
                "Invalid TBA eventKey '$eventKey': must match ^[a-zA-Z0-9_-]+$"
            }
            require(TBA_ENDPOINT_SUFFIX_REGEX.matches(cleanSuffix)) {
                "Invalid TBA endpointSuffix '$endpointSuffix'"
            }
            require(apiKey.isNotBlank()) { "TBA apiKey must not be blank" }
            return DownlinkConfig(
                endpointUrl = "$cleanBase/event/$cleanEvent/$cleanSuffix",
                headers = mapOf("X-TBA-Auth-Key" to apiKey),
                defaultRecordType = recordType,
                deduplicateUnchanged = deduplicateUnchanged,
            )
        }
    }
}

data class DownlinkResult(
    val fetchedCount: Int,
    val publishedCount: Int,
    val skippedCount: Int,
    val statusCode: Int,
    val lastError: Throwable? = null,
    val errorBody: String? = null,
)

/**
 * Opportunistic HTTP downlink bridge that pulls external JSON updates (such as TBA/Nexus schedules
 * or scout assignments) and publishes them into a [HawkNetChannel] for offline Peers in the Mesh.
 */
class HawkNetDownlinkBridge(
    private val httpClient: BridgeHttpClient = UrlConnectionBridgeHttpClient(),
    /** Most recent content fingerprints remembered per endpoint for [DownlinkConfig.deduplicateUnchanged]. */
    private val maxFingerprintsPerEndpoint: Int = DEFAULT_MAX_FINGERPRINTS_PER_ENDPOINT,
) {
    init {
        require(maxFingerprintsPerEndpoint > 0) { "maxFingerprintsPerEndpoint must be > 0" }
    }

    private val pullMutex = Mutex()
    private data class Destination(val url: String, val channelIdHex: String?)
    private val etags = HashMap<Destination, String>()

    // Only touched under pullMutex. Access-ordered LRU so long-running bridges stay bounded while the
    // fingerprints of still-current items (re-seen every poll) are kept.
    private val publishedFingerprints = HashMap<Destination, LinkedHashMap<String, Unit>>()

    suspend fun pullOnce(
        channel: HawkNetChannel,
        config: DownlinkConfig,
        parser: (String) -> List<DownlinkRecord> = defaultParser(config.defaultRecordType),
    ): DownlinkResult = pullForDestination(
        channel.channelIdHex,
        config = config,
        publish = { recordType, jsonPayload, uuid ->
            channel.publish(recordType = recordType, jsonPayload = jsonPayload, uuid = uuid)
        },
        parser = parser,
    )

    suspend fun pullOnce(
        config: DownlinkConfig,
        publish: suspend (recordType: String, jsonPayload: String, uuid: String) -> Unit,
        parser: (String) -> List<DownlinkRecord> = defaultParser(config.defaultRecordType),
    ): DownlinkResult = pullForDestination(null, config, publish, parser)

    internal suspend fun pullForDestination(
        channelIdHex: String?,
        config: DownlinkConfig,
        publish: suspend (String, String, String) -> Unit,
        parser: (String) -> List<DownlinkRecord>,
    ): DownlinkResult = pullMutex.withLock {
        val destination = Destination(config.endpointUrl, channelIdHex)
        val requestHeaders = buildMap {
            put("Accept", "application/json")
            putAll(config.headers)
            val cachedEtag = etags[destination]
            if (cachedEtag != null && keys.none { it.equals("If-None-Match", ignoreCase = true) }) {
                put("If-None-Match", cachedEtag)
            }
        }

        val response = try {
            httpClient.execute(
                BridgeHttpRequest(
                    url = config.endpointUrl,
                    method = "GET",
                    headers = requestHeaders,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return@withLock DownlinkResult(
                fetchedCount = 0,
                publishedCount = 0,
                skippedCount = 0,
                statusCode = -1,
                lastError = t,
            )
        }

        if (response.statusCode == 304) {
            return@withLock DownlinkResult(
                fetchedCount = 0,
                publishedCount = 0,
                skippedCount = 0,
                statusCode = 304,
            )
        }

        if (!response.isSuccessful) {
            return@withLock DownlinkResult(
                fetchedCount = 0,
                publishedCount = 0,
                skippedCount = 0,
                statusCode = response.statusCode,
                errorBody = response.bodyAsString().take(MAX_ERROR_BODY_CHARS),
            )
        }

        val responseEtag = sanitizeEtag(
            response.headers.entries
                .firstOrNull { it.key.equals("ETag", ignoreCase = true) }
                ?.value,
        )

        val records = parser(response.bodyAsString())
        val seenFingerprints = publishedFingerprints.getOrPut(destination) {
            object : LinkedHashMap<String, Unit>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean =
                    size > maxFingerprintsPerEndpoint
            }
        }

        var publishedCount = 0
        var skippedCount = 0
        for (item in records) {
            val fingerprint = contentFingerprint(item.recordType, item.jsonPayload)
            // get() (not containsKey) refreshes the entry's LRU position.
            if (config.deduplicateUnchanged && seenFingerprints[fingerprint] != null) {
                skippedCount++
                continue
            }
            publish(item.recordType, item.jsonPayload, item.uuid)
            seenFingerprints[fingerprint] = Unit
            publishedCount++
        }

        // A conditional retry is safe only once every Record has been published.
        if (responseEtag == null) etags.remove(destination) else etags[destination] = responseEtag
        DownlinkResult(
            fetchedCount = records.size,
            publishedCount = publishedCount,
            skippedCount = skippedCount,
            statusCode = response.statusCode,
        )
    }

    fun startPolling(
        scope: CoroutineScope,
        channel: HawkNetChannel,
        config: DownlinkConfig,
        intervalMs: Long = 60_000L,
        parser: (String) -> List<DownlinkRecord> = defaultParser(config.defaultRecordType),
        onResult: (DownlinkResult) -> Unit = {},
        onError: (Throwable) -> Unit = {},
    ): Job = poll(scope, intervalMs, onResult, onError) {
        pullOnce(channel, config, parser)
    }

    fun startPolling(
        scope: CoroutineScope,
        config: DownlinkConfig,
        intervalMs: Long = 60_000L,
        publish: suspend (recordType: String, jsonPayload: String, uuid: String) -> Unit,
        parser: (String) -> List<DownlinkRecord> = defaultParser(config.defaultRecordType),
        onResult: (DownlinkResult) -> Unit = {},
        onError: (Throwable) -> Unit = {},
    ): Job = poll(scope, intervalMs, onResult, onError) {
        pullOnce(config, publish, parser)
    }

    private fun poll(
        scope: CoroutineScope,
        intervalMs: Long,
        onResult: (DownlinkResult) -> Unit,
        onError: (Throwable) -> Unit,
        pull: suspend () -> DownlinkResult,
    ): Job {
        require(intervalMs > 0L) { "intervalMs must be > 0" }
        return scope.launch {
            while (isActive) {
                try {
                    val result = pull()
                    onResult(result)
                    result.lastError?.let(onError)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    onError(t)
                }
                delay(intervalMs)
            }
        }
    }

    private fun contentFingerprint(recordType: String, jsonPayload: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(recordType.toByteArray(Charsets.UTF_8))
        md.update('\n'.code.toByte())
        md.update(jsonPayload.toByteArray(Charsets.UTF_8))
        val digest = md.digest()
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_DIGITS[v ushr 4]
            out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(out)
    }

    companion object {
        const val DEFAULT_MAX_FINGERPRINTS_PER_ENDPOINT = 4_096
        const val DEFAULT_MAX_RECORD_JSON_BYTES = 32_768
        private const val MAX_ERROR_BODY_CHARS = 1_024
        private const val MAX_ETAG_LENGTH = 256
        private val HEX_DIGITS = "0123456789abcdef".toCharArray()

        private fun sanitizeEtag(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.length > MAX_ETAG_LENGTH) return null
            if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
            return trimmed
        }

        /**
         * Default downlink parser: emits the full body as a single [DownlinkRecord] when it fits
         * within [maxPayloadBytes] (32 KB), and automatically splits larger top-level JSON arrays
         * (such as TBA `/event/{event_key}/matches/simple`) into size-bounded JSON array chunks.
         */
        fun defaultParser(
            recordType: String,
            maxPayloadBytes: Int = DEFAULT_MAX_RECORD_JSON_BYTES,
        ): (String) -> List<DownlinkRecord> {
            require(maxPayloadBytes >= 2) { "maxPayloadBytes must be >= 2" }
            return { body ->
                val trimmed = body.trim()
                if (trimmed.isEmpty()) {
                    emptyList()
                } else if (trimmed.toByteArray(Charsets.UTF_8).size <= maxPayloadBytes) {
                    listOf(DownlinkRecord(recordType = recordType, jsonPayload = trimmed))
                } else if (trimmed.startsWith("[")) {
                    chunkJsonArray(trimmed, recordType, maxPayloadBytes)
                } else {
                    listOf(DownlinkRecord(recordType = recordType, jsonPayload = trimmed))
                }
            }
        }

        /**
         * Splits a top-level JSON array response into one or more JSON array [DownlinkRecord]s,
         * each guaranteed to be at most [maxPayloadBytes] UTF-8 bytes.
         */
        fun chunkedJsonArrayParser(
            recordType: String,
            maxPayloadBytes: Int = DEFAULT_MAX_RECORD_JSON_BYTES,
        ): (String) -> List<DownlinkRecord> {
            require(maxPayloadBytes >= 2) { "maxPayloadBytes must be >= 2" }
            return { body ->
                val trimmed = body.trim()
                if (trimmed.isEmpty()) {
                    emptyList()
                } else {
                    chunkJsonArray(trimmed, recordType, maxPayloadBytes)
                }
            }
        }

        /**
         * Built-in size-aware parser for The Blue Alliance `/event/{event_key}/matches/simple`
         * (or any JSON array schedule) that keeps every published Record under [maxPayloadBytes].
         */
        fun tbaMatchesParser(
            recordType: String = RecordTypes.SCHEDULE,
            maxPayloadBytes: Int = DEFAULT_MAX_RECORD_JSON_BYTES,
        ): (String) -> List<DownlinkRecord> = chunkedJsonArrayParser(
            recordType = recordType,
            maxPayloadBytes = maxPayloadBytes,
        )

        private fun chunkJsonArray(
            body: String,
            recordType: String,
            maxPayloadBytes: Int,
        ): List<DownlinkRecord> {
            val array = JSONArray(body)
            if (array.length() == 0) return emptyList()

            val records = mutableListOf<DownlinkRecord>()
            val chunkBuilder = StringBuilder("[")
            var chunkBytes = 2 // '[' + ']'
            var chunkCount = 0

            for (i in 0 until array.length()) {
                val wrapped = JSONArray().put(array.get(i)).toString()
                val elementJson = wrapped.substring(1, wrapped.length - 1)
                val elementBytes = elementJson.toByteArray(Charsets.UTF_8).size
                require(elementBytes + 2 <= maxPayloadBytes) {
                    "JSON array element at index $i ($elementBytes bytes) exceeds maxPayloadBytes ($maxPayloadBytes)"
                }

                val addedBytes = if (chunkCount == 0) elementBytes else 1 + elementBytes
                if (chunkCount > 0 && chunkBytes + addedBytes > maxPayloadBytes) {
                    chunkBuilder.append(']')
                    records += DownlinkRecord(recordType = recordType, jsonPayload = chunkBuilder.toString())
                    chunkBuilder.setLength(0)
                    chunkBuilder.append('[')
                    chunkBytes = 2
                    chunkCount = 0
                }

                if (chunkCount > 0) {
                    chunkBuilder.append(',')
                    chunkBytes += 1
                }
                chunkBuilder.append(elementJson)
                chunkBytes += elementBytes
                chunkCount++
            }

            if (chunkCount > 0) {
                chunkBuilder.append(']')
                records += DownlinkRecord(recordType = recordType, jsonPayload = chunkBuilder.toString())
            }
            return records
        }
    }
}
