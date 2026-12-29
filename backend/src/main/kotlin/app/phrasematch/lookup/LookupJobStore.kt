package app.phrasematch.lookup

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.identity.LookupOwnerId
import com.fasterxml.jackson.core.JsonProcessingException
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/**
 * GH-153: the durable lookup-job ledger — the persistence seam
 * [JooqLookupJobStore] implements, the job and event values it exchanges with
 * its callers, and the shared numbers those callers must agree on: §7's lease
 * length and claim budget, and §3's key length.
 *
 * The ledger owns claims and event sequencing; network activity belongs to the
 * worker (issue #153's Context), so this seam has seven operations and no
 * provider call anywhere in them:
 *
 * - [submit] is §3's admission: find-or-create under the owner's own
 *   idempotency key, and for a new key the job row *and* its first event in one
 *   transaction, so an admitted job always has its `accepted` frame. An unused key
 *   whose canonical lookup key already has a live job is refused instead — §3's
 *   `lookup_in_progress` — and admits nothing, this key included.
 * - [findJob] is one read of one job row by its id: the row the status route
 *   reports and the row both job routes decide ownership from. It decides
 *   nothing about the caller, which is why an unknown id and another owner's
 *   job arrive alike.
 * - [findBoundJob] is the same kind of read by (owner, key), and #309's: it
 *   tells the submit route that a key is already spent, so a replay is not
 *   charged a second unit of the caller's rate-limit allowance.
 * - [claimNext] is §7's claim: `queued → running`, `attempt + 1`, and a fresh
 *   lease token and expiry, atomically, for one caller only.
 * - [readAdmittedWork] reads one claimed job's own admission record — the owner
 *   and the submitted request the job row holds — back for the worker, since
 *   [claimNext] answers the [JobClaim] alone and #169's processing pipeline needs
 *   that pair before it can run the claim. It is a plain read: it takes no lease,
 *   writes nothing, and fences nothing.
 * - [append] is §5's numbered write under §7's fencing: it writes only while the
 *   job row still carries the calling claim's token and that lease has not
 *   expired, and it assigns the job's next number inside the same transaction.
 * - [readEvents] is §5's cursor read: this job's log after the cursor, in number
 *   order.
 *
 * Status leaves `queued` only through [claimNext]. Nothing here finalizes a job:
 * §7's lease sweep and §5's terminal commit — card, history entry, terminal
 * event and terminal status in one transaction — are the worker's own
 * transactions and belong to the ticket that runs the worker, which is why no
 * method below writes `completed` or `failed` even though the schema pins both
 * states. Renewing a lease is the same story: §7 says the owning worker renews
 * at least every 20 seconds, and this file pins the 60-second lease it renews
 * rather than the renewal itself. A terminal frame written through [append] would
 * close a job's log on a row that is still `running` and could never be closed
 * here, which is why [append] tells a production worker not to use it for the two
 * terminal kinds.
 *
 * The owner parameter is this ticket's own typing — it names [LookupOwnerId]
 * rather than a job-side owner type — and not a settled mapping. §3 and §4
 * identify a job's caller to these routes by a digest of the client-generated
 * device token, stored with the job, with the idempotency-key binding and with
 * §6's tombstone, and no accounts are needed; nothing here says how a device
 * token becomes a [LookupOwnerId]. The route ticket has to settle that mapping
 * before any route calls [submit].
 */
interface LookupJobStore {

