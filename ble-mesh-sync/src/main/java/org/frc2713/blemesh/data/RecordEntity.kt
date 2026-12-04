package org.frc2713.blemesh.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "records",
    indices = [Index(value = ["recordType", "createdAtMs"])],
)
internal data class RecordEntity(
    @PrimaryKey val uuid: String,
    val recordType: String,
    val jsonPayload: String,
    val originPeerId: String,
    val hopCount: Int,
    val createdAtMs: Long,
    val receivedAtMs: Long,
)
