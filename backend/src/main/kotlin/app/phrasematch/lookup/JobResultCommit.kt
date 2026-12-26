package app.phrasematch.lookup

import app.phrasematch.domain.Card
import app.phrasematch.domain.LookupStreamError
import app.phrasematch.domain.ServedFrom
import app.phrasematch.storage.GeneratedCard

/**
 * GH-158: the one transaction that finishes a lookup job — §7's "final
 * persistence transaction" of `docs/plan/mvp-lookup-job-contract.md`, the
 * seam [app.phrasematch.storage.JooqJobResultCommit] implements on
 * PostgreSQL. #153's ledger deliberately left the terminal writes to this
 * ticket: [LookupJobStore.append] can number an event or lose a claim, but no
 * ledger method ever writes `completed` or `failed`, because §7 commits the
 * outcome in one unit and that unit needs a seam of its own.
 *
 * [commit] writes four things together, or none of them:
 *
 * - the winning card, on a completed result — the submission filed under the
 *   job's canonical lookup key, unless a card already holds that key, in which
 *   case that card is the winner and the submission's content is dropped rather
 *   than merged (§5 step 4's winner-takes-all rule, the same one
 *   [app.phrasematch.storage.CardStore.insertGeneratedCard] enforces and
 *   [app.phrasematch.storage.CardLibrary.applyRevision] restates for user
 *   saves);
 * - the job's **one** `lookup_history` row, with `outcome` `completed` and the
 *   winning card's id, or the terminal error code and a null card id — the
 *   #308 rule that every attempt is recorded, wrong lookups included;
 * - the job's one terminal event, `complete` or `lookup_error`, numbered like
 *   every other event in §5's log;
 * - the job row itself: `completed` or `failed`, with the claim's lease cleared
 *   so the row no longer names a worker that has stopped being its owner.
 *
 * One transaction is what makes the ticket's two promises hold without any
 * coordination: a retry cannot duplicate history (a second commit finds the row
 * already terminal and reads it instead of writing), and a failed lookup still
 * appears (the failure's history row commits with its `lookup_error` frame, not
 * separately from it). §7's crash matrix row 5 — "after the database commit,
 * nothing to repair" — is decidable from stored state alone for the same
 * reason: there is no point in the middle where a card or a history row exists
 * and the job has no outcome.
 *
 * Every write is fenced by §7's claim token: the transaction takes the job row
 * and writes only while that row still carries [JobClaim.claimToken] and its
 * lease has not expired at the database's own clock. A worker whose lease lapsed
 * during a slow provider call writes nothing at all and is told so, which is the
 * point of the fence — it cannot finalize a job another worker has taken.
 *
 * Like the ledger, this seam makes no provider call and takes no claim: the
 * provider work and the claim belong to the worker, and there is no seam here
 * through which a provider or model call could end up inside the transaction
 * that writes the result. Nor does it renew a lease or sweep an expired one,
 * append `progress` or `preview` frames, or read a job on a caller's behalf.
 */
interface JobResultCommit {

    /**
     * Commits [result] as the whole outcome of the job [claim] holds, in one
     * claim-token-fenced transaction, and reports the job's winning result.
     *
     * The two results are the two things a job can finish with: [ValidatedLookupResult.Completed]
     * is a validated generation whose card this transaction files, and
     * [ValidatedLookupResult.Failed] is the typed failure whose code becomes both
     * the `lookup_error` frame and the history row's outcome. Nothing is written
     * when the claim no longer owns the job — see [CommittedLookup.ClaimLost] —
     * and a job that is already terminal is answered with a **read** of the
     * result its first commit stored: one history row, one card and one terminal
     * event, whichever call arrives first. A card insert that finds the
     * canonical key already taken does not fail and does not merge: the existing
     * card wins outright, this job completes with it, and its `complete` frame
     * says `servedFrom: "stored"` (§7 row 4).
     *
     * @throws IllegalArgumentException when [ValidatedLookupResult.Completed]
     * files a card under a canonical lookup key other than the job's own — a
     * submission for one phrase cannot be committed as another phrase's outcome,
     * and it is committed with nothing written.
     * @throws org.springframework.dao.DataAccessException when the database
     * refuses the transaction, which §8 answers as `storage_failure`. A rolled
     * back commit left no card, no history row, no event and no terminal status,
     * so the caller — or §7's sweep — may run it again.
     */
    fun commit(claim: JobClaim, result: ValidatedLookupResult): CommittedLookup
}

