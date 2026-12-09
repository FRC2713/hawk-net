package org.frc2713.hawknet.bridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.frc2713.hawknet.HawkNetChannel
import org.frc2713.hawknet.RecordTypes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
    private val etagByUrl = ConcurrentHashMap<String, String>()

    // Only touched under pullMutex. Access-ordered LRU so long-running bridges stay bounded while the
    // fingerprints of still-current items (re-seen every poll) are kept.
    private val publishedFingerprintsByUrl = HashMap<String, LinkedHashMap<String, Unit>>()

    suspend fun pullOnce(
        channel: HawkNetChannel,
        config: DownlinkConfig,
        parser: (String) -> List<DownlinkRecord> = defaultParser(config.defaultRecordType),
    ): DownlinkResult = pullOnce(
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
    ): DownlinkResult = pullMutex.withLock {
        val requestHeaders = buildMap {
            put("Accept", "application/json")
            putAll(config.headers)
            val cachedEtag = etagByUrl[config.endpointUrl]
            if (cachedEtag != null && keys.none { it.equals("If-None-Match", ignoreCase = true) }) {
                put("If-None-Match", cachedEtag)
            }
        }

        val response = runCatching {
            httpClient.execute(
                BridgeHttpRequest(
                    url = config.endpointUrl,
                    method = "GET",
                    headers = requestHeaders,
                ),
            )
        }.getOrElse {
            return@withLock DownlinkResult(
                fetchedCount = 0,
                publishedCount = 0,
                skippedCount = 0,
                statusCode = -1,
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
            )
        }

        val responseEtag = sanitizeEtag(
            response.headers.entries
                .firstOrNull { it.key.equals("ETag", ignoreCase = true) }
                ?.value,
        )
        if (responseEtag != null) {
            etagByUrl[config.endpointUrl] = responseEtag
        }

        val records = parser(response.bodyAsString())
        val seenFingerprints = publishedFingerprintsByUrl.getOrPut(config.endpointUrl) {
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
    ): Job = startPolling(
        scope = scope,
        config = config,
        intervalMs = intervalMs,
        publish = { recordType, jsonPayload, uuid ->
            channel.publish(recordType = recordType, jsonPayload = jsonPayload, uuid = uuid)
        },
        parser = parser,
    )

    fun startPolling(
        scope: CoroutineScope,
        config: DownlinkConfig,
        intervalMs: Long = 60_000L,
        publish: suspend (recordType: String, jsonPayload: String, uuid: String) -> Unit,
        parser: (String) -> List<DownlinkRecord> = defaultParser(config.defaultRecordType),
    ): Job {
        require(intervalMs > 0L) { "intervalMs must be > 0" }
        return scope.launch {
            while (isActive) {
                pullOnce(config = config, publish = publish, parser = parser)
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
        private const val MAX_ETAG_LENGTH = 256
        private val HEX_DIGITS = "0123456789abcdef".toCharArray()

        private fun sanitizeEtag(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.length > MAX_ETAG_LENGTH) return null
            if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
            return trimmed
        }

        fun defaultParser(recordType: String): (String) -> List<DownlinkRecord> = { body ->
            val trimmed = body.trim()
            if (trimmed.isEmpty()) {
                emptyList()
            } else {
                listOf(DownlinkRecord(recordType = recordType, jsonPayload = trimmed))
            }
        }
    }
}
