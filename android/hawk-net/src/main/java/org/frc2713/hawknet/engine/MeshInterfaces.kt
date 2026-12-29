package org.frc2713.hawknet.engine

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import org.frc2713.hawknet.HawkNetErrorReason
import org.frc2713.hawknet.HawkNetPowerMode
import org.frc2713.hawknet.HawkNetRadioMode
import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.frc2713.hawknet.protocol.RecordEnvelope

internal data class PeerIdentity(
    val peerIdBytes: ByteArray,
    val peerIdHex: String,
) {
    init {
        require(peerIdBytes.size == HawkNetProtocol.PEER_ID_BYTES) {
            "peerIdBytes must be ${HawkNetProtocol.PEER_ID_BYTES} bytes"
        }
        require(peerIdHex == HawkNetProtocol.toHex(peerIdBytes)) {
            "peerIdHex must match lowercase hex of peerIdBytes"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerIdentity) return false
        return peerIdHex == other.peerIdHex
    }

    override fun hashCode(): Int = peerIdHex.hashCode()

    companion object {
        fun fromBytes(bytes: ByteArray): PeerIdentity {
            val copy = bytes.copyOf()
            return PeerIdentity(copy, HawkNetProtocol.toHex(copy))
        }

        fun fromHex(hex: String): PeerIdentity {
            val normalized = hex.lowercase()
            require(normalized.length == HawkNetProtocol.PEER_ID_BYTES * 2) {
                "peerIdHex must be ${HawkNetProtocol.PEER_ID_BYTES * 2} hex characters"
            }
            return PeerIdentity(HawkNetProtocol.fromHex(normalized), normalized)
        }
    }
}

internal data class StoredChannel(
    val channelIdHex: String,
    val keyBytes: ByteArray,
    val name: String?,
    val joinedAtMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StoredChannel) return false
        return channelIdHex == other.channelIdHex &&
            keyBytes.contentEquals(other.keyBytes) &&
            name == other.name &&
            joinedAtMs == other.joinedAtMs
    }

    override fun hashCode(): Int {
        var result = channelIdHex.hashCode()
        result = 31 * result + keyBytes.contentHashCode()
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + joinedAtMs.hashCode()
        return result
    }
}

/** Fields needed to reconcile Records without reading payload BLOBs. */
internal interface EnvelopeMetadata {
    val uuid: String
    val channelIdHex: String
    val createdAtMs: Long
    val ttlSec: Int
    val hopCount: Int
    val maxHops: Int
    val receivedAtMs: Long
    val isRelayBuffer: Boolean
}

internal data class EnvelopeHeader(
    override val uuid: String,
    override val channelIdHex: String,
    override val createdAtMs: Long,
    override val ttlSec: Int,
    override val hopCount: Int,
    override val maxHops: Int,
    override val receivedAtMs: Long,
    override val isRelayBuffer: Boolean,
) : EnvelopeMetadata

internal data class StoredEnvelope(
    override val uuid: String,
    override val channelIdHex: String,
    val protocolVersion: Int,
    val flags: Int,
    override val createdAtMs: Long,
    override val ttlSec: Int,
    override val hopCount: Int,
    override val maxHops: Int,
    val payloadBytes: ByteArray,
    override val receivedAtMs: Long,
    override val isRelayBuffer: Boolean = false,
) : EnvelopeMetadata {
    /** Exact wire size in bytes of this Envelope (header + UUID + payload). */
    fun wireSizeBytes(): Int {
        return 1 + 1 + HawkNetProtocol.CHANNEL_ID_BYTES + 1 +
            uuid.toByteArray(Charsets.UTF_8).size +
            8 + 4 + 1 + 1 + 4 + payloadBytes.size
    }

    /** Shares [payloadBytes] with the returned Envelope: both are treated as immutable. */
    fun toRecordEnvelope(): RecordEnvelope = RecordEnvelope(
        protocolVersion = protocolVersion,
        flags = flags,
        channelId = HawkNetProtocol.fromHex(channelIdHex),
        uuid = uuid,
        createdAtMs = createdAtMs,
        ttlSec = ttlSec,
        maxHops = maxHops,
        hopCount = hopCount,
        payloadBytes = payloadBytes,
    )

    fun toRelayBufferEntry(): RelayBufferEntry = RelayBufferEntry(
        uuid = uuid,
        channelIdHex = channelIdHex,
        createdAtMs = createdAtMs,
        ttlSec = ttlSec,
        receivedAtMs = receivedAtMs,
        wireSizeBytes = wireSizeBytes(),
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StoredEnvelope) return false
        return uuid == other.uuid &&
            channelIdHex == other.channelIdHex &&
            protocolVersion == other.protocolVersion &&
            flags == other.flags &&
            createdAtMs == other.createdAtMs &&
            ttlSec == other.ttlSec &&
            hopCount == other.hopCount &&
            maxHops == other.maxHops &&
            payloadBytes.contentEquals(other.payloadBytes) &&
            receivedAtMs == other.receivedAtMs &&
            isRelayBuffer == other.isRelayBuffer
    }

    override fun hashCode(): Int {
        var result = uuid.hashCode()
        result = 31 * result + channelIdHex.hashCode()
        result = 31 * result + protocolVersion
        result = 31 * result + flags
        result = 31 * result + createdAtMs.hashCode()
        result = 31 * result + ttlSec
        result = 31 * result + hopCount
        result = 31 * result + maxHops
        result = 31 * result + payloadBytes.contentHashCode()
        result = 31 * result + receivedAtMs.hashCode()
        result = 31 * result + isRelayBuffer.hashCode()
        return result
    }
}

