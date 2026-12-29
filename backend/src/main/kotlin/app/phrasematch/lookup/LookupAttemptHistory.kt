package app.phrasematch.lookup

import app.phrasematch.identity.LookupOwnerId
import java.time.Instant
import java.util.UUID

/**
 * #399: the owner of a refused submit's history row. An account owner names
 * the signed-in account behind an `X-Session-Credential` the submit route
 * accepted; a device owner names the device-token owner the row is filed
 * under while anonymous, and the row is unattached until sign-in moves its
 * `principal_id` (the `device_owner_id` never changes).
 */
sealed interface AttemptOwner {
    /** The account behind a signed-in submit. */
    data class Account(val principalId: UUID) : AttemptOwner

    /** The device-token owner of an anonymous submit. */
    data class Device(val owner: LookupOwnerId) : AttemptOwner
}

/**
 * #399: the history write for a submit the admission refused — one row in
 * its own transaction, tried once. The row is the attempt as submitted: the
 * phrase exactly as sent, the submitted `sourceLanguage` string (or `null`
 * when the body carried none or not a string), a `null` `card_id`, the
 * refusal's error code as `outcome`, and [at] as `looked_up_at`.
 *
 * A failure to write is the caller's problem to log, not a second answer:
 * the route still returns the original refusal. The seam is in the `lookup`
 * tree so the HTTP layer records refusals through it without reaching into
 * storage; [app.phrasematch.storage.JooqLookupAttemptHistory] implements it.
 */
interface LookupAttemptHistory {

    /**
     * Records one refused attempt. [outcome] is the refusal's wire error
     * code; [at] is the attempt's instant, already truncated to the
     * microseconds `timestamptz` keeps.
     */
    fun recordAttempt(owner: AttemptOwner, phrase: String, sourceLanguage: String?, outcome: String, at: Instant)
}
