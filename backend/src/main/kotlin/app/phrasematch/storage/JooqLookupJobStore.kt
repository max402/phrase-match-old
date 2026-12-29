package app.phrasematch.storage

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.lookup.AppendEventResult
import app.phrasematch.lookup.JobClaim
import app.phrasematch.lookup.JobWork
import app.phrasematch.lookup.LookupJob
import app.phrasematch.lookup.LookupJobEventData
import app.phrasematch.lookup.LookupJobEvent
import app.phrasematch.lookup.LookupJobEventKind
import app.phrasematch.lookup.LookupJobStatus
import app.phrasematch.lookup.LookupJobStore
import app.phrasematch.lookup.SubmitJobResult
import app.phrasematch.storage.jooq.tables.LookupJobEvents
import app.phrasematch.storage.jooq.tables.LookupJobs
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * GH-153: the [LookupJobStore] on jOOQ against PostgreSQL, over the V8
 * `lookup_jobs` and `lookup_job_events` tables, in the same shape as
 * [JooqSessionStore] and [JooqPrincipalDataStore] — generated models (#147),
 * `DSL.using(dataSource)`, one unit of work per operation, finished values out.
 *
 * Every operation is a transaction, and each one is a single decision the
 * database makes rather than a race the caller has to survive:
 *
 * - [submit] is one admission transaction whose insert carries a target-less
 *   `ON CONFLICT DO NOTHING`, because two rules can refuse that insert: the UNIQUE
 *   (owner, key) pair, and V8's `lookup_jobs_one_active_per_canonical_key` — §3's
 *   `lookup_in_progress`, which is what stops one phrase holding two live jobs and
 *   so two provider calls. Exactly one concurrent transaction reports an inserted
 *   row and writes the `accepted` event. A zero-row insert is PostgreSQL's settled
 *   answer for either rule — it waits out an in-flight insert of a conflicting row
 *   before it reports the skip — and the read that follows says which rule refused
 *   it, in §3's order: this owner's key first (replay or `idempotency_conflict`),
 *   then the job that is `queued` or `running` for that canonical key
 *   (`lookup_in_progress`, named only for the owner who can follow it), then
 *   nothing this transaction can name, which is run again a bounded number of times
 *   because the blocking row went terminal between the insert and the read. The row
 *   and its first event are one transaction, so a submit that failed anywhere after
 *   admission leaves no job *and* no event, which is what keeps the spent key
 *   reusable after a rolled-back admission — and the in-progress refusal admits no
 *   row either, so §3's rule that a refusal before admission leaves the key unused
 *   covers it too.
 * - [findJob] is one read of one primary key through the same [readJob] every
 *   owner and key read already uses — no lock and no ownership verdict, because
 *   §4's ordered check belongs to the routes and an absent row is that check's
 *   input rather than its answer.
 * - [findBoundJob] is the same read by the (owner, key) binding #309's route
 *   asks about before it charges a submit to the rate limiter: no lock, no
 *   digest comparison, and an unspent key answers `null`.
 * - [claimNext] picks the oldest budgeted `queued` row `FOR UPDATE SKIP LOCKED`
 *   and updates that locked row in the same transaction, so two workers racing
 *   for one pending job cannot both claim it: one locks it, the other skips it
 *   and finds nothing. The `status = 'queued'` guard on the update is a second
 *   lock on the row the transaction already holds, never the decision itself.
 * - [append] decides ownership inside the transaction it writes in: the job row
 *   is read `FOR UPDATE` under the caller's claim token and unexpired lease, so
 *   the check and the number assigned from the same locked row cannot be
 *   separated by a sweep or a newer claim. A lapsed or superseded claim writes
 *   nothing at all, which is §7's whole point: a worker whose lease died during
 *   a slow provider call cannot append to — or finalize — a job another worker
 *   took.
 * - [readEvents] is one ordered index read of the event primary key, exclusive
 *   of the cursor.
 * - [readAdmittedWork] is one read of a job row's own admission record — its
 *   owner and the request as submitted — the values [claimNext] does not return.
 *   It is not a claim and takes no lock: the row is read as committed, and the
 *   fencing that decides whether the caller may act on what it read is the
 *   fencing on [append] and on the worker's commit, not this read.
 *
 * Clocks: `created_at`, `updated_at` and `recorded_at` are filled by the
 * database's own `CURRENT_TIMESTAMP`, which PostgreSQL holds constant for the
 * whole transaction, and every lease check in [append] is judged against that same
 * clock — an append asks the database whether the expiry has passed, never its
 * caller. The one instant that arrives from outside is [claimNext]'s `now`: the
 * expiry is that instant plus §7's lease, truncated to the microsecond
 * `timestamptz` keeps before it is both stored and returned (the [forPostgres]
 * decision), so the expiry a worker holds is the expiry on the row. It is *written*
 * from the caller's clock and *compared* against the database's, so the caller's
 * clock has to be kept in step with the database host: a worker behind that host
 * claims a lease shorter than the 60 seconds it thinks it has, and at 60 seconds or
 * more of drift every append it makes answers [AppendEventResult.ClaimLost]; a
 * worker ahead of it keeps a dead lease alive too long for §7's sweep.
 *
 * Status is written in exactly one direction here: [claimNext] moves a row
 * `queued → running`. Nothing in this store writes `completed` or `failed`:
 * §5's terminal frames are committed inside the worker's wider persistence
 * transaction, with the card and the history entry, and that transaction is the
 * worker ticket's to open — which is why a production worker must not write a
 * terminal event kind through [append] at all, as [LookupJobStore.append] spells
 * out. Likewise the lease *renewal* §7 asks a live worker for, and the sweep that
 * re-queues an expired one, are worker work; the schema and the fencing checks
 * below are what makes them decidable.
 */
@Repository
class JooqLookupJobStore(dataSource: DataSource) : LookupJobStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val jobs = LookupJobs.LOOKUP_JOBS

    private val events = LookupJobEvents.LOOKUP_JOB_EVENTS

    /**
     * The database's own clock, typed exactly like the `timestamptz` columns it
     * fills, so it can be written and compared without a session-timezone
     * conversion anywhere in between.
     */
    private val databaseNow: Field<OffsetDateTime> =
        DSL.field("CURRENT_TIMESTAMP", SQLDataType.TIMESTAMPWITHTIMEZONE)

    /** §5's terminal event names: the log's one terminal frame is one of these. */
    private val terminalEventTypes = LookupJobEventKind.entries.filter { it.terminal }.map { it.wireValue }

    /**
     * §3/§4's live job states, and the predicate of V8's
     * `lookup_jobs_one_active_per_canonical_key`: the two states a submit's
     * `lookup_in_progress` refusal is about, and the only two a job can be in while
     * its canonical lookup key is still held.
     */
    private val activeJobStatuses = listOf(LookupJobStatus.QUEUED, LookupJobStatus.RUNNING).map { it.wireValue }

    override fun submit(owner: LookupOwnerId, key: String, request: LookupRequest, accountPrincipal: UUID?): SubmitJobResult {
        val keyLength = PhraseNormalization.codePointLength(key)
        require(keyLength in 1..LookupJobStore.MAX_KEY_CODE_POINTS) {
            "idempotency key must be 1-${LookupJobStore.MAX_KEY_CODE_POINTS} characters, got $keyLength"
        }
        val normalizedPhrase = PhraseNormalization.normalize(request.phrase)
        require(normalizedPhrase.isNotEmpty()) {
            "the request's phrase normalizes to nothing, so it has no canonical lookup key"
        }
        val digest = LookupJobStore.requestDigest(request)

        return translatingFailures("the lookup job was not submitted") {
            var admitted: SubmitJobResult? = null
            var attemptsRun = 0
            while (admitted == null && attemptsRun < MAX_ADMISSION_ATTEMPTS) {
                attemptsRun++
                admitted = admit(Admission(owner, accountPrincipal, key, request, normalizedPhrase, digest, UUID.randomUUID()))
            }
            // The only way here is the race [admit] describes: every attempt was
            // refused by a job that had already stopped being live by the time that
            // same attempt read. Nothing was admitted and no key was bound, so what
            // the caller is owed is §8's `storage_failure` — retryable, over a key it
            // may still spend.
            admitted ?: throw JooqDataAccessException(
                "the admission of the key \"$key\" was run $MAX_ADMISSION_ATTEMPTS times and never found the job that refused it",
            )
        }
    }

    /**
     * One admission transaction (§3's Admission): the insert under every unique rule
     * of the table, then — when the insert was skipped — the read that says which
     * rule skipped it.
     *
     * `ON CONFLICT DO NOTHING` carries no conflict target because two rules can
     * refuse this insert, and the insert cannot tell them apart: the UNIQUE
     * (owner, key) pair, and V8's partial UNIQUE index that keeps one `queued` or
     * `running` job per canonical lookup key. Zero rows is PostgreSQL's settled
     * answer for either — it waits out an in-flight insert of a conflicting row
     * before reporting the skip — so [resolvedAgainst] is the decision, not a guess
     * from an error code.
     *
     * `null` is the one case no read can name: a row that was still live when this
     * transaction's insert was refused and went terminal — §5's commit, or §7's
     * sweep — before this transaction's own read looked at it. Nothing was written
     * and no key was bound, so the caller may run the whole admission again.
     */
    private fun admit(admission: Admission): SubmitJobResult? =
        dsl.transactionResult { configuration ->
            val tx = DSL.using(configuration)

            val inserted = tx.insertInto(jobs)
                .set(jobs.ID, admission.jobId)
                .set(jobs.OWNER_ID, admission.owner.value)
                // #297: the account behind a signed-in submit, or null for an
                // anonymous one — the device-token owner above is stored either
                // way, and a replay never rewrites either column.
                .set(jobs.PRINCIPAL_ID, admission.accountPrincipal)
                .set(jobs.IDEMPOTENCY_KEY, admission.key)
                .set(jobs.PHRASE, admission.request.phrase)
                .set(jobs.NORMALIZED_PHRASE, admission.normalizedPhrase)
                .set(jobs.SOURCE_LANGUAGE, admission.request.sourceLanguage.wireValue)
                .set(jobs.TARGET_LANGUAGES, admission.request.targetLanguages.map { it.wireValue }.toTypedArray())
                .set(jobs.REQUEST_DIGEST, admission.digest)
                .set(jobs.STATUS, LookupJobStatus.QUEUED.wireValue)
                .set(jobs.ATTEMPT, 0)
                .set(jobs.CREATED_AT, databaseNow)
                .set(jobs.UPDATED_AT, databaseNow)
                .onConflictDoNothing()
                .execute()

            if (inserted != 1) {
                resolvedAgainst(tx, admission)
            } else {
                // §5's first event of an admitted job, in the admission
                // transaction itself: this job now has a log whatever else
                // this transaction's statements did.
                writeEvent(
                    tx,
                    LookupJobEventData(
                        LookupJobEventKind.ACCEPTED,
                        acceptedPayload(admission.jobId),
                    ),
                    admission.jobId,
                    sequenceAfter(tx, admission.jobId),
                )
                val admittedJob = checkNotNull(readJob(tx, jobs.ID.eq(admission.jobId))) {
                    "the job this transaction inserted is not readable after the insert"
                }.job
                SubmitJobResult.Created(admittedJob)
            }
        }

    /**
     * What a skipped admission means, decided by reading §3's two rows in §3's
     * order: its known-key rows first, then its unknown-key row. `null` is the
     * third answer — nothing here can say what refused the insert.
     */
    private fun resolvedAgainst(tx: DSLContext, admission: Admission): SubmitJobResult? {
        // A key this owner has spent resolves against the job it is bound to no
        // matter which rule skipped the insert, so it is read first.
        val bound = readJob(tx, jobs.OWNER_ID.eq(admission.owner.value).and(jobs.IDEMPOTENCY_KEY.eq(admission.key)))
        if (bound != null) {
            return if (bound.requestDigest == admission.digest) {
                SubmitJobResult.Replay(bound.job)
            } else {
                // §8's idempotency_conflict: the job keeps everything it had,
                // and nothing below runs because no write follows.
                SubmitJobResult.IdempotencyConflict(bound.job)
            }
        }

        // §3's unknown-key row: the canonical lookup key already names a live job,
        // whose owner may or may not be this one. V8's partial UNIQUE index is what
        // makes this one read and not a choice between candidates.
        val active = readJob(
            tx,
            jobs.SOURCE_LANGUAGE.eq(admission.request.sourceLanguage.wireValue)
                .and(jobs.NORMALIZED_PHRASE.eq(admission.normalizedPhrase))
                .and(jobs.STATUS.`in`(activeJobStatuses)),
        ) ?: return null

        // §3: the job is named only to the owner who can follow it. §4's ordered
        // check answers any other caller 403, so naming it would leak a job that
        // caller cannot read.
        return SubmitJobResult.LookupInProgress(active.job.id.takeIf { active.job.owner == admission.owner })
    }

    override fun findBoundJob(owner: LookupOwnerId, key: String): LookupJob? =
        translatingFailures("the lookup job bound to the idempotency key was not read") {
            // #309: one read of the (owner, key) binding, through the same row
            // shape every owner and key read uses — the same condition
            // [resolvedAgainst] reads a bound key under, and no lock, because
            // the route uses only whether a row is there. A key this owner has
            // never spent answers `null`, which is the fresh-submit answer.
            readJob(dsl, jobs.OWNER_ID.eq(owner.value).and(jobs.IDEMPOTENCY_KEY.eq(key)))?.job
        }

    override fun findJob(jobId: UUID): LookupJob? =
        translatingFailures("the lookup job was not read") {
            // One read of one primary key, through the same row shape every
            // owner and key read uses. No ownership decision is made here and no
            // row is locked: §4's ordered check belongs to the routes, which is
            // why an unknown id arrives as `null` rather than as a verdict.
            readJob(dsl, jobs.ID.eq(jobId))?.job
        }

    override fun claimNext(now: Instant): JobClaim? {
        // Microseconds before either use: the expiry is written and returned from
        // this one value, so the lease a worker holds is the lease on the row.
        val leaseExpiresAt = now.truncatedTo(ChronoUnit.MICROS).plusSeconds(LookupJobStore.LEASE_SECONDS)
        val claimToken = UUID.randomUUID()

        val claim: JobClaim? = translatingFailures("no lookup job was claimed") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The queue order (§7: oldest first) and the claim budget in the
                // selection itself, and SKIP LOCKED so a job another worker is
                // claiming is passed over rather than waited for: one pending row
                // yields one claim, and the racing worker answers "nothing to do".
                val candidate = tx.select(jobs.ID, jobs.ATTEMPT)
                    .from(jobs)
                    .where(jobs.STATUS.eq(LookupJobStatus.QUEUED.wireValue))
                    .and(jobs.ATTEMPT.lt(LookupJobStore.MAX_ATTEMPTS))
                    .orderBy(jobs.CREATED_AT, jobs.ID)
                    .limit(1)
                    .forUpdate()
                    .skipLocked()
                    .fetchOne()
                    ?: return@transactionResult null

                val claimedAttempt = tx.update(jobs)
                    .set(jobs.STATUS, LookupJobStatus.RUNNING.wireValue)
                    .set(jobs.ATTEMPT, jobs.ATTEMPT.plus(1))
                    .set(jobs.LEASE_TOKEN, claimToken)
                    .set(jobs.LEASE_EXPIRES_AT, leaseExpiresAt.atOffset(ZoneOffset.UTC))
                    .set(jobs.UPDATED_AT, databaseNow)
                    .where(jobs.ID.eq(candidate[jobs.ID]))
                    .and(jobs.STATUS.eq(LookupJobStatus.QUEUED.wireValue))
                    .returning(jobs.ATTEMPT)
                    .fetchOne()
                    ?: error("the job this transaction locked was no longer queued when it was claimed")

                JobClaim(
                    jobId = candidate[jobs.ID],
                    claimToken = claimToken,
                    attempt = claimedAttempt[jobs.ATTEMPT],
                    leaseExpiresAt = leaseExpiresAt,
                )
            }
        }
        return claim
    }

    override fun readAdmittedWork(jobId: UUID): JobWork? =
        translatingFailures("the admitted lookup job was not read") {
            // One read of the row's own admission record: the owner it was admitted
            // under and the request exactly as §3 stored it, including the submitted
            // spelling of the phrase and the target list in submitted order.
            dsl.select(jobs.OWNER_ID, jobs.PHRASE, jobs.SOURCE_LANGUAGE, jobs.TARGET_LANGUAGES)
                .from(jobs)
                .where(jobs.ID.eq(jobId))
                .fetchOne()
                ?.let { row ->
                    JobWork(
                        owner = LookupOwnerId(row[jobs.OWNER_ID]),
                        request = LookupRequest(
                            phrase = row[jobs.PHRASE],
                            sourceLanguage = sourceLanguageOf(row[jobs.SOURCE_LANGUAGE]),
                            targetLanguages = row[jobs.TARGET_LANGUAGES].map { stored -> targetLanguageOf(stored) },
                        ),
                    )
                }
        }

    override fun append(claim: JobClaim, event: LookupJobEventData): AppendEventResult =
        translatingFailures("no lookup job event was appended") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // §7's fence, taken as a row lock: the check and the number read
                // from the same locked row are decided together, so ownership
                // cannot move between them. A row that carries another token, or
                // a lease whose expiry the database's clock is already past,
                // matches nothing here — and no write follows.
                val held = tx.select(jobs.ID)
                    .from(jobs)
                    .where(jobs.ID.eq(claim.jobId))
                    .and(jobs.LEASE_TOKEN.eq(claim.claimToken))
                    .and(jobs.LEASE_EXPIRES_AT.gt(databaseNow))
                    .forUpdate()
                    .fetchOne()
                    ?: return@transactionResult AppendEventResult.ClaimLost

                // §5 puts nothing after a job's one terminal event.
                val terminalAlreadyWritten = tx.selectOne()
                    .from(events)
                    .where(events.JOB_ID.eq(claim.jobId).and(events.EVENT_TYPE.`in`(terminalEventTypes)))
                    .fetchOne() != null
                if (terminalAlreadyWritten) {
                    return@transactionResult AppendEventResult.AlreadyTerminal
                }

                val written = writeEvent(tx, event, held[jobs.ID], sequenceAfter(tx, held[jobs.ID]))
                AppendEventResult.Appended(written)
            }
        }

    override fun readEvents(jobId: UUID, after: Long): List<LookupJobEvent> {
        require(after >= 0L) { "the event cursor must not be negative, got $after" }

        return translatingFailures("the lookup job event log was not read") {
            dsl.select(events.JOB_ID, events.SEQ, events.EVENT_TYPE, events.PAYLOAD, events.RECORDED_AT)
                .from(events)
                // The cursor is exclusive of the event the caller already has, and
                // the job predicate comes before it so a cursor copied from
                // another job can only ever narrow this job's own log.
                .where(events.JOB_ID.eq(jobId).and(events.SEQ.gt(after)))
                .orderBy(events.SEQ)
                .fetch()
                .map { row ->
                    LookupJobEvent(
                        jobId = row[events.JOB_ID],
                        sequence = row[events.SEQ],
                        kind = eventKindOf(row[events.EVENT_TYPE]),
                        payload = row[events.PAYLOAD],
                        recordedAt = row.get(events.RECORDED_AT, Instant::class.java),
                    )
                }
        }
    }

    /**
     * One event row, stamped by the database and read back in the statement that
     * wrote it, so the number and the time the caller is told match the row.
     * [sequence] comes from [sequenceAfter], which the caller computed while
     * holding the job row this event belongs to.
     */
    private fun writeEvent(
        tx: DSLContext,
        event: LookupJobEventData,
        jobId: UUID,
        sequence: Long,
    ): LookupJobEvent {
        val stored = tx.insertInto(events)
            .set(events.JOB_ID, jobId)
            .set(events.SEQ, sequence)
            .set(events.EVENT_TYPE, event.kind.wireValue)
            .set(events.PAYLOAD, event.payload)
            .set(events.RECORDED_AT, databaseNow)
            .returning(events.RECORDED_AT)
            .fetchOne()
            ?: error("the event this transaction inserted is not readable after the insert")

        return LookupJobEvent(
            jobId = jobId,
            sequence = sequence,
            kind = event.kind,
            payload = event.payload,
            recordedAt = stored[events.RECORDED_AT].toInstant(),
        )
    }

    /**
     * The number after [jobId]'s highest one, or 1 when its log is empty: §5's
     * no-gaps numbering. Callers hold the job row's lock, so no concurrent
     * append can be between this read and the insert that uses it.
     */
    private fun sequenceAfter(tx: DSLContext, jobId: UUID): Long =
        tx.select(DSL.coalesce(DSL.max(events.SEQ), DSL.value(0L)))
            .from(events)
            .where(events.JOB_ID.eq(jobId))
            .fetchOne()!!
            .value1() + 1L

    /** §5's `accepted` payload, `{"jobId":"…"}` — the job's own id, nothing else. */
    private fun acceptedPayload(jobId: UUID): String =
        DomainJson.mapper.writeValueAsString(mapOf("jobId" to jobId.toString()))

    /** The stored job under [condition] — every owner and key read passes through here. */
    private fun readJob(tx: DSLContext, condition: Condition): StoredJob? =
        tx.select(
            jobs.ID,
            jobs.OWNER_ID,
            jobs.IDEMPOTENCY_KEY,
            jobs.STATUS,
            jobs.ATTEMPT,
            jobs.CREATED_AT,
            jobs.UPDATED_AT,
            jobs.REQUEST_DIGEST,
        )
            .from(jobs)
            .where(condition)
            .fetchOne()
            ?.let { row ->
                StoredJob(
                    job = LookupJob(
                        id = row[jobs.ID],
                        owner = LookupOwnerId(row[jobs.OWNER_ID]),
                        idempotencyKey = row[jobs.IDEMPOTENCY_KEY],
                        status = jobStatusOf(row[jobs.STATUS]),
                        attempt = row[jobs.ATTEMPT],
                        createdAt = row.get(jobs.CREATED_AT, Instant::class.java),
                        updatedAt = row.get(jobs.UPDATED_AT, Instant::class.java),
                    ),
                    requestDigest = row[jobs.REQUEST_DIGEST],
                )
            }

    private fun jobStatusOf(stored: String): LookupJobStatus =
        LookupJobStatus.entries.firstOrNull { it.wireValue == stored }
            ?: error("stored job carries unknown status \"$stored\"")

    private fun eventKindOf(stored: String): LookupJobEventKind =
        LookupJobEventKind.entries.firstOrNull { it.wireValue == stored }
            ?: error("stored event carries unknown type \"$stored\"")

    private fun sourceLanguageOf(stored: String): SourceLanguage =
        SourceLanguage.entries.firstOrNull { it.wireValue == stored }
            ?: error("stored job carries unknown source language \"$stored\"")

    private fun targetLanguageOf(stored: String): TargetLanguage =
        TargetLanguage.entries.firstOrNull { it.wireValue == stored }
            ?: error("stored job carries unknown target language \"$stored\"")

    /**
     * jOOQ reports a failed statement as its own `DataAccessException` (after its
     * own rollback, inside a transaction), outside Spring's DAO hierarchy. The
     * job routes' storage verdict — 503 `storage_failure` (§8) — is decided on
     * that hierarchy, so the failure is translated at this boundary rather than
     * leaking a jOOQ type into the HTTP layer. [submit] raises the same type itself
     * when its admission cannot be decided at all (see [admit]), so that verdict —
     * §8's `storage_failure`, retryable, over a key that was never bound — travels
     * the same path as a failed statement instead of becoming a different one.
     */
    private fun <T> translatingFailures(task: String, statements: () -> T): T =
        try {
            statements()
        } catch (failure: JooqDataAccessException) {
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException(task, "", sql)
        }

    /** A stored job plus the one field [submit] compares and never reports. */
    private data class StoredJob(val job: LookupJob, val requestDigest: String)

    /**
     * One admission attempt: everything §3's Admission writes, in both forms the
     * table wants it — [request] as submitted, and the canonical values derived from
     * it ([normalizedPhrase] and [digest]) — plus #297's [accountPrincipal], the
     * account behind a signed-in submit or null for an anonymous one, plus the id
     * this attempt would insert, so a retried admission is a whole new unit of work
     * over a row of its own rather than a second look at a row it already failed on.
     */
    private data class Admission(
        val owner: LookupOwnerId,
        val accountPrincipal: UUID?,
        val key: String,
        val request: LookupRequest,
        val normalizedPhrase: String,
        val digest: String,
        val jobId: UUID,
    )

    private companion object {
        /**
         * How often [submit] runs its admission before giving up on it. Only the race
         * [admit] describes reaches a second attempt, and every attempt is one short
         * transaction that writes nothing, so a few runs outlast the terminal commit or
         * sweep that beat the first read — and the bound is what makes a contention
         * this ledger cannot explain end as §8's `storage_failure` instead of a loop no
         * caller can bound.
         */
        const val MAX_ADMISSION_ATTEMPTS = 3
    }
}
