package app.phrasematch.lookup

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupStreamError
import app.phrasematch.domain.LookupStreamErrorCode
import java.time.Clock
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.springframework.context.SmartLifecycle
import org.springframework.dao.DataAccessException

/**
 * GH-169: the durable processing pipeline's seam — the one call the worker makes
 * per claimed job to run it to its terminal outcome, in `docs/plan/
 * mvp-lookup-job-contract.md` §5's order against the ledger, allowance and commit
 * seams (#153, #154, #166, #158).
 *
 * It is typed with only the [JobClaim] — the claim's token and its lease expiry,
 * which is the job's approved operation deadline (§7's 60-second lease) — because
 * everything else the pipeline needs (the job's own admission record, its canonical
 * key, its target selection) is derived from the row that claim fenced, and the
 * provider and persistence transactions the pipeline opens are its own, outside any
 * transaction the worker holds. [GenerationPipeline.process] already runs exactly
 * this work from a `(claim, admission record)` pair; [PipelineJobProcessor] is the
 * adapter that ports it to this single-argument call, taking the admission record
 * from [LookupJobStore.readAdmittedWork]. [LookupJobWorker] is written against the
 * port so the worker and the pipeline can land independently.
 *
 * The returned [JobExecutionOutcome] is the job's durable state after the call — a
 * committed outcome, or a [JobExecutionOutcome.StorageFailure] that left the claim
 * live for §7's sweep — exactly as [GenerationPipeline] defines it.
 */
fun interface JobProcessor {
    fun process(claim: JobClaim): JobExecutionOutcome
}

/**
 * GH-169: the bounded in-process job worker that drives `docs/plan/
 * mvp-lookup-job-contract.md` §7's claim loop independently of any stream
 * subscriber, so a submitted lookup keeps running when the connection that
 * submitted it drops.
 *
 * The worker owns its own execution and consumes the durable store: each pass
 * [runOnce] claims the oldest claimable job through [LookupJobStore.claimNext] and
 * runs it through the [JobProcessor] pipeline, and the claim carries the
 * processing pipeline its claim token and its lease expiry (the approved operation
 * deadline). No SSE subscription is a parameter of any of this — the worker holds
 * no sink, no emitter and no per-request task — which is the point of the ticket:
 * a disconnected subscriber cannot cancel a running lookup, and the component's
 * own shutdown (its [stop] below, which closes only the worker's scheduler) is
 * independent of whether any individual subscription was disposed.
 *
 * ## The restart transitions (§7's crash matrix)
 *
 * A claim's provider dispatch is recorded before the call: the pipeline appends
 * §5's `generating` progress frame immediately before it dispatches. So the job's
 * own event log is the dispatch marker, and [process] decides from it whether this
 * claim may dispatch:
 *
 * - no `generating` frame yet (§7 row 2 — a previous claim died between the claim
 *   and the dispatch, leaving no dispatch record): the re-queued job is dispatched
 *   exactly once here, by [JobProcessor];
 * - a `generating` frame already present (§7 row 3 — a previous claim dispatched
 *   but recorded no outcome, so whether the provider answered or billed is
 *   unknowable): the job is **not** re-dispatched. It is committed terminal with
 *   the contract's `provider_uncertain` error — retryable, asking a new
 *   Idempotency-Key — and this pass makes **no** provider call.
 *
 * A job whose provider outcome is *recorded* but uncommitted (§7 row 4) would be
 * finalized without a call too, but the recorded-outcome row that lets a worker
 * tell row 4 from row 3 is §7's dispatch/outcome record, which lands in a separate
 * ticket; until it exists the conservative contract answer for a logged dispatch is
 * the unknown-outcome branch, and no re-dispatch is ever the unsafe choice. The
 * terminal `complete`/`lookup_error` frame is written by [JobResultCommit], not by
 * [LookupJobStore.append] — #153 forbids a production worker from closing a log on
 * a row still `running`.
 *
 * ## Bounded, and off until the lease renewal and dispatch records exist
 *
 * The worker is bounded: it runs at most [workerThreads] claims at a time on its
 * own daemon scheduler, defaulting to one — one job at a time is the safe
 * concurrency before §7's lease renewal exists (a call longer than the lease would
 * otherwise lose its claim mid-flight). The scheduler starts and stops with the
 * component's lifecycle; `phrasematch.lookup-worker.enabled` selects whether the
 * bean exists at all, and it defaults off because a *live* provider must not run
 * under this worker until §7's dispatch/outcome records and lease renewal land — and
 * enabling it while an ordinary live provider is selected is refused at startup by
 * [LookupWorkerConfiguration] rather than quietly preferred.
 */
