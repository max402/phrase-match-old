package app.phrasematch.lookup

import app.phrasematch.domain.Card
import app.phrasematch.domain.CardContentValidator
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.LookupStreamError
import app.phrasematch.domain.LookupStreamErrorCode
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.provider.KnowledgeGenerationProvider
import app.phrasematch.provider.KnowledgeGenerationRequest
import app.phrasematch.provider.KnowledgeGenerationResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.GeneratedCard
import io.micrometer.core.instrument.MeterRegistry
import java.io.IOException
import java.time.Clock
import java.time.Duration
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component

/**
 * GH-166: the durable processing path's generation pipeline — the deterministic
 * ordinary lookup of `docs/plan/mvp-lookup-job-contract.md` §5 integrated into
 * the job ledger's claim, allowance and commit seams (#153, #154, #158). One
 * [process] call runs one claimed job to its terminal outcome, in the contract's
 * order, step by step:
 *
 * 1. **Stored probe first.** The job's canonical key is probed against the card
 *    store *before* any quota reservation and before any provider work — the
 *    user story's whole point: a known expression is answered from storage even
 *    when generation is unavailable. A stored hit commits the job through
 *    [JobResultCommit] with the stored card's own content under the job's key;
 *    the commit's winner-takes-all rule keeps that card outright, so the job
 *    completes `servedFrom: stored` with **zero quota reservations and zero
 *    provider calls** (the ticket's AC1).
 * 2. **Reserve once.** On a miss the durable allowance is reserved once for the
 *    job ([GenerationQuota.reserve], #154's job-idempotent reservation). An
 *    [QuotaDecision.Exhausted] window ends the job in the approved quota
 *    failure — [LookupStreamErrorCode.PROVIDER_UNAVAILABLE], the §8 terminal
 *    code for generation that is not accepting work — committed as the job's
 *    typed failure with **zero provider calls** (AC3). A refused call writes no
 *    reservation row, so it consumes no allowance.
 * 3. **Generate outside the transaction.** The reserved job invokes the
 *    [KnowledgeGenerationProvider] exactly once, on the caller's thread with no
 *    database transaction open (AC2): §7 puts external provider work outside the
 *    transactions that write results. The adapter may send at most one preview,
 *    validated with the card contract's own field rules against the request's
 *    target languages before the pipeline accepts it; a preview that does not
 *    hold its shape is invalid output, and an attempt that never answers —
 *    whether the adapter crashed, its transport failed, or the preview refusal
 *    travelled inside an exception it wrapped — is generation that is
 *    unavailable, [LookupStreamErrorCode.PROVIDER_UNAVAILABLE].
 * 4. **Validate, then commit finished values only.** A [KnowledgeGenerationResult.Generated]
 *    is validated against the agreed knowledge schema — the card contract itself,
 *    [CardContentValidator.validateGeneratedContent] against the job's key, the
 *    schema the owner approved under Default A — and only a generation that
 *    clears it, with its provenance, reaches [JobResultCommit] as a finished
 *    value (the ticket's task rule: "pass only finished validated values and
 *    provenance to JobResultCommit"). Invalid output creates no knowledge write:
 *    the job ends in the approved validation failure,
 *    [LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT], with no card filed (AC4).
 *    The adapter's own typed failures map through their fixed stream codes.
 *
 * Every non-terminal §5 stage is written through [LookupJobStore.append] at its
 * boundary, so §5's replay shows the pipeline's progress: the stored hit's
 * `stored_match`, and the generated hit's `generating`, the adapter's accepted
 * `preview`, `validating`, `ranking` and `persisting`. A stage append the fence
 * answers with [AppendEventResult.ClaimLost] or [AppendEventResult.AlreadyTerminal]
 * closes the stage log — later stages append nothing — and the terminal frame
 * stays [JobResultCommit]'s: the commit's own fenced transaction answers a lost
 * claim by writing nothing and a terminal log by reading its stored result back.
 * When that answer meets the `generating` append, the provider is not
 * dispatched at all. So is a `generating` append storage itself refuses
 * (GH-348): the job answers [JobExecutionOutcome.StorageFailure] before the
 * dispatch, so a paid provider call is not spent on storage that cannot keep
 * the result. A *later* append the storage refuses only closes the stage log;
 * the commit's own fenced transaction still answers the outcome.
 *
 * Every boundary is measured under #149's telemetry policy — the fixed, closed
 * outcome-label sets [LookupTelemetry] documents for the job, queue, provider
 * and quota timers — with nothing derived from one request reaching a tag.
 *
 * Failures answer as outcomes; none escapes as an exception the caller must
 * know about, except the commit's own `IllegalArgumentException` for a
 * submission under another phrase's key, which is a pipeline bug rather than a
 * state, and propagates. A storage failure at the probe, the reservation, the
 * `generating` stage append, or the commit — Spring's translated
 * [DataAccessException], or the unchecked and checked shapes a JDBC store
 * raises — leaves the job uncommitted and answers
 * [JobExecutionOutcome.StorageFailure]: the claim stays live, and §7's sweep,
 * which is worker scheduling outside this ticket, decides what happens next.
 * Messages on terminal failures are §4's fixed, user-safe strings — no SQL,
 * stack trace, or provider response.
 */
