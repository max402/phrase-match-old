package app.phrasematch.lookup

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardSource
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.domain.ServedFrom
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.provider.FixtureKnowledgeGenerationProvider
import app.phrasematch.provider.KnowledgeGenerationProvider
import app.phrasematch.provider.KnowledgeGenerationRequest
import app.phrasematch.provider.KnowledgeGenerationResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.GeneratedCard
import app.phrasematch.storage.JooqJobResultCommit
import app.phrasematch.storage.JooqLookupJobStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import app.phrasematch.storage.SeedCards
import app.phrasematch.storage.seedCardId
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-166: the durable generation pipeline on real PostgreSQL — one claimed job
 * driven through [GenerationPipeline.process] against the production context's
 * real [JooqLookupJobStore], [app.phrasematch.storage.JooqGenerationQuota],
 * [app.phrasematch.storage.JdbcCardStore] and [app.phrasematch.storage.JooqJobResultCommit],
 * with fake adapters at the provider boundary and the real Spring
 * transaction-state check ([TransactionSynchronizationManager]) proving where
 * the provider call runs.
 *
 * The suite runs against the production Spring context on the pinned
 * Testcontainers image of #146 ([POSTGRES_TEST_IMAGE]), the same shape as
 * [app.phrasematch.storage.JobResultCommitIntegrationTest], and each test
 * truncates the tables the pipeline writes so no test depends on another's
 * rows. Jobs are admitted and claimed through the real ledger, because the
 * claim the commit is fenced by is that ledger's to issue; the allowance is
 * spent through the real quota seam under a one-reservation test policy.
 *
 * What it proves, against the ticket's acceptance criteria:
 *
 * - AC1 — a stored hit under an exhausted quota and a failing provider spy
 *   completes the job `servedFrom: stored` with zero quota reservations and
 *   zero provider calls: the stored probe answers before the allowance and the
 *   adapter are ever reached, and the job's terminal state is the stored
 *   card's;
 * - AC2 — a deterministic miss (the real fixture adapter) invokes the provider
 *   exactly once, outside an active transaction — the transaction-state check
 *   reads `false` at the call, and a positive control inside a real Spring
 *   transaction proves the check reads `true` when a transaction is active, so
 *   the assertion is not vacuous;
 * - AC3 — a quota-denied miss produces the approved quota failure
 *   (`provider_unavailable`, retryable) with zero provider calls, no card, and
 *   no reservation row written by the refusal;
 * - AC4 — invalid generated output creates no knowledge write and produces the
 *   approved validation failure (`invalid_provider_output`, non-retryable),
 *   with the reservation's charge standing per #154's settlement rule;
 * - and the unavailable-generation failure: an adapter that never answers ends
 *   the job in retryable `provider_unavailable` with no card;
 * - GH-348 — a `generating` append storage refuses (a real
 *   `DataAccessResourceFailureException` from the wrapped ledger) stops the
 *   job before the dispatch: StorageFailure, zero provider calls, job
 *   `running`.
 *
 * Every case also locks in §5's stage log as the pipeline writes it through
 * the ledger's fenced append — the stored hit's `accepted`, `progress
 * stored_match`, `complete`; the generated hit's `accepted`, `progress
 * generating`, the accepted `preview`, `progress validating`, `progress
 * ranking`, `progress persisting`, `complete`; and a failure's log ending at
 * the stage that failed — plus a claim the row no longer carries appending
 * nothing and the commit answering `ClaimLost`.
 *
 * Every case also asserts the GH-166 boundary measurements — the job, queue,
 * provider and quota timers of #149's telemetry policy — under a
 * [SimpleMeterRegistry], including their absence where the ticket's criterion
 * is that a boundary was never reached.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class GenerationPipelineIntegrationTest {

    @Autowired private lateinit var jobStore: JooqLookupJobStore

    @Autowired private lateinit var cards: CardStore

    @Autowired private lateinit var quota: GenerationQuota

    @Autowired private lateinit var commit: JooqJobResultCommit

    @Autowired private lateinit var jdbc: JdbcTemplate

    @Autowired private lateinit var transactions: TransactionTemplate

    @Autowired private lateinit var seedCards: SeedCards

    companion object {

        /** The port the postgres image listens on inside the container. */
        private const val POSTGRES_SERVICE_PORT = 5432

        /** The fixture the deterministic adapter knows: a key nothing seeds. */
        private const val GENERATED_FIXTURE = "contract/fixtures/fake/make-mountain.json"

        /** A seed fixture, so the stored-hit case has a card storage already holds. */
        private const val SEEDED_FIXTURE = "contract/fixtures/seed/tighten-screws.json"

        /** The one-reservation test policy the quota cases run under. */
        private const val POLICY_ID = "mvp-generation"

        /** V9's seeded anonymous daily limit, restored after a quota case mutates it. */
        private const val SEEDED_ANONYMOUS_LIMIT = 20

        /** V9's seeded signed-in daily limit, restored after a quota case mutates it. */
        private const val SEEDED_SIGNED_IN_LIMIT = 100

        private val HISTORY_ROW_MAPPER: RowMapper<HistoryRow> = RowMapper { rs, _ ->
            HistoryRow(
                id = rs.getLong("id"),
                cardId = rs.getObject("card_id", UUID::class.java),
                phrase = rs.getString("phrase"),
                sourceLanguage = rs.getString("source_language"),
                outcome = rs.getString("outcome"),
            )
        }

        private val CARD_ROW_MAPPER: RowMapper<CardRow> = RowMapper { rs, _ ->
            CardRow(
                origin = rs.getString("origin"),
                provider = rs.getString("provider"),
                model = rs.getString("model"),
                promptVersion = rs.getString("prompt_version"),
            )
        }

        private val JOB_ROW_MAPPER: RowMapper<JobRow> = RowMapper { rs, _ ->
            JobRow(
                status = rs.getString("status"),
                leaseToken = rs.getObject("lease_token", UUID::class.java),
            )
        }

        private val EVENT_ROW_MAPPER: RowMapper<RawEvent> = RowMapper { rs, _ ->
            RawEvent(
                sequence = rs.getLong("seq"),
                eventType = rs.getString("event_type"),
                payload = rs.getString("payload"),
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
    fun clearEverythingThePipelineWrites() {
        // Every table the pipeline's four seams write, in one statement: the
        // event log cascades with the job ledger, and the quota ledger's rows
        // are independent of both. The seeded policy row survives — V9's INSERT
        // is part of the migration, not of these tables' contents — so its
        // limits are restored here in case a previous case left the one-reservation
        // test policy in place.
        jdbc.execute(
            "TRUNCATE TABLE card_documents, lookup_history, lookup_jobs, lookup_job_events, generation_quota_reservations RESTART IDENTITY CASCADE",
        )
        restoreSeededQuotaPolicy()
    }

    @AfterEach
    fun restoreQuotaPolicyAfterTheCase() {
        restoreSeededQuotaPolicy()
    }

    // ------------------------------------------------------------------ AC1

    /**
     * AC1 and the ticket's first example: a stored sense with the owner's
     * allowance exhausted by another job and a provider spy that fails on
     * every call. The stored probe answers first, so the job completes with the
     * card storage already holds — `servedFrom: stored` — and the spy is never
     * called and the allowance is never touched again: one reservation row in
     * the whole database, the setup job's.
     */
    @Test
    fun aStoredHitCompletesWithNoReservationAndNoProviderCallUnderAnExhaustedQuotaAndAFailingProvider() {
        val owner = exhaustTheWindowForNewOwner()
        seedCards.seedAll()
        val seeded = contentOf(SEEDED_FIXTURE)
        val key = LookupKey.of(seeded.source.language, seeded.source.phrase)
        val storedCardId = seedCardId(key)
        val request = LookupRequest(seeded.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val attempt = admittedAndClaimed(owner, request)
        val provider = RecordingKnowledgeProvider(FailingProvider)
        val registry = SimpleMeterRegistry()

        val outcome = pipelineUnder(provider, registry).process(attempt.claim, JobWork(owner, request))

        val completed = assertInstanceOf(CommittedLookup.Completed::class.java, committedOf(outcome)) {
            "AC1: the stored hit commits the job with the card storage holds"
        }
        assertEquals(ServedFrom.STORED, completed.servedFrom) { "AC1: the stored card is what served the job" }
        assertEquals(storedCardId, completed.card.id) { "the winner is the stored card, untouched" }

        assertEquals(0, provider.calls) { "AC1: the stored probe answers before the provider is ever reached" }
        assertEquals(1, countRows("generation_quota_reservations")) {
            "AC1: zero reservations for this job — the one row is the setup job's, spent before it ran"
        }

        val job = jobRow(attempt.jobId)
        assertEquals("completed", job.status)
        assertNull(job.leaseToken) { "the settled job names no worker" }

        val rows = historyRows()
        assertEquals(1, rows.size) { "the job's one history row, and no other job's" }
        assertEquals("completed", rows.single().outcome)
        assertEquals(storedCardId, rows.single().cardId) { "the attempt is recorded against the card that served it" }

        val events = rawEvents(attempt.jobId)
        assertEquals(
            listOf(1L to "accepted", 2L to "progress", 3L to "complete"),
            events.map { it.sequence to it.eventType },
            "§5's stored-hit log: admission, the stored-match stage, and the terminal complete frame",
        )
        assertEquals("stored_match", phaseOf(events[1]))
        assertEquals(attempt.claim.attempt, DomainJson.readDocument(events[1].payload).path("attempt").asInt()) {
            "the progress frame names the claim's own attempt"
        }
        assertEquals("stored", DomainJson.readDocument(events.last().payload).path("servedFrom").asText())

        // The telemetry policy's absence claims: neither the quota boundary nor
        // the provider boundary was reached, so neither timer exists at all.
        assertTrue(registry.find(LookupTelemetry.QUOTA_METRIC_NAME).timers().isEmpty()) {
            "AC1: no quota measurement — the pipeline never reserved"
        }
        assertTrue(registry.find(LookupTelemetry.PROVIDER_METRIC_NAME).timers().isEmpty()) {
            "AC1: no provider measurement — the spy was never called"
        }
        assertEquals(1L, timerCount(registry, LookupTelemetry.JOB_METRIC_NAME, "stored", "none"))
        assertEquals(1L, timerCount(registry, LookupTelemetry.QUEUE_METRIC_NAME, "committed"))
    }

    // ------------------------------------------------------------------ AC2

    /**
     * AC2: a deterministic miss — the real fixture adapter — invokes the
     * provider exactly once, and the real Spring transaction-state check reads
     * `false` at that call: §7's external provider work happens outside the
     * transactions that write results. The positive control runs the same
     * check inside a real Spring transaction first, so `false` is a reading of
     * a working check, not of an absent one.
     */
    @Test
    fun aDeterministicMissInvokesTheProviderOnceOutsideAnActiveTransaction() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val attempt = admittedAndClaimed(owner, request)
        val provider = RecordingKnowledgeProvider(FixtureKnowledgeGenerationProvider())
        val registry = SimpleMeterRegistry()

        // The positive control: inside a real Spring transaction the same
        // check reads true, so the pipeline's reading of false below is a
        // fact about where the provider call runs, not about a dead check.
        var insideTransaction = false
        transactions.execute<Void?> {
            insideTransaction = TransactionSynchronizationManager.isActualTransactionActive()
            null
        }
        assertTrue(insideTransaction) { "the transaction-state check reads an active Spring transaction when one is open" }

        val outcome = pipelineUnder(provider, registry).process(attempt.claim, JobWork(owner, request))

        val completed = assertInstanceOf(CommittedLookup.Completed::class.java, committedOf(outcome)) {
            "AC2: the deterministic generation commits as a completed lookup"
        }
        assertEquals(ServedFrom.GENERATED, completed.servedFrom)

        assertEquals(1, provider.calls) { "AC2: the provider is invoked exactly once for the miss" }
        assertEquals(listOf(false), provider.transactionStates) {
            "AC2: the single provider call ran outside an active transaction"
        }

        assertEquals(1, countRows("card_documents")) { "the generation is filed" }
        val card = cardRow(completed.card.id)
        assertEquals("generated", card.origin)
        assertEquals(listOf("fake", "fake-deterministic", "poc-1"), listOf(card.provider, card.model, card.promptVersion))

        assertEquals(1, countRows("generation_quota_reservations")) { "the miss reserved the allowance once" }

        assertEquals("completed", jobRow(attempt.jobId).status)
        val rows = historyRows()
        assertEquals(1, rows.size)
        assertEquals("completed", rows.single().outcome)
        assertEquals(completed.card.id, rows.single().cardId)
        val events = rawEvents(attempt.jobId)
        assertEquals(
            listOf("accepted", "progress", "preview", "progress", "progress", "progress", "complete"),
            events.map { it.eventType },
            "§5's generated-hit log: admission, generating, the fixture's preview, validating, " +
                "ranking, persisting, and the terminal complete frame",
        )
        assertEquals("generating", phaseOf(events[1]))
        assertEquals("validating", phaseOf(events[3]))
        assertEquals("ranking", phaseOf(events[4]))
        assertEquals("persisting", phaseOf(events[5]))
        // §5's preview payload: the meaning, the target and the ranked variant,
        // in the shape the live stream frames — the fixture's own preview.
        val preview = DomainJson.readDocument(events[2].payload)
        assertEquals(content.meaning, preview.path("meaning").asText())
        assertEquals("de", preview.path("language").asText())
        val variant = preview.path("variant")
        listOf("phrase", "register", "closenessNote", "example").forEach {
            assertTrue(variant.has(it)) { "the preview frame carries §5's variant field $it" }
        }
        assertEquals("generated", DomainJson.readDocument(events.last().payload).path("servedFrom").asText())

        assertEquals(1L, timerCount(registry, LookupTelemetry.PROVIDER_METRIC_NAME, "generated", "none"))
        assertEquals(1L, timerCount(registry, LookupTelemetry.QUOTA_METRIC_NAME, "reserved"))
        assertEquals(1L, timerCount(registry, LookupTelemetry.JOB_METRIC_NAME, "generated", "none"))
        assertEquals(1L, timerCount(registry, LookupTelemetry.QUEUE_METRIC_NAME, "committed"))
    }

    // ------------------------------------------------------------------ AC3

    /**
     * AC3 and the ticket's second example: a missing sense with the allowance
     * exhausted produces the approved quota failure — §8's terminal
     * `provider_unavailable`, the code for generation that is not accepting
     * work — with zero provider calls, no card, and no reservation row written
     * by the refusal itself.
     */
    @Test
    fun aQuotaDeniedMissFailsWithTheQuotaFailureAndZeroProviderCalls() {
        val owner = exhaustTheWindowForNewOwner()
        val content = contentOf(GENERATED_FIXTURE)
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val attempt = admittedAndClaimed(owner, request)
        val provider = RecordingKnowledgeProvider(ScriptedProvider {
            KnowledgeGenerationResult.Generated(content, GenerationProvenanceFixture.PROVENANCE)
        })
        val registry = SimpleMeterRegistry()

        val outcome = pipelineUnder(provider, registry).process(attempt.claim, JobWork(owner, request))

        val failed = assertInstanceOf(CommittedLookup.Failed::class.java, committedOf(outcome)) {
            "AC3: the quota denial commits the job as a typed failure"
        }
        assertEquals(LookupStreamErrorCode.PROVIDER_UNAVAILABLE, failed.error.code) {
            "AC3: the approved quota failure is §8's provider_unavailable"
        }
        assertTrue(failed.error.retryable) { "a later window opens a fresh allowance, so the code stays retryable" }

        assertEquals(0, provider.calls) { "AC3: the denied job never reaches the provider" }
        assertEquals(0, countRows("card_documents")) { "AC3: no knowledge write on a quota denial" }
        assertEquals(1, countRows("generation_quota_reservations")) {
            "AC3: the refusal wrote no row — the one row is the setup job's"
        }

        assertEquals("failed", jobRow(attempt.jobId).status)
        val rows = historyRows()
        assertEquals(1, rows.size)
        assertEquals("provider_unavailable", rows.single().outcome)
        assertNull(rows.single().cardId) { "a denied job has no card to point at" }
        val events = rawEvents(attempt.jobId)
        assertEquals(listOf(1L to "accepted", 2L to "lookup_error"), events.map { it.sequence to it.eventType })
        assertEquals(
            "provider_unavailable",
            DomainJson.readDocument(events.last().payload).path("code").asText(),
        )

        assertEquals(1L, timerCount(registry, LookupTelemetry.QUOTA_METRIC_NAME, "exhausted"))
        assertTrue(registry.find(LookupTelemetry.PROVIDER_METRIC_NAME).timers().isEmpty()) {
            "AC3: no provider measurement — the boundary was never reached"
        }
        assertEquals(1L, timerCount(registry, LookupTelemetry.JOB_METRIC_NAME, "rejected", "provider_unavailable"))
        assertEquals(1L, timerCount(registry, LookupTelemetry.QUEUE_METRIC_NAME, "committed"))
    }

    // ------------------------------------------------------------------ AC4

    /**
     * AC4: generated output that does not satisfy the agreed knowledge schema
     * — content whose source phrase is not the job's — creates no knowledge
     * write and ends the job in the approved validation failure,
     * `invalid_provider_output`, non-retryable. The reservation's charge
     * stands, per #154's settlement rule for a call that reached the provider.
     */
    @Test
    fun invalidGeneratedOutputWritesNoCardAndFailsWithTheValidationFailure() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val attempt = admittedAndClaimed(owner, request)
        val invalid = content.copy(source = CardSource("совсем другая фраза", SourceLanguage.RU))
        val provider = RecordingKnowledgeProvider(ScriptedProvider {
            KnowledgeGenerationResult.Generated(invalid, GenerationProvenanceFixture.PROVENANCE)
        })
        val registry = SimpleMeterRegistry()

        val outcome = pipelineUnder(provider, registry).process(attempt.claim, JobWork(owner, request))

        val failed = assertInstanceOf(CommittedLookup.Failed::class.java, committedOf(outcome)) {
            "AC4: the invalid output commits the job as a typed failure"
        }
        assertEquals(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT, failed.error.code)
        assertEquals(false, failed.error.retryable) { "the schema rule is not retryable: the same input fails the same way" }

        assertEquals(0, countRows("card_documents")) { "AC4: invalid output creates no knowledge write" }
        assertEquals(1, provider.calls) { "the invalid answer came from the one provider call" }
        assertEquals(1, countRows("generation_quota_reservations")) {
            "the call reached the provider, so its reservation stands (#154's settlement rule)"
        }

        assertEquals("failed", jobRow(attempt.jobId).status)
        val rows = historyRows()
        assertEquals(1, rows.size)
        assertEquals("invalid_provider_output", rows.single().outcome)
        assertNull(rows.single().cardId)
        val events = rawEvents(attempt.jobId)
        assertEquals(
            listOf("accepted", "progress", "progress", "lookup_error"),
            events.map { it.eventType },
            "§5's log of the invalid output: admission, generating, the validating stage it failed " +
                "in as its last, and the terminal frame — ranking and persisting never emit",
        )
        assertEquals("generating", phaseOf(events[1]))
        assertEquals("validating", phaseOf(events[2]))
        assertEquals("invalid_provider_output", DomainJson.readDocument(events.last().payload).path("code").asText())

        assertEquals(1L, timerCount(registry, LookupTelemetry.JOB_METRIC_NAME, "rejected", "invalid_provider_output"))
        assertEquals(1L, timerCount(registry, LookupTelemetry.PROVIDER_METRIC_NAME, "generated", "none")) {
            "the provider call itself answered; the rejection is the pipeline's validation verdict"
        }
    }

    // ------------------------------------------------- unavailable generation

    /**
     * The third failure the ticket names: generation that is unavailable. An
     * adapter that never answers — its own crash here — ends the job in
     * retryable `provider_unavailable` with no card, and the provider
     * measurement records the rejection at the call boundary.
     */
    @Test
    fun aProviderOutageFailsTheJobWithTheUnavailableCodeAndNoCard() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val attempt = admittedAndClaimed(owner, request)
        val provider = RecordingKnowledgeProvider(FailingProvider)
        val registry = SimpleMeterRegistry()

        val outcome = pipelineUnder(provider, registry).process(attempt.claim, JobWork(owner, request))

        val failed = assertInstanceOf(CommittedLookup.Failed::class.java, committedOf(outcome))
        assertEquals(LookupStreamErrorCode.PROVIDER_UNAVAILABLE, failed.error.code)
        assertTrue(failed.error.retryable)

        assertEquals(1, provider.calls)
        assertEquals(0, countRows("card_documents"))
        assertEquals("failed", jobRow(attempt.jobId).status)
        assertEquals("provider_unavailable", historyRows().single().outcome)
        val events = rawEvents(attempt.jobId)
        assertEquals(
            listOf("accepted", "progress", "lookup_error"),
            events.map { it.eventType },
            "§5's log of the outage: the generating stage the attempt failed in is its last, " +
                "then the terminal frame",
        )
        assertEquals("generating", phaseOf(events[1]))

        assertEquals(1L, timerCount(registry, LookupTelemetry.PROVIDER_METRIC_NAME, "rejected", "provider_unavailable"))
        assertEquals(1L, timerCount(registry, LookupTelemetry.JOB_METRIC_NAME, "rejected", "provider_unavailable"))
    }

    /**
     * The port allows at most one preview. A second callback is invalid output,
     * the same verdict [LookupService] records, and creates no knowledge write.
     */
    @Test
    fun aSecondPreviewFromOneProviderAttemptIsTreatedAsInvalidOutput() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val attempt = admittedAndClaimed(owner, request)
        val preview = LookupPreview(
            meaning = content.meaning,
            language = TargetLanguage.DE,
            variant = content.targets.first().variants.first(),
        )
        val provider = RecordingKnowledgeProvider(object : KnowledgeGenerationProvider {
            override fun generate(
                request: KnowledgeGenerationRequest,
                onPreview: (LookupPreview) -> Unit,
            ): KnowledgeGenerationResult {
                onPreview(preview)
                onPreview(preview)
                return KnowledgeGenerationResult.Generated(content, GenerationProvenanceFixture.PROVENANCE)
            }
        })
        val registry = SimpleMeterRegistry()

        val outcome = pipelineUnder(provider, registry).process(attempt.claim, JobWork(owner, request))

        val failed = assertInstanceOf(CommittedLookup.Failed::class.java, committedOf(outcome)) {
            "a second preview commits the job as a typed failure"
        }
        assertEquals(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT, failed.error.code)
        assertEquals(false, failed.error.retryable)
        assertEquals(1, provider.calls)
        assertEquals(0, countRows("card_documents")) { "a second preview creates no knowledge write" }
        assertEquals("failed", jobRow(attempt.jobId).status)
        assertEquals("invalid_provider_output", historyRows().single().outcome)
        // The first preview was accepted and stored as §5's preview frame; the
        // refusal is the generating stage's own, so no later stage emits.
        val events = rawEvents(attempt.jobId)
        assertEquals(
            listOf("accepted", "progress", "preview", "lookup_error"),
            events.map { it.eventType },
        )
        assertEquals("generating", phaseOf(events[1]))
        assertEquals(1L, timerCount(registry, LookupTelemetry.PROVIDER_METRIC_NAME, "rejected", "invalid_provider_output"))
        assertEquals(1L, timerCount(registry, LookupTelemetry.JOB_METRIC_NAME, "rejected", "invalid_provider_output"))
    }

    /**
     * A stored hit whose card vanishes after the first probe must not be filed
     * as a generated card under the stored-hit placeholder provenance.
     */
    @Test
    fun aStoredHitWhoseCardVanishesBeforeCommitDoesNotFilePlaceholderProvenance() {
        seedCards.seedAll()
        val seeded = contentOf(SEEDED_FIXTURE)
        val key = LookupKey.of(seeded.source.language, seeded.source.phrase)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(seeded.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val attempt = admittedAndClaimed(owner, request)
        val provider = RecordingKnowledgeProvider(FailingProvider)
        val registry = SimpleMeterRegistry()
        val vanishing = VanishingAfterFirstProbe(cards, jdbc)

        val outcome = pipelineUnder(provider, registry, vanishing).process(attempt.claim, JobWork(owner, request))

        assertInstanceOf(JobExecutionOutcome.StorageFailure::class.java, outcome) {
            "the vanished stored card leaves the claim live rather than filing placeholder provenance"
        }
        assertEquals(0, provider.calls) { "the stored-hit path still never reaches the provider" }
        assertEquals(0, countRows("generation_quota_reservations")) { "the stored-hit path still never reserves" }
        assertNull(cards.findCard(key)) { "the vanished card is not replaced" }
        assertEquals(
            0,
            checkNotNull(
                jdbc.queryForObject(
                    "SELECT count(*) FROM card_documents WHERE provider = ? AND model = ? AND prompt_version = ?",
                    Int::class.java,
                    "stored",
                    "stored",
                    "stored",
                ),
            ),
        ) { "placeholder stored provenance is not filed as a generated card" }
        assertEquals("running", jobRow(attempt.jobId).status) { "storage failure leaves the claim live" }
        assertEquals(0, historyRows().size)
        assertEquals(listOf("accepted"), rawEvents(attempt.jobId).map { it.eventType }) {
            "the storage failure lands before any stage append, so the log holds admission alone"
        }
    }

    /**
     * §7's fence on the stage log: a claim whose token the job row no longer
     * carries appends nothing — the `generating` append answers
     * [AppendEventResult.ClaimLost], the provider is never dispatched, and the
     * commit's own fence answers the outcome without writing under the lost
     * claim.
     */
    @Test
    fun aClaimLostBeforeTheProviderCallStopsTheStageLogAndTheCommitAnswersClaimLost() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val attempt = admittedAndClaimed(owner, request)
        // Another worker's claim takes the row: the token this pipeline holds
        // is no longer the one the job row carries, so every fenced write is
        // refused while the lease itself is still live.
        jdbc.update("UPDATE lookup_jobs SET lease_token = ? WHERE id = ?", UUID.randomUUID(), attempt.jobId)
        val provider = RecordingKnowledgeProvider(FixtureKnowledgeGenerationProvider())
        val registry = SimpleMeterRegistry()

        val outcome = pipelineUnder(provider, registry).process(attempt.claim, JobWork(owner, request))

        assertEquals(CommittedLookup.ClaimLost, committedOf(outcome)) {
            "the commit's fence answers the lost claim rather than writing under it"
        }
        assertEquals(0, provider.calls) {
            "§7: a worker whose claim is lost cannot dispatch to the provider"
        }
        assertEquals(listOf("accepted"), rawEvents(attempt.jobId).map { it.eventType }) {
            "no stage event was appended under a claim the row no longer carries"
        }
        assertEquals(0, countRows("card_documents")) { "nothing was written under the lost claim" }
        assertEquals("running", jobRow(attempt.jobId).status) { "the other claim still owns the row" }
    }

    // ---------------------------------------------------- GH-348: refused generating append

    /**
     * GH-348's AC and example: when storage itself refuses the `generating`
     * append — Spring's translated `DataAccessException` on the real ledger's
     * fenced `append` — the job stops before the dispatch: `process` answers
     * [JobExecutionOutcome.StorageFailure], the provider is called zero times,
     * and the job stays `running` with the claim live, so §7's sweep can
     * re-drive it and a paid answer is never lost to a storage that cannot
     * keep it.
     */
    @Test
    fun refusedGeneratingAppendSpendsNoProviderCall() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val attempt = admittedAndClaimed(owner, request)
        val store = RefusingAppendJobStore(jobStore)
        val provider = RecordingKnowledgeProvider(FixtureKnowledgeGenerationProvider())
        val registry = SimpleMeterRegistry()

        val outcome = pipelineUnder(provider, registry, jobStore = store).process(attempt.claim, JobWork(owner, request))

        assertInstanceOf(JobExecutionOutcome.StorageFailure::class.java, outcome) {
            "GH-348: a refused generating append answers StorageFailure, not a committed failure"
        }
        assertEquals(1, store.appends) { "the refusal happened at the generating append" }
        assertEquals(0, provider.calls) { "GH-348: the provider is not spent on storage that cannot keep the result" }
        assertEquals("running", jobRow(attempt.jobId).status) { "GH-348: the storage failure leaves the claim live" }
        assertEquals(listOf("accepted"), rawEvents(attempt.jobId).map { it.eventType }) {
            "the refused generating append stored nothing, so the log holds admission alone"
        }
        assertEquals(0, countRows("card_documents")) { "nothing was generated or filed" }
        assertTrue(registry.find(LookupTelemetry.PROVIDER_METRIC_NAME).timers().isEmpty()) {
            "no provider measurement — the dispatch never happened"
        }
    }

    // ---------------------------------------------------------------------- helpers

    /**
     * The pipeline under test: the production Spring context's real card store,
     * quota ledger, commit seam and job ledger (whose fenced `append` writes
     * §5's stage events), a fixed wall clock, and the recording adapter with a
     * registry the telemetry assertions can read.
     */
    private fun pipelineUnder(
        provider: KnowledgeGenerationProvider,
        registry: SimpleMeterRegistry,
        cardStore: CardStore = cards,
        jobStore: LookupJobStore = this.jobStore,
    ): GenerationPipeline =
        GenerationPipeline(
            cardStore,
            quota,
            provider,
            commit,
            jobStore,
            Clock.systemUTC(),
            { System.nanoTime() },
            LookupTelemetry(registry),
        )

    /** The [CommittedLookup] the pipeline's outcome committed, failing anything else. */
    private fun committedOf(outcome: JobExecutionOutcome): CommittedLookup =
        assertInstanceOf(JobExecutionOutcome.Committed::class.java, outcome).result

    /**
     * Sets the development policy to one reservation per window and spends it
     * for [owner] through the real quota seam under a job id no row names —
     * V9 carries no foreign key, so the ledger is usable before any worker
     * binds the two. Every later reservation by that owner is refused.
     */
    private fun exhaustTheWindowForNewOwner(): LookupOwnerId {
        jdbc.update(
            "UPDATE generation_quota_policies SET anonymous_limit = 1, signed_in_limit = 1 WHERE id = ?",
            POLICY_ID,
        )
        val owner = LookupOwnerId(UUID.randomUUID())
        val spent = quota.reserve(owner, UUID.randomUUID())
        assertInstanceOf(QuotaDecision.Reserved::class.java, spent) { "the setup reservation spends the window" }
        return owner
    }

    /** Puts V9's seeded `mvp-generation` limits back after a quota case mutates them. */
    private fun restoreSeededQuotaPolicy() {
        jdbc.update(
            "UPDATE generation_quota_policies SET anonymous_limit = ?, signed_in_limit = ? WHERE id = ?",
            SEEDED_ANONYMOUS_LIMIT,
            SEEDED_SIGNED_IN_LIMIT,
            POLICY_ID,
        )
    }

    /**
     * A job admitted under [owner] and key through the real ledger and claimed:
     * the claim the commit is fenced by is [JooqLookupJobStore.claimNext]'s to
     * issue, so the suite works on genuine claims.
     */
    private fun admittedAndClaimed(owner: LookupOwnerId, request: LookupRequest): Attempt {
        val created = jobStore.submit(owner, "gh166-" + UUID.randomUUID(), request) as SubmitJobResult.Created
        val claim = requireNotNull(jobStore.claimNext(Instant.now())) {
            "the job this test just admitted was not the one claimed"
        }
        assertEquals(created.job.id, claim.jobId)
        return Attempt(jobId = created.job.id, claim = claim)
    }

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(fixtureText(fixturePath), CardContent::class.java)

    private fun fixtureText(fixturePath: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(fixturePath)) {
            "$fixturePath is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun countRows(table: String): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table", Int::class.java))

    /** The sample count of one boundary timer under its fixed outcome (and code) label. */
    private fun timerCount(registry: SimpleMeterRegistry, metric: String, outcome: String, code: String? = null): Long =
        if (code == null) {
            registry.timer(metric, LookupTelemetry.TAG_OUTCOME, outcome).count()
        } else {
            registry.timer(metric, LookupTelemetry.TAG_OUTCOME, outcome, LookupTelemetry.TAG_CODE, code).count()
        }

    private fun historyRows(): List<HistoryRow> =
        jdbc.query(
            "SELECT id, card_id, phrase, source_language, outcome FROM lookup_history ORDER BY id",
            HISTORY_ROW_MAPPER,
        )

    private fun cardRow(id: UUID): CardRow =
        jdbc.query(
            "SELECT origin, provider, model, prompt_version FROM card_documents WHERE id = ?",
            CARD_ROW_MAPPER,
            id,
        ).single()

    private fun jobRow(id: UUID): JobRow =
        jdbc.query(
            "SELECT status, lease_token FROM lookup_jobs WHERE id = ?",
            JOB_ROW_MAPPER,
            id,
        ).single()

    private fun rawEvents(jobId: UUID): List<RawEvent> =
        jdbc.query(
            "SELECT seq, event_type, payload FROM lookup_job_events WHERE job_id = ? ORDER BY seq",
            EVENT_ROW_MAPPER,
            jobId,
        )

    /** The fixed `phase` of a stored §5 progress frame. */
    private fun phaseOf(event: RawEvent): String =
        DomainJson.readDocument(event.payload).path("phase").asText()

    /** The admitted job and the genuine claim it was taken with. */
    private data class Attempt(
        val jobId: UUID,
        val claim: JobClaim,
    )

    /** One stored attempt, as V4 and V12's columns hold it. */
    private data class HistoryRow(
        val id: Long,
        val cardId: UUID?,
        val phrase: String,
        val sourceLanguage: String,
        val outcome: String,
    )

    /** One stored card, as V1's columns hold it. */
    private data class CardRow(
        val origin: String,
        val provider: String?,
        val model: String?,
        val promptVersion: String?,
    )

    /** One stored job, as V8's columns hold it. */
    private data class JobRow(
        val status: String,
        val leaseToken: UUID?,
    )

    /** One stored event, as V8's columns hold it. */
    private data class RawEvent(val sequence: Long, val eventType: String, val payload: String)

    /**
     * The recording adapter: counts every call and records, at each one, the
     * real Spring transaction state — [TransactionSynchronizationManager]'s
     * own reading, the same check the suite's positive control runs.
     */
    private class RecordingKnowledgeProvider(
        private val delegate: KnowledgeGenerationProvider,
    ) : KnowledgeGenerationProvider {

        var calls: Int = 0
            private set

        val transactionStates: MutableList<Boolean> = mutableListOf()

        override fun generate(
            request: KnowledgeGenerationRequest,
            onPreview: (LookupPreview) -> Unit,
        ): KnowledgeGenerationResult {
            calls += 1
            transactionStates += TransactionSynchronizationManager.isActualTransactionActive()
            return delegate.generate(request, onPreview)
        }
    }

    /** An adapter that answers exactly its script. */
    private class ScriptedProvider(
        private val answer: () -> KnowledgeGenerationResult,
    ) : KnowledgeGenerationProvider {
        override fun generate(
            request: KnowledgeGenerationRequest,
            onPreview: (LookupPreview) -> Unit,
        ): KnowledgeGenerationResult = answer()
    }

    /** The provider outage: an adapter that never answers. */
    private object FailingProvider : KnowledgeGenerationProvider {
        override fun generate(
            request: KnowledgeGenerationRequest,
            onPreview: (LookupPreview) -> Unit,
        ): KnowledgeGenerationResult = throw IllegalStateException("provider outage")
    }

    /** The provenance the scripted fakes' generations carry. */
    private object GenerationProvenanceFixture {
        val PROVENANCE = GeneratedProvenance("fixture", "deterministic-fake-1", "prompt-v1")
    }

    /**
     * GH-348: the real ledger wrapped so every fenced `append` is refused by
     * storage with Spring's `DataAccessResourceFailureException` — the shape
     * [GenerationPipeline] catches as a refused stage append — while every
     * other ledger method delegates untouched.
     */
    private class RefusingAppendJobStore(
        private val delegate: LookupJobStore,
    ) : LookupJobStore {

        var appends: Int = 0
            private set

        override fun submit(owner: LookupOwnerId, key: String, request: LookupRequest, accountPrincipal: UUID?): SubmitJobResult =
            delegate.submit(owner, key, request, accountPrincipal)

        override fun claimNext(now: Instant): JobClaim? =
            delegate.claimNext(now)

        override fun readAdmittedWork(jobId: UUID): JobWork? =
            delegate.readAdmittedWork(jobId)

        override fun append(claim: JobClaim, event: LookupJobEventData): AppendEventResult {
            appends += 1
            throw DataAccessResourceFailureException("storage refused the append")
        }

        override fun findJob(jobId: UUID): LookupJob? = delegate.findJob(jobId)

        override fun findReplay(owner: LookupOwnerId, key: String, request: LookupRequest): LookupJob? =
            delegate.findReplay(owner, key, request)

        override fun readEvents(jobId: UUID, after: Long): List<LookupJobEvent> =
            delegate.readEvents(jobId, after)
    }

    /**
     * Returns the stored card on the first probe, then deletes it so the
     * pipeline's re-probe sees the miss the race would produce.
     */
    private class VanishingAfterFirstProbe(
        private val delegate: CardStore,
        private val jdbc: JdbcTemplate,
    ) : CardStore {

        private var probes = 0

        override fun findCard(key: LookupKey): Card? {
            val card = delegate.findCard(key)
            probes += 1
            if (probes == 1 && card != null) {
                jdbc.update(
                    "DELETE FROM card_documents WHERE source_language = ? AND normalized_phrase = ?",
                    key.sourceLanguage.wireValue,
                    key.normalizedPhrase,
                )
            }
            return card
        }

        override fun recordStoredLookup(key: LookupKey, submittedPhrase: String, lookedUpAt: Instant): Card? =
            delegate.recordStoredLookup(key, submittedPhrase, lookedUpAt)

        override fun insertGeneratedCard(submission: GeneratedCard): Card =
            delegate.insertGeneratedCard(submission)
    }
}