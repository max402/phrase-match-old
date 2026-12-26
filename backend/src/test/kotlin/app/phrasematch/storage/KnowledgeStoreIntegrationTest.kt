package app.phrasematch.storage

import app.phrasematch.knowledge.KnowledgeSeed
import app.phrasematch.knowledge.SeedEvidence
import app.phrasematch.knowledge.SeedMeaningKnot
import app.phrasematch.knowledge.SeedSenseRef
import app.phrasematch.knowledge.seedAssertionId
import app.phrasematch.knowledge.seedExpressionId
import app.phrasematch.knowledge.seedMeaningKnotId
import app.phrasematch.knowledge.seedSenseId
import java.sql.DriverManager
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #150's storage suite on real PostgreSQL: the directed knowledge tables of
 * V7__directed_knowledge.sql, filled through [JooqKnowledgeStore.importSeed]
 * from the synthetic fixture at `knowledge/directed-seed.json` — one
 * expression carrying two senses and one directed assertion with two
 * evidence locators, all text synthetic.
 *
 * The suite runs against the production Spring context on the pinned
 * Testcontainers image of #146 ([POSTGRES_TEST_IMAGE]), the same shape as
 * [CardStoreIntegrationTest]. What it proves:
 *
 * - the seeded expression resolves to two distinct stored sense ids (AC1);
 * - the fixture creates exactly one assertion, in the seeded direction, and
 *   zero reverse assertions (AC2);
 * - importing the fixture twice re-files the same records under the same
 *   name-derived ids, keeps both evidence locators, and leaves the assertion
 *   count unchanged (AC3, and the ticket's "same sense and assertion IDs");
 * - a database that existed before V7 — a legacy card and its history row at
 *   Flyway version 6 — keeps both rows when the migration is applied (AC4);
 * - the import is one transaction: a seed that names an undeclared sense
 *   fails validation and writes nothing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class KnowledgeStoreIntegrationTest {

    @Autowired private lateinit var knowledgeStore: JooqKnowledgeStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    companion object {
        /** The port the postgres image listens on inside the container. */
        private const val POSTGRES_SERVICE_PORT = 5432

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
    fun resetKnowledgeTables() {
        jdbc.execute(
            "TRUNCATE TABLE assertion_evidence, directed_assertions, evidence, senses, expressions, meaning_knots CASCADE",
        )
    }

    /** The synthetic fixture, parsed by the same strict path a real import uses. */
    private fun directedSeed(): KnowledgeSeed {
        val text = checkNotNull(directedSeedText()) { "knowledge/directed-seed.json is not on the test classpath" }
        return KnowledgeSeed.parse(text)
    }

    private fun directedSeedText(): String? =
        javaClass.getResourceAsStream("/knowledge/directed-seed.json")
            ?.use { it.readBytes().toString(Charsets.UTF_8) }

    // The fixture's one expression and its two senses, by the ids the import
    // derives from their own keys.
    private val seedExpression get() = checkNotNull(directedSeed().expressions.single())
    private val expressionLanguage get() = seedExpression.language
    private val normalizedText get() = seedExpression.normalizedText
    private val expressionId get() = seedExpressionId(expressionLanguage, normalizedText)
    private val senseIdS1 get() = seedSenseId(expressionLanguage, normalizedText, "s1")
    private val senseIdS2 get() = seedSenseId(expressionLanguage, normalizedText, "s2")
    private val assertionId get() = seedAssertionId(senseIdS1, senseIdS2)

    /**
     * AC1: the seeded expression resolves to two distinct stored sense IDs —
     * one row for the expression itself (display text preserved verbatim,
     * normalized form derived), two sense rows under it with distinct ids,
     * each classified under its own meaning knot.
     */
    @Test
    fun seededExpressionResolvesToTwoDistinctStoredSenseIds() {
        knowledgeStore.importSeed(directedSeed())

        val expressions = jdbc.queryForList(
            "SELECT id, language, display_text, normalized_text FROM expressions",
        )
        assertEquals(1, expressions.size) { "the fixture carries exactly one expression" }
        @Suppress("UNCHECKED_CAST")
        val expressionRow = expressions.single() as Map<String, Any?>
        assertEquals(expressionId, expressionRow["id"])
        assertEquals("en", expressionRow["language"])
        assertEquals("Walk the Chain", expressionRow["display_text"]) { "the display text is stored verbatim" }
        assertEquals("walk the chain", expressionRow["normalized_text"]) { "the normalized form is derived, not submitted" }

        val senses = jdbc.query(
            "SELECT id, sense_key, gloss, meaning_knot_id FROM senses WHERE expression_id = ? ORDER BY sense_key",
            { rs, _ ->
                StoredSense(rs.getObject("id", UUID::class.java), rs.getString("sense_key"), rs.getString("gloss"), rs.getObject("meaning_knot_id", UUID::class.java))
            },
            expressionId,
        )
        assertEquals(listOf("s1", "s2"), senses.map { it.senseKey })
        assertNotEquals(senses[0].id, senses[1].id) { "polysemy produces two distinct stored sense ids" }
        assertEquals(senseIdS1, senses[0].id)
        assertEquals(senseIdS2, senses[1].id)
        assertEquals(
            directedSeed().expressions.single().senses.map { it.gloss },
            senses.map { it.gloss },
        ) { "each sense keeps its own gloss" }
        assertNotEquals(senses[0].meaningKnotId, senses[1].meaningKnotId) { "the two senses sit on different meaning knots" }

        val knots = jdbc.query(
            "SELECT id, label FROM meaning_knots ORDER BY label",
        ) { rs, _ -> rs.getObject("id", UUID::class.java) to rs.getString("label") }
        assertEquals(
            directedSeed().meaningKnots.map { seedMeaningKnotId(it.key) to it.label }.sortedBy { it.second },
            knots,
        )
        assertEquals(
            listOf(senses[0].meaningKnotId, senses[1].meaningKnotId),
            knots.map { it.first },
        ) { "each sense resolves to its declared meaning knot" }
    }

    /**
     * AC2: the fixture creates zero reverse assertions. One directed
     * assertion exists, from the seeded source sense to the seeded target
     * sense; the swapped pair has no row, because reversing a claim is a
     * second, separately seeded assertion — never an inference.
     */
    @Test
    fun fixtureCreatesZeroReverseAssertions() {
        knowledgeStore.importSeed(directedSeed())

        val assertions = jdbc.queryForList(
            "SELECT id, source_sense_id, target_sense_id, kind, review_status, rank FROM directed_assertions",
        )
        assertEquals(1, assertions.size) { "the fixture carries exactly one directed assertion" }
        @Suppress("UNCHECKED_CAST")
        val row = assertions.single() as Map<String, Any?>
        assertEquals(assertionId, row["id"])
        assertEquals(senseIdS1, row["source_sense_id"]) { "the assertion runs from the seeded source sense" }
        assertEquals(senseIdS2, row["target_sense_id"]) { "the assertion runs to the seeded target sense" }
        assertEquals("variant", row["kind"])
        assertEquals("unreviewed", row["review_status"])
        assertEquals(null, row["rank"])

        val reversed = jdbc.queryForObject(
            "SELECT count(*) FROM directed_assertions WHERE source_sense_id = ? AND target_sense_id = ?",
            Int::class.java,
            senseIdS2,
            senseIdS1,
        )
        assertEquals(0, reversed) { "no reverse assertion may exist for a singly seeded direction" }
    }

    /**
     * AC3 and the ticket's repeatability example: importing the fixture twice
     * files the same records under the same sense and assertion ids, keeps
     * both evidence locators linked to the one assertion, and does not change
     * the assertion count.
     */
    @Test
    fun secondImportPreservesBothEvidenceLocatorsAndTheAssertionCount() {
        knowledgeStore.importSeed(directedSeed())
        knowledgeStore.importSeed(directedSeed())

        assertEquals(1, countOf("directed_assertions")) { "the second import adds no assertion" }
        assertEquals(1, countOf("expressions"))
        assertEquals(2, countOf("senses")) { "the second import re-files the same two senses" }
        assertEquals(2, countOf("meaning_knots"))
        assertEquals(2, countOf("evidence"))

        // Stable identity: after two imports the stored ids are still exactly
        // the ids derived from the records' own keys — no second set of rows,
        // no re-rolled ids.
        val storedIds = jdbc.queryForList(
            "SELECT id FROM expressions " +
                "UNION ALL SELECT id FROM senses " +
                "UNION ALL SELECT id FROM directed_assertions",
            UUID::class.java,
        ).toSet()
        assertEquals(setOf(expressionId, senseIdS1, senseIdS2, assertionId), storedIds)

        val locators = jdbc.query(
            "SELECT e.source, e.locator FROM assertion_evidence ae " +
                "JOIN evidence e ON e.id = ae.evidence_id " +
                "WHERE ae.assertion_id = ? ORDER BY e.locator",
            { rs, _ -> rs.getString("source") to rs.getString("locator") },
            assertionId,
        )
        assertEquals(
            listOf(
                "synthetic-corpus" to "synthetic-evidence:E1",
                "synthetic-corpus" to "synthetic-evidence:E2",
            ),
            locators,
        ) { "both evidence locators survive the second import, linked to the one assertion" }
    }

    /**
     * AC4: a database that existed before V7 — migrated only to version 6,
     * holding one legacy card and its linked history row — keeps both rows
     * when the directed-knowledge migration is applied beneath the existing
     * Flyway path, and the V7 tables come up beside them.
     */
    @Test
    fun directedKnowledgeMigrationPreservesLegacyCardAndHistory() {
        val host = postgres.host
        val port = postgres.getMappedPort(POSTGRES_SERVICE_PORT)
        val probeDatabase = "phrasematch_directed_knowledge_upgrade"
        val probeUrl = "jdbc:postgresql://$host:$port/$probeDatabase"
        val maintenanceUrl = "jdbc:postgresql://$host:$port/postgres"

        DriverManager.getConnection(maintenanceUrl, postgres.username, postgres.password).use { admin ->
            admin.createStatement().use { statement ->
                statement.execute("DROP DATABASE IF EXISTS $probeDatabase")
                statement.execute("CREATE DATABASE $probeDatabase")
            }
        }

        val probe = JdbcTemplate(DriverManagerDataSource(probeUrl, postgres.username, postgres.password))
        try {
            // The state a database created before V7 existed is in: V6 and
            // nothing newer.
            Flyway.configure()
                .dataSource(probeUrl, postgres.username, postgres.password)
                .target("6")
                .load()
                .migrate()
            assertEquals(
                (1..6).map { "$it" },
                probe.query("SELECT version FROM flyway_schema_history ORDER BY installed_rank") { rs, _ -> rs.getString("version") },
            ) { "the probe must start at V6, the pre-#150 schema" }

            val cardId = UUID.randomUUID()
            val at = Instant.parse("2026-12-21T08:30:00Z")
            probe.update(
                "INSERT INTO card_documents (id, source_language, normalized_phrase, content, revision, origin, provider, model, prompt_version, updated_at) " +
                    "VALUES (?, 'en', 'walk the chain', '{\"meaning\": \"lead someone along a path\"}'::jsonb, 1, 'seed', NULL, NULL, NULL, ?::timestamptz)",
                cardId,
                at.toString(),
            )
            probe.update(
                "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at) VALUES (?, 'walk the chain', 'en', ?::timestamptz)",
                cardId,
                at.toString(),
            )

            // Apply V7 on top: the default target migrates to the latest
            // version, which is the upgrade this AC describes.
            Flyway.configure().dataSource(probeUrl, postgres.username, postgres.password).load().migrate()

            // The legacy card and its history row survive byte-identically.
            val survivingCard = probe.query(
                "SELECT id, normalized_phrase, revision, origin, content::text, updated_at FROM card_documents",
            ) { rs, _ ->
                listOf(
                    rs.getObject("id", UUID::class.java),
                    rs.getString("normalized_phrase"),
                    rs.getLong("revision"),
                    rs.getString("origin"),
                    rs.getString("content"),
                    rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
                )
            }.single()
            assertEquals(cardId, survivingCard[0]) { "the upgrade must keep the card's UUID" }
            assertEquals(listOf("walk the chain", 1L, "seed", "{\"meaning\": \"lead someone along a path\"}", at), survivingCard.subList(1, 6)) {
                "the upgrade must not touch the rest of the card row"
            }

            val survivingHistory = probe.query(
                "SELECT id, card_id, phrase FROM lookup_history",
            ) { rs, _ -> listOf(rs.getLong("id"), rs.getObject("card_id", UUID::class.java), rs.getString("phrase")) }.single()
            assertEquals(listOf(1L, cardId, "walk the chain"), survivingHistory) {
                "the upgrade must keep the history row and its link"
            }

            // The V7 tables exist beside the preserved V1 rows.
            for (table in listOf("expressions", "senses", "meaning_knots", "directed_assertions", "evidence", "assertion_evidence")) {
                assertEquals(
                    true,
                    probe.queryForObject("SELECT to_regclass('public.$table') IS NOT NULL", java.lang.Boolean::class.java),
                ) { "V7 did not create $table" }
            }
        } finally {
            DriverManager.getConnection(maintenanceUrl, postgres.username, postgres.password).use { admin ->
                admin.createStatement().use { it.execute("DROP DATABASE IF EXISTS $probeDatabase") }
            }
        }
    }

    /**
     * The import is one transaction with a validation gate: a seed whose
     * assertion names a sense no expression declares fails before any insert,
     * and the knowledge tables stay empty.
     */
    @Test
    fun importWritesNothingWhenTheSeedNamesAnUndeclaredSense() {
        val seed = directedSeed()
        val broken = seed.copy(
            directedAssertions = seed.directedAssertions.map {
                it.copy(source = SeedSenseRef(it.source.expression, "s9"))
            },
        )

        assertThrows<IllegalStateException> { knowledgeStore.importSeed(broken) }

        for (table in listOf("expressions", "senses", "meaning_knots", "directed_assertions", "evidence", "assertion_evidence")) {
            assertEquals(0, countOf(table)) { "a rejected seed must leave $table empty" }
        }
    }

    /**
     * #352's AC2: a meaning knot's stored id is derived from its own key,
     * not its label, so re-importing the fixture with one knot's label
     * changed files no second row — the conflict skip keeps one meaning per
     * knot, and the stored row keeps the key and label the first import
     * filed.
     */
    @Test
    fun relabelledKnotKeepsOneRow() {
        knowledgeStore.importSeed(directedSeed())

        val relabelled = directedSeed().let { seed ->
            seed.copy(
                meaningKnots = seed.meaningKnots.map {
                    if (it.key == "synthetic:knot-guiding-along-a-path") {
                        it.copy(label = "a corrected label for the same knot")
                    } else {
                        it
                    }
                },
            )
        }
        knowledgeStore.importSeed(relabelled)

        assertEquals(2, countOf("meaning_knots")) { "a changed label files no second knot row" }

        val knots = jdbc.query(
            "SELECT knot_key, label FROM meaning_knots ORDER BY knot_key",
        ) { rs, _ -> rs.getString("knot_key") to rs.getString("label") }
        assertEquals(
            listOf(
                "synthetic:knot-guiding-along-a-path" to "guiding someone or something along a physical path",
                "synthetic:knot-trivial-busywork" to "keeping someone occupied with trivial tasks",
            ),
            knots,
        ) { "the stored knot keeps its key and the label the first import filed" }
    }

    /**
     * #352's AC3: the assertion id covers only the directed pair, so
     * re-importing the same pair as another kind conflicts on the pair
     * instead of overwriting it. The import fails, the stored kind stays
     * the first import's, and the contradicting import's new evidence never
     * lands — the evidence table keeps the two locators the first import
     * filed.
     */
    @Test
    fun changedKindFailsTheWholeImport() {
        knowledgeStore.importSeed(directedSeed())

        val newKnot = SeedMeaningKnot("synthetic:knot-rollback", "a new meaning knot")
        val contradicting = directedSeed().let { seed ->
            seed.copy(
                meaningKnots = seed.meaningKnots + newKnot,
                directedAssertions = seed.directedAssertions.map {
                    it.copy(
                        kind = "warning",
                        evidence = it.evidence + SeedEvidence("synthetic-corpus", "synthetic-evidence:E3"),
                    )
                },
            )
        }

        assertThrows<IllegalStateException> { knowledgeStore.importSeed(contradicting) }

        val storedNewKnot = jdbc.queryForObject(
            "SELECT count(*) FROM meaning_knots WHERE knot_key = ?",
            Int::class.java,
            newKnot.key,
        )
        assertEquals(0, storedNewKnot) { "the knot inserted before the conflict must roll back" }

        val stored = jdbc.queryForList(
            "SELECT kind, review_status FROM directed_assertions",
        )
        assertEquals(1, stored.size) { "the contradicting import files no second assertion" }
        @Suppress("UNCHECKED_CAST")
        val row = stored.single() as Map<String, Any?>
        assertEquals("variant", row["kind"]) { "the stored kind stays the first import's" }
        assertEquals("unreviewed", row["review_status"]) { "the review status is not overwritten either" }
        assertEquals(2, countOf("evidence")) { "the new evidence of a failed import rolls back" }
        assertEquals(2, countOf("assertion_evidence")) { "no link joins the contradicting claim's evidence" }
    }

    /**
     * #352's AC4: one claim per directed pair is validated before any
     * insert, so a seed carrying the same source-and-target assertion
     * twice is rejected and writes nothing — the second claim can neither
     * overwrite the first nor link its evidence to it.
     */
    @Test
    fun duplicateAssertionIsRejected() {
        val seed = directedSeed()
        val duplicated = seed.copy(
            directedAssertions = seed.directedAssertions + seed.directedAssertions.single(),
        )

        assertThrows<IllegalStateException> { knowledgeStore.importSeed(duplicated) }

        for (table in listOf("expressions", "senses", "meaning_knots", "directed_assertions", "evidence", "assertion_evidence")) {
            assertEquals(0, countOf(table)) { "a rejected seed must leave $table empty" }
        }
    }

    private fun countOf(table: String): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table", Int::class.java))

    private data class StoredSense(val id: UUID, val senseKey: String, val gloss: String, val meaningKnotId: UUID?)
}
