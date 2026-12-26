package app.phrasematch.storage

import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.lookup.AppendEventResult
import app.phrasematch.lookup.JobClaim
import app.phrasematch.lookup.LookupJob
import app.phrasematch.lookup.LookupJobEvent
import app.phrasematch.lookup.LookupJobEventData
import app.phrasematch.lookup.LookupJobEventKind
import app.phrasematch.lookup.LookupJobStore
import app.phrasematch.lookup.SubmitJobResult
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-153's storage suite on real PostgreSQL: the V8 `lookup_jobs` and
 * `lookup_job_events` tables driven through [JooqLookupJobStore], the ledger of
 * `docs/plan/mvp-lookup-job-contract.md`.
 *
 * The suite runs against the production Spring context on the pinned
 * Testcontainers image of #146 ([POSTGRES_TEST_IMAGE]), the same shape as
 * [KnowledgeStoreIntegrationTest]. The two concurrency cases build a second
 * store on its own `DriverManagerDataSource`, so the two operations really are
 * two PostgreSQL connections in flight at once, and no thread may start its
 * statement before every thread has arrived at the latch.
 *
 * What it proves:
 *
 * - AC1 — two equal submissions under owner A and key K, racing on two
 *   connections, leave one job row and one initial event, and two submissions racing
 *   under two different keys for one canonical lookup key leave one job and one
 *   initial event as well, the other submit refused with nothing written;
 * - AC2 — two claims racing for the one pending row award exactly one active
 *   claim, and the row names the winner's token;
 * - AC3 — a stale claim appends nothing and leaves the event count unchanged,
 *   while the newer claim appends the next number (and, in the companion case, a
 *   lapsed lease is refused even while the row still carries its token);
 * - AC4 — event numbers 1, 2, 3 read with `after = 2` answer event 3 only;
 * - admission is one transaction: a submit whose `accepted` event cannot be
 *   written leaves no job either, and the rolled-back key is spendable again, and an
 *   admission that cannot say which rule refused it is retried a bounded number of
 *   times and then answered as §8's `storage_failure` over a key that stayed unspent;
 * - §3's other 409 — an unused key whose canonical lookup key holds a live job is
 *   refused, naming that job to its own owner and withholding it from another, writing
 *   nothing at all, and freeing the key for the next submit once the job is terminal;
 * - §3's idempotency scope is the owner — one key string under two owners is two jobs
 *   for two canonical keys, an equal request replays, a changed one conflicts without
 *   changing the job, and the schema itself refuses a second row for one (owner, key)
 *   pair;
 * - §7's lease: 60 seconds from the claim's own instant, claims take the oldest
 *   job first, and two claims are the whole budget;
 * - #169's admission read: a job's owner and its request come back from the row
 *   exactly as §3 stored them — the submitted phrase spelling and the target list in
 *   submitted order — the read writes nothing, and an id that names no job reads as
 *   nothing;
 * - §5's log: numbers 1..n with no gaps, nothing after the one terminal frame,
 *   another job's numbers never join a read, a payload round-trips as the bytes it
 *   was written with, and deleting the job takes its log with it;
 * - the schema refuses an unknown job state, a third claim's attempt value, an
 *   unpaired lease, a zero event number, an unknown event name, a second terminal
 *   frame, and a second live job for one canonical lookup key — while that key stays
 *   free for another source language, and takes the next live job once the first is
 *   terminal.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class LookupJobStoreIntegrationTest {

    @Autowired private lateinit var jobStore: JooqLookupJobStore

    @Autowired private lateinit var jdbc: JdbcTemplate

    companion object {
        /** The port the postgres image listens on inside the container. */
        private const val POSTGRES_SERVICE_PORT = 5432

        /** A clock so old that §7's 60-second lease is already over when it is written. */
        private val LAPSED_CLOCK: Instant = Instant.parse("2020-01-01T00:00:00Z")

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
    fun clearJobLedger() {
        jdbc.execute("TRUNCATE TABLE lookup_job_events, lookup_jobs CASCADE")
    }

    // ------------------------------------------------------------------ AC1

    /**
     * AC1: two equal submissions using owner A and key K observe one job row —
     * and one `accepted` event, because the event belongs to the admission
     * transaction that won the UNIQUE (owner, key) pair while the other submit
     * replays the job that committed.
     */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun concurrentEqualSubmissionsUnderOneOwnerAndKeyObserveOneJobRowAndOneInitialEvent() {
        val owner = newOwner()
        val key = newKey()
        val request = lookupRequest("gh153 AC1  делать  из мухи слона")
        val left = storeOnOwnConnection()
        val right = storeOnOwnConnection()

        val results = racing(listOf({ left.submit(owner, key, request) }, { right.submit(owner, key, request) }))

        val jobIds = results.map(::jobIdOf)
        assertEquals(1, jobIds.distinct().size) { "two equal submissions under one key must resolve to one job, got $jobIds" }
        val jobId = jobIds.distinct().single()

        assertEquals(1, countRows("lookup_jobs")) { "AC1: the concurrent-submit test observes one job row" }

        val events = rawEvents(jobId)
        assertEquals(1, events.size) { "AC1: the same race leaves one initial event, got ${events.map { it.sequence }}" }
        assertEquals(1L, events.single().sequence) { "the admitted job's first event is number 1" }
        assertEquals("accepted", events.single().eventType)
        assertEquals("""{"jobId":"$jobId"}""", events.single().payload)

        assertEquals(
            listOf("Created", "Replay"),
            results.map { result -> requireNotNull(result::class.simpleName) }.sorted(),
        ) { "one submit admits the job and the other replays the job that transaction committed" }
    }

    /**
     * §3's other submit race, on two real connections: two submissions arriving at the
     * same instant under two different keys — two owners, so neither can follow the
     * other's job — are decided by the database and not by whichever read happened to
     * run first. V8's one-live-job-per-canonical-key index admits one insert, the
     * other waits for it and resolves against the job that committed, so one phrase
     * leaves the race with one live job, one `accepted` event and one provider call to
     * pay for.
     */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun concurrentSubmissionsUnderDifferentKeysForOneCanonicalKeyAdmitOneJobAndRefuseTheOther() {
        val request = lookupRequest("gh153 race two keys делать из мухи слона")
        val left = storeOnOwnConnection()
        val right = storeOnOwnConnection()

        val results = racing(listOf({ left.submit(newOwner(), newKey(), request) }, { right.submit(newOwner(), newKey(), request) }))
        val outcome = results.map { result -> requireNotNull(result::class.simpleName) }

        assertEquals(1, countRows("lookup_jobs")) { "one canonical key leaves the race with one live job, got $outcome" }
        assertEquals(1, countRows("lookup_job_events")) { "only the admitted job carries an accepted event" }
        assertEquals(1, results.filterIsInstance<SubmitJobResult.Created>().size) { "one submit admits a job, got $outcome" }
        assertEquals(1, results.filterIsInstance<SubmitJobResult.LookupInProgress>().size) { "the other resolves against the job that committed, got $outcome" }
        assertNull(results.filterIsInstance<SubmitJobResult.LookupInProgress>().single().jobId) { "the refused submit is another owner's, so §3 withholds the job id" }
    }

    // ------------------------------------------------------------------ AC2

    /**
     * AC2: two claims racing for the one pending row award one active claim. The
     * winner's transaction holds the row lock; the other worker skips the locked
     * row and finds nothing to claim, and the row names the winner's token and
     * its 60-second expiry.
     */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun concurrentClaimsAwardOneActiveClaimForThePendingRow() {
        val job = admittedJob("gh153 AC2 делать из мухи слона")
        val now = Instant.now()
        val left = storeOnOwnConnection()
        val right = storeOnOwnConnection()

        val claims = racing(listOf({ left.claimNext(now) }, { right.claimNext(now) }))

        assertEquals(1, claims.count { it != null }) { "AC2: one pending row yields one active claim, got ${claims.map { it?.claimToken }}" }
        val winner = singleClaim(claims)
        assertEquals(job.id, winner.jobId)
        assertEquals(1, winner.attempt)

        val row = jobRow(job.id)
        assertEquals("running", row.status) { "the winning claim moved the row queued → running" }
        assertEquals(1, row.attempt)
        assertEquals(winner.claimToken, row.leaseToken) { "the row names the winning claim and nothing else" }
        assertEquals(
            1,
            countRowsWhere("lookup_jobs", "lease_token IS NOT NULL"),
        ) { "AC2: one active claim on the whole ledger" }
        assertEquals(1, countRows("lookup_job_events")) { "a claim appends nothing: the log still ends at accepted" }
    }

    // ------------------------------------------------------------------ AC3

    /**
     * AC3: a claim whose lease was swept and the job re-claimed cannot append
     * after ownership has moved — the event count is unchanged — while the newer
     * claim appends the next number under its own token.
     */
    @Test
    fun aStaleClaimCannotAppendAfterOwnershipMovedToANewerClaim() {
        val job = admittedJob("gh153 AC3 делать из мухи слона")
        val stale = requireNotNull(jobStore.claimNext(Instant.now()))
        requeueAfterExpiredLease(job.id)
        val current = requireNotNull(jobStore.claimNext(Instant.now()))

        assertTrue(stale.claimToken != current.claimToken) { "the next claim after a swept lease is a different owner" }
        assertEquals(2, current.attempt) { "§7 spends the job's second and last claim" }

        val late = LookupJobEventData(LookupJobEventKind.PROGRESS, """{"phase":"generating","attempt":1}""")
        assertEquals(AppendEventResult.ClaimLost, jobStore.append(stale, late))
        assertEquals(1, countRows("lookup_job_events")) { "AC3: the stale claim leaves the event count unchanged" }

        val appended = jobStore.append(current, late)
        assertEquals(2L, (appended as AppendEventResult.Appended).event.sequence) { "the current claim writes number 2" }
        assertEquals(listOf(1L, 2L), rawEvents(job.id).map { it.sequence })
    }

    /**
     * The other half of §7's fence: the row can still carry the claim's own token
     * and the write is still refused once the lease expiry has passed, which is
     * what stops a worker whose lease lapsed during a slow provider call.
     */
    @Test
    fun aLapsedLeaseCannotAppendEvenWhileTheRowStillCarriesItsClaimToken() {
        val job = admittedJob("gh153 lapsed lease делать из мухи слона")
        val lapsed = requireNotNull(jobStore.claimNext(LAPSED_CLOCK))

        val row = jobRow(job.id)
        assertEquals("running", row.status)
        assertEquals(lapsed.claimToken, row.leaseToken) { "ownership has not moved yet: the row still names this token" }
        assertTrue(row.leaseExpiresAt!!.isBefore(Instant.now())) { "the lease was written 60 seconds deep in the past" }

        val progress = LookupJobEventData(LookupJobEventKind.PROGRESS, """{"phase":"generating","attempt":1}""")
        assertEquals(AppendEventResult.ClaimLost, jobStore.append(lapsed, progress))
        assertEquals(1, countRows("lookup_job_events")) { "a lapsed lease writes nothing" }
    }

    // ------------------------------------------------------------------ AC4

    /**
     * AC4: with event numbers 1, 2 and 3 stored, `after = 2` returns event 3
     * only. The cursor is exclusive of what the caller already has, the read walks
     * one job's log in number order, and another job's numbers never join it.
     */
    @Test
    fun theCursorReadReturnsOnlyThisJobsEventsAfterTheCursor() {
        val job = admittedJob("gh153 AC4 делать из мухи слона")
        val claim = requireNotNull(jobStore.claimNext(Instant.now()))
        appendProgress(claim, "generating")
        val terminal = appendComplete(claim)

        val afterTwo = jobStore.readEvents(job.id, 2)
        assertEquals(1, afterTwo.size)
        assertEquals(listOf(3L), afterTwo.map { it.sequence }) { "AC4: after=2 returns event 3 only" }
        assertEquals(LookupJobEventKind.COMPLETE, afterTwo.single().kind)
        assertEquals(terminal.payload, afterTwo.single().payload) { "the log returns the payload bytes it stored, not a re-serialization" }
        assertEquals(terminal.recordedAt, afterTwo.single().recordedAt) { "the stamp the append reported is the stamp the read returns" }

        assertEquals(listOf(1L, 2L, 3L), jobStore.readEvents(job.id, 0).map { it.sequence }) { "no cursor replays the whole log, in number order" }
        assertEquals("""{"jobId":"${job.id}"}""", jobStore.readEvents(job.id, 0).first().payload) { "event 1 is the admitted job's accepted frame" }
        assertTrue(jobStore.readEvents(job.id, 3).isEmpty()) { "a cursor at the last event asks for what is not there" }

        val other = admittedJob("gh153 AC4 the other job делать из мухи слона")
        assertEquals(listOf(1L), jobStore.readEvents(other.id, 0).map { it.sequence }) { "§5's numbers restart at 1 for every job" }
        assertEquals(listOf(1L, 2L, 3L), jobStore.readEvents(job.id, 0).map { it.sequence }) { "another job's events never join this read" }
        assertTrue(jobStore.readEvents(UUID.randomUUID(), 0).isEmpty()) { "an id with no log answers empty, not a verdict about existence" }
        assertThrows<IllegalArgumentException> { jobStore.readEvents(job.id, -1) }
    }

    // ------------------------------------------------- §3 submit and idempotency

    /**
     * §3's replay row: a known key with an equivalent request answers with the
     * stored job and writes nothing further. The two submissions differ only in
     * case and spacing, which §3's normalization erases before the digest is
     * taken.
     */
    @Test
    fun anEqualResubmissionReplaysTheStoredJobAndWritesNothingMore() {
        val owner = newOwner()
        val key = newKey()

        val created = jobStore.submit(owner, key, lookupRequest("gh153 replay делать из мухи слона"))
        val replay = jobStore.submit(owner, key, lookupRequest("  GH153  REPLAY  ДЕЛАТЬ  ИЗ  МУХИ  СЛОНА  "))

        val job = (created as SubmitJobResult.Created).job
        val replayed = (replay as SubmitJobResult.Replay).job
        assertEquals(job.id, replayed.id) { "a known key with an equivalent request is the same job, not a second one" }
        assertEquals(job.status, replayed.status)
        assertEquals(job.createdAt, replayed.createdAt)
        assertEquals(1, countRows("lookup_jobs")) { "a replay creates no job" }
        assertEquals(1, countRows("lookup_job_events")) { "a replay writes no second event" }
    }

    /**
     * §3/§8's other key conflict: the same key with a changed request conflicts
     * and changes nothing — no job, no event, no status, no clock move. Reordered
     * target languages are changed content because §3 makes target order part of
     * the request.
     */
    @Test
    fun aChangedRequestUnderAUsedKeyConflictsAndChangesNothingOnTheJob() {
        val owner = newOwner()
        val key = newKey()

        val created = jobStore.submit(owner, key, lookupRequest("gh153 conflict делать из мухи слона"))
        val job = (created as SubmitJobResult.Created).job
        val before = jobRow(job.id)

        val conflict = jobStore.submit(owner, key, lookupRequest("gh153 conflict делать из мухи слона", listOf(TargetLanguage.EN, TargetLanguage.DE)))

        assertEquals(job.id, (conflict as SubmitJobResult.IdempotencyConflict).job.id) { "the conflict names the job the key is bound to" }
        assertEquals(1, countRows("lookup_jobs")) { "a conflict creates no job" }
        assertEquals(1, countRows("lookup_job_events")) { "a conflict appends no event" }
        assertEquals(before, jobRow(job.id)) { "the conflicted job keeps the status, attempt, lease and clocks it had" }
    }

    /**
     * §3's other 409: an unused key whose canonical lookup key already names a live
     * job is refused instead of admitted, because two live jobs for one phrase are two
     * paid provider calls for one answer. The refusal names the active job to the owner
     * who can follow it with its own token, and it admits nothing — no job row, no
     * event — while the job it refused keeps its status, lease and clocks. Both live
     * states hold a canonical key: `queued`, and `running` under a claim.
     */
    @Test
    fun anUnusedKeyIsRefusedWhileTheOwnersOwnJobForThatCanonicalKeyIsLive() {
        val owner = newOwner()
        val waitingKey = newKey()
        val request = lookupRequest("gh153 in progress own owner делать из мухи слона")
        val active = admittedJob(request.phrase, owner)
        val queuedRow = jobRow(active.id)

        val refused = jobStore.submit(owner, waitingKey, request)

        assertEquals(SubmitJobResult.LookupInProgress(active.id), refused) { "§3 names the active job to the owner who can follow it" }
        assertEquals(1, countRows("lookup_jobs")) { "the refusal admits no job" }
        assertEquals(1, countRows("lookup_job_events")) { "the refusal appends no event" }
        assertEquals(queuedRow, jobRow(active.id)) { "the refused job keeps the status, lease and clocks it had" }

        val claim = requireNotNull(jobStore.claimNext(Instant.now()))
        assertEquals(active.id, claim.jobId)
        assertEquals("running", jobRow(active.id).status)
        val whileRunning = jobStore.submit(newOwner(), newKey(), request)
        assertTrue(whileRunning is SubmitJobResult.LookupInProgress) { "a claimed job holds its canonical key too" }
        assertEquals(1, countRows("lookup_jobs")) { "the running job is still the only live job for that key" }
        assertEquals(1, countRows("lookup_job_events")) { "and a refusal against it writes nothing either" }
    }

    /**
     * The same refusal under another owner withholds the job: §3 gives a caller that
     * cannot reach the active job the same 409 with no `jobId`, because naming a job
     * §4's ordered check would answer `403` tells a stranger that the job exists.
     */
    @Test
    fun anUnusedKeyUnderAnotherOwnerIsRefusedWithoutNamingTheActiveJob() {
        val phrase = "gh153 in progress other owner делать из мухи слона"
        val active = admittedJob(phrase)

        val refusal = jobStore.submit(newOwner(), newKey(), lookupRequest(phrase)) as SubmitJobResult.LookupInProgress

        assertNull(refusal.jobId) { "§3 withholds a job this caller cannot follow" }
        assertEquals("queued", jobRow(active.id).status) { "the job that refused it is still live and still its own" }
        assertEquals(1, countRows("lookup_jobs")) { "the refusal admits no job for the other owner either" }
        assertEquals(1, countRows("lookup_job_events"))
        assertEquals(1, countRowsWhere("lookup_jobs", "status IN ('queued', 'running')")) { "one live job for the canonical key, not two" }
    }

    /**
     * The refusal is about live jobs only. Once the active job is terminal its
     * canonical key is free again, and a key a refusal left unbound is still spendable
     * afterwards — §3 keeps every refusal before admission unbound, which is what makes
     * its "wait and resubmit with a new key" row work at all.
     */
    @Test
    fun aTerminalJobFreesItsCanonicalKeyAndTheRefusedKeyIsSpentByTheNextSubmit() {
        val owner = newOwner()
        val waitingKey = newKey()
        val request = lookupRequest("gh153 terminal frees key делать из мухи слона")
        val active = admittedJob(request.phrase, owner)

        assertEquals(SubmitJobResult.LookupInProgress(active.id), jobStore.submit(owner, waitingKey, request))
        finalizeAsCompleted(active.id)

        val created = jobStore.submit(owner, waitingKey, request) as SubmitJobResult.Created
        assertEquals(2, countRows("lookup_jobs")) { "the key the refusal left unbound is spent by the next submit, once the canonical key is free" }
        assertEquals(1, countRowsWhere("lookup_jobs", "status = 'completed'")) { "the job that blocked it stays terminal" }
        assertEquals("""{"jobId":"${created.job.id}"}""", rawEvents(created.job.id).single().payload) { "the new job carries its own accepted event" }
    }

    /**
     * §3's idempotency scope is the caller: one key string under another owner is
     * a fresh key and its own job, and each owner's resubmission still replays its
     * own job rather than the other's. The two submissions are for two different
     * canonical lookup keys, because §3's other rule — one live job per canonical
     * key, under any owner — is what refuses two jobs for one phrase, not the key.
     */
    @Test
    fun anIdempotencyKeyIsScopedToItsOwnerSoAnotherOwnerStartsItsOwnJob() {
        val ownerA = newOwner()
        val ownerB = newOwner()
        val key = newKey()
        val requestA = lookupRequest("gh153 scoped owner A делать из мухи слона")
        val requestB = lookupRequest("gh153 scoped owner B делать из мухи слона")

        val first = jobStore.submit(ownerA, key, requestA)
        val second = jobStore.submit(ownerB, key, requestB)
        val firstJob = (first as SubmitJobResult.Created).job
        val secondJob = (second as SubmitJobResult.Created).job

        assertTrue(firstJob.id != secondJob.id) { "no caller can spend another caller's key" }
        assertEquals(2, countRows("lookup_jobs"))
        assertEquals("""{"jobId":"${firstJob.id}"}""", rawEvents(firstJob.id).single().payload) { "each admitted job carries its own accepted event" }
        assertEquals("""{"jobId":"${secondJob.id}"}""", rawEvents(secondJob.id).single().payload)
        assertEquals(firstJob.id, jobIdOf(jobStore.submit(ownerA, key, requestA))) { "owner A's resubmission replays owner A's job" }
        assertEquals(secondJob.id, jobIdOf(jobStore.submit(ownerB, key, requestB)))
        assertEquals(2, countRows("lookup_jobs")) { "the two resubmissions created no job" }
        assertEquals(2, countRows("lookup_job_events")) { "the two resubmissions wrote no event" }
    }

    /**
     * Admission is one transaction: a submit whose initial event cannot be written
     * leaves no job either, and §3 leaves the key unbound when admission rolls
     * back, so the same key is spendable afterwards.
     */
    @Test
    fun aSubmitWhoseInitialEventCannotBeWrittenLeavesNoJobAndFreesTheKeyAgain() {
        val owner = newOwner()
        val key = newKey()
        val request = lookupRequest("gh153 rollback делать из мухи слона")

        // A temporary CHECK stands in for a storage failure on the event insert,
        // after the job row insert already succeeded in the same transaction. It
        // is dropped in `finally`, so the shared test database is left exactly as
        // V8 built it.
        jdbc.execute("ALTER TABLE lookup_job_events ADD CONSTRAINT gh153_admission_no_accepted CHECK (event_type <> 'accepted')")
        try {
            assertThrows<DataAccessException> { jobStore.submit(owner, key, request) }
            assertEquals(0, countRows("lookup_jobs")) { "the job row goes back with the event that failed beside it" }
            assertEquals(0, countRows("lookup_job_events"))
        } finally {
            jdbc.execute("ALTER TABLE lookup_job_events DROP CONSTRAINT gh153_admission_no_accepted")
        }

        val retried = jobStore.submit(owner, key, request)
        assertTrue(retried is SubmitJobResult.Created) { "a rolled-back admission leaves the key unused, so it may be spent again" }
    }

    /**
     * The one thing an admission can decide and still not explain: its insert was
     * skipped by a job that stopped being live before the same transaction read it
     * (§5's commit or §7's sweep beat the read). A temporary partial UNIQUE index
     * manufactures that state — a `completed` job holds the temporary index's
     * canonical key, so the insert is skipped, while §3's own live-job rule sees
     * nothing to name — and a statement trigger on the job insert counts the attempts,
     * because a sequence's values are not rolled back with the transaction that took
     * them.
     *
     * The answer has to be bounded, has to be a storage verdict, and has to leave
     * nothing behind: three admissions, each its own transaction with its own insert,
     * then §8's `storage_failure` over a ledger that gained no job and no event, with
     * the key still unspent. A retry loop that never ended would never raise what this
     * asserts, so the same exception is also the proof that the bound exists.
     */
    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun anAdmissionThatCannotSayWhatRefusedItIsRetriedThenAnsweredAsAStorageFailure() {
        val owner = newOwner()
        val key = newKey()
        val request = lookupRequest("gh153 undecided admission делать из мухи слона")
        val terminal = admittedJob(request.phrase, owner)
        // Out of V8's live-job index, so V8 alone would admit this submit: only the
        // temporary index below can refuse it.
        finalizeAsCompleted(terminal.id)

        jdbc.execute("CREATE SEQUENCE gh153_admission_attempts START 1")
        jdbc.execute("CREATE FUNCTION gh153_note_admission_attempt() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN PERFORM nextval('gh153_admission_attempts'); RETURN NULL; END; \$\$")
        jdbc.execute("CREATE TRIGGER gh153_admission_attempt BEFORE INSERT ON lookup_jobs FOR EACH STATEMENT EXECUTE FUNCTION gh153_note_admission_attempt()")
        jdbc.execute("CREATE UNIQUE INDEX gh153_admission_always_conflicts ON lookup_jobs (source_language, normalized_phrase) WHERE status <> 'failed'")
        try {
            assertThrows<DataAccessException> { jobStore.submit(owner, key, request) }

            // The first value this session draws from the sequence is one past every
            // value the failed attempts already drew, so the difference is the number
            // of inserts the store ran.
            val attempts = checkNotNull(jdbc.queryForObject("SELECT nextval('gh153_admission_attempts')", Long::class.java)) - 1L
            assertEquals(3L, attempts) { "the admission is run a bounded number of times, each one its own transaction and insert" }
            assertEquals(1, countRows("lookup_jobs")) { "an admission that cannot be decided admits no job" }
            assertEquals(1, countRows("lookup_job_events")) { "and writes no event" }
        } finally {
            jdbc.execute("DROP TRIGGER gh153_admission_attempt ON lookup_jobs")
            jdbc.execute("DROP FUNCTION gh153_note_admission_attempt()")
            jdbc.execute("DROP INDEX gh153_admission_always_conflicts")
            jdbc.execute("DROP SEQUENCE gh153_admission_attempts")
        }

        val after = jobStore.submit(owner, key, request)
        assertTrue(after is SubmitJobResult.Created) { "every failed attempt left the key unspent, as §3 says a refusal before admission must" }
    }

    /** §3's key rules at the seam's own door: an empty or over-long key is refused, and so is a phrase with no canonical key. */
    @Test
    fun aSubmitRefusesAKeyItCouldNotStoreAndAPhraseWithNoCanonicalKey() {
        val owner = newOwner()
        val job = admittedJob("gh153 refusals делать из мухи слона")

        assertEquals(200, LookupJobStore.MAX_KEY_CODE_POINTS)
        assertThrows<IllegalArgumentException> { jobStore.submit(owner, "", lookupRequest("gh153 refusals делать из мухи слона")) }
        assertThrows<IllegalArgumentException> { jobStore.submit(owner, "k".repeat(201), lookupRequest("gh153 refusals делать из мухи слона")) }
        assertThrows<IllegalArgumentException> { jobStore.submit(owner, newKey(), lookupRequest("   ")) }

        assertEquals(1, countRows("lookup_jobs")) { "a refused submit creates no job: only the admitted one is here" }
        assertEquals(1, countRows("lookup_job_events")) { "a refused submit emits no event" }
    }

    // ---------------------------------------------------------------- §7 claim

    /**
     * §7's claim in one transaction: `queued → running`, `attempt` 1, and a fresh
     * lease token with an expiry 60 seconds on from the claim's own instant —
     * written and returned at the microsecond precision the column holds, so the
     * lease a worker holds is the lease on the row.
     */
    @Test
    fun aClaimMovesTheJobFromQueuedToRunningWithAFreshSixtySecondLease() {
        val job = admittedJob("gh153 claim lease делать из мухи слона")
        val now = Instant.now()

        assertEquals(60L, LookupJobStore.LEASE_SECONDS) { "§7's lease lasts 60 seconds" }
        val claim = requireNotNull(jobStore.claimNext(now))

        assertEquals(job.id, claim.jobId)
        assertEquals(1, claim.attempt)
        assertEquals(now.truncatedTo(ChronoUnit.MICROS).plusSeconds(LookupJobStore.LEASE_SECONDS), claim.leaseExpiresAt)

        val row = jobRow(job.id)
        assertEquals("running", row.status)
        assertEquals(1, row.attempt)
        assertEquals(claim.claimToken, row.leaseToken)
        assertEquals(claim.leaseExpiresAt, row.leaseExpiresAt) { "the stored expiry equals the one the claim reports" }
        assertTrue(!row.updatedAt.isBefore(row.createdAt)) { "claiming wrote the row" }
        assertEquals(1, countRows("lookup_job_events")) { "a claim appends nothing" }
        assertNull(jobStore.claimNext(Instant.now())) { "the job is running, so there is nothing left to claim" }
    }

    /**
     * #169's admission read, the one the worker runs between §7's claim and the
     * pipeline: the job's owner and its request come back from the row exactly as §3
     * stored them — the submitted spelling of the phrase rather than the normalized
     * form, and the target list in the order it was submitted, since order is part of
     * §3's equivalence rule. It is a read: no event is appended, and an id that names
     * no job — never admitted, or purged under §6 — reads as nothing.
     */
    @Test
    fun readAdmittedWorkReturnsTheJobsOwnerAndRequestAsSubmitted() {
        val owner = newOwner()
        val submittedPhrase = "  Делать из Мухи Слона  "
        val jobId = jobIdOf(
            jobStore.submit(
                owner,
                newKey(),
                LookupRequest(submittedPhrase, SourceLanguage.RU, listOf(TargetLanguage.EN, TargetLanguage.DE)),
            ),
        )

        val work = requireNotNull(jobStore.readAdmittedWork(jobId))

        assertEquals(owner, work.owner)
        assertEquals(submittedPhrase, work.request.phrase) { "the row's submitted spelling, not the normalized form" }
        assertEquals(SourceLanguage.RU, work.request.sourceLanguage)
        assertEquals(listOf(TargetLanguage.EN, TargetLanguage.DE), work.request.targetLanguages) { "§3 keeps the target list in submitted order" }
        assertEquals(1, countRows("lookup_job_events")) { "the read writes nothing" }
        assertNull(jobStore.readAdmittedWork(UUID.randomUUID())) { "an id that names no job reads as nothing" }
    }

    /**
     * §7's queue order and budget: claims take the oldest `queued` job first, and
     * two claims are the whole budget — after the second, a re-queued job stays
     * `queued` at `attempt` 2 for §7's sweep to decide, because failing a spent
     * budget is the sweep's work and not the claim's.
     */
    @Test
    fun claimsTakeTheOldestQueuedJobFirstAndStopAtTheTwoClaimBudget() {
        val older = admittedJob("gh153 fifo older делать из мухи слона")
        val newer = admittedJob("gh153 fifo newer делать из мухи слона")
        jdbc.update("UPDATE lookup_jobs SET created_at = ?::timestamptz WHERE id = ?", "2026-12-25T00:00:00Z", older.id)
        jdbc.update("UPDATE lookup_jobs SET created_at = ?::timestamptz WHERE id = ?", "2026-12-25T00:00:01Z", newer.id)

        assertEquals(older.id, requireNotNull(jobStore.claimNext(Instant.now())).jobId) { "the queue is walked oldest first" }
        assertEquals(newer.id, requireNotNull(jobStore.claimNext(Instant.now())).jobId)
        assertNull(jobStore.claimNext(Instant.now())) { "both pending jobs are claimed" }

        assertEquals(2, LookupJobStore.MAX_ATTEMPTS) { "§7 caps a job at two claims" }
        requeueAfterExpiredLease(older.id)
        val secondClaim = requireNotNull(jobStore.claimNext(Instant.now()))
        assertEquals(older.id, secondClaim.jobId)
        assertEquals(2, secondClaim.attempt)

        requeueAfterExpiredLease(older.id)
        assertNull(jobStore.claimNext(Instant.now())) { "a budget-spent job is not claimable" }
        val row = jobRow(older.id)
        assertEquals("queued", row.status) { "the claim leaves a spent budget queued: §7's sweep fails it" }
        assertEquals(2, row.attempt)
        assertNull(row.leaseToken)
    }

    // ---------------------------------------------------------------- §5 events

    /**
     * §5's log: the numbers follow with no gaps, the one terminal frame closes
     * the log, and nothing appends after it — not even by the worker that still
     * holds a live lease.
     */
    @Test
    fun nothingAppendsAfterTheJobsOneTerminalEvent() {
        val job = admittedJob("gh153 terminal делать из мухи слона")
        val claim = requireNotNull(jobStore.claimNext(Instant.now()))

        val events = listOf(appendProgress(claim, "generating"), appendComplete(claim))
        assertEquals(listOf(2L, 3L), events.map { it.sequence }) { "§5's numbers follow with no gaps" }

        val refused = jobStore.append(
            claim,
            LookupJobEventData(LookupJobEventKind.LOOKUP_ERROR, """{"code":"provider_timeout","message":"The lookup provider did not answer in time.","retryable":true}"""),
        )
        assertEquals(AppendEventResult.AlreadyTerminal, refused) { "the log already holds its one terminal event" }
        assertEquals(listOf(1L, 2L, 3L), rawEvents(job.id).map { it.sequence })
        assertEquals(listOf("accepted", "progress", "complete"), rawEvents(job.id).map { it.eventType })
        assertEquals(listOf(3L), jobStore.readEvents(job.id, 2).map { it.sequence })
    }

    /**
     * §5's frame rule, checked where an event enters the ledger: the payload must
     * be exactly one JSON object on one line, since a control character would
     * split the `data:` line a replay frames from it.
     */
    @Test
    fun anEventPayloadMustBeOneSingleLineJsonObject() {
        assertEquals(LookupJobEventKind.PROGRESS, LookupJobEventData(LookupJobEventKind.PROGRESS, """{"phase":"ranking","attempt":1}""").kind)

        assertThrows<IllegalArgumentException> { LookupJobEventData(LookupJobEventKind.PROGRESS, "{\"phase\":\"ranking\",\"attempt\":1}\n") }
        assertThrows<IllegalArgumentException> { LookupJobEventData(LookupJobEventKind.PROGRESS, "{\"phase\":\"gene\trating\"}") }
        assertThrows<IllegalArgumentException> { LookupJobEventData(LookupJobEventKind.PROGRESS, """[{"phase":"ranking"}]""") }
        assertThrows<IllegalArgumentException> { LookupJobEventData(LookupJobEventKind.PROGRESS, """{"phase":"ranking"} {"phase":"validating"}""") }
        assertThrows<IllegalArgumentException> { LookupJobEventData(LookupJobEventKind.PROGRESS, "") }
        assertThrows<IllegalArgumentException> { LookupJobEvent(jobId = UUID.randomUUID(), sequence = 0L, kind = LookupJobEventKind.PROGRESS, payload = "{}", recordedAt = Instant.now()) }
    }

    // ---------------------------------------------------------------- V8 schema

    /**
     * The schema's own pins, driven past them with direct statements: an unknown
     * job state, a third claim's attempt value, a queued job carrying a lease, a
     * token written without its expiry, a second row for one (owner, key) pair, a
     * zero event number, an unknown event name and a second terminal frame are all
     * refused, and every refusal leaves the stored rows exactly as they were.
     */
    @Test
    fun theSchemaRefusesUnknownStatesAnUnpairedLeaseAThirdAttemptAndASecondTerminalFrame() {
        val job = admittedJob("gh153 schema делать из мухи слона")
        val row = jobRow(job.id)

        assertThrows<DataIntegrityViolationException> { jdbc.update("UPDATE lookup_jobs SET status = 'purring' WHERE id = ?", job.id) }
        assertThrows<DataIntegrityViolationException> { jdbc.update("UPDATE lookup_jobs SET attempt = 3 WHERE id = ?", job.id) }
        assertThrows<DataIntegrityViolationException> { jdbc.update("UPDATE lookup_jobs SET lease_token = ? WHERE id = ?", UUID.randomUUID(), job.id) }
        assertThrows<DataIntegrityViolationException> {
            jdbc.update("UPDATE lookup_jobs SET lease_expires_at = ?::timestamptz WHERE id = ?", "2026-12-25T00:00:00Z", job.id)
        }
        assertThrows<DataIntegrityViolationException> { jdbc.update("UPDATE lookup_job_events SET event_type = 'heartbeat' WHERE job_id = ?", job.id) }
        assertThrows<DataIntegrityViolationException> {
            jdbc.update("INSERT INTO lookup_job_events (job_id, seq, event_type, payload, recorded_at) VALUES (?, 0, 'progress', '{}', CURRENT_TIMESTAMP)", job.id)
        }
        // §3's scope at the constraint itself: another job id under the same
        // (owner, key) pair has no place in the table. The row is for a different
        // phrase, so nothing but the pair itself can refuse it.
        assertThrows<DataIntegrityViolationException> {
            insertJobRowDirectly(UUID.randomUUID(), row.ownerId, row.idempotencyKey, "gh153 schema another phrase", "ru")
        }
        assertEquals(jobRow(job.id), row) { "every refused statement wrote nothing" }

        val claim = requireNotNull(jobStore.claimNext(Instant.now()))
        appendComplete(claim)
        assertThrows<DataIntegrityViolationException>(
            "§5's one terminal frame per job is a UNIQUE index, not only a store rule",
        ) {
            jdbc.update(
                "INSERT INTO lookup_job_events (job_id, seq, event_type, payload, recorded_at) VALUES (?, 9, 'lookup_error', '{}', CURRENT_TIMESTAMP)",
                job.id,
            )
        }
        assertEquals(listOf(1L, 2L), rawEvents(job.id).map { it.sequence }) { "the refused second terminal frame left nothing behind" }
        assertEquals(1, countRows("lookup_jobs")) { "none of the refused statements created a job" }
    }

    /**
     * §3's one live job per canonical lookup key at the index itself, driven past it
     * with direct rows: a second `queued` row for one `(source_language,
     * normalized_phrase)` is refused whatever its owner and key, the same phrase under
     * another source language is another canonical key and takes its own row, and the
     * predicate keeps the rule about live jobs only — the same pair takes a second live
     * row once the first is terminal, which is where §3's "wait and resubmit with a new
     * key" finally rests.
     */
    @Test
    fun theSchemaKeepsOneLiveJobPerCanonicalKeyAndFreesTheKeyWhenTheJobTurnsTerminal() {
        val phrase = "gh153 one active делать из мухи слона"
        val job = admittedJob(phrase)

        assertThrows<DataIntegrityViolationException> {
            insertJobRowDirectly(UUID.randomUUID(), newOwner().value, newKey(), phrase, "ru")
        }
        assertEquals(1, countRows("lookup_jobs")) { "the refused second live job left nothing behind" }

        // Another source language is another canonical key, the same pair of columns
        // V1's card_documents is keyed on.
        assertEquals(1, insertJobRowDirectly(UUID.randomUUID(), newOwner().value, newKey(), phrase, "de"))
        assertEquals(2, countRows("lookup_jobs"))
        assertEquals(2, countRowsWhere("lookup_jobs", "status IN ('queued', 'running')")) { "both live rows hold their own canonical key" }

        finalizeAsCompleted(job.id)
        assertEquals(1, insertJobRowDirectly(UUID.randomUUID(), newOwner().value, newKey(), phrase, "ru")) { "a terminal job no longer holds its canonical key" }
        assertEquals(3, countRows("lookup_jobs"))
        assertEquals(1, countRowsWhere("lookup_jobs", "source_language = 'ru' AND status IN ('queued', 'running')")) { "one live job per canonical key, still" }
        assertEquals(1, countRows("lookup_job_events")) { "rows written straight in carry no log: only the admitted job has one" }
    }

    /** §6's purge deletes the job row, and the whole log goes with it. */
    @Test
    fun deletingAJobRemovesItsWholeEventLog() {
        val job = admittedJob("gh153 cascade делать из мухи слона")
        val claim = requireNotNull(jobStore.claimNext(Instant.now()))
        appendProgress(claim, "generating")
        assertEquals(2, rawEvents(job.id).size)

        assertEquals(1, jdbc.update("DELETE FROM lookup_jobs WHERE id = ?", job.id))
        assertTrue(rawEvents(job.id).isEmpty()) { "§6's purge leaves no orphan events behind" }
    }

    // ---------------------------------------------------------------- helpers

    /** The contract's request shape: §3's fixed `de, en` target order under RU. */
    private fun lookupRequest(phrase: String, targetLanguages: List<TargetLanguage> = listOf(TargetLanguage.DE, TargetLanguage.EN)) =
        LookupRequest(phrase, SourceLanguage.RU, targetLanguages)

    /** A fresh owner per call, so no test depends on another test's key or job. */
    private fun newOwner() = LookupOwnerId(UUID.randomUUID())

    private fun newKey() = "gh153-" + UUID.randomUUID()

    /** Submits under [owner] and a fresh key and returns the admitted job. */
    private fun admittedJob(phrase: String, owner: LookupOwnerId = newOwner()): LookupJob {
        val result = jobStore.submit(owner, newKey(), lookupRequest(phrase))
        return (result as SubmitJobResult.Created).job
    }

    /** The job a [SubmitJobResult] names, whichever way the submit resolved. */
    private fun jobIdOf(result: SubmitJobResult): UUID = when (result) {
        is SubmitJobResult.Created -> result.job.id
        is SubmitJobResult.Replay -> result.job.id
        is SubmitJobResult.IdempotencyConflict -> result.job.id
        is SubmitJobResult.LookupInProgress -> result.jobId ?: error("the refusal named no job, so it has no job id to report")
    }

    /**
     * §5 and §7's terminal commit is the worker ticket's, so the suite ends a job's
     * life with the statement that operation settles the row with — status
     * `completed` and its lease cleared — which is also what leaves the job's
     * canonical lookup key free for the next submit. No store method writes a
     * terminal status.
     */
    private fun finalizeAsCompleted(jobId: UUID) {
        jdbc.update(
            "UPDATE lookup_jobs SET status = 'completed', lease_token = NULL, lease_expires_at = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
            jobId,
        )
    }

    /**
     * One `queued` job row written straight into V8 with the columns a submit
     * fills. The suite needs rows the store cannot produce: a second live job on a
     * canonical key the store would refuse, one under a source language no request
     * type can carry, and one whose key pair duplicates another's.
     */
    private fun insertJobRowDirectly(id: UUID, ownerId: UUID, key: String, normalizedPhrase: String, sourceLanguage: String): Int =
        jdbc.update(
            "INSERT INTO lookup_jobs (id, owner_id, idempotency_key, phrase, normalized_phrase, source_language, target_languages, request_digest, status, attempt, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ARRAY['de','en']::text[], ?, 'queued', 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            id, ownerId, key, normalizedPhrase, normalizedPhrase, sourceLanguage, "0".repeat(64),
        )

    /**
     * The one claim in a claim list that must hold exactly one; the message names
     * the tokens it actually held.
     */
    private fun singleClaim(claims: List<JobClaim?>): JobClaim {
        val present = claims.filterNotNull()
        require(present.size == 1) { "expected exactly one claim, got ${claims.map { it?.claimToken }}" }
        return present.single()
    }

    /**
     * A store on its own JDBC connection source: every statement it runs opens
     * its own connection unless a transaction holds one, which is what makes two
     * of these stores two PostgreSQL connections.
     */
    private fun storeOnOwnConnection(): JooqLookupJobStore {
        val url = "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_SERVICE_PORT)}/${postgres.databaseName}"
        return JooqLookupJobStore(DriverManagerDataSource(url, postgres.username, postgres.password))
    }

    /**
     * Runs [operations] on one thread each, every thread waiting on one latch
     * until all of them have arrived, so no statement of either operation can run
     * before both operations are under way. Results come back in the order the
     * operations were given, and a failure in any thread is rethrown here instead
     * of dying on the thread that hit it.
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T> racing(operations: List<() -> T>): List<T> {
        val arrived = CountDownLatch(operations.size)
        val release = CountDownLatch(1)
        val results = MutableList<Any?>(operations.size) { null }
        val failure = AtomicReference<Throwable?>(null)

        val threads = operations.mapIndexed { index, operation ->
            Thread {
                arrived.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "the racing latch was never released" }
                try {
                    results[index] = operation()
                } catch (thrown: Throwable) {
                    failure.compareAndSet(null, thrown)
                }
            }.apply {
                isDaemon = true
                name = "gh153-race-$index"
                start()
            }
        }

        check(arrived.await(30, TimeUnit.SECONDS)) { "the racing threads never arrived" }
        release.countDown()
        threads.forEach { thread -> thread.join(30_000) }
        check(threads.all { !it.isAlive }) { "a racing thread did not finish within 30s" }
        failure.get()?.let { throw it }
        return results.map { it as T }
    }

    /**
     * §7's lease sweep's re-queue, run directly here because the sweep itself is
     * worker scheduling and outside this ticket: an expired lease is cleared and
     * the job goes back to `queued`, which is what makes the next claim a
     * different owner.
     */
    private fun requeueAfterExpiredLease(jobId: UUID) {
        jdbc.update(
            "UPDATE lookup_jobs SET status = 'queued', lease_token = NULL, lease_expires_at = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
            jobId,
        )
    }

    private fun appendProgress(claim: JobClaim, phase: String): LookupJobEvent {
        val result = jobStore.append(claim, LookupJobEventData(LookupJobEventKind.PROGRESS, """{"phase":"$phase","attempt":1}"""))
        return (result as AppendEventResult.Appended).event
    }

    private fun appendComplete(claim: JobClaim): LookupJobEvent {
        val result = jobStore.append(
            claim,
            LookupJobEventData(LookupJobEventKind.COMPLETE, """{"card":{"id":"2d9e0a0a-0a0a-4a0a-8a0a-0a0a0a0a0a0a","revision":1},"servedFrom":"generated"}"""),
        )
        return (result as AppendEventResult.Appended).event
    }

    private fun countRows(table: String): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table", Int::class.java))

    private fun countRowsWhere(table: String, predicate: String): Int =
        checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table WHERE $predicate", Int::class.java))

    /** An event row straight from V8's columns, so a wire-shaped assertion never depends on the store. */
    private fun rawEvents(jobId: UUID): List<RawEvent> =
        jdbc.query(
            "SELECT seq, event_type, payload, recorded_at FROM lookup_job_events WHERE job_id = ? ORDER BY seq",
            { rs, _ ->
                RawEvent(
                    sequence = rs.getLong("seq"),
                    eventType = rs.getString("event_type"),
                    payload = rs.getString("payload"),
                    recordedAt = rs.getObject("recorded_at", OffsetDateTime::class.java).toInstant(),
                )
            },
            jobId,
        )

    /** A job row straight from V8's columns. */
    private fun jobRow(id: UUID): JobRow =
        jdbc.query(
            "SELECT owner_id, idempotency_key, status, attempt, lease_token, lease_expires_at, created_at, updated_at " +
                "FROM lookup_jobs WHERE id = ?",
            { rs, _ ->
                JobRow(
                    ownerId = rs.getObject("owner_id", UUID::class.java),
                    idempotencyKey = rs.getString("idempotency_key"),
                    status = rs.getString("status"),
                    attempt = rs.getInt("attempt"),
                    leaseToken = rs.getObject("lease_token", UUID::class.java),
                    leaseExpiresAt = rs.getObject("lease_expires_at", OffsetDateTime::class.java)?.toInstant(),
                    createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                    updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
                )
            },
            id,
        ).single()

    /** One stored event, as its columns hold it. */
    private data class RawEvent(val sequence: Long, val eventType: String, val payload: String, val recordedAt: Instant)

    /** One stored job, as its columns hold it. */
    private data class JobRow(
        val ownerId: UUID,
        val idempotencyKey: String,
        val status: String,
        val attempt: Int,
        val leaseToken: UUID?,
        val leaseExpiresAt: Instant?,
        val createdAt: Instant,
        val updatedAt: Instant,
    )
}
