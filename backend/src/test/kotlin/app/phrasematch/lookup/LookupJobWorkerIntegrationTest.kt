package app.phrasematch.lookup

import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.provider.KnowledgeGenerationProvider
import app.phrasematch.provider.KnowledgeGenerationRequest
import app.phrasematch.provider.KnowledgeGenerationResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.JooqJobResultCommit
import app.phrasematch.storage.JooqLookupJobStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-169: the bounded in-process job worker on real PostgreSQL — [LookupJobWorker]
 * driving `docs/plan/mvp-lookup-job-contract.md` §7's claim loop against the
 * production context's real [JooqLookupJobStore], [app.phrasematch.storage.JooqGenerationQuota],
 * [app.phrasematch.storage.JdbcCardStore] and [JooqJobResultCommit], with a controlled
 * provider standing in for the generation pipeline so the provider-call count and the
 * moment a dispatch is recorded are directly observable.
 *
 * The suite runs against the production Spring context on the pinned Testcontainers
 * image of #146 ([POSTGRES_TEST_IMAGE]), the same shape as
 * [GenerationPipelineIntegrationTest], and each test truncates every table the worker
 * and its pipeline write. Jobs are admitted through the real ledger and claimed by the
 * worker's own `claimNext`, so the claims the commit is fenced by are genuine; §7's
 * lease sweep — worker scheduling, a separate ticket — runs as the re-queue statement
 * it settles the row with. The claimed job reaches the pipeline through the
 * [PipelineJobProcessor] Spring itself wires, whose admission record comes from
 * [LookupJobStore.readAdmittedWork], so these tests run the production adapter rather
 * than a stand-in for it. No SSE subscription is involved — the worker holds none —
 * and the one reader AC1 attaches is a cancellable cursor read of the job's own log:
 * what a disconnected subscriber cannot do is proved by cancelling that reader while
 * the provider is still blocked and watching the worker finish the job with exactly
 * the calls the contract allows.
 *
 * What it proves, against the ticket's acceptance criteria:
 *
 * - AC1 — a job dispatched while its provider is gated, whose watching reader has
 *   received the job's `generating` frame and is then cancelled and joined while the
 *   provider is still blocked, keeps running on the worker's own thread: releasing the
 *   gate (the provider answering, not a subscriber signal) lets it commit one terminal
 *   result with **exactly one provider call**;
 * - AC2 — restarting the worker after a terminal commit — while the committing attempt
 *   is parked immediately after its real commit returned, before it has acked anything
 *   — finds the completed job no longer claimable and makes **zero** additional provider
 *   calls, leaving exactly one terminal event and one committed result (§7 row 5);
 * - AC3 — restarting the worker after a dispatch whose outcome is unknown does **not**
 *   re-dispatch: it commits §7 row 3's terminal `provider_uncertain` with **zero**
 *   additional provider calls (one for the whole job, the abandoned one);
 * - and §7 row 2 — a claim that died before any dispatch (no dispatch record) is
 *   re-dispatched exactly once on the next claim and completes.
 *
 * The dispatch marker is the job's own §5 log: [GenerationPipeline] appends the
 * `generating` frame before it dispatches, so a log already holding it means a prior
 * claim dispatched but recorded no outcome — the state §7 row 3 is about. Every
 * assertion reads V1/V4/V8/V12 columns through JDBC, never through a seam under test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class LookupJobWorkerIntegrationTest {

    @Autowired private lateinit var jobStore: JooqLookupJobStore

    @Autowired private lateinit var commit: JooqJobResultCommit

    @Autowired private lateinit var cards: CardStore

    @Autowired private lateinit var quota: GenerationQuota

    @Autowired private lateinit var jdbc: JdbcTemplate

    companion object {
        private const val POSTGRES_SERVICE_PORT = 5432

        /** A content whose canonical key no seed holds, so the stored probe misses and generation runs. */
        private const val GENERATED_FIXTURE = "contract/fixtures/fake/make-mountain.json"

        /** The provenance every generated provider answer in this suite carries. */
        private val PROVENANCE = GeneratedProvenance("fixture", "deterministic-fake-1", "prompt-v1")

        private val TERMINAL_EVENT_TYPES = setOf("complete", "lookup_error")

        private val JOB_ROW_MAPPER: RowMapper<JobRow> = RowMapper { rs, _ ->
            JobRow(status = rs.getString("status"), attempt = rs.getInt("attempt"))
        }

        private val EVENT_ROW_MAPPER: RowMapper<RawEvent> = RowMapper { rs, _ ->
            RawEvent(sequence = rs.getLong("seq"), eventType = rs.getString("event_type"), payload = rs.getString("payload"))
        }

        private val HISTORY_ROW_MAPPER: RowMapper<HistoryRow> = RowMapper { rs, _ ->
            HistoryRow(outcome = rs.getString("outcome"), cardId = rs.getObject("card_id", UUID::class.java))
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
    fun clearEverythingTheWorkerWrites() {
        jdbc.execute(
            "TRUNCATE TABLE card_documents, lookup_history, lookup_jobs, lookup_job_events, generation_quota_reservations RESTART IDENTITY CASCADE",
        )
    }

    // ------------------------------------------------------------------ AC1

    /**
     * AC1 and the ticket's first example: a subscriber stops while the fixture
     * provider is gated. The worker dispatched on its own thread and is parked in the
     * gated provider; a separate reader thread follows the job's durable log through
     * [LookupJobStore.readEvents] — the same cursor read a watching client rides — and
     * receives the job's `generating` frame. That reader is then cancelled and joined
     * **while the provider is still blocked**, which is the disconnect: it is a real
     * reader going away, not a comment about one, and the job is still `running` with
     * one provider call in flight when it stops. Releasing the provider afterwards (the
     * answer, not a subscriber event) completes the lookup. The independence is the
     * point: the worker owns its execution, so a disconnected subscriber cannot end the
     * lookup or duplicate its call.
     */
    @Test
    fun disconnectedSubscriberJobCompletesWithOneProviderCall() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val jobId = admitJob(owner, request)
        val provider = ControlledGenerationProvider(content, Mode.GATED)
        val worker = workerFor(provider)
        val reader = LedgerReader(jobStore, jobId).apply { start() }
        val workerThread = Thread { worker.runOnce() }.apply { name = "worker-run"; isDaemon = true; start() }

        assertTrue(reader.generatingFrameSeen.await(30, TimeUnit.SECONDS)) {
            "AC1: the watching reader received the job's generating frame"
        }
        assertTrue(provider.enteredLatch.await(30, TimeUnit.SECONDS)) {
            "AC1: the worker dispatched and the provider is gated mid-call"
        }
        assertTrue(reader.framesSeen.get() >= 2) {
            "AC1: the reader followed this job's own log from its accepted frame on, got ${reader.framesSeen.get()}"
        }

        // The subscriber goes away here, with the provider still parked: the reader is
        // cancelled and joined before anything could answer, so the disconnect cannot be
        // what finished the job.
        reader.disconnect()
        assertTrue(reader.disconnected.get()) { "AC1: the reader was cancelled and its thread joined" }
        assertEquals("running", jobRow(jobId).status) { "AC1: the job is still running when its reader goes away" }
        assertEquals(1, provider.calls.get()) { "AC1: the provider is still the only thing holding the job open" }
        assertEquals(0, terminalCount(jobId)) { "AC1: no terminal frame exists yet at the disconnect" }

        provider.release()
        workerThread.join(30_000)
        assertFalse(workerThread.isAlive) { "AC1: the worker completed on its own once the provider answered" }

        assertEquals(1, provider.calls.get()) { "AC1: exactly one provider call, whatever the subscriber did" }
        assertEquals("completed", jobRow(jobId).status) { "AC1: the job reached its terminal result" }
        assertEquals(1, terminalCount(jobId)) { "AC1: exactly one terminal event" }
        assertEquals("complete", rawEvents(jobId).last().eventType)
        assertEquals(1, historyRows().size) { "AC1: the terminal result committed exactly one history row" }
        assertEquals("completed", historyRows().single().outcome)
    }

    // ------------------------------------------------------------------ AC2

    /**
     * AC2 and §7 row 5 — "after the database commit, nothing to repair": the first
     * attempt commits and is then parked by a gate placed **immediately after the real
     * [JooqJobResultCommit] returns**, which is §7 row 5's "the worker may have died
     * before acking". A fresh worker restarted inside that window finds the terminal job
     * no longer claimable, makes zero additional provider calls, and leaves exactly one
     * terminal event and one committed result.
     */
    @Test
    fun restartAfterCommitKeepsOneTerminalEventAndResult() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val jobId = admitJob(owner, request)

        val firstProvider = ControlledGenerationProvider(content, Mode.IMMEDIATE)
        val afterCommit = AfterCommitGate(processorFor(firstProvider))
        val attemptOne = Thread { LookupJobWorker(jobStore, commit, afterCommit, Clock.systemUTC()).runOnce() }
            .apply { name = "attempt-one"; isDaemon = true; start() }

        assertTrue(afterCommit.committed.await(30, TimeUnit.SECONDS)) {
            "AC2: the first attempt's real commit returned"
        }
        assertEquals(1, firstProvider.calls.get())

        // Restart while attempt one is parked between its commit and its ack, with a
        // provider that records any re-dispatch — it must stay unused.
        val restartProvider = ControlledGenerationProvider(content, Mode.IMMEDIATE)
        assertFalse(workerFor(restartProvider).runOnce()) {
            "AC2: a completed job is not claimable again, so the restart finds nothing to do"
        }
        assertEquals(0, restartProvider.calls.get()) { "AC2: zero additional provider calls after the commit" }

        assertEquals(1, terminalCount(jobId)) { "AC2: still exactly one terminal event" }
        assertEquals("complete", rawEvents(jobId).last().eventType)
        assertEquals("completed", jobRow(jobId).status) { "AC2: the committed result is unchanged" }
        assertEquals(1, historyRows().size) { "AC2: one committed result, one history row" }
        assertEquals(1, countRows("card_documents"))

        afterCommit.release()
        attemptOne.join(30_000)
        assertFalse(attemptOne.isAlive) { "AC2: the parked attempt finishes once its gate opens" }
    }

    // ------------------------------------------------------------------ AC3

    /**
     * AC3 and §7 row 3 — a dispatch with an unknown outcome after worker death. The
     * first attempt dispatches once and is abandoned in the provider, leaving the job
     * `running` with a recorded dispatch and no outcome; §7's sweep re-queues it (the
     * only statement run as raw SQL). The restarted worker sees the dispatch on the
     * record and does **not** re-dispatch — the provider is called once for the whole
     * job — and commits the contract's terminal `provider_uncertain`.
     *
     * What is under test is the settled decision — one dispatch, then
     * `provider_uncertain` with no redispatch — reached through the re-queue §7's
     * sweep writes. The sweep itself, and the dispatch/outcome record it reads, are a
     * separate ticket that has not landed: while [LookupJobStore.claimNext] is the
     * worker's only entry, an expired `running` row is unreachable and a job already
     * at its two-claim budget cannot be re-claimed at all, so the expired-claim
     * recovery §7 row 3 describes — including its final-claim case — stays untested
     * here until that dependency lands.
     */
    @Test
    fun unknownDispatchFailsAsProviderUncertainWithoutRedispatch() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val jobId = admitJob(owner, request)
        val provider = ControlledGenerationProvider(content, Mode.ABANDON)
        val processor = processorFor(provider)

        val firstAttempt = LookupJobWorker(jobStore, commit, processor, Clock.systemUTC())
        Thread { firstAttempt.runOnce() }.apply { name = "attempt-one"; isDaemon = true; start() }

        assertTrue(provider.enteredLatch.await(30, TimeUnit.SECONDS)) { "AC3: attempt one dispatched into the provider" }
        assertEquals(1, provider.calls.get()) { "§7: the first attempt dispatched exactly once" }

        // Attempt one died after the dispatch with an unknown outcome; the sweep re-queues it.
        requeueAfterExpiredLease(jobId)

        val restarted = LookupJobWorker(jobStore, commit, processor, Clock.systemUTC())
        assertTrue(restarted.runOnce()) { "AC3: the restarted worker claims the re-queued job" }
        assertEquals(1, provider.calls.get()) { "AC3: the unknown-outcome restart re-dispatches the provider zero times" }

        assertEquals("failed", jobRow(jobId).status) { "AC3: the job is driven terminal" }
        val events = rawEvents(jobId)
        assertEquals(1, events.count { it.eventType in TERMINAL_EVENT_TYPES }) { "AC3: exactly one terminal frame" }
        assertEquals("lookup_error", events.last().eventType)

        val replayed = jobStore.readEvents(jobId, events.last().sequence - 1).single()
        assertEquals(LookupJobEventKind.LOOKUP_ERROR, replayed.kind)
        val payload = DomainJson.readDocument(replayed.payload)
        assertEquals("provider_uncertain", payload.path("code").asText()) {
            "AC3: §7 row 3's provider_uncertain terminal frame"
        }
        assertEquals(true, payload.path("retryable").booleanValue()) {
            "§7 row 3: the client resubmits with a new key, so the frame is retryable"
        }

        val row = historyRows().single()
        assertEquals("provider_uncertain", row.outcome) { "AC3: the history outcome is the terminal code" }
        assertNull(row.cardId) { "AC3: an unknown-outcome job has no card to point at" }
        assertEquals(0, countRows("card_documents")) { "AC3: no knowledge was filed" }
    }

    // ------------------------------------------------ §7 row 2: restart before dispatch

    /**
     * The restart before any dispatch (§7 row 2): a claim taken and then lost before a
     * provider call leaves the job `running` with a dispatch budget left and no dispatch
     * record; the sweep re-queues it and the next claim finds the log holds only
     * `accepted`, so it dispatches exactly once and completes — the re-dispatch the
     * contract allows when nothing was ever dispatched.
     */
    @Test
    fun restartBeforeDispatchDispatchesOnceAndCommits() {
        val content = contentOf(GENERATED_FIXTURE)
        val owner = LookupOwnerId(UUID.randomUUID())
        val request = LookupRequest(content.source.phrase, SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))
        val jobId = admitJob(owner, request)

        // A claim taken, then the worker died before the dispatch: no stage frame exists yet.
        val firstClaim = requireNotNull(jobStore.claimNext(Clock.systemUTC().instant())) {
            "the job this test just admitted was not the one claimed"
        }
        assertEquals(jobId, firstClaim.jobId)
        assertEquals(1, firstClaim.attempt)

        requeueAfterExpiredLease(jobId)

        val provider = ControlledGenerationProvider(content, Mode.IMMEDIATE)
        assertTrue(workerFor(provider).runOnce()) { "§7 row 2: the next claim re-drives the job" }

        assertEquals(1, provider.calls.get()) { "§7 row 2: exactly one dispatch after a pre-dispatch restart" }
        assertEquals(2, jobRow(jobId).attempt) { "the re-dispatch spends the job's second and last claim" }
        assertEquals("completed", jobRow(jobId).status)
        assertEquals(1, terminalCount(jobId)) { "the redispatched job reaches exactly one terminal frame" }
        assertEquals("complete", rawEvents(jobId).last().eventType)
    }

    // ---------------------------------------------------------------------- helpers

    /** The worker under test: one pass over [provider]'s pipeline, on the system clock. */
    private fun workerFor(provider: KnowledgeGenerationProvider): LookupJobWorker =
        LookupJobWorker(jobStore, commit, processorFor(provider), Clock.systemUTC())

    /**
     * The processing port for this suite's job: the production [PipelineJobProcessor]
     * Spring wires, over a [GenerationPipeline] driven by [provider]. The claimed job's
     * admission record therefore arrives the way it does in production — read back
     * through [LookupJobStore.readAdmittedWork] from the row the worker just fenced —
     * rather than as a request this test hands over.
     */
    private fun processorFor(provider: KnowledgeGenerationProvider): JobProcessor =
        PipelineJobProcessor(
            GenerationPipeline(
                cards,
                quota,
                provider,
                commit,
                jobStore,
                Clock.systemUTC(),
                { System.nanoTime() },
            ),
            jobStore,
        )

    /** A job admitted under [owner] and a fresh key through the real ledger; returns its id. */
    private fun admitJob(owner: LookupOwnerId, request: LookupRequest): UUID {
        val created = jobStore.submit(owner, "gh169-" + UUID.randomUUID(), request) as SubmitJobResult.Created
        return created.job.id
    }

    /** §7's lease sweep's re-queue, run as the statement it settles the row with. */
    private fun requeueAfterExpiredLease(jobId: UUID) {
        jdbc.update(
            "UPDATE lookup_jobs SET status = 'queued', lease_token = NULL, lease_expires_at = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
            jobId,
        )
    }

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(fixtureText(fixturePath), CardContent::class.java)

    private fun fixtureText(fixturePath: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(fixturePath)) {
            "$fixturePath is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun countRows(table: String): Int = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table", Int::class.java))

    private fun jobRow(id: UUID): JobRow = jdbc.query("SELECT status, attempt FROM lookup_jobs WHERE id = ?", JOB_ROW_MAPPER, id).single()

    private fun rawEvents(jobId: UUID): List<RawEvent> =
        jdbc.query("SELECT seq, event_type, payload FROM lookup_job_events WHERE job_id = ? ORDER BY seq", EVENT_ROW_MAPPER, jobId)

    private fun historyRows(): List<HistoryRow> =
        jdbc.query("SELECT outcome, card_id FROM lookup_history ORDER BY id", HISTORY_ROW_MAPPER)

    private fun terminalCount(jobId: UUID): Int = rawEvents(jobId).count { it.eventType in TERMINAL_EVENT_TYPES }

    /**
     * AC1's watching subscriber, in the only form this worker can see at all: a
     * cancellable cursor read of [jobId]'s durable log through the same
     * [LookupJobStore.readEvents] the job routes replay over. It follows the log from
     * the cursor 0 read, counting every frame it receives and signalling the first
     * `generating` progress frame, until [disconnect] stops it and joins its thread —
     * so the disconnect AC1 asserts is a reader that was watching and went away,
     * cancelled while the provider was still blocked.
     */
    private class LedgerReader(private val store: LookupJobStore, private val jobId: UUID) {

        /** Every frame this reader has received, so the test can prove it was really watching. */
        val framesSeen = AtomicInteger(0)

        /** Counts down the first time this reader receives the job's `generating` progress frame. */
        val generatingFrameSeen = CountDownLatch(1)

        /** True once [disconnect] has stopped the read and joined the thread that ran it. */
        val disconnected = AtomicBoolean(false)

        @Volatile
        private var stopped = false

        private var reader: Thread? = null

        /** Starts the read on its own daemon thread; it runs until [disconnect] stops it. */
        fun start() {
            reader = Thread {
                var cursor = 0L
                while (!stopped) {
                    for (event in store.readEvents(jobId, cursor)) {
                        cursor = event.sequence
                        framesSeen.incrementAndGet()
                        if (event.kind == LookupJobEventKind.PROGRESS && event.payload.contains(GENERATING_FRAME_MARKER)) {
                            generatingFrameSeen.countDown()
                        }
                    }
                    Thread.sleep(POLL_MILLIS)
                }
            }.apply { name = "ledger-reader"; isDaemon = true; start() }
        }

        /** The subscriber going away: stop the read, join its thread, and report whether that completed. */
        fun disconnect() {
            stopped = true
            val thread = reader ?: return
            thread.join(THREAD_JOIN_MILLIS)
            disconnected.set(!thread.isAlive)
        }

        private companion object {
            /** §5's pre-dispatch progress frame, recognised by its fixed `phase` member. */
            private const val GENERATING_FRAME_MARKER = "\"phase\":\"generating\""

            private const val POLL_MILLIS = 20L
            private const val THREAD_JOIN_MILLIS = 30_000L
        }
    }

    /**
     * A processing port that parks the worker immediately after the real commit its
     * delegate runs through has returned: §7 row 5's "the worker may have died before
     * acking", turned into a gate. [committed] counts down as soon as the delegate
     * answers, [process] then blocks until [release] opens it.
     */
    private class AfterCommitGate(private val delegate: JobProcessor) : JobProcessor {

        /** Counts down once the delegate — the real ledger, quota and commit path — has returned. */
        val committed = CountDownLatch(1)

        private val ackGate = CountDownLatch(1)

        override fun process(claim: JobClaim): JobExecutionOutcome {
            val outcome = delegate.process(claim)
            committed.countDown()
            ackGate.await(30, TimeUnit.SECONDS)
            return outcome
        }

        /** Opens the gate so the parked attempt can finish. */
        fun release() {
            ackGate.countDown()
        }
    }

    /** How the controlled provider behaves when the pipeline dispatches to it. */
    private enum class Mode { IMMEDIATE, GATED, ABANDON }

    /**
     * The controlled provider: counts every call, signals its entry latch as soon as a
     * call begins (so the test can observe the moment a dispatch is in flight, after the
     * pipeline has appended §5's `generating` frame), and then either answers at once,
     * blocks until [release] (the gated provider AC1 opens), or blocks until its own
     * timeout (the abandoned provider AC3 never answers — its worker is left parked).
     */
    private class ControlledGenerationProvider(
        private val content: CardContent,
        private val mode: Mode,
    ) : KnowledgeGenerationProvider {

        val calls = AtomicInteger(0)
        val enteredLatch = CountDownLatch(1)
        private val releaseLatch = CountDownLatch(1)

        override fun generate(
            request: KnowledgeGenerationRequest,
            onPreview: (app.phrasematch.domain.LookupPreview) -> Unit,
        ): KnowledgeGenerationResult {
            calls.incrementAndGet()
            enteredLatch.countDown()
            when (mode) {
                Mode.IMMEDIATE -> Unit
                Mode.GATED -> releaseLatch.await(30, TimeUnit.SECONDS)
                Mode.ABANDON -> releaseLatch.await(30, TimeUnit.SECONDS) // never released: this worker is abandoned
            }
            return KnowledgeGenerationResult.Generated(content, PROVENANCE)
        }

        fun release() {
            releaseLatch.countDown()
        }
    }

    private data class JobRow(val status: String, val attempt: Int)

    private data class RawEvent(val sequence: Long, val eventType: String, val payload: String)

    private data class HistoryRow(val outcome: String, val cardId: UUID?)
}
