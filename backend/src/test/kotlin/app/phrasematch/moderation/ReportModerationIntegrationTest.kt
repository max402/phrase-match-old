package app.phrasematch.moderation

import app.phrasematch.identity.GoogleTokenRejectedException
import app.phrasematch.identity.GoogleTokenVerifier
import app.phrasematch.identity.VerifiedGoogleIdentity
import app.phrasematch.knowledge.KnowledgeSeed
import app.phrasematch.knowledge.seedSenseId
import app.phrasematch.storage.JooqKnowledgeStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * #165's suite on real PostgreSQL and a real Tomcat: the report queue and
 * the decision transitions, the content edits and removals, and the public
 * read paths' tombstone visibility behind the #163 administrator boundary,
 * filled through [JooqKnowledgeStore.importSeed] from the synthetic fixture
 * and served over real HTTP, because the refusals are the boundary's
 * answers — [app.phrasematch.http.AdminAccessFilter] reads the container's
 * own mapping path, the way [ProposalModerationIntegrationTest] and
 * [app.phrasematch.http.AdminAuthorizationIntegrationTest] exercise the
 * administration tree.
 *
 * The fixture's stored state, all text synthetic: one English expression
 * ("Alpha") with one sense, one German expression ("Alpha") with one sense,
 * and one accepted rank-1 variant assertion from the English sense to the
 * German sense — the same navigation the published projection serves, so an
 * admin edit of the German sense's published gloss is observable on the
 * public `GET /api/v2/senses/{senseId}` route and its revision with it.
 *
 * The enrolled administrator is a real sign-in whose principal id the
 * context's `phrasematch.admin.principal-ids` names, renamed through the
 * same tables the sign-in wrote exactly as the proposal suite does; the
 * writers are ordinary signed-in accounts that accepted the development
 * terms, so their comments and reports are filed through the real community
 * routes.
 *
 * The suite runs on a frozen clock whose instant carries a nine-digit
 * fraction, so every stored instant — the tombstones' `removed_at` and the
 * audit entry's `created_at` included — is only ever the microseconds the
 * service truncates to.
 *
 * What the suite proves:
 *
 * - AC1 (`dismissalClosesTheReportAndLeavesTheReportedCommentReadable`):
 *   dismissing a pending report closes it — the report is dismissed, one
 *   audit entry names the report — and the reported comment is still
 *   readable on the public thread route;
 * - AC2 (`removalHidesTheCommentFromThePublicThreadAndRecordsOneAuditEvent`):
 *   an actioned removal is observed on the normal read route — the public
 *   thread omits the comment — one audit event records the removal, and the
 *   tombstone row survives with the clock's truncated instant (the linked
 *   history shows the item was removed);
 * - AC3 (`senseEditAdvancesThePublishedRevisionAndRecordsOneAuditEntry` and
 *   `commentEditReplacesTheBodyAndRecordsOneAuditEntry`): a permitted admin
 *   edit creates exactly one audit entry and reflects the expected published
 *   revision — the sense's edited gloss is what the public navigation
 *   projection serves at revision 2 — and a comment edit is what the public
 *   thread serves afterwards;
 * - AC4 (`repeatedDecisionYieldsTheRecordedVerdictWithoutADuplicateAuditEvent`
 *   and `repeatRemovalAnswersTheRecordedStatusWithoutADuplicateAuditEvent`):
 *   a repeat decision is the approved conflict — 409 with the recorded
 *   verdict and the single audit entry untouched — and a repeat removal
 *   answers the recorded `removed` status with no duplicate audit entry;
 * - the one transaction
 *   (`decisionTransactionRollsBackWhenTheAuditWriteFails`): with the audit
 *   table renamed away, the actioned decision's 503 leaves the report
 *   pending and the comment live, and the retried decision then commits;
 * - the approved visibility for linked reads
 *   (`removingASenseHidesItFromTheNavigationAndThreadReads`): a removed
 *   sense leaves its navigation read as NotFound, its counterpart
 *   projection, and its whole comment thread;
 * - the decision acts on the content the report was filed against
 *   (`actionedDecisionOnOtherContentIsRefusedAndWritesNothing`): a
 *   decision whose content names another row is refused with nothing
 *   written — 404, both reports pending, both comments live, no audit —
 *   and two reports of one comment record one content-removal event
 *   (`twoReportsOfOneCommentRecordOneRemovalAuditEvent`): the second
 *   report still becomes actioned with its own `actioned` audit entry
 *   naming it — actor, reason and instant kept — and a failed audit
 *   append leaves that report pending until the retry closes it once;
 * - the write paths refuse removed senses
 *   (`aRemovedSenseRefusesNewCommentsAndProposals`): a removed sense takes
 *   no new comment and no new proposal — the same 404 an unknown sense
 *   answers — so nothing is stored that the hidden content could never
 *   show;
 * - the refusals (`ordinaryAccountIsRefusedByTheBoundary`,
 *   `unknownIdsAreNotFound`, `invalidDecisionBodiesAreRefusedBeforeAnyWrite`):
 *   the boundary's 403/401, the ids no row carries are the 404s, and the
 *   malformed decision bodies are the 400s with nothing written.
 */
