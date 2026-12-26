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
import org.junit.jupiter.api.Assertions.assertTrue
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
 * #164's suite on real PostgreSQL and a real Tomcat: the proposal queue and
 * the decision transitions behind the #163 administrator boundary, filled
 * through [JooqKnowledgeStore.importSeed] from the synthetic fixture and
 * served over real HTTP, because the refusals below are the boundary's
 * answers — [app.phrasematch.http.AdminAccessFilter] reads the container's
 * own mapping path, which is exactly what a real server provides and what
 * [AdminAuthorizationIntegrationTest] and [app.phrasematch.http.ApiVersionRoutesIntegrationTest]
 * already exercise the administration tree with.
 *
 * The fixture's stored state, all text synthetic: one English expression
 * ("Alpha"), one sense carrying it, and no directed assertions — the same
 * fixture [app.phrasematch.community.ProposalIntegrationTest] uses, because
 * a proposal targets one sense and nothing else the knowledge graph holds
 * is needed.
 *
 * The enrolled administrator is a real sign-in whose principal id the
 * context's `phrasematch.admin.principal-ids` names: the enrollment list is
 * deployment data bound at startup, so the account's principal is renamed to
 * the fixed enrolled id through the same tables the sign-in wrote, and the
 * boundary then answers exactly what it answers in production — 403
 * `admin_required` for the ordinary account, and the accepted
 * `AdminPrincipal` for the enrolled one.
 *
 * The suite runs on a frozen clock whose instant carries a nine-digit
 * fraction, so every stored instant — the audit entry's `created_at`
 * included — is only ever the microseconds the service truncates to.
 *
 * What the suite proves:
 *
 * - AC1 (`approvalPublishesOneRevisionChangeAndOneAuditEntry`): an
 *   approval at the current revision commits one projection revision change
 *   — the sense's gloss becomes the proposed label and its revision
 *   advances by exactly one — the proposal is approved, and exactly one
 *   audit entry records the actor, action, target, reason and timestamp;
 *   the queue served the pending proposal to the moderator first;
 * - AC2 (`ordinaryAccountIsRefusedAndUpdatesNothing`): the ordinary
 *   account's decision is the boundary's 403 — zero audit entries and zero
 *   rows updated — and so is its queue read, with no credential answering
 *   the boundary's 401;
 * - AC3 (`auditFailureRollsBackPublicationAndStatus`): with the audit
 *   table renamed away, the approval's audit insert fails and the 503
 *   answer leaves the published revision, the gloss and the proposal
 *   status exactly as before — and the retried approval then commits;
 * - AC4 (`staleBaseApprovalConflictsAndStaysUnpublished` and
 *   `repeatedDecisionConflictsAndKeepsTheRecordedVerdict`): a stale base
 *   is a 409 that leaves the proposal pending and the projection
 *   untouched, and a decision on an already-decided proposal is a 409 that
 *   leaves the recorded verdict, the revision and the single audit entry
 *   untouched — the approved transitions;
 * - the rejection verdict (`rejectionRecordsTheDecisionAndPublishesNothing`):
 *   a rejection is 200, publishes nothing, and records its own audit entry;
 * - the tombstoned sense (GH-165,
 *   `approvalAgainstATombstonedSenseConflictsAndRejectionStillSucceeds`):
 *   an approval against a proposal whose sense was removed is the 409
 *   `sense_removed` with the proposal still pending and the projection
 *   untouched, while the rejection of the same proposal still succeeds;
 * - the queue order (`queueIsPendingOldestFirstAndDecidedRowsLeave`): the
 *   queue is the pending rows oldest first, and a decided row leaves it;
 * - an id no proposal carries is the route's 404
 *   (`unknownProposalIdIsNotFound`).
 */
