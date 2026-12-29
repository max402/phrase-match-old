package app.phrasematch.storage

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.CardProvenance
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupComplete
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupStreamError
import app.phrasematch.domain.SeedProvenance
import app.phrasematch.domain.ServedFrom
import app.phrasematch.lookup.CommittedLookup
import app.phrasematch.lookup.JobClaim
import app.phrasematch.lookup.JobResultCommit
import app.phrasematch.lookup.LookupJobEvent
import app.phrasematch.lookup.LookupJobEventData
import app.phrasematch.lookup.LookupJobEventKind
import app.phrasematch.lookup.LookupJobStatus
import app.phrasematch.lookup.ValidatedLookupResult
import app.phrasematch.storage.jooq.tables.CardDocuments
import app.phrasematch.storage.jooq.tables.LookupHistory
import app.phrasematch.storage.jooq.tables.LookupJobEvents
import app.phrasematch.storage.jooq.tables.LookupJobs
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import org.jooq.JSONB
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
 * GH-158: §7's final persistence transaction, on jOOQ against PostgreSQL, over
 * the V1 card and history tables, V4's history owner column, V8's job ledger and
 * V12's nullable `card_id` and `outcome` columns — the same generated models
 * (#147) and `DSL.using(dataSource)` shape as [JooqLookupJobStore], whose
 * terminal writes it is.
 *
 * One transaction, opened here and nowhere else, does all four writes: it takes
 * the job row, files the completed generation's card, appends the job's one
 * history row, appends the job's one terminal event under the number §5's log
 * gives it, and settles the row to `completed` or `failed` with the claim's lease
 * cleared. Nothing about an outcome can therefore be half-true: there is no
 * committed card with no history row, no history row with no terminal event, and
 * no terminal event on a row still `running` — which is what §7's crash matrix
 * asks for ("after the database commit, nothing to repair"), and what makes a
 * retry a read instead of a second write.
 *
 * The fence and the read-back are decided in the same statements the writes
 * happen in:
 *
 * - the job row is taken with a locking read whose predicates are §7's fence
 *   themselves — this job, still `running`, still carrying this claim's token, and
 *   with a lease the database's own clock has not passed. A row another worker is
 *   committing is waited for, and the predicates are re-checked against the version
 *   that transaction wrote, so the answer about a row in motion is the settled one.
 * - when the fence does not match, nothing is written and the job's stored state
 *   is read instead: a terminal row answers with the result its first commit
 *   stored — its winning card or typed failure, and its terminal event, read back
 *   from the payload bytes the commit wrote — so a repeated commit sees one history
 *   row, one card and one terminal event whichever call reached the row first. A
 *   row that is not terminal and not this claim's is [CommittedLookup.ClaimLost].
 * - the card insert is `ON CONFLICT (source_language, normalized_phrase) DO
 *   NOTHING`, the same canonical-key rule [JdbcCardStore.insertGeneratedCard]
 *   files generated cards with: zero rows is PostgreSQL's settled answer that
 *   another card already won the key, that card is the winner, and this
 *   submission's content is dropped rather than merged. The winner row is then
 *   read back in this transaction, so the card the caller is told is the row —
 *   seed, generated or corrected — that every later read of the key gives, and the
 *   history row points at it either way.
 *
 * Where each stored value comes from is fixed by the row the fence read, not by
 * whichever caller arrived: the attempt's submitted phrase, source language and
 * owner are the job row's own §3 admission record, so a failed attempt is worded
 * exactly like the completed one it could have been; `outcome` is `completed` or
 * the failure's own code; `card_id` is the winner's id or null; and the terminal
 * payload is the domain frame re-serialized with [DomainJson]'s one strict mapper,
 * so the bytes §5's replay sends later are the bytes a live stream would have sent.
 * `LookupJobEventData` is reused as the frame rule it is — one JSON object, one
 * line — so a payload this store could not replay is rejected before it is stored.
 *
 * Timestamps follow [forPostgres]: a completed attempt's completion instant is
 * truncated to microseconds once and used for the card's `updated_at` only.
 * History's `looked_up_at` is never that instant: §3's History makes it the
 * *submitted* time, which is the job row's own `created_at` that [fencedJob]
 * already locks, so both a completed and a failed attempt write it unchanged
 * from admission — the card and the attempt are not stamped alike. A failed
 * attempt files no card and has no caller-supplied completion instant; its
 * terminal event is stamped by `CURRENT_TIMESTAMP`, which PostgreSQL holds
 * constant for the whole transaction.
 *
 * Two things this seam does not do. It makes no provider call and takes no claim
 * — the parameters are finished values, so no model call can end up inside the
 * transaction that writes them — and it renews no lease and sweeps none, which is
 * §7's worker scheduling. What it also cannot survive is a job whose log a stray
 * [LookupJobStore.append] already closed while the row stayed `running`: the
 * schema's one-terminal-frame index then refuses this transaction's terminal
 * insert, which is the state #153 told a production worker never to create.
 */
@Repository
class JooqJobResultCommit(dataSource: DataSource) : JobResultCommit {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val jobs = LookupJobs.LOOKUP_JOBS

    private val events = LookupJobEvents.LOOKUP_JOB_EVENTS

    private val cards = CardDocuments.CARD_DOCUMENTS

    private val history = LookupHistory.LOOKUP_HISTORY

    /**
     * The database's own clock, typed exactly like the `timestamptz` columns it
     * fills: the lease check, a failed attempt's stamp and every `updated_at`
     * this transaction writes go through it, so none of them depends on a caller's
     * clock or a session timezone.
     */
    private val databaseNow: Field<OffsetDateTime> =
        DSL.field("CURRENT_TIMESTAMP", SQLDataType.TIMESTAMPWITHTIMEZONE)

    /**
     * A stored card document as text, the way [CardRows] selects it: the jsonb
     * column read as `content::text` and decoded through [DomainJson], so a stored
     * document faces the same strict wire rules a submitted one does.
     */
    private val cardContentText: Field<String> = DSL.field("card_documents.content::text", SQLDataType.VARCHAR)

    /** §5's two terminal event names: the log's one terminal frame is one of these. */
    private val terminalEventTypes = LookupJobEventKind.entries.filter { it.terminal }.map { it.wireValue }

    /**
     * §4's two terminal job states. [LookupJobEventKind] flags its own terminal
     * names and [app.phrasematch.lookup.LookupJobStatus] carries no such flag — the
     * ledger never writes either state, so it had no reason to — so the pair that
     * decides whether a row has an outcome to read is named here.
     */
    private val terminalStatuses = setOf(LookupJobStatus.COMPLETED, LookupJobStatus.FAILED)

    override fun commit(claim: JobClaim, result: ValidatedLookupResult): CommittedLookup {
        // Serialized before the transaction opens, the way [JdbcCardStore] handles
        // a generated submission: the transaction holds SQL and finished values
        // only, and a serialization failure is bad input rather than a storage
        // failure. It is null for a failure, which writes no card.
        val contentJson = (result as? ValidatedLookupResult.Completed)
            ?.let { DomainJson.mapper.writeValueAsString(it.submission.content) }

        return translatingFailures("no lookup result was committed") {
            dsl.transactionResult { configuration ->
                commitUnderClaim(claim, result, contentJson, DSL.using(configuration))
            }
        }
    }

    /**
     * The whole commit inside the transaction its statements run in: the fenced
     * read that decides whether this claim may write at all, then either the
     * stored outcome of a job that no longer needs this commit or this outcome.
     */
    private fun commitUnderClaim(
        claim: JobClaim,
        result: ValidatedLookupResult,
        contentJson: String?,
        tx: DSLContext,
    ): CommittedLookup {
        val held = fencedJob(tx, claim) ?: return storedOutcome(tx, claim)

        return when (result) {
            is ValidatedLookupResult.Completed -> completedJob(tx, claim, result.submission, checkNotNull(contentJson), held)
            is ValidatedLookupResult.Failed -> failedJob(tx, claim, result.error, held)
        }
    }

    /**
     * §7's fence as a locking read: [jobs] is taken for the duration of this
     * transaction only when it is this job, `running`, carrying [JobClaim]'s token,
     * and holding a lease the database's own clock has not passed. Any other row
     * matches nothing here, so the caller writes nothing — and, because a locking
     * read waits for a concurrent writer of the same row and re-checks its
     * predicates afterwards, "matches nothing" is the settled answer about a row
     * another transaction was still committing, not a guess about an in-flight one.
     */
    private fun fencedJob(tx: DSLContext, claim: JobClaim): ClaimedJob? =
        tx.select(jobs.PHRASE, jobs.SOURCE_LANGUAGE, jobs.NORMALIZED_PHRASE, jobs.OWNER_ID, jobs.PRINCIPAL_ID, jobs.CREATED_AT)
            .from(jobs)
            .where(jobs.ID.eq(claim.jobId))
            .and(jobs.STATUS.eq(LookupJobStatus.RUNNING.wireValue))
            .and(jobs.LEASE_TOKEN.eq(claim.claimToken))
            .and(jobs.LEASE_EXPIRES_AT.gt(databaseNow))
            .forUpdate()
            .fetchOne()
            ?.let { row ->
                ClaimedJob(
                    submittedPhrase = row[jobs.PHRASE],
                    sourceLanguage = row[jobs.SOURCE_LANGUAGE],
                    normalizedPhrase = row[jobs.NORMALIZED_PHRASE],
                    // #297: the job's owner is the account it was submitted under
                    // when it carries one, and the device-token owner otherwise —
                    // the history row takes whichever the job row holds. Both
                    // ids are kept, because #399's device_owner_id is the
                    // device-token owner exactly when the job carries no
                    // account principal.
                    accountPrincipalId = row[jobs.PRINCIPAL_ID],
                    ownerId = row[jobs.OWNER_ID],
                    submittedAt = row[jobs.CREATED_AT],
                )
            }

    /**
     * The answer for a claim that may not write: read what the job's own
     * transaction stored, or report that nothing here is this claim's to commit.
     *
     * The read is not a fence — a worker that lost the row is entitled to know the
     * outcome its job reached, which is what §4's status read and §5's replay tell
     * its client — but it is a read of a *terminal* row only. A row still `queued`
     * or `running` under another claim has no outcome yet, and this claim has
     * nothing to report about it.
     */
    private fun storedOutcome(tx: DSLContext, claim: JobClaim): CommittedLookup {
        val status = tx.select(jobs.STATUS)
            .from(jobs)
            .where(jobs.ID.eq(claim.jobId))
            .fetchOne()
            ?.let { row -> jobStatusOf(row[jobs.STATUS]) }
            ?: return CommittedLookup.ClaimLost

        if (status !in terminalStatuses) {
            return CommittedLookup.ClaimLost
        }

        val event = readTerminalEvent(tx, claim.jobId)
        return when (event.kind) {
            LookupJobEventKind.COMPLETE -> {
                val complete = DomainJson.mapper.readValue(event.payload, LookupComplete::class.java)
                CommittedLookup.Completed(complete.card, complete.servedFrom, event)
            }

            LookupJobEventKind.LOOKUP_ERROR ->
                CommittedLookup.Failed(DomainJson.mapper.readValue(event.payload, LookupStreamError::class.java), event)

            else -> error("job ${claim.jobId} is terminal on a log whose event \"${event.kind.wireValue}\" is not one")
        }
    }

    /**
     * A completed job: the generation filed under the canonical key, the history
     * row pointing at whichever card holds that key, the `complete` frame naming
     * that card and how it served, and the settled row.
     *
     * The submission's key must be the job's own canonical key: an attempt commits
     * the outcome of its own phrase, and a submission for another one is bad input
     * rather than a second card for this job. The check runs before any write, so a
     * mismatched submission leaves nothing behind.
     */
    private fun completedJob(
        tx: DSLContext,
        claim: JobClaim,
        submission: GeneratedCard,
        contentJson: String,
        held: ClaimedJob,
    ): CommittedLookup {
        val key = submission.key
        require(key.sourceLanguage.wireValue == held.sourceLanguage && key.normalizedPhrase == held.normalizedPhrase) {
            "job ${claim.jobId} is the lookup of ${held.sourceLanguage}/${held.normalizedPhrase}, " +
                "so a card for ${key.sourceLanguage.wireValue}/${key.normalizedPhrase} is not its outcome"
        }

        // Microseconds once before the card is stamped: this instant is the card's
        // `updated_at` only. History's `looked_up_at` comes from the job row's
        // submitted time, not from here (§3's History).
        val completionInstant = submission.lookedUpAt.truncatedTo(ChronoUnit.MICROS)
        val completionStamp = completionInstant.atOffset(ZoneOffset.UTC)
        val cardId = UUID.randomUUID()

        val inserted = tx.insertInto(cards)
            .set(cards.ID, cardId)
            .set(cards.SOURCE_LANGUAGE, key.sourceLanguage.wireValue)
            .set(cards.NORMALIZED_PHRASE, key.normalizedPhrase)
            .set(cards.CONTENT, JSONB.valueOf(contentJson))
            .set(cards.REVISION, 1L)
            .set(cards.ORIGIN, GeneratedProvenance.ORIGIN)
            .set(cards.PROVIDER, submission.provenance.provider)
            .set(cards.MODEL, submission.provenance.model)
            .set(cards.PROMPT_VERSION, submission.provenance.promptVersion)
            .set(cards.UPDATED_AT, completionStamp)
            .onConflict(cards.SOURCE_LANGUAGE, cards.NORMALIZED_PHRASE)
            .doNothing()
            .execute()

        // One row is this transaction's insert; zero is the conflict skip, which is
        // the winner-takes-all rule: the key already had a card, that card wins and
        // this submission's content is dropped. §5 step 4's rule, and §7 row 4's
        // recovery case names the same outcome and its `servedFrom`.
        val servedFrom = if (inserted == 1) ServedFrom.GENERATED else ServedFrom.STORED
        val winner = readCard(tx, if (inserted == 1) cards.ID.eq(cardId) else canonicalKeyCondition(key))
            ?: error("the card under ${key.sourceLanguage.wireValue}/${key.normalizedPhrase} vanished inside the transaction that committed it")

        insertHistoryRow(
            tx = tx,
            held = held,
            outcome = COMPLETED_OUTCOME,
            cardId = winner.id,
        )

        val event = writeTerminalEvent(tx, claim.jobId, LookupJobEventKind.COMPLETE, DomainJson.mapper.writeValueAsString(LookupComplete(winner, servedFrom)))
        settleJob(tx, claim, LookupJobStatus.COMPLETED)
        return CommittedLookup.Completed(winner, servedFrom, event)
    }

    /**
     * A failed job: no card, the failure's own code as the history row's outcome
     * under a null `card_id`, the `lookup_error` frame, and the settled row. The
     * history row is what makes the attempt visible: #308's rule is that a wrong
     * lookup is not treated as if it never happened, and this is the only write
     * that records it.
     */
    private fun failedJob(
        tx: DSLContext,
        claim: JobClaim,
        error: LookupStreamError,
        held: ClaimedJob,
    ): CommittedLookup {
        insertHistoryRow(
            tx = tx,
            held = held,
            outcome = error.code.wireValue,
            cardId = null,
        )

        // The cardless attempt is recorded by its own event; its history row carries
        // the job's submitted time, while this event is stamped by the database clock.
        val event = writeTerminalEvent(tx, claim.jobId, LookupJobEventKind.LOOKUP_ERROR, DomainJson.mapper.writeValueAsString(error))
        settleJob(tx, claim, LookupJobStatus.FAILED)
        return CommittedLookup.Failed(error, event)
    }

    /**
     * The job's one history row: the attempt as §3 admitted it (its submitted
     * spelling, its source language, the owner the row is scoped to, and §3's
     * submitted time — the job's own `created_at`, which [fencedJob] read with the
     * row) plus this transaction's verdict on it. V4's `principal_id` gets the
     * job's own owner, so the attempt is readable by whoever made it and moves with
     * that owner the way #159's sign-in already moves the rows a session recorded.
     *
     * `looked_up_at` is the submitted instant [ClaimedJob.submittedAt] carries, not
     * the completion time: §3's History records the submit as sent, and the card's
     * `updated_at` — written elsewhere from the completion instant — is the row that
     * names when the work finished.
     */
    private fun insertHistoryRow(
        tx: DSLContext,
        held: ClaimedJob,
        outcome: String,
        cardId: UUID?,
    ) {
        tx.insertInto(history)
            .set(history.CARD_ID, cardId)
            .set(history.PHRASE, held.submittedPhrase)
            .set(history.SOURCE_LANGUAGE, held.sourceLanguage)
            .set(history.PRINCIPAL_ID, held.accountPrincipalId ?: held.ownerId)
            // #399: an anonymous job keeps its device identity in
            // device_owner_id; a signed-in job's row leaves it null.
            .set(history.DEVICE_OWNER_ID, held.ownerId.takeIf { held.accountPrincipalId == null })
            .set(history.LOOKED_UP_AT, DSL.value(held.submittedAt))
            .set(history.OUTCOME, outcome)
            .execute()
    }

    /**
     * The terminal frame, numbered and stamped by the same transaction that
     * settled the job: the number comes from the job row this transaction is
     * holding, so it is §5's next number with no gap, and [LookupJobEventData]'s
     * own rule is what refuses a payload the SSE layer could not frame.
     */
    private fun writeTerminalEvent(
        tx: DSLContext,
        jobId: UUID,
        kind: LookupJobEventKind,
        payload: String,
    ): LookupJobEvent {
        val frame = LookupJobEventData(kind, payload)
        val stored = tx.insertInto(events)
            .set(events.JOB_ID, jobId)
            .set(events.SEQ, nextSequenceAfter(tx, jobId))
            .set(events.EVENT_TYPE, frame.kind.wireValue)
            .set(events.PAYLOAD, frame.payload)
            .set(events.RECORDED_AT, databaseNow)
            .returning(events.SEQ, events.RECORDED_AT)
            .fetchOne()
            ?: error("the terminal event this transaction inserted is not readable after the insert")

        return LookupJobEvent(
            jobId = jobId,
            sequence = stored[events.SEQ],
            kind = kind,
            payload = frame.payload,
            recordedAt = stored[events.RECORDED_AT].toInstant(),
        )
    }

    /**
     * §5's next number for [jobId]'s log: one past its highest, or 1 when the log
     * is empty. The caller holds the job row's lock, so no append can slip between
     * this read and the insert that uses it.
     */
    private fun nextSequenceAfter(tx: DSLContext, jobId: UUID): Long =
        tx.select(DSL.coalesce(DSL.max(events.SEQ), DSL.value(0L)))
            .from(events)
            .where(events.JOB_ID.eq(jobId))
            .fetchOne()!!
            .value1() + 1L

    /** The job's one terminal event, exactly as its log holds it. */
    private fun readTerminalEvent(tx: DSLContext, jobId: UUID): LookupJobEvent =
        tx.select(events.SEQ, events.EVENT_TYPE, events.PAYLOAD, events.RECORDED_AT)
            .from(events)
            .where(events.JOB_ID.eq(jobId).and(events.EVENT_TYPE.`in`(terminalEventTypes)))
            .fetchOne()
            ?.let { row ->
                LookupJobEvent(
                    jobId = jobId,
                    sequence = row[events.SEQ],
                    kind = eventKindOf(row[events.EVENT_TYPE]),
                    payload = row[events.PAYLOAD],
                    recordedAt = row.get(events.RECORDED_AT, Instant::class.java),
                )
            }
            ?: error("job $jobId is terminal and carries no terminal event")

    /**
     * The row's terminal status, and its lease released in the same statement: a
     * settled job names no worker, which is what makes the next claim — if any row
     * were ever re-queued — a different owner. The token predicate is a second check
     * on a row this transaction already holds, never the decision itself.
     */
    private fun settleJob(tx: DSLContext, claim: JobClaim, status: LookupJobStatus) {
        val settled = tx.update(jobs)
            .set(jobs.STATUS, status.wireValue)
            .setNull(jobs.LEASE_TOKEN)
            .setNull(jobs.LEASE_EXPIRES_AT)
            .set(jobs.UPDATED_AT, databaseNow)
            .where(jobs.ID.eq(claim.jobId))
            .and(jobs.LEASE_TOKEN.eq(claim.claimToken))
            .execute()
        check(settled == 1) { "the job ${claim.jobId} this transaction fenced was not the row it settled" }
    }

    /** The canonical lookup key condition — the pair V1 keys `card_documents` on. */
    private fun canonicalKeyCondition(key: LookupKey): Condition =
        cards.SOURCE_LANGUAGE.eq(key.sourceLanguage.wireValue).and(cards.NORMALIZED_PHRASE.eq(key.normalizedPhrase))

    /** One stored card row to one [Card], the same mapping [CardRows] defines for JDBC readers. */
    private fun readCard(tx: DSLContext, condition: Condition): Card? =
        tx.select(cards.ID, cards.REVISION, cards.UPDATED_AT, cards.ORIGIN, cards.PROVIDER, cards.MODEL, cards.PROMPT_VERSION, cardContentText)
            .from(cards)
            .where(condition)
            .fetchOne()
            ?.let { row ->
                Card(
                    id = row[cards.ID],
                    revision = row[cards.REVISION],
                    updatedAt = row.get(cards.UPDATED_AT, Instant::class.java),
                    provenance = provenanceOf(row[cards.ORIGIN], row[cards.PROVIDER], row[cards.MODEL], row[cards.PROMPT_VERSION]),
                    content = DomainJson.mapper.readValue(row[cardContentText], CardContent::class.java),
                )
            }

    /** §3's two provenance shapes, read the way [CardRows] reads them: an unknown origin is a failure. */
    private fun provenanceOf(origin: String, provider: String?, model: String?, promptVersion: String?): CardProvenance =
        when (origin) {
            SeedProvenance.ORIGIN -> SeedProvenance
            GeneratedProvenance.ORIGIN ->
                GeneratedProvenance(
                    provider = checkNotNull(provider) { "a generated card row carries no provider" },
                    model = checkNotNull(model) { "a generated card row carries no model" },
                    promptVersion = checkNotNull(promptVersion) { "a generated card row carries no prompt version" },
                )

            else -> error("stored row carries unknown card origin \"$origin\"")
        }

    private fun jobStatusOf(stored: String): LookupJobStatus =
        LookupJobStatus.entries.firstOrNull { it.wireValue == stored }
            ?: error("stored job carries unknown status \"$stored\"")

    private fun eventKindOf(stored: String): LookupJobEventKind =
        LookupJobEventKind.entries.firstOrNull { it.wireValue == stored }
            ?: error("stored event carries unknown type \"$stored\"")

    /**
     * jOOQ reports a failed statement as its own `DataAccessException` (after its
     * own rollback, inside a transaction), outside Spring's DAO hierarchy. The job
     * routes' storage verdict — §8's `storage_failure` — is decided on that
     * hierarchy, so the failure is translated at this boundary rather than leaking a
     * jOOQ type into the HTTP layer, exactly as [JooqLookupJobStore] does. A rolled
     * back commit left no card, no history row, no event and no terminal status, so
     * the caller or §7's sweep may run it again.
     */
    private fun <T> translatingFailures(task: String, statements: () -> T): T =
        try {
            statements()
        } catch (failure: JooqDataAccessException) {
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException(task, "", sql)
        }

    /**
     * The fenced job row, in the four forms this commit needs it: the attempt as
     * submitted (its phrase and source language), its canonical lookup key (what a
     * submission must match), its owner — the account `principal_id` when the job
     * carries one and the device-token `owner_id` otherwise (#297), which is what
     * the history row is scoped to — and its submitted time: `created_at`, the
     * instant §3's History writes to `looked_up_at` and which [fencedJob] reads
     * with the row it locks.
     */
    private data class ClaimedJob(
        val submittedPhrase: String,
        val sourceLanguage: String,
        val normalizedPhrase: String,
        val accountPrincipalId: UUID?,
        val ownerId: UUID,
        val submittedAt: OffsetDateTime,
    )

    private companion object {
        /** §3's outcome for a job that resolved a card: the column's own default. */
        private const val COMPLETED_OUTCOME = "completed"
    }
}
