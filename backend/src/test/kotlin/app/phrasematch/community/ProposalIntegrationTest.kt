package app.phrasematch.community

import app.phrasematch.identity.GoogleTokenRejectedException
import app.phrasematch.identity.GoogleTokenVerifier
import app.phrasematch.identity.VerifiedGoogleIdentity
import app.phrasematch.knowledge.KnowledgeSeed
import app.phrasematch.knowledge.seedSenseId
import app.phrasematch.storage.JooqKnowledgeStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #161's suite on real PostgreSQL: change proposals for moderator review,
 * filled through [JooqKnowledgeStore.importSeed] from the synthetic fixture
 * embedded below and served through the real Spring MVC stack.
 *
 * The fixture's stored state, all text synthetic: one English expression
 * ("Alpha"), one sense carrying it, and no directed assertions — a proposal
 * targets one sense, and nothing else the knowledge graph holds is needed.
 * The sense id is the name-derived stored id #150's import files.
 *
 * Accounts are real sign-ins, exactly as [CommunityIntegrationTest]'s are:
 * each test creates an anonymous session through the session route, asks for
 * a sign-in nonce, and exchanges an ID token the deterministic
 * [GoogleTokenVerifier] below resolves to the test's subject — so an
 * "account session" here is a `google_accounts` row the application itself
 * wrote, and an "anonymous session" is a principal that row does not carry.
 *
 * The suite runs on a frozen clock whose instant carries a nine-digit
 * fraction, so the stored `created_at` is only ever the microseconds the
 * service truncates to: the wire answers `.123456Z` where the clock ticks
 * `.123456789Z`, which is what proves the truncation end to end (PostgreSQL
 * would round the nine-digit instant to `.123457Z` on its own).
 *
 * What the suite proves:
 *
 * - AC1 (`submissionIsPendingAndLeavesTheSenseUnchanged`): a valid
 *   submission against revision 2 answers 201 with status pending, both
 *   texts trimmed, the stored instant truncated to microseconds, and the
 *   sense still at revision 2 with its old label;
 * - AC2 (`writersWithoutAccountOrTermsAreRefused`): an anonymous session
 *   and an account without accepted terms are refused with #160's codes —
 *   401 unauthorized and 403 terms_required — and no row is stored; after
 *   acceptance the same submission is stored;
 * - AC3 (`invalidProposalsStoreNothing`): a blank label, a 201 code point
 *   label, a 1001 code point note, an unknown property and a fractional
 *   base revision answer 400 invalid_request, a stale baseRevision answers
 *   409 stale_base, and an unknown senseId answers 404 not_found — all
 *   storing nothing; the exactly-200 code point label is the stored bound;
 * - AC4 (`repeatedSubmissionStoresOneRow`): the same pending proposal
 *   submitted twice answers 200 with the stored row and leaves one row; a
 *   different note is otherwise a new 201 proposal. Overlapping identical
 *   submits (`concurrentIdenticalSubmissionsStoreOneRow`) still leave one
 *   pending row, one 201 and one 200;
 * - AC5 (`readReturnsOnlyTheCallersProposals`): the list answers the
 *   caller's own proposals newest first and never another account's.
 *
 * Plus the route's other pinned verdicts: a jOOQ storage failure on the
 * write and on the read is the retryable 503 storage_failure envelope, and
 * the same text against a newer sense revision is a new proposal
 * (`sameTextAgainstANewRevisionIsANewProposal`).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class ProposalIntegrationTest {

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var knowledgeStore: JooqKnowledgeStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /** A sense id no row carries: the route's existence verdict. */
        val UNKNOWN_ID = UUID.nameUUIDFromBytes("unknown-proposal-id".toByteArray(Charsets.UTF_8))

        /** The frozen clock's instant: a nine-digit fraction the store must truncate. */
        val FIXED_INSTANT: Instant = Instant.parse("2026-12-25T10:00:00.123456789Z")

        /** The wire instant the truncated clock's reads as: `.123456`, never `.123457`. */
        const val FIXED_CREATED_AT_WIRE = "2026-12-25T10:00:00.123456Z"

        /** #161's fixture: one expression, one sense, and no assertions. */
        val SEED_JSON: String =
            """
            {
              "meaningKnots": [
                {"key": "synthetic:knot-synonym", "label": "two names for one thing"}
              ],
              "expressions": [
                {
                  "key": "synthetic:alpha",
                  "language": "en",
                  "displayText": "Alpha",
                  "senses": [
                    {"key": "s1", "gloss": "the first letter", "meaningKnot": "synthetic:knot-synonym"}
                  ]
                }
              ],
              "directedAssertions": []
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
     * The frozen clock the services inject: every stored instant in this
     * suite is [FIXED_INSTANT], so the microseconds truncation is checkable
     * against the stored row instead of a moving system clock.
     */
    @TestConfiguration
    class FixedProposalClock {
        @Bean
        @Primary
        fun proposalClock(): Clock = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC)
    }

    /**
     * The deterministic verifier the sign-in routes resolve through: a token
     * string registered here maps to the identity carrying the nonce the
     * nonce route just issued, so an account session is a real sign-in with
     * no Google credential in CI.
     */
    @TestConfiguration
    class DeterministicGoogle {
        @Bean
        @Primary
        fun testGoogleTokenVerifier(): GoogleTokenVerifier = GoogleTokenVerifier { idToken ->
            tokens[idToken] ?: throw GoogleTokenRejectedException("the test verifier knows no such token")
        }

        companion object {
            val tokens = mutableMapOf<String, VerifiedGoogleIdentity>()
        }
    }

    /** A signed-in account: the credential its routes present and its account principal. */
    private data class AccountSession(val credential: String, val principalId: UUID)

    private val tokenCounter = AtomicInteger()

    private val mapper = ObjectMapper()

    @BeforeEach
    fun resetTablesAndReseed() {
        jdbc.execute(
            "TRUNCATE TABLE community_proposals, sense_comments, variant_likes, terms_acceptances, " +
                "assertion_evidence, directed_assertions, evidence, senses, expressions, meaning_knots CASCADE",
        )
        DeterministicGoogle.tokens.clear()
        knowledgeStore.importSeed(KnowledgeSeed.parse(SEED_JSON))
    }

    // The fixture's stored identity: the sense id is the name-derived id the
    // import files, derived here from the parsed fixture exactly as the
    // import derives it.
    private val seed: KnowledgeSeed by lazy { KnowledgeSeed.parse(SEED_JSON) }

    /** The one sense the fixture carries: every proposal in this suite targets it. */
    private val proposedSense: UUID
        get() {
            val expression = seed.expressions.single { it.key == "synthetic:alpha" }
            return seedSenseId(expression.language, expression.normalizedText, "s1")
        }

    // ── AC1: a valid submission is pending and leaves the sense unchanged ────

    @Test
    fun submissionIsPendingAndLeavesTheSenseUnchanged() {
        val account = signInAccount("synthetic:writer-proposal-ac1")
        acceptTerms(account.credential)

        // The ticket's example works against a sense at revision 2.
        jdbc.update("UPDATE senses SET revision = 2 WHERE id = ?", proposedSense)
        val glossBefore = jdbc.queryForObject(
            "SELECT gloss FROM senses WHERE id = ?", String::class.java, proposedSense,
        )

        // Both texts arrive padded: the stored and echoed values are the trimmed ones.
        val created = postProposal(
            account.credential,
            proposedSense,
            baseRevision = 2,
            label = "  tighten the screws  ",
            note = "  please review  ",
            expectStatus = 201,
        )

        assertTrue(created.path("id").isNumber, "the proposal carries its numeric id")
        assertEquals(proposedSense.toString(), created.path("senseId").asText())
        assertEquals(2, created.path("baseRevision").asInt())
        assertEquals("tighten the screws", created.path("label").asText(), "the label is trimmed before it is stored")
        assertEquals("please review", created.path("note").asText(), "the note is trimmed before it is stored")
        assertEquals("pending", created.path("status").asText(), "a new proposal is pending")
        assertEquals(
            FIXED_CREATED_AT_WIRE,
            created.path("createdAt").asText(),
            "the stored instant is the clock's, truncated to microseconds",
        )

        // The sense is unchanged: still at revision 2, still its old label.
        val revisionAfter = jdbc.queryForObject(
            "SELECT revision FROM senses WHERE id = ?", Long::class.java, proposedSense,
        )
        assertEquals(2L, revisionAfter, "the submission left the sense's revision unchanged")
        val glossAfter = jdbc.queryForObject(
            "SELECT gloss FROM senses WHERE id = ?", String::class.java, proposedSense,
        )
        assertEquals(glossBefore, glossAfter, "the submission left the sense's label unchanged")

        // One stored row carrying exactly what the response echoed, and the
        // stored instant is the truncated one PostgreSQL never rounds alone.
        assertEquals(1, countRows("community_proposals"), "exactly one proposal row is stored")
        val stored = jdbc.queryForMap(
            "SELECT label, note, status, base_revision FROM community_proposals",
        )
        assertEquals("tighten the screws", stored["label"])
        assertEquals("please review", stored["note"])
        assertEquals("pending", stored["status"])
        assertEquals(2L, stored["base_revision"])
        val storedCreatedAt = jdbc.queryForObject(
            "SELECT created_at FROM community_proposals",
            OffsetDateTime::class.java,
        )!!
        assertEquals(
            FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS),
            storedCreatedAt.toInstant(),
            "the stored instant is the clock's truncated to microseconds",
        )
    }

    // ── AC2: #160's account and terms refusals, and no row ───────────────────

    @Test
    fun writersWithoutAccountOrTermsAreRefused() {
        // An anonymous session is #160's account-required refusal: 401
        // unauthorized, answered before the body is read, with no row.
        val anonymous = anonymousSession()
        val anonymousRefused = postProposal(
            anonymous, proposedSense, baseRevision = 1, label = "tighten the screws", expectStatus = 401,
        )
        assertEquals("unauthorized", envelopeCodeOf(anonymousRefused))
        val headerlessRefused = postProposal(
            null, proposedSense, baseRevision = 1, label = "tighten the screws", expectStatus = 401,
        )
        assertEquals("unauthorized", envelopeCodeOf(headerlessRefused))
        assertEquals(0, countRows("community_proposals"), "the anonymous writes stored no row")

        // An account without accepted terms is #160's terms refusal: 403
        // terms_required, with no row.
        val account = signInAccount("synthetic:writer-proposal-ac2")
        val termsRefused = postProposal(
            account.credential, proposedSense, baseRevision = 1, label = "tighten the screws", expectStatus = 403,
        )
        assertEquals("terms_required", envelopeCodeOf(termsRefused))
        assertEquals(0, countRows("community_proposals"), "the refused proposal stored no row")

        // After accepting dev-1 the same submission is stored: the gates were
        // the only thing refusing it.
        acceptTerms(account.credential)
        val accepted = postProposal(
            account.credential, proposedSense, baseRevision = 1, label = "tighten the screws", expectStatus = 201,
        )
        assertEquals("pending", accepted.path("status").asText())
        assertEquals(1, countRows("community_proposals"), "the accepted proposal is stored")
    }

    // ── AC3: the invalid proposals answer 400, 400, 409, 404 and store nothing ─

    @Test
    fun invalidProposalsStoreNothing() {
        val account = signInAccount("synthetic:writer-proposal-ac3")
        acceptTerms(account.credential)
        jdbc.update("UPDATE senses SET revision = 2 WHERE id = ?", proposedSense)

        // A blank label — whitespace that trims to nothing — is 400.
        val blank = postProposal(
            account.credential, proposedSense, baseRevision = 2, label = "   ", expectStatus = 400,
        )
        assertEquals("invalid_request", envelopeCodeOf(blank))

        // A 201 code point label is past the bound: spelled with
        // supplementary-plane characters so a UTF-16 unit count (402) cannot
        // pass for the code-point bound.
        val overBoundLabel = "\uD83D\uDE00".repeat(201)
        val labelRefused = postProposal(
            account.credential, proposedSense, baseRevision = 2, label = overBoundLabel, expectStatus = 400,
        )
        assertEquals("invalid_request", envelopeCodeOf(labelRefused))

        // A 1001 code point note is past the note bound.
        val overBoundNote = "🙂".repeat(1001)
        val noteRefused = postProposal(
            account.credential, proposedSense, baseRevision = 2, label = "tighten the screws",
            note = overBoundNote, expectStatus = 400,
        )
        assertEquals("invalid_request", envelopeCodeOf(noteRefused))

        // An unknown property is 400: the strict wire configuration refuses
        // everything the contract's four fields do not name.
        val unknownProperty = mockMvc.perform(
            post("/api/v1/proposals")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content(
                    """{"senseId":"$proposedSense","baseRevision":2,"label":"tighten the screws","extra":true}""",
                ),
        ).andExpect(status().isBadRequest).andReturn().response
        assertEquals("invalid_request", envelopeCodeOf(unknownProperty))

        // A fractional base revision is not a contract integer: 400.
        val fractionalRevision = mockMvc.perform(
            post("/api/v1/proposals")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content(
                    """{"senseId":"$proposedSense","baseRevision":1.5,"label":"tighten the screws"}""",
                ),
        ).andExpect(status().isBadRequest).andReturn().response
        assertEquals("invalid_request", envelopeCodeOf(fractionalRevision))

        // A stale baseRevision — the sense is at 2, the proposal names 1 — is
        // 409 stale_base.
        val stale = postProposal(
            account.credential, proposedSense, baseRevision = 1, label = "tighten the screws", expectStatus = 409,
        )
        assertEquals("stale_base", envelopeCodeOf(stale))

        // An unknown senseId is 404 not_found.
        val unknownSense = postProposal(
            account.credential, UNKNOWN_ID, baseRevision = 1, label = "tighten the screws", expectStatus = 404,
        )
        assertEquals("not_found", envelopeCodeOf(unknownSense))

        assertEquals(0, countRows("community_proposals"), "no refusal stored a row")

        // The exactly-200 code point label is the stored bound: 201, stored
        // as submitted.
        val atBoundLabel = "\uD83D\uDE00".repeat(100) + "a".repeat(100)
        val atBound = postProposal(
            account.credential, proposedSense, baseRevision = 2, label = atBoundLabel, expectStatus = 201,
        )
        assertEquals(atBoundLabel, atBound.path("label").asText(), "the at-bound label is stored as submitted")
        assertEquals(1, countRows("community_proposals"), "only the at-bound proposal is stored")
    }

    // ── AC4: the same pending proposal twice stores one row ──────────────────

    @Test
    fun repeatedSubmissionStoresOneRow() {
        val account = signInAccount("synthetic:writer-proposal-ac4")
        acceptTerms(account.credential)

        val first = postProposal(
            account.credential, proposedSense, baseRevision = 1, label = "tighten the screws", expectStatus = 201,
        )
        val second = postProposal(
            account.credential, proposedSense, baseRevision = 1, label = "tighten the screws", expectStatus = 200,
        )

        assertEquals(first.path("id").asLong(), second.path("id").asLong(), "the repeat answers the stored row")
        assertEquals("pending", second.path("status").asText())
        assertEquals(1, countRows("community_proposals"), "two identical submissions leave exactly one row")

        // The trim-equivalent repeat — padded label, whitespace note — is the
        // same proposal: both texts trim to the stored ones.
        val trimEquivalent = postProposal(
            account.credential,
            proposedSense,
            baseRevision = 1,
            label = "  tighten the screws  ",
            note = "   ",
            expectStatus = 200,
        )
        assertEquals(first.path("id").asLong(), trimEquivalent.path("id").asLong())
        assertEquals(1, countRows("community_proposals"), "the trim-equivalent repeat stored no second row")

        // Otherwise 201: the same label with a different note is a new
        // proposal, stored beside the first.
        val differentNote = postProposal(
            account.credential,
            proposedSense,
            baseRevision = 1,
            label = "tighten the screws",
            note = "a different note",
            expectStatus = 201,
        )
        assertTrue(
            differentNote.path("id").asLong() != first.path("id").asLong(),
            "a different note is a new proposal with its own id",
        )
        assertEquals(2, countRows("community_proposals"), "the distinct proposal is stored beside the first")
    }

    /**
     * Two overlapping identical submits of one pending proposal: the sense
     * row lock serializes them, so one answers 201, the other 200 with the
     * same id, and exactly one row is stored.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun concurrentIdenticalSubmissionsStoreOneRow() {
        val account = signInAccount("synthetic:writer-proposal-concurrent")
        acceptTerms(account.credential)

        val responses = runConcurrently(
            List(2) {
                Callable {
                    postProposalResponse(
                        account.credential,
                        proposedSense,
                        baseRevision = 1,
                        label = "tighten the screws",
                    )
                }
            },
        )

        val statuses = responses.map { it.status }.sorted()
        assertEquals(
            listOf(200, 201),
            statuses,
            "one overlapping submit creates the pending row and the other answers the stored row, got $statuses",
        )
        val ids = responses.map { mapper.readTree(it.contentAsByteArray).path("id").asLong() }.distinct()
        assertEquals(1, ids.size, "both answers name the same stored proposal, got $ids")
        responses.forEach { response ->
            assertEquals("pending", mapper.readTree(response.contentAsByteArray).path("status").asText())
        }
        assertEquals(1, countRows("community_proposals"), "overlapping identical submissions leave exactly one row")
    }

    /**
     * GH-351: the same text against a newer sense revision is a new
     * proposal, not the stale pending row — #164's approval advances the
     * revision, so the duplicate rule names the base revision too: the
     * revision-1 row stays pending, the revision-2 submission answers 201
     * with a new id, and two rows are stored.
     */
    @Test
    fun sameTextAgainstANewRevisionIsANewProposal() {
        val account = signInAccount("synthetic:writer-proposal-revision")
        acceptTerms(account.credential)

        val first = postProposal(
            account.credential, proposedSense, baseRevision = 1, label = "tighten the screws", expectStatus = 201,
        )
        assertEquals("pending", first.path("status").asText())

        jdbc.update("UPDATE senses SET revision = 2 WHERE id = ?", proposedSense)

        val second = postProposal(
            account.credential, proposedSense, baseRevision = 2, label = "tighten the screws", expectStatus = 201,
        )
        assertTrue(
            second.path("id").asLong() != first.path("id").asLong(),
            "the same text against a new revision is a new proposal with its own id",
        )
        assertEquals(2, second.path("baseRevision").asInt(), "the new proposal names the new base revision")
        assertEquals("pending", second.path("status").asText())
        assertEquals(
            2,
            countRows("community_proposals"),
            "the new proposal is stored beside the pending revision-1 row",
        )
    }

    // ── AC5: the list is the caller's own proposals, newest first ────────────

    @Test
    fun readReturnsOnlyTheCallersProposals() {
        val writerA = signInAccount("synthetic:writer-proposal-a")
        val writerB = signInAccount("synthetic:writer-proposal-b")
        acceptTerms(writerA.credential)
        acceptTerms(writerB.credential)

        assertEquals(
            0,
            listProposals(writerA.credential, expectStatus = 200).path("items").size(),
            "an account with no proposals reads an empty list",
        )

        postProposal(writerA.credential, proposedSense, baseRevision = 1, label = "a-first", expectStatus = 201)
        postProposal(writerA.credential, proposedSense, baseRevision = 1, label = "a-second", expectStatus = 201)
        postProposal(writerB.credential, proposedSense, baseRevision = 1, label = "b-only", expectStatus = 201)

        val listOfA = listProposals(writerA.credential, expectStatus = 200)
        val itemsA = listOfA.path("items")
        assertEquals(2, itemsA.size(), "the list holds the caller's own proposals only")
        assertEquals(
            listOf("a-second", "a-first"),
            (0 until itemsA.size()).map { itemsA[it].path("label").asText() },
            "the list is newest first and holds no other account's proposal",
        )

        val listOfB = listProposals(writerB.credential, expectStatus = 200)
        val itemsB = listOfB.path("items")
        assertEquals(1, itemsB.size(), "the other account's list holds its own proposal only")
        assertEquals("b-only", itemsB[0].path("label").asText())

        // The stored rows name their proposers: the list filter is the
        // caller's own principal, never another account's.
        val storedPrincipal = jdbc.queryForObject(
            "SELECT proposer_principal_id FROM community_proposals WHERE label = 'b-only'",
            UUID::class.java,
        )
        assertEquals(writerB.principalId, storedPrincipal)

        // An absent credential is the same 401 the write answers.
        val headerless = listProposals(null, expectStatus = 401)
        assertEquals("unauthorized", envelopeCodeOf(headerless))
    }

    // ── the route's other pinned verdicts ────────────────────────────────────

    /**
     * A jOOQ storage failure is the retryable 503 envelope on the write and
     * on the read: the proposal table is renamed away so the store's first
     * statement fails, then restored so later tests still see the clean
     * tables.
     */
    @Test
    fun aStorageFailureAnswersTheRetryableStorageFailureEnvelope() {
        val account = signInAccount("synthetic:writer-proposal-storage")
        acceptTerms(account.credential)

        jdbc.execute("ALTER TABLE community_proposals RENAME TO community_proposals_away")
        try {
            val submitted = postProposal(
                account.credential, proposedSense, baseRevision = 1, label = "tighten the screws",
                expectStatus = 503,
            )
            assertStorageFailureEnvelope(submitted)

            val listed = listProposals(account.credential, expectStatus = 503)
            assertStorageFailureEnvelope(listed)
        } finally {
            jdbc.execute("ALTER TABLE community_proposals_away RENAME TO community_proposals")
        }
    }

    // ── the suite's helpers ──────────────────────────────────────────────────

    /** One anonymous session credential — a principal `google_accounts` does not carry. */
    private fun anonymousSession(): String {
        val response = mockMvc.perform(post("/api/v1/sessions/anonymous"))
            .andExpect(status().isCreated)
            .andReturn().response
        return mapper.readTree(response.contentAsByteArray).path("credential").asText()
    }

    /**
     * One real sign-in: an anonymous session asks for a nonce, the test
     * registers an ID token the deterministic verifier resolves to [subject]
     * carrying that nonce, and the exchange answers the account session.
     */
    private fun signInAccount(subject: String): AccountSession {
        val installation = anonymousSession()

        val nonceResponse = mockMvc.perform(
            post("/api/v1/sessions/google/nonce").header("Authorization", "Bearer $installation"),
        ).andExpect(status().isCreated).andReturn().response
        val nonce = mapper.readTree(nonceResponse.contentAsByteArray).path("nonce").asText()

        val token = "test-id-token-${tokenCounter.incrementAndGet()}-$subject"
        DeterministicGoogle.tokens[token] = VerifiedGoogleIdentity(subject, null, null, nonce)

        val exchanged = mockMvc.perform(
            post("/api/v1/sessions/google")
                .header("Authorization", "Bearer $installation")
                .contentType("application/json")
                .content("""{"idToken":"$token"}"""),
        ).andExpect(status().isCreated).andReturn().response
        val body = mapper.readTree(exchanged.contentAsByteArray)
        return AccountSession(body.path("credential").asText(), UUID.fromString(body.path("principalId").asText()))
    }

    /** Accepts the development terms; 204 is the only answer this helper accepts. */
    private fun acceptTerms(credential: String) {
        mockMvc.perform(
            post("/api/v1/terms/acceptance")
                .header("Authorization", "Bearer $credential")
                .contentType("application/json")
                .content("""{"termsId":"dev-1"}"""),
        ).andExpect(status().isNoContent)
    }

    /**
     * One proposal POST with a `null` credential left headerless; the
     * expected status is the only one accepted, and the parsed body is
     * returned for the assertions.
     */
    private fun postProposal(
        credential: String?,
        senseId: UUID,
        baseRevision: Long,
        label: String,
        note: String? = null,
        expectStatus: Int,
    ): JsonNode {
        val payload = mutableMapOf<String, Any>(
            "senseId" to senseId.toString(),
            "baseRevision" to baseRevision,
            "label" to label,
        )
        if (note != null) payload["note"] = note
        val builder = post("/api/v1/proposals")
            .contentType("application/json")
            .content(mapper.writeValueAsString(payload))
        if (credential != null) builder.header("Authorization", "Bearer $credential")
        val response = mockMvc.perform(builder)
            .andExpect(expectedStatus(expectStatus))
            .andReturn().response
        return mapper.readTree(response.contentAsByteArray)
    }

    /** One proposal POST that returns the raw response, for concurrent callers. */
    private fun postProposalResponse(
        credential: String,
        senseId: UUID,
        baseRevision: Long,
        label: String,
        note: String? = null,
    ): MockHttpServletResponse {
        val payload = mutableMapOf<String, Any>(
            "senseId" to senseId.toString(),
            "baseRevision" to baseRevision,
            "label" to label,
        )
        if (note != null) payload["note"] = note
        return mockMvc.perform(
            post("/api/v1/proposals")
                .header("Authorization", "Bearer $credential")
                .contentType("application/json")
                .content(mapper.writeValueAsString(payload)),
        ).andReturn().response
    }

    /**
     * Runs [calls] on one thread each, every thread waiting on one latch
     * until the gate opens, so the two submits start together.
     */
    private fun runConcurrently(calls: List<Callable<MockHttpServletResponse>>): List<MockHttpServletResponse> {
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

    /** One list GET with a `null` credential left headerless. */
    private fun listProposals(credential: String?, expectStatus: Int): JsonNode {
        val builder = get("/api/v1/proposals")
        if (credential != null) builder.header("Authorization", "Bearer $credential")
        val response = mockMvc.perform(builder)
            .andExpect(expectedStatus(expectStatus))
            .andReturn().response
        return mapper.readTree(response.contentAsByteArray)
    }

    private fun countRows(table: String): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java) ?: error("no count for $table")

    private fun envelopeCodeOf(response: MockHttpServletResponse): String =
        mapper.readTree(response.contentAsByteArray).path("code").asText()

    private fun envelopeCodeOf(body: JsonNode): String = body.path("code").asText()

    /** The status matcher for one expected HTTP status, the suite's own closed list. */
    private fun expectedStatus(code: Int) = when (code) {
        200 -> status().isOk
        201 -> status().isCreated
        400 -> status().isBadRequest
        401 -> status().isUnauthorized
        403 -> status().isForbidden
        404 -> status().isNotFound
        409 -> status().isConflict
        503 -> status().isServiceUnavailable
        else -> error("the suite never expects status $code")
    }

    private fun assertStorageFailureEnvelope(body: JsonNode) {
        assertEquals("storage_failure", body.path("code").asText())
        assertEquals(true, body.path("retryable").asBoolean())
        assertEquals(
            "the storage layer failed; the request can be retried",
            body.path("message").asText(),
        )
    }
}