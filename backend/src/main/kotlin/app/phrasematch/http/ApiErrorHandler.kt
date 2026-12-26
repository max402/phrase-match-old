package app.phrasematch.http

import app.phrasematch.domain.ApiError
import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.PhraseNormalization
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.transaction.TransactionException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

/**
 * Signals one §4 error-envelope failure from inside the card controller.
 * The code carries its own status and retry behavior
 * ([ApiErrorCode]), so no call site can accidentally promise a retry the
 * contract forbids; [ApiErrorHandler] turns the exception into the envelope.
 */
class ApiException(val code: ApiErrorCode, message: String) : RuntimeException(message)

/** The envelope body for one code and message, as §4 fixes it. */
internal fun apiErrorEnvelope(code: ApiErrorCode, message: String?): ResponseEntity<String> {
    val error = ApiError(code, clipMessage(message), code.retryable)
    return ResponseEntity
        .status(code.status)
        .contentType(MediaType.APPLICATION_JSON)
        .body(DomainJson.mapper.writeValueAsString(error))
}

/** A success or error body rendered through the strict wire configuration. */
internal fun wireBody(value: Any): String = DomainJson.mapper.writeValueAsString(value)

/**
 * §4: never include SQL, stack traces, or provider responses in user-facing
 * messages, and [ApiError] caps a message at 500 characters. Validation lists
 * can run past that cap, so messages are clipped on code-point boundaries
 * (never mid-surrogate-pair) with an explicit ellipsis; an empty submitted
 * value is quoted as `""` and a wholly absent message becomes a fixed
 * placeholder, so the envelope's non-blank rule holds either way.
 */
internal fun clipMessage(message: String?): String {
    val trimmed = message?.trim().orEmpty()
    if (trimmed.isEmpty()) return "\"\""
    if (PhraseNormalization.codePointLength(trimmed) <= MAX_MESSAGE_CODE_POINTS) return trimmed
    val end = trimmed.offsetByCodePoints(0, MAX_MESSAGE_CODE_POINTS - ELLIPSIS.length)
    return trimmed.substring(0, end) + ELLIPSIS
}

private const val MAX_MESSAGE_CODE_POINTS = 500
private const val ELLIPSIS = "..."

/**
 * The narrowly scoped response handler for T-009's controllers: it maps
 * failures raised by [CardController] — and the conversion and media-type
 * failures its signature can trigger — onto the §4 envelope, and nothing
 * else. GH-289's account-only history read lives in
 * [PrincipalDataController], which answers its failures from its own
 * handlers. Other controllers (the lookup SSE controller of T-008,
 * liveness) keep their own error handling; this advice is scoped by
 * [assignableTypes] so it cannot reach them.
 *
 * What may reach the user here:
 * - [ApiException] — the controller's own verdict, with its code;
 * - a wrong-typed path or query value (a non-UUID card id, a non-decimal
 *   cursor) — `invalid_request`;
 * - a wrong `Content-Type` on a correction — `unsupported_media_type`;
 * - an unreadable body — `invalid_request`;
 * - a database failure — `storage_failure`, retryable per its code, with a
 *   fixed message so no SQL or driver text ever reaches the user. This covers
 *   the transaction layer's own failures too: a transaction that cannot start
 *   ([org.springframework.transaction.CannotCreateTransactionException]) or a
 *   transaction system failure ([org.springframework.transaction.TransactionSystemException]) fall outside the
 *   [DataAccessException] hierarchy but are the same storage verdict for the
 *   client.
 */
@RestControllerAdvice(assignableTypes = [CardController::class])
class ApiErrorHandler {

    @ExceptionHandler(ApiException::class)
    fun handleApiException(failure: ApiException): ResponseEntity<String> =
        apiErrorEnvelope(failure.code, failure.message)

    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun handleTypeMismatch(failure: MethodArgumentTypeMismatchException): ResponseEntity<String> =
        apiErrorEnvelope(
            ApiErrorCode.INVALID_REQUEST,
            "\"${failure.name}\" is not a value the contract accepts for this request " +
                "(expected ${failure.requiredType?.simpleName ?: "the contract's type"})",
        )

    @ExceptionHandler(HttpMediaTypeNotSupportedException::class)
    fun handleUnsupportedMediaType(failure: HttpMediaTypeNotSupportedException): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.UNSUPPORTED_MEDIA_TYPE, "this endpoint accepts application/json request bodies")

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun handleUnreadableBody(failure: HttpMessageNotReadableException): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, "the request body could not be read as one JSON document")

    @ExceptionHandler(DataAccessException::class)
    fun handleStorageFailure(failure: DataAccessException): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")

    /**
     * A failed transaction boundary that never became a statement failure —
     * a transaction that could not start, or a transaction-system failure —
     * is the same storage verdict for the client: `503 storage_failure`,
     * retryable, with the fixed message so no driver text leaks.
     */
    @ExceptionHandler(TransactionException::class)
    fun handleTransactionFailure(failure: TransactionException): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")
}
