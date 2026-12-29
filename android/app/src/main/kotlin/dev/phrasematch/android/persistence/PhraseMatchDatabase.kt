package dev.phrasematch.android.persistence

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import dev.phrasematch.android.persistence.PhraseMatchDatabase.Companion.DATABASE_NAME

/**
 * The app's single Room database: the card cache, the device history and the
 * server-history cache (schema version 3). Eviction and background sync
 * arrive as later, explicitly registered migrations — [DatabaseMigrations] is
 * where they are declared and [open] is where every builder registers them.
 *
 * Backend scopes are column values, never file names: two `RoomCardStore`
 * instances over one database with different `backendKey` values are two
 * independent views of the same file (ADR 0001 item 8), so switching the
 * backend base URL switches cache and history without touching the file.
 *
 * The schema is exported by Room's KSP processor to
 * `android/app/schemas/<qualified class name>/<version>.json` (the location
 * is set by the `room.schemaLocation` KSP argument in `build.gradle.kts`)
 * and the JSON files are committed so reviewers can see schema changes. Room
 * rejects a mismatched or unmigrated database when it is opened.
 */
@Database(
    entities = [CardEntity::class, DeviceHistoryEntity::class, ServerHistoryEntity::class],
    version = 3,
    exportSchema = true,
)
abstract class PhraseMatchDatabase : RoomDatabase() {

    abstract fun cardDao(): CardDao

    abstract fun historyDao(): HistoryDao

    companion object {

        /** The file Auto Backup and the transfer rules exclude in
         *  `res/xml/backup_rules.xml` and `res/xml/data_extraction_rules.xml`
         *  — a locally rebuildable cache whose original-spelling device
         *  history must not silently land on another device.
         *
         *  WAL mode leaves a `-wal` sidecar and a `-shm` shared-memory file
         *  beside the database while it is open, and the rollback journal of
         *  a non-WAL transaction is `-journal`; the exclusion rules name the
         *  sidecars together with the main file so no half-written database
         *  is ever restored. */
        const val DATABASE_NAME = "phrasematch.db"

        /** Open (creating and, from version 2 on, migrating) the database in
         *  [fileName]. The only builder for this schema: migrations come from
         *  [DatabaseMigrations] and there is deliberately **no** destructive
         *  fallback — an unregistered version change throws here instead of
         *  wiping the cache, the device history and the cached server history
         *  on the user's device. */
        fun open(context: Context, fileName: String = DATABASE_NAME): PhraseMatchDatabase =
            Room.databaseBuilder(context, PhraseMatchDatabase::class.java, fileName)
                .addMigrations(*DatabaseMigrations.ALL)
                .build()
    }
}
