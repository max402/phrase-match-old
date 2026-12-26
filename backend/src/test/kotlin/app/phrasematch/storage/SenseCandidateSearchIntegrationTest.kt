package app.phrasematch.storage

import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.knowledge.CANDIDATE_LIMIT
import app.phrasematch.knowledge.EMBEDDING_DIMENSION
import app.phrasematch.knowledge.EmbeddingVector
import app.phrasematch.knowledge.NotFoundCounterpartGenerator
import app.phrasematch.knowledge.SIMILARITY_CUTOFF
import app.phrasematch.knowledge.SenseCandidate
import app.phrasematch.knowledge.SenseCandidateSearch
import app.phrasematch.knowledge.StoredLookupRequest
import app.phrasematch.knowledge.StoredLookupResult
import app.phrasematch.knowledge.StoredLookupService
import app.phrasematch.knowledge.CounterpartCandidate
import app.phrasematch.knowledge.CounterpartEmbeddingProvider
import app.phrasematch.knowledge.seedAssertionId
import app.phrasematch.knowledge.seedSenseId
import app.phrasematch.provider.EmbeddingProvider
import app.phrasematch.provider.EmbeddingRequest
import app.phrasematch.provider.EmbeddingResult
import app.phrasematch.provider.FixtureEmbeddingProvider
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #167's suite on real PostgreSQL: the V15 `sense_embeddings` table and
 * [JooqSenseCandidateSearch]'s candidate retrieval, filled from a synthetic
 * directed-knowledge fixture through [JooqKnowledgeStore.importSeed] and
 * vectors written through the store's own upsert, all derived from the
 * deterministic development fixture adapter ([FixtureEmbeddingProvider]) the
 * owner's Default A approves.
 *
 * The fixture's stored state, all text synthetic:
 *
 * - one English source sense ("Walk the Chain" s1) with exactly one accepted
 *   rank-1 variant assertion to one German sense ("Die Kette entlanggehen");
 * - a German sense ("Nahes Pendant") carrying the query's own vector — the
 *   **near** candidate, similarity 1.0 — and **no directed assertion at all**;
 * - a German sense ("Fernes Pendant") carrying a deterministic mixture of the
 *   query vector and an unrelated fixture vector — the **far** candidate,
 *   above the cutoff and strictly below the near one;
 * - a German sense ("Unterhalb der Schwelle") whose mixture sits **below the
 *   approved cutoff**;
 * - a French sense ("La Langue Étrangère") carrying the near vector in a
 *   language outside the approved scope;
 * - a German sense ("Fremdes Modell") carrying the near vector under an
 *   **incompatible model version**.
 *
 * What the suite proves:
 *
 * - AC1: the retrieval returns the near and far sense ids, near then far,
 *   with the near strictly closer and both at or above the cutoff — the
 *   pinned order, decided by similarity, not by insertion order (the far row
 *   is stored first);
 * - AC2: the incompatible-model row is excluded — and the same query under
 *   the row's own version retrieves it, so the exclusion is the version
 *   filter and not a missing row;
 * - AC3: a near vector with no directed assertion is retrieved but never
 *   published: the stored probe's projection carries only the asserted
 *   German counterpart;
 * - AC4 (#353): an exact usable hit invokes the embedding provider zero
 *   times, a known sense without counterparts consults it once, and an
 *   unknown sense id consults neither provider — the spy is on the live path.
 *
 * Plus the scope filters the approved policy names: a below-cutoff vector,
 * an unapproved-language row and a tombstoned sense (GH-165 — a removed
 * top scorer leaves its slot to the next live candidate) are not candidates,
 * the schema pins the agreed dimension, and the deterministic fixture
 * answers the same request with the same vector.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class SenseCandidateSearchIntegrationTest {

    @Autowired private lateinit var knowledgeStore: JooqKnowledgeStore

    @Autowired private lateinit var candidateSearch: JooqSenseCandidateSearch

    @Autowired private lateinit var jdbc: JdbcTemplate

    /** The approved development adapter, registered by default. */
    @Autowired private lateinit var embeddingProvider: EmbeddingProvider

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /** A model version no fixture vector here is stored under except the incompatible row's. */
        private const val INCOMPATIBLE_MODEL_VERSION = "incompatible-384"

        /**
         * #167's fixture: one source sense with one accepted German variant,
         * and the five senses the vector rows hang on. Parsed by the same
         * strict path a real import uses.
         */
        private val SEED_JSON: String =
            """
            {
              "meaningKnots": [
                {"key": "synthetic:knot-path", "label": "guiding someone along a physical path"}
              ],
              "expressions": [
                {
                  "key": "synthetic:walk-the-chain",
                  "language": "en",
                  "displayText": "Walk the Chain",
                  "senses": [
                    {"key": "s1", "gloss": "to lead someone along a physical chain or path", "meaningKnot": "synthetic:knot-path"}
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
                  "key": "synthetic:nahes-pendant",
                  "language": "de",
                  "displayText": "Nahes Pendant",
                  "senses": [
                    {"key": "s1", "gloss": "das nahe Pendant", "meaningKnot": "synthetic:knot-path"}
                  ]
                },
                {
                  "key": "synthetic:fernes-pendant",
                  "language": "de",
                  "displayText": "Fernes Pendant",
                  "senses": [
                    {"key": "s1", "gloss": "das ferne Pendant", "meaningKnot": "synthetic:knot-path"}
                  ]
                },
                {
                  "key": "synthetic:unterhalb-der-schwelle",
                  "language": "de",
                  "displayText": "Unterhalb der Schwelle",
                  "senses": [
                    {"key": "s1", "gloss": "unterhalb der Schwelle", "meaningKnot": "synthetic:knot-path"}
                  ]
                },
                {
                  "key": "synthetic:fremdes-modell",
                  "language": "de",
                  "displayText": "Fremdes Modell",
                  "senses": [
                    {"key": "s1", "gloss": "ein fremdes Modell", "meaningKnot": "synthetic:knot-path"}
                  ]
                },
                {
                  "key": "synthetic:langue-etrangere",
                  "language": "fr",
                  "displayText": "La Langue Étrangère",
                  "senses": [
                    {"key": "s1", "gloss": "la langue étrangère", "meaningKnot": "synthetic:knot-path"}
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

    @BeforeEach
    fun resetTablesAndSeedVectors() {
        jdbc.execute(
            "TRUNCATE TABLE assertion_evidence, directed_assertions, evidence, senses, expressions, meaning_knots CASCADE",
        )
        knowledgeStore.importSeed(app.phrasematch.knowledge.KnowledgeSeed.parse(SEED_JSON))

        // The deterministic vector fixture: every stored vector is derived
        // from the approved adapter's own answers, never hand-picked numbers.
        val query = queryVector()
        val unrelated = vectorOf("Die Kette entlanggehen")

        candidateSearch.store(farSenseId, EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, mix(query, 0.9, unrelated, 0.4)))
        candidateSearch.store(nearSenseId, EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, query))
        candidateSearch.store(belowCutoffSenseId, EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, mix(query, 0.45, unrelated, 0.45)))
        candidateSearch.store(frenchSenseId, EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, query))
        candidateSearch.store(incompatibleSenseId, EmbeddingVector(INCOMPATIBLE_MODEL_VERSION, query))
    }

    // The fixture's stored identity: the name-derived ids the import files,
    // derived here from the parsed fixture exactly as the import derives them.
    private fun senseIdOf(displayText: String): UUID =
        seedSenseId(languageOf(displayText), PhraseNormalization.normalize(displayText), "s1")

    private fun languageOf(displayText: String): String = when (displayText) {
        "Walk the Chain" -> "en"
        "Die Kette entlanggehen", "Nahes Pendant", "Fernes Pendant",
        "Unterhalb der Schwelle", "Fremdes Modell" -> "de"
        "La Langue Étrangère" -> "fr"
        else -> error("the fixture has no expression \"$displayText\"")
    }

    private val sourceSenseId: UUID get() = senseIdOf("Walk the Chain")
    private val assertedGermanSenseId: UUID get() = senseIdOf("Die Kette entlanggehen")
    private val nearSenseId: UUID get() = senseIdOf("Nahes Pendant")
    private val farSenseId: UUID get() = senseIdOf("Fernes Pendant")
    private val belowCutoffSenseId: UUID get() = senseIdOf("Unterhalb der Schwelle")
    private val frenchSenseId: UUID get() = senseIdOf("La Langue Étrangère")
    private val incompatibleSenseId: UUID get() = senseIdOf("Fremdes Modell")

    /** The query vector: the approved adapter's deterministic answer for the source expression. */
    private fun queryVector(): List<Float> = vectorOf("Walk the Chain")

    private fun vectorOf(displayText: String): List<Float> =
        embeddingProvider.embed(EmbeddingRequest(PhraseNormalization.normalize(displayText))).vector.values

    /** A deterministic mixture of two fixture vectors, component-wise. */
    private fun mix(a: List<Float>, weightA: Double, b: List<Float>, weightB: Double): List<Float> =
        a.indices.map { index ->
            val component = a[index] * weightA + b[index] * weightB
            require(component.isFinite())
            component.toFloat()
        }

    /** The similarity PostgreSQL itself computes for one stored row against the query vector. */
    private fun storedSimilarity(senseId: UUID): Double =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT 1 - (embedding <=> CAST(? AS vector)) FROM sense_embeddings WHERE sense_id = ?",
                Double::class.javaObjectType,
                queryVector().joinToString(prefix = "[", postfix = "]"),
                senseId,
            ),
        ) { "the fixture stored no vector for $senseId" }

    /**
     * AC1: the compatible near candidate and the compatible far candidate
     * come back in the approved order — nearest first — and nothing else.
     * The far row is stored *before* the near row, so the served order
     * cannot be insertion order; it is similarity, the approved distance.
     */
    @Test
    fun compatibleCandidatesReturnNearThenFar() {
        val query = EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, queryVector())

        val candidates = candidateSearch.findCandidates(query, CANDIDATE_LIMIT)

        assertEquals(
            listOf(nearSenseId, farSenseId),
            candidates.map { it.senseId },
            "the near candidate then the far candidate, in similarity order",
        )

        val near = candidates.first()
        val far = candidates.last()
        assertTrue(near.similarity > far.similarity, "the near candidate is strictly closer than the far one")
        assertTrue(far.similarity >= SIMILARITY_CUTOFF, "both candidates are at or above the approved cutoff")
        assertTrue(near.similarity <= 1.0, "cosine similarity never exceeds 1")

        // The database itself confirms the fixture's geometry: the near row
        // stores the query vector verbatim, the far row's similarity sits
        // between the cutoff and 1.
        assertEquals(1.0, storedSimilarity(nearSenseId), 1e-9)
        assertTrue(
            storedSimilarity(farSenseId) in (SIMILARITY_CUTOFF + 1e-9)..1.0,
            "the far row's stored similarity is above the cutoff and below the near one",
        )
    }

    /**
     * AC2: the row stored under an incompatible model version is excluded —
     * even though it carries the near vector, which would otherwise tie for
     * first — and the same vector retrieves it under its own version, so the
     * exclusion is the version filter and not a missing row.
     */
    @Test
    fun incompatibleModelVersionRowIsExcluded() {
        val query = EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, queryVector())

        val candidates = candidateSearch.findCandidates(query, CANDIDATE_LIMIT)

        assertFalse(
            candidates.any { it.senseId == incompatibleSenseId },
            "the incompatible-model row is not a candidate of the fixture adapter's query",
        )
        assertEquals(
            listOf(nearSenseId, farSenseId),
            candidates.map { it.senseId },
            "the compatible retrieval is unaffected by the incompatible row",
        )

        // The row exists and is retrievable under its own version.
        val ownVersionQuery = EmbeddingVector(INCOMPATIBLE_MODEL_VERSION, queryVector())
        assertEquals(
            listOf(incompatibleSenseId),
            candidateSearch.findCandidates(ownVersionQuery, CANDIDATE_LIMIT).map { it.senseId },
            "the same vector under its own model version is a candidate",
        )
    }

    /**
     * AC3: retrieval and publication are separate. The near sense carries a
     * vector and no directed assertion: candidate retrieval sees it, but the
     * published counterpart projection of the source sense — served from
     * directed assertions and their evidence alone — does not.
     */
    @Test
    fun nearVectorWithoutDirectedAssertionIsNotAPublishedCounterpart() {
        val query = EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, queryVector())
        val candidates = candidateSearch.findCandidates(query, CANDIDATE_LIMIT)
        assertTrue(
            candidates.any { it.senseId == nearSenseId },
            "the near sense is a retrieval candidate despite carrying no assertion",
        )

        val result = knowledgeStore.find(StoredLookupRequest(sourceSenseId, TargetLanguage.DE))
        assertTrue(result is StoredLookupResult.Found, "the source sense is an exact stored hit")
        val projection = (result as StoredLookupResult.Found).projection
        assertEquals(
            listOf(assertedGermanSenseId),
            projection.counterparts.map { it.targetSenseId },
            "the published counterparts are the directed assertions' targets alone",
        )
        assertFalse(
            projection.counterparts.any { it.targetSenseId == nearSenseId },
            "a near vector with no directed assertion is not published",
        )
    }

    /**
     * AC4 (#353): the exact stored-hit branch bypasses embeddings. A
     * navigation flow wired over the new seam — an embedding provider and a
     * candidate search, both counted — serves an exact usable hit entirely
     * from storage: zero embedding calls, zero retrievals. A known sense
     * with no counterpart consults the seam once (proving the spies are on
     * the live path), while an unknown sense id consults neither provider.
     */
    @Test
    fun exactUsableHitInvokesTheEmbeddingProviderZeroTimes() {
        val embedCalls = AtomicInteger()
        val countedEmbeddings = object : EmbeddingProvider {
            override fun embed(request: EmbeddingRequest): EmbeddingResult {
                embedCalls.incrementAndGet()
                return embeddingProvider.embed(request)
            }
        }
        val retrievalCalls = AtomicInteger()
        val countedSearch = object : SenseCandidateSearch {
            override fun findCandidates(query: EmbeddingVector, limit: Int): List<SenseCandidate> {
                retrievalCalls.incrementAndGet()
                return candidateSearch.findCandidates(query, limit)
            }
        }
        // A test-only call counter over the new seam, not the production
        // wiring: the expression text is fixed because StoredLookupRequest
        // carries none, and the assertion ids are placeholders for edges that
        // are not stored.
        val navigationEmbedder = CounterpartEmbeddingProvider { request ->
            val query = countedEmbeddings.embed(
                EmbeddingRequest(PhraseNormalization.normalize("Walk the Chain")),
            ).vector
            countedSearch.findCandidates(query, CANDIDATE_LIMIT).map { candidate ->
                val facts = jdbc.queryForMap(
                    "SELECT e.language, e.display_text, s.gloss FROM senses s " +
                        "JOIN expressions e ON s.expression_id = e.id WHERE s.id = ?",
                    candidate.senseId,
                )
                CounterpartCandidate(
                    assertionId = seedAssertionId(request.senseId, candidate.senseId),
                    targetSenseId = candidate.senseId,
                    language = facts["language"] as String,
                    displayText = facts["display_text"] as String,
                    gloss = facts["gloss"] as String,
                    storedRank = null,
                )
            }
        }
        val service = StoredLookupService(
            stored = knowledgeStore,
            generation = NotFoundCounterpartGenerator(),
            embedding = navigationEmbedder,
        )

        // An exact usable hit: stored assertions answer, the seam is never touched.
        val hit = service.find(StoredLookupRequest(sourceSenseId, TargetLanguage.DE))
        assertTrue(hit is StoredLookupResult.Found, "the exact usable hit is served from storage")
        assertEquals(0, embedCalls.get(), "an exact usable hit embeds nothing")
        assertEquals(0, retrievalCalls.get(), "an exact usable hit retrieves no candidates")

        // A known sense with no counterpart consults the embedding provider
        // once — the near sense carries a vector and no directed assertion,
        // so the stored walk finds nothing for it (#353's corrected order).
        val empty = service.find(StoredLookupRequest(nearSenseId, TargetLanguage.DE))
        assertTrue(empty is StoredLookupResult.NotFound, "the generator's verdict is served for the suggestions")
        assertEquals(1, embedCalls.get(), "a sense without counterparts consulted the embedding provider once")
        assertEquals(1, retrievalCalls.get(), "a sense without counterparts consulted candidate retrieval once")

        // An unknown sense id consults neither provider: the counts stand.
        val unknown = service.find(
            StoredLookupRequest(UUID.nameUUIDFromBytes("unknown-sense".toByteArray(Charsets.UTF_8)), TargetLanguage.DE),
        )
        assertTrue(unknown is StoredLookupResult.NotFound, "an unknown id answers NotFound")
        assertEquals(1, embedCalls.get(), "an unknown id consults the embedding provider zero further times")
        assertEquals(1, retrievalCalls.get(), "an unknown id consults candidate retrieval zero further times")
    }

    /**
     * The approved cutoff is a filter: the below-cutoff row is stored — the
     * database confirms its similarity is under [SIMILARITY_CUTOFF] — and is
     * not returned.
     */
    @Test
    fun candidateBelowTheCutoffIsNotReturned() {
        val query = EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, queryVector())

        assertTrue(
            storedSimilarity(belowCutoffSenseId) < SIMILARITY_CUTOFF,
            "the fixture's below-cutoff row really sits under the approved cutoff",
        )

        val candidates = candidateSearch.findCandidates(query, CANDIDATE_LIMIT)
        assertFalse(
            candidates.any { it.senseId == belowCutoffSenseId },
            "the below-cutoff row is not a candidate",
        )
    }

    /** The approved maximum is enforced: a limit outside `1..CANDIDATE_LIMIT` is refused. */
    @Test
    fun limitOutsideTheApprovedRangeIsRefused() {
        val query = EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, queryVector())

        listOf(-1, 0, CANDIDATE_LIMIT + 1).forEach { limit ->
            assertThrows(IllegalArgumentException::class.java) {
                candidateSearch.findCandidates(query, limit)
            }
        }
    }

    /**
     * GH-165: the tombstone is a retrieval filter. The near sense carries
     * the query's own vector and would take the top slot; once it is
     * tombstoned it leaves the bounded results entirely — even a limit of
     * one admits the next live candidate instead of the removed one.
     */
    @Test
    fun aTombstonedTopScoringSenseLeavesRoomForTheNextLiveCandidate() {
        val query = EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, queryVector())

        // The near sense takes the top slot while it is live.
        assertEquals(nearSenseId, candidateSearch.findCandidates(query, 1).first().senseId)

        jdbc.update(
            "UPDATE senses SET removed_at = ? WHERE id = ?",
            Instant.parse("2026-12-26T08:00:00Z").atOffset(ZoneOffset.UTC),
            nearSenseId,
        )

        // The tightest bound proves the slot: the removed top scorer no
        // longer consumes it, and the next live candidate fills it.
        val one = candidateSearch.findCandidates(query, 1)
        assertEquals(
            listOf(farSenseId),
            one.map { it.senseId },
            "the tombstoned near sense leaves its slot to the next live candidate",
        )

        val all = candidateSearch.findCandidates(query, CANDIDATE_LIMIT)
        assertEquals(
            listOf(farSenseId),
            all.map { it.senseId },
            "the tombstoned near sense leaves the retrieval entirely",
        )
    }

    /**
     * The approved language scope is a filter: the French row carries the
     * near vector, and a language outside the contract's vocabulary is not
     * an approved candidate scope.
     */
    @Test
    fun unapprovedLanguageRowIsNotReturned() {
        val query = EmbeddingVector(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, queryVector())

        val candidates = candidateSearch.findCandidates(query, CANDIDATE_LIMIT)
        assertFalse(
            candidates.any { it.senseId == frenchSenseId },
            "the French row is outside the approved language scope",
        )
    }

    /**
     * The migration pins the agreed dimension: a vector of any other length
     * is rejected by the schema itself, so an adapter that disagrees with
     * the agreement fails at the write.
     */
    @Test
    fun schemaPinsTheAgreedDimension() {
        val shortVector = List(EMBEDDING_DIMENSION - 1) { 0.5f }
        assertThrows(DataAccessException::class.java) {
            jdbc.update(
                "INSERT INTO sense_embeddings (sense_id, model_version, embedding) VALUES (?, ?, CAST(? AS vector))",
                nearSenseId,
                "wrong-dimension-383",
                shortVector.joinToString(prefix = "[", postfix = "]"),
            )
        }
        // The agreed dimension writes without complaint.
        jdbc.update(
            "INSERT INTO sense_embeddings (sense_id, model_version, embedding) VALUES (?, ?, CAST(? AS vector))",
            nearSenseId,
            "wrong-dimension-check-384",
            queryVector().joinToString(prefix = "[", postfix = "]"),
        )
    }

    /**
     * The development fixture is deterministic by construction: the same
     * request always answers the same vector, on every run.
     */
    @Test
    fun deterministicFixtureAnswersTheSameRequestWithTheSameVector() {
        val first = embeddingProvider.embed(EmbeddingRequest(PhraseNormalization.normalize("Walk the Chain")))
        val second = embeddingProvider.embed(EmbeddingRequest(PhraseNormalization.normalize("Walk the Chain")))

        assertEquals(first.vector.modelVersion, second.vector.modelVersion)
        assertEquals(first.vector.values, second.vector.values)
        assertEquals(FixtureEmbeddingProvider.FIXTURE_MODEL_ID, first.vector.modelVersion)
        assertEquals(EMBEDDING_DIMENSION, first.vector.values.size)
    }
}