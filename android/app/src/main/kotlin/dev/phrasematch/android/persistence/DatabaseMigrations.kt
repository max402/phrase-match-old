package dev.phrasematch.android.persistence

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Every schema migration the app registers, in order, the one place
 * `PhraseMatchDatabase.open` takes them from. Room's
 * `fallbackToDestructiveMigration` is never used anywhere in the app: an
 * unregistered version change fails to open loudly instead of wiping the
 * cache, the device history and the cached server history.
 *
 * [MIGRATION_1_2] (issue #132) adds the `server_history` table — the server
 * rows cached independently of the device's own submissions — and nothing
 * else: the version-1 `cards` and `device_history` tables keep their rows
 * untouched. Its DDL is the `server_history` entry of the committed schema
 * JSONs, and Room validates the migrated file against the exported version-2
 * schema when it opens, so a divergence fails loudly at open time.
 *
 * The exported schema JSONs (versions 1, 2 and 3) are committed under
 * `android/app/schemas/` so reviewers can see schema changes; Room rejects a
 * mismatched or unmigrated database when it is opened.
 *
 * [MIGRATION_2_3] (feature 3) makes `device_history.card_id` nullable and
 * adds `outcome TEXT NOT NULL` (existing rows become `completed`), and
 * rebuilds the `server_history` cache with nullable `card_id` and
 * `source_language` plus `outcome TEXT NOT NULL` — a cache only, so its
 * rows are dropped and recreated empty.
 */
object DatabaseMigrations {

    /** Version 1 to version 2: add the server-history cache table. The
     *  table's primary key is (backend, id) exactly as the entity declares,
     *  so a repeated page merge stays idempotent from the first version a
     *  device ran this migration on. */
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `server_history` (
                    `backend` TEXT NOT NULL,
                    `id` TEXT NOT NULL,
                    `card_id` TEXT NOT NULL,
                    `phrase` TEXT NOT NULL,
                    `source_language` TEXT NOT NULL,
                    `looked_up_at` TEXT NOT NULL,
                    PRIMARY KEY(`backend`, `id`)
                )
                """.trimIndent(),
            )
        }
    }

    /** Version 2 to version 3: device-history outcomes and a nullable-card
     *  server-history cache. The device table is rebuilt (SQLite cannot
     *  change a column's nullability in place), copying every column and
     *  stamping the literal `'completed'`; both indices are recreated under
     *  their current names. `server_history` is only a cache, so it is
     *  dropped and recreated. */
    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `device_history_new` (
                    `insertion_order` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `backend` TEXT NOT NULL,
                    `id` TEXT NOT NULL,
                    `card_id` TEXT,
                    `phrase` TEXT NOT NULL,
                    `completed_at` TEXT NOT NULL,
                    `outcome` TEXT NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `device_history_new`
                    (`insertion_order`, `backend`, `id`, `card_id`, `phrase`, `completed_at`, `outcome`)
                SELECT `insertion_order`, `backend`, `id`, `card_id`, `phrase`, `completed_at`, 'completed'
                FROM `device_history`
                """.trimIndent(),
            )
            db.execSQL("DROP TABLE IF EXISTS `device_history`")
            db.execSQL("ALTER TABLE `device_history_new` RENAME TO `device_history`")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `device_history_backend_id` " +
                    "ON `device_history` (`backend`, `id`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `device_history_backend_order` " +
                    "ON `device_history` (`backend`, `insertion_order`)",
            )
            db.execSQL("DROP TABLE IF EXISTS `server_history`")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `server_history` (
                    `backend` TEXT NOT NULL,
                    `id` TEXT NOT NULL,
                    `card_id` TEXT,
                    `phrase` TEXT NOT NULL,
                    `source_language` TEXT,
                    `looked_up_at` TEXT NOT NULL,
                    `outcome` TEXT NOT NULL,
                    PRIMARY KEY(`backend`, `id`)
                )
                """.trimIndent(),
            )
        }
    }

    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2, MIGRATION_2_3)
}