internal data class RecordKey(
    val channelIdHex: String,
    val uuid: String,
)

internal data class StoredRecordKey(
    val channelIdHex: String,
    val uuid: String,
    val isRelayBuffer: Boolean,
) {
    val key: RecordKey get() = RecordKey(channelIdHex, uuid)
}

/**
 * Blob-free projection of a Relay Buffer row: everything eviction/TTL decisions need without
 * loading `payloadBytes` into memory.
 */
internal interface RelayMetadata {
    val uuid: String
    val channelIdHex: String
    val createdAtMs: Long
    val ttlSec: Int
    val receivedAtMs: Long
    val wireSizeBytes: Int
    val key: RecordKey get() = RecordKey(channelIdHex, uuid)
}

internal data class RelayBufferEntry(
    override val uuid: String,
    override val channelIdHex: String,
    override val createdAtMs: Long,
    override val ttlSec: Int,
    override val receivedAtMs: Long,
    override val wireSizeBytes: Int,
) : RelayMetadata

internal fun RecordEnvelope.toStored(
    receivedAtMs: Long,
    hopCountOverride: Int = hopCount,
    isRelayBuffer: Boolean = false,
): StoredEnvelope =
    StoredEnvelope(
        uuid = uuid,
        channelIdHex = channelIdHex,
        protocolVersion = protocolVersion,
        flags = flags,
        createdAtMs = createdAtMs,
        ttlSec = ttlSec,
        hopCount = hopCountOverride,
        maxHops = maxHops,
        payloadBytes = payloadBytes.copyOf(),
        receivedAtMs = receivedAtMs,
        isRelayBuffer = isRelayBuffer,
    )

internal interface MeshLocalStore {
    suspend fun getAllChannels(): List<StoredChannel>
    suspend fun upsertChannel(channel: StoredChannel)
    suspend fun deleteChannel(channelIdHex: String)

    fun observeAllEnvelopes(): Flow<List<StoredEnvelope>>
    fun observeEnvelopesByChannel(channelIdHex: String): Flow<List<StoredEnvelope>>
    suspend fun getEnvelopesByChannel(channelIdHex: String): List<StoredEnvelope>
    suspend fun getAllEnvelopes(): List<StoredEnvelope>

    suspend fun getManifestMetadata(): List<EnvelopeMetadata> = getAllEnvelopes()
    suspend fun getRelayBufferEnvelopes(): List<StoredEnvelope>

    /** Relay Buffer metadata ordered oldest first (`receivedAtMs ASC, uuid ASC`), without payload blobs. */
    suspend fun getRelayBufferEntries(): List<RelayBufferEntry> =
        getRelayBufferEnvelopes().map { it.toRelayBufferEntry() }

    /** Relay Buffer record count and total wire bytes, computed without loading payload blobs. */
    suspend fun getRelayBufferTotals(): RelayBufferSnapshot {
        val entries = getRelayBufferEntries()
        return RelayBufferSnapshot(entries.size, entries.sumOf { it.wireSizeBytes.toLong() })
    }

    /** Number of non-Relay-Buffer Records whose Channel is in [subscribedChannelIds]. */
    suspend fun countSubscribedRecords(subscribedChannelIds: Set<String>): Int =
        getAllEnvelopes().count { !it.isRelayBuffer && it.channelIdHex in subscribedChannelIds }

    suspend fun containsRecord(key: RecordKey): Boolean =
        getByUuids(listOf(key.uuid)).any { it.channelIdHex == key.channelIdHex }

    suspend fun getAllRecordKeys(): List<StoredRecordKey>
    suspend fun getAllUuidsSorted(): List<String>
    suspend fun getByUuids(uuids: List<String>): List<StoredEnvelope>