@Component
class GenerationPipeline internal constructor(
    private val cards: CardStore,
    private val quota: GenerationQuota,
    private val provider: KnowledgeGenerationProvider,
    private val commit: JobResultCommit,
    private val jobStore: LookupJobStore,
    private val clock: Clock,
    private val nanoTime: () -> Long,
    private val telemetry: LookupTelemetry = LookupTelemetry.disabled(),
) {

    /**
     * The Spring-wired form: the production clock, the real monotonic clock, and
     * GH-166's boundary measurement against the application's [MeterRegistry] —
     * the same Actuator auto-configuration's registry #149 records into, and
     * in-process under the approved access setting (#44). An [ObjectProvider]
     * keeps a context that wires the pipeline without registry infrastructure
     * working: it gets [LookupTelemetry.disabled] instead of failing to start.
     */
    @Autowired
    constructor(
        cards: CardStore,
        quota: GenerationQuota,
        provider: KnowledgeGenerationProvider,
        commit: JobResultCommit,
        jobStore: LookupJobStore,
        clock: Clock,
        meterRegistry: ObjectProvider<MeterRegistry>,
    ) : this(
        cards,
        quota,
        provider,
        commit,
        jobStore,
        clock,
        { System.nanoTime() },
        LookupTelemetry(meterRegistry.getIfAvailable()),
    )

    /**
     * Run the job [claim] holds to its terminal outcome. [job] is the claimed
     * job's admission record — the job row's own owner and request, which the
     * worker reads back through [LookupJobStore.readAdmittedWork] because
     * [app.phrasematch.lookup.LookupJobStore.claimNext] answers the [JobClaim]
     * alone. The returned [JobExecutionOutcome] is what the job's durable state
     * now says, except [JobExecutionOutcome.StorageFailure], where it says
     * nothing yet.
     */
    fun process(claim: JobClaim, job: JobWork): JobExecutionOutcome {
        val startedAt = nanoTime()
        val outcome = run(claim, job)
        telemetry.recordJobOutcome(
            jobOutcomeOf(outcome),
            jobCodeOf(outcome),
            Duration.ofNanos(nanoTime() - startedAt),
        )
        return outcome
    }

    /** The pipeline's four stages in order; [process] measures and records it. */
    private fun run(claim: JobClaim, job: JobWork): JobExecutionOutcome {
        val key = LookupKey.of(job.request.sourceLanguage, job.request.phrase)

        // Stage 1: the stored probe, before quota and provider — a known
        // expression costs one read and nothing else.
        val stored = try {
            cards.findCard(key)
        } catch (e: RuntimeException) {
            return JobExecutionOutcome.StorageFailure
        } catch (e: IOException) {
            return JobExecutionOutcome.StorageFailure
        }
        if (stored != null) {
            // Re-probe immediately before the commit: JobResultCommit files a
            // Completed submission when the key is empty, so a card that
            // vanished after the first probe must not be replaced by the
            // stored-hit placeholder provenance.
            val stillStored = try {
                cards.findCard(key)
            } catch (e: RuntimeException) {
                return JobExecutionOutcome.StorageFailure
            } catch (e: IOException) {
                return JobExecutionOutcome.StorageFailure
            }
            if (stillStored == null) {
                return JobExecutionOutcome.StorageFailure
            }
            // §5's stored-hit stage: the stored-match progress frame is
            // appended at this boundary, before the terminal complete frame
            // the commit writes. This is the stored hit's only stage append,
            // so its answer needs no follow-up here — the commit's own fence
            // answers a claim the row no longer carries by writing nothing.
            emitStage(claim, LookupJobEventKind.PROGRESS, progressPayload(STORED_MATCH_PHASE, claim.attempt))
            return commitOutcome(claim, ValidatedLookupResult.Completed(storedHitSubmission(key, stillStored, job)))
        }

        // Stage 2: reserve the allowance once for this job. A storage failure
        // here leaves the job uncommitted and the claim live.
        val reservedAt = nanoTime()
        val decision = try {
            quota.reserve(job.owner, claim.jobId)
        } catch (e: DataAccessException) {
            telemetry.recordQuotaOutcome(
                LookupTelemetry.OUTCOME_STORAGE_FAILURE,
                Duration.ofNanos(nanoTime() - reservedAt),
            )
            return JobExecutionOutcome.StorageFailure
        }
        telemetry.recordQuotaOutcome(
            if (decision is QuotaDecision.Reserved) LookupTelemetry.OUTCOME_RESERVED else LookupTelemetry.OUTCOME_EXHAUSTED,
            Duration.ofNanos(nanoTime() - reservedAt),
        )
        if (decision is QuotaDecision.Exhausted) {
            // The approved quota failure: generation is not accepting work, so
            // the job dies in §8's retryable provider_unavailable with no card
            // and no provider call. The refusal wrote no reservation row.
            return commitOutcome(
                claim,
                ValidatedLookupResult.Failed(streamError(LookupStreamErrorCode.PROVIDER_UNAVAILABLE)),
            )
        }

        // Stage 3: the provider, once, outside any transaction, then stage 4's
        // validation and the commit of finished values.
        return generateAndCommit(claim, job, key)
    }

    /**
     * One provider attempt and the validation of what it answered, deciding the
     * [ValidatedLookupResult] the job commits with, and writing §5's generated-hit
     * stage log as it goes: `generating` before the dispatch, the accepted
     * `preview` between generation and validation, `validating` when the finished
     * generation enters validation, `ranking` and `persisting` on the way into
     * the commit's transaction.
     *
     * The preview verdict is recorded before the callback unwinds the adapter's
     * stack, so an adapter that wraps the refusal it was handed cannot turn
     * invalid output into an unavailable provider: what the attempt recorded is
     * what decides, the same discipline [LookupService] applies to its live
     * sink. An attempt that recorded nothing and never returned — the adapter's
     * own crash or a transport failure in either shape Kotlin lets one raise —
     * is generation that is unavailable.
     */
    private fun generateAndCommit(claim: JobClaim, job: JobWork, key: LookupKey): JobExecutionOutcome {
        var previewRejected = false
        var previewSeen = false
        // The generating frame precedes the dispatch — §5 puts the preview
        // never before it.
        val generating = appendStage(claim, LookupJobEventKind.PROGRESS, progressPayload(GENERATING_PHASE, claim.attempt))
        // GH-348: storage that refuses the generating append cannot keep the
        // result, so the job stops here before the dispatch — a paid provider
        // call is not spent on storage that cannot store it, and the claim
        // stays live for §7's sweep.
        if (generating == null) {
            return JobExecutionOutcome.StorageFailure
        }
        // §7: a worker the fence refuses cannot dispatch. The fence that
        // refused the append refuses this commit too, so the placeholder
        // failure is never written: the commit only answers the lost claim or
        // reads the stored outcome back.
        if (generating == AppendEventResult.ClaimLost || generating == AppendEventResult.AlreadyTerminal) {
            return commitOutcome(
                claim,
                ValidatedLookupResult.Failed(streamError(LookupStreamErrorCode.PROVIDER_UNAVAILABLE)),
            )
        }
        // Whether §5's stage log is still open for this claim. The two guards
        // above returned for every answer but Appended, so it starts open; the
        // first later append that is not stored closes it.
        var stagesOpen = true
        val startedAt = nanoTime()
        val result: KnowledgeGenerationResult? = try {
            provider.generate(KnowledgeGenerationRequest(key, job.request.targetLanguages)) { preview ->
                // The adapter calls this at most once, before its final result;
                // a second call is a contract breach, and a preview whose
                // target is not one the request selected, or whose fields
                // break the card contract's rules, is provider output that
                // did not hold its shape.
                if (previewSeen) {
                    previewRejected = true
                    throw KnowledgePreviewContractViolationException()
                }
                previewSeen = true
                if (CardContentValidator.validatePreview(preview, job.request.targetLanguages).isNotEmpty()) {
                    previewRejected = true
                    throw KnowledgePreviewContractViolationException()
                }
                // The accepted preview is §5's optional preview frame, stored
                // in the same shape the live stream frames it: the meaning,
                // the target and the one ranked variant, provisional until the
                // finished card commits.
                if (stagesOpen) {
                    stagesOpen = emitStage(claim, LookupJobEventKind.PREVIEW, DomainJson.mapper.writeValueAsString(preview))
                }
            }
        } catch (e: RuntimeException) {
            null
        } catch (e: IOException) {
            null
        }
        telemetry.recordProviderOutcome(
            providerOutcomeOf(previewRejected, result),
            providerCodeOf(previewRejected, result),
            Duration.ofNanos(nanoTime() - startedAt),
        )

        val validated: ValidatedLookupResult = when {
            previewRejected -> ValidatedLookupResult.Failed(streamError(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT))
            result == null -> ValidatedLookupResult.Failed(streamError(LookupStreamErrorCode.PROVIDER_UNAVAILABLE))
            result is KnowledgeGenerationResult.Failed ->
                ValidatedLookupResult.Failed(streamError(result.failure.streamCode))
            else -> {
                // The only remaining answer is a generation: the sealed result
                // has no third case, and the two refusals above excluded the
                // rest. §5's validating frame marks the stage this finished
                // generation enters, so a validation failure is terminal with
                // that stage the last one its log holds.
                val generated = result as KnowledgeGenerationResult.Generated
                if (stagesOpen) {
                    stagesOpen = emitStage(claim, LookupJobEventKind.PROGRESS, progressPayload(VALIDATING_PHASE, claim.attempt))
                }
                // The agreed knowledge schema is the card contract's own
                // rules, checked against the job's key; invalid output is a
                // typed failure and creates no knowledge write.
                if (CardContentValidator.validateGeneratedContent(generated.content, key).isNotEmpty()) {
                    ValidatedLookupResult.Failed(streamError(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT))
                } else {
                    if (stagesOpen) {
                        stagesOpen = emitStage(claim, LookupJobEventKind.PROGRESS, progressPayload(RANKING_PHASE, claim.attempt))
                    }
                    ValidatedLookupResult.Completed(
                        GeneratedCard(
                            key = key,
                            content = generated.content,
                            provenance = generated.provenance,
                            submittedPhrase = job.request.phrase,
                            lookedUpAt = clock.instant(),
                        ),
                    )
                }
            }
        }
        if (validated is ValidatedLookupResult.Completed && stagesOpen) {
            // §5's persistence frame marks the one transaction about to commit
            // the winning card, the history row and the terminal event.
            emitStage(claim, LookupJobEventKind.PROGRESS, progressPayload(PERSISTING_PHASE, claim.attempt))
        }
        return commitOutcome(claim, validated)
    }

    /**
     * §5's boundary write of one stage: append the non-terminal event through
     * the ledger's fenced [LookupJobStore.append]. The two terminal kinds stay
     * [JobResultCommit]'s — [append] cannot write them without closing the log
     * on a row that is still `running`.
     *
     * Answers whether the stage log is still open for this claim: `false` when
     * the fence answers [AppendEventResult.ClaimLost] or
     * [AppendEventResult.AlreadyTerminal], and so also when storage refuses the
     * append. A refused append here does not decide the job's fate — the
     * commit's own fenced transaction does, and it answers
     * [JobExecutionOutcome.StorageFailure] itself if storage is still down.
     * The `generating` append is the one exception (GH-348): a refusal there
     * stops the job in [generateAndCommit] before the dispatch.
     */
    private fun emitStage(claim: JobClaim, kind: LookupJobEventKind, payload: String): Boolean =
        appendStage(claim, kind, payload) is AppendEventResult.Appended

    /**
     * [emitStage]'s append with the fence's own answer; `null` when storage
     * refused it. At the `generating` boundary the caller treats that `null` as
     * [JobExecutionOutcome.StorageFailure] before the dispatch (GH-348); at
     * every later boundary the `null` only closes the stage log.
     */
    private fun appendStage(claim: JobClaim, kind: LookupJobEventKind, payload: String): AppendEventResult? =
        try {
            jobStore.append(claim, LookupJobEventData(kind, payload))
        } catch (e: DataAccessException) {
            null
        }

    /**
     * The one seam that finishes a job: [JobResultCommit.commit] stores or reads
     * the job's outcome in its fenced transaction and the pipeline reports what
     * it stored. A database refusal leaves the job uncommitted — the claim stays
     * live and §7's sweep decides what happens next — and answers
     * [JobExecutionOutcome.StorageFailure]. Note that a storage failure *after
     * the provider has answered* must not be re-run as things stand: nothing
     * records that the dispatch happened, a re-run reserves idempotently again
     * and pays for a second provider call. §7's dispatch and outcome records
     * (a separate ticket, to land before any lease sweep or live adapter) are
     * what will let the sweep finalize such a job without a second call.
     * The commit's key-mismatch `IllegalArgumentException` is not caught: the
     * submission is always built under the job's own key, so that refusal is a
     * bug, not a state.
     */
    private fun commitOutcome(claim: JobClaim, result: ValidatedLookupResult): JobExecutionOutcome {
        val startedAt = nanoTime()
        val committed = try {
            commit.commit(claim, result)
        } catch (e: DataAccessException) {
            telemetry.recordQueueOutcome(
                LookupTelemetry.OUTCOME_STORAGE_FAILURE,
                Duration.ofNanos(nanoTime() - startedAt),
            )
            return JobExecutionOutcome.StorageFailure
        }
        telemetry.recordQueueOutcome(
            if (committed is CommittedLookup.ClaimLost) LookupTelemetry.OUTCOME_CLAIM_LOST else LookupTelemetry.OUTCOME_COMMITTED,
            Duration.ofNanos(nanoTime() - startedAt),
        )
        return JobExecutionOutcome.Committed(committed)
    }

    /**
     * The stored hit's submission: the stored card's own content under the
     * job's key. The commit's conflict rule keeps the stored card outright and
     * drops this submission, so what completes the job is the card storage
     * already held. The pipeline re-probes before this commit and answers
     * [JobExecutionOutcome.StorageFailure] when the card is gone, so this
     * placeholder provenance is not filed as a new generated card.
     */
    private fun storedHitSubmission(key: LookupKey, stored: Card, job: JobWork): GeneratedCard =
        GeneratedCard(
            key = key,
            content = stored.content,
            provenance = STORED_HIT_PROVENANCE,
            submittedPhrase = job.request.phrase,
            lookedUpAt = clock.instant(),
        )

    /** The job timer's fixed outcome label for [outcome]. */
    private fun jobOutcomeOf(outcome: JobExecutionOutcome): String = when (outcome) {
        is JobExecutionOutcome.Committed -> when (val result = outcome.result) {
            is CommittedLookup.Completed -> result.servedFrom.wireValue
            is CommittedLookup.Failed -> LookupTelemetry.OUTCOME_REJECTED
            CommittedLookup.ClaimLost -> LookupTelemetry.OUTCOME_CLAIM_LOST
        }
        JobExecutionOutcome.StorageFailure -> LookupTelemetry.OUTCOME_REJECTED
    }

    /** The job timer's fixed code tag for [outcome]; `none` unless the job failed. */
    private fun jobCodeOf(outcome: JobExecutionOutcome): String = when (outcome) {
        is JobExecutionOutcome.Committed -> when (val result = outcome.result) {
            is CommittedLookup.Failed -> result.error.code.wireValue
            else -> LookupTelemetry.CODE_NONE
        }
        JobExecutionOutcome.StorageFailure -> LookupStreamErrorCode.STORAGE_FAILURE.wireValue
    }

    /** The provider timer's fixed outcome label for one attempt. */
    private fun providerOutcomeOf(previewRejected: Boolean, result: KnowledgeGenerationResult?): String =
        if (!previewRejected && result is KnowledgeGenerationResult.Generated) {
            LookupTelemetry.OUTCOME_GENERATED
        } else {
            LookupTelemetry.OUTCOME_REJECTED
        }

    /** The provider timer's fixed code tag for one attempt; `none` unless it was rejected. */
    private fun providerCodeOf(previewRejected: Boolean, result: KnowledgeGenerationResult?): String = when {
        previewRejected -> LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT.wireValue
        result == null -> LookupStreamErrorCode.PROVIDER_UNAVAILABLE.wireValue
        result is KnowledgeGenerationResult.Failed -> result.failure.streamCode.wireValue
        else -> LookupTelemetry.CODE_NONE
    }

    /**
     * The §4 fixed, user-safe error for [code] — the same wording the live
     * lookup path gives it, so a job's terminal frame and a stream's do not
     * drift. The quota-exhaustion failure carries the `provider_unavailable`
     * code's own wording: §8's terminal vocabulary has no quota code, and
     * "not accepting work" is exactly what an exhausted window means.
     */
    private fun streamError(code: LookupStreamErrorCode): LookupStreamError =
        LookupStreamError(code, MESSAGES.getValue(code), code.retryable)

    companion object {

        /**
         * The provenance a stored hit's submission carries. The stored card
         * wins the commit's conflict and its own provenance is what the stored
         * record keeps; this value must not claim to be a model run if it
         * were ever filed.
         */
        internal val STORED_HIT_PROVENANCE: GeneratedProvenance =
            GeneratedProvenance(provider = "stored", model = "stored", promptVersion = "stored")

        /** §5's stage names, the fixed `phase` values of the progress payloads. */
        private const val STORED_MATCH_PHASE = "stored_match"
        private const val GENERATING_PHASE = "generating"
        private const val VALIDATING_PHASE = "validating"
        private const val RANKING_PHASE = "ranking"
        private const val PERSISTING_PHASE = "persisting"

        /**
         * §5's progress payload: one stage's fixed phase name and the claim's
         * attempt. Both are fixed spellings — a phase from the constants above
         * and a decimal number — so the text is one JSON object on one line,
         * the shape [LookupJobEventData] admits.
         */
        internal fun progressPayload(phase: String, attempt: Int): String =
            """{"phase":"$phase","attempt":$attempt}"""

        /** §4/§8: user-safe messages — never SQL, stack traces, or provider responses. */
        private val MESSAGES = mapOf(
            LookupStreamErrorCode.UNSUPPORTED_PHRASE to
                "Phrase is not in the seed data — no provider output was available for it.",
            LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT to "Model output did not satisfy the card contract.",
            LookupStreamErrorCode.PROVIDER_TIMEOUT to "Provider generation timed out.",
            LookupStreamErrorCode.PROVIDER_UNAVAILABLE to "The provider is unavailable.",
            LookupStreamErrorCode.STORAGE_FAILURE to "Storage failed to record the lookup.",
        )
    }
}