    companion object {
        /**
         * §7: how long one claim's lease lasts. A live worker renews it well
         * before then; a dead worker's lease lapses within a minute so the next
         * claim is a different owner.
         */
        const val LEASE_SECONDS: Long = 60

        /** §7: at most two claims, and therefore two provider calls, per job. */
        const val MAX_ATTEMPTS: Int = 2

        /** §3: the `Idempotency-Key` is a non-empty caller-chosen string of at most 200 characters. */
        const val MAX_KEY_CODE_POINTS: Int = 200

        /**
         * §3's canonical digest of an accepted request: its comparison fields
         * (`phrase` after the canonical normalization, `sourceLanguage` and
         * `targetLanguages` exactly as submitted, in order) concatenated with a
         * UTF-8 byte-length prefix per field, hashed with SHA-256 and written as
         * lowercase hex.
         *
         * Two requests are equivalent when these digests are equal, so the
         * digest is the whole equivalence rule: whitespace and JSON member order
         * are already gone with the parsed fields, case and incidental spacing
         * are gone with the normalization, and a reordered target list is changed
         * content because order is part of the input. The length prefixes make the
         * concatenation one-to-one, so no two field splits share a digest, and the
         * leading version tag keeps a future change to the compared fields from
         * colliding with digests stored today.
         *
         * This is the seam's own rule, declared here and used only by the store
         * that writes and compares it: [app.phrasematch.storage.JooqLookupJobStore]
         * is the only caller, and no caller of [submit] ever supplies a digest.
         */
        fun requestDigest(request: LookupRequest): String {
            val comparisonFields = buildList {
                add(PhraseNormalization.normalize(request.phrase))
                add(request.sourceLanguage.wireValue)
                request.targetLanguages.forEach { add(it.wireValue) }
            }
            val canonical = buildString {
                append(DIGEST_LABEL)
                for (field in comparisonFields) {
                    append(':').append(field.toByteArray(Charsets.UTF_8).size).append(':').append(field)
                }
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(Charsets.UTF_8))
                .joinToString(separator = "") { byte -> "%02x".format(byte) }
        }

        /** The digest's version tag, named in [requestDigest]. */
        private const val DIGEST_LABEL = "lookup-request-v1"
    }

    /**
     * §3's submit-or-find, in one transaction.
     *
     * A key this owner has not used creates the job — `queued`, `attempt` 0 —
     * and writes the job's first event, §5's `accepted`, in the same
     * transaction: an admitted job with no log is not a state this ledger can
     * be in. A key this owner has used resolves against the job it was bound to
     * and writes nothing further — no second job, no second event — answering
     * [SubmitJobResult.Replay] for an equivalent request and
     * [SubmitJobResult.IdempotencyConflict] for a changed one (§8's
     * `idempotency_conflict`), judged by §3's canonical digest.
     *
     * A key this owner has not used can still be refused: when the canonical
     * lookup key — `sourceLanguage` with the normalized phrase, the pair the card
     * itself is stored under — already names a job that is `queued` or `running`,
     * §3 answers [SubmitJobResult.LookupInProgress] rather than admitting a second
     * live job for one phrase and paying the provider twice for it. That refusal
     * names the active job only when [owner] owns it, since a job under another
     * owner is one this caller cannot follow (§3, §4). It writes nothing — no job,
     * no event — and §3 keeps a refusal before admission unbound, so [key] is
     * unspent afterwards and can be retired with a new one.
     *
     * Two equal submissions by two callers arriving at the same instant resolve
     * to one job: the database's UNIQUE (owner, key) pair decides which
     * transaction inserted the row, the other waits for it and reads it, and the
     * `accepted` event belongs to the winner's transaction alone. Two submissions
     * that arrive at the same instant under *different* keys are decided the same
     * way by V8's `lookup_jobs_one_active_per_canonical_key`, and the loser resolves
     * to [SubmitJobResult.LookupInProgress] for the job that committed. A submit
     * whose key is bound resolves against that binding first, whichever way its
     * insert was skipped: §3's known-key rows come before its unknown-key rows.
     *
     * The key is compared byte-exactly and is scoped to [owner]: the same string
     * under another owner is a fresh key, so no caller can spend another's.
     *
     * #297: [accountPrincipal] is the account behind a signed-in submit — the
     * principal of the account session credential the route accepted on
     * `X-Session-Credential` — or `null` for an anonymous submit. When set, the
     * job row stores it in its nullable `principal_id` column beside the
     * device-token [owner] it already carries, and the job's history row takes
     * the same owner. An idempotent replay writes nothing, so it keeps the
     * first submit's owner whatever credential the replaying submit presents.
     *
     * @throws IllegalArgumentException when [key] is empty or longer than
     * [MAX_KEY_CODE_POINTS] code points, or when `request.phrase` normalizes to
     * nothing and so has no canonical key — a request the route would have
     * refused before admission, which is why it creates no job.
     */
    fun submit(owner: LookupOwnerId, key: String, request: LookupRequest, accountPrincipal: UUID? = null): SubmitJobResult

