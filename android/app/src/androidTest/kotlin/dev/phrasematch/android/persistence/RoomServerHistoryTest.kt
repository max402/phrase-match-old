package dev.phrasematch.android.persistence

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CardOrigin
import dev.phrasematch.android.contract.CardSource
import dev.phrasematch.android.contract.CardTarget
import dev.phrasematch.android.contract.CardVariant
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.PhraseKey
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.contract.WireJson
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
 * GH-58-room-server-history (issue #132): the server-history half of the
 * Room store, on a real database file. Every acceptance criterion maps to a
 * test here:
 * - AC1, "version 1 migrates without dropping existing data":
 *   `versionOneFileMigratesThroughToCurrentVersionKeepingExistingData` builds
 *   a real version-1 file from the committed 1.json DDL — cards and
 *   device_history rows included — and hands it to `PhraseMatchDatabase.open`,
 *   which must run the registered `MIGRATION_1_2` and `MIGRATION_2_3`, have
 *   Room validate the migrated schema against the exported version-3 schema,
 *   and keep every v1 row;
 * - AC2, "repeated pages produce one row per backend and history ID":
 *   `repeatedPageMergeWritesOneRowPerBackendAndId`;
 * - AC3, "rows sharing a card ID preserve different spellings":
 *   `rowsSharingOneCardIdKeepTheirOwnSpellingsWithoutACachedSnapshot`
 *   (with the ticket's "a server row whose card snapshot has not been
 *   cached" allowance asserted in the same test);
 * - AC4, "server merges leave device history unchanged":
 *   `serverMergesLeaveDeviceHistoryAndCardCacheUnchanged`.
 *
 * The ordering rule the ticket names — exact decimal strings ordered
 * numerically by significant length then lexicographic value, wire IDs
 * preserved — has its own test below,
 * `historyIdsSortNumericallyPreservingWireStrings`, including ids past the
 * 64-bit range that a `Long` column could not hold.
 */
@RunWith(AndroidJUnit4::class)
class RoomServerHistoryTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val databases = mutableListOf<PhraseMatchDatabase>()
    private val databaseFileNames = mutableListOf<String>()
    private var databaseCounter = 0

    private val targetContext: Context
        get() = instrumentation.targetContext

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

    /** One database file per test, so no test ever sees another's rows. */
    private fun openNewDatabase(): PhraseMatchDatabase {
        databaseCounter += 1
        val name = "room-server-history-test-$databaseCounter-${System.nanoTime()}.db"
        databaseFileNames += name
        val database = PhraseMatchDatabase.open(targetContext, name)
        databases += database
        return database
    }

    private val backend = "https://pilot.example.org"

    private val mountainCardId = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"

    private fun cardFor(
        id: String = mountainCardId,
        revision: Long = 1,
        updatedAt: String = "2026-12-11T10:05:00.412377Z",
        sourcePhrase: String = "делать из мухи слона",
    ): CardEnvelope = CardEnvelope(
        id = id,
        revision = revision,
        updatedAt = updatedAt,
        provenance = Provenance.Generated("fake", "fake-deterministic", "poc-1"),
        content = CardContent(
            source = CardSource(sourcePhrase, "ru"),
            meaning = "To blow up a trivial matter into a big issue.",
            targets = listOf(
                CardTarget(
                    language = "de",
                    variants = listOf(
                        CardVariant(
                            "aus einer Mücke einen Elefanten machen",
                            "idiomatic",
                            "Exact German counterpart of the same idiom.",
                            "Ständig machen sie aus einer Mücke einen Elefanten.",
                        ),
                    ),
                    warnings = emptyList(),
                ),
                CardTarget(
                    language = "en",
                    variants = listOf(
                        CardVariant(
                            "to make a mountain out of a molehill",
                            "idiomatic",
                            "Standard English idiom for the same exaggeration.",
                            "Don't make a mountain out of a molehill.",
                        ),
                    ),
                    warnings = emptyList(),
                ),
            ),
            usageNotes = listOf("Blames the critic rather than the facts."),
            origin = CardOrigin("imagery", "Shared tall-tale imagery; no lineage asserted."),
        ),
    )

    private fun historyItem(
        id: String,
        cardId: String = mountainCardId,
        phrase: String = "делать из мухи слона",
        lookedUpAt: String = "2026-12-11T10:05:01Z",
    ): HistoryItem = HistoryItem(
        id = id,
        cardId = cardId,
        phrase = phrase,
        sourceLanguage = "ru",
        lookedUpAt = lookedUpAt,
    )

    private fun page(vararg items: HistoryItem, nextBefore: String? = null): HistoryPage =
        HistoryPage(items = items.toList(), nextBefore = nextBefore)

    // ---- AC1: the explicit 1 → 2 → 3 migration chain -------------------------

    @Test
    fun versionOneFileMigratesThroughToCurrentVersionKeepingExistingData() = runTest {
        // Build a real version-1 file by hand: the exact DDL of the committed
        // 1.json schema, one cached card and one device-history row, and the
        // version-1 identity hash in room_master_table. This is the state a
        // device that ran the version-1 build is in when the version-2 build
        // first opens its database.
        databaseCounter += 1
        val name = "room-server-history-migration-$databaseCounter-${System.nanoTime()}.db"
        databaseFileNames += name
        val card = cardFor(revision = 1)
        val cardJson = WireJson.encodeCard(card)
        val submitted = "  Сделать  ИЗ Мухи  слона  "
        val completedAt = Instant.parse("2026-12-11T10:05:02.500000Z")
        val entryId = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d"

        SQLiteDatabase.openDatabase(
            targetContext.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
        ).use { raw ->
            // The version-1 schema exactly as 1.json exports it.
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
                "CREATE TABLE IF NOT EXISTS room_master_table " +
                    "(id INTEGER PRIMARY KEY, identity_hash TEXT)",
            )
            // The identity hash 1.json exports for version 1.
            raw.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) " +
                    "VALUES (42, '383cddaab5501468ead638004254c1c7')",
            )
            raw.execSQL(
                "INSERT INTO cards (backend, card_id, normalized_phrase, revision, card_json) " +
                    "VALUES (?, ?, ?, ?, ?)",
                arrayOf<Any?>(backend, mountainCardId, PhraseKey.normalize("делать из мухи слона"), 1, cardJson),
            )
            raw.execSQL(
                "INSERT INTO device_history (backend, id, card_id, phrase, completed_at) " +
                    "VALUES (?, ?, ?, ?, ?)",
                arrayOf(backend, entryId, mountainCardId, submitted, completedAt.toString()),
            )
            raw.version = 1
        }

        // Opening through the app's only builder runs the registered
        // MIGRATION_1_2 and then MIGRATION_2_3; Room validates the migrated
        // file against the exported version-3 schema here, so a divergent
        // migration throws instead of passing silently. The first connection
        // happens lazily,
        // on the first statement — the same trap the future-version test's
        // suspend probe exists for — so the store reads come first and force
        // the migration before the raw file is inspected.
        val database = PhraseMatchDatabase.open(targetContext, name)
        databases += database
        val store = RoomCardStore(database, backend)

        assertEquals(card, store.card(UUID.fromString(mountainCardId)))
        val history = store.deviceHistory().first()
        assertEquals(1, history.size)
        assertEquals(UUID.fromString(entryId), history.single().id)
        assertEquals(submitted, history.single().phrase)
        assertEquals(completedAt, history.single().completedAt)

        // The file is now version 3 — the 1→2 and 2→3 chain both ran — and
        // the v1 rows survived untouched.
        SQLiteDatabase.openDatabase(
            targetContext.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        ).use { raw ->
            assertEquals(3, raw.version)
            raw.rawQuery("SELECT count(*) FROM cards", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            raw.rawQuery("SELECT count(*) FROM device_history", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            raw.rawQuery("SELECT count(*) FROM server_history", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
        }

        // The migrated table is functional: a server page merges into it.
        store.mergeServerHistory(page(historyItem(id = "9007199254740993")))
        val serverHistory = store.serverHistory().first()
        assertEquals(1, serverHistory.size)
        assertEquals("9007199254740993", serverHistory.single().id)
    }

    // ---- AC2: idempotent page merge ------------------------------------------

    @Test
    fun repeatedPageMergeWritesOneRowPerBackendAndId() = runTest {
        val database = openNewDatabase()
        val store = RoomCardStore(database, backend)
        val otherStore = RoomCardStore(database, "https://pilot-b.example.org")

        val firstPage = page(
            historyItem(id = "9", phrase = "девять"),
            historyItem(id = "10", phrase = "десять"),
            nextBefore = "9",
        )

        // The same page delivered twice — the ticket's repeat-page case —
        // leaves exactly one row per (backend, history id), with the wire
        // content intact.
        store.mergeServerHistory(firstPage)
        store.mergeServerHistory(firstPage)
        store.mergeServerHistory(firstPage)

        val rows = store.serverHistory().first()
        assertEquals(listOf("10", "9"), rows.map { it.id })
        assertEquals(
            listOf(
                historyItem(id = "10", phrase = "десять"),
                historyItem(id = "9", phrase = "девять"),
            ),
            rows,
        )

        // An overlapping next page rewrites the row it re-delivers and adds
        // only the genuinely new one: still one row per (backend, id).
        store.mergeServerHistory(
            page(
                historyItem(id = "9", phrase = "девять (re-delivered)"),
                historyItem(id = "11", phrase = "одиннадцать"),
            ),
        )
        val afterOverlap = store.serverHistory().first()
        assertEquals(listOf("11", "10", "9"), afterOverlap.map { it.id })
        assertEquals(3, afterOverlap.size)
        assertEquals("девять (re-delivered)", afterOverlap.last().phrase)

        // The key is (backend, id): the very same ids in another scope are
        // that scope's own rows, and neither scope's flow sees the other's.
        otherStore.mergeServerHistory(firstPage)
        assertEquals(listOf("10", "9"), otherStore.serverHistory().first().map { it.id })
        assertEquals(listOf("11", "10", "9"), store.serverHistory().first().map { it.id })

        // And an empty page is a no-op, not a failure.
        store.mergeServerHistory(page(nextBefore = null))
        assertEquals(listOf("11", "10", "9"), store.serverHistory().first().map { it.id })
    }

    // ---- AC3: shared card id, distinct spellings, no cached snapshot ---------

    @Test
    fun rowsSharingOneCardIdKeepTheirOwnSpellingsWithoutACachedSnapshot() = runTest {
        val database = openNewDatabase()
        val store = RoomCardStore(database, backend)

        // Two server rows for the SAME card — two lookups of it under two
        // spellings — while this device has cached no snapshot of the card
        // at all. The merge must accept both.
        store.mergeServerHistory(
            page(
                historyItem(id = "100", phrase = "делать из мухи слона"),
                historyItem(id = "101", phrase = "ДЕЛАТЬ ИЗ МУХИ СЛОНА"),
            ),
        )

        val rows = store.serverHistory().first()
        assertEquals(listOf("101", "100"), rows.map { it.id })
        assertEquals("ДЕЛАТЬ ИЗ МУХИ СЛОНА", rows[0].phrase)
        assertEquals("делать из мухи слона", rows[1].phrase)
        assertEquals(mountainCardId, rows[0].cardId)
        assertEquals(mountainCardId, rows[1].cardId)

        // The allowance the ticket names: a server row needs no cached card
        // snapshot — reading the cache for it still answers null, and the
        // merge changed nothing in the card cache.
        assertNull(store.card(UUID.fromString(mountainCardId)))

        // A re-delivery of one of the two rows rewrites only that row; the
        // other keeps its own spelling.
        store.mergeServerHistory(
            page(historyItem(id = "100", phrase = "делать из мухи слона (again)")),
        )
        val after = store.serverHistory().first()
        assertEquals(listOf("101", "100"), after.map { it.id })
        assertEquals("ДЕЛАТЬ ИЗ МУХИ СЛОНА", after[0].phrase)
        assertEquals("делать из мухи слона (again)", after[1].phrase)
    }

    // ---- AC4: device history stays independent --------------------------------

    @Test
    fun serverMergesLeaveDeviceHistoryAndCardCacheUnchanged() = runTest {
        val database = openNewDatabase()
        val store = RoomCardStore(database, backend)

        // A real completed lookup first: one device row and one cached
        // snapshot for the mountain card.
        val card = cardFor(revision = 2)
        store.recordCompletion(card, "делать из мухи слона", Instant.parse("2026-12-11T10:05:01Z"))
        val deviceBefore = store.deviceHistory().first()
        assertEquals(1, deviceBefore.size)

        // Server rows referencing the same card id, plus one for a card this
        // device has never seen.
        store.mergeServerHistory(
            page(
                historyItem(id = "9007199254740993", phrase = "делать из мухи слона"),
                historyItem(
                    id = "9007199254740992",
                    cardId = "77777777-7777-4777-8777-777777777777",
                    phrase = "поднимать из мухи слона",
                ),
            ),
        )

        // The device collection is untouched by the merge: same rows, same
        // order, same content.
        assertEquals(deviceBefore, store.deviceHistory().first())

        // The card cache is untouched too: the snapshot is still the
        // completion's, and the uncached server row's card is still absent.
        assertEquals(card, store.card(UUID.fromString(mountainCardId)))
        assertNull(store.card(UUID.fromString("77777777-7777-4777-8777-777777777777")))

        // The server collection holds exactly the merged rows.
        assertEquals(
            listOf("9007199254740993", "9007199254740992"),
            store.serverHistory().first().map { it.id },
        )

        // Repeating the whole server merge leaves both other collections
        // exactly as they were.
        store.mergeServerHistory(
            page(
                historyItem(id = "9007199254740993", phrase = "делать из мухи слона"),
                historyItem(
                    id = "9007199254740992",
                    cardId = "77777777-7777-4777-8777-777777777777",
                    phrase = "поднимать из мухи слона",
                ),
            ),
        )
        assertEquals(deviceBefore, store.deviceHistory().first())
        assertEquals(card, store.card(UUID.fromString(mountainCardId)))
        assertEquals(2, store.serverHistory().first().size)
    }

    // ---- the ticket's ordering rule -------------------------------------------

    @Test
    fun historyIdsSortNumericallyPreservingWireStrings() = runTest {
        val database = openNewDatabase()
        val store = RoomCardStore(database, backend)

        // The ticket's example (9, 10, 9007199254740993 newest-first) plus a
        // same-length pair to pin the lexicographic tie-break and an id past
        // Long.MAX_VALUE that a numeric column could not even hold.
        store.mergeServerHistory(
            page(
                historyItem(id = "9", phrase = "девять"),
                historyItem(id = "10", phrase = "десять"),
                historyItem(id = "9007199254740993", phrase = "дванадцать"),
                historyItem(id = "9007199254740992", phrase = "тринадцать"),
                historyItem(id = "12345678901234567890", phrase = "четырнадцать"),
            ),
        )

        val rows = store.serverHistory().first()
        assertEquals(
            listOf("12345678901234567890", "9007199254740993", "9007199254740992", "10", "9"),
            rows.map { it.id },
        )
        // Every row's wire content survives verbatim beside its id.
        assertEquals(
            mapOf(
                "12345678901234567890" to "четырнадцать",
                "9007199254740993" to "дванадцать",
                "9007199254740992" to "тринадцать",
                "10" to "десять",
                "9" to "девять",
            ),
            rows.associate { it.id to it.phrase },
        )

        // The order is a property of the stored ids, not of the merge order:
        // it holds across a close and reopen.
        val name = databaseFileNames.last()
        database.close()
        val reopened = PhraseMatchDatabase.open(targetContext, name)
        databases += reopened
        val reopenedStore = RoomCardStore(reopened, backend)
        assertEquals(
            listOf("12345678901234567890", "9007199254740993", "9007199254740992", "10", "9"),
            reopenedStore.serverHistory().first().map { it.id },
        )
    }

    /** The stored row round-trips every wire field verbatim: the id stays
     *  the exact decimal string, and the phrase, source language and time
     *  come back exactly as the page carried them — including a microsecond
     *  fraction the store never parses. */
    @Test
    fun serverRowsRoundTripTheWireFieldsVerbatim() = runTest {
        val database = openNewDatabase()
        val store = RoomCardStore(database, backend)
        store.mergeServerHistory(
            page(historyItem(id = "1", lookedUpAt = "2026-12-12T00:00:00.123456Z")),
        )
        val row = store.serverHistory().first().single()
        assertEquals(
            historyItem(id = "1", lookedUpAt = "2026-12-12T00:00:00.123456Z"),
            row,
        )
        assertEquals("1", row.id)
        assertEquals("ru", row.sourceLanguage)
        assertEquals("2026-12-12T00:00:00.123456Z", row.lookedUpAt)
    }
}