    suspend fun getWantedKeys(uuids: List<String>): List<StoredRecordKey>

    suspend fun getByKeys(keys: List<RecordKey>): List<StoredEnvelope>
    suspend fun insertIgnore(envelope: StoredEnvelope): Boolean
    suspend fun deleteRelayEntry(key: RecordKey)
    suspend fun deleteByKeys(keys: List<RecordKey>)
    suspend fun markChannelSubscribed(channelIdHex: String)
    suspend fun deleteByChannel(channelIdHex: String)
    suspend fun deleteAll()
}

internal interface MeshConnection {
    val remoteAddress: String
    val mtu: Int
    val incomingFrames: ReceiveChannel<ByteArray>
    suspend fun sendFrame(frame: ByteArray)
    fun close()
}

internal interface MeshTransportCallbacks {
    fun onAdvertisementReceived(address: String, rssi: Int, serviceData: ByteArray)
    fun onIncomingConnection(connection: MeshConnection)
    fun onTransportLog(message: String)
}

internal enum class MeshScanMode {
    LOW_LATENCY,
    BALANCED,
}

internal sealed class MeshTransportStartResult {
    data object Started : MeshTransportStartResult()
    data class Failed(
        val reason: HawkNetErrorReason,
        val message: String,
    ) : MeshTransportStartResult()
}

internal interface MeshTransport {
    fun start(callbacks: MeshTransportCallbacks): MeshTransportStartResult
    fun stop()
    suspend fun updateAdvertisement(serviceData: ByteArray)
    fun updateRadioMode(radioMode: HawkNetRadioMode) {}
    fun updateScanMode(scanMode: MeshScanMode) {}
    fun pruneDevices(activeAddresses: Set<String>) {}
    suspend fun openSession(peerAddress: String, peerIdHex: String): MeshConnection?
}

internal data class MeshEngineConfig(
    val schedulerIntervalMs: Long = 500L,
    val stalePeerTimeoutMs: Long = 25_000L,
    val idleStalePeerTimeoutMs: Long = 30_000L,
    val syncRetryCooldownMs: Long = 4_000L,
    val maxSyncRetryBackoffMs: Long = 30_000L,
    val digestDebounceMs: Long = 150L,
    val sessionTimeoutMs: Long = 90_000L,
    val sessionIdleFrameTimeoutMs: Long = 20_000L,
    val relayBuffer: RelayBufferConfig = RelayBufferConfig(),
    val powerMode: HawkNetPowerMode = HawkNetPowerMode.ADAPTIVE,
    val relayRole: HawkNetRelayRole = HawkNetRelayRole.AUTO,
    val backboneDeferralWindowMs: Long = 8_000L,
    val trickleQuietAfterMs: Long = 15_000L,
    val trickleIdleAfterMs: Long = 60_000L,
    val scanModeCooldownMs: Long = 15_000L,
    /** Max rate at which RSSI/lastSeen-only scan updates are pushed to the `peers` / `stats` flows. */
    val peerListPublishIntervalMs: Long = 1_000L,
    val gattOnly: Boolean = false,
    /** Min interval between structural (new peer / digest change) `peers` flow publishes under scan floods. */
    val structuralPeerListPublishIntervalMs: Long = 250L,
    /** Min interval between digest-change cooldown resets for the same Peer. */
    val digestResetCooldownMs: Long = PeerTracker.DEFAULT_DIGEST_RESET_COOLDOWN_MS,
    /** Experimental routing changes under evaluation in the simulator (#76). All off by default. */
    val routing: RoutingOptions = RoutingOptions(),
)

/**
 * Experimental routing changes from the subscriber-aware routing redesign (#76), each off by default so the
 * simulator can compare them against v1 behaviour. They are not part of `PROTOCOL.md` until #86.
 */
