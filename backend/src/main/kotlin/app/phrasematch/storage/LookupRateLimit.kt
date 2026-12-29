package app.phrasematch.storage

import java.time.Instant

/**
 * #399: the anonymous lookup rate limits' persistence seam, implemented by
 * [JooqLookupRateLimit] on V19's two ledger tables. [app.phrasematch.lookup.AnonymousLookupLimit]
 * is the only caller: the HTTP layer admits anonymous submits and generations
 * through that service, never through this seam, so the `http` tree gains no
 * new `storage` dependency for the limits.
 *
 * Each check is one transaction and decides both scopes together — the device
 * token's and the client address's. A check increments both scopes only when
 * both are below their limits; when either is at its limit, neither moves and
 * the answer is [RateLimitDecision.Limited]. The token's subject is the
 * lowercase hex of the device token's SHA-256 digest; the address's subject
 * is the request's remote address, never a forwarded-for header.
 *
 * The submit window is the rolling hour before [now]; the generation window
 * is the UTC date of [now].
 */
interface LookupRateLimit {

    /**
     * Admits one anonymous submit: counts it under both the token's rolling
     * hour and the address's, or admits nothing when either scope is already
     * at its limit.
     */
    fun checkSubmit(deviceTokenDigest: ByteArray, remoteAddr: String, now: Instant): RateLimitDecision

    /**
     * Admits one anonymous generation: counts it under both the token's UTC
     * day and the address's, or admits nothing when either scope is already
     * at its limit.
     */
    fun checkGeneration(deviceTokenDigest: ByteArray, remoteAddr: String, now: Instant): RateLimitDecision
}

/** The verdict of a [LookupRateLimit] check: the submit or generation is counted, or it is not. */
sealed class RateLimitDecision {
    /** Both scopes were below their limits; both were incremented. */
    object Allowed : RateLimitDecision()

    /** At least one scope was at its limit; neither was incremented. */
    object Limited : RateLimitDecision()
}
