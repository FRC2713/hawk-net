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
)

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
) {
    companion object {
        val DEFAULT_SERVICE_UUID: UUID = UUID.fromString("27130001-7268-7220-7363-6f7574696e67")
    }
}
