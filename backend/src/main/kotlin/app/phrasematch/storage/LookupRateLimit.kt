package app.phrasematch.storage

import java.time.Instant

/**
 * #309: the anonymous lookup rate-limit ledger — the persistence seam
 * [JooqLookupRateLimit] implements, over the V19 `lookup_rate_limit_submit` and
 * `lookup_rate_limit_generation` tables.
 *
 * The seam lives in the storage tree beside [CardStore] rather than in lookup,
 * because what it holds is a database ledger and not a policy: the numbers are
 * [app.phrasematch.lookup.LookupRateLimitProperties]'s settings, and the route
 * that asks is `POST /api/v1/lookup-jobs`. Both methods take the caller's
 * identity exactly as the ledger stores it — the SHA-256 digest of the device
 * token and the servlet container's `remoteAddr` — and never the token itself,
 * so a copied row cannot be presented as the credential that made it.
 *
 * **Two questions, two ledgers.** A submit and a generation are counted
 * separately because they cost different things: a submit is a request, a
 * generation is a provider call the request went on to buy. [checkSubmit] is
 * the request budget, over a rolling hour; [checkGeneration] is the work
 * budget, over a UTC day. Each is asked of two scopes — the device token and
 * the client address — because device tokens are free to mint, so a token
 * limit alone does not cap a flood.
 *
 * **Both calls are one decision each, not a read then a write.** Each runs in
 * one database transaction that locks the token and the address rows and then
 * increments *both* only when *both* are under their limits: a caller that is
 * over one limit is over it in both, so incrementing neither keeps the two
 * ledgers in step and makes "two concurrent anonymous submits under a limit of
 * 1 admit exactly one job" a fact of the database rather than a race the route
 * has to survive. A [RateLimitDecision.Limited] answer writes nothing at all.
 *
 * **What the caller decides.** Whether a submit is anonymous is the route's
 * judgment, not this seam's: a signed-in account skips both calls entirely
 * (the owner's Q2 B on #309) and keeps only #154's generation quota. Whether a
 * submit is a replay of a bound `Idempotency-Key` is the job ledger's, and
 * whether a submit is a generation at all is answered by [CardStore.findCard]:
 * a stored hit costs no provider call and so consumes no generation. Neither
 * of those judgments is made here.
 */
interface LookupRateLimit {

    /**
     * Asks whether [deviceTokenDigest]'s token and [remoteAddr] may spend one
     * more anonymous submit right now, and counts it when they may: the count
     * and the answer are one transaction, so a caller that is admitted is
     * counted before its next submit can be judged.
     *
     * [now] is the caller's instant — the window's edge and the counted row's
     * timestamp come from that one value, at the microsecond precision
     * `timestamptz` stores — so a test can pin a window without waiting for an
     * hour.
     *
     * [RateLimitDecision.Limited] means at least one of the two scopes is at
     * its limit, and nothing was written: the refused submit consumes no
     * budget of either kind.
     */
    fun checkSubmit(deviceTokenDigest: ByteArray, remoteAddr: String, now: Instant): RateLimitDecision

    /**
     * The same question for one anonymous *generation* — a submit whose
     * canonical lookup key holds no stored card — against the per-UTC-day
     * counters, over the same two scopes and the same one-transaction rule.
     *
     * Only a caller that has already been told [checkSubmit] allowed its submit
     * asks this: a stored hit never reaches it, and a limited generation leaves
     * the submit counters from [checkSubmit] incremented, because the request
     * was made and counted whether or not the work behind it was allowed.
     */
    fun checkGeneration(deviceTokenDigest: ByteArray, remoteAddr: String, now: Instant): RateLimitDecision
}

/**
 * What one rate-limit call decided. There is no third verdict and no partial
 * one: a storage failure surfaces as the store's translated data-access
 * failure rather than as an answer a caller could mistake for a refusal, and
 * [Limited] always means nothing was written.
 */
sealed interface RateLimitDecision {

    /** Both scopes are under their limits, and this submit or generation is now counted. */
    data object Allowed : RateLimitDecision

    /** At least one scope is at its limit; nothing was written, so the refusal consumes nothing. */
    data object Limited : RateLimitDecision
}