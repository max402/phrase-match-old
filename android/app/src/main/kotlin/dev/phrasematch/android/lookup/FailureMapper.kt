package dev.phrasematch.android.lookup

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.network.ClientFailure

// The one place a lookup failure changes hands (ADR 0001, "Failure codes and
// retryability"): from the wire layer's typed outcomes onto the categories the
// lookup screen acts on.
//
// Two kinds of input arrive, and they are kept apart because they answer
// different questions:
//
// - [fromLookupError] takes a terminal `lookup_error` envelope, which is what
//   the backend said *about this lookup's result*. Its code and flag are the
//   server's and go to [MobileFailure.Generation] unchanged: a
//   `provider_timeout` is retryable because the server says so, and
//   `unsupported_phrase` is not because the server says so. Re-deriving either
//   flag here would silently overrule the one component that knows.
// - [from] takes a [ClientFailure], which is how
//   [dev.phrasematch.android.network.PhraseMatchClient] ends an exchange that
//   produced no result at all. Most of those are conditions this device
//   classifies — a broken connection, an expired deadline, an interrupted call —
//   and each gets its own category with a fixed flag. The one that carries a
//   server answer is [ClientFailure.Http], and it splits again: with an
//   envelope, the server's code and flag go to [MobileFailure.Http] verbatim;
//   without one the status alone is the verdict, and it says only *how* nothing
//   answered.
//
// A cancelled coroutine is not in this mapping at all, and that is deliberate:
// cancellation is the caller going away, not a failure, so it is rethrown where
// it is caught ([LookupViewModel]) instead of being turned into a category a user
// would be told about.

/** Maps the client's typed failures and the contract's error envelopes onto
 *  [MobileFailure] categories and retryability. */
object FailureMapper {

    /** The screen's verdict for one way an exchange ended without a result. */
    fun from(error: ClientFailure): MobileFailure = when (error) {
        is ClientFailure.Http -> fromHttpStatus(error.status, error.error)

        // A 412 is a verdict about a *stored card*: the revision its `If-Match`
        // stated had moved on. A lookup stream never answers 412 — the shared
        // surface carries it for the card save — and when it does reach here the
        // honest reading is "the answer this operation wanted is not the card
        // that exists", which is no result to show and no reason to resend the
        // same submission. Re-reading the card is the edit path's job (item 9).
        ClientFailure.Conflict -> MobileFailure.InvalidResponse

        // The socket went away mid-exchange: the device did not see a result, and
        // another attempt is a real option.
        ClientFailure.Disconnected -> MobileFailure.Interrupted
        ClientFailure.Unreachable -> MobileFailure.Unreachable
        ClientFailure.Timeout -> MobileFailure.Timeout
        ClientFailure.Interrupted -> MobileFailure.Interrupted
        ClientFailure.InvalidResponse -> MobileFailure.InvalidResponse
    }

    /** The screen's verdict for one terminal `lookup_error` envelope. */
    fun fromLookupError(error: ApiError): MobileFailure =
        MobileFailure.Generation(error.code, error.retryable)

    /** One non-success status, with or without the envelope the contract says it
     *  should carry.
     *
     *  An envelope answers for itself. Without one, only the status family is
     *  known, so only a status-family question is answered: a read or gateway
     *  timeout is the deadline expiring, a server or gateway failure is nothing
     *  usable answering at the configured address (both retryable), and anything
     *  else that carried no recognizable envelope is an answer this contract
     *  cannot read, which no amount of resending the same text promises to fix.
     *
     *  The one exception is a `409` carrying `lookup_in_progress` (GH-285): the
     *  durable job contract answers that conflict at submit with the same code
     *  a lookup stream's terminal `lookup_error` has always carried, and the
     *  screen must not tell the two apart — both are the server's verdict on
     *  this phrase, so the envelope goes to [MobileFailure.Generation] exactly
     *  as [fromLookupError] maps it. */
    private fun fromHttpStatus(status: Int, envelope: ApiError?): MobileFailure = when {
        envelope != null && status == 409 && envelope.code == "lookup_in_progress" ->
            MobileFailure.Generation(envelope.code, envelope.retryable)

        envelope != null -> MobileFailure.Http(envelope.code, envelope.retryable)
        status == 408 || status == 504 -> MobileFailure.Timeout
        status in 500..599 -> MobileFailure.Unreachable
        else -> MobileFailure.InvalidResponse
    }
}
