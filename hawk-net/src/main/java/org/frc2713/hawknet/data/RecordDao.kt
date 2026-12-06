package org.frc2713.hawknet.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
internal interface RecordDao {
    @Query("SELECT * FROM records ORDER BY receivedAtMs DESC")
    fun observeAll(): Flow<List<RecordEntity>>

    @Query("SELECT * FROM records WHERE channelIdHex = :channelIdHex ORDER BY receivedAtMs DESC")
    fun observeByChannel(channelIdHex: String): Flow<List<RecordEntity>>

    @Query("SELECT * FROM records WHERE channelIdHex = :channelIdHex ORDER BY receivedAtMs DESC")
    suspend fun getByChannel(channelIdHex: String): List<RecordEntity>

    @Query("SELECT * FROM records")
    suspend fun getAll(): List<RecordEntity>

    @Query("SELECT * FROM records WHERE isRelayBuffer = 1 ORDER BY receivedAtMs ASC, uuid ASC")
    suspend fun getRelayBufferOldestFirst(): List<RecordEntity>

    @Query("SELECT uuid FROM records ORDER BY uuid ASC")
    suspend fun getAllUuidsSorted(): List<String>

    @Query("SELECT * FROM records WHERE uuid IN (:uuids)")
    suspend fun getByUuids(uuids: List<String>): List<RecordEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(record: RecordEntity): Long

    @Query("DELETE FROM records WHERE uuid IN (:uuids)")
    suspend fun deleteByUuids(uuids: List<String>)

    @Query("UPDATE records SET isRelayBuffer = 0 WHERE channelIdHex = :channelIdHex")
    suspend fun markChannelSubscribed(channelIdHex: String)

    @Query("DELETE FROM records WHERE channelIdHex = :channelIdHex")
    suspend fun deleteByChannel(channelIdHex: String)

    @Query("DELETE FROM records")
    suspend fun deleteAll()
}
