package dev.phrasematch.android.persistence

import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteConstraintException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CardOrigin
import dev.phrasematch.android.contract.CardSource
import dev.phrasematch.android.contract.CardTarget
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardVariant
import dev.phrasematch.android.contract.CardWarning
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.contract.WireJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

/**
 * GH-58/4 (issue #78): the Room-backed card cache and device history, on a
 * real database file. Every acceptance criterion maps to tests here:
 * - AC1, "completions atomically save a cache snapshot and device row":
 *   `completionAtomicallyWritesSnapshotAndOneDeviceRow` and
 *   `completionFailureRollsBackBothStores`;
 * - AC2, "reopening the database retains the latest snapshot":
 *   `reopeningKeepsLatestSnapshotAndDeviceHistoryByteForByte` and
 *   `wireEnvelopeFromTheContractFixtureSurvivesACloseAndReopen`;
 * - AC3, "the same phrase and UUID cannot leak across backend partitions":
 *   `samePhraseAndCardIdStayApartAcrossBackends`;
 * - AC4, "a stale completion cannot downgrade a cached revision":
 *   `upsertKeepsTheHighestRevisionOfTheCard` and
 *   `staleCompletionAppendsHistoryWithoutDowngradingCache` (the ticket's
 *   revision-4-then-completion-3 example);
 * - AC5, "database files are excluded from backup":
 *   `backupRulesExcludeTheDatabaseFileAndItsSidecars`.
 *
 * The store-level behaviours the ticket names on top — upsert order beyond
 * one revision, transaction rollback, duplicate phrase spelling, original
 * history ordering across a reopen, backend-scoped observation, "reading
 * adds nothing" and the loud refusal of an unregistered future version —
 * have their own tests below those.
 *
 * The cached card texts come from the repository's shared fixture
 * `fake/make-mountain.json`, spelled out in Kotlin so the strict wire
 * validators accept them; the last fixture test loads the real
 * `wire/generated.sse` complete-event envelope from the instrumentation
 * assets instead of a hand-copied card.
 */
@RunWith(AndroidJUnit4::class)
class RoomCardStoreTest {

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

    /** One database file per test (per open pair), so no test ever sees
     *  another's rows. */
    private fun openNewDatabase(): Pair<PhraseMatchDatabase, String> {
        databaseCounter += 1
        val name = "room-card-store-test-$databaseCounter-${System.nanoTime()}.db"
        databaseFileNames += name
        val database = PhraseMatchDatabase.open(targetContext, name)
        databases += database
        return database to name
    }

    // ---- the shared card, spelled from fake/make-mountain.json -------------

    private val mountainCardId = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"