/**
 * The claimed job's admission record — what the worker read from the job row
 * (#153's `lookup_jobs`): the owner the job was admitted under and the request
 * it was admitted with. [LookupJobStore.claimNext] returns the [JobClaim]
 * alone, so the worker takes this pair from [LookupJobStore.readAdmittedWork]
 * and hands it to [GenerationPipeline.process] beside the claim; the commit's
 * fence and history row are written from the job row itself, not from this
 * value, so a mismatch here cannot misrecord the attempt.
 */
data class JobWork(
    val owner: LookupOwnerId,
    val request: LookupRequest,
)

/**
 * What one [GenerationPipeline.process] call left the job with.
 *
 * [Committed] wraps the [CommittedLookup] verdict [JobResultCommit] answered —
 * the job's winning card and `servedFrom`, its typed failure, or §7's
 * [CommittedLookup.ClaimLost] — which is the job's durable state: the terminal
 * event, the history row and the settled status are stored, not merely reported.
 *
 * [StorageFailure] is the one outcome with no durable trace: the probe, the
 * reservation, the `generating` stage append, or the commit was refused by
 * storage, nothing was written, and the claim is still live — §7's sweep,
 * worker scheduling outside this ticket, decides whether the job is re-queued
 * or driven terminal. A re-run is not free, though: a storage failure *after*
 * the provider answered would reserve idempotently again and pay for a second
 * provider call, so it must not be re-run until §7's dispatch and outcome
 * records exist (a separate ticket, to land before any lease sweep or live
 * provider adapter).
 */
sealed interface JobExecutionOutcome {

    /** The job's outcome is what [JobResultCommit.commit] stored or read back. */
    data class Committed(val result: CommittedLookup) : JobExecutionOutcome

    /** Storage refused the job before or during its commit; nothing was stored. */
    data object StorageFailure : JobExecutionOutcome
}

/**
 * Thrown from the pipeline's preview callback when the adapter's preview does
 * not satisfy the card contract's field rules for this request. It ends the
 * adapter's work at the point the contract broke; the verdict is already
 * recorded, so an adapter may pass it through, swallow it, or wrap it and the
 * job still lands on `invalid_provider_output` (the same discipline
 * [LookupService]'s preview callback keeps; its own exception is named
 * differently because two private top-level classes in one package would
 * collide on the JVM class name).
 */
private class KnowledgePreviewContractViolationException : RuntimeException("provider preview did not satisfy the card contract")