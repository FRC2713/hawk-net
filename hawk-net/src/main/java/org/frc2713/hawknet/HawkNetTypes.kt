package org.frc2713.hawknet

import java.util.UUID

/**
 * Common record type tags used across Team 2713 scouting apps.
 * The mesh transport accepts any non-blank string up to 64 characters.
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
 * Immutable JSON record synced across the BLE mesh.
 */
data class HawkNetRecord(
    val uuid: String,
    val recordType: String,
    val jsonPayload: String,
    val originPeerId: String,
    val hopCount: Int,
    val createdAtMs: Long,
    val receivedAtMs: Long,
)

/**
 * Snapshot of a nearby tablet discovered over BLE.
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
 * Optional configuration for isolating or tuning a BLE mesh instance.
 */
data class HawkNetConfig(
    val serviceUuid: UUID = DEFAULT_SERVICE_UUID,
    val databaseName: String = "hawk_net.db",
) {
    companion object {
        val DEFAULT_SERVICE_UUID: UUID = UUID.fromString("27130001-7268-7220-7363-6f7574696e67")
    }
}