    private val mountainContent = CardContent(
        source = CardSource("делать из мухи слона", "ru"),
        meaning = "To blow up a trivial matter into a big issue: treating a small problem as if it were huge.",
        targets = listOf(
            CardTarget(
                language = "de",
                variants = listOf(
                    CardVariant(
                        "aus einer Mücke einen Elefanten machen",
                        "idiomatic",
                        "Exact German counterpart: the same small-to-huge animal swap used for exaggerated fuss.",
                        "Ständig machen sie aus einer Mücke einen Elefanten.",
                    ),
                    CardVariant(
                        "hochspielen",
                        "neutral, verbal",
                        "Neutral verb for inflating an issue in reports or public debate; no imagery.",
                        "Die Behörde spielte den kleinen Vorfall bewusst hoch.",
                    ),
                    CardVariant(
                        "übertrieben reagieren",
                        "descriptive",
                        "Plain description of overreaction; milder and without the mock tone.",
                        "Auf jeden Tippfehler reagiert die Abteilung übertrieben.",
                    ),
                ),
                warnings = listOf(
                    CardWarning(
                        "aus einer Fliege einen Elefanten machen",
                        "Literal transfer of Russian муха (housefly); idiomatic German uses Mücke (gnat), so avoid the literal wording.",
                    ),
                ),
            ),
            CardTarget(
                language = "en",
                variants = listOf(
                    CardVariant(
                        "to make a mountain out of a molehill",
                        "idiomatic",
                        "Standard English idiom: the molehill-to-mountain swap plays the same size-exaggeration role.",
                        "Don't make a mountain out of a molehill — it is one misspelled word.",
                    ),
                    CardVariant(
                        "to blow something up",
                        "informal",
                        "Common phrasal verb for exaggerating; drops the animal imagery but keeps the inflation.",
                        "The tabloids blew a minor scuffle up into a national scandal.",
                    ),
                    CardVariant(
                        "to make a fuss",
                        "neutral",
                        "Softer: needless worry or commotion, often over small things.",
                        "She makes a fuss over every delayed email.",
                    ),
                ),
                warnings = emptyList(),
            ),
        ),
        usageNotes = listOf(
            "All three idioms blame the critic rather than the facts, so they can sound dismissive; soften when the concern is legitimate.",
            "Opposite direction, downplaying: «преуменьшать», \"herunterspielen\", \"to play down\", \"to make light of something\".",
        ),
        origin = CardOrigin(
            "imagery",
            "Treat the animal and hill sizes as shared tall-tale imagery; this card asserts no lineage between the Russian, German, and English wording.",
        ),
    )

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
        content = mountainContent.copy(source = CardSource(sourcePhrase, "ru")),
    )

    // ---- AC1: one completion, one transaction ------------------------------

    @Test
    fun completionAtomicallyWritesSnapshotAndOneDeviceRow() = runTest {
        val (database, _) = openNewDatabase()
        val store = RoomCardStore(database, "https://pilot.example.org")
        val card = cardFor(revision = 2)
        val submitted = "  Сделать  ИЗ Мухи  слона  "
        val completedAt = Instant.parse("2026-12-11T10:05:01.123456Z")

        store.recordCompletion(card, submitted, completedAt)

        // The snapshot landed, under the id the backend gave and addressable
        // by every spelling of the phrase.
        assertEquals(card, store.card(UUID.fromString(mountainCardId)))
        assertEquals(card, store.card("делать из мухи слона"))

        // Exactly one device row, with the submitted text and the completion
        // instant exactly as the lookup passed them.
        val history = store.deviceHistory().first()
        assertEquals(1, history.size)
        val entry = history.single()
        assertNotNull("the store must generate the entry's own id", entry.id)
        assertEquals(UUID.fromString(mountainCardId), entry.cardId)
        assertEquals(submitted, entry.phrase)
        assertEquals(completedAt, entry.completedAt)
    }

    @Test
    fun completionFailureRollsBackBothStores() = runTest {
        val (database, _) = openNewDatabase()
        val store = RoomCardStore(database, "https://pilot.example.org")
        val first = cardFor(id = "11111111-1111-4111-8111-111111111111", revision = 1)
        store.recordCompletion(first, "делать из мухи слона", Instant.parse("2026-12-11T10:00:00Z"))

        // A test-only trigger fails the rival's cache insert inside the
        // completion transaction, so the already-appended history row and the
        // removal of the old phrase holder must roll back with it.
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_card_insert BEFORE INSERT ON cards
            BEGIN SELECT RAISE(ABORT, 'injected cache failure'); END
            """,
        )
        val rival = cardFor(
            id = "22222222-2222-4222-8222-222222222222",
            revision = 5,
            updatedAt = "2026-12-11T11:00:00Z",
            sourcePhrase = "Делать  ИЗ мухи  СЛОНА",
        )
        val failure = try {
            store.recordCompletion(rival, "делать из мухи слона", Instant.parse("2026-12-11T11:00:01Z"))
            null
        } catch (e: Throwable) {
            e
        }
        assertTrue(
            "expected a constraint failure, got: $failure",
            failure is SQLiteConstraintException,
        )

        // Neither store kept any part of the failed completion.
        assertEquals(1, store.deviceHistory().first().size)
        assertEquals(first, store.card(UUID.fromString(first.id)))
        assertNull(store.card(UUID.fromString(rival.id)))
        assertEquals(first, store.card("делать из мухи слона"))
    }

    @Test
    fun newCardIdForACachedPhraseReplacesTheSnapshotAndKeepsHistory() = runTest {
        val (database, _) = openNewDatabase()
        val store = RoomCardStore(database, "https://pilot.example.org")
        val first = cardFor(id = "11111111-1111-4111-8111-111111111111", revision = 3)
        store.recordCompletion(first, "делать из мухи слона", Instant.parse("2026-12-11T10:00:00Z"))

        // The same phrase under a new id, as after a recreated backend.
        val replacement = cardFor(id = "22222222-2222-4222-8222-222222222222", revision = 1)
        store.recordCompletion(replacement, "делать из мухи слона", Instant.parse("2026-12-11T11:00:00Z"))

        assertEquals(replacement, store.card("делать из мухи слона"))
        assertEquals(replacement, store.card(UUID.fromString(replacement.id)))
        assertNull(store.card(UUID.fromString(first.id)))
        assertEquals(2, store.deviceHistory().first().size)
    }

    // ---- AC2: reopen --------------------------------------------------------

    @Test
    fun reopeningKeepsLatestSnapshotAndDeviceHistoryByteForByte() = runTest {
        val (database, name) = openNewDatabase()
        var store = RoomCardStore(database, "https://pilot.example.org")

        // A microsecond updatedAt (the shape a generated card really carries)
        // and a completion instant stamped mid-second.
        val micro = cardFor(revision = 4, updatedAt = "2026-12-11T10:05:00.412377Z")
        val wholeSecond = cardFor(
            id = "55555555-5555-4555-8555-555555555555",
            revision = 1,
            updatedAt = "2026-12-12T00:00:00Z",
            sourcePhrase = "поднимать из мухи слона",
        )
        store.recordCompletion(micro, "  Сделать  ИЗ Мухи  слона  ", Instant.parse("2026-12-11T10:05:01.123456Z"))
        store.upsert(wholeSecond)
        val beforeClose = store.deviceHistory().first()

        database.close()
        val reopened = PhraseMatchDatabase.open(targetContext, name)
        databases += reopened
        store = RoomCardStore(reopened, "https://pilot.example.org")

        // The latest snapshot, microsecond text included, compares equal to
        // the card the lookup delivered — and a cache write still adds no
        // history row.
        assertEquals(micro, store.card(UUID.fromString(mountainCardId)))
        assertEquals(wholeSecond, store.card(UUID.fromString("55555555-5555-4555-8555-555555555555")))
        assertEquals(micro, store.card("ДЕЛАТЬ ИЗ МУХИ СЛОНА"))
        val afterReopen = store.deviceHistory().first()
        assertEquals(beforeClose, afterReopen)
        assertEquals(1, afterReopen.size)
        assertEquals("  Сделать  ИЗ Мухи  слона  ", afterReopen.single().phrase)
        assertEquals(Instant.parse("2026-12-11T10:05:01.123456Z"), afterReopen.single().completedAt)
    }

    @Test
    fun wireEnvelopeFromTheContractFixtureSurvivesACloseAndReopen() = runTest {
        // The real contract fixture, decoded through the real codec — not a
        // hand-copied card — so the cached text is pinned against the exact
        // bytes the wire carries.
        // The fixtures are packaged into the *test* APK's assets, which the
        // instrumentation context reads (BootstrapUiTest pins the same path).
        val sse = instrumentation.context.assets.open("wire/generated.sse")
            .use { it.readBytes().toString(Charsets.UTF_8) }
        val completeData = parseCompleteEventData(sse)
        val event = WireJson.decodeEvent("complete", completeData)
        val fixtureCard = (event as LookupEvent.Complete).result.card
        assertEquals(1L, fixtureCard.revision)
        assertTrue(
            "fixture updatedAt must carry a microsecond fraction for this to mean anything",
            fixtureCard.updatedAt.contains("."),
        )

        val (database, name) = openNewDatabase()
        var store = RoomCardStore(database, "https://pilot.example.org")
        store.recordCompletion(fixtureCard, "делать из мухи слона", Instant.parse("2026-12-11T10:05:02Z"))

        database.close()
        val reopened = PhraseMatchDatabase.open(targetContext, name)
        databases += reopened
        store = RoomCardStore(reopened, "https://pilot.example.org")

        assertEquals(fixtureCard, store.card(UUID.fromString(fixtureCard.id)))
        assertEquals(fixtureCard.updatedAt, store.card("ДЕЛАТЬ ИЗ МУХИ СЛОНА")?.updatedAt)
    }

    // ---- AC3: backend partitions -------------------------------------------

    @Test
    fun samePhraseAndCardIdStayApartAcrossBackends() = runTest {
        val (database, _) = openNewDatabase()
        val pilotA = RoomCardStore(database, "https://pilot-a.example.org")
        val pilotB = RoomCardStore(database, "https://pilot-b.example.org")
        val card = cardFor(revision = 1)
        val cardUuid = UUID.fromString(card.id)

        pilotA.recordCompletion(card, "делать из мухи слона", Instant.parse("2026-12-11T10:05:01Z"))

        // Scope B sees none of scope A's cache or history — same file, same
        // card id, same phrase.
        assertNull(pilotB.card(cardUuid))
        assertNull(pilotB.card("делать из мухи слона"))
        assertNull(pilotB.observeCard(cardUuid).first())
        assertEquals(emptyList<DeviceHistoryEntry>(), pilotB.deviceHistory().first())

        // And B may cache the very same id for the very same phrase for its
        // own scope without touching A.
        val newer = cardFor(revision = 7, updatedAt = "2026-12-12T00:00:00Z")
        pilotB.recordCompletion(newer, "Сделать из Мухи слона", Instant.parse("2026-12-12T00:00:01Z"))

        assertEquals(card, pilotA.card(cardUuid))
        assertEquals(newer, pilotB.card(cardUuid))
        assertEquals(
            listOf("делать из мухи слона"),
            pilotA.deviceHistory().first().map { it.phrase },
        )
        assertEquals(
            listOf("Сделать из Мухи слона"),
            pilotB.deviceHistory().first().map { it.phrase },
        )
    }

    /** GH-258 / owner Q1 A: [RoomCardStore.clearAll] wipes this backend's
     *  cached cards, device history and cached server history, and leaves
     *  every other scope's rows in the shared database untouched. */
    @Test
    fun clearAllEmptiesOnlyThisBackendScope() = runTest {
        val (database, _) = openNewDatabase()
        val pilotA = RoomCardStore(database, "https://pilot-a.example.org")
        val pilotB = RoomCardStore(database, "https://pilot-b.example.org")
        val cardA = cardFor(revision = 1)
        val cardB = cardFor(revision = 7, updatedAt = "2026-12-12T00:00:00Z")
        val cardUuid = UUID.fromString(cardA.id)

        pilotA.recordCompletion(cardA, "делать из мухи слона", Instant.parse("2026-12-11T10:05:01Z"))
        pilotB.recordCompletion(cardB, "Сделать из Мухи слона", Instant.parse("2026-12-12T00:00:01Z"))
        pilotA.mergeServerHistory(
            HistoryPage(
                items = listOf(
                    HistoryItem(
                        id = "10",
                        cardId = cardA.id,
                        phrase = "делать из мухи слона",
                        sourceLanguage = "ru",
                        lookedUpAt = "2026-12-11T10:05:01Z",
                    ),
                ),
                nextBefore = null,
            ),
        )
        pilotB.mergeServerHistory(
            HistoryPage(
                items = listOf(
                    HistoryItem(
                        id = "10",
                        cardId = cardB.id,
                        phrase = "Сделать из Мухи слона",
                        sourceLanguage = "ru",
                        lookedUpAt = "2026-12-12T00:00:01Z",
                    ),
                ),
                nextBefore = null,
            ),
        )

        pilotA.clearAll()

        assertNull(pilotA.card(cardUuid))
        assertNull(pilotA.card("делать из мухи слона"))
        assertEquals(emptyList<DeviceHistoryEntry>(), pilotA.deviceHistory().first())
        assertEquals(emptyList<HistoryItem>(), pilotA.serverHistory().first())

        assertEquals(cardB, pilotB.card(cardUuid))
        assertEquals(cardB, pilotB.card("делать из мухи слона"))
        assertEquals(
            listOf("Сделать из Мухи слона"),
            pilotB.deviceHistory().first().map { it.phrase },
        )
        assertEquals(listOf("10"), pilotB.serverHistory().first().map { it.id })
        assertEquals("Сделать из Мухи слона", pilotB.serverHistory().first().single().phrase)
    }

    // ---- AC4: the revision guard --------------------------------------------

    @Test
    fun upsertKeepsTheHighestRevisionOfTheCard() = runTest {
        val (database, _) = openNewDatabase()
        val store = RoomCardStore(database, "https://pilot.example.org")

        store.upsert(cardFor(revision = 4, updatedAt = "2026-12-11T10:05:00.412377Z"))
        store.upsert(cardFor(revision = 3, updatedAt = "2026-12-11T09:00:00Z"))

        // The older arrival changed nothing, by id and by phrase alike.
        assertEquals(4L, store.card(UUID.fromString(mountainCardId))?.revision)
        assertEquals("2026-12-11T10:05:00.412377Z", store.card("делать из мухи слона")?.updatedAt)

        store.upsert(cardFor(revision = 5, updatedAt = "2026-12-12T00:00:00Z"))
        assertEquals(5L, store.card(UUID.fromString(mountainCardId))?.revision)

        // Cache writes on their own never append device history (ADR 0001
        // "Write counts": only a completed lookup appends).
        assertEquals(emptyList<DeviceHistoryEntry>(), store.deviceHistory().first())
    }

    @Test
    fun staleCompletionAppendsHistoryWithoutDowngradingCache() = runTest {
        val (database, _) = openNewDatabase()
        val store = RoomCardStore(database, "https://pilot.example.org")
        val cached = cardFor(revision = 4, updatedAt = "2026-12-11T10:05:00.412377Z")
        store.upsert(cached)

        // The ticket's example: a completion of the same card three
        // revisions late. The guard skips the cache; the row is still
        // appended, in the same transaction.
        val late = cardFor(revision = 3, updatedAt = "2026-12-11T09:00:00Z")
        store.recordCompletion(late, "делать из мухи слона", Instant.parse("2026-12-11T10:06:00Z"))

        assertEquals(4L, store.card(UUID.fromString(mountainCardId))?.revision)
        assertEquals(cached, store.card("делать из мухи слона"))
        val history = store.deviceHistory().first()
        assertEquals(1, history.size)
        assertEquals(UUID.fromString(mountainCardId), history.single().cardId)
        assertEquals(Instant.parse("2026-12-11T10:06:00Z"), history.single().completedAt)
    }

    // ---- the ticket's named behaviours beyond the AC table -------------------

    @Test
    fun duplicatePhraseSpellingsKeepEverySubmissionInItsOwnSpelling() = runTest {
        val (database, _) = openNewDatabase()
        val store = RoomCardStore(database, "https://pilot.example.org")

        store.recordCompletion(
            cardFor(revision = 1),
            "ДЕЛАТЬ ИЗ МУХИ СЛОНА",
            Instant.parse("2026-12-11T10:05:01Z"),
        )
        store.recordCompletion(
            cardFor(revision = 2, updatedAt = "2026-12-11T10:06:00.000001Z"),
            " сделать  из мухи  слона ",
            Instant.parse("2026-12-11T10:06:01Z"),
        )

        // Two submissions that normalize alike are two rows, each keeping
        // the exact text the writer typed, oldest submission first.
        val history = store.deviceHistory().first()
        assertEquals(
            listOf("ДЕЛАТЬ ИЗ МУХИ СЛОНА", " сделать  из мухи  слона "),
            history.map { it.phrase },
        )
        assertNotEquals(history[0].id, history[1].id)

        // One snapshot — the newer revision — and a third spelling of the
        // phrase finds it.
        assertEquals(
            cardFor(revision = 2, updatedAt = "2026-12-11T10:06:00.000001Z"),
            store.card("Делать из мухи слона"),
        )
    }

    @Test
    fun deviceHistoryKeepsInsertionOrderAcrossReopenNotTimestamps() = runTest {
        val (database, name) = openNewDatabase()
        var store = RoomCardStore(database, "https://pilot.example.org")

        // Completion times strictly decreasing: the insertion order and the
        // timestamp order point opposite ways, so only one can win.
        store.recordCompletion(
            cardFor(id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", revision = 1, sourcePhrase = "муха первая фраза"),
            "муха первая фраза",
            Instant.parse("2026-12-11T23:00:00Z"),
        )
        store.recordCompletion(
            cardFor(id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", revision = 1, sourcePhrase = "муха вторая фраза"),
            "муха вторая фраза",
            Instant.parse("2026-12-11T12:00:00Z"),
        )
        store.recordCompletion(
            cardFor(id = "cccccccc-cccc-4ccc-8ccc-cccccccccccc", revision = 1, sourcePhrase = "муха третья фраза"),
            "муха третья фраза",
            Instant.parse("2026-12-11T01:00:00Z"),
        )

        val beforeClose = store.deviceHistory().first()
        assertEquals(
            listOf("муха первая фраза", "муха вторая фраза", "муха третья фраза"),
            beforeClose.map { it.phrase },
        )

        database.close()
        val reopened = PhraseMatchDatabase.open(targetContext, name)
        databases += reopened
        store = RoomCardStore(reopened, "https://pilot.example.org")
        // Same rows, same order, same entry ids and instants after a reopen.
        assertEquals(beforeClose, store.deviceHistory().first())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun observeCardTracksTheStoredRevisionWithinItsBackend() = runTest(UnconfinedTestDispatcher()) {
        val (database, _) = openNewDatabase()
        val pilotA = RoomCardStore(database, "https://pilot-a.example.org")
        val pilotB = RoomCardStore(database, "https://pilot-b.example.org")
        val card = cardFor(revision = 1)
        val cardUuid = UUID.fromString(card.id)

        pilotA.upsert(card)
        // A subscription's first value is the stored snapshot.
        assertEquals(card, pilotA.observeCard(cardUuid).first())
        // The other scope never answers for it, whatever A stores.
        assertNull(pilotB.observeCard(cardUuid).first())

        // A live subscription sees the guarded update arrive: gate on the
        // first emission before writing, so the write is observed and not
        // folded into the subscription's initial read.
        val emissions = Channel<CardEnvelope?>(Channel.UNLIMITED)
        val collector = launch {
            pilotA.observeCard(cardUuid).distinctUntilChanged().collect { emissions.send(it) }
        }
        assertEquals(card, emissions.receive())

        pilotA.upsert(cardFor(revision = 4, updatedAt = "2026-12-12T00:00:00Z"))
        val seen = emissions.receive()
        assertEquals(4L, seen?.revision)

        pilotA.upsert(cardFor(revision = 3, updatedAt = "2026-12-11T09:00:00Z"))
        assertEquals(4L, pilotA.observeCard(cardUuid).first()?.revision)

        collector.cancel()
        collector.join()
    }

    @Test
    fun readingAddsNothingToEitherStore() = runTest {
        val (database, _) = openNewDatabase()
        val store = RoomCardStore(database, "https://pilot.example.org")
        val card = cardFor(revision = 1)

        store.upsert(card)
        repeat(2) {
            assertEquals(card, store.card(UUID.fromString(mountainCardId)))
            assertEquals(card, store.card("ДЕЛАТЬ из мухи слона"))
        }
        assertEquals(card, store.observeCard(UUID.fromString(mountainCardId)).first())

        // Unknown phrases and ids answer null, and reading them caches
        // nothing: ADR 0001 "Reading adds nothing".
        assertNull(store.card("несуществующая фраза"))
        assertNull(store.card(UUID.fromString("99999999-9999-4999-8999-999999999999")))

        assertEquals(card, store.card("делать из мухи слона"))
        assertEquals(emptyList<DeviceHistoryEntry>(), store.deviceHistory().first())
    }

    @Test
    fun futureVersionFileRefusesToOpenInsteadOfWipingData() = runTest {
        val (database, name) = openNewDatabase()
        RoomCardStore(database, "https://pilot.example.org")
            .recordCompletion(cardFor(revision = 1), "делать из мухи слона", Instant.parse("2026-12-11T10:05:01Z"))
        database.close()

        // Mark the file as belonging to a later schema — the state after a
        // future app build added a migration past the current version 3
        // (DatabaseMigrations registers 1→2 and 2→3 and nothing across 3→4,
        // and no destructive fallback exists).
        val file = targetContext.getDatabasePath(name)
        SQLiteDatabase.openDatabase(
            file.path,
            null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        ).use { raw -> raw.setVersion(4) }

        var reopened: PhraseMatchDatabase? = null
        var failure: Throwable? = null
        try {
            val reopenedDatabase = PhraseMatchDatabase.open(targetContext, name)
            reopened = reopenedDatabase
            // Force the first connection through a suspend DAO read (on
            // Room's own executor, not the test thread): the version check
            // happens there.
            runBlocking { reopenedDatabase.cardDao().findByCardId("probe", "probe") }
        } catch (e: Throwable) {
            failure = e
        }
        reopened?.close()
        assertNotNull(
            "Room must refuse a version-4 file with no registered migration",
            failure,
        )

        // Refusing must not destroy: the refused file still carries version
        // 4 and the card row written by this build.
        SQLiteDatabase.openDatabase(
            file.path,
            null,
            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        ).use { raw ->
            assertEquals(4, raw.version)
            raw.rawQuery("SELECT count(*) FROM cards", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
        }
    }

    // ---- AC5: backup exclusion ----------------------------------------------

    @Test
    fun backupRulesExcludeTheDatabaseFileAndItsSidecars() {
        val resources = targetContext.resources
        val packageName = targetContext.packageName

        // Auto Backup is on for the app as a whole …
        assertTrue(
            "the manifest must keep Auto Backup enabled so the exclusions matter",
            targetContext.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0,
        )

        // … and each rule set — pre-31 cloud backup (backup_rules) and API
        // 31+ cloud backup plus device transfer (data_extraction_rules) —
        // excludes exactly the database file the builder defaults to,
        // together with its WAL and rollback sidecars.
        val expected = setOf(
            PhraseMatchDatabase.DATABASE_NAME,
            "${PhraseMatchDatabase.DATABASE_NAME}-wal",
            "${PhraseMatchDatabase.DATABASE_NAME}-shm",
            "${PhraseMatchDatabase.DATABASE_NAME}-journal",
        )
        val sectionsByRule = mapOf(
            "backup_rules" to listOf("full-backup-content"),
            "data_extraction_rules" to listOf("cloud-backup", "device-transfer"),
        )
        for ((ruleName, sections) in sectionsByRule) {
            val resourceId = resources.getIdentifier(ruleName, "xml", packageName)
            assertTrue("$ruleName must exist as an xml resource", resourceId != 0)
            val parser = resources.getXml(resourceId)
            val excluded = mutableMapOf<String, MutableSet<String>>()
            var section = ""
            try {
                var event = parser.next()
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name == "exclude") {
                        assertEquals(
                            "$ruleName: only the database domain is excluded",
                            "database",
                            parser.getAttributeValue(null, "domain"),
                        )
                        excluded.getOrPut(section) { mutableSetOf() } +=
                            parser.getAttributeValue(null, "path")
                    } else if (event == XmlPullParser.START_TAG) {
                        section = parser.name
                    }
                    event = parser.next()
                }
            } finally {
                parser.close()
            }
            assertEquals(
                "$ruleName must exclude the database and its sidecars in every section",
                sections.associateWith { expected },
                excluded,
            )
        }
    }

    /** Pulls the `data:` payload of the `complete` frame out of an SSE
     *  comment-robust stream: the line after `event: complete` that starts
     *  with `data: `. */
    private fun parseCompleteEventData(sse: String): String {
        var followingComplete = false
        for (line in sse.lineSequence()) {
            val trimmed = line.trimEnd()
            if (trimmed == "event: complete") {
                followingComplete = true
            } else if (followingComplete && trimmed.startsWith("data: ")) {
                return trimmed.substring("data: ".length)
            }
        }
        throw AssertionError("no complete frame in the fixture")
    }
}
