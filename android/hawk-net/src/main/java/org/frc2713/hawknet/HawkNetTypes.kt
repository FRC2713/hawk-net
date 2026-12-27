package org.frc2713.hawknet

import java.util.UUID

/**
 * Common record type tags used across FRC scouting apps.
 * The mesh transport accepts any non-blank string up to 64 UTF-8 bytes.
 */
object RecordTypes {
    const val MATCH_REPORT = "match_report"
    const val SCHEDULE = "schedule"
    const val ASSIGNMENT = "assignment"
    const val HEARTBEAT = "heartbeat"
    const val SUPER_SCOUT_NOTE = "super_scout_note"
    const val PIT_REPORT = "pit_report"
}

/**
 * Decrypted immutable JSON Record synced within an encrypted [HawkNetChannel].
 */
data class HawkNetRecord(
    val uuid: String,
    val channelIdHex: String,
    val recordType: String,
    val jsonPayload: String,
    val originPeerId: String,
    val hopCount: Int,
    val createdAtMs: Long,
    val receivedAtMs: Long,
)

/**
 * Raw wire-level Envelope carrying an encrypted Record payload and cleartext Envelope fields.
 *
 * Exposed for blind encrypted export (such as via `:hawk-net-bridge`) without decrypting
 * the payload or requiring Channel membership.
 */
data class HawkNetEnvelope(
    val uuid: String,
    val channelIdHex: String,
    val protocolVersion: Int,
    val flags: Int,
    val createdAtMs: Long,
    val ttlSec: Int,
    val hopCount: Int,
    val maxHops: Int,
    val payloadBytes: ByteArray,
    val receivedAtMs: Long,
    val isRelayBuffer: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HawkNetEnvelope) return false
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

/**
 * 2-bit Relay Willingness level advertised in Scan Response `flags` bits `0..1`.
 *
 * Allows dense venues to steer foreign Relay Buffer traffic through plugged-in or dedicated
 * Backbone Peers while conserving battery on low-battery tablets.
 */
enum class RelayWillingness(val wireValue: Int, val label: String) {
    /** Low battery (< 20%) or BATTERY_SAVER power mode; reduced foreign pull cap (16/session). */
    MINIMAL(0, "Minimal"),

    /** Standard battery-powered Peer (default). */
    NORMAL(1, "Normal"),

    /** Plugged-in / charging Peer or opt-in background HawkNetService relay. */
    PREFERRED(2, "Preferred"),

    /** Explicitly configured Lead Scout / dedicated relay / pit bridge (16 MB Relay Buffer). */
    BACKBONE(3, "Backbone"),
    ;

    companion object {
        fun fromWireValue(value: Int): RelayWillingness = when (value and 0x03) {
            0 -> MINIMAL
            1 -> NORMAL
            2 -> PREFERRED
            else -> BACKBONE
        }
    }
}

/**
 * Policy configuring how a Peer selects its advertised [RelayWillingness] level.
 */
enum class HawkNetRelayRole {
    /** Automatically derives willingness from battery/charging state, power mode, and service state. */
    AUTO,

    /** Explicitly pin [RelayWillingness.MINIMAL]. */
    MINIMAL,

    /** Explicitly pin [RelayWillingness.NORMAL]. */
    NORMAL,

    /** Explicitly pin [RelayWillingness.PREFERRED]. */
    PREFERRED,

    /** Explicitly pin [RelayWillingness.BACKBONE] (Lead Scout / dedicated relay / pit bridge). */
    BACKBONE,
}

/**
 * Snapshot of a nearby Peer discovered over BLE.
 */
data class HawkNetPeer(
    val peerIdHex: String,
    val address: String,
    val rssi: Int,
    val digestHex: String,
    val isInSync: Boolean,
    val isSyncing: Boolean,
    val weInitiate: Boolean,
    val lastSeenMs: Long,
    val relayWillingness: RelayWillingness = RelayWillingness.NORMAL,
)

/**
 * Power-management preset controlling Adaptive Trickle BLE advertising and scanning intervals.
 */
enum class HawkNetPowerMode {
    /** 3-tier Adaptive Trickle backoff driven by Mesh activity (default). */
    ADAPTIVE,

    /** Permanently stays in [HawkNetRadioMode.ACTIVE] (~100 ms advertising + low-latency scanning). */
    LOW_LATENCY,

