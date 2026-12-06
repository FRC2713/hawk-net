package org.frc2713.hawknet.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "channels")
internal data class ChannelEntity(
    @PrimaryKey val channelIdHex: String,
    val keyBytes: ByteArray,
    val name: String?,
    val joinedAtMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChannelEntity) return false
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
