package org.frc2713.hawknet.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
internal interface ChannelDao {
    @Query("SELECT * FROM channels ORDER BY joinedAtMs ASC")
    suspend fun getAll(): List<ChannelEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(channel: ChannelEntity)

    @Query("DELETE FROM channels WHERE channelIdHex = :channelIdHex")
    suspend fun deleteById(channelIdHex: String)
}
