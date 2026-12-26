package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.knowledge.StoredLookupRequest
import app.phrasematch.knowledge.StoredLookupResult
import app.phrasematch.knowledge.StoredLookupService
import java.util.UUID
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

/**
 * #151: the sense-navigation read route — `GET
 * /api/v2/senses/{senseId}?targetLanguage=de`.
 *
 * The route answers one exact sense with its stored, ranked counterpart
 * projection ([app.phrasematch.knowledge.CounterpartProjection], validated
 * by `contract/mvp/counterpart-projection.schema.json`). Navigation is by
 * sense id alone: following a counterpart means requesting the sense id the
 * previous projection named, and that sense's *own* outgoing assertions
 * decide the next projection — nothing here infers a reverse edge or
 * reuses the previous one.
 *
 * Failures are answered as envelopes returned from the handler — the
 * [PrincipalDataController] convention for routes outside the scoped
 * [ApiErrorHandler]'s advice — and every parameter verdict comes before any
 * storage read:
 *
 * - a missing, blank, or unapproved `targetLanguage` is `400
 *   invalid_request`: the MVP's target pair is the fixed `de, en` selection
 *   V1's card contract already pins, and a language outside it is not a
 *   filter this projection can answer;
 * - a malformed `senseId` is `400 invalid_request`, in the same wording
 *   [ApiErrorHandler] uses for the card and history routes;
 * - a well-formed request for a sense no row carries is `404 not_found`; a
 *   stored sense whose approved assertions hold no counterpart in the
 *   requested language is `200` with an empty counterpart array — the walk
 *   ran and found nothing, which is an answer, not a missing resource;
 * - a storage or transaction failure is `503 storage_failure`, retryable,
 *   with the same fixed message the other v2 routes return.
 *
 * The success response is the projection document itself; its counterpart
 * array's order is the served rank.
 */
@RestController
@RequestMapping("/api/v2/senses")
class KnowledgeController(private val storedLookup: StoredLookupService) {

    @GetMapping("/{senseId}")
    fun getSense(
        @PathVariable senseId: UUID,
        @RequestParam(name = "targetLanguage", required = false) targetLanguage: String?,
    ): ResponseEntity<String> {
        // The parameter verdicts come before any storage read.
        val language = targetLanguage?.trim()
        if (language.isNullOrEmpty()) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, "a sense navigation must state its targetLanguage")
        }
        val targetLanguage = TargetLanguage.entries.firstOrNull { it.wireValue == language }
            ?: return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the approved target languages are ${
                    TargetLanguage.entries.joinToString(" and ") { it.wireValue }
                }, got: \"${clipMessage(language)}\"",
            )

        val result = try {
            storedLookup.find(StoredLookupRequest(senseId, targetLanguage))
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }

        return when (result) {
            is StoredLookupResult.Found -> ResponseEntity
                .ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(wireBody(result.projection))

            StoredLookupResult.NotFound -> apiErrorEnvelope(
                ApiErrorCode.NOT_FOUND,
                "no stored sense is filed under the id \"$senseId\"",
            )
        }
    }

    /**
     * A non-UUID path value is refused before [getSense] runs. [ApiErrorHandler]
     * maps that conversion failure only for the card and history controllers,
     * so this route answers it here with the same envelope wording.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun handleTypeMismatch(failure: MethodArgumentTypeMismatchException): ResponseEntity<String> =
        apiErrorEnvelope(
            ApiErrorCode.INVALID_REQUEST,
            "\"${failure.name}\" is not a value the contract accepts for this request " +
                "(expected ${failure.requiredType?.simpleName ?: "the contract's type"})",
        )

    /** The storage verdict, worded as [ApiErrorHandler] words it for the card and history routes. */
    private fun storageFailure(): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")
}