    /** Stays in reduced duty cycles ([HawkNetRadioMode.QUIET] / [HawkNetRadioMode.IDLE]) to save battery. */
    BATTERY_SAVER,
}

/**
 * Live BLE radio duty-cycle tier managed by Adaptive Trickle timing.
 */
enum class HawkNetRadioMode {
    /** 0–15s since last activity: ~100 ms advertising + low-latency scanning. */
    ACTIVE,

    /** 15–60s idle: ~250 ms advertising + low-latency scanning. */
    QUIET,

    /** 60s+ idle: ~1000 ms advertising + balanced scanning. */
    IDLE,
}

/**
 * Live, privacy-preserving Mesh telemetry snapshot for the local Peer.
 *
 * All counters are derived locally from BLE advertisements, local storage, and per-Channel
 * Manifests exchanged inside Sync Sessions—no team identity or Channel names are ever
 * broadcast over BLE or exposed to non-member Peers.
 */
data class HawkNetStats(
    val nearbyPeersTotal: Int = 0,
    val nearbySameChannelPeers: Int = 0,
    val subscribedRecordCount: Int = 0,
    val relayBufferRecordCount: Int = 0,
    val relayBufferBytes: Long = 0L,
    val recordsRelayedForOthers: Long = 0L,
    val radioMode: HawkNetRadioMode = HawkNetRadioMode.ACTIVE,
    val localRelayWillingness: RelayWillingness = RelayWillingness.NORMAL,
    val relayBufferMaxBytes: Long = RelayBufferConfig.DEFAULT_MAX_TOTAL_BYTES,
)

/**
 * Configurable resource guardrails for the bounded Relay Buffer holding foreign Channel Records.
 *
 * Subscribed Channel Records are stored durably and are never evicted by these quotas.
 */
data class RelayBufferConfig(
    val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    val maxPerChannelBytes: Long = DEFAULT_MAX_PER_CHANNEL_BYTES,
    val foreignTtlSec: Int = DEFAULT_FOREIGN_TTL_SEC,
    val maxHops: Int = DEFAULT_MAX_HOPS,
    val maxForeignPullPerSession: Int = DEFAULT_MAX_FOREIGN_PULL_PER_SESSION,
) {
    init {
        require(maxTotalBytes in 1L..MAX_TOTAL_BYTES_CEILING) {
            "maxTotalBytes must be in 1..$MAX_TOTAL_BYTES_CEILING"
        }
        val effectivePerChannelCeiling = minOf(maxTotalBytes, MAX_PER_CHANNEL_BYTES_CEILING)
        require(maxPerChannelBytes in 1L..effectivePerChannelCeiling) {
            "maxPerChannelBytes must be in 1..$effectivePerChannelCeiling"
        }
        require(foreignTtlSec in 1..MAX_FOREIGN_TTL_SEC_CEILING) {
            "foreignTtlSec must be in 1..$MAX_FOREIGN_TTL_SEC_CEILING"
        }
        require(maxHops in 1..MAX_HOPS_CEILING) {
            "maxHops must be in 1..$MAX_HOPS_CEILING"
        }
        require(maxForeignPullPerSession in 0..MAX_FOREIGN_PULL_CEILING) {
            "maxForeignPullPerSession must be in 0..$MAX_FOREIGN_PULL_CEILING"
        }
    }

    companion object {
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 4L * 1024L * 1024L // 4 MB
        const val DEFAULT_MAX_PER_CHANNEL_BYTES: Long = 512L * 1024L // 512 KB
        const val DEFAULT_FOREIGN_TTL_SEC: Int = 7_200 // 2 hours
        const val DEFAULT_MAX_HOPS: Int = 8
        const val DEFAULT_MAX_FOREIGN_PULL_PER_SESSION: Int = 64

        const val BACKBONE_MAX_TOTAL_BYTES: Long = 16L * 1024L * 1024L // 16 MB
        const val BACKBONE_MAX_PER_CHANNEL_BYTES: Long = 1L * 1024L * 1024L // 1 MB
        const val MINIMAL_MAX_FOREIGN_PULL_PER_SESSION: Int = 16

        const val MAX_TOTAL_BYTES_CEILING: Long = 32L * 1024L * 1024L // 32 MB
        const val MAX_PER_CHANNEL_BYTES_CEILING: Long = 4L * 1024L * 1024L // 4 MB
        const val MAX_FOREIGN_TTL_SEC_CEILING: Int = 86_400 // 24 hours
        const val MAX_HOPS_CEILING: Int = 32
        const val MAX_FOREIGN_PULL_CEILING: Int = 256

        private val DEFAULT = RelayBufferConfig()

        /**
         * Returns the effective [RelayBufferConfig] for [willingness], scaling each role-affected
         * field independently when it remains at its default value while preserving any
         * caller-customized fields.
         */
        fun effectiveFor(
            configured: RelayBufferConfig,
            willingness: RelayWillingness,
        ): RelayBufferConfig = when (willingness) {
            RelayWillingness.BACKBONE -> {
                val scaledMaxTotalBytes = if (configured.maxTotalBytes == DEFAULT.maxTotalBytes) {
                    BACKBONE_MAX_TOTAL_BYTES
                } else {
                    configured.maxTotalBytes
                }
                val scaledMaxPerChannelBytes = if (configured.maxPerChannelBytes == DEFAULT.maxPerChannelBytes) {
                    minOf(BACKBONE_MAX_PER_CHANNEL_BYTES, scaledMaxTotalBytes)
                } else {
                    configured.maxPerChannelBytes
                }
                configured.copy(
                    maxTotalBytes = scaledMaxTotalBytes,
                    maxPerChannelBytes = scaledMaxPerChannelBytes,
                )
            }
            RelayWillingness.MINIMAL -> {
                val scaledMaxForeignPull = if (configured.maxForeignPullPerSession == DEFAULT.maxForeignPullPerSession) {
                    MINIMAL_MAX_FOREIGN_PULL_PER_SESSION
                } else {
                    configured.maxForeignPullPerSession
                }
                configured.copy(maxForeignPullPerSession = scaledMaxForeignPull)
            }
            RelayWillingness.NORMAL,
            RelayWillingness.PREFERRED,
            -> configured
        }
    }
}

