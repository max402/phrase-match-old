package app.phrasematch.knowledge

import app.phrasematch.storage.JooqKnowledgeStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #151's suite on real PostgreSQL: the stored sense-navigation read behind
 * `GET /api/v2/senses/{senseId}`, filled through
 * [JooqKnowledgeStore.importSeed] from the synthetic fixture embedded below
 * and served through the real Spring MVC stack.
 *
 * The fixture's stored state, all text synthetic:
 *
 * - one English source sense ("Walk the Chain" s1) with four outgoing
 *   assertions: accepted rank-1 variant edges to two *same-language* (de)
 *   candidates and to one English candidate, plus one **unreviewed** edge to
 *   a further de expression that review has not accepted;
 * - the first de candidate's own sense carrying a distinct accepted rank-1
 *   outgoing edge to a further de expression — the destination's separate
 *   edge, so navigation past it is checkable;
 * - every id is the name-derived stored id #150's import files, so the
 *   fixture's ranked ids are pinned, not re-rolled.
 *
 * What the suite proves:
 *
 * - AC1: the German request returns the pinned ranked sense ids and carries
 *   no English candidate and no unreviewed candidate, answers with schema
 *   version 2 including the sense's stored revision and gloss, and every
 *   served body validates against the published
 *   `contract/mvp/counterpart-projection.schema.json` (#353);
 * - AC2: the two de candidates tie on the reviewer rank (both 1), and the
 *   served order is the approved tie-break — the de-b edge is seeded
 *   *first*, so the order cannot be arrival order;
 * - AC3: navigating to a candidate's sense id answers that sense's own
 *   distinct outgoing edge;
 * - AC4 (#353): an unknown sense id consults neither provider spy; a known
 *   sense with no counterpart in the requested language consults the
 *   embedding seam once — with no suggestions the empty stored projection
 *   is served — while the exact stored hit observes zero calls to both
 *   spies, so the spies are demonstrably on the live path;
 * - the seed import refuses a display text over 160 and a gloss over 400
 *   code points, the bounds the projection schema pins (#353).
 *
 * Plus the route's parameter and existence verdicts (400 for a missing,
 * blank, or unapproved targetLanguage; 404 for an unknown sense id; a stored
 * sense with no approved counterpart in the language answers 200 with an
 * empty array), and the ranking rule's cap and unranked-last behavior at the
 * unit level.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class StoredLookupIntegrationTest {

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var knowledgeStore: JooqKnowledgeStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /** A sense id no row carries: the route's existence verdict. */
        val UNKNOWN_SENSE_ID: UUID = UUID.nameUUIDFromBytes("unknown-sense".toByteArray(Charsets.UTF_8))

        /**
         * #151's fixture, parsed by the same strict path a real import uses.
         * The de-a edge is seeded *before* the de-b edge on purpose: the two
         * de candidates tie on rank 1, and their name-derived sense ids sort
         * de-b first, so the served order is the tie-break's — the reverse of
         * the seeded order, which therefore cannot explain it.
         */
        private val SEED_JSON: String =
            """
            {
              "meaningKnots": [
                {"key": "synthetic:knot-path", "label": "guiding someone along a physical path"},
                {"key": "synthetic:knot-busywork", "label": "keeping someone occupied with trivial tasks"}
              ],
              "expressions": [
                {
                  "key": "synthetic:walk-the-chain",
                  "language": "en",
                  "displayText": "Walk the Chain",
                  "senses": [
                    {"key": "s1", "gloss": "to lead someone along a physical chain or path", "meaningKnot": "synthetic:knot-path"},
                    {"key": "s2", "gloss": "to keep someone occupied with routine busywork", "meaningKnot": "synthetic:knot-busywork"}
                  ]
                },
                {
                  "key": "synthetic:kette-etlanggehen",
                  "language": "de",
                  "displayText": "Die Kette entlanggehen",
                  "senses": [
                    {"key": "s1", "gloss": "jm entlang der Kette führen", "meaningKnot": "synthetic:knot-path"}
                  ]
                },
                {
                  "key": "synthetic:pfad-weisen",
                  "language": "de",
                  "displayText": "Den Pfad weisen",
                  "senses": [
                    {"key": "s1", "gloss": "den Weg anzeigen", "meaningKnot": "synthetic:knot-path"}
                  ]
                },
                {
                  "key": "synthetic:show-the-path",
                  "language": "en",
                  "displayText": "Show the Path",
                  "senses": [
                    {"key": "s1", "gloss": "to point out the way", "meaningKnot": "synthetic:knot-path"}
                  ]
                },
                {
                  "key": "synthetic:weitergehen",
                  "language": "de",
                  "displayText": "Weitergehen",
                  "senses": [
                    {"key": "s1", "gloss": "sich weiterbewegen", "meaningKnot": "synthetic:knot-path"}
                  ]
                },
                {
                  "key": "synthetic:kette-folgen",
                  "language": "de",
                  "displayText": "Der Kette folgen",
                  "senses": [
                    {"key": "s1", "gloss": "einer Kette folgen", "meaningKnot": "synthetic:knot-path"}
                  ]
                }
              ],
              "directedAssertions": [
                {
                  "source": {"expression": "synthetic:walk-the-chain", "sense": "s1"},
                  "target": {"expression": "synthetic:kette-etlanggehen", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "accepted",
                  "rank": 1,
                  "evidence": [{"source": "synthetic-corpus", "locator": "synthetic-evidence:A1"}]
                },
                {
                  "source": {"expression": "synthetic:walk-the-chain", "sense": "s1"},
                  "target": {"expression": "synthetic:pfad-weisen", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "accepted",
                  "rank": 1,
                  "evidence": [{"source": "synthetic-corpus", "locator": "synthetic-evidence:B1"}]
                },
                {
                  "source": {"expression": "synthetic:walk-the-chain", "sense": "s1"},
                  "target": {"expression": "synthetic:show-the-path", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "accepted",
                  "rank": 1,
                  "evidence": [{"source": "synthetic-corpus", "locator": "synthetic-evidence:C1"}]
                },
                {
                  "source": {"expression": "synthetic:walk-the-chain", "sense": "s1"},
                  "target": {"expression": "synthetic:kette-folgen", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "unreviewed",
                  "rank": null,
                  "evidence": [{"source": "synthetic-corpus", "locator": "synthetic-evidence:E1"}]
                },
                {
                  "source": {"expression": "synthetic:kette-etlanggehen", "sense": "s1"},
                  "target": {"expression": "synthetic:weitergehen", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "accepted",
                  "rank": 1,
                  "evidence": [{"source": "synthetic-corpus", "locator": "synthetic-evidence:D1"}]
                }
              ]
            }
            """.trimIndent()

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

    /**
     * The provider spies: #151's navigation flow may consult a generation
     * seam and an embedding seam, but only after the stored probe. These
     * stand in for both and count every call, so AC4's zero-call verdict is
     * observed on the live path — and the miss test below proves the spies
     * really are wired by watching one answer a stored miss.
     */
    @TestConfiguration
    class ProviderSpies {
        @Bean
        @Primary
        fun generationSpy(): CounterpartGenerationProvider = CounterpartGenerationProvider { _, _ ->
            generationCalls.incrementAndGet()
            StoredLookupResult.NotFound
        }

        @Bean
        @Primary
        fun embeddingSpy(): CounterpartEmbeddingProvider = CounterpartEmbeddingProvider { _ ->
            embeddingCalls.incrementAndGet()
            emptyList()
        }

        companion object {
            val generationCalls = AtomicInteger()
            val embeddingCalls = AtomicInteger()
        }
    }

    @BeforeEach
    fun resetTablesAndSpies() {
        jdbc.execute(
            "TRUNCATE TABLE assertion_evidence, directed_assertions, evidence, senses, expressions, meaning_knots CASCADE",
        )
        ProviderSpies.generationCalls.set(0)
        ProviderSpies.embeddingCalls.set(0)
        knowledgeStore.importSeed(KnowledgeSeed.parse(SEED_JSON))
    }

    // The fixture's stored identity: every id is the name-derived id the
    // import files, derived here from the parsed fixture exactly as the
    // import derives it.
    private val seed: KnowledgeSeed by lazy { KnowledgeSeed.parse(SEED_JSON) }

    private fun senseIdOf(expressionKey: String, senseKey: String): UUID {
        val expression = seed.expressions.single { it.key == expressionKey }
        return seedSenseId(expression.language, expression.normalizedText, senseKey)
    }

    private val sourceSenseId: UUID get() = senseIdOf("synthetic:walk-the-chain", "s1")
    private val deASenseId: UUID get() = senseIdOf("synthetic:kette-etlanggehen", "s1")
    private val deBSenseId: UUID get() = senseIdOf("synthetic:pfad-weisen", "s1")
    private val enBSenseId: UUID get() = senseIdOf("synthetic:show-the-path", "s1")
    private val nextSenseId: UUID get() = senseIdOf("synthetic:weitergehen", "s1")
    private val unreviewedSenseId: UUID get() = senseIdOf("synthetic:kette-folgen", "s1")

    private fun assertionIdOf(sourceSenseId: UUID, targetSenseId: UUID): UUID =
        seedAssertionId(sourceSenseId, targetSenseId)

    /** The served order the tie-break decides: the two tied de sense ids, string-ascending. */
    private val tieBrokenDeOrder: List<UUID> = listOf(deASenseId, deBSenseId).sortedBy { it.toString() }

    /**
     * AC1: the fixture's German group returns the pinned ranked ids — the
     * two accepted de candidates in the served order, each carrying its
     * stable directed edge id — carries neither the English candidate nor
     * the unreviewed de candidate, and answers with the version-2 contract
     * carrying the requested sense's *stored* revision and gloss (#353).
     * The sense is first edited to revision 2 with a distinct gloss, so the
     * served values are its current ones, not the seeded defaults. The body
     * itself is validated against the published schema inside
     * [senseNavigation].
     */
    @Test
    fun germanRequestReturnsThePinnedRankedIdsAndNoEnglishCandidate() {
        // #353: the requested sense is edited before the GET — revision 2
        // with a distinct gloss — so the served values are the sense's
        // *current* stored facts, not the seeded defaults.
        val editedGloss = "to lead someone along a chain by its links"
        val editedRows = jdbc.update(
            "UPDATE senses SET revision = 2, gloss = ? WHERE id = ?",
            editedGloss,
            sourceSenseId,
        )
        assertEquals(1, editedRows) { "the edit landed on the requested sense's row" }

        val body = senseNavigation(sourceSenseId, "de")

        assertEquals(2, body.path("schemaVersion").asInt()) { "the projection is the version-2 contract" }
        assertEquals(sourceSenseId.toString(), body.path("senseId").asText())
        assertEquals("de", body.path("targetLanguage").asText())

        // #353: the served revision and gloss are the edited values — not
        // the seeded ones — so a projection pinned at revision 1 and the
        // seeded gloss cannot pass.
        assertEquals(2L, body.path("revision").asLong()) { "the served revision is the current stored one" }
        assertEquals(editedGloss, body.path("gloss").asText()) { "the served gloss is the current stored one" }
        assertTrue(body.path("revision").isNumber, "the revision travels as a JSON number")

        val counterparts = body.path("counterparts")
        assertEquals(2, counterparts.size(), "exactly the two accepted de candidates are served")
        assertEquals(
            tieBrokenDeOrder.map { it.toString() },
            counterparts.map { it.path("targetSenseId").asText() },
            "the pinned ranked sense ids, in the tie-broken order",
        )

        val serialized = body.toString()
        assertTrue(serialized.contains(deASenseId.toString()), "the first pinned German id is served")
        assertTrue(serialized.contains(deBSenseId.toString()), "the second pinned German id is served")
        assertTrue(!serialized.contains(enBSenseId.toString()), "the English candidate is filtered out before the projection")
        assertTrue(
            !serialized.contains(unreviewedSenseId.toString()),
            "the unreviewed de candidate is not an approved candidate",
        )

        // Every served counterpart carries the stable directed edge it was
        // projected through, and the stored display facts of its expression.
        val expectedFacts = mapOf(
            deASenseId to Triple("Die Kette entlanggehen", "jm entlang der Kette führen", "synthetic:kette-etlanggehen"),
            deBSenseId to Triple("Den Pfad weisen", "den Weg anzeigen", "synthetic:pfad-weisen"),
        )
        for (entry in counterparts) {
            val targetSenseId = UUID.fromString(entry.path("targetSenseId").asText())
            assertEquals(
                assertionIdOf(sourceSenseId, targetSenseId).toString(),
                entry.path("assertionId").asText(),
                "the served edge is the stored directed assertion from the requested sense",
            )
            assertEquals("de", entry.path("language").asText())
            val (expectedDisplay, expectedGloss, _) = expectedFacts.getValue(targetSenseId)
            assertEquals(expectedDisplay, entry.path("displayText").asText())
            assertEquals(expectedGloss, entry.path("gloss").asText())
        }
    }

    /**
     * AC2: the two de candidates tie on the reviewer rank — both edges carry
     * rank 1 in the store — and the served order is the approved tie-break:
     * the target sense ids in ascending string order. The de-a edge was
     * seeded first and its sense id sorts second, so the seeded order cannot
     * explain the served order.
     */
    @Test
    fun equalRankCandidatesAreOrderedByTheApprovedTieBreak() {
        // The tie is real stored state, not a test assumption: both edges
        // carry the same reviewer rank.
        val ranks = jdbc.queryForList(
            "SELECT rank FROM directed_assertions WHERE source_sense_id = ? AND review_status = 'accepted' AND kind = 'variant' ORDER BY rank",
            Int::class.java,
            sourceSenseId,
        )
        assertEquals(listOf(1, 1, 1), ranks) { "the two de candidates and the en candidate tie on rank 1" }

        val served = senseNavigation(sourceSenseId, "de").path("counterparts").map { it.path("targetSenseId").asText() }
        assertEquals(
            tieBrokenDeOrder.map { it.toString() },
            served,
            "the equal-score candidates are ordered by the tie-break on the target sense id",
        )
        assertNotEquals(
            listOf(deASenseId.toString(), deBSenseId.toString()),
            served,
            "the seeded order (de-a first) is not the served order",
        )
    }

    /**
     * The ranking rule itself, at the unit level: equal ranks order by the
     * target sense id, an unranked approved candidate sorts after every
     * ranked one, and the served list never exceeds the maximum-variants
     * ceiling.
     */
    @Test
    fun rankerOrdersTiesBySenseIdSortsUnrankedLastAndCapsAtTheCeiling() {
        // Literal ids whose canonical string order is the numeric order, so
        // the expected served order is the documented one and not a hash
        // artifact.
        fun senseId(index: Int) = UUID.fromString("00000000-0000-4000-8000-00000000000$index")
        fun candidate(index: Int, storedRank: Int?) = CounterpartCandidate(
            assertionId = UUID.fromString("10000000-0000-4000-8000-00000000000$index"),
            targetSenseId = senseId(index),
            language = "de",
            displayText = "Ausdruck $index",
            gloss = "Bedeutung $index",
            storedRank = storedRank,
        )

        val unranked = candidate(9, null)
        val ranked = (1..6).map { candidate(it, 1) }

        val rankedOrder = CounterpartRanker.rank(ranked + unranked)
        assertEquals(
            (1..5).map { senseId(it) },
            rankedOrder.map { it.targetSenseId },
            "six tied candidates are cut to the ceiling, in tie-break order; the unranked one is last and is cut",
        )

        val unrankedLast = CounterpartRanker.rank(listOf(unranked, candidate(8, 2)))
        assertEquals(
            listOf(senseId(8), senseId(9)),
            unrankedLast.map { it.targetSenseId },
            "a candidate whose edge carries no reviewer rank sorts after the ranked one",
        )
    }

    /**
     * AC3: following a served counterpart — requesting the German candidate's
     * own sense id — resolves the destination against its own outgoing
     * assertions: the projection's edge is the distinct stored edge from
     * that sense to the next expression, not the edge that led there.
     */
    @Test
    fun navigatingToTheTargetSenseReturnsItsSeparateOutgoingEdge() {
        val body = senseNavigation(deASenseId, "de")

        assertEquals(deASenseId.toString(), body.path("senseId").asText())
        val counterparts = body.path("counterparts")
        assertEquals(1, counterparts.size(), "the destination carries exactly its own outgoing approved edge")

        val edge = counterparts[0]
        val sourceEdgeIds = setOf(
            assertionIdOf(sourceSenseId, deASenseId),
            assertionIdOf(sourceSenseId, deBSenseId),
        )
        assertTrue(
            sourceEdgeIds.none { it.toString() == edge.path("assertionId").asText() },
            "the destination's edge is distinct from every edge that led to it",
        )
        assertEquals(assertionIdOf(deASenseId, nextSenseId).toString(), edge.path("assertionId").asText())
        assertEquals(nextSenseId.toString(), edge.path("targetSenseId").asText())
        assertEquals("Weitergehen", edge.path("displayText").asText())
    }

    /**
     * AC2 (#353): an unknown sense id consults neither provider — the id
     * itself is missing, so there is nothing to suggest against. A known
     * sense with no counterpart in the requested language consults the
     * embedding seam exactly once, and with the spies answering no
     * suggestions the empty stored projection is served — with the
     * generation seam untouched. The exact stored hit observes zero calls
     * to both spies, so the spies are demonstrably on the live path.
     */
    @Test
    fun exactStoredHitObservesZeroCallsToBothProviderSpies() {
        // An unknown id consults neither provider.
        mockMvc.perform(get("/api/v2/senses/$UNKNOWN_SENSE_ID").param("targetLanguage", "de"))
            .andExpect(status().isNotFound)
        assertEquals(0, ProviderSpies.embeddingCalls.get(), "an unknown id consults the embedding seam zero times")
        assertEquals(0, ProviderSpies.generationCalls.get(), "an unknown id consults the generation seam zero times")

        // The known sense without de counterparts consults the embedder once;
        // the spy answers no suggestions, so the empty stored projection is served.
        val empty = senseNavigation(enBSenseId, "de")
        assertEquals(0, empty.path("counterparts").size(), "with no suggestions the stored empty answer is served")
        assertEquals(1, ProviderSpies.embeddingCalls.get(), "a sense without counterparts consults the embedder once")
        assertEquals(0, ProviderSpies.generationCalls.get(), "with no suggestions the generation seam stays untouched")
        ProviderSpies.embeddingCalls.set(0)

        // The exact usable hit: served entirely from storage.
        val body = senseNavigation(sourceSenseId, "de")
        assertEquals(2, body.path("counterparts").size(), "the hit is the fixture's German group")
        assertEquals(0, ProviderSpies.embeddingCalls.get(), "the stored hit never calls the embedding provider")
        assertEquals(0, ProviderSpies.generationCalls.get(), "the stored hit never calls the generation provider")
    }

    /** A stored sense with no approved counterpart in the language answers 200 with an empty array. */
    @Test
    fun aStoredSenseWithoutAnApprovedCounterpartAnswersAnEmptyProjection() {
        val body = senseNavigation(enBSenseId, "de")
        assertEquals(0, body.path("counterparts").size())
        assertEquals(enBSenseId.toString(), body.path("senseId").asText())
    }

    /**
     * AC4 (#353): the seed import refuses text longer than the projection
     * contract allows — a 161-code-point display text (the schema's 160)
     * and a 401-code-point gloss (the schema's 400) — and accepts the
     * bounds themselves, so the gate is the bound and not a stricter rule.
     */
    @Test
    fun seedRejectsTextLongerThanTheProjectionAllows() {
        fun seedJson(displayText: String, gloss: String): String = """
            {
              "meaningKnots": [
                {"key": "synthetic:knot-length", "label": "carrying a sense of length"}
              ],
              "expressions": [
                {
                  "key": "synthetic:length-check",
                  "language": "en",
                  "displayText": "$displayText",
                  "senses": [
                    {"key": "s1", "gloss": "$gloss", "meaningKnot": "synthetic:knot-length"}
                  ]
                }
              ],
              "directedAssertions": []
            }
        """.trimIndent()

        val longDisplay = "x".repeat(161)
        val longGloss = "g".repeat(401)

        val displayFailure = assertThrows(IllegalStateException::class.java) {
            knowledgeStore.importSeed(KnowledgeSeed.parse(seedJson(longDisplay, "a sense within the bound")))
        }
        assertTrue(
            displayFailure.message!!.contains("161 code points"),
            "the over-long display text is reported with its measured length: ${displayFailure.message}",
        )

        val glossFailure = assertThrows(IllegalStateException::class.java) {
            knowledgeStore.importSeed(KnowledgeSeed.parse(seedJson("Within the Bound", longGloss)))
        }
        assertTrue(
            glossFailure.message!!.contains("401 code points"),
            "the over-long gloss is reported with its measured length: ${glossFailure.message}",
        )

        // The bounds themselves import cleanly: the gate is the schema's
        // bound, not a stricter rule.
        knowledgeStore.importSeed(KnowledgeSeed.parse(seedJson("x".repeat(160), "g".repeat(400))))
    }

    /** The route's existence and parameter verdicts, before any projection is built. */
    @Test
    fun unknownSenseIsNotFoundAndUnapprovedTargetsAreInvalidRequests() {
        mockMvc.perform(get("/api/v2/senses/$UNKNOWN_SENSE_ID").param("targetLanguage", "de"))
            .andExpect(status().isNotFound)

        mockMvc.perform(get("/api/v2/senses/$sourceSenseId"))
            .andExpect(status().isBadRequest)
        mockMvc.perform(get("/api/v2/senses/$sourceSenseId").param("targetLanguage", "  "))
            .andExpect(status().isBadRequest)
        mockMvc.perform(get("/api/v2/senses/$sourceSenseId").param("targetLanguage", "fr"))
            .andExpect(status().isBadRequest)
    }

    /** A malformed sense id is the invalid_request envelope, not Boot's default 400 body. */
    @Test
    fun malformedSenseIdAnswersTheInvalidRequestEnvelope() {
        val response = mockMvc.perform(get("/api/v2/senses/not-a-uuid").param("targetLanguage", "de"))
            .andExpect(status().isBadRequest)
            .andReturn().response
        val envelope = ObjectMapper().readTree(response.contentAsByteArray)
        assertEquals("invalid_request", envelope.path("code").asText())
        assertEquals(false, envelope.path("retryable").asBoolean())
        assertTrue(
            envelope.path("message").asText().contains("senseId"),
            "the envelope names the path value that failed conversion: ${envelope.path("message").asText()}",
        )
    }

    /**
     * A storage failure on the stored lookup is the retryable 503 envelope.
     * The senses table is renamed away so the port's first read fails, then
     * restored so later tests still see the imported fixture.
     */
    @Test
    fun aStorageFailureAnswersTheRetryableStorageFailureEnvelope() {
        jdbc.execute("ALTER TABLE senses RENAME TO senses_away")
        try {
            val response = mockMvc.perform(
                get("/api/v2/senses/$sourceSenseId").param("targetLanguage", "de"),
            ).andExpect(status().isServiceUnavailable)
                .andReturn().response
            val envelope = ObjectMapper().readTree(response.contentAsByteArray)
            assertEquals("storage_failure", envelope.path("code").asText())
            assertEquals(true, envelope.path("retryable").asBoolean())
            assertEquals(
                "the storage layer failed; the request can be retried",
                envelope.path("message").asText(),
            )
        } finally {
            jdbc.execute("ALTER TABLE senses_away RENAME TO senses")
        }
    }

    /**
     * The published projection schema, compiled from the copy
     * `backend/build.gradle.kts`'s processResources packages from
     * `contract/mvp` — the same document the Node contract tests use — so
     * every served body is checked against the real contract, not a test
     * local re-statement of it (#353).
     */
    private val projectionSchema: JsonSchema by lazy {
        val text = checkNotNull(
            javaClass.classLoader.getResourceAsStream("contract/mvp/counterpart-projection.schema.json"),
        ) { "the packaged contract/mvp/counterpart-projection.schema.json is missing from the classpath" }
            .use { it.readBytes().toString(Charsets.UTF_8) }
        JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(text)
    }

    /** One successful navigation GET: its parsed projection document, checked
     *  against the published schema (#353). */
    private fun senseNavigation(senseId: UUID, targetLanguage: String): JsonNode {
        val result = mockMvc.perform(
            get("/api/v2/senses/$senseId").param("targetLanguage", targetLanguage),
        ).andExpect(status().isOk)
            .andReturn().response
        assertEquals("application/json", result.contentType)
        val body = ObjectMapper().readTree(result.contentAsByteArray)
        val violations = projectionSchema.validate(body)
        assertTrue(
            violations.isEmpty(),
            "the served body must validate against the published projection schema: $violations",
        )
        return body
    }
}