    /**
     * #309: the job [owner]'s [key] is already bound to, or `null` when this
     * owner has never spent that key on this route.
     *
     * This is the read that lets the route tell a replay from a fresh submit
     * *before* it asks the rate limiter. An idempotent replay costs nothing —
     * no second provider call, no second job — so it must not spend a second
     * unit of the caller's submit allowance either, and the ledger is the only
     * place that knows whether a key is bound. The row comes back rather than a
     * verdict because the route uses only its existence: which of the two
     * known-key answers a bound key produces (`200` replay or `409`
     * `idempotency_conflict`) is [submit]'s digest comparison, made later, and
     * this read takes no lock and decides nothing.
     */
    fun findBoundJob(owner: LookupOwnerId, key: String): LookupJob?

    /**
     * The job row [jobId] names, as stored, or `null` when no row carries it —
     * never admitted, or gone with §6's purge. #170's status route reads it for
     * its answer and both job routes read it for §4's ownership check, which is
     * why the row rather than a verdict comes back: an absent row and a row
     * under another owner are one `403 job_forbidden` to a caller, and only the
     * route can make that pairing (§4's ordered check).
     *
     * No ownership decision is made here and nothing is written: this is one
     * read of one primary key. A caller that means to act as the job's owner
     * compares the returned [LookupJob.owner] against its own caller.
     */
    fun findJob(jobId: UUID): LookupJob?

    /**
     * §7's claim of the oldest job that is `queued` and still within its claim
     * budget, or `null` when there is none — an empty queue and a queue of only
     * budget-spent jobs answer alike, because §7's sweep, not the claim, decides
     * what a spent budget means.
     *
     * The claim moves that one row `queued → running`, sets `attempt` to its new
     * value, and writes a new lease token with an expiry of [LEASE_SECONDS]
     * after [now], all in one transaction: no second caller can hold a claim on
     * the same row at the same time, so a live job has exactly one active claim.
     * [now] is the caller's instant, and the returned expiry is that instant
     * plus the lease at the microsecond precision the database stores, so the
     * value a worker holds is the value the row holds. That expiry is *judged*
     * against the database's own clock, though — [append] compares it with the
     * time the database itself reports — so [now] has to come from a clock kept
     * in step with the database host: a caller running behind that host shortens
     * its own lease, and a live claim from one running ahead is kept alive too
     * long after its worker dies.
     */
    fun claimNext(now: Instant): JobClaim?

    /**
     * The admission record of the job [jobId] names — its owner and its request
     * exactly as the job row holds them — read back for the worker that has
     * [claimNext]'s claim in hand. §7's claim answers the [JobClaim] alone, and
     * the processing pipeline runs the job against the row's own values, so the
     * ledger rather than the caller maps the row (#169).
     *
     * This is a read and not a claim: it takes no lease, spends no part of the
     * job's claim budget, and checks no ownership. A caller whose claim lapsed
     * between the claim and this read reads the same values either way, and it is
     * the fencing on the *writes* — [append] and
     * [app.phrasematch.storage.JooqJobResultCommit]'s commit — that decides
     * whether anything it does with them is stored.
     *
     * `null` is the answer for a job row that is not there: never admitted, or
     * gone with §6's purge.
     */
    fun readAdmittedWork(jobId: UUID): JobWork?

