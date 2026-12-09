package org.frc2713.hawknet.data

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HawkNetDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        HawkNetDatabase::class.java,
    )

    @Test
    fun migrate3To4AddsReceivedAtIndex() {
        val dbName = "migration-test-3-to-4"
        helper.createDatabase(dbName, 3).close()
        val migrated = helper.runMigrationsAndValidate(
            dbName,
            4,
            true,
            HawkNetDatabase.MIGRATION_3_4,
        )
        migrated.close()
    }

    @Test
    fun migrate4To5RebuildsRecordsWithCompositePrimaryKey() {
        val dbName = "migration-test-4-to-5"
        val payload = byteArrayOf(9, 8, 7)

        helper.createDatabase(dbName, 4).apply {
            execSQL(
                """
                INSERT INTO records (
                    uuid, channelIdHex, protocolVersion, flags, createdAtMs,
                    ttlSec, hopCount, maxHops, payloadBytes, receivedAtMs, isRelayBuffer
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf("rec-v4", "0123456789abcdef", 1, 0, 2_000L, 7_200, 0, 8, payload, 2_100L, 0),
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(
            dbName,
            5,
            true,
            HawkNetDatabase.MIGRATION_4_5,
        )

        migrated.query("SELECT uuid, channelIdHex, payloadBytes FROM records").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("rec-v4", cursor.getString(0))
            assertEquals("0123456789abcdef", cursor.getString(1))
            assertArrayEquals(payload, cursor.getBlob(2))
        }
        migrated.close()
    }

    @Test
    fun migrate3To5PreservesChannelsAndRecords() {
        val dbName = "migration-test-3-to-5"
        val channelKey = ByteArray(32) { it.toByte() }
        val payload = byteArrayOf(1, 2, 3, 4)

        helper.createDatabase(dbName, 3).apply {
            execSQL(
                "INSERT INTO channels (channelIdHex, keyBytes, name, joinedAtMs) VALUES (?, ?, ?, ?)",
                arrayOf("0123456789abcdef", channelKey, "Team 2713", 1_000L),
            )
            execSQL(
                """
                INSERT INTO records (
                    uuid, channelIdHex, protocolVersion, flags, createdAtMs,
                    ttlSec, hopCount, maxHops, payloadBytes, receivedAtMs, isRelayBuffer
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf("rec-1", "0123456789abcdef", 1, 0, 1_500L, 7_200, 0, 8, payload, 1_600L, 0),
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(
            dbName,
            5,
            true,
            HawkNetDatabase.MIGRATION_3_4,
            HawkNetDatabase.MIGRATION_4_5,
        )

        migrated.query("SELECT channelIdHex, keyBytes, name, joinedAtMs FROM channels").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("0123456789abcdef", cursor.getString(0))
            assertArrayEquals(channelKey, cursor.getBlob(1))
            assertEquals("Team 2713", cursor.getString(2))
            assertEquals(1_000L, cursor.getLong(3))
        }

        migrated.query("SELECT uuid, channelIdHex, payloadBytes FROM records").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("rec-1", cursor.getString(0))
            assertEquals("0123456789abcdef", cursor.getString(1))
            assertArrayEquals(payload, cursor.getBlob(2))
        }

        // Verify v5 composite PK allows same uuid in a different channel
        migrated.execSQL(
            """
            INSERT INTO records (
                uuid, channelIdHex, protocolVersion, flags, createdAtMs,
                ttlSec, hopCount, maxHops, payloadBytes, receivedAtMs, isRelayBuffer
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf("rec-1", "fedcba9876543210", 1, 0, 1_700L, 7_200, 1, 8, payload, 1_800L, 1),
        )
        migrated.query("SELECT COUNT(*) FROM records WHERE uuid = 'rec-1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(2, cursor.getInt(0))
        }
        migrated.close()
    }
}