class LookupJobWorker internal constructor(
    private val jobStore: LookupJobStore,
    private val commit: JobResultCommit,
    private val processor: JobProcessor,
    private val clock: Clock,
    private val workerThreads: Int,
    private val pollIntervalMillis: Long,
) : SmartLifecycle {

    /**
     * The production form: a single worker thread (the safe bound before lease
     * renewal) polling the claim queue once a second on the supplied clock. The
     * claim instant, and so the lease expiry that doubles as the operation deadline
     * passed to the pipeline, comes from [clock].
     */
    constructor(jobStore: LookupJobStore, commit: JobResultCommit, processor: JobProcessor, clock: Clock) :
        this(jobStore, commit, processor, clock, DEFAULT_WORKER_THREADS, DEFAULT_POLL_INTERVAL_MILLIS)

    /** Whether the worker's poll scheduler is running. Guarded by lifecycle callbacks only. */
    @Volatile
    private var running = false

    private var scheduler: ScheduledExecutorService? = null

    /**
     * One pass of the claim loop: claim the oldest claimable job through
     * [LookupJobStore.claimNext] and run it through [process], or answer `false`
     * when the queue holds nothing claimable — an empty queue and a queue of only
     * budget-spent or already-terminal jobs answer alike, because §7's sweep, not
     * the claim, decides what those rows mean.
     *
     * It runs on the caller's thread, so a test can drive one deterministic pass
     * (or run it on a worker thread to show processing survives a subscriber that
     * went away mid-call) without depending on the poll scheduler.
     */
    internal fun runOnce(): Boolean {
        val claim = jobStore.claimNext(clock.instant()) ?: return false
        process(claim)
        return true
    }

    /**
     * Run the job [claim] holds to its terminal outcome, deciding first whether this
     * claim may dispatch at all — see the class documentation's restart table. The
     * provider call and the pipeline's transactions belong to [JobProcessor]; this
     * method opens none of its own beyond the single commit it may make on the
     * unknown-outcome branch, so no provider call can end up inside a transaction.
     */
    fun process(claim: JobClaim): JobExecutionOutcome {
        val dispatchAlreadyRecorded = dispatchRecorded(claim.jobId)
            ?: return JobExecutionOutcome.StorageFailure

        if (dispatchAlreadyRecorded) {
            // §7 row 3: a dispatch is on the record but no outcome is, so the
            // provider's result is unknown. Fail terminal without a second call.
            return commitOutcome(claim, ValidatedLookupResult.Failed(uncertainError()))
        }
        return processor.process(claim)
    }

    /**
     * Whether [jobId]'s log already records a provider dispatch, or `null` when
     * storage refused the read: [GenerationPipeline] appends §5's `generating`
     * progress frame before it dispatches, so that frame names the dispatch point.
     */
    private fun dispatchRecorded(jobId: UUID): Boolean? =
        try {
            jobStore.readEvents(jobId, 0L).any { event ->
                event.kind == LookupJobEventKind.PROGRESS && phaseOf(event.payload) == GENERATING_PHASE
            }
        } catch (e: DataAccessException) {
            null
        }

    /**
     * The one commit this worker ever makes itself: the unknown-outcome terminal
     * failure. [JobResultCommit]'s fenced transaction writes the history row, the
     * `lookup_error` frame and the terminal status together; a storage refusal
     * leaves the claim live for §7's sweep, exactly as the pipeline reports it.
     */
    private fun commitOutcome(claim: JobClaim, result: ValidatedLookupResult): JobExecutionOutcome =
        try {
            JobExecutionOutcome.Committed(commit.commit(claim, result))
        } catch (e: DataAccessException) {
            JobExecutionOutcome.StorageFailure
        }

    // ----------------------------------------------------------- component lifecycle

    /** Starts the bounded poll scheduler; a no-op when it is already running. */
    override fun start() {
        if (running) return
        val pool = Executors.newScheduledThreadPool(workerThreads) { runnable ->
            Thread(runnable, "lookup-job-worker").apply { isDaemon = true }
        }
        repeat(workerThreads) {
            pool.scheduleWithFixedDelay(::tick, 0L, pollIntervalMillis, TimeUnit.MILLISECONDS)
        }
        scheduler = pool
        running = true
    }

    /**
     * Stops the worker's own scheduler and waits briefly for in-flight claims to
     * settle. It closes nothing but the worker's threads: a still-running claim
     * keeps its lease and §7's sweep re-drives it, and no SSE subscription is
     * involved either way — component shutdown is independent of subscription
     * disposal.
     */
    override fun stop() {
        running = false
        val pool = scheduler ?: return
        scheduler = null
        pool.shutdownNow()
        try {
            pool.awaitTermination(SHUTDOWN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun isRunning(): Boolean = running

    /** One poll iteration: claim and process one job, keeping the schedule alive. */
    private fun tick() {
        // A storage failure or a transient fault must not end the schedule: the next
        // tick claims again once storage returns, and the outcomes themselves are
        // already values [process] handles rather than exceptions to escape here.
        try {
            runOnce()
        } catch (e: RuntimeException) {
            // Swallowed deliberately: runOnce leaves the claim live for §7's sweep.
        }
    }

    companion object {
        /** §5's `generating` phase — the pre-dispatch frame the restart table reads. */
        private const val GENERATING_PHASE = "generating"

        /** §7 row 3's fixed terminal error for a dispatch whose outcome is unknown. */
        private const val UNCERTAIN_MESSAGE =
            "The lookup provider's outcome is unknown. Resubmit the lookup with a new Idempotency-Key."

        /** One job at a time: the safe bound until §7's lease renewal exists. */
        private const val DEFAULT_WORKER_THREADS = 1

        /** Claim-queue poll interval for the running scheduler. */
        private const val DEFAULT_POLL_INTERVAL_MILLIS = 1_000L

        /** How long [stop] waits for in-flight claims before returning. */
        private const val SHUTDOWN_TIMEOUT_MILLIS = 5_000L

        /** The §7 row 3 error: retryable, asking a new Idempotency-Key. */
        private fun uncertainError(): LookupStreamError =
            LookupStreamError(LookupStreamErrorCode.PROVIDER_UNCERTAIN, UNCERTAIN_MESSAGE, true)

        /** The fixed `phase` of a stored §5 progress frame, or `null` if it has none. */
        private fun phaseOf(payload: String): String? =
            try {
                DomainJson.readDocument(payload).path("phase").asText(null)
            } catch (e: RuntimeException) {
                null
            }
    }
}