@SpringBootTest(
    // The enrollment list is the deployment's data, bound at startup: the
    // fixed id the moderator's sign-in is renamed to below.
    properties = ["phrasematch.admin.principal-ids=${ProposalModerationIntegrationTest.MODERATOR_PRINCIPAL_ID}"],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@Testcontainers
class ProposalModerationIntegrationTest {

    @Autowired private lateinit var knowledgeStore: JooqKnowledgeStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    @LocalServerPort
    private var port: Int = 0

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /** The enrolled administrator's principal id, named by the grant list. */
        const val MODERATOR_PRINCIPAL_ID = "11111111-1111-4111-8111-111111111164"

        /** The frozen clock's instant: a nine-digit fraction the store must truncate. */
        val FIXED_INSTANT: Instant = Instant.parse("2026-12-25T10:00:00.123456789Z")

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
     * suite — the audit entry's `created_at` included — is [FIXED_INSTANT],
     * so the microseconds truncation is checkable against the stored row.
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
            "TRUNCATE TABLE moderation_audit, community_proposals, sense_comments, variant_likes, " +
                "terms_acceptances, assertion_evidence, directed_assertions, evidence, senses, " +
                "expressions, meaning_knots CASCADE",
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

    // ── AC1: an approval publishes one revision change and one audit entry ───

    @Test
    fun approvalPublishesOneRevisionChangeAndOneAuditEntry() {
        val proposer = signInAccount("synthetic:writer-moderation-ac1")
        acceptTerms(proposer.credential)
        val moderator = signInModerator()

        // The ticket's example works against a sense at revision 2.
        jdbc.update("UPDATE senses SET revision = 2 WHERE id = ?", proposedSense)
        val glossBefore = senseGloss()

        // The writer's pending proposal at the current revision.
        val proposalId = submitProposal(proposer.credential, baseRevision = 2, label = "the opening character")

        // The approved queue serves it to the moderator, pending and oldest first.
        val queue = getQueue(moderator.credential)
        assertEquals(200, queue.status, "the moderator reads the queue")
        val items = queue.body.path("items")
        assertEquals(1, items.size(), "the queue holds the one pending proposal")
        assertEquals(proposalId, items[0].path("id").asLong())
        assertEquals("pending", items[0].path("status").asText())

        // The approval: 200 with the stored proposal as it stands after the
        // transition, and the ticket's example outcome — updated published
        // projection, approved proposal, one audit entry.
        val decided = decide(moderator.credential, proposalId, "approve", reason = "matches the source")
        assertEquals(200, decided.status, "the approval is accepted")
        assertEquals("approved", decided.body.path("status").asText())
        assertEquals(proposalId, decided.body.path("id").asLong())

        // One projection revision change: the gloss is the proposed label and
        // the revision advanced by exactly one.
        assertEquals("the opening character", senseGloss(), "the published label is the approved proposal's")
        assertEquals(3L, senseRevision(), "the approval advanced the sense's revision by one")

        // The proposal is approved.
        assertEquals(
            "approved",
            jdbc.queryForObject("SELECT status FROM community_proposals WHERE id = ?", String::class.java, proposalId),
        )

        // And exactly one audit entry, carrying the owner's field set.
        assertEquals(1, countRows("moderation_audit"), "one approval records exactly one audit entry")
        val audit = jdbc.queryForMap("SELECT * FROM moderation_audit")
        assertEquals(
            UUID.fromString(MODERATOR_PRINCIPAL_ID),
            audit["actor_principal_id"],
            "the actor is the accepted administrator",
        )
        assertEquals("approve", audit["action"])
        assertEquals("proposal", audit["target_kind"])
        assertEquals(proposalId, (audit["target_id"] as Number).toLong())
        assertEquals("matches the source", audit["reason"])
        assertEquals(
            FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS),
            auditInstant(),
            "the audit timestamp is the clock's, truncated to microseconds",
        )

        // The decided proposal has left the queue, and the fixture's old
        // gloss is what the approval replaced.
        assertEquals(0, getQueue(moderator.credential).body.path("items").size())
        assertEquals("the first letter", glossBefore)
    }

    // ── AC2: the ordinary account is refused by the boundary, changing nothing ─

    @Test
    fun ordinaryAccountIsRefusedAndUpdatesNothing() {
        val proposer = signInAccount("synthetic:writer-moderation-ac2")
        acceptTerms(proposer.credential)
        jdbc.update("UPDATE senses SET revision = 2 WHERE id = ?", proposedSense)
        val glossBefore = senseGloss()
        val proposalId = submitProposal(proposer.credential, baseRevision = 2, label = "the opening character")

        // The ordinary account holds no grant: the boundary's 403, before
        // any controller runs.
        val refused = decide(proposer.credential, proposalId, "approve", reason = "self approval")
        assertEquals(403, refused.status)
        assertEquals("admin_required", refused.body.path("code").asText())

        // Zero audit entries and zero rows updated: the proposal is still
        // pending and the projection is untouched.
        assertEquals(0, countRows("moderation_audit"), "the refused decision recorded no audit entry")
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM community_proposals WHERE id = ?", String::class.java, proposalId),
            "the refused decision left the proposal pending",
        )
        assertEquals(2L, senseRevision(), "the refused decision left the revision unchanged")
        assertEquals(glossBefore, senseGloss(), "the refused decision left the published label unchanged")

        // The queue is behind the same boundary: the ordinary account is
        // refused with the same 403, and a credential-less caller with the
        // boundary's 401.
        val queueRefused = getQueue(proposer.credential)
        assertEquals(403, queueRefused.status)
        assertEquals("admin_required", queueRefused.body.path("code").asText())
        val headerless = getQueue(null)
        assertEquals(401, headerless.status)
        assertEquals("unauthorized", headerless.body.path("code").asText())
    }

    // ── AC3: the audit write failure rolls the whole decision back ────────────

    @Test
    fun auditFailureRollsBackPublicationAndStatus() {
        val proposer = signInAccount("synthetic:writer-moderation-ac3")
        acceptTerms(proposer.credential)
        val moderator = signInModerator()
        jdbc.update("UPDATE senses SET revision = 2 WHERE id = ?", proposedSense)
        val glossBefore = senseGloss()
        val proposalId = submitProposal(proposer.credential, baseRevision = 2, label = "the opening character")

        // The audit insert fails: the table is renamed away, so the
        // decision's audit write — inside the one transaction — cannot run.
        jdbc.execute("ALTER TABLE moderation_audit RENAME TO moderation_audit_away")
        try {
            val failed = decide(moderator.credential, proposalId, "approve", reason = "matches the source")
            assertEquals(503, failed.status, "the failed audit write is the retryable storage failure")
            assertEquals("storage_failure", failed.body.path("code").asText())
            assertEquals(true, failed.body.path("retryable").asBoolean())
        } finally {
            jdbc.execute("ALTER TABLE moderation_audit_away RENAME TO moderation_audit")
        }

        // The rollback: the published revision, the gloss and the proposal
        // status are all exactly as before — the decision wrote nothing.
        assertEquals(2L, senseRevision(), "the failed approval left the revision unchanged")
        assertEquals(glossBefore, senseGloss(), "the failed approval left the published label unchanged")
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM community_proposals WHERE id = ?", String::class.java, proposalId),
            "the failed approval left the proposal pending",
        )
        assertEquals(0, countRows("moderation_audit"), "the rolled-back decision recorded no audit entry")

        // The retry commits: the rollback left no half-state, so the same
        // decision now lands whole.
        val retried = decide(moderator.credential, proposalId, "approve", reason = "matches the source")
        assertEquals(200, retried.status)
        assertEquals(3L, senseRevision())
        assertEquals(1, countRows("moderation_audit"))
    }

    // ── AC4: the stale base and the repeated decision are the approved conflicts ─

    @Test
    fun staleBaseApprovalConflictsAndStaysUnpublished() {
        val proposer = signInAccount("synthetic:writer-moderation-ac4-stale")
        acceptTerms(proposer.credential)
        val moderator = signInModerator()

        // The proposal is written against revision 2; the sense then moves
        // on to revision 3 before the decision arrives.
        jdbc.update("UPDATE senses SET revision = 2 WHERE id = ?", proposedSense)
        val proposalId = submitProposal(proposer.credential, baseRevision = 2, label = "the opening character")
        jdbc.update("UPDATE senses SET revision = 3 WHERE id = ?", proposedSense)
        val glossBefore = senseGloss()

        // The stale base is a conflict: 409 stale_base, and the proposal
        // stays pending and unpublished.
        val stale = decide(moderator.credential, proposalId, "approve", reason = "matches the source")
        assertEquals(409, stale.status)
        assertEquals("stale_base", stale.body.path("code").asText())

        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM community_proposals WHERE id = ?", String::class.java, proposalId),
            "the stale approval left the proposal pending",
        )
        assertEquals(3L, senseRevision(), "the stale approval left the sense at its current revision")
        assertEquals(glossBefore, senseGloss(), "the stale approval published nothing")
        assertEquals(0, countRows("moderation_audit"), "the stale approval recorded no audit entry")

        // The proposal is still in the queue: it was never decided.
        assertEquals(1, getQueue(moderator.credential).body.path("items").size())
    }

    @Test
    fun repeatedDecisionConflictsAndKeepsTheRecordedVerdict() {
        val proposer = signInAccount("synthetic:writer-moderation-ac4-repeat")
        acceptTerms(proposer.credential)
        val moderator = signInModerator()
        jdbc.update("UPDATE senses SET revision = 2 WHERE id = ?", proposedSense)
        val proposalId = submitProposal(proposer.credential, baseRevision = 2, label = "the opening character")

        // The first decision lands.
        assertEquals(200, decide(moderator.credential, proposalId, "approve", reason = "matches the source").status)

        // The repeated decisions are conflicts: 409, with the recorded
        // verdict, the revision and the single audit entry untouched.
        val repeatedApprove = decide(moderator.credential, proposalId, "approve", reason = "again")
        assertEquals(409, repeatedApprove.status)
        assertEquals("proposal_already_decided", repeatedApprove.body.path("code").asText())
        val repeatedReject = decide(moderator.credential, proposalId, "reject", reason = "changed my mind")
        assertEquals(409, repeatedReject.status)
        assertEquals("proposal_already_decided", repeatedReject.body.path("code").asText())

        assertEquals(
            "approved",
            jdbc.queryForObject("SELECT status FROM community_proposals WHERE id = ?", String::class.java, proposalId),
            "the repeated decisions left the recorded verdict",
        )
        assertEquals(3L, senseRevision(), "the repeated decisions moved the revision nowhere")
        assertEquals(1, countRows("moderation_audit"), "the repeated decisions recorded nothing beside the first entry")
    }

    // ── the rejection verdict ─────────────────────────────────────────────────

    @Test
    fun rejectionRecordsTheDecisionAndPublishesNothing() {
        val proposer = signInAccount("synthetic:writer-moderation-reject")
        acceptTerms(proposer.credential)
        val moderator = signInModerator()
        jdbc.update("UPDATE senses SET revision = 2 WHERE id = ?", proposedSense)
        val glossBefore = senseGloss()
        val proposalId = submitProposal(proposer.credential, baseRevision = 2, label = "the opening character")

        val rejected = decide(moderator.credential, proposalId, "reject", reason = "too vague")
        assertEquals(200, rejected.status)
        assertEquals("rejected", rejected.body.path("status").asText())

        // A rejection publishes nothing: the label and the revision are
        // untouched, and the decision's own audit entry records it.
        assertEquals(glossBefore, senseGloss(), "the rejection published nothing")
        assertEquals(2L, senseRevision(), "the rejection left the revision unchanged")
        assertEquals(1, countRows("moderation_audit"))
        val audit = jdbc.queryForMap("SELECT * FROM moderation_audit")
        assertEquals("reject", audit["action"])
        assertEquals("too vague", audit["reason"])
        assertEquals(UUID.fromString(MODERATOR_PRINCIPAL_ID), audit["actor_principal_id"])
        assertEquals(FIXED_INSTANT.truncatedTo(ChronoUnit.MICROS), auditInstant())

        // A rejection carries no reason when the moderator states none: the
        // audit keeps the nullable field as null.
        val proposalId2 = submitProposal(proposer.credential, baseRevision = 2, label = "another proposal")
        assertEquals(200, decide(moderator.credential, proposalId2, "reject", reason = null).status)
        val reasons = jdbc.queryForList("SELECT reason FROM moderation_audit ORDER BY id").map { it["reason"] }
        assertEquals(listOf<String?>("too vague", null), reasons)
    }

    // ── the tombstoned sense: approval conflicts, rejection stays ─────────────

    @Test
    fun approvalAgainstATombstonedSenseConflictsAndRejectionStillSucceeds() {
        val proposer = signInAccount("synthetic:writer-moderation-sense-removed")
        acceptTerms(proposer.credential)
        val moderator = signInModerator()

        // The proposal is filed while the sense is live.
        val proposalId = submitProposal(proposer.credential, baseRevision = 1, label = "the opening character")
        val glossBefore = senseGloss()

        // The sense is then tombstoned: public reads hide it, so an approval
        // would publish to content no reader can see.
        jdbc.update(
            "UPDATE senses SET removed_at = ? WHERE id = ?",
            FIXED_INSTANT.atOffset(ZoneOffset.UTC),
            proposedSense,
        )

        // The approval is the dedicated conflict: 409 sense_removed, the
        // proposal stays pending, the projection is untouched, and nothing
        // is audited.
        val conflict = decide(moderator.credential, proposalId, "approve", reason = "matches the source")
        assertEquals(409, conflict.status, "the approval against the tombstoned sense is the conflict: ${conflict.raw}")
        assertEquals("sense_removed", conflict.body.path("code").asText())
        assertEquals(
            "pending",
            jdbc.queryForObject("SELECT status FROM community_proposals WHERE id = ?", String::class.java, proposalId),
            "the conflict left the proposal pending",
        )
        assertEquals(1L, senseRevision(), "the conflict left the revision unchanged")
        assertEquals(glossBefore, senseGloss(), "the conflict published nothing")
        assertEquals(0, countRows("moderation_audit"), "the conflict recorded no audit entry")

        // The proposal is still in the queue: it was never decided.
        assertEquals(1, getQueue(moderator.credential).body.path("items").size())

        // The rejection is not affected: it publishes nothing, so it stays
        // available against the hidden sense and records its own entry.
        val rejected = decide(moderator.credential, proposalId, "reject", reason = "the sense was removed")
        assertEquals(200, rejected.status, "the rejection still succeeds: ${rejected.raw}")
        assertEquals("rejected", rejected.body.path("status").asText())
        assertEquals(1L, senseRevision(), "the rejection left the revision unchanged")
        assertEquals(1, countRows("moderation_audit"))
        val audit = jdbc.queryForMap("SELECT * FROM moderation_audit")
        assertEquals("reject", audit["action"])
        assertEquals(proposalId, (audit["target_id"] as Number).toLong())
    }

    // ── the queue order ───────────────────────────────────────────────────────

    @Test
    fun queueIsPendingOldestFirstAndDecidedRowsLeave() {
        val proposerA = signInAccount("synthetic:writer-moderation-queue-a")
        acceptTerms(proposerA.credential)
        val proposerB = signInAccount("synthetic:writer-moderation-queue-b")
        acceptTerms(proposerB.credential)
        val moderator = signInModerator()

        val first = submitProposal(proposerA.credential, baseRevision = 1, label = "a-first")
        val second = submitProposal(proposerB.credential, baseRevision = 1, label = "b-second")
        assertTrue(first < second, "the fixture's identities increase with submission")

        // The owner's queue order: the pending rows, oldest first.
        val items = getQueue(moderator.credential).body.path("items")
        assertEquals(
            listOf("a-first", "b-second"),
            (0 until items.size()).map { items[it].path("label").asText() },
            "the queue is the pending proposals oldest first",
        )

        // The decided row leaves the queue; the pending one stays.
        assertEquals(200, decide(moderator.credential, first, "reject", reason = null).status)
        val remaining = getQueue(moderator.credential).body.path("items")
        assertEquals(1, remaining.size())
        assertEquals("b-second", remaining[0].path("label").asText())
    }

    // ── the id no row carries ─────────────────────────────────────────────────

    @Test
    fun unknownProposalIdIsNotFound() {
        val moderator = signInModerator()
        val missing = decide(moderator.credential, 999_999L, "approve", reason = null)
        assertEquals(404, missing.status)
        assertEquals("not_found", missing.body.path("code").asText())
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
     * list names. The enrollment key is the principal id, so the account the
     * sign-in wrote is renamed to the fixed enrolled id in the same two
     * tables it was written to — after the rename the boundary resolves the
     * credential to the enrolled principal, exactly as it does in production
     * where the deployment lists the id the exchange returned.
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

    /** Files one pending proposal through the writer's route and answers its id. */
    private fun submitProposal(credential: String, baseRevision: Long, label: String): Long {
        val answer = request(
            "POST", "/api/v1/proposals", credential,
            """{"senseId":"$proposedSense","baseRevision":$baseRevision,"label":"$label"}""",
        )
        assertEquals(201, answer.status, "the proposal is stored: ${answer.raw}")
        return answer.body.path("id").asLong()
    }

    /** One decision POST against the administration route, with a null reason omitted. */
    private fun decide(credential: String?, proposalId: Long, decision: String, reason: String?): Answer {
        val payload = mutableMapOf<String, Any>("decision" to decision)
        if (reason != null) payload["reason"] = reason
        return request(
            "POST", "/api/v1/admin/proposals/$proposalId/decision", credential, mapper.writeValueAsString(payload),
        )
    }

    /** One queue GET against the administration route, with a null credential left headerless. */
    private fun getQueue(credential: String?): Answer = request("GET", "/api/v1/admin/proposals", credential, null)

    /** The single audit entry's stored instant, read with the typed query. */
    private fun auditInstant(): Instant =
        jdbc.queryForObject("SELECT created_at FROM moderation_audit", OffsetDateTime::class.java)!!.toInstant()

    private fun senseGloss(): String =
        jdbc.queryForObject("SELECT gloss FROM senses WHERE id = ?", String::class.java, proposedSense)!!

    private fun senseRevision(): Long =
        jdbc.queryForObject("SELECT revision FROM senses WHERE id = ?", Long::class.java, proposedSense)!!

    private fun countRows(table: String): Int =
        jdbc.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java) ?: error("no count for $table")
}
