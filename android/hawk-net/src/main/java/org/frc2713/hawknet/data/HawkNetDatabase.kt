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
    version = 5,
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

        /** v5 scopes the `records` primary key to `(channelIdHex, uuid)` to prevent cross-channel shadowing. */
        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `records_v5` (
                        `uuid` TEXT NOT NULL,
                        `channelIdHex` TEXT NOT NULL,
                        `protocolVersion` INTEGER NOT NULL,
                        `flags` INTEGER NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `ttlSec` INTEGER NOT NULL,
                        `hopCount` INTEGER NOT NULL,
                        `maxHops` INTEGER NOT NULL,
                        `payloadBytes` BLOB NOT NULL,
                        `receivedAtMs` INTEGER NOT NULL,
                        `isRelayBuffer` INTEGER NOT NULL,
                        PRIMARY KEY(`channelIdHex`, `uuid`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `records_v5` (
                        `uuid`, `channelIdHex`, `protocolVersion`, `flags`, `createdAtMs`,
                        `ttlSec`, `hopCount`, `maxHops`, `payloadBytes`, `receivedAtMs`, `isRelayBuffer`
                    )
                    SELECT
                        `uuid`, `channelIdHex`, `protocolVersion`, `flags`, `createdAtMs`,
                        `ttlSec`, `hopCount`, `maxHops`, `payloadBytes`, `receivedAtMs`, `isRelayBuffer`
                    FROM `records`
                    """.trimIndent(),
                )
                db.execSQL("DROP TABLE `records`")
                db.execSQL("ALTER TABLE `records_v5` RENAME TO `records`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_records_channelIdHex_receivedAtMs` ON `records` (`channelIdHex`, `receivedAtMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_records_isRelayBuffer_receivedAtMs` ON `records` (`isRelayBuffer`, `receivedAtMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_records_receivedAtMs` ON `records` (`receivedAtMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_records_uuid` ON `records` (`uuid`)")
            }
        }

        fun getInstance(context: Context, dbName: String): HawkNetDatabase {
            return instances.computeIfAbsent(dbName) {
                Room.databaseBuilder(
                    context.applicationContext,
                    HawkNetDatabase::class.java,
                    dbName,
                )
                    .addMigrations(MIGRATION_3_4, MIGRATION_4_5)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
            }
        }
    }
}
