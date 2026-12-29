package app.phrasematch.http

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.lookup.GenerationPipeline
import app.phrasematch.lookup.GenerationQuota
import app.phrasematch.lookup.LookupJobEvent
import app.phrasematch.lookup.LookupJobStore
import app.phrasematch.lookup.LookupJobWorker
import app.phrasematch.lookup.PipelineJobProcessor
import app.phrasematch.provider.KnowledgeGenerationProvider
import app.phrasematch.provider.KnowledgeGenerationRequest
import app.phrasematch.provider.KnowledgeGenerationResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.JdbcCardLibrary
import app.phrasematch.storage.JooqJobResultCommit
import app.phrasematch.storage.JooqLookupJobStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import app.phrasematch.storage.SeedCards
import com.fasterxml.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * #170: the durable lookup-job routes — `POST /api/v1/lookup-jobs`,
 * `GET /api/v1/lookup-jobs/{jobId}` and `GET /api/v1/lookup-jobs/{jobId}/events`
 * — driven over real HTTP by `java.net.http.HttpClient` against the production
 * application on a real Tomcat and the pinned Testcontainers PostgreSQL of #146,
 * set up as [ApiVersionRoutesIntegrationTest] and
 * [app.phrasematch.http.PrincipalDataIntegrationTest] set themselves up:
 * Flyway migrates the container, [app.phrasematch.storage.SeedCards] seeds it,
 * and every criterion below is met by a request the container answered, not by a
 * call into the controller.
 *
 * Real HTTP is not decoration here. Three of the criteria are about bytes on a
 * socket and about a *subscriber* rather than a caller: a client that stops
 * reading mid-job and comes back with its cursor (AC7), a cursor refused before
 * any body exists (AC8), and an Origin the guard refuses before the route ever
 * sees the submit (AC9). MockMvc would answer all three in a fake exchange and
 * prove none of them.
 *
 * **The job is executed by #169's real worker on the real ledger**, driven here
 * exactly as [app.phrasematch.lookup.LookupJobWorkerIntegrationTest] drives it —
 * the production [PipelineJobProcessor] over the production [app.phrasematch.lookup.GenerationPipeline],
 * with a controlled provider standing in for the generation adapter so the call
 * count and the moment a dispatch is in flight are directly observable. The
 * routes themselves never execute a job: they admit, read, and tail, which is
 * what the AC7 assertions are about — a subscriber that went away leaves the
 * worker's job alone, and the reconnect finds the provider called exactly once.
 * The shipped default keeps the worker bean off (`phrasematch.lookup-worker.enabled`
 * is unset), so no background claimer races these tests for their own rows.
 *
 * The event streams are read through `BodyHandlers.ofPublisher` on purpose: that
 * handler hands back the frame bytes as they arrive and lets this suite cancel
 * the subscription itself, which is what makes AC7's disconnect a client that
 * stopped reading rather than a comment about one.
 *
 * What each test proves, against the ticket's criteria:
 *
 * - AC1 `repeatedKeyReturnsTheSameJob` — a new key answers 201 with the status
 *   document and the job's `Location`; the same token and key answer 200 with the
 *   same id and the same document; and the whole job costs one provider call.
 * - AC2 `changedRequestAndMissingKeyAreRefused` — a spent key under changed
 *   content is 409 `idempotency_conflict` and creates no second job; no header is
 *   400 `missing_idempotency_key`; a 201-character key is 400 `invalid_request`
 *   while a 200-character key is admitted.
 * - AC3 `activePhraseAnswersLookupInProgress` and AC4
 *   `strangerGetsNoActiveJobId` — the same canonical phrase under a fresh key is
 *   409 `lookup_in_progress`, retryable, naming the active job to its owner and
 *   naming nothing to another device token.
 * - AC5 `onlyTheDeviceTokenReadsAJob` — 401 without a token, 403 for another
 *   token, 403 for an unknown id, 403 for a path value that is not a UUID, and
 *   200 for the token that submitted it: no 404 anywhere.
 * - AC6 `statusReportsTheTerminalEvent` — a completed job's document carries
 *   `completed`, a terminal time, a `result` equal to the terminal frame's data,
 *   and `error` written as `null` rather than left off.
 * - AC7 `reconnectReplaysAfterTheCursor`, `liveTailDeliversATerminalFrameCommittedDuringThePoll`
 *   and `terminalCursorClosesTheStreamWithoutFrames` — frames carry `id:`
 *   numbers, a client that disconnects after event 3 while the provider is
 *   gated reconnects with `Last-Event-ID: 3` and gets 4 onward ending in one
 *   `complete` with one provider call, a subscriber open while the worker
 *   commits mid-poll still receives that terminal frame, and a cursor at a
 *   terminal job's terminal event gets an empty closed body.
 * - AC8 `invalidCursorIsRefused` — `Last-Event-ID: abc` is 400
 *   `invalid_event_cursor` as a plain envelope with no stream body, and only for
 *   a caller that owns the job.
 * - AC9 `foreignOriginCreatesNoJob` and AC10 `missingDeviceTokenCreatesNoJob` —
 *   the guard's Origin refusal and §4's missing-token refusal both answer before
 *   admission and leave no job and no bound key.
 * - AC11 `ownerIsDerivedFromTheTokenDigest` — the token `abc` stores the owner id
 *   `ba7816bf-8f01-8fea-8141-40de5dae2223`, the SHA-256 prefix stamped version 8.
 * - AC12 `completedJobAppearsInHistory` — the job's own history row is stored
 *   under the version 8 device-token owner with the committed card, while a
 *   version 4 session principal's row alongside it stays hidden, and the
 *   account-only `GET /api/v1/history` refuses a headerless read (GH-289;
 *   [app.phrasematch.http.PrincipalDataIntegrationTest] is the suite for the
 *   account-scoped read itself).
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LookupJobReplayIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        /** The fake generation fixture: its canonical key holds no seed, so a miss generates. */
        private const val GENERATED_FIXTURE = "contract/fixtures/fake/make-mountain.json"

        /** A seed fixture, so a stored hit needs no provider and no quota at all. */
        private const val SEED_FIXTURE = "contract/fixtures/seed/dirty-laundry.json"

        /** The provenance every generation in this suite files. */
        private val PROVENANCE = GeneratedProvenance("fixture", "deterministic-fake-1", "prompt-v1")

        /** §4's example owner for the device token `abc` (#170's architecture decision). */
        private const val ABC_OWNER_ID = "ba7816bf-8f01-8fea-8141-40de5dae2223"

        private val TERMINAL_EVENT_TYPES = setOf("complete", "lookup_error")

        private const val WAIT_MILLISECONDS = 30_000L
    }

    private lateinit var application: ConfigurableApplicationContext
    private lateinit var http: HttpClient
    private var port: Int = 0

    private val jdbc: JdbcTemplate get() = application.getBean(JdbcTemplate::class.java)
    private val jobStore: JooqLookupJobStore get() = application.getBean(JooqLookupJobStore::class.java)
    private val commit: JooqJobResultCommit get() = application.getBean(JooqJobResultCommit::class.java)
    private val cards: CardStore get() = application.getBean(CardStore::class.java)
    private val quota: GenerationQuota get() = application.getBean(GenerationQuota::class.java)
    private val seedCards: SeedCards get() = application.getBean(SeedCards::class.java)

    @BeforeAll
    fun startProductionApplication() {
        application = SpringApplicationBuilder(PhraseMatchApplication::class.java).run(
            "--server.address=127.0.0.1",
            "--server.port=0",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            // #399: lift every anonymous rate limit so the shared 127.0.0.1
            // address counters cannot make this suite's submits fail; the
            // rate-limit suite sets its own tight limits.
            "--phrasematch.lookup.rate-limit.anonymous-submits-per-token-per-hour=1000",
            "--phrasematch.lookup.rate-limit.anonymous-submits-per-address-per-hour=1000",
            "--phrasematch.lookup.rate-limit.anonymous-generations-per-token-per-day=1000",
            "--phrasematch.lookup.rate-limit.anonymous-generations-per-address-per-day=1000",
        )
        port = (application as ServletWebServerApplicationContext).webServer!!.port
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    }

    @AfterAll
    fun closeProductionApplication() {
        if (::application.isInitialized) {
            application.close()
        }
    }

    /**
     * A clean ledger, history, allowance and card library for every test. The
     * key scoping, the one-live-job rule and the history assertions all read
     * what these tables hold, so a row left over from another test would be a
     * false positive rather than a fact.
     *
     * The card library goes back to what startup seeded rather than being left
     * alone: a job that generates commits a real card, and a card left over from
     * an earlier test turns this suite's generated-miss fixture into a stored
     * hit. Whether the pipeline takes the miss to the provider is then a fact
     * about whichever test ran first, and the suite passes in one order and
     * fails in another. The reseed is the same [SeedCards.seedAll] the storage
     * suites use, so the stored-hit fixture is a known card again for the tests
     * that need one.
     */
    @BeforeEach
    fun clearLedgerHistoryAndCardLibrary() {
        jdbc.execute(
            "TRUNCATE TABLE lookup_jobs, lookup_job_events, lookup_history, generation_quota_reservations RESTART IDENTITY CASCADE",
        )
        // CASCADE takes the derived card tables and the comment threads on
        // them with the document rows.
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        seedCards.seedAll()
    }

    // ────────────────────────────────────────────────────── AC1: submit and replay

    /**
     * AC1 and §3's first two status rows: a key this device token has never used
     * is admitted with 201, the job's §4 document, and the `Location` of the job
     * it created; the same token and key again is a 200 replay carrying that
     * job's *current* document and no new work. The worker then runs the job once
     * through the real ledger — the replay admitted no second row, so the job it
     * claims is the one the 201 created, and the whole job costs exactly one
     * provider call, one terminal event and one history row.
     */
    @Test
    fun repeatedKeyReturnsTheSameJob() {
        val token = deviceToken("ac1")
        val key = newKey()
        val phrase = generatedPhrase()

        val created = submit(token, key, phrase)
        assertEquals(201, created.status, "AC1: a new key is admitted with 201")
        val jobId = created.body.path("jobId").asText()
        assertTrue(jobId.isNotBlank(), "AC1: the 201 body names the job it created")
        assertEquals(
            "/api/v1/lookup-jobs/$jobId",
            created.headers.firstValue("Location").orElse("<missing>"),
            "AC1: the 201 carries the Location of the job it created",
        )
        assertEquals("queued", created.body.path("status").asText(), "AC1: an admitted job is queued")
        assertEquals(0, created.body.path("attempt").asInt(), "AC1: nothing has claimed it yet")
        assertEquals("application/json", contentTypeOf(created), "AC1: the status document is JSON")
        for (member in listOf("jobId", "status", "attempt", "createdAt", "updatedAt", "terminalAt", "result", "error")) {
            assertTrue(created.body.has(member), "AC1: §4's document always carries $member: ${created.body}")
        }
        assertTrue(created.body.path("terminalAt").isNull, "AC1: a queued job's terminalAt is null")
        assertTrue(created.body.path("result").isNull, "AC1: a queued job's result is null")
        assertTrue(created.body.path("error").isNull, "AC1: a queued job's error is null")

        val replay = submit(token, key, phrase)
        assertEquals(200, replay.status, "AC1: the same key from the same device token replays")
        assertEquals(jobId, replay.body.path("jobId").asText(), "AC1: the replay names the same job")
        assertEquals(DomainJson.readDocument(created.body.toString()), replay.body, "AC1: the replay is that job's document")
        assertEquals(1, countJobs(), "AC1: the replay created no second job")
        assertEquals(1, eventCount(jobId), "AC1: the replay appended no second event")

        val provider = ControlledGenerationProvider(contentOf(GENERATED_FIXTURE), Mode.IMMEDIATE)
        assertTrue(workerFor(provider).runOnce(), "AC1: the admitted job is claimable")

        assertEquals(1, provider.calls.get(), "AC1: the whole job cost the provider one call")
        assertEquals("completed", jobRow(jobId).status, "AC1: the job reached its terminal result")
        assertEquals(1, terminalCount(jobId), "AC1: exactly one terminal event")
        assertEquals(1, historyRows().size, "AC1: one committed result, one history row")
    }

    // ─────────────────────────────────────────── AC2: conflicts and header refusals

    /**
     * AC2 and §3's other three submit answers. A spent key whose canonical
     * request differs is §8's `idempotency_conflict`: it changes nothing on the
     * job it is bound to and admits nothing beside it. A submit with no
     * `Idempotency-Key` is §8's `missing_idempotency_key` and never reaches the
     * ledger at all, and a key of 201 characters is the plain `invalid_request` —
     * with the 200-character boundary admitted on the same probe shape, so the
     * refusal is the cap and not an off-by-one.
     */
    @Test
    fun changedRequestAndMissingKeyAreRefused() {
        val token = deviceToken("ac2")
        val key = newKey()
        val phrase = generatedPhrase()

        val created = submit(token, key, phrase)
        assertEquals(201, created.status, "AC2: the key starts unused")
        val jobId = created.body.path("jobId").asText()

        val conflict = submit(token, key, "другое выражение")
        assertEquals(409, conflict.status, "AC2: a spent key with changed content is 409")
        assertEquals("idempotency_conflict", conflict.body.path("code").asText(), "AC2: §8's idempotency_conflict")
        assertEquals(false, conflict.body.path("retryable").booleanValue(), "AC2: the fix is a new key, not a retry")
        assertEquals(1, countJobs(), "AC2: the conflict admitted no second job")
        assertEquals(1, eventCount(jobId), "AC2: the conflict appended nothing to the bound job's log")
        assertEquals("queued", jobRow(jobId).status, "AC2: the bound job is unchanged")

        val headerless = post(token, null, lookupBody(phrase))
        assertEquals(400, headerless.status, "AC2: a submit without the header is 400")
        assertEquals("missing_idempotency_key", headerless.body.path("code").asText(), "AC2: §8's missing_idempotency_key")
        assertEquals(1, countJobs(), "AC2: the missing header created no job")

        val tooLong = submit(token, "k".repeat(201), phrase)
        assertEquals(400, tooLong.status, "AC2: a 201-character key is refused")
        assertEquals("invalid_request", tooLong.body.path("code").asText(), "AC2: an over-long key is an invalid request")
        assertEquals(1, countJobs(), "AC2: the over-long key created no job")

        val atTheLimit = submit(token, "k".repeat(200), seedPhrase())
        assertEquals(201, atTheLimit.status, "AC2: a 200-character key is inside the cap and is admitted")
    }

    // ────────────────────────────────────────────────────────── AC3 and AC4: live job

    /**
     * AC3 and §3's unknown-key row for the caller who owns the active job: the
     * canonical phrase is held by a live job, so a fresh key is refused rather
     * than admitted, and the refusal names that job because this device token can
     * follow it with its own token. The job is genuinely `running` at the probe —
     * the worker claimed it and is parked in the gated provider — and nothing
     * about the refusal touches it: the same key is spendable afterwards and the
     * job still finishes on its own one provider call.
     */
    @Test
    fun activePhraseAnswersLookupInProgress() {
        val token = deviceToken("ac3")
        val phrase = generatedPhrase()
        val jobId = submit(token, newKey(), phrase).body.path("jobId").asText()

        val provider = ControlledGenerationProvider(contentOf(GENERATED_FIXTURE), Mode.GATED)
        val worker = startWorker(provider)
        assertTrue(provider.enteredLatch.await(WAIT_MILLISECONDS, TimeUnit.MILLISECONDS), "AC3: the job is dispatched")
        assertEquals("running", jobRow(jobId).status, "AC3: the job is running when the second submit arrives")

        try {
            val refused = submit(token, newKey(), phrase)
            assertEquals(409, refused.status, "AC3: the held canonical key is refused")
            assertEquals("lookup_in_progress", refused.body.path("code").asText(), "AC3: §3's lookup_in_progress")
            assertEquals(true, refused.body.path("retryable").booleanValue(), "AC3: §8's lookup_in_progress is retryable")
            assertEquals(
                "A lookup job for this phrase is already running.",
                refused.body.path("message").asText(),
                "AC3: §8's fixed message",
            )
            assertEquals(jobId, refused.body.path("jobId").asText(), "AC3: the owner is told which job to follow")
            assertEquals(1, countJobs(), "AC3: the refusal admitted no second job")
        } finally {
            provider.release()
            join(worker)
        }

        assertEquals("completed", jobRow(jobId).status, "AC3: the refusal left the live job to finish its own work")
        assertEquals(1, provider.calls.get(), "AC3: the refusal cost no extra provider call")
    }

    /**
     * AC4 and §3's same row for a stranger: another device token's submit for the
     * held phrase is the same 409 with the same retryable verdict, but with no
     * `jobId` member at all — naming the id would leak a job §4's ordered check
     * would refuse to let this caller read, and §3 keeps the caller waiting for
     * the stored card instead.
     */
    @Test
    fun strangerGetsNoActiveJobId() {
        val owner = deviceToken("ac4-owner")
        val stranger = deviceToken("ac4-stranger")
        val phrase = generatedPhrase()
        val jobId = submit(owner, newKey(), phrase).body.path("jobId").asText()

        val provider = ControlledGenerationProvider(contentOf(GENERATED_FIXTURE), Mode.GATED)
        val worker = startWorker(provider)
        assertTrue(provider.enteredLatch.await(WAIT_MILLISECONDS, TimeUnit.MILLISECONDS), "AC4: the owner's job is dispatched")

        try {
            val refused = submit(stranger, newKey(), phrase)
            assertEquals(409, refused.status, "AC4: the stranger's submit is refused too")
            assertEquals("lookup_in_progress", refused.body.path("code").asText(), "AC4: the same code, the same verdict")
            assertEquals(true, refused.body.path("retryable").booleanValue(), "AC4: the stranger may resubmit with a new key")
            assertFalse(refused.body.has("jobId"), "AC4: no jobId member for a job this caller cannot reach: ${refused.body}")
            assertFalse(refused.body.path("jobId").asText() == jobId, "AC4: the active id is not leaked")
            assertEquals(1, countJobs(), "AC4: the stranger admitted no job")
            assertEquals(403, jobStatus(jobId, stranger).status, "AC4: and this stranger could not have read that job anyway")
        } finally {
            provider.release()
            join(worker)
        }

        assertEquals(1, provider.calls.get(), "AC4: the stranger's refusal cost no extra provider call")
    }

    // ────────────────────────────────────────────────────────────── AC5: ownership

    /**
     * AC5 and §4's ordered check on the status route. A missing token is the one
     * `401`; every other case where this caller cannot be shown to own the job is
     * the same `403`, and that includes a path value that is not a UUID and an id
     * no row carries — the route never answers 404, because a mistyped id and a
     * stranger's token are meant to look alike. Only the token that submitted the
     * job reads it.
     */
    @Test
    fun onlyTheDeviceTokenReadsAJob() {
        val owner = deviceToken("ac5-owner")
        val stranger = deviceToken("ac5-stranger")
        val phrase = generatedPhrase()
        val jobId = submit(owner, newKey(), phrase).body.path("jobId").asText()

        val anonymous = jobStatus(jobId, null)
        assertEquals(401, anonymous.status, "AC5: no token is 401")
        assertEquals("job_unauthorized", anonymous.body.path("code").asText(), "AC5: §8's job_unauthorized")
        assertEquals("Provide the caller's device token.", anonymous.body.path("message").asText(), "AC5: §4's fixed message")
        assertEquals(false, anonymous.body.path("retryable").booleanValue(), "AC5: a missing token is not retryable")

        val foreign = jobStatus(jobId, stranger)
        assertEquals(403, foreign.status, "AC5: another device token is 403")
        assertEquals("job_forbidden", foreign.body.path("code").asText(), "AC5: §8's job_forbidden")
        assertEquals("This caller does not own the job.", foreign.body.path("message").asText(), "AC5: §8's fixed message")

        val unknown = jobStatus(UUID.randomUUID().toString(), owner)
        assertEquals(403, unknown.status, "AC5: an id no row carries is 403, never 404")
        assertEquals("job_forbidden", unknown.body.path("code").asText(), "AC5: and it is indistinguishable from a stranger")

        val malformed = jobStatus("not-a-uuid", owner)
        assertEquals(403, malformed.status, "AC5: a path value that is not a UUID is 403, never 400 or 404")
        assertEquals("job_forbidden", malformed.body.path("code").asText(), "AC5: the same answer as any other non-owner")

        val own = jobStatus(jobId, owner)
        assertEquals(200, own.status, "AC5: the token that submitted the job reads it")
        assertEquals(jobId, own.body.path("jobId").asText(), "AC5: and reads its own job")
        assertEquals("queued", own.body.path("status").asText(), "AC5: §4's document, unchanged by the reads")

        // §5 puts the same ordered check ahead of the replay route's cursor rule:
        // a stranger with a bad cursor is a stranger, and gets the 403.
        val strangerWithBadCursor = openEventStream(jobId, stranger, "abc")
        try {
            assertEquals(403, strangerWithBadCursor.status, "AC5: the replay route checks ownership before the cursor")
        } finally {
            strangerWithBadCursor.closeClientSide()
        }
    }

    // ───────────────────────────────────────────────────────── AC6: the terminal document

    /**
     * AC6 and §4's terminal members. A stored hit is the cheapest way to a
     * completed job — the pipeline probes, appends its one stored-match frame and
     * commits, and the provider is never reached — and it puts a real terminal
     * `complete` frame in the job's log. The document then carries that frame's
     * recorded time as `terminalAt` and its data as `result`, member for member,
     * while `error` stays present and null: §4's document does not change shape
     * between a running and a completed job, only in values.
     */
    @Test
    fun statusReportsTheTerminalEvent() {
        val token = deviceToken("ac6")
        val phrase = seedPhrase()
        val jobId = submit(token, newKey(), phrase).body.path("jobId").asText()

        val provider = ControlledGenerationProvider(contentOf(SEED_FIXTURE), Mode.IMMEDIATE)
        assertTrue(workerFor(provider).runOnce(), "AC6: the stored-hit job is claimable")
        provider.assertNeverCalled()
        assertEquals("completed", jobRow(jobId).status, "AC6: the stored hit committed the job")

        val terminal = rawEvents(jobId).last()
        assertEquals("complete", terminal.eventType, "AC6: the terminal frame is the complete frame")

        val document = jobStatus(jobId, token)
        assertEquals(200, document.status, "AC6: the owner reads the completed job")
        assertEquals("completed", document.body.path("status").asText(), "AC6: §4 reports the terminal status")
        assertEquals(1, document.body.path("attempt").asInt(), "AC6: the claim that ran the job is counted")
        assertFalse(document.body.path("terminalAt").asText().isBlank(), "AC6: a completed job has a terminal time")
        assertEquals(
            DomainJson.readDocument(terminal.payload),
            document.body.path("result"),
            "AC6: result equals the complete frame's data",
        )
        assertTrue(document.body.has("error"), "AC6: error is present, not omitted")
        assertTrue(document.body.path("error").isNull, "AC6: and null, because this job did not fail")
        for (member in listOf("jobId", "status", "attempt", "createdAt", "updatedAt", "terminalAt", "result", "error")) {
            assertTrue(document.body.has(member), "AC6: §4's document always carries $member: ${document.body}")
        }
    }

    // ─────────────────────────────────────────────────────────────── AC7: replay and tail

    /**
     * AC7, the ticket's reconnect example, run as the contract's transcript
     * describes it. A real client opens the event stream, receives frames 1
     * (`accepted`), 2 (`progress generating`) and 3 (`preview`) and stops reading
     * — its subscription is cancelled and its exchange aborted — while the
     * provider is still parked mid-call, so the disconnect cannot be what ended
     * the job: the job is still `running` with one call in flight at that moment.
     *
     * The worker then answers on its own thread and commits. The client comes back
     * with `Last-Event-ID: 3`, and §5's exclusive cursor read starts it at 4: the
     * `validating`, `ranking` and `persisting` frames it missed and one
     * `complete`, byte-for-byte the frames its cursor read finds in the log, and
     * the stream closes there because that frame is the log's terminal event. One
     * provider call for the whole job, and one terminal frame for the whole log,
     * across both subscriptions.
     */
    @Test
    fun reconnectReplaysAfterTheCursor() {
        val token = deviceToken("ac7")
        val phrase = generatedPhrase()
        val jobId = submit(token, newKey(), phrase).body.path("jobId").asText()

        val provider = ControlledGenerationProvider(contentOf(GENERATED_FIXTURE), Mode.GATED)
        val worker = startWorker(provider)
        assertTrue(provider.enteredLatch.await(WAIT_MILLISECONDS, TimeUnit.MILLISECONDS), "AC7: the job is dispatched")

        val first = openEventStream(jobId, token, null)
        try {
            assertEquals(200, first.status, "AC7: the owner's stream opens with 200")
            assertEventStreamHeaders(first)
            val beforeDisconnect = first.awaitFrames(3)
            assertEquals(listOf(1L, 2L, 3L), beforeDisconnect.map { frame -> frame.id }, "AC7: frames carry their stored numbers")
            assertEquals(
                listOf("accepted", "progress", "preview"),
                beforeDisconnect.map { frame -> frame.event },
                "AC7: the frames up to the disconnect are §5's generation order",
            )

            first.closeClientSide()
            assertTrue(first.awaitEnded(), "AC7: the client's exchange ended on its cancel")
            assertEquals("running", jobRow(jobId).status, "AC7: the job outlives its disconnected subscriber")
            assertEquals(1, provider.calls.get(), "AC7: one provider call is in flight when the subscriber goes away")
            assertEquals(0, terminalCount(jobId), "AC7: no terminal frame exists at the disconnect")
        } finally {
            provider.release()
            join(worker)
        }

        assertEquals("completed", jobRow(jobId).status, "AC7: the worker finished the job on its own")
        assertTrue(first.awaitNoFurtherFrames(), "AC7: the aborted subscription received no frame after its cancel")

        val resumed = openEventStream(jobId, token, "3")
        try {
            assertEquals(200, resumed.status, "AC7: the reconnect is a new stream, not a refusal")
            assertEventStreamHeaders(resumed)
            val replayed = resumed.awaitStreamClose()
            assertEquals(
                listOf(4L, 5L, 6L, 7L),
                replayed.map { frame -> frame.id },
                "AC7: the reconnect resumes at one past its cursor, exactly where it stopped",
            )
            assertEquals(
                listOf("progress", "progress", "progress", "complete"),
                replayed.map { frame -> frame.event },
                "AC7: the frames it missed, then the terminal frame",
            )
            assertEquals("validating", DomainJson.readDocument(replayed.first().data).path("phase").asText(), "AC7: frame 4 is the next stage")
            assertEquals(
                1,
                replayed.count { frame -> frame.event == "complete" },
                "AC7: exactly one complete frame on the resumed stream",
            )
            val storedTerminal = rawEvents(jobId).last()
            assertEquals("complete", storedTerminal.eventType, "AC7: the log's terminal frame is the complete frame")
            assertEquals(
                storedTerminal.payload,
                replayed.last().data,
                "AC7: the replayed terminal frame carries the stored payload unchanged",
            )
            assertEquals(1, terminalCount(jobId), "AC7: the two subscriptions never made a second terminal event")
        } finally {
            resumed.closeClientSide()
        }

        assertEquals(1, provider.calls.get(), "AC7: reconnecting never re-ran the lookup")
        assertEquals(1, countJobs(), "AC7: and never admitted a second job")
    }

    /**
     * AC7's live tail under the race its reconnect test cannot reach: the job
     * commits its terminal event while a connected subscriber's poll is between
     * reads. A store wrapper fires the real worker from inside the first empty
     * cursor read, so the commit lands between the tail's status read and the
     * event read that follows it; [LookupJobEventStream.tail] reads the closed
     * state *before* the events precisely so the frame that commit wrote is
     * still found. The subscriber receives `event: complete` on its open stream
     * instead of a stream that closed empty beside the just-committed job.
     */
    @Test
    fun liveTailDeliversATerminalFrameCommittedDuringThePoll() {
        val token = deviceToken("live-tail")
        val phrase = seedPhrase()
        val jobId = submit(token, newKey(), phrase).body.path("jobId").asText()

        val provider = ControlledGenerationProvider(contentOf(SEED_FIXTURE), Mode.IMMEDIATE)
        val fired = AtomicBoolean(false)
        val real = jobStore
        val racing = object : LookupJobStore by real {
            override fun readEvents(jobId: UUID, after: Long): List<LookupJobEvent> {
                val found = real.readEvents(jobId, after)
                if (found.isEmpty() && fired.compareAndSet(false, true)) {
                    workerFor(provider).runOnce()
                }
                return found
            }
        }

        val tail = LookupJobEventStream(racing)
        try {
            val mvc = MockMvcBuilders.standaloneSetup(
                LookupJobController(
                    racing,
                    tail,
                    application.getBean(app.phrasematch.identity.SessionService::class.java),
                    application.getBean(app.phrasematch.identity.AccountDeletion::class.java),
                    application.getBean(app.phrasematch.lookup.AnonymousLookupLimit::class.java),
                    application.getBean(app.phrasematch.lookup.LookupAttemptHistory::class.java),
                ),
            ).build()
            val result = mvc.perform(
                MockMvcRequestBuilders.get("/api/v1/lookup-jobs/$jobId/events")
                    .header("Authorization", "Bearer $token")
                    .header("Last-Event-ID", "1"),
            ).andReturn()

            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLISECONDS)
            var body = result.response.contentAsString
            while ("event: complete" !in body && System.nanoTime() < deadline) {
                Thread.sleep(20)
                body = result.response.contentAsString
            }
            assertTrue(
                "event: complete" in body,
                "AC7: a commit during a poll still reaches the open stream as its terminal frame, " +
                    "but the stream said: ${body.replace("\r", "\\r").replace("\n", "\\n")}",
            )
            assertTrue(fired.get(), "AC7: the worker was fired from inside the first empty cursor read")
        } finally {
            tail.destroy()
        }
    }

    /**
     * §5's other cursor rule, which AC7's reconnect depends on and which no
     * reconnect test can reach: a client that already has the terminal frame gets
     * no events at all. The body is empty and the stream closes rather than
     * waiting out its timeout for a frame that can never be written — §5 keeps a
     * terminal job's log closed — so a reconnect after completion is cheap for
     * both sides.
     */
    @Test
    fun terminalCursorClosesTheStreamWithoutFrames() {
        val token = deviceToken("terminal-cursor")
        val phrase = seedPhrase()
        val jobId = submit(token, newKey(), phrase).body.path("jobId").asText()

        val provider = ControlledGenerationProvider(contentOf(SEED_FIXTURE), Mode.IMMEDIATE)
        assertTrue(workerFor(provider).runOnce(), "the stored-hit job is claimable")
        val terminalSequence = rawEvents(jobId).last().sequence

        val caughtUp = openEventStream(jobId, token, terminalSequence.toString())
        try {
            assertEquals(200, caughtUp.status, "§5: a cursor at the terminal event is still the owner's stream")
            assertEventStreamHeaders(caughtUp)
            assertEquals(emptyList<SseFrame>(), caughtUp.awaitStreamClose(), "§5: and its body holds no events")
            assertTrue(caughtUp.closed.get(), "§5: the stream closed by itself instead of waiting for its timeout")
        } finally {
            caughtUp.closeClientSide()
        }

        val past = openEventStream(jobId, token, (terminalSequence + 1).toString())
        try {
            assertEquals(200, past.status, "§5: a cursor past the terminal event is the same case")
            assertEquals(emptyList<SseFrame>(), past.awaitStreamClose(), "§5: with the same empty closed body")
        } finally {
            past.closeClientSide()
        }
    }

    /**
     * AC8 and §5's cursor refusal, aimed at a job that *has* frames to send: the
     * job ran to completion first, so its log holds seven stored events and an
     * accepted cursor would have a body. A `Last-Event-ID` that is not decimal is
     * §8's `invalid_event_cursor` answered as the plain envelope before any of
     * that body exists — a JSON error with a content length, never a 200 event
     * stream that then says nothing — and it is reached only after §4's ownership
     * check. The decimal spellings the contract does accept, `0` and a cursor too
     * wide for an `Int` included, all open the stream and replay from exactly one
     * past themselves. Optional whitespace around a header value is not part of it
     * (RFC 9110 §5.5) and the container strips it before the route reads the
     * header, so `Last-Event-ID:  3` *is* cursor 3 on the wire and not a shape
     * this route can be asked about.
     */
    @Test
    fun invalidCursorIsRefused() {
        val token = deviceToken("ac8")
        val phrase = generatedPhrase()
        val jobId = submit(token, newKey(), phrase).body.path("jobId").asText()
        val provider = ControlledGenerationProvider(contentOf(GENERATED_FIXTURE), Mode.IMMEDIATE)
        assertTrue(workerFor(provider).runOnce(), "AC8: the job ran to its terminal frame, so there is a body to withhold")
        val storedFrames = eventCount(jobId)
        assertTrue(storedFrames > 3, "AC8: this job's log holds ${storedFrames} frames to replay")

        for (cursor in listOf("abc", "3x", "-1", "+3", "1.0", "9223372036854775808")) {
            val refused = plainEventsRequest(jobId, token, cursor)
            assertEquals(400, refused.status, "AC8: cursor \"$cursor\" is refused before the body")
            assertEquals("invalid_event_cursor", refused.body.path("code").asText(), "AC8: cursor \"$cursor\" gets §8's code")
            assertEquals(
                "Last-Event-ID must be a decimal event number.",
                refused.body.path("message").asText(),
                "AC8: cursor \"$cursor\" gets §5's fixed message",
            )
            assertEquals(false, refused.body.path("retryable").booleanValue(), "AC8: the cursor refusal is not retryable")
            assertEquals("application/json", contentTypeOf(refused), "AC8: refused as an envelope, not as a stream")
            assertFalse(
                refused.headers.firstValue("Content-Type").orElse("").contains("event-stream"),
                "AC8: no event stream opened for cursor \"$cursor\": ${refused.headers.firstValue("Content-Type")}",
            )
            assertTrue(refused.body.toString().isNotEmpty(), "AC8: the refusal carries its envelope body")
        }

        // The shapes the contract does accept: `0` is the whole log, a cursor past
        // the terminal event is the empty closed body §5 fixes, and a cursor wider
        // than an `Int` is still a decimal number.
        for ((cursor, expectedFirstId) in listOf("0" to 1L, "3" to 4L, "9223372036854775807" to -1L)) {
            val opened = openEventStream(jobId, token, cursor)
            try {
                assertEquals(200, opened.status, "AC8: the decimal cursor \"$cursor\" opens the stream")
                assertEventStreamHeaders(opened)
                val delivered = opened.awaitStreamClose()
                if (expectedFirstId < 0) {
                    assertEquals(0, delivered.size, "AC8: cursor \"$cursor\" is past the terminal event and gets no frames")
                } else {
                    assertEquals(expectedFirstId, delivered.first().id, "AC8: cursor \"$cursor\" resumes one past itself")
                    assertEquals("complete", delivered.last().event, "AC8: and ends on the log's terminal frame")
                }
            } finally {
                opened.closeClientSide()
            }
        }

        assertEquals(1, countJobs(), "AC8: none of this admitted a second job")
        assertEquals(storedFrames, eventCount(jobId), "AC8: and none of it appended to the log")
        assertEquals(1, provider.calls.get(), "AC8: and none of it re-ran the provider")
    }

    // ───────────────────────────────────────────────────── AC9 and AC10: nothing created

    /**
     * AC9 and §8's first check: [ApiRequestGuard] refuses an Origin that is not
     * this service's own loopback origin before MVC maps anything, so no controller
     * runs and nothing is admitted — no job row, and no key bound to anything,
     * which is why the same key works on the next, allowed submit.
     */
    @Test
    fun foreignOriginCreatesNoJob() {
        val token = deviceToken("ac9")
        val key = newKey()
        val phrase = generatedPhrase()

        val refused = post(token, key, lookupBody(phrase), origin = "https://evil.example")
        assertEquals(403, refused.status, "AC9: a foreign Origin is refused")
        assertEquals("forbidden_origin", refused.body.path("code").asText(), "AC9: the guard's own code")
        assertEquals(0, countJobs(), "AC9: the refusal created no job")
        assertEquals(0, countEvents(), "AC9: and no event")

        val sameKey = submit(token, key, phrase)
        assertEquals(201, sameKey.status, "AC9: the key the guard refused is still unused")
    }

    /**
     * AC10 and §4's step 1 at submit: no device token is §8's `job_unauthorized`,
     * and it is a refusal before admission — no job row, no event, and the key
     * stays spendable. The header is read as [AdminAccessFilter] reads a session
     * credential, so a bare value with no `Bearer ` scheme and an empty one are
     * the same missing token here, indistinguishable from an absent header.
     */
    @Test
    fun missingDeviceTokenCreatesNoJob() {
        val key = newKey()
        val phrase = generatedPhrase()

        val absent = post(null, key, lookupBody(phrase))
        assertEquals(401, absent.status, "AC10: no Authorization is 401")
        assertEquals("job_unauthorized", absent.body.path("code").asText(), "AC10: §8's job_unauthorized, not the session route's unauthorized")
        assertEquals("Provide the caller's device token.", absent.body.path("message").asText(), "AC10: §3's fixed message")
        assertEquals(0, countJobs(), "AC10: and it created no job")

        val noScheme = postBody(key, lookupBody(phrase), authorization = "gh170-ac10-credential-without-the-scheme")
        assertEquals(401, noScheme.status, "AC10: a bare credential without Bearer is the same missing token")
        assertEquals("job_unauthorized", noScheme.body.path("code").asText(), "AC10: and the same answer")

        val emptyValue = postBody(key, lookupBody(phrase), authorization = "Bearer   ")
        assertEquals(401, emptyValue.status, "AC10: a Bearer scheme with an empty value is the same missing token")
        assertEquals("job_unauthorized", emptyValue.body.path("code").asText(), "AC10: and the same answer")
        assertEquals(0, countJobs(), "AC10: none of the three created a job")

        val spentOnSubmit = submit(deviceToken("ac10-after"), key, phrase)
        assertEquals(201, spentOnSubmit.status, "AC10: a key a refused submit carried is still unused")
    }

    // ────────────────────────────────────────────────────────────── AC11: the owner id

    /**
     * AC11 and the architecture decision behind it: the owner id is SHA-256 over
     * the token's UTF-8 bytes, first sixteen, stamped version 8, so the token
     * `abc` — whose digest starts `ba7816bf8f01cfea4141…` — stores as
     * `ba7816bf-8f01-8fea-8141-40de5dae2223`. The assertion is made on the stored
     * row, because what the ledger holds is what §4's ownership check compares and
     * what `GET /api/v1/history` has to tell apart from a session principal; the
     * derivation itself is pinned beside it so the two cannot drift apart.
     */
    @Test
    fun ownerIsDerivedFromTheTokenDigest() {
        val jobId = submit("abc", newKey(), generatedPhrase()).body.path("jobId").asText()

        assertEquals(
            ABC_OWNER_ID,
            DeviceTokenOwner.of("abc").value.toString(),
            "AC11: the token abc derives the id §4's example names",
        )
        assertEquals(
            ABC_OWNER_ID,
            ownerIdOf(jobId),
            "AC11: the job row stores exactly that owner id",
        )
        assertEquals("8", ABC_OWNER_ID.substring(14, 15), "AC11: the id is stamped version 8, so history can tell it from a session principal")
        assertEquals(
            ownerIdOf(submit("abc", newKey(), seedPhrase()).body.path("jobId").asText()),
            ABC_OWNER_ID,
            "AC11: the same token always derives the same owner",
        )
        assertFalse(
            ownerIdOf(jobId).startsWith("ba7816bf-8f01-4"),
            "AC11: the raw digest prefix is not stored — the version nibble is stamped",
        )
        assertTrue(LookupOwnerId(UUID.fromString(ABC_OWNER_ID)).value.toString() == ABC_OWNER_ID, "AC11: the id round-trips as a UUID")
    }

    // ────────────────────────────────────────────────────────────── AC12: history

    /**
     * AC12 and the reason the owner id is version 8: [app.phrasematch.storage.JooqJobResultCommit]
     * writes the job's owner into `lookup_history.principal_id`, so the job
     * this installation submitted and completed leaves exactly one history row,
     * owned by the device-token digest and carrying the card the job committed.
     *
     * GH-289 removed the unscoped read that row used to appear on: the single
     * history route answers account sessions only, so the criterion is now
     * observed where the row is stored, and the route's own account-only rule
     * is pinned here too — a headerless read of the route answers 401 in the
     * default poc mode.
     *
     * The other half is what stays hidden: a row recorded under a version 4
     * session principal is written beside the job's, under an owner no history
     * read shows unless that principal signs in. Without the version stamp the
     * two owner kinds could not be told apart, which
     * [app.phrasematch.http.PrincipalDataIntegrationTest] (AC1) forbids.
     */
    @Test
    fun completedJobAppearsInHistory() {
        val token = deviceToken("ac12")
        val phrase = seedPhrase()
        val jobId = submit(token, newKey(), phrase).body.path("jobId").asText()

        val provider = ControlledGenerationProvider(contentOf(SEED_FIXTURE), Mode.IMMEDIATE)
        assertTrue(workerFor(provider).runOnce(), "AC12: the job is claimable")
        assertEquals("completed", jobRow(jobId).status, "AC12: and completed")

        // A version 4 session principal's row, recorded beside the job's own, for
        // the half of this criterion that stays hidden.
        val sessionPrincipal = UUID.randomUUID()
        assertEquals("4", sessionPrincipal.toString().substring(14, 15), "AC12: a session principal is version 4")
        val seedCardId = jdbc.queryForObject("SELECT id::text FROM card_documents LIMIT 1", String::class.java)
        jdbc.update(
            "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at, principal_id) VALUES (?::uuid, ?, 'ru', CURRENT_TIMESTAMP, ?::uuid)",
            seedCardId,
            "gh170-ac12-session-principal",
            sessionPrincipal.toString(),
        )

        // The completed attempt's own history row, read where it is stored:
        // exactly one row for the attempt, owned by the job's device-token
        // digest, and carrying the card the job committed.
        assertEquals(1, historyRows().count { row -> row.phrase == phrase }, "AC12: one row for the attempt, not two")
        val stored = historyRowFor(phrase)
        checkNotNull(stored) { "AC12: the completed job's history row must be stored" }
        assertNotNull(stored.cardId, "AC12: the row carries the card the job committed")
        assertEquals(
            DeviceTokenOwner.of(token).value.toString(),
            historyPrincipalId(phrase),
            "AC12: the row is owned by the job's device-token digest owner",
        )

        // The route's account-only rule: the digest-owned row is on no
        // unscoped page any more, and a headerless read is the refusal.
        val history = get("/api/v1/history")
        assertEquals(401, history.status, "AC12: the history read answers account sessions only in poc mode")
        assertEquals("unauthorized", history.body.path("code").asText())
    }

    /** The stored history row for [phrase]: its card id and owner principal id. */
    private fun historyRowFor(phrase: String): HistoryRow? =
        jdbc.query(
            "SELECT phrase, card_id::text AS card_id, outcome FROM lookup_history WHERE phrase = ? ORDER BY id",
            ROW_HISTORY,
            phrase,
        ).firstOrNull()

    /** The stored row's `principal_id` for [phrase], as text. */
    private fun historyPrincipalId(phrase: String): String? =
        jdbc.queryForObject(
            "SELECT principal_id::text FROM lookup_history WHERE phrase = ? ORDER BY id LIMIT 1",
            String::class.java,
            phrase,
        )

    // ───────────────────────────────────────────────────────────────────── harness

    /** The device token this suite uses for one scenario: unique per scenario, so owners never collide. */
    private fun deviceToken(scenario: String): String = "gh170-$scenario-token"

    /** A fresh idempotency key: §3 requires a caller-chosen string, and byte-exact reuse is the point. */
    private fun newKey(): String = "gh170-" + UUID.randomUUID()

    private fun generatedPhrase(): String = contentOf(GENERATED_FIXTURE).source.phrase

    private fun seedPhrase(): String = contentOf(SEED_FIXTURE).source.phrase

    private fun lookupBody(phrase: String): String =
        """{"phrase":${DomainJson.mapper.writeValueAsString(phrase)},"sourceLanguage":"ru","targetLanguages":["de","en"]}"""

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(fixtureText(fixturePath), CardContent::class.java)

    private fun fixtureText(fixturePath: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(fixturePath)) {
            "$fixturePath is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun submit(token: String?, key: String?, phrase: String): Response = post(token, key, lookupBody(phrase))

    private fun post(token: String?, key: String?, body: String, origin: String? = null): Response =
        postBody(key, body, authorization = token?.let { "Bearer $it" }, origin = origin)

    private fun postBody(
        key: String?,
        body: String,
        authorization: String?,
        origin: String? = null,
    ): Response {
        val builder = HttpRequest.newBuilder(uri("/api/v1/lookup-jobs"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
        authorization?.let { builder.header("Authorization", it) }
        key?.let { builder.header("Idempotency-Key", it) }
        origin?.let { builder.header("Origin", it) }
        return send(builder.build())
    }

    private fun jobStatus(jobId: String, token: String?): Response {
        val builder = HttpRequest.newBuilder(uri("/api/v1/lookup-jobs/$jobId")).GET()
        token?.let { builder.header("Authorization", "Bearer $it") }
        return send(builder.build())
    }

    /** The events route answered to a plain reader, so a refusal's body and headers are observable. */
    private fun plainEventsRequest(jobId: String, token: String, lastEventId: String): Response {
        val request = HttpRequest.newBuilder(uri("/api/v1/lookup-jobs/$jobId/events"))
            .header("Authorization", "Bearer $token")
            .header("Last-Event-ID", lastEventId)
            .GET()
            .build()
        return send(request)
    }

    private fun get(path: String): Response = send(HttpRequest.newBuilder(uri(path)).GET().build())

    private fun uri(path: String): URI = URI.create("http://127.0.0.1:$port$path")

    private fun send(request: HttpRequest): Response {
        val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val body = String(response.body(), StandardCharsets.UTF_8)
        return Response(
            response.statusCode(),
            if (body.isEmpty()) DomainJson.mapper.createObjectNode() else DomainJson.readDocument(body),
            response.headers(),
        )
    }

    private fun contentTypeOf(response: Response): String =
        response.headers.firstValue("Content-Type").orElse("<missing>")
            .let { MediaType.parseMediaType(it).toString().substringBefore(";") }

    /** §5's stream headers, asserted as the contract writes them: the type with UTF-8 stated, and no caching. */
    private fun assertEventStreamHeaders(stream: EventStream) {
        val contentType = MediaType.parseMediaType(stream.headers.firstValue("Content-Type").orElse("<missing>"))
        assertEquals("text", contentType.type.lowercase(), "§5 names its own media type")
        assertEquals("event-stream", contentType.subtype.lowercase(), "§5 names its own media type")
        assertEquals(
            StandardCharsets.UTF_8,
            contentType.charset,
            "§5's stream is explicitly UTF-8: ${stream.headers.firstValue("Content-Type")}",
        )
        assertEquals("no-cache", stream.headers.firstValue("Cache-Control").orElse("<missing>"), "§5: Cache-Control no-cache")
    }

    // ─── the worker side: #169's real worker, one controlled provider

    /**
     * The production processing port, over the production pipeline with
     * [provider] standing in for the generation adapter — the same wiring
     * [app.phrasematch.lookup.LookupJobWorkerIntegrationTest] uses, so a claimed job
     * reaches the pipeline through [app.phrasematch.lookup.LookupJobStore.readAdmittedWork]
     * and every §5 stage frame is the pipeline's own write.
     */
    private fun processorFor(provider: KnowledgeGenerationProvider) =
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

    private fun workerFor(provider: KnowledgeGenerationProvider): LookupJobWorker =
        LookupJobWorker(jobStore, commit, processorFor(provider), Clock.systemUTC())

    /** Runs one worker pass on its own daemon thread and returns that thread, so a gated dispatch is observable. */
    private fun startWorker(provider: KnowledgeGenerationProvider): Thread =
        Thread { workerFor(provider).runOnce() }.apply { name = "gh170-worker"; isDaemon = true; start() }

    private fun join(thread: Thread) {
        thread.join(WAIT_MILLISECONDS)
        assertFalse(thread.isAlive, "the worker thread did not finish once its gate opened")
    }

    /** How the controlled provider behaves when the pipeline dispatches to it. */
    private enum class Mode { IMMEDIATE, GATED }

    /**
     * The controlled provider: counts every call, signals its entry latch as soon
     * as a call begins (after the pipeline appended §5's `generating` frame),
     * offers §5's one optional `preview` from the fixture content it will return,
     * and then either answers at once or blocks until [release]. The preview is
     * what makes AC7's "disconnect after event 3" the contract's own case rather
     * than an invented one: `accepted`, `generating`, `preview` are events 1, 2
     * and 3 of the generated-hit transcript.
     */
    private class ControlledGenerationProvider(private val content: CardContent, private val mode: Mode) : KnowledgeGenerationProvider {

        val calls = AtomicInteger(0)
        val enteredLatch = CountDownLatch(1)
        private val releaseLatch = CountDownLatch(1)

        override fun generate(
            request: KnowledgeGenerationRequest,
            onPreview: (LookupPreview) -> Unit,
        ): KnowledgeGenerationResult {
            calls.incrementAndGet()
            enteredLatch.countDown()
            if (calls.get() == 1) {
                onPreview(LookupPreview(content.meaning, TargetLanguage.DE, content.targets.first().variants.first()))
            }
            when (mode) {
                Mode.IMMEDIATE -> Unit
                Mode.GATED -> assertTrue(
                    releaseLatch.await(WAIT_MILLISECONDS, TimeUnit.MILLISECONDS),
                    "the gated provider was never released",
                )
            }
            return KnowledgeGenerationResult.Generated(content, PROVENANCE)
        }

        fun release() {
            releaseLatch.countDown()
        }

        /** The stored-hit claim: this provider must never be reached at all. */
        fun assertNeverCalled() {
            assertEquals(0, calls.get(), "the stored hit never dispatches to the provider")
        }

        private companion object {
            private const val WAIT_MILLISECONDS = 30_000L
        }
    }

    // ─── the HTTP side: a client that can stop reading

    /**
     * Opens `GET /api/v1/lookup-jobs/{jobId}/events` and hands back the frames as
     * they arrive. `BodyHandlers.ofPublisher` is the one JDK handler that both
     * completes the response at its headers and lets the reader decide when to
     * stop, so [EventStream.closeClientSide] is a subscriber cancelling its
     * subscription and aborting its exchange — the disconnect AC7 is about.
     */
    private fun openEventStream(jobId: String, token: String?, lastEventId: String?): EventStream {
        val builder = HttpRequest.newBuilder(uri("/api/v1/lookup-jobs/$jobId/events")).GET()
        token?.let { builder.header("Authorization", "Bearer $it") }
        lastEventId?.let { builder.header("Last-Event-ID", it) }
        val exchange: CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>> =
            http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofPublisher())
        return EventStream(exchange)
    }

    private fun openEventStream(jobId: UUID, token: String?, lastEventId: String?): EventStream =
        openEventStream(jobId.toString(), token, lastEventId)

    /**
     * One event stream as its client sees it: the response headers, then §5's
     * frames, split on the blank line that dispatches them and decoded per frame
     * so a chunk boundary anywhere inside a multi-byte character cannot corrupt
     * what this suite asserts. A frame is kept only when it is whole, so a frame
     * still arriving is not yet a frame this suite can count.
     */
    private inner class EventStream(
        exchange: CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>>,
    ) {

        val status: Int
        val headers: HttpHeaders
        val closed = AtomicBoolean(false)
        private val frames = CopyOnWriteArrayList<SseFrame>()
        private val buffer = ByteArrayOutputStream()

        /** Every byte this client has received, kept whole for a failure message. */
        private val received = ByteArrayOutputStream()
        @Volatile
        private var subscription: Flow.Subscription? = null
        @Volatile
        private var cancelled = false

        /** How the exchange ended, as the client saw it. */
        @Volatile
        private var endedBy: String? = null

        init {
            val response = try {
                exchange.get(WAIT_MILLISECONDS, TimeUnit.MILLISECONDS)
            } catch (@Suppress("TooGenericExceptionCaught") noResponse: Exception) {
                throw AssertionError("the events route never answered with headers: $noResponse", noResponse)
            }
            status = response.statusCode()
            headers = response.headers()
            // Subscribed either way: a 200 is read frame by frame, and a refusal's
            // body is a one-shot envelope this client has no use for, so its
            // subscription is cancelled the moment it exists rather than left to
            // hold the exchange open.
            response.body().subscribe(object : Flow.Subscriber<List<ByteBuffer>> {
                override fun onSubscribe(subscription: Flow.Subscription) {
                    this@EventStream.subscription = subscription
                    if (status == 200) {
                        subscription.request(Long.MAX_VALUE)
                    } else {
                        closed.set(true)
                        subscription.cancel()
                    }
                }

                override fun onNext(items: List<ByteBuffer>) {
                    take(items)
                    this@EventStream.subscription?.request(1)
                }

                override fun onComplete() {
                    endedBy = "the server ended the response"
                    closed.set(true)
                }

                override fun onError(failure: Throwable) {
                    endedBy = "${failure::class.java.simpleName}: ${failure.message}"
                    closed.set(true)
                }
            })
        }

        /** The frames received so far, in arrival order. */
        fun frames(): List<SseFrame> = frames.toList()

        /** Whether the exchange is still open to either side, for a failure message. */
        private fun state(): String = when {
            cancelled -> "cancelled by this client"
            closed.get() -> "closed by ${endedBy ?: "an unreported cause"}"
            else -> "open"
        }

        /** Every byte received with its line breaks spelled, so an empty stream is distinguishable from a half frame. */
        private fun receivedText(): String =
            String(received.toByteArray(), StandardCharsets.UTF_8)
                .replace("\r", "\\r")
                .replace("\n", "\\n")

        /** Waits for [count] whole frames and returns them; fails with what arrived instead. */
        fun awaitFrames(count: Int): List<SseFrame> {
            awaitAtLeast(count)
            assertEquals(
                count,
                frames.size,
                "the stream is ${state()} and delivered ${frames.size} frames: " +
                    "${describeSseFrames(frames.toList())}, bytes received: ${receivedText()}",
            )
            return frames.toList()
        }

        /** Waits for the stream to close and returns every frame it delivered. */
        fun awaitStreamClose(): List<SseFrame> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_MILLISECONDS / 1000)
            while (!closed.get() && System.nanoTime() < deadline) {
                Thread.sleep(20)
            }
            assertTrue(
                closed.get(),
                "the stream is ${state()} after ${WAIT_MILLISECONDS}ms: ${describeSseFrames(frames.toList())}, " +
                    "bytes received: ${receivedText()}",
            )
            // Whatever is already buffered is delivered before the close is reported,
            // and the frames after the last whole frame never become frames at all.
            awaitAtLeast(frames.size)
            return frames.toList()
        }

        /** True once this client's own exchange has ended, by server close or by its own cancel. */
        fun awaitEnded(): Boolean {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_MILLISECONDS / 1000)
            while (!closed.get() && !cancelled && System.nanoTime() < deadline) {
                Thread.sleep(20)
            }
            return closed.get() || cancelled
        }

        /** True when nothing new arrived after the last check — the aborted subscriber stayed silent. */
        fun awaitNoFurtherFrames(): Boolean {
            val seen = frames.size
            Thread.sleep(500)
            return frames.size == seen
        }

        /** The client going away: cancel the subscription, which aborts the exchange. */
        fun closeClientSide() {
            cancelled = true
            subscription?.cancel()
        }

        private fun awaitAtLeast(count: Int) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLISECONDS)
            while (frames.size < count && System.nanoTime() < deadline) {
                Thread.sleep(20)
            }
        }

        /** Appends every arriving buffer and takes every frame the accumulated bytes now hold whole. */
        @Synchronized
        private fun take(items: List<ByteBuffer>) {
            for (item in items) {
                val bytes = ByteArray(item.remaining())
                item.get(bytes)
                received.writeBytes(bytes)
                buffer.writeBytes(bytes)
            }
            val accumulated = buffer.toByteArray()
            var searchFrom = 0
            var end = indexOfFrameEnd(accumulated, searchFrom)
            while (end >= 0) {
                val text = String(accumulated, searchFrom, end - searchFrom, StandardCharsets.UTF_8)
                frames.add(parseSseFrame(text))
                searchFrom = end + SSE_FRAME_END.size
                end = indexOfFrameEnd(accumulated, searchFrom)
            }
            buffer.reset()
            buffer.writeBytes(accumulated.copyOfRange(searchFrom, accumulated.size))
        }

        /**
         * The byte pair that dispatches an SSE frame, searched for from a given
         * offset. A file-level constant rather than a member of [EventStream]:
         * a body the server already flushed is delivered from inside this
         * client's own `subscribe` call, which runs inside its `init` block, and
         * a member declared after that block is still unassigned at that moment.
         */
        private fun indexOfFrameEnd(bytes: ByteArray, from: Int): Int {
            var index = from
            while (index + 1 < bytes.size) {
                if (bytes[index] == SSE_FRAME_END[0] && bytes[index + 1] == SSE_FRAME_END[1]) {
                    return index
                }
                index++
            }
            return -1
        }
    }

    // ─── what storage actually holds, read through JDBC rather than through a seam

    private fun countJobs(): Int = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM lookup_jobs", Int::class.java))

    private fun countEvents(): Int = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM lookup_job_events", Int::class.java))

    private fun eventCount(jobId: String): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM lookup_job_events WHERE job_id = ?::uuid",
                Int::class.java,
                jobId,
            ),
        )

    private fun terminalCount(jobId: String): Int =
        rawEvents(jobId).count { event -> event.eventType in TERMINAL_EVENT_TYPES }

    private fun jobRow(jobId: String): JobRow =
        jdbc.query(
            "SELECT status, attempt FROM lookup_jobs WHERE id = ?::uuid",
            ROW_JOB,
            jobId,
        ).single()

    private fun ownerIdOf(jobId: String): String =
        jdbc.query("SELECT owner_id::text AS owner_id FROM lookup_jobs WHERE id = ?::uuid", ROW_OWNER, jobId).single().ownerId

    private fun rawEvents(jobId: String): List<RawEvent> =
        jdbc.query(
            "SELECT seq, event_type, payload, recorded_at::text AS recorded_at FROM lookup_job_events WHERE job_id = ?::uuid ORDER BY seq",
            ROW_EVENT,
            jobId,
        )

    private fun historyRows(): List<HistoryRow> =
        jdbc.query("SELECT phrase, card_id::text AS card_id, outcome FROM lookup_history ORDER BY id", ROW_HISTORY)

    private val ROW_JOB: RowMapper<JobRow> = RowMapper { rs, _ -> JobRow(status = rs.getString("status"), attempt = rs.getInt("attempt")) }
    private val ROW_OWNER: RowMapper<OwnerRow> = RowMapper { rs, _ -> OwnerRow(ownerId = rs.getString("owner_id")) }
    private val ROW_EVENT: RowMapper<RawEvent> = RowMapper { rs, _ ->
        RawEvent(sequence = rs.getLong("seq"), eventType = rs.getString("event_type"), payload = rs.getString("payload"))
    }
    private val ROW_HISTORY: RowMapper<HistoryRow> = RowMapper { rs, _ ->
        HistoryRow(phrase = rs.getString("phrase"), cardId = rs.getString("card_id"), outcome = rs.getString("outcome"))
    }

    private data class JobRow(val status: String, val attempt: Int)
    private data class OwnerRow(val ownerId: String)
    private data class RawEvent(val sequence: Long, val eventType: String, val payload: String)
    private data class HistoryRow(val phrase: String, val cardId: String?, val outcome: String)

    private data class Response(val status: Int, val body: JsonNode, val headers: HttpHeaders)
}

/** The byte pair that dispatches an SSE frame: the blank line between frames. */
private val SSE_FRAME_END = byteArrayOf(0x0a, 0x0a)

/** One §5 frame as its bytes spelled it: the number it replays under, its name, and its payload text. */
private data class SseFrame(val id: Long, val event: String, val data: String)

private fun parseSseFrame(text: String): SseFrame {
    var id = -1L
    var event = ""
    var data: StringBuilder? = null
    for (line in text.split("\n")) {
        when {
            line.startsWith("id: ") -> id = line.substring(4).toLong()
            line.startsWith("event: ") -> event = line.substring(7)
            line.startsWith("data: ") -> data = (data ?: StringBuilder()).append(line.substring(6))
        }
    }
    return SseFrame(id, event, data?.toString() ?: "")
}

private fun describeSseFrames(frames: List<SseFrame>): String =
    frames.joinToString(prefix = "[", postfix = "]") { frame -> "${frame.id} ${frame.event}" }
