package app.phrasematch.community

import app.phrasematch.identity.GoogleTokenRejectedException
import app.phrasematch.identity.GoogleTokenVerifier
import app.phrasematch.identity.VerifiedGoogleIdentity
import app.phrasematch.knowledge.KnowledgeSeed
import app.phrasematch.knowledge.seedAssertionId
import app.phrasematch.knowledge.seedSenseId
import app.phrasematch.storage.JooqKnowledgeStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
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
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #160's suite on real PostgreSQL: likes on directed variants, sense comment
 * threads, and the terms gate behind them, filled through
 * [JooqKnowledgeStore.importSeed] from the synthetic fixture embedded below
 * and served through the real Spring MVC stack.
 *
 * The fixture's stored state, all text synthetic: two English expressions
 * ("Alpha", "Beta"), one sense each, and the two directed variant edges
 * between them — A->B and B->A as their own stored assertions, which is what
 * makes AC3's reverse-direction count checkable. Every id is the name-derived
 * stored id #150's import files, so the fixture's variant ids are pinned.
 *
 * Accounts are real sign-ins: each test creates an anonymous session through
 * the session route, asks for a sign-in nonce, and exchanges an ID token the
 * deterministic [GoogleTokenVerifier] below resolves to the test's subject —
 * so an "account session" here is a `google_accounts` row the application
 * itself wrote, and an "anonymous session" is a principal that row does not
 * carry.
 *
 * What the suite proves:
 *
 * - AC1 (`repeatedLikeStoresOneRow`): two identical likes leave one like row
 *   and count 1;
 * - AC2 (`unlikeRemovesOnlyTheActorsRow`): unliking removes the caller's like
 *   and keeps another account's like;
 * - AC3 (`reverseDirectionCountStaysZero`): liking A->B leaves the count of
 *   B->A at 0;
 * - AC4 (`anonymousReadsButCannotWrite`): a thread read without a credential
 *   answers 200; an anonymous session's like, comment, and terms acceptance
 *   answer 401 and store nothing;
 * - AC5 (`contributionNeedsAcceptedTerms`): before acceptance a comment
 *   answers 403 terms_required with no row, and an account that accepted
 *   only another terms id is refused the same way; after accepting dev-1 the
 *   same comment answers 201;
 * - AC6 (`commentLengthIsBounded`): a 2000 code point comment answers 201; a
 *   blank one and a 2001 code point one answer 400 and store nothing;
 * - AC7 (`threadPagesByTwenty`): with 21 comments the first page has the 20
 *   newest and a nextBefore, and the second page has the oldest one.
 *
 * Plus the route's other pinned verdicts: an unknown variant and an unknown
 * sense are 404 not_found, a malformed `before` is 400 invalid_request, a
 * repeat terms acceptance is 204 again, a jOOQ storage failure is the
 * retryable 503 storage_failure envelope, and a storage failure while
 * resolving the session answers the same envelope
 * (`sessionResolutionStorageFailureAnswers503`).
 *
 * #380 adds the counterpart-like read's cases:
 *
 * - `counterpartLikeReadIsScopedToTheCaller`: two accounts like two outgoing
 *   variants of one sense; each read answers its own membership and the
 *   other's with the same aggregate counts, and the stored likes are
 *   identical before and after both GETs;
 * - `counterpartLikeReadReturnsOnlyVisibleOutgoingVariants`: the accepted
 *   outgoing variants come back across both approved languages, an eligible
 *   unliked variant answers liked false and count 0, and the reverse
 *   assertion, a non-accepted assertion and a removed target are excluded;
 * - `counterpartLikeReadAllowsAnAccountWithoutAcceptedTerms`: a visible
 *   sense with no eligible variants answers 200 with an empty items array
 *   and Cache-Control no-store, with no terms acceptance required;
 * - `counterpartLikeReadRejectsUnauthenticatedCallers`: missing, unknown,
 *   expired and anonymous credentials are the 401 unauthorized;
 * - `counterpartLikeReadDistinguishesMalformedAndHiddenSenses`: a malformed
 *   id is 400 invalid_request and absent and removed senses are 404
 *   not_found with an account credential;
 * - `counterpartLikeReadReportsStorageFailure`: the route's 503
 *   storage_failure with retryable true when its storage read fails.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class CommunityIntegrationTest {

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var knowledgeStore: JooqKnowledgeStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /** A sense and variant id no row carries: the routes' existence verdicts. */
        val UNKNOWN_ID = UUID.nameUUIDFromBytes("unknown-community-id".toByteArray(Charsets.UTF_8))

        /** #160's fixture: two expressions, one sense each, and both directions of the variant edge. */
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
                },
                {
                  "key": "synthetic:beta",
                  "language": "en",
                  "displayText": "Beta",
                  "senses": [
                    {"key": "s1", "gloss": "the second letter", "meaningKnot": "synthetic:knot-synonym"}
                  ]
                }
              ],
              "directedAssertions": [
                {
                  "source": {"expression": "synthetic:alpha", "sense": "s1"},
                  "target": {"expression": "synthetic:beta", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "accepted",
                  "rank": 1,
                  "evidence": [{"source": "synthetic-corpus", "locator": "synthetic-evidence:AB"}]
                },
                {
                  "source": {"expression": "synthetic:beta", "sense": "s1"},
                  "target": {"expression": "synthetic:alpha", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "accepted",
                  "rank": 1,
                  "evidence": [{"source": "synthetic-corpus", "locator": "synthetic-evidence:BA"}]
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
            "TRUNCATE TABLE sense_comments, variant_likes, terms_acceptances, " +
                "assertion_evidence, directed_assertions, evidence, senses, expressions, meaning_knots CASCADE",
        )
        DeterministicGoogle.tokens.clear()
        knowledgeStore.importSeed(KnowledgeSeed.parse(SEED_JSON))
    }

    // The fixture's stored identity: every id is the name-derived id the
    // import files, derived here from the parsed fixture exactly as the
    // import derives it.
    private val seed: KnowledgeSeed by lazy { KnowledgeSeed.parse(SEED_JSON) }

    private fun senseIdOf(expressionKey: String): UUID {
        val expression = seed.expressions.single { it.key == expressionKey }
        return seedSenseId(expression.language, expression.normalizedText, "s1")
    }

    /** The A->B directed variant edge: the like's subject. */
    private val variantAB: UUID get() = seedAssertionId(senseIdOf("synthetic:alpha"), senseIdOf("synthetic:beta"))

    /** The B->A directed variant edge: its own row, its own like count. */
    private val variantBA: UUID get() = seedAssertionId(senseIdOf("synthetic:beta"), senseIdOf("synthetic:alpha"))

    /** The sense whose comment thread the suite reads. */
    private val threadedSense: UUID get() = senseIdOf("synthetic:alpha")

    // ── AC1: a repeated like is one row ──────────────────────────────────────

    @Test
    fun repeatedLikeStoresOneRow() {
        val account = signInAccount("synthetic:writer-repeat")
        acceptTerms(account.credential)

        val first = like(account.credential, variantAB, liked = true)
        val second = like(account.credential, variantAB, liked = true)

        assertEquals(true, first.path("liked").asBoolean())
        assertEquals(1, first.path("count").asInt(), "the first like answers count 1")
        assertEquals(true, second.path("liked").asBoolean())
        assertEquals(1, second.path("count").asInt(), "the repeated like answers count 1, not 2")

        val rows = jdbc.queryForList(
            "SELECT principal_id FROM variant_likes WHERE variant_id = ?",
            UUID::class.java,
            variantAB,
        )
        assertEquals(1, rows.size, "two identical likes leave exactly one like row")
        assertEquals(account.principalId, rows.single(), "the stored row is the caller's")
    }

    // ── AC2: unlike removes only the caller's row ────────────────────────────

    @Test
    fun unlikeRemovesOnlyTheActorsRow() {
        val actor = signInAccount("synthetic:writer-a")
        val other = signInAccount("synthetic:writer-b")
        acceptTerms(actor.credential)
        acceptTerms(other.credential)

        assertEquals(1, like(actor.credential, variantAB, liked = true).path("count").asInt())
        assertEquals(2, like(other.credential, variantAB, liked = true).path("count").asInt())

        val removed = like(actor.credential, variantAB, liked = false)
        assertEquals(false, removed.path("liked").asBoolean(), "the caller's own like is removed")
        assertEquals(1, removed.path("count").asInt(), "the other account's like keeps the count at 1")

        val rows = jdbc.queryForList(
            "SELECT principal_id FROM variant_likes WHERE variant_id = ?",
            UUID::class.java,
            variantAB,
        )
        assertEquals(listOf(other.principalId), rows, "only the other account's like row survives")
    }

    // ── AC3: the reverse direction is its own count ──────────────────────────

    @Test
    fun reverseDirectionCountStaysZero() {
        val account = signInAccount("synthetic:writer-direction")
        acceptTerms(account.credential)

        val forward = like(account.credential, variantAB, liked = true)
        assertEquals(1, forward.path("count").asInt(), "the A->B edge carries the like")

        val reverseRows = jdbc.queryForList(
            "SELECT COUNT(*) FROM variant_likes WHERE variant_id = ?",
            Int::class.java,
            variantBA,
        )
        assertEquals(1, reverseRows.size)
        assertEquals(0, reverseRows.single(), "liking A->B leaves the count of B->A at 0")
    }

    // ── AC4: anonymous reads, but no anonymous write ─────────────────────────

    @Test
    fun anonymousReadsButCannotWrite() {
        // A thread read needs no credential of any kind.
        val headerless = thread(threadedSense, before = null)
        assertEquals(0, headerless.path("items").size(), "the empty thread reads as an empty page")
        assertTrue(headerless.path("nextBefore").isNull, "an empty thread has no next cursor")

        val anonymous = anonymousSession()

        val likeRefused = mockMvc.perform(
            put("/api/v1/variants/$variantAB/like").header("Authorization", "Bearer $anonymous"),
        ).andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(likeRefused, "unauthorized")

        val commentRefused = mockMvc.perform(
            post("/api/v1/senses/$threadedSense/comments")
                .header("Authorization", "Bearer $anonymous")
                .contentType("application/json")
                .content("""{"body":"hello"}"""),
        ).andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(commentRefused, "unauthorized")

        // Accepting the terms is itself a write, and the headerless write is
        // refused the same way.
        val termsRefused = mockMvc.perform(
            post("/api/v1/terms/acceptance")
                .header("Authorization", "Bearer $anonymous")
                .contentType("application/json")
                .content("""{"termsId":"dev-1"}"""),
        ).andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(termsRefused, "unauthorized")

        // The account check runs before the body is read, so a malformed
        // comment or terms document from an anonymous session is still 401.
        val malformedComment = mockMvc.perform(
            post("/api/v1/senses/$threadedSense/comments")
                .header("Authorization", "Bearer $anonymous")
                .contentType("application/json")
                .content("not-json"),
        ).andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(malformedComment, "unauthorized")

        val malformedTerms = mockMvc.perform(
            post("/api/v1/terms/acceptance")
                .header("Authorization", "Bearer $anonymous")
                .contentType("application/json")
                .content("not-json"),
        ).andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(malformedTerms, "unauthorized")

        val headerlessLike = mockMvc.perform(
            put("/api/v1/variants/$variantAB/like"),
        ).andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(headerlessLike, "unauthorized")

        assertEquals(0, countRows("variant_likes"), "the anonymous writes stored no like")
        assertEquals(0, countRows("sense_comments"), "the anonymous writes stored no comment")
        assertEquals(0, countRows("terms_acceptances"), "the anonymous session accepted no terms")
    }

    // ── AC5: contribution needs accepted terms ───────────────────────────────

    @Test
    fun contributionNeedsAcceptedTerms() {
        val account = signInAccount("synthetic:writer-terms")

        // Before acceptance: the comment and the like are both the 403
        // terms_required refusal, and nothing is stored.
        val commentRefused = mockMvc.perform(
            post("/api/v1/senses/$threadedSense/comments")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content("""{"body":"hello"}"""),
        ).andExpect(status().isForbidden).andReturn().response
        assertEnvelopeCode(commentRefused, "terms_required")

        val likeRefused = mockMvc.perform(
            put("/api/v1/variants/$variantAB/like").header("Authorization", "Bearer ${account.credential}"),
        ).andExpect(status().isForbidden).andReturn().response
        assertEnvelopeCode(likeRefused, "terms_required")

        assertEquals(0, countRows("sense_comments"), "the refused comment stored no row")
        assertEquals(0, countRows("variant_likes"), "the refused like stored no row")

        // An account that accepted only another terms id is still refused: the
        // gate names the development terms, not any acceptance.
        jdbc.update(
            "INSERT INTO terms_acceptances (principal_id, terms_id, accepted_at) VALUES (?, 'old-terms', now())",
            account.principalId,
        )
        val staleTermsRefused = mockMvc.perform(
            post("/api/v1/senses/$threadedSense/comments")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content("""{"body":"hello"}"""),
        ).andExpect(status().isForbidden).andReturn().response
        assertEnvelopeCode(staleTermsRefused, "terms_required")
        assertEquals(0, countRows("sense_comments"), "the comment against old-terms stored no row")
        jdbc.update(
            "DELETE FROM terms_acceptances WHERE principal_id = ? AND terms_id = 'old-terms'",
            account.principalId,
        )

        // Any terms id other than the development one is the 400 refusal.
        val wrongTerms = mockMvc.perform(
            post("/api/v1/terms/acceptance")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content("""{"termsId":"dev-2"}"""),
        ).andExpect(status().isBadRequest).andReturn().response
        assertEnvelopeCode(wrongTerms, "invalid_request")
        assertEquals(0, countRows("terms_acceptances"), "the wrong terms id stored no row")

        // After accepting dev-1 — and a repeat acceptance answering 204 again
        // — the same comment answers 201.
        acceptTerms(account.credential)
        acceptTerms(account.credential)

        val comment = postComment(account.credential, threadedSense, "hello")
        assertEquals("hello", comment.path("body").asText())
        assertTrue(comment.path("id").isNumber, "the comment carries its numeric cursor id")

        assertEquals(1, countRows("sense_comments"), "exactly one comment row is stored")
        assertEquals(1, countRows("terms_acceptances"), "the repeat acceptance stored no second row")
    }

    // ── AC6: the comment body is bounded in code points ──────────────────────

    @Test
    fun commentLengthIsBounded() {
        val account = signInAccount("synthetic:writer-bounds")
        acceptTerms(account.credential)

        // 2000 code points, spelled with supplementary-plane characters so a
        // UTF-16 unit count (3000) cannot pass for the code-point bound:
        // exactly 2000 code points answers 201.
        val atBound = "\uD83D\uDE00".repeat(1000) + "a".repeat(1000)
        val accepted = postComment(account.credential, threadedSense, atBound)
        assertEquals(atBound, accepted.path("body").asText(), "the 2000 code point comment is stored as submitted")

        // A blank body — whitespace that trims to nothing — is 400 and
        // stores nothing.
        val blank = mockMvc.perform(
            post("/api/v1/senses/$threadedSense/comments")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content("""{"body":"   "}"""),
        ).andExpect(status().isBadRequest).andReturn().response
        assertEnvelopeCode(blank, "invalid_request")

        // 2001 code points is past the bound: 400 and nothing stored.
        val overBound = "\uD83D\uDE00".repeat(1000) + "a".repeat(1001)
        val refused = mockMvc.perform(
            post("/api/v1/senses/$threadedSense/comments")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content(mapper.writeValueAsString(mapOf("body" to overBound))),
        ).andExpect(status().isBadRequest).andReturn().response
        assertEnvelopeCode(refused, "invalid_request")

        assertEquals(1, countRows("sense_comments"), "only the at-bound comment is stored")

        // The stored comment is the trimmed body.
        val trimmed = postComment(account.credential, threadedSense, "  padded  ")
        assertEquals("padded", trimmed.path("body").asText(), "the comment is trimmed before it is stored")
        val stored = jdbc.queryForList(
            "SELECT body FROM sense_comments WHERE id = ?",
            String::class.java,
            trimmed.path("id").asLong(),
        )
        assertEquals(listOf("padded"), stored, "the trimmed body is what the row holds")
    }

    // ── AC7: the thread pages by twenty, newest first ────────────────────────

    @Test
    fun threadPagesByTwenty() {
        val account = signInAccount("synthetic:writer-pages")
        acceptTerms(account.credential)

        // 21 comments, each answering 201; the cursor ids increase with them.
        val postedIds = (1..21).map { index ->
            val comment = postComment(account.credential, threadedSense, "comment-%02d".format(index))
            comment.path("id").asLong()
        }
        assertEquals(postedIds.sorted(), postedIds, "the cursor ids increase with every comment")

        // The first page: the 20 newest, newest first, and a next cursor.
        val firstPage = thread(threadedSense, before = null)
        val items = firstPage.path("items")
        assertEquals(20, items.size(), "the first page holds the 20 newest comments")

        val firstPageIds = (0 until items.size()).map { items[it].path("id").asLong() }
        assertEquals(firstPageIds.sortedDescending(), firstPageIds, "the page is newest first")
        assertEquals("comment-21", items[0].path("body").asText())
        assertEquals("comment-02", items[19].path("body").asText())

        val nextBefore = firstPage.path("nextBefore").asLong()
        assertEquals(firstPageIds.last(), nextBefore, "nextBefore is the oldest id on the page")

        // The second page: the oldest comment, and no cursor past it.
        val secondPage = thread(threadedSense, before = nextBefore)
        val rest = secondPage.path("items")
        assertEquals(1, rest.size(), "the second page holds the oldest comment")
        assertEquals("comment-01", rest[0].path("body").asText())
        assertEquals(postedIds.first(), rest[0].path("id").asLong())
        assertTrue(secondPage.path("nextBefore").isNull, "the thread has ended: nextBefore is null")
    }

    // ── the route's other pinned verdicts ────────────────────────────────────

    @Test
    fun unknownVariantAndUnknownSenseAreNotFound() {
        val account = signInAccount("synthetic:writer-missing")
        acceptTerms(account.credential)

        val variantRefused = mockMvc.perform(
            put("/api/v1/variants/$UNKNOWN_ID/like").header("Authorization", "Bearer ${account.credential}"),
        ).andExpect(status().isNotFound).andReturn().response
        assertEnvelopeCode(variantRefused, "not_found")

        val unlikeRefused = mockMvc.perform(
            delete("/api/v1/variants/$UNKNOWN_ID/like").header("Authorization", "Bearer ${account.credential}"),
        ).andExpect(status().isNotFound).andReturn().response
        assertEnvelopeCode(unlikeRefused, "not_found")

        val senseRefused = mockMvc.perform(
            post("/api/v1/senses/$UNKNOWN_ID/comments")
                .header("Authorization", "Bearer ${account.credential}")
                .contentType("application/json")
                .content("""{"body":"hello"}"""),
        ).andExpect(status().isNotFound).andReturn().response
        assertEnvelopeCode(senseRefused, "not_found")

        val threadRefused = mockMvc.perform(
            get("/api/v1/senses/$UNKNOWN_ID/comments"),
        ).andExpect(status().isNotFound).andReturn().response
        assertEnvelopeCode(threadRefused, "not_found")

        assertEquals(0, countRows("variant_likes"), "the unknown variant stored no like")
        assertEquals(0, countRows("sense_comments"), "the unknown sense stored no comment")
    }

    @Test
    fun malformedBeforeCursorIsInvalidRequest() {
        val refused = mockMvc.perform(
            get("/api/v1/senses/$threadedSense/comments").param("before", "abc"),
        ).andExpect(status().isBadRequest).andReturn().response
        assertEnvelopeCode(refused, "invalid_request")
    }

    /**
     * GH-351: a storage failure while resolving the session — the credential
     * check runs before every route's try blocks — is the retryable 503
     * envelope: `anonymous_sessions` is renamed away so the resolve fails,
     * then restored so later tests still see the clean tables.
     */
    @Test
    fun sessionResolutionStorageFailureAnswers503() {
        val account = signInAccount("synthetic:writer-session-storage")
        acceptTerms(account.credential)

        jdbc.execute("ALTER TABLE anonymous_sessions RENAME TO anonymous_sessions_away")
        try {
            val response = mockMvc.perform(
                put("/api/v1/variants/$variantAB/like").header("Authorization", "Bearer ${account.credential}"),
            ).andExpect(status().isServiceUnavailable).andReturn().response
            val envelope = mapper.readTree(response.contentAsByteArray)
            assertEquals("storage_failure", envelope.path("code").asText())
            assertEquals(true, envelope.path("retryable").asBoolean())
            assertEquals(
                "the storage layer failed; the request can be retried",
                envelope.path("message").asText(),
            )
        } finally {
            jdbc.execute("ALTER TABLE anonymous_sessions_away RENAME TO anonymous_sessions")
        }
    }

    /**
     * A jOOQ storage failure is the retryable 503 envelope: the like table is
     * renamed away so the store's first write fails, then restored so later
     * tests still see the clean tables.
     */
    @Test
    fun aStorageFailureAnswersTheRetryableStorageFailureEnvelope() {
        val account = signInAccount("synthetic:writer-storage")
        acceptTerms(account.credential)

        jdbc.execute("ALTER TABLE variant_likes RENAME TO variant_likes_away")
        try {
            val response = mockMvc.perform(
                put("/api/v1/variants/$variantAB/like").header("Authorization", "Bearer ${account.credential}"),
            ).andExpect(status().isServiceUnavailable).andReturn().response
            val envelope = mapper.readTree(response.contentAsByteArray)
            assertEquals("storage_failure", envelope.path("code").asText())
            assertEquals(true, envelope.path("retryable").asBoolean())
            assertEquals(
                "the storage layer failed; the request can be retried",
                envelope.path("message").asText(),
            )
        } finally {
            jdbc.execute("ALTER TABLE variant_likes_away RENAME TO variant_likes")
        }
    }

    // ── #380: the account's existing counterpart likes ───────────────────────

    @Test
    fun counterpartLikeReadIsScopedToTheCaller() {
        val accountA = signInAccount("synthetic:reader-a")
        val accountB = signInAccount("synthetic:reader-b")
        acceptTerms(accountA.credential)
        acceptTerms(accountB.credential)

        // A second outgoing variant of the same sense, so one read carries
        // both variants and the two memberships are checkable against each
        // other in a single response.
        val germanAlpha = insertSense("de", "Alpha", "alpha", "the first letter, in German")
        val variantGerman = insertAssertion(threadedSense, germanAlpha)

        // A likes the seeded A->B variant; B likes the German one.
        like(accountA.credential, variantAB, liked = true)
        like(accountB.credential, variantGerman, liked = true)

        val storedBefore = storedLikes()

        val fromA = counterpartLikes(accountA.credential, threadedSense)
        val fromB = counterpartLikes(accountB.credential, threadedSense)

        // Each caller's own like reads true and the other's reads false, with
        // the same aggregate count of one on both variants.
        assertEquals(
            mapOf(
                variantAB.toString() to (true to 1L),
                variantGerman.toString() to (false to 1L),
            ),
            likeReads(fromA),
            "account A reads its own like and account B's, with the aggregate counts",
        )
        assertEquals(
            mapOf(
                variantAB.toString() to (false to 1L),
                variantGerman.toString() to (true to 1L),
            ),
            likeReads(fromB),
            "account B sees the inverse membership with the same counts",
        )

        assertEquals(storedBefore, storedLikes(), "the two GETs stored and removed nothing")
    }

    @Test
    fun counterpartLikeReadReturnsOnlyVisibleOutgoingVariants() {
        val account = signInAccount("synthetic:reader-visibility")

        // An accepted German variant: eligible, unliked, count 0 — and the
        // proof the read spans both approved target languages.
        val germanBeta = insertSense("de", "Beta", "beta", "the second letter, in German")
        val variantGerman = insertAssertion(threadedSense, germanBeta)

        // A non-accepted assertion out of the same sense: excluded.
        val rejectedTarget = insertSense("en", "Gamma", "gamma", "the third letter")
        val variantRejected = insertAssertion(threadedSense, rejectedTarget, reviewStatus = "rejected")

        // An accepted assertion whose target sense is removed: excluded with
        // the removed target.
        val removedTarget = insertSense("en", "Delta", "delta", "the fourth letter")
        val variantRemovedTarget = insertAssertion(threadedSense, removedTarget)
        jdbc.update("UPDATE senses SET removed_at = now() WHERE id = ?", removedTarget)

        val body = counterpartLikes(account.credential, threadedSense)
        val items = body.path("items")
        val ids = (0 until items.size()).map { items[it].path("variantId").asText() }

        // The two eligible outgoing variants — the seeded accepted A->B edge
        // and the accepted German edge — come back, and nothing else: not the
        // reverse B->A assertion (it is outgoing from the other sense), not
        // the rejected assertion, and not the removed target's assertion.
        assertEquals(
            listOf(variantAB.toString(), variantGerman.toString()).sorted(),
            ids,
            "only the accepted outgoing variants of a visible sense are returned",
        )
        assertTrue(ids.none { it == variantBA.toString() }, "the reverse assertion is excluded")
        assertTrue(ids.none { it == variantRejected.toString() }, "the non-accepted assertion is excluded")
        assertTrue(ids.none { it == variantRemovedTarget.toString() }, "the removed target is excluded")

        // The eligible unliked variant answers its explicit false and zero.
        assertEquals(
            mapOf(
                variantAB.toString() to (false to 0L),
                variantGerman.toString() to (false to 0L),
            ),
            likeReads(body),
            "both returned variants are unliked with count 0",
        )

        // The response is sorted by variant id for a deterministic read.
        assertEquals(ids.sorted(), ids, "the items are sorted by variant id")
    }

    @Test
    fun counterpartLikeReadAllowsAnAccountWithoutAcceptedTerms() {
        // An account that never accepted the development terms.
        val account = signInAccount("synthetic:reader-no-terms")

        // A visible sense with no eligible variants at all.
        val quietSense = insertSense("en", "Gamma", "gamma", "the third letter")

        val response = mockMvc.perform(
            get("/api/v1/senses/$quietSense/counterpart-likes")
                .header("Authorization", "Bearer ${account.credential}"),
        ).andExpect(status().isOk).andReturn().response

        assertEquals("no-store", response.getHeader("Cache-Control"), "the read is marked Cache-Control: no-store")
        val body = mapper.readTree(response.contentAsByteArray)
        assertEquals(0, body.path("items").size(), "the visible sense with no variants reads as an empty items array")
        assertEquals(0, countRows("terms_acceptances"), "the read required no terms acceptance")
    }

    @Test
    fun counterpartLikeReadRejectsUnauthenticatedCallers() {
        val path = "/api/v1/senses/$threadedSense/counterpart-likes"

        // An absent credential.
        val absent = mockMvc.perform(get(path))
            .andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(absent, "unauthorized")

        // An unknown credential.
        val unknown = mockMvc.perform(get(path).header("Authorization", "Bearer unknown-credential"))
            .andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(unknown, "unauthorized")

        // An expired credential: every session's expiry moves into the past.
        val expiring = signInAccount("synthetic:reader-expired").credential
        jdbc.execute(
            "UPDATE anonymous_sessions SET created_at = now() - interval '2 days', " +
                "expires_at = now() - interval '1 day'",
        )
        val expired = mockMvc.perform(get(path).header("Authorization", "Bearer $expiring"))
            .andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(expired, "unauthorized")

        // An anonymous session: the read is account-only.
        val anonymous = anonymousSession()
        val anonymousRefused = mockMvc.perform(get(path).header("Authorization", "Bearer $anonymous"))
            .andExpect(status().isUnauthorized).andReturn().response
        assertEnvelopeCode(anonymousRefused, "unauthorized")
    }

    @Test
    fun counterpartLikeReadDistinguishesMalformedAndHiddenSenses() {
        val account = signInAccount("synthetic:reader-hidden")

        // A malformed id is the 400 the path binding answers.
        val malformed = mockMvc.perform(
            get("/api/v1/senses/not-a-uuid/counterpart-likes")
                .header("Authorization", "Bearer ${account.credential}"),
        ).andExpect(status().isBadRequest).andReturn().response
        assertEnvelopeCode(malformed, "invalid_request")

        // An absent sense is the 404 after the account check.
        val absent = mockMvc.perform(
            get("/api/v1/senses/$UNKNOWN_ID/counterpart-likes")
                .header("Authorization", "Bearer ${account.credential}"),
        ).andExpect(status().isNotFound).andReturn().response
        assertEnvelopeCode(absent, "not_found")

        // A removed sense is hidden the same way.
        val removedSense = insertSense("en", "Gamma", "gamma", "the third letter")
        jdbc.update("UPDATE senses SET removed_at = now() WHERE id = ?", removedSense)
        val removed = mockMvc.perform(
            get("/api/v1/senses/$removedSense/counterpart-likes")
                .header("Authorization", "Bearer ${account.credential}"),
        ).andExpect(status().isNotFound).andReturn().response
        assertEnvelopeCode(removed, "not_found")
    }

    @Test
    fun counterpartLikeReadReportsStorageFailure() {
        val account = signInAccount("synthetic:reader-storage")

        // The like table is renamed away so the read's membership and count
        // subqueries fail, then restored so later tests see clean tables.
        jdbc.execute("ALTER TABLE variant_likes RENAME TO variant_likes_away")
        try {
            val response = mockMvc.perform(
                get("/api/v1/senses/$threadedSense/counterpart-likes")
                    .header("Authorization", "Bearer ${account.credential}"),
            ).andExpect(status().isServiceUnavailable).andReturn().response
            val envelope = mapper.readTree(response.contentAsByteArray)
            assertEquals("storage_failure", envelope.path("code").asText())
            assertEquals(true, envelope.path("retryable").asBoolean())
            assertEquals(
                "the storage layer failed; the request can be retried",
                envelope.path("message").asText(),
            )
        } finally {
            jdbc.execute("ALTER TABLE variant_likes_away RENAME TO variant_likes")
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

    /** One PUT or DELETE like; 200 with the `{liked, count}` document is the only answer accepted. */
    private fun like(credential: String, variantId: UUID, liked: Boolean): JsonNode {
        val builder: MockHttpServletRequestBuilder =
            if (liked) put("/api/v1/variants/$variantId/like") else delete("/api/v1/variants/$variantId/like")
        val response = mockMvc.perform(builder.header("Authorization", "Bearer $credential"))
            .andExpect(status().isOk)
            .andReturn().response
        return mapper.readTree(response.contentAsByteArray)
    }

    /** One comment POST; 201 with the stored comment is the only answer accepted. */
    private fun postComment(credential: String, senseId: UUID, body: String): JsonNode {
        val response = mockMvc.perform(
            post("/api/v1/senses/$senseId/comments")
                .header("Authorization", "Bearer $credential")
                .contentType("application/json")
                .content(mapper.writeValueAsString(mapOf("body" to body))),
        ).andExpect(status().isCreated).andReturn().response
        return mapper.readTree(response.contentAsByteArray)
    }

    /** One thread GET — no credential — and 200 with the page document. */
    private fun thread(senseId: UUID, before: Long?): JsonNode {
        val builder = get("/api/v1/senses/$senseId/comments")
        if (before != null) builder.param("before", before.toString())
        val response = mockMvc.perform(builder)
            .andExpect(status().isOk)
            .andReturn().response
        return mapper.readTree(response.contentAsByteArray)
    }

    // ── the #380 read's helpers ───────────────────────────────────────────────

    /**
     * Files one expression and its single sense directly by SQL — the test's
     * own fixture rows outside the shared seed — and answers the sense's id.
     */
    private fun insertSense(language: String, displayText: String, normalized: String, gloss: String): UUID {
        val expressionId = UUID.nameUUIDFromBytes("expression-$language-$normalized".toByteArray(Charsets.UTF_8))
        val senseId = UUID.nameUUIDFromBytes("sense-$expressionId-s1".toByteArray(Charsets.UTF_8))
        jdbc.update(
            "INSERT INTO expressions (id, language, display_text, normalized_text) VALUES (?, ?, ?, ?)",
            expressionId,
            language,
            displayText,
            normalized,
        )
        jdbc.update(
            "INSERT INTO senses (id, expression_id, sense_key, gloss) VALUES (?, ?, 's1', ?)",
            senseId,
            expressionId,
            gloss,
        )
        return senseId
    }

    /** Files one directed variant assertion between two senses and answers its id. */
    private fun insertAssertion(source: UUID, target: UUID, reviewStatus: String = "accepted"): UUID {
        val id = UUID.nameUUIDFromBytes("assertion-$source-$target".toByteArray(Charsets.UTF_8))
        jdbc.update(
            "INSERT INTO directed_assertions (id, source_sense_id, target_sense_id, kind, review_status, rank) " +
                "VALUES (?, ?, ?, 'variant', ?, 1)",
            id,
            source,
            target,
            reviewStatus,
        )
        return id
    }

    /** One GET of the counterpart-like read; 200 with the items document is
     *  the only answer accepted, and every success carries Cache-Control: no-store. */
    private fun counterpartLikes(credential: String, senseId: UUID): JsonNode {
        val response = mockMvc.perform(
            get("/api/v1/senses/$senseId/counterpart-likes")
                .header("Authorization", "Bearer $credential"),
        ).andExpect(status().isOk).andReturn().response
        assertEquals("no-store", response.getHeader("Cache-Control"), "the read is marked Cache-Control: no-store")
        return mapper.readTree(response.contentAsByteArray)
    }

    /** The items document as a map keyed by variant id, each value the
     *  (liked, count) pair the route answered for it. */
    private fun likeReads(body: JsonNode): Map<String, Pair<Boolean, Long>> =
        body.path("items").associate { item ->
            item.path("variantId").asText() to (item.path("liked").asBoolean() to item.path("count").asLong())
        }

    /** Every stored like as (principal, variant) pairs, in a stable order —
     *  the before-and-after snapshot of the like table. */
    private fun storedLikes(): List<Pair<UUID, UUID>> =
        jdbc.queryForList("SELECT principal_id, variant_id FROM variant_likes ORDER BY principal_id, variant_id")
            .map { row -> row["principal_id"] as UUID to row["variant_id"] as UUID }

    private fun countRows(table: String): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java) ?: error("no count for $table")

    private fun assertEnvelopeCode(response: MockHttpServletResponse, code: String) {
        val envelope = mapper.readTree(response.contentAsByteArray)
        assertEquals(code, envelope.path("code").asText(), "the envelope carries its code: ${envelope.path("message").asText()}")
    }
}
