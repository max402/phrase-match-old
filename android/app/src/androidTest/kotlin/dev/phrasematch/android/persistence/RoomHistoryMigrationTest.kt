package dev.phrasematch.android.persistence

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Feature 3 (AC13): the explicit 2 → 3 migration. The test builds a real
 * version-2 file by hand from the committed 2.json DDL — one device-history
 * row and one cached server-history row — and hands it to
 * `PhraseMatchDatabase.open`, which must run `MIGRATION_2_3`, have Room
 * validate the result against the exported version-3 schema, keep the
 * device row with outcome `completed`, and drop the server-history cache.
 */
@RunWith(AndroidJUnit4::class)
class RoomHistoryMigrationTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val databases = mutableListOf<PhraseMatchDatabase>()
    private val databaseFileNames = mutableListOf<String>()
    private var databaseCounter = 0

    private val targetContext: Context
        get() = instrumentation.targetContext

    private val backend = "https://pilot.example.org"

    @After
    fun closeAndDeleteDatabases() {
        databases.forEach { runCatching { it.close() } }
        databases.clear()
        databaseFileNames.forEach { name ->
            val path = targetContext.getDatabasePath(name)
            runCatching { path.delete() }
            runCatching { java.io.File(path.parentFile, "$name-wal").delete() }
            runCatching { java.io.File(path.parentFile, "$name-shm").delete() }
            runCatching { java.io.File(path.parentFile, "$name-journal").delete() }
        }
        databaseFileNames.clear()
    }

    @Test
    fun versionTwoRowsSurviveTheUpgradeToThree() = runTest {
        databaseCounter += 1
        val name = "room-history-migration-$databaseCounter-${System.nanoTime()}.db"
        databaseFileNames += name
        val cardId = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"
        val entryId = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d"
        val phrase = "  Сделать  ИЗ Мухи  слона  "
        val completedAt = Instant.parse("2026-12-11T10:05:02.500000Z")

        SQLiteDatabase.openDatabase(
            targetContext.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
        ).use { raw ->
            // The version-2 schema exactly as 2.json exports it.
            raw.execSQL(
                "CREATE TABLE IF NOT EXISTS `cards` " +
                    "(`backend` TEXT NOT NULL, `card_id` TEXT NOT NULL, " +
                    "`normalized_phrase` TEXT NOT NULL, `revision` INTEGER NOT NULL, " +
                    "`card_json` TEXT NOT NULL, PRIMARY KEY(`backend`, `card_id`))",
            )
            raw.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `cards_backend_normalized_phrase` " +
                    "ON `cards` (`backend`, `normalized_phrase`)",
            )
            raw.execSQL(
                "CREATE TABLE IF NOT EXISTS `device_history` " +
                    "(`insertion_order` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`backend` TEXT NOT NULL, `id` TEXT NOT NULL, `card_id` TEXT NOT NULL, " +
                    "`phrase` TEXT NOT NULL, `completed_at` TEXT NOT NULL)",
            )
            raw.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `device_history_backend_id` " +
                    "ON `device_history` (`backend`, `id`)",
            )
            raw.execSQL(
                "CREATE INDEX IF NOT EXISTS `device_history_backend_order` " +
                    "ON `device_history` (`backend`, `insertion_order`)",
            )
            raw.execSQL(
                "CREATE TABLE IF NOT EXISTS `server_history` " +
                    "(`backend` TEXT NOT NULL, `id` TEXT NOT NULL, `card_id` TEXT NOT NULL, " +
                    "`phrase` TEXT NOT NULL, `source_language` TEXT NOT NULL, " +
                    "`looked_up_at` TEXT NOT NULL, PRIMARY KEY(`backend`, `id`))",
            )
            raw.execSQL(
                "CREATE TABLE IF NOT EXISTS room_master_table " +
                    "(id INTEGER PRIMARY KEY, identity_hash TEXT)",
            )
            // The identity hash 2.json exports for version 2.
            raw.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) " +
                    "VALUES (42, 'f555776311c83189b8dadaa1a13d6d05')",
            )
            raw.execSQL(
                "INSERT INTO device_history (backend, id, card_id, phrase, completed_at) " +
                    "VALUES (?, ?, ?, ?, ?)",
                arrayOf(backend, entryId, cardId, phrase, completedAt.toString()),
            )
            raw.execSQL(
                "INSERT INTO server_history " +
                    "(backend, id, card_id, phrase, source_language, looked_up_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf(
                    backend, "9007199254740997", cardId, "делать из мухи слона",
                    "ru", "2026-12-11T10:06:12.089154Z",
                ),
            )
            raw.version = 2
        }

        // Opening through the app's only builder runs MIGRATION_2_3; Room
        // validates the migrated file against the exported version-3 schema,
        // so a divergent migration throws instead of passing silently.
        val database = PhraseMatchDatabase.open(targetContext, name)
        databases += database
        val store = RoomCardStore(database, backend)

        val history = store.deviceHistory().first()
        assertEquals(1, history.size)
        assertEquals(UUID.fromString(entryId), history.single().id)
        assertEquals(UUID.fromString(cardId), history.single().cardId)
        assertEquals(phrase, history.single().phrase)
        assertEquals(completedAt, history.single().completedAt)
        assertEquals("completed", history.single().outcome)
        // The server-history cache is dropped and recreated empty.
        assertTrue(store.serverHistory().first().isEmpty())

        // The nullable-card columns accept a failure row after the upgrade.
        store.recordFailure("небывалая фраза", "unsupported_phrase", completedAt)
        val afterFailure = store.deviceHistory().first()
        assertEquals(2, afterFailure.size)
        assertEquals("небывалая фраза", afterFailure.last().phrase)
        assertNull(afterFailure.last().cardId)
        assertEquals("unsupported_phrase", afterFailure.last().outcome)

        // The file is now version 3 and the device row survived untouched.
        SQLiteDatabase.openDatabase(
            targetContext.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        ).use { raw ->
            assertEquals(3, raw.version)
            raw.rawQuery("SELECT count(*) FROM device_history", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(2, cursor.getInt(0))
            }
            raw.rawQuery("SELECT count(*) FROM server_history", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
        }
    }
}