    /**
     * §5's numbered append, fenced by §7: the write happens only if the job row
     * still carries [claim]'s token and its lease has not expired at the
     * database's own clock. A claim whose lease lapsed during a slow provider
     * call — whether or not another worker has taken the job — writes nothing,
     * and a job whose log already holds its one terminal event accepts nothing
     * after it.
     *
     * A successful append assigns the job's next number (decimal, from 1, no
     * gaps) inside the same transaction that writes the event, on the job row it
     * just locked, so log order and number order always agree and two appends
     * cannot be given the same number. [LookupJobEventData.payload] is stored as
     * given so a later replay frames it byte-identically.
     *
     * Status is not one of this operation's writes, and that is a limit on who may
     * call it. §7 commits a job's card, history entry, terminal event and terminal
     * status in one transaction, and [append] cannot be part of it: this operation
     * opens its own. A production worker must therefore not use [append] for
     * [LookupJobEventKind.COMPLETE] or [LookupJobEventKind.LOOKUP_ERROR] — the log
     * would close while the job is still `running`, §7's sweep could re-queue a job
     * whose log can no longer carry its outcome, and nothing written here afterwards
     * could settle the row. The worker ticket owns the joint operation that writes
     * those four together, and once it has one [append] is to refuse every kind whose
     * [LookupJobEventKind.terminal] is true. That operation is outside this ticket,
     * so the terminal kinds are still accepted here — for the ledger's own tests,
     * which write a log through no worker at all.
     */
    fun append(claim: JobClaim, event: LookupJobEventData): AppendEventResult

    /**
     * [jobId]'s events with number greater than [after], in number order — §5's
     * cursor read, exclusive of the cursor itself, so a client that says "I have
     * everything through n" is never sent n twice. [after] of 0 reads the whole
     * log; another job's events never appear, and numbers restart at 1 for every
     * job.
     *
     * Ownership is not checked here: §4's ordered check belongs to the routes,
     * which is why this read answers an empty list for an unknown job rather
     * than a verdict about existence.
     *
     * @throws IllegalArgumentException when [after] is negative — §5's route
     * answers a cursor that is not decimal with 400 before this read runs.
     */
    fun readEvents(jobId: UUID, after: Long): List<LookupJobEvent>
}

/**
 * §4's job status. `completed` and `failed` are terminal; §7's claim is the only
 * transition this ledger performs, so the two non-terminal states are the only
 * ones a [LookupJobStore] method ever writes.
 */
enum class LookupJobStatus(val wireValue: String) {
    QUEUED("queued"),
    RUNNING("running"),
    COMPLETED("completed"),
    FAILED("failed"),
    ;
}

/**
 * A job row as stored: §4's status document minus the payload-derived fields
 * (§4's `result`, `error` and `terminalAt` come from the log's terminal event,
 * which is why they are not duplicated on the row) and plus the owner and key
 * that decide who may read it and which submit replays it.
 *
 * The timestamps arrive from the database's own clock — [createdAt] is when the
 * admission transaction committed the row, [updatedAt] when the row itself was
 * last written — already at the microsecond precision `timestamptz` stores, so
 * both round-trip through §4's canonical UTC text unchanged.
 */
