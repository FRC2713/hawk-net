package org.frc2713.hawknet.bridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.frc2713.hawknet.HawkNetChannel
import org.frc2713.hawknet.HawkNetClient
import org.frc2713.hawknet.HawkNetEnvelope
import org.frc2713.hawknet.HawkNetRecord
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Base64

data class UplinkConfig(
    val endpointUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val recordTypes: Set<String>? = null,
    val endpointKey: String? = null,
) {
    init {
        require(endpointUrl.isNotBlank()) { "endpointUrl must not be blank" }
    }
}

data class UplinkResult(
    val uploadedCount: Int,
    val skippedDuplicateCount: Int,
    val failedCount: Int,
)

/**
 * Opportunistic HTTP uplink bridge with local UUID deduplication.
 */
class HawkNetUplinkBridge(
    private val httpClient: BridgeHttpClient = UrlConnectionBridgeHttpClient(),
    private val uploadedStore: UploadedRecordStore = InMemoryUploadedRecordStore(),
) {
    private val uploadMutex = Mutex()

    suspend fun uploadRecords(
        records: List<HawkNetRecord>,
        config: UplinkConfig,
    ): UplinkResult = uploadMutex.withLock {
        val key = config.endpointKey ?: "decrypted:${config.endpointUrl}"
        var uploaded = 0
        var skipped = 0
        var failed = 0

        for (record in records) {
            if (config.recordTypes != null && record.recordType !in config.recordTypes) {
                continue
            }
            if (uploadedStore.isUploaded(key, record.uuid)) {
                skipped++
                continue
            }
            val request = BridgeHttpRequest(
                url = config.endpointUrl,
                method = "POST",
                headers = buildJsonHeaders(config.headers),
                body = encodeDecryptedRecord(record).toByteArray(Charsets.UTF_8),
            )
            val ok = runCatching { httpClient.execute(request).isSuccessful }.getOrDefault(false)
            if (ok) {
                uploadedStore.markUploaded(key, record.uuid)
                uploaded++
            } else {
                failed++
            }
        }

        UplinkResult(
            uploadedCount = uploaded,
            skippedDuplicateCount = skipped,
            failedCount = failed,
        )
    }

    fun startDecryptedUplink(
        scope: CoroutineScope,
        channel: HawkNetChannel,
        config: UplinkConfig,
    ): Job = startDecryptedUplink(scope, channel.observeRecords(), config)

    fun startDecryptedUplink(
        scope: CoroutineScope,
        records: Flow<List<HawkNetRecord>>,
        config: UplinkConfig,
    ): Job = scope.launch {
        records.collect { snapshot ->
            uploadRecords(snapshot, config)
        }
    }

    /**
     * Uploads raw encrypted [HawkNetEnvelope]s without decrypting payloads, skipping any UUID
     * already recorded for this endpoint in [uploadedStore].
     */
    suspend fun uploadEnvelopes(
        envelopes: List<HawkNetEnvelope>,
        config: UplinkConfig,
    ): UplinkResult = uploadMutex.withLock {
        val key = config.endpointKey ?: "envelope:${config.endpointUrl}"
        var uploaded = 0
        var skipped = 0
        var failed = 0

        for (envelope in envelopes) {
            if (uploadedStore.isUploaded(key, envelope.uuid)) {
                skipped++
                continue
            }
            val request = BridgeHttpRequest(
                url = config.endpointUrl,
                method = "POST",
                headers = buildJsonHeaders(config.headers),
                body = encodeEncryptedEnvelope(envelope).toByteArray(Charsets.UTF_8),
            )
            val ok = runCatching { httpClient.execute(request).isSuccessful }.getOrDefault(false)
            if (ok) {
                uploadedStore.markUploaded(key, envelope.uuid)
                uploaded++
            } else {
                failed++
            }
        }

        UplinkResult(
            uploadedCount = uploaded,
            skippedDuplicateCount = skipped,
            failedCount = failed,
        )
    }

    fun startBlindEnvelopeUplink(
        scope: CoroutineScope,
        client: HawkNetClient,
        config: UplinkConfig,
        channelIdHex: String? = null,
    ): Job {
        val flow = if (channelIdHex == null) {
            client.observeRawEnvelopes()
        } else {
            client.observeRawEnvelopes(channelIdHex)
        }
        return startBlindEnvelopeUplink(scope, flow, config)
    }

    fun startBlindEnvelopeUplink(
        scope: CoroutineScope,
        channel: HawkNetChannel,
        config: UplinkConfig,
    ): Job = startBlindEnvelopeUplink(scope, channel.observeRawEnvelopes(), config)

    fun startBlindEnvelopeUplink(
        scope: CoroutineScope,
        envelopes: Flow<List<HawkNetEnvelope>>,
        config: UplinkConfig,
    ): Job = scope.launch {
        envelopes.collect { snapshot ->
            uploadEnvelopes(snapshot, config)
        }
    }

    private fun buildJsonHeaders(customHeaders: Map<String, String>): Map<String, String> = buildMap {
        put("Content-Type", JSON_CONTENT_TYPE)
        putAll(customHeaders)
    }

    private fun encodeDecryptedRecord(record: HawkNetRecord): String {
        val parsedPayload = runCatching { JSONTokener(record.jsonPayload).nextValue() }
            .getOrDefault(record.jsonPayload)
        return JSONObject()
            .put("mode", "decrypted")
            .put("uuid", record.uuid)
            .put("channelIdHex", record.channelIdHex)
            .put("recordType", record.recordType)
            .put("originPeerId", record.originPeerId)
            .put("hopCount", record.hopCount)
            .put("createdAtMs", record.createdAtMs)
            .put("receivedAtMs", record.receivedAtMs)
            .put("payload", parsedPayload)
            .toString()
    }

    private fun encodeEncryptedEnvelope(envelope: HawkNetEnvelope): String {
        return JSONObject()
            .put("mode", "encrypted_envelope")
            .put("protocolVersion", envelope.protocolVersion)
            .put("uuid", envelope.uuid)
            .put("channelIdHex", envelope.channelIdHex)
            .put("flags", envelope.flags)
            .put("createdAtMs", envelope.createdAtMs)
            .put("ttlSec", envelope.ttlSec)
            .put("hopCount", envelope.hopCount)
            .put("maxHops", envelope.maxHops)
            .put("isRelayBuffer", envelope.isRelayBuffer)
            .put("payloadBase64", Base64.getEncoder().encodeToString(envelope.payloadBytes))
            .toString()
    }

    companion object {
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    }
}
