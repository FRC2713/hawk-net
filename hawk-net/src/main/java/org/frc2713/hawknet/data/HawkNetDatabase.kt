package org.frc2713.hawknet.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import java.util.concurrent.ConcurrentHashMap

@Database(
    entities = [RecordEntity::class, ChannelEntity::class],
    version = 3,
    exportSchema = false,
)
internal abstract class HawkNetDatabase : RoomDatabase() {
    abstract fun recordDao(): RecordDao
    abstract fun channelDao(): ChannelDao

    companion object {
        private val instances = ConcurrentHashMap<String, HawkNetDatabase>()

        fun getInstance(context: Context, dbName: String): HawkNetDatabase {
            return instances.computeIfAbsent(dbName) {
                Room.databaseBuilder(
                    context.applicationContext,
                    HawkNetDatabase::class.java,
                    dbName,
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
            }
        }
    }
}
