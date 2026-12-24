package org.frc2713.hawknet.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import org.frc2713.hawknet.engine.EnvelopeHeader

/**
 * Exact Envelope wire size computed in SQLite without materializing the payload BLOB:
 * 1+1+8+1 (version, flags, channelId, uuidLen) + 8+4+1+1+4 (createdAt, ttl, maxHops, hopCount, payloadLen).
 * Must match `StoredEnvelope.wireSizeBytes()`.
 */
private const val ENVELOPE_WIRE_SIZE_SQL = "29 + length(CAST(uuid AS BLOB)) + length(payloadBytes)"

/** Blob-free Relay Buffer row; `wireSizeBytes` = 29B fixed Envelope header + UTF-8 uuid + payload. */
internal data class RelayBufferEntryRow(
    val uuid: String,
    val channelIdHex: String,
    val createdAtMs: Long,
    val ttlSec: Int,
    val receivedAtMs: Long,
    val wireSizeBytes: Int,
)

internal data class RelayBufferTotalsRow(
    val recordCount: Int,
    val totalBytes: Long,
)

internal data class ChannelRecordCountRow(
    val channelIdHex: String,
    val recordCount: Int,
)

internal data class RecordKeyRow(
    val channelIdHex: String,
    val uuid: String,
    val isRelayBuffer: Boolean,
)

@Dao
internal interface RecordDao {
    @Query("SELECT * FROM records ORDER BY receivedAtMs DESC")
    fun observeAll(): Flow<List<RecordEntity>>

    @Query("SELECT * FROM records WHERE channelIdHex = :channelIdHex ORDER BY receivedAtMs DESC")
    fun observeByChannel(channelIdHex: String): Flow<List<RecordEntity>>

    @Query("SELECT * FROM records WHERE channelIdHex = :channelIdHex ORDER BY receivedAtMs DESC")
    suspend fun getByChannel(channelIdHex: String): List<RecordEntity>

    @Query("SELECT uuid, channelIdHex, createdAtMs, ttlSec, hopCount, maxHops, receivedAtMs, isRelayBuffer FROM records")
    suspend fun getManifestMetadata(): List<EnvelopeHeader>

    @Query("SELECT * FROM records")
    suspend fun getAll(): List<RecordEntity>

    @Query("SELECT * FROM records WHERE isRelayBuffer = 1 ORDER BY receivedAtMs ASC, uuid ASC")
    suspend fun getRelayBufferOldestFirst(): List<RecordEntity>

    @Query(
        "SELECT uuid, channelIdHex, createdAtMs, ttlSec, receivedAtMs, " +
            "($ENVELOPE_WIRE_SIZE_SQL) AS wireSizeBytes " +
            "FROM records WHERE isRelayBuffer = 1 ORDER BY receivedAtMs ASC, uuid ASC",
    )
    suspend fun getRelayBufferEntriesOldestFirst(): List<RelayBufferEntryRow>

    @Query(
        "SELECT COUNT(*) AS recordCount, COALESCE(SUM($ENVELOPE_WIRE_SIZE_SQL), 0) AS totalBytes " +
            "FROM records WHERE isRelayBuffer = 1",
    )
    suspend fun getRelayBufferTotals(): RelayBufferTotalsRow

    @Query(
        "SELECT channelIdHex, COUNT(*) AS recordCount FROM records " +
            "WHERE isRelayBuffer = 0 GROUP BY channelIdHex",
    )
    suspend fun countNonRelayByChannel(): List<ChannelRecordCountRow>

    @Query("SELECT EXISTS(SELECT 1 FROM records WHERE channelIdHex = :channelIdHex AND uuid = :uuid)")
    suspend fun contains(channelIdHex: String, uuid: String): Boolean

    @Query("SELECT channelIdHex, uuid, isRelayBuffer FROM records")
    suspend fun getAllRecordKeys(): List<RecordKeyRow>

    @Query("SELECT DISTINCT uuid FROM records ORDER BY uuid ASC")
    suspend fun getAllUuidsSorted(): List<String>

    @Query("SELECT channelIdHex, uuid, isRelayBuffer FROM records WHERE uuid IN (:uuids)")
    suspend fun getWantedKeys(uuids: List<String>): List<RecordKeyRow>

    @Query("SELECT * FROM records WHERE channelIdHex = :channelIdHex AND uuid IN (:uuids)")
    suspend fun getByChannelAndUuids(channelIdHex: String, uuids: List<String>): List<RecordEntity>

    @Query("SELECT * FROM records WHERE uuid IN (:uuids)")
    suspend fun getByUuids(uuids: List<String>): List<RecordEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(record: RecordEntity): Long

    @Query("DELETE FROM records WHERE channelIdHex = :channelIdHex AND uuid = :uuid AND isRelayBuffer = 1")
    suspend fun deleteRelayEntry(channelIdHex: String, uuid: String)

    @Query("DELETE FROM records WHERE channelIdHex = :channelIdHex AND uuid IN (:uuids)")
    suspend fun deleteByChannelAndUuids(channelIdHex: String, uuids: List<String>)

    @Query("UPDATE records SET isRelayBuffer = 0 WHERE channelIdHex = :channelIdHex")
    suspend fun markChannelSubscribed(channelIdHex: String)

    @Query("DELETE FROM records WHERE channelIdHex = :channelIdHex")
    suspend fun deleteByChannel(channelIdHex: String)

    @Query("DELETE FROM records")
    suspend fun deleteAll()
}