/**
 * The finished outcome one [JobResultCommit.commit] call is asked to store. It
 * is one of exactly two things, which is also the contract's two terminal
 * frames: a validated generation, or a typed failure.
 *
 * Both cases arrive as finished values, the way [CardStore] takes a generated
 * card: validation happened before this seam was called, and the store persists
 * what it is handed rather than re-deriving a domain decision. That is why the
 * completed case is [GeneratedCard] — the same "validated content plus its
 * provenance and the instant it completed" value the writer path of
 * [app.phrasematch.storage.CardStore.insertGeneratedCard] already uses — and not
 * a [Card]: a card row's id, revision and stored time are the
 * database's to assign, and the winner of a contested canonical key may be a
 * row this call never creates.
 *
 * The history row's phrase, source language and owner do not come from here at
 * all: they are the job row's own §3 admission record, so a completed attempt and
 * a failed one report the same submitted spelling.
 */
sealed interface ValidatedLookupResult {

    /**
     * The job generated a card that passed the card contract's §3 field rules:
     * [submission] is
     * the content, its generated provenance and the instant the lookup
     * completed. The card is filed under the submission's canonical key — which
     * must be the job's own — and [lookedUpAt] stamps the card's `updated_at`,
     * the completion instant [GeneratedCard] documents. History's `looked_up_at`
     * is not this instant: §3's History makes it the submitted time, the job
     * row's own `created_at`, so a completed and a failed attempt write the same
     * submitted instant to history while only the card carries the completion time.
     */
    data class Completed(val submission: GeneratedCard) : ValidatedLookupResult

    /**
     * The job ended in the typed stream failure [error] names: its code is both
     * the terminal `lookup_error` frame's code and the history row's outcome, and
     * no card is filed. [LookupStreamError] carries the message with the code and
     * pins `retryable` against it, so the frame this commit stores is the frame
     * §5 describes and the caller owns its wording.
     */
    data class Failed(val error: LookupStreamError) : ValidatedLookupResult
}

/**
 * What one [JobResultCommit.commit] call left in the database, and the job's
 * winning result either way.
 *
 * The two outcome cases are the same shape whether this call wrote them or read
 * them — the ticket's "an already committed job is a read of its winning result"
 * — so a caller that cannot tell whether its commit won the row treats both
 * alike: it has the terminal frame to deliver and the card the lookup resolved.
 * What it must not do after [ClaimLost] is deliver anything of its own: another
 * worker owns the job now.
 */
sealed interface CommittedLookup {

    /**
     * The job's outcome is a completed lookup: [card] is the winning card — the
     * one the canonical key holds, whether this commit filed it or a racing one
     * did — and [servedFrom] says which, `generated` when this transaction's
     * insert won the key and `stored` when an existing card already held it.
     * [event] is the job's terminal `complete` event as stored: its number, its
     * payload bytes and the ledger's stamp, so the frame a client is sent is the
     * frame §5's replay would send.
     */
    data class Completed(val card: Card, val servedFrom: ServedFrom, val event: LookupJobEvent) : CommittedLookup

    /**
     * The job's outcome is the typed failure [error] names, with no card of its
     * own: the history row carries that code as its outcome and a null card id.
     * [event] is the stored terminal `lookup_error` event, numbered and stamped
     * like every other event in the job's log.
     */
    data class Failed(val error: LookupStreamError, val event: LookupJobEvent) : CommittedLookup

    /**
     * §7's fencing refused the whole commit and nothing was written: the job row
     * is gone, or it no longer carries this claim's token, or its lease had
     * expired at the database's clock, or the row is not this claim's `running`
     * job at all. No card, no history row and no terminal event were added, and
     * the caller that lost the claim must stop rather than finalize or re-deliver
     * a job another worker owns.
     */
    data object ClaimLost : CommittedLookup
}