data class LookupJob(
    val id: UUID,
    val owner: LookupOwnerId,
    val idempotencyKey: String,
    val status: LookupJobStatus,
    val attempt: Int,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** What [LookupJobStore.submit] decided about one submit (§3's admission table). */
sealed interface SubmitJobResult {

    /** The key was unused: this submit's transaction created [job] and its `accepted` event. */
    data class Created(val job: LookupJob) : SubmitJobResult

    /** The key was already bound to [job] and this request's canonical digest equals the stored one: §3's `200` replay, no new job and no new event. */
    data class Replay(val job: LookupJob) : SubmitJobResult

    /**
     * The key was already bound to [job] and this request's canonical digest
     * differs: §8's `idempotency_conflict`. [job] is unchanged — a conflict
     * starts no work, spends no provider budget and appends no event — and the
     * key stays bound to it until §6's purge.
     */
    data class IdempotencyConflict(val job: LookupJob) : SubmitJobResult

    /**
     * The key was unused and the canonical lookup key already named a job that is
     * `queued` or `running`: §3's other `409`, §8's `lookup_in_progress`,
     * retryable. Nothing was admitted and nothing was bound — §3 keeps every
     * refusal before admission unbound — so the caller may spend this key on a later
     * submit or retire it and come back with a new one, and §3's stored hit answers
     * the wait once the active job is terminal.
     *
     * [jobId] names the active job when `owner` of the refused submit owns it,
     * because that caller can follow it with its own token (§3). It is `null` when
     * the job belongs to another owner: naming it would leak a job this caller
     * cannot reach, since §4's ordered check answers a stranger's token `403`.
     */
    data class LookupInProgress(val jobId: UUID?) : SubmitJobResult
}

/**
 * One §7 claim: the job it took, the token fencing every later write by this
 * claim, the `attempt` the claim set, and the instant the lease ends.
 *
 * The token is what makes a late write from a dead worker impossible to accept:
 * the row names one token at a time, so [LookupJobStore.append] with a token the
 * row no longer carries — or one whose [leaseExpiresAt] has passed — writes
 * nothing. [leaseExpiresAt] is the instant the claim was taken plus §7's lease,
 * at the precision the database stores, so it equals the stored expiry exactly.
 */
data class JobClaim(
    val jobId: UUID,
    val claimToken: UUID,
    val attempt: Int,
    val leaseExpiresAt: Instant,
)

/**
 * §5's five public event names, with the two terminal ones flagged: `complete`
 * and `lookup_error` are the log's one terminal frame, and nothing appends after
 * it. The names are the SSE `event:` values, which is why they are stored exactly
 * as §5 spells them.
 */
enum class LookupJobEventKind(val wireValue: String, val terminal: Boolean) {
    ACCEPTED("accepted", false),
    PROGRESS("progress", false),
    PREVIEW("preview", false),
    COMPLETE("complete", true),
    LOOKUP_ERROR("lookup_error", true),
    ;
}

/**
 * What an [LookupJobStore.append] writes: the event name and the exact JSON text
 * of its `data:` line.
 *
 * The payload stays text rather than a tree because §5 promises a replayed frame
 * byte-identical to the frame the client would have seen live: re-serializing a
 * parsed payload would reorder members and drop spacing, so the log keeps the
 * bytes it framed. It is checked on the way in against §5's frame rule — one JSON
 * object, on one line — so no caller can store text the SSE layer could not frame.
 *
 * What the object must contain is §5's per-event payload table, which the worker
 * building the event owns; this type pins the frame shape, not the phase or card
 * inside it.
 */
data class LookupJobEventData(val kind: LookupJobEventKind, val payload: String) {
    init {
        require(payload.none { it.code < CONTROL_CHARACTER_CODE_POINT }) {
            "payload must be one line of text: a control character (U+0000-U+001F), newline included, would split the SSE data line"
        }
        val document = try {
            DomainJson.readDocument(payload)
        } catch (failure: JsonProcessingException) {
            // Re-raised as the type every other rejection here raises: the
            // payload is bad input, not a storage or parser fault.
            throw IllegalArgumentException("payload must be exactly one JSON object, got \"$payload\"", failure)
        }
        require(document.isObject) {
            "payload must be exactly one JSON object, got \"$payload\""
        }
    }

    private companion object {
        private const val CONTROL_CHARACTER_CODE_POINT = 0x20
    }
}

/** What [LookupJobStore.append] did with one event. */
sealed interface AppendEventResult {

    /** The event was written, with the number the ledger assigned it and the database's own stamp. */
    data class Appended(val event: LookupJobEvent) : AppendEventResult

    /**
     * §7's fencing refused the write and nothing was stored: the job row no
     * longer carries this claim's token, or the lease had expired at the
     * database's clock. The claim's owner stopped being this worker, so the
     * caller that lost it must stop rather than finalize a job another worker
     * owns.
     */
    data object ClaimLost : AppendEventResult

    /**
     * §5's log order refused the write and nothing was stored: the job's log
     * already holds its one terminal event, and §5 puts nothing after it.
     */
    data object AlreadyTerminal : AppendEventResult
}

/**
 * One stored event: the job it belongs to, the number §5 replays it under
 * (decimal, from 1 per job, never a JSON number on the wire), its name, its
 * payload text as stored, and the instant the ledger recorded it — the database's
 * own clock, at the precision it stores.
 */
data class LookupJobEvent(
    val jobId: UUID,
    val sequence: Long,
    val kind: LookupJobEventKind,
    val payload: String,
    val recordedAt: Instant,
) {
    init {
        require(sequence >= 1L) { "event number must be at least 1, got $sequence" }
    }
}