@SpringBootTest(
    // The enrollment list is the deployment's data, bound at startup: the
    // fixed id the moderator's sign-in is renamed to below.
    properties = ["phrasematch.admin.principal-ids=${ReportModerationIntegrationTest.MODERATOR_PRINCIPAL_ID}"],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@Testcontainers
class ReportModerationIntegrationTest {

    @Autowired private lateinit var knowledgeStore: JooqKnowledgeStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    @LocalServerPort
    private var port: Int = 0

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /** The enrolled administrator's principal id, named by the grant list. */
        const val MODERATOR_PRINCIPAL_ID = "11111111-1111-4111-8111-111111111165"

        /** The frozen clock's instant: a nine-digit fraction the store must truncate. */
        val FIXED_INSTANT: Instant = Instant.parse("2026-12-26T08:00:00.123456789Z")

        /**
         * The synthetic fixture: one English and one German expression, each
         * with one sense, and one accepted rank-1 variant assertion from the
         * English sense to the German sense — the navigation the published
         * projection serves, so an edit of the German sense's gloss is
         * observable on the public route.
         */
        val SEED_JSON: String =
            """
            {
              "meaningKnots": [
                {"key": "synthetic:knot-synonym", "label": "two names for one thing"}
              ],
              "expressions": [
                {
                  "key": "synthetic:alpha-en",
                  "language": "en",
                  "displayText": "Alpha",
                  "senses": [
                    {"key": "s1", "gloss": "the first letter", "meaningKnot": "synthetic:knot-synonym"}
                  ]
                },
                {
                  "key": "synthetic:alpha-de",
                  "language": "de",
                  "displayText": "Alpha",
                  "senses": [
                    {"key": "s1", "gloss": "der erste Buchstabe", "meaningKnot": "synthetic:knot-synonym"}
                  ]
                }
              ],
              "directedAssertions": [
                {
                  "source": {"expression": "synthetic:alpha-en", "sense": "s1"},
                  "target": {"expression": "synthetic:alpha-de", "sense": "s1"},
                  "kind": "variant",
                  "reviewStatus": "accepted",
                  "rank": 1,
                  "evidence": [
                    {"source": "synthetic-corpus", "locator": "synthetic-evidence:E1"}
                  ]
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
     * The frozen clock the services inject: every stored instant in this
     * suite — the tombstones' `removed_at` and the audit entry's
     * `created_at` included — is [FIXED_INSTANT], so the microseconds
     * truncation is checkable against the stored rows.
     */
    @TestConfiguration
    class FixedModerationClock {
        @Bean
        @Primary
        fun moderationClock(): Clock = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC)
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

    /** One HTTP answer: the status and the parsed body. */
    private data class Answer(val status: Int, val body: JsonNode, val raw: String)

    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    private val tokenCounter = AtomicInteger()

    private val mapper = ObjectMapper()

    @BeforeEach
    fun resetTablesAndReseed() {
        jdbc.execute(
            "TRUNCATE TABLE moderation_audit, reports, community_proposals, sense_comments, variant_likes, " +
                "terms_acceptances, assertion_evidence, directed_assertions, evidence, senses, " +
                "expressions, meaning_knots CASCADE",
        )
        DeterministicGoogle.tokens.clear()
        knowledgeStore.importSeed(KnowledgeSeed.parse(SEED_JSON))
    }

    // The fixture's stored identity: the sense ids are the name-derived ids
    // the import files, derived here from the parsed fixture exactly as the
    // import derives it.
    private val seed: KnowledgeSeed by lazy { KnowledgeSeed.parse(SEED_JSON) }

    /** The English sense — the source of the fixture's one assertion. */
    private val englishSense: UUID
        get() {
            val expression = seed.expressions.single { it.key == "synthetic:alpha-en" }
            return seedSenseId(expression.language, expression.normalizedText, "s1")
        }

    /** The German sense — the counterpart the published projection serves. */
    private val germanSense: UUID
        get() {
            val expression = seed.expressions.single { it.key == "synthetic:alpha-de" }
            return seedSenseId(expression.language, expression.normalizedText, "s1")
        }

    // ── AC1: a dismissal closes the report and leaves the content readable ───

    @Test
    fun dismissalClosesTheReportAndLeavesTheReportedCommentReadable() {
        val writer = signInAccount("synthetic:writer-moderation-ac1")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        // The ticket's example: a reported comment on the fixture's sense.
        val commentId = postComment(writer.credential, englishSense, "a reported comment")
        val reportId = fileReport(writer.credential, "comment", commentId.toString(), "spam")

        // The queue is the pending reports, oldest first: the moderator
        // reads the report before deciding it.
        val queue = getQueue(moderator.credential)
        assertEquals(200, queue.status, "the moderator reads the queue")
        val items = queue.body.path("items")
        assertEquals(1, items.size(), "the queue holds the one pending report")
        assertEquals(reportId, items[0].path("id").asLong())
        assertEquals("pending", items[0].path("status").asText())
        assertEquals("comment", items[0].path("targetType").asText())
        assertEquals(commentId.toString(), items[0].path("targetId").asText())

        // The dismissal: 200 with the stored report as it stands after the
        // transition — closed, with no change to the reported content.
        val decided = decide(moderator.credential, reportId, "dismiss", content = null, reason = "not objectionable")
        assertEquals(200, decided.status, "the dismissal is accepted")
        assertEquals("dismissed", decided.body.path("status").asText())
        assertEquals(reportId, decided.body.path("id").asLong())

        // AC1: the reported comment is still readable on the public thread
        // route — a dismissal changes nothing.
        val thread = request("GET", "/api/v1/senses/$englishSense/comments", null, null)
        assertEquals(200, thread.status, "the public thread read needs no credential")
        val threadItems = thread.body.path("items")
        assertEquals(1, threadItems.size(), "the reported comment is still on the thread")
        assertEquals(commentId, threadItems[0].path("id").asLong())
        assertEquals("a reported comment", threadItems[0].path("body").asText())

        // The report is dismissed, and exactly one audit entry names it.
        assertEquals(
            "dismissed",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, reportId),
        )
        assertEquals(1, countRows("moderation_audit"), "one dismissal records exactly one audit entry")
        val audit = jdbc.queryForMap("SELECT * FROM moderation_audit")
        assertEquals(
            UUID.fromString(MODERATOR_PRINCIPAL_ID),
            audit["actor_principal_id"],
            "the actor is the accepted administrator",
        )
        assertEquals("dismiss", audit["action"])
        assertEquals("report", audit["target_kind"])
        assertEquals(reportId, (audit["target_id"] as Number).toLong())
        assertNull(audit["target_uuid"], "a report is named by its bigint id, not a uuid")
        assertEquals("not objectionable", audit["reason"])
        assertEquals(
            FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS),
            auditInstant(),
            "the audit timestamp is the clock's, truncated to microseconds",
        )

        // The decided report has left the queue.
        assertEquals(0, getQueue(moderator.credential).body.path("items").size())
    }

    // ── AC2: the removal is observed on the normal read route ────────────────

    @Test
    fun removalHidesTheCommentFromThePublicThreadAndRecordsOneAuditEvent() {
        val writer = signInAccount("synthetic:writer-moderation-ac2")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        // The ticket's example's fixture: the reported comment beside one
        // that stays, so the thread read proves the omission is the removal.
        val keptId = postComment(writer.credential, englishSense, "a comment that stays")
        val removedId = postComment(writer.credential, englishSense, "the reported comment")
        val reportId = fileReport(writer.credential, "comment", removedId.toString(), "spam")

        // The actioned decision: the content decision, the report transition
        // and the audit append are one transaction.
        val decided = decide(
            moderator.credential,
            reportId,
            "actioned",
            content = """{"targetType":"comment","targetId":"$removedId","action":"remove"}""",
            reason = "spam",
        )
        assertEquals(200, decided.status, "the actioned decision is accepted: ${decided.raw}")
        assertEquals("actioned", decided.body.path("status").asText())

        // AC2: the normal read route — the public thread — omits the removed
        // comment and keeps the other.
        val thread = request("GET", "/api/v1/senses/$englishSense/comments", null, null)
        assertEquals(200, thread.status)
        val threadItems = thread.body.path("items")
        assertEquals(1, threadItems.size(), "the public thread omits the removed comment")
        assertEquals(keptId, threadItems[0].path("id").asLong())

        // The removal is a tombstone, not a deletion: the row survives with
        // the clock's truncated instant — the linked history shows the item
        // was removed.
        val removedAt = jdbc.queryForObject(
            "SELECT removed_at FROM sense_comments WHERE id = ?", OffsetDateTime::class.java, removedId,
        )
        assertNotNull(removedAt, "the removed comment's row survives as a tombstone")
        assertEquals(FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS), removedAt!!.toInstant())

        // The report is actioned, and exactly one audit event records the
        // removal — the ticket's example outcome.
        assertEquals(
            "actioned",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, reportId),
        )
        assertEquals(1, countRows("moderation_audit"), "one removal records exactly one audit event")
        val audit = jdbc.queryForMap("SELECT * FROM moderation_audit")
        assertEquals(UUID.fromString(MODERATOR_PRINCIPAL_ID), audit["actor_principal_id"])
        assertEquals("remove", audit["action"])
        assertEquals("comment", audit["target_kind"])
        assertEquals(removedId, (audit["target_id"] as Number).toLong())
        assertEquals("spam", audit["reason"])
        assertEquals(FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS), auditInstant())
    }

    // ── AC3: the admin edit is audited and moves the published revision ──────

    @Test
    fun senseEditAdvancesThePublishedRevisionAndRecordsOneAuditEntry() {
        val moderator = signInModerator()

        // The published projection serves the German sense at revision 1
        // with its seeded gloss before the edit.
        val before = navigation(moderator.credential, englishSense)
        assertEquals(200, before.status)
        val counterparts = before.body.path("counterparts")
        assertEquals(1, counterparts.size(), "the fixture's assertion projects one counterpart")
        assertEquals(germanSense.toString(), counterparts[0].path("targetSenseId").asText())
        assertEquals("der erste Buchstabe", counterparts[0].path("gloss").asText())

        // The permitted admin edit of the sense's published gloss.
        val edited = moderate(
            moderator.credential,
            """{"targetType":"sense","targetId":"$germanSense","action":"edit","text":"the opening letter"}""",
        )
        assertEquals(200, edited.status, "the edit is accepted: ${edited.raw}")
        assertEquals("edited", edited.body.path("status").asText())
        assertEquals("the opening letter", edited.body.path("text").asText())
        assertEquals(2L, edited.body.path("revision").asLong(), "the edit advanced the published revision")

        // AC3: the expected published revision is what the public read
        // route serves — the navigation projection carries the edited gloss.
        val after = navigation(moderator.credential, englishSense)
        assertEquals(200, after.status)
        val served = after.body.path("counterparts")
        assertEquals(1, served.size())
        assertEquals("the opening letter", served[0].path("gloss").asText())
        assertEquals(2L, senseRevision(germanSense), "the sense holds the published revision the edit advanced")

        // Exactly one audit entry records the edit, and the sense is named
        // by the uuid a bigint cannot carry.
        assertEquals(1, countRows("moderation_audit"), "one edit records exactly one audit entry")
        val audit = jdbc.queryForMap("SELECT * FROM moderation_audit")
        assertEquals(UUID.fromString(MODERATOR_PRINCIPAL_ID), audit["actor_principal_id"])
        assertEquals("edit", audit["action"])
        assertEquals("sense", audit["target_kind"])
        assertEquals(germanSense, audit["target_uuid"])
        assertNull(audit["target_id"], "a sense is named by its uuid, not a bigint")
        assertNull(audit["reason"], "the moderation route carries no reason field")
        assertEquals(FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS), auditInstant())
    }

    @Test
    fun commentEditReplacesTheBodyAndRecordsOneAuditEntry() {
        val writer = signInAccount("synthetic:writer-moderation-edit")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        val commentId = postComment(writer.credential, englishSense, "the original body")
        val edited = moderate(
            moderator.credential,
            """{"targetType":"comment","targetId":"$commentId","action":"edit","text":"the corrected body"}""",
        )
        assertEquals(200, edited.status, "the edit is accepted: ${edited.raw}")
        assertEquals("edited", edited.body.path("status").asText())
        assertEquals("the corrected body", edited.body.path("text").asText())

        // The public thread serves the edited body.
        val thread = request("GET", "/api/v1/senses/$englishSense/comments", null, null)
        assertEquals(200, thread.status)
        assertEquals("the corrected body", thread.body.path("items")[0].path("body").asText())

        assertEquals(1, countRows("moderation_audit"))
        val audit = jdbc.queryForMap("SELECT * FROM moderation_audit")
        assertEquals("edit", audit["action"])
        assertEquals("comment", audit["target_kind"])
        assertEquals(commentId, (audit["target_id"] as Number).toLong())
        assertEquals(FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS), auditInstant())
    }

    // ── AC4: the repeat is the approved status, with no duplicate audit ──────

    @Test
    fun repeatedDecisionYieldsTheRecordedVerdictWithoutADuplicateAuditEvent() {
        val writer = signInAccount("synthetic:writer-moderation-ac4")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        val commentId = postComment(writer.credential, englishSense, "a reported comment")
        val reportId = fileReport(writer.credential, "comment", commentId.toString(), "abuse")

        // The first decision lands.
        val first = decide(moderator.credential, reportId, "dismiss", content = null, reason = "first")
        assertEquals(200, first.status)

        // The repeated decisions are the approved conflict: 409, with the
        // recorded verdict and the single audit entry untouched.
        val repeatedDismiss = decide(moderator.credential, reportId, "dismiss", content = null, reason = "again")
        assertEquals(409, repeatedDismiss.status)
        assertEquals("report_already_decided", repeatedDismiss.body.path("code").asText())
        val repeatedActioned = decide(
            moderator.credential,
            reportId,
            "actioned",
            content = """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
            reason = null,
        )
        assertEquals(409, repeatedActioned.status)
        assertEquals("report_already_decided", repeatedActioned.body.path("code").asText())

        assertEquals(
            "dismissed",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, reportId),
            "the repeated decisions left the recorded verdict",
        )
        assertEquals(1, countRows("moderation_audit"), "the repeated decisions recorded nothing beside the first entry")
        // The repeated actioned decision applied nothing: the comment lives.
        val thread = request("GET", "/api/v1/senses/$englishSense/comments", null, null)
        assertEquals(1, thread.body.path("items").size())
        assertNull(
            jdbc.queryForObject("SELECT removed_at FROM sense_comments WHERE id = ?", OffsetDateTime::class.java, commentId),
            "the repeated action left the comment live",
        )
    }

    @Test
    fun repeatRemovalAnswersTheRecordedStatusWithoutADuplicateAuditEvent() {
        val writer = signInAccount("synthetic:writer-moderation-ac4-repeat")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        val commentId = postComment(writer.credential, englishSense, "a comment to remove")
        val first = moderate(
            moderator.credential,
            """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
        )
        assertEquals(200, first.status)
        assertEquals("removed", first.body.path("status").asText())

        // The repeat removal answers the recorded status — 200 with the
        // same answer — and appends no duplicate audit entry.
        val repeat = moderate(
            moderator.credential,
            """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
        )
        assertEquals(200, repeat.status, "the repeat removal answers the recorded status")
        assertEquals("removed", repeat.body.path("status").asText())
        assertEquals(1, countRows("moderation_audit"), "the repeat removal recorded nothing beside the first entry")

        // The tombstone keeps its first instant: the repeat wrote nothing.
        val removedAt = jdbc.queryForObject(
            "SELECT removed_at FROM sense_comments WHERE id = ?", OffsetDateTime::class.java, commentId,
        )
        assertEquals(FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS), removedAt!!.toInstant())
    }

    // ── the decision acts on the content the report was filed against ───────

    @Test
    fun actionedDecisionOnOtherContentIsRefusedAndWritesNothing() {
        val writer = signInAccount("synthetic:writer-moderation-target")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        // The queue's two pending comment reports, oldest first.
        val firstId = postComment(writer.credential, englishSense, "the first reported comment")
        val secondId = postComment(writer.credential, englishSense, "the second reported comment")
        val firstReport = fileReport(writer.credential, "comment", firstId.toString(), "spam")
        val secondReport = fileReport(writer.credential, "comment", secondId.toString(), "abuse")

        val queue = getQueue(moderator.credential)
        assertEquals(200, queue.status)
        assertEquals(firstReport, queue.body.path("items")[0].path("id").asLong())
        assertEquals(secondReport, queue.body.path("items")[1].path("id").asLong())

        // Deciding the first report but naming the second's comment: the
        // content is not the content the report was filed against, so the
        // decision is refused — 404 — before any write.
        val mismatched = decide(
            moderator.credential,
            firstReport,
            "actioned",
            content = """{"targetType":"comment","targetId":"$secondId","action":"remove"}""",
            reason = "spam",
        )
        assertEquals(404, mismatched.status, "the mismatched content target is refused: ${mismatched.raw}")
        assertEquals("not_found", mismatched.body.path("code").asText())

        // Nothing was written: both reports are still pending, both comments
        // are live on the public thread, and the refusal recorded nothing.
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, firstReport),
            "the mismatched decision left the first report pending",
        )
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, secondReport),
        )
        val thread = request("GET", "/api/v1/senses/$englishSense/comments", null, null)
        assertEquals(200, thread.status)
        assertEquals(2, thread.body.path("items").size(), "both comments are still live")
        assertEquals(0, countRows("moderation_audit"), "the refusal recorded no audit entry")

        // The first report's own content decides cleanly: the refusal left
        // no half-state behind.
        val decided = decide(
            moderator.credential,
            firstReport,
            "actioned",
            content = """{"targetType":"comment","targetId":"$firstId","action":"remove"}""",
            reason = "spam",
        )
        assertEquals(200, decided.status, "the decision on the reported content is accepted: ${decided.raw}")
        assertEquals("actioned", decided.body.path("status").asText())
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, secondReport),
            "the second report still waits for its own decision",
        )
        assertEquals(1, countRows("moderation_audit"))
        val audit = jdbc.queryForMap("SELECT * FROM moderation_audit")
        assertEquals("remove", audit["action"])
        assertEquals(firstId, (audit["target_id"] as Number).toLong())
    }

    @Test
    fun twoReportsOfOneCommentRecordOneRemovalAuditEvent() {
        // Two accounts report the same comment: both reports are pending,
        // and actioning each with "remove" is one removal, not two.
        val first = signInAccount("synthetic:writer-moderation-two-reports-a")
        acceptTerms(first.credential)
        val second = signInAccount("synthetic:writer-moderation-two-reports-b")
        acceptTerms(second.credential)
        val moderator = signInModerator()

        val commentId = postComment(first.credential, englishSense, "the doubly reported comment")
        val firstReport = fileReport(first.credential, "comment", commentId.toString(), "spam")
        val secondReport = fileReport(second.credential, "comment", commentId.toString(), "abuse")

        val firstDecision = decide(
            moderator.credential,
            firstReport,
            "actioned",
            content = """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
            reason = "spam",
        )
        assertEquals(200, firstDecision.status, "the first removal is accepted: ${firstDecision.raw}")

        // A failed audit append on the second decision: its own `actioned`
        // entry is inside the same transaction as the report transition, so
        // the 503 leaves the second report pending and the content audit
        // untouched — the retry then closes the report once.
        jdbc.execute("ALTER TABLE moderation_audit RENAME TO moderation_audit_away")
        try {
            val failed = decide(
                moderator.credential,
                secondReport,
                "actioned",
                content = """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
                reason = "abuse",
            )
            assertEquals(503, failed.status, "the failed audit write is the retryable storage failure")
            assertEquals("storage_failure", failed.body.path("code").asText())
        } finally {
            jdbc.execute("ALTER TABLE moderation_audit_away RENAME TO moderation_audit")
        }
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, secondReport),
            "the failed audit append left the second report pending",
        )
        assertEquals(1, countRows("moderation_audit"), "the failed decision recorded nothing beside the removal")

        // The retry: the second report's removal finds the row already
        // tombstoned, so the content UPDATE changes no row and appends no
        // second content-removal event — but the decision records its own
        // `actioned` audit entry naming the report.
        val secondDecision = decide(
            moderator.credential,
            secondReport,
            "actioned",
            content = """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
            reason = "abuse",
        )
        assertEquals(200, secondDecision.status, "the second report is still actioned: ${secondDecision.raw}")
        assertEquals("actioned", secondDecision.body.path("status").asText())

        assertEquals(
            "actioned",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, secondReport),
        )
        val audits = jdbc.queryForList("SELECT * FROM moderation_audit ORDER BY id")
        assertEquals(
            2,
            audits.size,
            "exactly one content-removal event for the comment and one actioned entry for the second report",
        )
        val removal = audits[0]
        assertEquals("remove", removal["action"])
        assertEquals("comment", removal["target_kind"])
        assertEquals(commentId, (removal["target_id"] as Number).toLong())
        assertEquals("spam", removal["reason"])
        val actioned = audits[1]
        assertEquals("actioned", actioned["action"])
        assertEquals("report", actioned["target_kind"])
        assertEquals(secondReport, (actioned["target_id"] as Number).toLong())
        assertNull(actioned["target_uuid"], "a report is named by its bigint id, not a uuid")
        assertEquals(
            UUID.fromString(MODERATOR_PRINCIPAL_ID),
            actioned["actor_principal_id"],
            "the actioned entry keeps the second decision's moderator",
        )
        assertEquals("abuse", actioned["reason"], "the actioned entry keeps the decision's reason")
        assertEquals(
            FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS),
            jdbc.queryForObject(
                "SELECT created_at FROM moderation_audit WHERE action = 'actioned'",
                OffsetDateTime::class.java,
            )!!.toInstant(),
            "the actioned entry keeps the decision's timestamp",
        )

        val thread = request("GET", "/api/v1/senses/$englishSense/comments", null, null)
        assertEquals(0, thread.body.path("items").size(), "the comment is hidden from the public thread")
    }

    // ── the one transaction: action, transition and audit land together ──────

    @Test
    fun decisionTransactionRollsBackWhenTheAuditWriteFails() {
        val writer = signInAccount("synthetic:writer-moderation-rollback")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        val commentId = postComment(writer.credential, englishSense, "a reported comment")
        val reportId = fileReport(writer.credential, "comment", commentId.toString(), "spam")

        // The audit insert fails: the table is renamed away, so the
        // decision's audit write — inside the one transaction — cannot run.
        jdbc.execute("ALTER TABLE moderation_audit RENAME TO moderation_audit_away")
        try {
            val failed = decide(
                moderator.credential,
                reportId,
                "actioned",
                content = """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
                reason = "spam",
            )
            assertEquals(503, failed.status, "the failed audit write is the retryable storage failure")
            assertEquals("storage_failure", failed.body.path("code").asText())
            assertEquals(true, failed.body.path("retryable").asBoolean())
        } finally {
            jdbc.execute("ALTER TABLE moderation_audit_away RENAME TO moderation_audit")
        }

        // The rollback: the report is still pending and the comment is
        // still live — the decision wrote nothing.
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, reportId),
            "the failed decision left the report pending",
        )
        assertNull(
            jdbc.queryForObject("SELECT removed_at FROM sense_comments WHERE id = ?", OffsetDateTime::class.java, commentId),
            "the failed decision left the comment live",
        )
        assertEquals(0, countRows("moderation_audit"), "the rolled-back decision recorded no audit entry")

        // The retry commits: the rollback left no half-state, so the same
        // decision now lands whole.
        val retried = decide(
            moderator.credential,
            reportId,
            "actioned",
            content = """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
            reason = "spam",
        )
        assertEquals(200, retried.status)
        assertEquals(
            "actioned",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, reportId),
        )
        assertEquals(1, countRows("moderation_audit"))
        val thread = request("GET", "/api/v1/senses/$englishSense/comments", null, null)
        assertEquals(0, thread.body.path("items").size(), "the retried removal hides the comment")
    }

    // ── the approved visibility for linked reads ─────────────────────────────

    @Test
    fun removingASenseHidesItFromTheNavigationAndThreadReads() {
        val writer = signInAccount("synthetic:writer-moderation-sense-remove")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        // A comment on the German sense's own thread, so the linked thread
        // read has content to hide with the sense.
        postComment(writer.credential, germanSense, "a comment on the German thread")

        // The removal through the standalone moderation route.
        val removed = moderate(
            moderator.credential,
            """{"targetType":"sense","targetId":"$germanSense","action":"remove"}""",
        )
        assertEquals(200, removed.status)
        assertEquals("removed", removed.body.path("status").asText())

        // Public reads hide removed content: the counterpart projection
        // drops the removed sense, its own navigation read answers the same
        // NotFound an unknown id answers, and its whole thread leaves with
        // it. The audit entry is what shows the item was removed.
        val navigation = navigation(moderator.credential, englishSense)
        assertEquals(200, navigation.status)
        assertEquals(0, navigation.body.path("counterparts").size(), "the removed sense leaves the projection")
        val ownNavigation = request("GET", "/api/v2/senses/$germanSense?targetLanguage=en", null, null)
        assertEquals(404, ownNavigation.status)
        assertEquals("not_found", ownNavigation.body.path("code").asText())
        val thread = request("GET", "/api/v1/senses/$germanSense/comments", null, null)
        assertEquals(404, thread.status, "the removed sense's thread is hidden with it")

        val audit = jdbc.queryForMap("SELECT * FROM moderation_audit")
        assertEquals("remove", audit["action"])
        assertEquals("sense", audit["target_kind"])
        assertEquals(germanSense, audit["target_uuid"])
    }

    @Test
    fun aRemovedSenseRefusesNewCommentsAndProposals() {
        val writer = signInAccount("synthetic:writer-moderation-removed-writes")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        val removed = moderate(
            moderator.credential,
            """{"targetType":"sense","targetId":"$germanSense","action":"remove"}""",
        )
        assertEquals(200, removed.status)
        assertEquals("removed", removed.body.path("status").asText())

        // A comment on the removed sense answers the 404 an unknown sense
        // answers: the thread read hides the sense's thread with it, so a
        // comment stored here would be stored and never visible.
        val comment = request(
            "POST", "/api/v1/senses/$germanSense/comments", writer.credential,
            """{"body":"a comment after the removal"}""",
        )
        assertEquals(404, comment.status, "the removed sense takes no new comment: ${comment.raw}")
        assertEquals("not_found", comment.body.path("code").asText())

        // Nor does the proposal queue take changes to hidden content.
        val proposal = request(
            "POST", "/api/v1/proposals", writer.credential,
            """{"senseId":"$germanSense","baseRevision":1,"label":"a proposal after the removal"}""",
        )
        assertEquals(404, proposal.status, "the removed sense takes no new proposal: ${proposal.raw}")
        assertEquals("not_found", proposal.body.path("code").asText())

        // Nothing was stored by either refusal.
        assertEquals(0, countRows("sense_comments"))
        assertEquals(0, countRows("community_proposals"))
    }

    // ── the refusals ─────────────────────────────────────────────────────────

    @Test
    fun ordinaryAccountIsRefusedByTheBoundary() {
        val writer = signInAccount("synthetic:writer-moderation-boundary")
        acceptTerms(writer.credential)
        val commentId = postComment(writer.credential, englishSense, "a reported comment")
        val reportId = fileReport(writer.credential, "comment", commentId.toString(), "spam")

        // The ordinary account holds no grant: the boundary's 403 ahead of
        // every handler here, on the queue, the decision, and the moderation
        // route alike — and a credential-less caller the boundary's 401.
        val queueRefused = getQueue(writer.credential)
        assertEquals(403, queueRefused.status)
        assertEquals("admin_required", queueRefused.body.path("code").asText())
        val decisionRefused = decide(writer.credential, reportId, "dismiss", content = null, reason = null)
        assertEquals(403, decisionRefused.status)
        val moderationRefused = moderate(
            writer.credential,
            """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
        )
        assertEquals(403, moderationRefused.status)
        val headerless = getQueue(null)
        assertEquals(401, headerless.status)
        assertEquals("unauthorized", headerless.body.path("code").asText())

        // Nothing changed: the report is pending and no audit entry exists.
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, reportId),
        )
        assertEquals(0, countRows("moderation_audit"))
    }

    @Test
    fun unknownIdsAreNotFound() {
        val writer = signInAccount("synthetic:writer-moderation-404")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        val commentId = postComment(writer.credential, englishSense, "a reported comment")
        val reportId = fileReport(writer.credential, "comment", commentId.toString(), "spam")

        // A report id no row carries is the decision route's 404, and the
        // report stays pending.
        val missingReport = decide(moderator.credential, 999_999L, "dismiss", content = null, reason = null)
        assertEquals(404, missingReport.status)
        assertEquals("not_found", missingReport.body.path("code").asText())
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, reportId),
        )

        // An actioned decision whose content names a target no row carries
        // is a 404 with nothing written either — well-formed for the target
        // kind, but not stored.
        val missingTarget = decide(
            moderator.credential,
            reportId,
            "actioned",
            content = """{"targetType":"comment","targetId":"987654","action":"remove"}""",
            reason = null,
        )
        assertEquals(404, missingTarget.status)
        assertEquals("not_found", missingTarget.body.path("code").asText())
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, reportId),
            "the unknown content target left the report pending",
        )

        // And so is a moderation on an id no row carries, for either kind.
        val missingComment = moderate(
            moderator.credential,
            """{"targetType":"comment","targetId":"987654","action":"remove"}""",
        )
        assertEquals(404, missingComment.status)
        val missingSense = moderate(
            moderator.credential,
            """{"targetType":"sense","targetId":"22222222-2222-4222-8222-222222222265","action":"remove"}""",
        )
        assertEquals(404, missingSense.status)
        assertEquals(0, countRows("moderation_audit"), "the unknown ids recorded nothing")
    }

    @Test
    fun invalidDecisionBodiesAreRefusedBeforeAnyWrite() {
        val writer = signInAccount("synthetic:writer-moderation-400")
        acceptTerms(writer.credential)
        val moderator = signInModerator()

        val commentId = postComment(writer.credential, englishSense, "a reported comment")
        val reportId = fileReport(writer.credential, "comment", commentId.toString(), "spam")

        // The unknown decision value, the actioned decision without its
        // content, the dismissal carrying one, the unknown action and
        // target kind, the blank edit text, and the unknown property are
        // all 400 invalid_request.
        val unknownDecision = request(
            "POST", "/api/v1/admin/reports/$reportId/decision", moderator.credential,
            """{"decision":"delete"}""",
        )
        assertEquals(400, unknownDecision.status)
        assertEquals("invalid_request", unknownDecision.body.path("code").asText())

        val actionedWithoutContent = decide(moderator.credential, reportId, "actioned", content = null, reason = null)
        assertEquals(400, actionedWithoutContent.status)

        val dismissalWithContent = decide(
            moderator.credential, reportId, "dismiss",
            content = """{"targetType":"comment","targetId":"$commentId","action":"remove"}""",
            reason = null,
        )
        assertEquals(400, dismissalWithContent.status)

        val unknownAction = decide(
            moderator.credential, reportId, "actioned",
            content = """{"targetType":"comment","targetId":"$commentId","action":"delete"}""",
            reason = null,
        )
        assertEquals(400, unknownAction.status)

        val blankEditText = decide(
            moderator.credential, reportId, "actioned",
            content = """{"targetType":"comment","targetId":"$commentId","action":"edit","text":"   "}""",
            reason = null,
        )
        assertEquals(400, blankEditText.status, "a blank edit text is outside the bound after trimming")

        val unknownProperty = request(
            "POST", "/api/v1/admin/reports/$reportId/decision", moderator.credential,
            """{"decision":"dismiss","extra":true}""",
        )
        assertEquals(400, unknownProperty.status)

        val unknownTargetType = moderate(
            moderator.credential,
            """{"targetType":"card","targetId":"1","action":"remove"}""",
        )
        assertEquals(400, unknownTargetType.status)

        // Nothing was written by any of them: the report is pending, the
        // comment is live, and no audit entry exists.
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM reports WHERE id = ?", String::class.java, reportId),
        )
        assertNull(
            jdbc.queryForObject("SELECT removed_at FROM sense_comments WHERE id = ?", OffsetDateTime::class.java, commentId),
        )
        assertEquals(0, countRows("moderation_audit"))
    }

    // ── the suite's helpers ──────────────────────────────────────────────────

    /** One request against the running server: a null credential is headerless. */
    private fun request(method: String, path: String, credential: String?, body: String?): Answer {
        val builder = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
            .timeout(Duration.ofSeconds(30))
        if (body != null) {
            builder.header("Content-Type", "application/json")
            builder.method(method, HttpRequest.BodyPublishers.ofString(body))
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody())
        }
        if (credential != null) builder.header("Authorization", "Bearer $credential")
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return Answer(
            response.statusCode(),
            runCatching { mapper.readTree(response.body()) }.getOrElse { mapper.createObjectNode() },
            response.body(),
        )
    }

    /** One anonymous session credential — a principal `google_accounts` does not carry. */
    private fun anonymousSession(): String {
        val answer = request("POST", "/api/v1/sessions/anonymous", null, null)
        assertEquals(201, answer.status)
        return answer.body.path("credential").asText()
    }

    /**
     * One real sign-in: an anonymous session asks for a nonce, the test
     * registers an ID token the deterministic verifier resolves to [subject]
     * carrying that nonce, and the exchange answers the account session.
     */
    private fun signInAccount(subject: String): AccountSession {
        val installation = anonymousSession()

        val nonceAnswer = request("POST", "/api/v1/sessions/google/nonce", installation, null)
        assertEquals(201, nonceAnswer.status)
        val nonce = nonceAnswer.body.path("nonce").asText()

        val token = "test-id-token-${tokenCounter.incrementAndGet()}-$subject"
        DeterministicGoogle.tokens[token] = VerifiedGoogleIdentity(subject, null, null, nonce)

        val exchanged = request(
            "POST", "/api/v1/sessions/google", installation, """{"idToken":"$token"}""",
        )
        assertEquals(201, exchanged.status)
        return AccountSession(
            exchanged.body.path("credential").asText(),
            UUID.fromString(exchanged.body.path("principalId").asText()),
        )
    }

    /**
     * The enrolled administrator: a real sign-in whose principal the grant
     * list names, renamed through the two tables the sign-in wrote exactly
     * as the proposal suite does.
     */
    private fun signInModerator(): AccountSession {
        val account = signInAccount("synthetic:moderator")
        val enrolled = UUID.fromString(MODERATOR_PRINCIPAL_ID)
        jdbc.update(
            "UPDATE anonymous_sessions SET principal_id = ? WHERE principal_id = ?",
            enrolled, account.principalId,
        )
        jdbc.update(
            "UPDATE google_accounts SET principal_id = ? WHERE principal_id = ?",
            enrolled, account.principalId,
        )
        return account.copy(principalId = enrolled)
    }

    /** Accepts the development terms; 204 is the only answer this helper accepts. */
    private fun acceptTerms(credential: String) {
        val answer = request("POST", "/api/v1/terms/acceptance", credential, """{"termsId":"dev-1"}""")
        assertEquals(204, answer.status)
    }

    /** Files one comment through the writer's route and answers its cursor id. */
    private fun postComment(credential: String, senseId: UUID, body: String): Long {
        val answer = request(
            "POST", "/api/v1/senses/$senseId/comments", credential,
            mapper.writeValueAsString(mapOf("body" to body)),
        )
        assertEquals(201, answer.status, "the comment is stored: ${answer.raw}")
        return answer.body.path("id").asLong()
    }

    /** Files one report through the reporting route and answers its id. */
    private fun fileReport(credential: String, targetType: String, targetId: String, reason: String): Long {
        val answer = request(
            "POST", "/api/v1/reports", credential,
            """{"targetType":"$targetType","targetId":"$targetId","reason":"$reason"}""",
        )
        assertEquals(201, answer.status, "the report is stored: ${answer.raw}")
        return answer.body.path("reportId").asLong()
    }

    /** One queue GET against the administration route, with a null credential left headerless. */
    private fun getQueue(credential: String?): Answer = request("GET", "/api/v1/admin/reports", credential, null)

    /** One decision POST against the administration route, with a null content or reason omitted. */
    private fun decide(
        credential: String?,
        reportId: Long,
        decision: String,
        content: String?,
        reason: String?,
    ): Answer {
        val payload = mutableMapOf<String, Any>("decision" to decision)
        if (content != null) payload["content"] = mapper.readTree(content)
        if (reason != null) payload["reason"] = reason
        return request(
            "POST", "/api/v1/admin/reports/$reportId/decision", credential, mapper.writeValueAsString(payload),
        )
    }

    /** One moderation POST against the administration route. */
    private fun moderate(credential: String?, body: String): Answer =
        request("POST", "/api/v1/admin/moderation", credential, body)

    /** One navigation GET of a sense's published projection. */
    private fun navigation(credential: String?, senseId: UUID): Answer =
        request("GET", "/api/v2/senses/$senseId?targetLanguage=de", credential, null)

    /** The single audit entry's stored instant, read with the typed query. */
    private fun auditInstant(): Instant =
        jdbc.queryForObject("SELECT created_at FROM moderation_audit", OffsetDateTime::class.java)!!.toInstant()

    /** One sense's stored revision. */
    private fun senseRevision(senseId: UUID): Long =
        jdbc.queryForObject("SELECT revision FROM senses WHERE id = ?", Long::class.java, senseId)!!

    private fun countRows(table: String): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java) ?: error("no count for $table")
}