internal data class RoutingOptions(
    /**
     * Member Sync (#79): a Record moves between two Peers subscribed to its Channel with no hop limit.
     * Foreign Carriage keeps every guardrail.
     */
    val memberSyncIgnoresHopLimit: Boolean = false,
    /**
     * Foreign Hop Count reset (#80): a subscriber serving its Channel's Records sends them with a hop count of at
     * most this value, so the hop limit counts only hops since the Record last left a subscriber. `3`
     * ([HawkNetProtocol.SPRAY_MAX_HOPS] + 1) sends them straight into Focus; `0` lets them Spray again.
     * A lower stored hop count (a publisher's own Records) is sent unchanged. Null keeps v1.
     */
    val subscriberHopReset: Int? = null,
    /**
     * Hop limit override (#80 sweep): replaces the configured `RelayBufferConfig.maxHops`, and this Peer's
     * publishes carry it as their Envelope `maxHops`. Null keeps v1 (8, or the configured value).
     */
    val hopLimit: Int? = null,
    val focus: FocusMode = FocusMode.OFF,
    val anchors: Boolean = false,
    val sharedAnchors: Boolean = false,
    val copyTickets: Boolean = false,
    val compactManifest: Boolean = false,
    val compactWant: Boolean = false,
    val coalesceSync: Boolean = false,
) {
    init {
        require(!sharedAnchors || anchors) { "shared-anchors requires anchors" }
        require(subscriberHopReset == null || subscriberHopReset in 0..HawkNetProtocol.SPRAY_MAX_HOPS + 1) {
            "subscriberHopReset must be in 0..${HawkNetProtocol.SPRAY_MAX_HOPS + 1}"
        }
        require(hopLimit == null || hopLimit in 1..RelayBufferConfig.MAX_HOPS_CEILING) {
            "hopLimit must be in 1..${RelayBufferConfig.MAX_HOPS_CEILING}"
        }
    }

    /** The Relay Buffer config with [hopLimit] applied. */
    fun applyTo(config: RelayBufferConfig): RelayBufferConfig = hopLimit?.let { config.copy(maxHops = it) } ?: config

    companion object {
        private const val HOP_LIMIT_PREFIX = "hop-limit-"

        /** Simulator flag names (`-Prouting=a,b`), mapped to the option each turns on. `hop-limit-<n>` is also accepted. */
        val FLAGS: Map<String, (RoutingOptions) -> RoutingOptions> = linkedMapOf(
            "compact-want" to { it.copy(compactWant = true) },
            "coalesce-sync" to { it.copy(coalesceSync = true) },
            "compact-manifest" to { it.copy(compactManifest = true) },
            "copy-tickets" to { it.copy(copyTickets = true) },
            "anchors" to { it.copy(anchors = true) },
            "shared-anchors" to { it.copy(sharedAnchors = true) },
            "focus-ranked" to { it.copy(focus = FocusMode.RANKED) },
            "focus-adaptive" to { it.copy(focus = FocusMode.ADAPTIVE) },
            "focus-strict" to { it.copy(focus = FocusMode.STRICT) },
            "member-sync" to { it.copy(memberSyncIgnoresHopLimit = true) },
            "hop-reset" to { it.copy(subscriberHopReset = HawkNetProtocol.SPRAY_MAX_HOPS + 1) },
            "hop-reset-0" to { it.copy(subscriberHopReset = 0) },
        )

        /** Parses a comma-separated `-Prouting` value; blank or `none` means v1 behaviour. */
        fun parse(value: String?): RoutingOptions {
            val names = value.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() && it != "none" }
            // Resolve the prerequisite first so flag order does not matter.
            return names.fold(RoutingOptions(anchors = "anchors" in names)) { acc, name ->
                val limit = name.removePrefix(HOP_LIMIT_PREFIX).takeIf { name.startsWith(HOP_LIMIT_PREFIX) }?.toIntOrNull()
                if (limit != null) {
                    acc.copy(hopLimit = limit)
                } else {
                    val apply = requireNotNull(FLAGS[name]) {
                        "Unknown routing option '$name'. Known: ${FLAGS.keys.joinToString()}, $HOP_LIMIT_PREFIX<n>"
                    }
                    apply(acc)
                }
            }
        }
    }

    /** The flag names turned on, for run metadata and replay commands (`none` when all are off). */
    fun flagNames(): String = buildList {
        if (memberSyncIgnoresHopLimit) add("member-sync")
        when (subscriberHopReset) {
            null -> Unit
            HawkNetProtocol.SPRAY_MAX_HOPS + 1 -> add("hop-reset")
            0 -> add("hop-reset-0")
            else -> add("hop-reset-$subscriberHopReset")
        }
        when (focus) {
            FocusMode.RANKED -> add("focus-ranked")
            FocusMode.ADAPTIVE -> add("focus-adaptive")
            FocusMode.STRICT -> add("focus-strict")
            FocusMode.OFF -> Unit
        }
        if (compactWant) add("compact-want")
        if (coalesceSync) add("coalesce-sync")
        if (compactManifest) add("compact-manifest")
        if (copyTickets) add("copy-tickets")
        if (anchors) add("anchors")
        if (sharedAnchors) add("shared-anchors")
        hopLimit?.let { add("$HOP_LIMIT_PREFIX$it") }
    }.ifEmpty { listOf("none") }.joinToString(",")
}
