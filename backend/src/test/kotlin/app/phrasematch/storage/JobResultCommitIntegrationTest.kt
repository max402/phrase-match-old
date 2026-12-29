package app.phrasematch.storage

import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupComplete
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.LookupStreamError
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.SeedProvenance
import app.phrasematch.domain.ServedFrom
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.identity.PrincipalDataStore
import app.phrasematch.lookup.CommittedLookup
import app.phrasematch.lookup.JobClaim
import app.phrasematch.lookup.LookupJobEventKind
import app.phrasematch.lookup.LookupJobStore
import app.phrasematch.lookup.SubmitJobResult
import app.phrasematch.lookup.ValidatedLookupResult
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-158: §7's final persistence transaction on real PostgreSQL —
 * [JooqJobResultCommit] committing a claimed job's card, its one history row, its
 * terminal event and its terminal status in the one transaction V12's nullable
 * `card_id` and `outcome` columns exist to make possible.
 *
 * The suite runs against the production Spring context on the pinned
 * Testcontainers image of #146 ([POSTGRES_TEST_IMAGE]), the same shape as
 * [LookupJobStoreIntegrationTest], and each test resets the four tables this one
 * writes so no test depends on another's rows and history ids restart at 1. Jobs
 * are admitted and claimed through the real [JooqLookupJobStore], because the
 * claim this seam is fenced by is that ledger's to issue; only §7's lease sweep —
 * worker scheduling, outside both tickets — runs as the statement it settles the
 * row with. Every assertion reads V1, V4, V8 and V12 columns through JDBC rather
 * than through the store under test, so no criterion is proved by its own read.
 *
 * What it proves:
 *
 * - AC1 — a completed generated job writes exactly one `lookup_history` row with
 *   `outcome` `completed` and a non-null `card_id`, together with its card (generated
 *   provenance, revision 1, the completion instant at stored precision on the card)
 *   and its terminal `complete` frame, on a job row settled to `completed` with its
 *   lease released; the history row carries the attempt's own submitted spelling, its
 *   source language, and the owner the job was admitted under;
 * - AC2 — a job that failed with `provider_timeout` writes no card and one history
 *   row whose outcome is that code under a null `card_id`, with the `lookup_error`
 *   frame and a row settled to `failed`;
 * - AC3 — committing the same job twice leaves one history row, one card and one
 *   terminal event, and the second call reads the stored result — the same card,
 *   `servedFrom`, event number and payload bytes;
 * - AC4 — a claim whose token was replaced writes no card, no history row and no
 *   terminal event, leaves the row `running` under the newer claim, and that claim
 *   then commits the job with exactly one history row;
 * - the approved merge rule: a completed commit for a canonical key another card
 *   already holds keeps that card outright — content, seed provenance, revision and
 *   stored time untouched — records the attempt against it, and says `servedFrom:
 *   "stored"`, with the rival generation's content dropped and no second card filed;
 * - V12's two schema facts: deleting a card keeps the attempt row and nulls its
 *   `card_id` instead of cascading, and `outcome` defaults to `completed`, admits a
 *   cardless failed attempt under its own code, and refuses a fifth spelling;
 * - and the seam's own input rule: a generation for another phrase's canonical key
 *   writes nothing and leaves the job claimable by the same claim.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class JobResultCommitIntegrationTest {

    @Autowired private lateinit var commit: JooqJobResultCommit

    @Autowired private lateinit var jobStore: JooqLookupJobStore

    @Autowired private lateinit var principalDataStore: PrincipalDataStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    @Autowired private lateinit var seedCards: SeedCards

    companion object {
        /** The port the postgres image listens on inside the container. */
        private const val POSTGRES_SERVICE_PORT = 5432

        /** A content whose canonical key no seed fixture holds, so a generated card can win it. */
        private const val GENERATED_FIXTURE = "contract/fixtures/fake/make-mountain.json"

        /** A content whose canonical key the seed data does hold, for the merge rule. */
        private const val SEEDED_FIXTURE = "contract/fixtures/seed/tighten-screws.json"

        /** The word separator §3's normalization folds back to a plain space. */
        private const val NBSP = ' '

        /** A completion instant finer than `timestamptz` holds, so truncation is visible. */
        private val COMPLETION_INSTANT: Instant = Instant.parse("2026-12-20T12:00:00.123456789Z")

        /** What that instant is in a column that holds microseconds, and §3's wire text for it. */
        private val COMPLETION_STAMP: Instant = Instant.parse("2026-12-20T12:00:00.123456Z")

        private const val COMPLETION_WIRE = "2026-12-20T12:00:00.123456Z"

        /** A submitted time fixed at microsecond precision, to prove §3's History writes it. */
        private val SUBMITTED_INSTANT: Instant = Instant.parse("2026-12-20T11:59:00.654321Z")

        /** §3's canonical UTC text of that submitted time. */
        private const val SUBMITTED_WIRE = "2026-12-20T11:59:00.654321Z"

        /** §4's fixed wording for the code AC2 fails a job with, and the error built from it. */
        private const val TIMEOUT_MESSAGE = "Provider generation timed out."

        private val TIMEOUT_ERROR = LookupStreamError(LookupStreamErrorCode.PROVIDER_TIMEOUT, TIMEOUT_MESSAGE, true)

        /** The provenance every generated submission in this suite carries. */
        private val PROVENANCE = GeneratedProvenance("fixture", "deterministic-fake-1", "prompt-v1")

        private val HISTORY_ROW_MAPPER: RowMapper<HistoryRow> = RowMapper { rs, _ ->
            HistoryRow(
                id = rs.getLong("id"),
                cardId = rs.getObject("card_id", UUID::class.java),
                phrase = rs.getString("phrase"),
                sourceLanguage = rs.getString("source_language"),
                lookedUpAt = rs.getObject("looked_up_at", OffsetDateTime::class.java).toInstant(),
                outcome = rs.getString("outcome"),
                principalId = rs.getObject("principal_id", UUID::class.java),
                deviceOwnerId = rs.getObject("device_owner_id", UUID::class.java),
            )
        }

        private val CARD_ROW_MAPPER: RowMapper<CardRow> = RowMapper { rs, _ ->
            CardRow(
                sourceLanguage = rs.getString("source_language"),
                normalizedPhrase = rs.getString("normalized_phrase"),
                revision = rs.getLong("revision"),
                origin = rs.getString("origin"),
                provider = rs.getString("provider"),
                model = rs.getString("model"),
                promptVersion = rs.getString("prompt_version"),
                updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
                contentText = rs.getString("content"),
            )
        }

        private val JOB_ROW_MAPPER: RowMapper<JobRow> = RowMapper { rs, _ ->
            JobRow(
                ownerId = rs.getObject("owner_id", UUID::class.java),
                phrase = rs.getString("phrase"),
                normalizedPhrase = rs.getString("normalized_phrase"),
                sourceLanguage = rs.getString("source_language"),
                status = rs.getString("status"),
                attempt = rs.getInt("attempt"),
                leaseToken = rs.getObject("lease_token", UUID::class.java),
                leaseExpiresAt = rs.getObject("lease_expires_at", OffsetDateTime::class.java)?.toInstant(),
            )
        }

        private val EVENT_ROW_MAPPER: RowMapper<RawEvent> = RowMapper { rs, _ ->
            RawEvent(
                sequence = rs.getLong("seq"),
                eventType = rs.getString("event_type"),
                payload = rs.getString("payload"),
                recordedAt = rs.getObject("recorded_at", OffsetDateTime::class.java).toInstant(),
            )
        }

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
    fun clearCardsHistoryAndJobLedger() {
        // One statement naming every table involved: `card_documents` is
        // `lookup_history`'s only FK target, so a truncate listing only one of them
        // would be refused or would cascade a table the next test expects to be empty.
        // RESTART IDENTITY puts history's bigint ids back at 1, so an id assertion
        // reads the same in every run and every order.
        jdbc.execute(
            "TRUNCATE TABLE card_documents, lookup_history, lookup_jobs, lookup_job_events RESTART IDENTITY CASCADE",
        )
    }

    // ------------------------------------------------------------------ AC1

    /**
     * AC1: committing a generated result for a key nothing holds yet writes one card,
     * one `lookup_history` row with `outcome` `completed` and a non-null `card_id`
     * naming it, and the job's terminal `complete` event — all of it in one
     * transaction, on a row that ends `completed` with no claim left on it.
     *
     * The history row is the attempt rather than the card: its phrase is the spelling
     * that was submitted (padding, case and U+00A0 included, §3), its source language
     * and owner come from the job's own admission record, and its `looked_up_at` is the
     * job's own submitted time — its `created_at` — while only the card's `updated_at`
     * carries the completion instant (§3's History).
     */
    @Test
    fun completedJobWritesOneHistoryRowWithOutcomeCompleted() {
        val content = contentOf(GENERATED_FIXTURE)
        val attempt = admittedAndClaimed(submittedFormOf(content))

        val completed = assertInstanceOf(
            CommittedLookup.Completed::class.java,
            commit.commit(attempt.claim, ValidatedLookupResult.Completed(generatedSubmission(content))),
        ) { "a completed result commits as a completed lookup" }

        val rows = historyRows()
        assertEquals(1, rows.size) { "AC1: one finished job writes exactly one history row, got ${rows.map { it.id }}" }
        val row = rows.single()
        assertEquals("completed", row.outcome) { "AC1: the outcome of a completed job is `completed`" }
        assertNotNull(row.cardId) { "AC1: a completed job's history row names the card it resolved" }
        assertEquals(completed.card.id, row.cardId) { "the history row points at the card the result reports" }
        assertEquals(attempt.submittedPhrase, row.phrase) { "history keeps the submitted spelling, not the display form" }
        assertEquals("ru", row.sourceLanguage)
        val submitted = jobCreatedAt(attempt.jobId)
        assertEquals(submitted, row.lookedUpAt) { "AC1: §3's History stamps the submitted time, not the completion instant" }
        assertEquals(CanonicalUtc.format(submitted), CanonicalUtc.format(row.lookedUpAt)) { "§3's history timestamp is the canonical UTC text of the submitted time" }
        assertEquals(attempt.ownerId, row.principalId) { "the attempt is scoped to the owner the job was admitted under" }

        assertEquals(1, countRows("card_documents")) { "AC1: the completed job writes exactly one card" }
        val card = cardRow(completed.card.id)
        assertEquals("generated", card.origin) { "a committed generation is stored as generated" }
        assertEquals(listOf(PROVENANCE.provider, PROVENANCE.model, PROVENANCE.promptVersion), listOf(card.provider, card.model, card.promptVersion))
        assertEquals(1L, card.revision)
        assertEquals("ru", card.sourceLanguage)
        assertEquals(attempt.normalizedPhrase, card.normalizedPhrase) { "the card is filed under the job's own canonical key" }
        assertEquals(COMPLETION_STAMP, card.updatedAt) { "the card's updated_at is the completion instant, at stored precision" }
        assertEquals(fixtureDocument(GENERATED_FIXTURE), DomainJson.readDocument(card.contentText)) {
            "the stored document is the submitted one as JSON values"
        }

        assertEquals(ServedFrom.GENERATED, completed.servedFrom) { "this transaction's own insert won the key" }
        val events = rawEvents(attempt.jobId)
        assertEquals(
            listOf(1L to LookupJobEventKind.ACCEPTED.wireValue, 2L to LookupJobEventKind.COMPLETE.wireValue),
            events.map { it.sequence to it.eventType },
        ) { "the terminal frame is the log's next number, after the accepted frame" }
        val payload = DomainJson.readDocument(events.last().payload)
        assertEquals("generated", payload.path("servedFrom").asText())
        assertEquals(completed.card.id.toString(), payload.path("card").path("id").asText()) { "the complete frame names the winning card" }
        assertEquals(1, payload.path("card").path("revision").asInt())
        assertEquals("generated", payload.path("card").path("provenance").path("origin").asText())
        assertEquals(COMPLETION_WIRE, payload.path("card").path("updatedAt").asText()) { "at the precision the row holds, in §3's form" }
        assertEquals(completed.card, DomainJson.mapper.readValue(events.last().payload, LookupComplete::class.java).card) {
            "the frame's card is the stored card, so a replay sends the same document"
        }

        val job = jobRow(attempt.jobId)
        assertEquals("completed", job.status) { "the commit settles the job in the transaction that wrote its outcome" }
        assertNull(job.leaseToken) { "a settled job names no worker" }
        assertNull(job.leaseExpiresAt)
    }

    // ------------------------------------------------------------------ AC2

    /**
     * AC2: a job that failed with `provider_timeout` writes no card and exactly one
     * history row whose `outcome` is that code under a null `card_id` — #308's rule
     * that a wrong lookup is not treated as if it never happened — with its terminal
     * `lookup_error` frame and a row settled to `failed`.
     */
    @Test
    fun failedJobWritesHistoryWithNullCardId() {
        val content = contentOf(GENERATED_FIXTURE)
        val attempt = admittedAndClaimed(submittedFormOf(content))

        val failed = assertInstanceOf(
            CommittedLookup.Failed::class.java,
            commit.commit(attempt.claim, ValidatedLookupResult.Failed(TIMEOUT_ERROR)),
        ) { "a failed result commits as a failed lookup" }
        assertEquals(LookupStreamErrorCode.PROVIDER_TIMEOUT, failed.error.code)
        assertEquals(TIMEOUT_MESSAGE, failed.error.message)

        val rows = historyRows()
        assertEquals(1, rows.size) { "AC2: a failed job still writes exactly one history row, got ${rows.map { it.id }}" }
        val row = rows.single()
        assertEquals("provider_timeout", row.outcome) { "AC2: the outcome is the terminal error code" }
        assertNull(row.cardId) { "AC2: a failed job's history row has no card to point at" }
        assertEquals(attempt.submittedPhrase, row.phrase) { "a failed attempt is worded from the same record a completed one is" }
        assertEquals("ru", row.sourceLanguage)
        assertEquals(attempt.ownerId, row.principalId)

        assertEquals(0, countRows("card_documents")) { "AC2: a failed lookup leaves no card" }

        val events = rawEvents(attempt.jobId)
        assertEquals(
            listOf(1L to LookupJobEventKind.ACCEPTED.wireValue, 2L to LookupJobEventKind.LOOKUP_ERROR.wireValue),
            events.map { it.sequence to it.eventType },
        ) { "the failure's terminal frame is the log's next number" }
        assertEquals(
            """{"code":"provider_timeout","message":"$TIMEOUT_MESSAGE","retryable":true}""",
            events.last().payload,
        ) { "§5's lookup_error frame: code, message and retry behavior, in that order on one line" }

        val job = jobRow(attempt.jobId)
        assertEquals("failed", job.status)
        assertNull(job.leaseToken) { "the claim that committed the failure released its lease" }

        // §3's History stamps the submitted time: the row's looked_up_at is the job's
        // created_at, while its terminal event is stamped by the commit's own clock —
        // the attempt and its event no longer share one instant.
        assertEquals(jobCreatedAt(attempt.jobId), row.lookedUpAt) { "AC2: the failed attempt's looked_up_at is the submitted time" }
    }

    // ------------------------------------------- AC4: the submitted time, both outcomes

    /**
     * AC4: §3's History makes `looked_up_at` the *submitted* time for both outcomes.
     * Each job's `created_at` is pinned by SQL to 2026-12-20T11:59:00.654321Z before
     * its commit, so the stored instant is fixed and visible at microsecond precision.
     * A completed commit (completion instant 2026-12-20T12:00:00.123456789Z) writes
     * that submitted time to history and the completion instant, truncated to
     * microseconds, to the new card's `updated_at`; the same job failed with
     * `provider_timeout` writes the same submitted time to history and no card.
     */
    @Test
    fun historyTimeIsTheJobsSubmittedTimeForBothOutcomes() {
        val content = contentOf(GENERATED_FIXTURE)

        // Completed outcome: the card keeps the completion instant, history the submitted one.
        val completedAttempt = admittedAndClaimed(submittedFormOf(content))
        setJobSubmittedTime(completedAttempt.jobId, SUBMITTED_INSTANT)
        val completed = assertInstanceOf(
            CommittedLookup.Completed::class.java,
            commit.commit(completedAttempt.claim, ValidatedLookupResult.Completed(generatedSubmission(content))),
        ) { "a completed commit still completes the job" }
        val completedHistory = historyRows().single()
        assertEquals(SUBMITTED_INSTANT, completedHistory.lookedUpAt) { "AC4: a completed job's looked_up_at is the job's submitted time" }
        assertEquals(SUBMITTED_WIRE, CanonicalUtc.format(completedHistory.lookedUpAt)) { "AC4: the submitted time round-trips in §3's canonical UTC text" }
        assertEquals("completed", completedHistory.outcome)
        assertEquals(COMPLETION_STAMP, cardRow(completed.card.id).updatedAt) { "AC4: the new card's updated_at stays the completion instant" }

        // Failed outcome: the same submitted time, no card.
        clearCardsHistoryAndJobLedger()
        val failedAttempt = admittedAndClaimed(submittedFormOf(content))
        setJobSubmittedTime(failedAttempt.jobId, SUBMITTED_INSTANT)
        assertInstanceOf(
            CommittedLookup.Failed::class.java,
            commit.commit(failedAttempt.claim, ValidatedLookupResult.Failed(TIMEOUT_ERROR)),
        ) { "a failed commit fails the job" }
        val failedHistory = historyRows().single()
        assertEquals(SUBMITTED_INSTANT, failedHistory.lookedUpAt) { "AC4: a failed job's looked_up_at is the same submitted time" }
        assertEquals(SUBMITTED_WIRE, CanonicalUtc.format(failedHistory.lookedUpAt)) { "AC4: the failed attempt's submitted time round-trips too" }
        assertEquals("provider_timeout", failedHistory.outcome)
        assertEquals(0, countRows("card_documents")) { "AC4: a failed lookup files no card" }
    }

    // ------------------------------------------------------------------ AC3

    /**
     * AC3: a second commit of the same job — a worker that died before acking, or §7's
     * sweep repeating a commit whose result it could not see — writes nothing further
     * and reads the result the first commit stored: the same card, the same
     * `servedFrom`, the same event number and payload bytes, one history row, one card.
     */
    @Test
    fun repeatCommitWritesNoSecondHistoryRow() {
        val content = contentOf(GENERATED_FIXTURE)
        val attempt = admittedAndClaimed(submittedFormOf(content))
        val result = ValidatedLookupResult.Completed(generatedSubmission(content))

        val first = assertInstanceOf(CommittedLookup.Completed::class.java, commit.commit(attempt.claim, result)) {
            "the first commit writes the outcome"
        }
        val second = assertInstanceOf(CommittedLookup.Completed::class.java, commit.commit(attempt.claim, result)) {
            "AC3: the repeat commit reads the job's stored result rather than writing again"
        }

        assertEquals(1, countRows("lookup_history")) { "AC3: committing twice still leaves one history row" }
        assertEquals(1, countRows("card_documents")) { "AC3: committing twice still leaves one card" }
        assertEquals(
            listOf(1L to LookupJobEventKind.ACCEPTED.wireValue, 2L to LookupJobEventKind.COMPLETE.wireValue),
            rawEvents(attempt.jobId).map { it.sequence to it.eventType },
        ) { "AC3: no third event and no second terminal frame" }

        assertEquals(first.card, second.card) { "the replayed result is the winning card, not a re-derived one" }
        assertEquals(first.servedFrom, second.servedFrom)
        assertEquals(first.event, second.event) { "the same terminal event, down to its number, bytes and stamp" }
        assertEquals(historyRows().single().cardId, second.card.id)

        val job = jobRow(attempt.jobId)
        assertEquals("completed", job.status)
        assertNull(job.leaseToken)
    }

    // ------------------------------------------------------------------ AC4

    /**
     * AC4: §7's fence against a replaced claim token. The job is re-queued with its
     * lease cleared (the sweep's own statement) and claimed again, so the first
     * claim's token is the stale one a dead worker still holds. Its commit writes no
     * card, no history row and no terminal event, and leaves the row `running` under
     * the newer token — which then commits the job with exactly one history row.
     */
    @Test
    fun staleClaimWritesNothing() {
        val content = contentOf(GENERATED_FIXTURE)
        val stale = admittedAndClaimed(submittedFormOf(content))

        requeueAfterExpiredLease(stale.jobId)
        val newer = requireNotNull(jobStore.claimNext(Instant.now())) { "the re-queued job was not claimable again" }
        assertEquals(stale.jobId, newer.jobId)
        assertTrue(newer.claimToken != stale.claim.claimToken) { "the next claim after a swept lease is a different owner" }
        assertEquals(LookupJobStore.MAX_ATTEMPTS, newer.attempt) { "§7 spends the job's second and last claim" }

        val verdict = commit.commit(stale.claim, ValidatedLookupResult.Completed(generatedSubmission(content)))
        assertEquals(CommittedLookup.ClaimLost, verdict) { "AC4: a claim that no longer owns the row commits nothing" }

        assertEquals(0, countRows("card_documents")) { "AC4: the stale claim left no card" }
        assertEquals(0, countRows("lookup_history")) { "AC4: the stale claim left no history row" }
        assertEquals(
            listOf(1L to LookupJobEventKind.ACCEPTED.wireValue),
            rawEvents(stale.jobId).map { it.sequence to it.eventType },
        ) { "AC4: the event log is unchanged — no terminal frame was written" }

        val stillRunning = jobRow(stale.jobId)
        assertEquals("running", stillRunning.status) { "AC4: the job is still the newer claim's to finish" }
        assertEquals(newer.claimToken, stillRunning.leaseToken)
        assertEquals(stale.submittedPhrase, stillRunning.phrase)

        val committed = assertInstanceOf(
            CommittedLookup.Failed::class.java,
            commit.commit(newer, ValidatedLookupResult.Failed(TIMEOUT_ERROR)),
        ) { "the claim that does own the row still commits it" }
        assertEquals(TIMEOUT_MESSAGE, committed.error.message) { "the outcome the newer claim stored is the one it was handed" }
        assertEquals(1, countRows("lookup_history")) { "the newer claim's commit is the job's one history row" }
        assertEquals(0, countRows("card_documents")) { "and the outcome it records is still a failure" }
        assertEquals("failed", jobRow(stale.jobId).status)
        assertEquals(listOf("accepted", "lookup_error"), rawEvents(stale.jobId).map { it.eventType })
    }

    // --------------------------------------------------- the approved merge rule

    /**
     * The merge rule §5 step 4 and §7 row 4 draw together, proved against a card the
     * seed data already holds: the existing card survives outright — its content, seed
     * provenance, revision and stored time untouched — the rival generation's content
     * is dropped rather than merged, the attempt is recorded against the card that won,
     * and its terminal frame says `servedFrom: "stored"`.
     */
    @Test
    fun completedCommitKeepsTheCardThatAlreadyHoldsTheCanonicalKey() {
        seedCards.seedAll()
        val seeded = contentOf(SEEDED_FIXTURE)
        val seededKey = LookupKey.of(seeded.source.language, seeded.source.phrase)
        val seedId = seedCardId(seededKey)
        val seedBeforeTheCommit = cardRow(seedId)

        // A rival generation for the key the seed already holds: same canonical key,
        // different content, filed by a job of this test's own.
        val rival = contentWithMeaning(SEEDED_FIXTURE, "A rival generation this job must not adopt.")
        val attempt = admittedAndClaimed(submittedFormOf(seeded))

        val completed = assertInstanceOf(
            CommittedLookup.Completed::class.java,
            commit.commit(attempt.claim, ValidatedLookupResult.Completed(GeneratedCard(seededKey, rival, PROVENANCE, rival.source.phrase, COMPLETION_INSTANT))),
        ) { "the job still completes, with the card that held the key" }

        assertEquals(seedId, completed.card.id) { "the winning card is the one that already held the key" }
        assertEquals(ServedFrom.STORED, completed.servedFrom) { "§7 row 4: the winner's frame says stored, not generated" }
        assertEquals(seeded.meaning, completed.card.content.meaning) { "the conflicting generation is dropped, never merged" }
        assertEquals(SeedProvenance, completed.card.provenance) { "and so is its provenance" }

        assertEquals(2, countRows("card_documents")) { "no second card is filed for a key that already had one" }
        assertEquals(
            1,
            countRowsWhere("card_documents", "source_language = ? and normalized_phrase = ?", seededKey.sourceLanguage.wireValue, seededKey.normalizedPhrase),
        ) { "the canonical key holds exactly one card" }

        val seedAfterTheCommit = cardRow(seedId)
        assertEquals(seedBeforeTheCommit.contentText, seedAfterTheCommit.contentText) { "a losing generation does not rewrite the stored document" }
        assertEquals(SeedProvenance.ORIGIN, seedAfterTheCommit.origin) { "the existing card keeps its provenance" }
        assertEquals(listOf(null, null, null), listOf(seedAfterTheCommit.provider, seedAfterTheCommit.model, seedAfterTheCommit.promptVersion))
        assertEquals(1L, seedAfterTheCommit.revision) { "nor does it bump the winner's revision" }
        assertEquals(seedBeforeTheCommit.updatedAt, seedAfterTheCommit.updatedAt) { "nor its timestamp" }
        assertThrows(DataIntegrityViolationException::class.java) {
            jdbc.update(
                "INSERT INTO card_documents (id, source_language, normalized_phrase, content, revision, origin, provider, model, prompt_version, updated_at) " +
                    "VALUES (?, ?, ?, ?::jsonb, 1, 'generated', 'fixture', 'deterministic-fake-1', 'prompt-v1', ?::timestamptz)",
                UUID.randomUUID(), seededKey.sourceLanguage.wireValue, seededKey.normalizedPhrase, fixtureText(GENERATED_FIXTURE), COMPLETION_INSTANT.toString(),
            )
        }
        assertEquals(2, countRows("card_documents")) { "the key itself refuses a second card" }

        val rows = historyRows()
        assertEquals(1, rows.size) { "the attempt is still recorded exactly once" }
        assertEquals("completed", rows.single().outcome)
        assertEquals(seedId, rows.single().cardId) { "against the winning card" }
        assertEquals(
            "stored",
            DomainJson.readDocument(rawEvents(attempt.jobId).last().payload).path("servedFrom").asText(),
        ) { "and the terminal frame says what served it" }
    }

    // --------------------------------------------------------------- V12's two facts

    /**
     * V12 replaced `ON DELETE CASCADE` with `ON DELETE SET NULL`: an attempt row is a
     * fact about the past, so deleting the card a completed attempt resolved keeps the
     * row and nulls its `card_id`. The attempt stays in history, and a `card_id` that
     * is present still names a readable card.
     */
    @Test
    fun deletingTheResolvedCardKeepsTheAttemptRowAndNullsItsCardId() {
        val content = contentOf(GENERATED_FIXTURE)
        val attempt = admittedAndClaimed(submittedFormOf(content))
        val completed = assertInstanceOf(
            CommittedLookup.Completed::class.java,
            commit.commit(attempt.claim, ValidatedLookupResult.Completed(generatedSubmission(content))),
        ) { "the suite's own completed commit is this test's starting state" }

        assertEquals(1, jdbc.update("DELETE FROM card_documents WHERE id = ?", completed.card.id))
        assertEquals(0, countRows("card_documents"))

        val row = historyRows().single()
        assertEquals("completed", row.outcome) { "the attempt keeps its outcome when the card goes" }
        assertNull(row.cardId) { "and only the link gives way, not the row" }
        assertEquals(attempt.submittedPhrase, row.phrase) { "and the attempt is still readable on its own" }
    }

    /**
     * V12's `outcome` column: `completed` is the default, which is what every row V1 and
     * V4 recorded is; a failed attempt is admitted under its own code with no card; and
     * §3's vocabulary is closed, so `complete` — the event's name — is not an outcome.
     */
    @Test
    fun outcomeColumnDefaultsToCompletedAndRefusesAnyOtherVocabulary() {
        val content = contentOf(GENERATED_FIXTURE)
        val key = LookupKey.of(content.source.language, content.source.phrase)
        val cardId = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO card_documents (id, source_language, normalized_phrase, content, revision, origin, provider, model, prompt_version, updated_at) " +
                "VALUES (?, ?, ?, ?::jsonb, 1, 'generated', 'fixture', 'deterministic-fake-1', 'prompt-v1', ?::timestamptz)",
            cardId, key.sourceLanguage.wireValue, key.normalizedPhrase, fixtureText(GENERATED_FIXTURE), COMPLETION_INSTANT.toString(),
        )

        // A writer that names no outcome describes a completed lookup — which is what
        // every row this migration found already in the table is.
        jdbc.update(
            "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at) VALUES (?, ?, ?, ?::timestamptz)",
            cardId, content.source.phrase, key.sourceLanguage.wireValue, COMPLETION_INSTANT.toString(),
        )
        assertEquals("completed", historyRows().single().outcome) { "the default is the outcome those rows really have" }

        // The shape a failed job writes: §3's vocabulary includes the sweep's own code,
        // and it needs no card.
        jdbc.update(
            "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at, outcome) VALUES (NULL, ?, ?, ?::timestamptz, 'provider_uncertain')",
            content.source.phrase, key.sourceLanguage.wireValue, COMPLETION_INSTANT.toString(),
        )
        assertEquals(listOf("completed", "provider_uncertain"), historyRows().map { it.outcome })
        assertEquals(1, countRowsWhere("lookup_history", "card_id IS NULL"))

        assertThrows(DataIntegrityViolationException::class.java) {
            jdbc.update(
                "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at, outcome) VALUES (?, ?, ?, ?::timestamptz, 'complete')",
                cardId, content.source.phrase, key.sourceLanguage.wireValue, COMPLETION_INSTANT.toString(),
            )
        }
        assertEquals(2, countRows("lookup_history")) { "the refused row left nothing behind" }
    }

    // ------------------------------------------------------ the seam's own input rule

    /**
     * A completed result is the outcome of *its own* lookup: a generation filed under
     * another phrase's canonical key is bad input, so [JooqJobResultCommit.commit]
     * raises [IllegalArgumentException] and the transaction that would have written it
     * leaves no card, no history row and no terminal event — and the job is still this
     * claim's `running` job, commitable afterwards.
     */
    @Test
    fun aGenerationForAnotherPhrasesKeyWritesNothing() {
        val attempt = admittedAndClaimed("копаться в грязном белье")
        val otherKeysContent = contentOf(GENERATED_FIXTURE)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            commit.commit(attempt.claim, ValidatedLookupResult.Completed(generatedSubmission(otherKeysContent)))
        }
        assertTrue(failure.message!!.contains("is not its outcome")) { "the refusal names the two keys: ${failure.message}" }

        assertEquals(0, countRows("card_documents")) { "the mismatched generation was not filed" }
        assertEquals(0, countRows("lookup_history")) { "and the attempt was not recorded against it" }
        assertEquals(
            listOf(1L to LookupJobEventKind.ACCEPTED.wireValue),
            rawEvents(attempt.jobId).map { it.sequence to it.eventType },
        ) { "no event was appended either" }

        val job = jobRow(attempt.jobId)
        assertEquals("running", job.status) { "nothing about the job was settled, so it is still claimable" }
        assertEquals(attempt.claim.claimToken, job.leaseToken)

        val committed = assertInstanceOf(
            CommittedLookup.Failed::class.java,
            commit.commit(attempt.claim, ValidatedLookupResult.Failed(TIMEOUT_ERROR)),
        ) { "the rolled-back commit did not spend the claim" }
        assertEquals("failed", jobRow(attempt.jobId).status)
        assertEquals(1, countRows("lookup_history")) { "and the job's one history row is the outcome it really reached" }
    }

    // ------------------------------------------------- #399: the reader shows failures

    /**
     * #399: one failed job no longer hides an owner's whole history page —
     * its cardless row is now representable. Both jobs commit under one owner
     * — the failed job is finished (admitted, claimed, committed) before the
     * second is admitted, because `claimNext` takes the oldest queued job —
     * and [PrincipalDataStore.pageHistory] returns both: the completed lookup
     * with its card and the failed one with a null `cardId` and its own
     * outcome.
     */
    @Test
    fun pageHistoryReturnsTheCompletedAndFailedJobs() {
        val owner = LookupOwnerId(UUID.randomUUID())
        val content = contentOf(GENERATED_FIXTURE)

        val failedAttempt = admittedAndClaimed(submittedFormOf(content), owner)
        assertInstanceOf(
            CommittedLookup.Failed::class.java,
            commit.commit(failedAttempt.claim, ValidatedLookupResult.Failed(TIMEOUT_ERROR)),
        ) { "the failed job commits first, writing a history row with a null card_id" }
        assertNull(historyRows().single().cardId) { "the failed job's row is cardless" }

        val completedAttempt = admittedAndClaimed(submittedFormOf(content), owner)
        val completed = assertInstanceOf(
            CommittedLookup.Completed::class.java,
            commit.commit(completedAttempt.claim, ValidatedLookupResult.Completed(generatedSubmission(content))),
        ) { "the completed job commits under the same owner" }

        val page = principalDataStore.pageHistory(owner, 20, null)

        assertEquals(2, page.items.size) {
            "#399: the failed attempt's cardless row is on the page with the completed one, got ${page.items.map { it.id }}"
        }
        val failed = page.items.single { it.outcome == LookupStreamErrorCode.PROVIDER_TIMEOUT.wireValue }
        assertNull(failed.cardId) { "the failed attempt resolved no card" }
        val completedItem = page.items.single { it.outcome == "completed" }
        assertEquals(completed.card.id.toString(), completedItem.cardId)
    }

    /**
     * GH-399 AC27: an anonymous commit stamps the device owner. The job was
     * admitted with no account, so its one history row names the job's owner
     * in both `principal_id` and V20's `device_owner_id` — the row stays
     * unattached until a sign-in moves `principal_id`.
     */
    @Test
    fun anonymousCommitStampsTheDeviceOwner() {
        val deviceOwner = app.phrasematch.http.DeviceTokenOwner.of("gh399-ac27-device-token")
        val content = contentOf(GENERATED_FIXTURE)

        val attempt = admittedAndClaimed(submittedFormOf(content), deviceOwner)
        assertInstanceOf(
            CommittedLookup.Completed::class.java,
            commit.commit(attempt.claim, ValidatedLookupResult.Completed(generatedSubmission(content))),
        ) { "the anonymous job commits" }

        val row = historyRows().single()
        assertEquals(deviceOwner.value, row.principalId, "AC27: principal_id is the job's owner")
        assertEquals(deviceOwner.value, row.deviceOwnerId, "AC27: device_owner_id is the job's owner")
    }

    /**
     * GH-399 AC28: a signed-in commit leaves the device owner null. The job
     * was admitted under the device token with an account principal, so its
     * history row belongs to the account and carries no device owner.
     */
    @Test
    fun signedInCommitLeavesTheDeviceOwnerNull() {
        val deviceOwner = app.phrasematch.http.DeviceTokenOwner.of("gh399-ac28-device-token")
        val accountId = UUID.randomUUID()
        val content = contentOf(GENERATED_FIXTURE)

        val attempt = admittedAndClaimed(submittedFormOf(content), deviceOwner, accountPrincipal = accountId)
        assertInstanceOf(
            CommittedLookup.Completed::class.java,
            commit.commit(attempt.claim, ValidatedLookupResult.Completed(generatedSubmission(content))),
        ) { "the signed-in job commits" }

        val row = historyRows().single()
        assertEquals(accountId, row.principalId, "AC28: principal_id is the account")
        assertNull(row.deviceOwnerId, "AC28: an account commit stamps no device owner")
    }

    // ---------------------------------------------------------------------- helpers

    /**
     * A job admitted under [owner] and key through the real ledger, then claimed:
     * the claim [JooqJobResultCommit.commit] is fenced by is [LookupJobStore.claimNext]'s
     * to issue, so the suite works on genuine claims. Returns the job with the forms of
     * its own lookup key the assertions need, read from its row.
     */
    private fun admittedAndClaimed(
        submittedPhrase: String,
        owner: LookupOwnerId = LookupOwnerId(UUID.randomUUID()),
        accountPrincipal: UUID? = null,
    ): Attempt {
        val created = jobStore.submit(
            owner,
            "gh158-" + UUID.randomUUID(),
            LookupRequest(submittedPhrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN)),
            accountPrincipal,
        ) as SubmitJobResult.Created
        val claim = requireNotNull(jobStore.claimNext(Instant.now())) {
            "the job this test just admitted was not the one claimed"
        }
        assertEquals(created.job.id, claim.jobId)

        val row = jobRow(created.job.id)
        return Attempt(
            jobId = created.job.id,
            claim = claim,
            ownerId = row.ownerId,
            submittedPhrase = row.phrase,
            normalizedPhrase = row.normalizedPhrase,
        )
    }

    /** A submission for [content]'s own canonical key, stamped with this suite's completion instant. */
    private fun generatedSubmission(content: CardContent): GeneratedCard =
        GeneratedCard(
            key = LookupKey.of(content.source.language, content.source.phrase),
            content = content,
            provenance = PROVENANCE,
            submittedPhrase = content.source.phrase,
            lookedUpAt = COMPLETION_INSTANT,
        )

    /** The display form padded, uppercased and separated by U+00A0: a spelling normalization undoes. */
    private fun submittedFormOf(content: CardContent): String =
        "  " + content.source.phrase.uppercase(Locale.ROOT).replace(' ', NBSP) + "  "

    /** §7's lease sweep's re-queue, run as the statement it settles the row with. */
    private fun requeueAfterExpiredLease(jobId: UUID) {
        jdbc.update(
            "UPDATE lookup_jobs SET status = 'queued', lease_token = NULL, lease_expires_at = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
            jobId,
        )
    }

    /** The admitted job's own submitted time, read back from its row at stored precision. */
    private fun jobCreatedAt(jobId: UUID): Instant {
        val mapper = RowMapper<Instant> { rs, _ -> rs.getObject("created_at", OffsetDateTime::class.java).toInstant() }
        return jdbc.query("SELECT created_at FROM lookup_jobs WHERE id = ?", mapper, jobId).single()
    }

    /** Pins a claimed job's `created_at` to [instant] so §3's submitted time is fixed and visible. */
    private fun setJobSubmittedTime(jobId: UUID, instant: Instant) {
        jdbc.update("UPDATE lookup_jobs SET created_at = ?::timestamptz WHERE id = ?", instant.toString(), jobId)
    }

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(fixtureText(fixturePath), CardContent::class.java)

    private fun fixtureText(fixturePath: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(fixturePath)) {
            "$fixturePath is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun fixtureDocument(fixturePath: String) = DomainJson.readDocument(fixtureText(fixturePath))

    private fun contentWithMeaning(fixturePath: String, meaning: String): CardContent {
        val document = fixtureDocument(fixturePath) as ObjectNode
        document.put("meaning", meaning)
        return DomainJson.mapper.convertValue(document, CardContent::class.java)
    }

    private fun countRows(table: String): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table", Int::class.java))

    private fun countRowsWhere(table: String, predicate: String, vararg args: Any?): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table WHERE $predicate", Int::class.java, *args))

    private fun historyRows(): List<HistoryRow> =
        jdbc.query(
            "SELECT id, card_id, phrase, source_language, looked_up_at, outcome, principal_id, device_owner_id " +
                "FROM lookup_history ORDER BY id",
            HISTORY_ROW_MAPPER,
        )

    private fun cardRow(id: UUID): CardRow =
        jdbc.query(
            "SELECT source_language, normalized_phrase, revision, origin, provider, model, prompt_version, updated_at, content::text AS content " +
                "FROM card_documents WHERE id = ?",
            CARD_ROW_MAPPER,
            id,
        ).single()

    private fun jobRow(id: UUID): JobRow =
        jdbc.query(
            "SELECT owner_id, phrase, normalized_phrase, source_language, status, attempt, lease_token, lease_expires_at " +
                "FROM lookup_jobs WHERE id = ?",
            JOB_ROW_MAPPER,
            id,
        ).single()

    private fun rawEvents(jobId: UUID): List<RawEvent> =
        jdbc.query(
            "SELECT seq, event_type, payload, recorded_at FROM lookup_job_events WHERE job_id = ? ORDER BY seq",
            EVENT_ROW_MAPPER,
            jobId,
        )

    /** The admitted job, the claim it was taken with, and the forms of its own lookup key. */
    private data class Attempt(
        val jobId: UUID,
        val claim: JobClaim,
        val ownerId: UUID,
        val submittedPhrase: String,
        val normalizedPhrase: String,
    )

    /** One stored attempt, as V1, V4, V12 and V20's columns hold it. */
    private data class HistoryRow(
        val id: Long,
        val cardId: UUID?,
        val phrase: String,
        val sourceLanguage: String,
        val lookedUpAt: Instant,
        val outcome: String,
        val principalId: UUID?,
        val deviceOwnerId: UUID?,
    )

    /** One stored card, as V1's columns hold it. */
    private data class CardRow(
        val sourceLanguage: String,
        val normalizedPhrase: String,
        val revision: Long,
        val origin: String,
        val provider: String?,
        val model: String?,
        val promptVersion: String?,
        val updatedAt: Instant,
        val contentText: String,
    )

    /** One stored job, as V8's columns hold it. */
    private data class JobRow(
        val ownerId: UUID,
        val phrase: String,
        val normalizedPhrase: String,
        val sourceLanguage: String,
        val status: String,
        val attempt: Int,
        val leaseToken: UUID?,
        val leaseExpiresAt: Instant?,
    )

    /** One stored event, as V8's columns hold it. */
    private data class RawEvent(val sequence: Long, val eventType: String, val payload: String, val recordedAt: Instant)
}