/**
 * Optional configuration for tuning or isolating a BLE Mesh instance.
 *
 * All production HawkNet apps should keep [DEFAULT_SERVICE_UUID] so every Peer at an FRC
 * venue participates in the same shared Mesh while Channels remain end-to-end encrypted.
 * Custom [serviceUuid] overrides are intended solely for isolated lab or unit testing.
 */
data class HawkNetConfig(
    val serviceUuid: UUID = DEFAULT_SERVICE_UUID,
    val databaseName: String = "hawk_net.db",
    val relayBuffer: RelayBufferConfig = RelayBufferConfig(),
    val powerMode: HawkNetPowerMode = HawkNetPowerMode.ADAPTIVE,
    val relayRole: HawkNetRelayRole = HawkNetRelayRole.AUTO,
) {
    companion object {
        val DEFAULT_SERVICE_UUID: UUID = UUID.fromString("27130001-7268-7220-7363-6f7574696e67")
    }
}

/**
 * Typed failure reasons surfaced by [HawkNetClient.start] and [HawkNetState.Error].
 */
enum class HawkNetErrorReason {
    /** One or more Android 12+ Bluetooth runtime permissions are not granted. */
    MISSING_PERMISSIONS,

    /** Bluetooth adapter is turned off. */
    BLUETOOTH_DISABLED,

    /** Device lacks Bluetooth or BLE advertiser/scanner hardware support. */
    BLE_UNSUPPORTED,

    /** Opening the local BLE GATT server failed. */
    GATT_SERVER_FAILED,

    /** [HawkNetClient.close] has already been called on this client. */
    CLIENT_CLOSED,
}

/**
 * Lifecycle and error state exposed by [HawkNetClient.state].
 */
sealed class HawkNetState {
    /** Mesh is intentionally stopped. */
    data object Stopped : HawkNetState()

    /** Mesh BLE transport is active (advertising, scanning, and accepting Sync Sessions). */
    data object Running : HawkNetState()

    /** The last [HawkNetClient.start] call failed with a typed [reason] and diagnostic [message]. */
    data class Error(
        val reason: HawkNetErrorReason,
        val message: String,
    ) : HawkNetState()
}

/**
 * Typed outcome returned by [HawkNetClient.start].
 */
sealed class HawkNetStartResult {
    /** BLE transport started and the Mesh is now running. */
    data object Started : HawkNetStartResult()

    /** Mesh was already running; no-op. */
    data object AlreadyRunning : HawkNetStartResult()

    /** BLE transport failed to start; see [reason] and [message]. */
    data class Failure(
        val reason: HawkNetErrorReason,
        val message: String,
    ) : HawkNetStartResult()
}
