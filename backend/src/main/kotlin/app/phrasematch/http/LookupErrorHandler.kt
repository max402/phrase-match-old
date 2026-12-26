package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import org.springframework.dao.DataAccessException
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.transaction.TransactionException

/**
 * The §4 envelope for everything [LookupController] can refuse *before* it opens
 * a stream, mapped from the exceptions the controller raises to the codes §4
 * assigns them. It is scoped by [assignableTypes] to the lookup route exactly as
 * T-009's [ApiErrorHandler] is scoped to the card and history routes, so the two
 * advices cannot reach each other's controllers and neither can silently become
 * the other's policy.
 *
 * What may reach the user here:
 *
 * - [ApiException] — the controller's own verdict, carrying its code: the
 *   `unsupported_media_type` refusal of the request body's type, the
 *   `invalid_request` refusals of a body that is not one valid lookup document
 *   (through [DomainJson]'s strict wire rules), not valid UTF-8, or invalid on
 *   the phrase and target-language rules [RequestValidator] owns, and the
 *   `busy` refusal of a submission the bounded streaming pool would have had to
 *   queue. The code carries its own status and retry behavior, so no call site
 *   can promise a retry §4 forbids.
 * - a storage failure — `storage_failure`, retryable per its code, with a fixed
 *   message so no SQL, driver text, or stack trace reaches the user. Before the
 *   stream this is a database that cannot be reached at all; once the stream is
 *   open [LookupService] answers storage failures itself with the matching stream
 *   code, and this advice never sees those, because they arrive as `lookup_error`
 *   frames rather than as exceptions.
 * - a failed transaction boundary that never became a statement failure — a
 *   transaction that could not start, or a transaction-system failure — which is
 *   the same storage verdict for the client, as [ApiErrorHandler] documents for
 *   the card and history routes.
 *
 * Origin and body-cap refusals do not appear here: [ApiRequestGuard] answers them
 * with the same [apiErrorEnvelope] builder before any handler method runs, so the
 * envelope is identical on both paths while neither path depends on the other.
 *
 * #170 adds [LookupJobController] to the controllers this advice serves, because
 * the durable job routes refuse with the same codes in the same envelope and open
 * the same kind of stream: its device-token and cursor refusals, its
 * `idempotency_conflict`, and its `busy` — raised by [LookupJobEventStream] when
 * every job event tail is occupied — all arrive before a body exists, and its
 * storage failures arrive from the ledger. The two controllers keep their own
 * policies: this advice names no status the routes' own code does not carry.
 *
 * A failure this advice does not name reaches Spring MVC's own error handling.
 * That is deliberate: after a stream is open, MVC cannot put a JSON envelope into
 * a response whose body is already frames of a different media type, and §4 gives
 * the open stream exactly one way to say "this did not work" — the `lookup_error`
 * terminal event, which [LookupService] emits and this advice has no part in.
 */
@RestControllerAdvice(assignableTypes = [LookupController::class, LookupJobController::class])
class LookupErrorHandler {

    @ExceptionHandler(ApiException::class)
    fun handleApiException(failure: ApiException): ResponseEntity<String> =
        apiErrorEnvelope(failure.code, failure.message)

    @ExceptionHandler(DataAccessException::class)
    fun handleStorageFailure(failure: DataAccessException): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")

    @ExceptionHandler(TransactionException::class)
    fun handleTransactionFailure(failure: TransactionException): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")
}
