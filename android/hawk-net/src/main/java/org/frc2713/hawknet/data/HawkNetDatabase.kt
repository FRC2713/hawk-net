package org.frc2713.hawknet.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.concurrent.ConcurrentHashMap

@Database(
    entities = [RecordEntity::class, ChannelEntity::class],
    version = 4,
    exportSchema = false,
)
internal abstract class HawkNetDatabase : RoomDatabase() {
    abstract fun recordDao(): RecordDao
    abstract fun channelDao(): ChannelDao

    companion object {
        private val instances = ConcurrentHashMap<String, HawkNetDatabase>()

        /** v4 adds a standalone `receivedAtMs` index for the `ORDER BY receivedAtMs` observers. */
        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_records_receivedAtMs` ON `records` (`receivedAtMs`)")
            }
        }

        fun getInstance(context: Context, dbName: String): HawkNetDatabase {
            return instances.computeIfAbsent(dbName) {
                Room.databaseBuilder(
                    context.applicationContext,
                    HawkNetDatabase::class.java,
                    dbName,
                )
                    .addMigrations(MIGRATION_3_4)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
            }
        }
    }
}
