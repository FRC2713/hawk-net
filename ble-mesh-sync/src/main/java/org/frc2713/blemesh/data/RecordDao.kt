package org.frc2713.blemesh.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
internal interface RecordDao {
    @Query("SELECT * FROM records ORDER BY receivedAtMs DESC")
    fun observeAll(): Flow<List<RecordEntity>>

    @Query("SELECT * FROM records WHERE recordType = :recordType ORDER BY receivedAtMs DESC")
    fun observeByType(recordType: String): Flow<List<RecordEntity>>

    @Query("SELECT * FROM records WHERE recordType = :recordType ORDER BY createdAtMs DESC LIMIT 1")
    suspend fun getLatestByType(recordType: String): RecordEntity?

    @Query("SELECT uuid FROM records ORDER BY uuid ASC")
    suspend fun getAllUuidsSorted(): List<String>

    @Query("SELECT * FROM records WHERE uuid IN (:uuids)")
    suspend fun getByUuids(uuids: List<String>): List<RecordEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(record: RecordEntity): Long

    @Query("DELETE FROM records")
    suspend fun deleteAll()
}
