package org.frc2713.blemesh.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import java.util.concurrent.ConcurrentHashMap

@Database(entities = [RecordEntity::class], version = 1, exportSchema = false)
internal abstract class MeshDatabase : RoomDatabase() {
    abstract fun recordDao(): RecordDao

    companion object {
        private val instances = ConcurrentHashMap<String, MeshDatabase>()

        fun getInstance(context: Context, dbName: String): MeshDatabase {
            return instances.computeIfAbsent(dbName) {
                Room.databaseBuilder(
                    context.applicationContext,
                    MeshDatabase::class.java,
                    dbName,
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
            }
        }
    }
}
