package app.phrasematch.storage

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.SeedProvenance
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * T-009's storage suite on real PostgreSQL: card-by-ID reads, cursor-paged
 * history, and the atomic revision compare-and-set that makes a correction
 * safe to repeat or retry.
 *
 * The setup mirrors T-005's suite — the production Spring context against a
 * Testcontainers database, a fresh seeded baseline before every test — so
 * what is exercised is the production [JdbcCardLibrary] against the real
 * schema: the CAS is a real `UPDATE ... WHERE revision = ?` under READ
 * COMMITTED, and the concurrency test drives two real connections through
 * the race the acceptance criteria describe.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class CardLibraryIntegrationTest {

    @Autowired private lateinit var library: CardLibrary

    @Autowired private lateinit var store: CardStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    @Autowired private lateinit var seedCards: SeedCards

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432
        private const val SEED_FIXTURE = "contract/fixtures/seed/tighten-screws.json"
        private const val DIRTY_FIXTURE = "contract/fixtures/seed/dirty-laundry.json"

        @JvmField
        @Container
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)
            .withDatabaseName("phrasematch")
            .withUsername("phrasematch")
            .withPassword("phrasematch")

        @JvmStatic
        @DynamicPropertySource
        fun datasourceProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") {
                "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_SERVICE_PORT)}/${postgres.databaseName}"
            }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
        }
    }

    @BeforeEach
    fun resetToSeededState() {
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        seedCards.seedAll()
    }

    // --- card-by-ID ----------------------------------------------------------------

    @Test
    fun `findCardById reads the stored card and an unknown id reads nothing`() {
        val content = contentOf(SEED_FIXTURE)
        val card = checkNotNull(store.findCard(keyOf(content))) { "the seed fixture must be stored" }

        val byId = library.findCardById(card.id)
        assertNotNull(byId)
        assertEquals(card, byId) { "the id read must return exactly what the key read returns" }

        assertNull(library.findCardById(UUID.randomUUID())) { "an unknown id has no card" }
    }

    // --- revision compare-and-set ---------------------------------------------------

    @Test
    fun `an applied revision moves the card forward and preserves provenance and source`() {
        val content = contentOf(SEED_FIXTURE)
        val before = checkNotNull(store.findCard(keyOf(content)))
        val edited = contentWithMeaning(SEED_FIXTURE, "A user's corrected meaning, distinct from the seed text.")
        val editedAt = Instant.parse("2026-12-11T15:00:00.123456Z")

        val outcome = library.applyRevision(CardEdit(before.id, 1L, edited, editedAt))
        assertTrue(outcome is CardEditOutcome.Applied, "the first save on revision 1 must apply, got $outcome")
        val applied = (outcome as CardEditOutcome.Applied).card

        assertEquals(before.id, applied.id) { "a save keeps the card's identity" }
        assertEquals(2L, applied.revision)
        assertEquals(editedAt, applied.updatedAt)
        assertEquals(SeedProvenance, applied.provenance) { "a user save retains the card's provenance (§3)" }
        assertEquals(content.source, applied.content.source) { "a save keeps the stored source verbatim (§3)" }
        assertEquals("A user's corrected meaning, distinct from the seed text.", applied.content.meaning)

        // The applied card is what the read side reports from here on, and a
        // second save on the new revision applies too — the reload-and-retry
        // story §5 step 5 promises.
        assertEquals(applied, library.findCardById(before.id))
        val second = library.applyRevision(CardEdit(before.id, 2L, contentWithMeaning(SEED_FIXTURE, "A second save."), editedAt.plusSeconds(60)))
        assertTrue(second is CardEditOutcome.Applied && second.card.revision == 3L, "the retry on the current revision must apply, got $second")
        assertEquals(3L, checkNotNull(library.findCardById(before.id)).revision)
    }

    @Test
    fun `two writers on one original revision get one applied and one stale carrying the winner`() {
        val content = contentOf(SEED_FIXTURE)
        val key = keyOf(content)
        val card = checkNotNull(store.findCard(key))
        // The history entry the acceptance criteria resolve against: recorded
        // before either writer runs, so it points at the same card row.
        val lookupTime = Instant.parse("2026-12-11T15:30:00Z")
        assertNotNull(store.recordStoredLookup(key, content.source.phrase, lookupTime))

        val firstContent = contentWithMeaning(SEED_FIXTURE, "The first writer's corrected meaning.")
        val secondContent = contentWithMeaning(SEED_FIXTURE, "The second writer's corrected meaning.")
        val firstTime = Instant.parse("2026-12-11T15:31:00Z")
        val secondTime = Instant.parse("2026-12-11T15:32:00Z")

        val outcomes = runConcurrently(
            listOf(
                Callable { library.applyRevision(CardEdit(card.id, 1L, firstContent, firstTime)) },
                Callable { library.applyRevision(CardEdit(card.id, 1L, secondContent, secondTime)) },
            ),
        )

        val applied = outcomes.filterIsInstance<CardEditOutcome.Applied>()
        val stale = outcomes.filterIsInstance<CardEditOutcome.Stale>()
        assertEquals(1, applied.size, "exactly one writer wins the revision, got $outcomes")
        assertEquals(1, stale.size, "exactly one writer goes stale, got $outcomes")

        val winner = applied.single()
        val loser = stale.single()
        assertEquals(2L, winner.card.revision)
        assertEquals(winner.card, loser.current) { "the stale writer is told the card as it stands: the winner (§4)" }

        // The loser's content is dropped, never merged; the winner's is stored.
        val stored = checkNotNull(library.findCardById(card.id))
        assertEquals(winner.card, stored)
        assertTrue(
            stored.content.meaning == "The first writer's corrected meaning." ||
                stored.content.meaning == "The second writer's corrected meaning.",
        )
        assertEquals(SeedProvenance, stored.provenance)

        // "The winner's card is what history entries resolve to": the entry
        // recorded before the race points at the winner's id, and reading
        // through that id gives the winner's card.
        val history = library.pageHistory(10, null)
        assertEquals(1, history.items.size)
        val item = history.items.single()
        assertEquals(winner.card.id.toString(), item.cardId)
        assertEquals(content.source.phrase, item.phrase)
        assertEquals(winner.card, library.findCardById(UUID.fromString(item.cardId)))
    }

    @Test
    fun `an edit of an absent id reports Missing and changes nothing`() {
        val edited = contentWithMeaning(SEED_FIXTURE, "An edit for a card that does not exist.")
        val outcome = library.applyRevision(CardEdit(UUID.randomUUID(), 1L, edited, Instant.parse("2026-12-11T16:00:00Z")))
        assertEquals(CardEditOutcome.Missing, outcome)
        assertEquals(2, totalCardCount()) { "a missing id writes no row" }
    }

    @Test
    fun `a stale edit against a moved revision reports Stale with the current card`() {
        val content = contentOf(SEED_FIXTURE)
        val card = checkNotNull(store.findCard(keyOf(content)))
        val winner = contentWithMeaning(SEED_FIXTURE, "The winner's meaning.")
        library.applyRevision(CardEdit(card.id, 1L, winner, Instant.parse("2026-12-11T16:10:00Z")))

        val outcome = library.applyRevision(CardEdit(card.id, 1L, contentWithMeaning(SEED_FIXTURE, "The late writer's meaning."), Instant.parse("2026-12-11T16:11:00Z")))
        assertTrue(outcome is CardEditOutcome.Stale, "a save on the spent revision must go stale, got $outcome")
        val current = (outcome as CardEditOutcome.Stale).current
        assertNotNull(current)
        assertEquals(2L, current!!.revision)
        assertEquals("The winner's meaning.", current.content.meaning) { "the stale writer is handed the winner's card" }
    }

    @Test
    fun `pageHistory rejects limits outside the contract range`() {
        assertThrows(IllegalArgumentException::class.java) { library.pageHistory(0, null) }
        assertThrows(IllegalArgumentException::class.java) { library.pageHistory(101, null) }
        assertThrows(IllegalArgumentException::class.java) { library.pageHistory(20, -1L) }
    }

    // --- cursor paging ---------------------------------------------------------------

    @Test
    fun `history pages descend, are exclusive, and stay stable across a newer insertion`() {
        val first = contentOf(SEED_FIXTURE)
        val firstKey = keyOf(first)
        val second = contentOf(DIRTY_FIXTURE)
        val secondKey = keyOf(second)
        assertNotNull(store.findCard(firstKey))
        assertNotNull(store.findCard(secondKey))

        // Five recorded lookups: history ids 1..5 by construction (the reset
        // restarts the identity), alternating between the two seed cards.
        val recorded = mutableListOf<Triple<String, String, Instant>>()
        for (index in 1..5) {
            val key = if (index % 2 == 1) firstKey else secondKey
            val phrase = "поиск номер $index"
            val at = Instant.parse("2026-12-11T17:00:00Z").plusSeconds(index * 60L)
            assertNotNull(store.recordStoredLookup(key, phrase, at))
            recorded += Triple(index.toString(), phrase, at)
        }

        // Page 1: the two newest rows, id descending, with the exclusive
        // cursor that names the last returned id.
        val page1 = library.pageHistory(2, null)
        assertEquals(listOf("5", "4"), page1.items.map { it.id })
        assertEquals("4", page1.nextBefore) { "another page exists, so nextBefore is the last item's id (§4)" }

        // A newer insertion lands — id 6 — between the two pages. Because the
        // walk is `id < cursor` descending, the remaining pages are exactly
        // what they were before the insertion: stable.
        assertNotNull(store.recordStoredLookup(secondKey, "шестой поиск после первой страницы", Instant.parse("2026-12-11T17:10:00Z")))

        val page2 = library.pageHistory(2, checkNotNull(page1.nextBefore).toLong())
        assertEquals(listOf("3", "2"), page2.items.map { it.id }) { "the newer insertion must not shift the pages" }
        assertEquals("2", page2.nextBefore)

        // The final page: one row left, and nextBefore is explicitly null.
        val page3 = library.pageHistory(2, checkNotNull(page2.nextBefore).toLong())
        assertEquals(listOf("1"), page3.items.map { it.id })
        assertNull(page3.nextBefore) { "the final page ends with nextBefore: null (§4)" }

        // Every item is the row as recorded: the submitted phrase verbatim,
        // the language, the stored lookup time, and a cardId that resolves to
        // one of the two stored cards.
        val all = library.pageHistory(100, null).items.associateBy { it.id }
        val firstCard = checkNotNull(store.findCard(firstKey))
        val secondCard = checkNotNull(store.findCard(secondKey))
        val storedIds = setOf(firstCard.id.toString(), secondCard.id.toString())
        for ((id, phrase, at) in recorded) {
            val item = checkNotNull(all[id])
            assertEquals(phrase, item.phrase)
            assertEquals("ru", item.sourceLanguage)
            assertEquals(at, item.lookedUpAt)
            assertTrue(item.cardId in storedIds) { "item $id resolves to a stored card, got ${item.cardId}" }
            assertNotNull(library.findCardById(UUID.fromString(item.cardId)))
        }
        // Odd ids belong to the first card's key, even ids to the second's:
        // the entries link to the card each lookup actually resolved.
        assertEquals(firstCard.id.toString(), all["5"]!!.cardId)
        assertEquals(secondCard.id.toString(), all["4"]!!.cardId)
        assertNotEquals(all["5"]!!.cardId, all["4"]!!.cardId)
    }

    @Test
    fun `a page larger than history ends with nextBefore null and no empty trailing page`() {
        val content = contentOf(SEED_FIXTURE)
        assertNotNull(store.recordStoredLookup(keyOf(content), "единственный поиск", Instant.parse("2026-12-11T18:00:00Z")))

        val page = library.pageHistory(20, null)
        assertEquals(1, page.items.size)
        assertNull(page.nextBefore) { "one row inside a full-size page is the end, not a cursor" }

        // An exclusive cursor past the end is an empty final page, not an error.
        val beyond = library.pageHistory(20, page.items.single().id.toLong())
        assertTrue(beyond.items.isEmpty())
        assertNull(beyond.nextBefore)
    }

    /**
     * #399: a cardless row is visible when it is not a completed attempt. A
     * refused attempt's row — `outcome` `invalid_request`, `card_id` NULL —
     * is exactly what the page is for, while a `completed` row whose card is
     * gone (V12's `ON DELETE SET NULL`) stays hidden.
     */
    @Test
    fun `pageHistory shows a refused attempt and omits a completed row whose card is null`() {
        val content = contentOf(SEED_FIXTURE)
        val recordedAt = Instant.parse("2026-12-11T19:00:00Z")
        val card = checkNotNull(store.recordStoredLookup(keyOf(content), "успешный поиск", recordedAt))

        // The refused attempt: principal_id NULL, card_id NULL, outcome not completed.
        jdbc.update(
            "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at, outcome) VALUES (NULL, ?, ?, ?::timestamptz, 'invalid_request')",
            "refused unowned", "ru", recordedAt.toString(),
        )
        // The completed attempt whose card was deleted: principal_id NULL,
        // card_id NULL, outcome completed — the shape the page still hides.
        jdbc.update(
            "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at, outcome) VALUES (NULL, ?, ?, ?::timestamptz, 'completed')",
            "deleted-card unowned", "ru", recordedAt.toString(),
        )

        val page = library.pageHistory(20, null)

        assertEquals(2, page.items.size) {
            "the refused attempt appears and the completed cardless row is skipped, got ${page.items.map { it.id }}"
        }
        val byPhrase = page.items.associateBy { it.phrase }
        val refused = byPhrase.getValue("refused unowned")
        assertNull(refused.cardId) { "a refused attempt resolved no card" }
        assertEquals("ru", refused.sourceLanguage)
        assertEquals("invalid_request", refused.outcome)
        val item = byPhrase.getValue("успешный поиск")
        assertEquals(card.id.toString(), item.cardId)
        assertEquals(recordedAt, item.lookedUpAt)
        assertEquals("completed", item.outcome)
    }

    // --- helpers ----------------------------------------------------------------------

    private fun runConcurrently(calls: List<Callable<CardEditOutcome>>): List<CardEditOutcome> {
        val executor: ExecutorService = Executors.newFixedThreadPool(calls.size)
        try {
            val gate = CountDownLatch(1)
            val futures = calls.map { call ->
                executor.submit(Callable {
                    gate.await(10, TimeUnit.SECONDS)
                    call.call()
                })
            }
            gate.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun classpathResourceText(path: String): String {
        val stream = javaClass.classLoader.getResourceAsStream(path)
            ?: error("missing classpath resource $path")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(classpathResourceText(fixturePath), CardContent::class.java)

    private fun contentWithMeaning(fixturePath: String, meaning: String): CardContent {
        val document = DomainJson.readDocument(classpathResourceText(fixturePath)) as ObjectNode
        document.put("meaning", meaning)
        return DomainJson.mapper.convertValue(document, CardContent::class.java)
    }

    private fun keyOf(content: CardContent): LookupKey =
        LookupKey.of(content.source.language, content.source.phrase)

    private fun totalCardCount(): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM card_documents", Int::class.java))
}
