package org.frc2713.hawknet.data

import androidx.room.Entity
import androidx.room.Index

@Entity(
    tableName = "records",
    primaryKeys = ["channelIdHex", "uuid"],
    indices = [
        Index(value = ["channelIdHex", "receivedAtMs"]),
        Index(value = ["isRelayBuffer", "receivedAtMs"]),
        Index(value = ["receivedAtMs"]),
        Index(value = ["uuid"]),
    ],
)
internal data class RecordEntity(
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
    val isRelayBuffer: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RecordEntity) return false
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
