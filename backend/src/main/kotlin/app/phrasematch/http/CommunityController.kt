package app.phrasematch.http

import app.phrasematch.community.CommentBodyRejectedException
import app.phrasematch.community.CommunityService
import app.phrasematch.community.CounterpartLike
import app.phrasematch.community.NotAnAccountException
import app.phrasematch.community.TermsRequiredException
import app.phrasematch.community.UnknownSenseException
import app.phrasematch.community.UnknownTermsException
import app.phrasematch.community.UnknownVariantException
import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.SessionPrincipal
import app.phrasematch.identity.SessionService
import java.util.UUID
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpHeaders
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException

/**
 * #160: the community contribution routes — `POST /api/v1/terms/acceptance`,
 * `PUT|DELETE /api/v1/variants/{variantId}/like`,
 * `GET|POST /api/v1/senses/{senseId}/comments`, and #380's account-scoped
 * `GET /api/v1/senses/{senseId}/counterpart-likes` — under `/api/v1` like
 * the rest of the authenticated surface and behind the same
 * [ApiRequestGuard] registration as every other API route.
 *
 * The conventions are the principal-scoped routes' ([PrincipalDataController],
 * [IdentityController]): the principal is bound from the
 * `Authorization: Bearer <credential>` header and resolved through
 * [SessionService.resolve]; failures are answered as envelopes returned from
 * the handlers — an absent header, a wrong scheme, an unknown credential, an
 * expired session, and a resolved principal that `google_accounts` does not
 * carry all answer the same 401 `unauthorized`; an account without accepted
 * terms answers the new 403 `terms_required`; an id no stored row carries is
 * `404 not_found`; a body this route cannot read, an unknown terms id, an
 * out-of-bounds comment body, and a malformed cursor are `400
 * invalid_request`; and a storage or transaction failure is the retryable
 * `503 storage_failure` with the fixed message the other routes return.
 *
 * The thread read takes no credential at all — anonymous readers may read —
 * and serves the service's page document `{items, nextBefore}` newest-first.
 */
@RestController
@RequestMapping("/api/v1")
class CommunityController(
    private val sessions: SessionService,
    private val community: CommunityService,
) {

    /**
     * Files the caller's acceptance of the development terms and answers 204.
     * A repeat acceptance answers 204 again; any other `termsId` is 400
     * `invalid_request`. The body is `{"termsId": "…"}` — one string, no
     * other property ([DomainJson]'s strict rules refuse the rest).
     */
    @PostMapping("/terms/acceptance")
    fun acceptTerms(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestBody(required = false) body: String?,
    ): ResponseEntity<String> {
        val principal = principalOf(authorization) ?: return unauthorized()
        refuseNonAccount(principal)?.let { return it }
        if (!isConcreteJson(contentType)) {
            return apiErrorEnvelope(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
        val request = try {
            DomainJson.mapper.readValue(body, TermsAcceptanceRequest::class.java)
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid {\"termsId\": …} document: ${clipMessage(failure.message)}",
            )
        }
        return try {
            community.acceptTerms(principal, request.termsId)
            ResponseEntity.noContent().build()
        } catch (failure: NotAnAccountException) {
            unauthorized()
        } catch (failure: UnknownTermsException) {
            apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the terms id is not one this service offers; the development terms are " +
                    "\"${CommunityService.DEVELOPMENT_TERMS_ID}\"",
            )
        }
    }

    /** Adds the caller's like on the directed variant and answers 200 `{liked, count}`. */
    @PutMapping("/variants/{variantId}/like")
    fun like(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @PathVariable variantId: UUID,
    ): ResponseEntity<String> = setLike(authorization, variantId, liked = true)

    /** Removes the caller's like on the directed variant and answers 200 `{liked, count}`. */
    @DeleteMapping("/variants/{variantId}/like")
    fun unlike(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @PathVariable variantId: UUID,
    ): ResponseEntity<String> = setLike(authorization, variantId, liked = false)

    /**
     * The one handler behind PUT and DELETE: the credential and the account
     * and terms gates come from the service, the variant's existence from
     * the store, and the answer is the stored like state either way.
     */
    private fun setLike(authorization: String?, variantId: UUID, liked: Boolean): ResponseEntity<String> {
        val principal = principalOf(authorization) ?: return unauthorized()
        val state = try {
            community.setLike(principal, variantId, liked)
        } catch (failure: NotAnAccountException) {
            return unauthorized()
        } catch (failure: TermsRequiredException) {
            return termsRequired()
        } catch (failure: UnknownVariantException) {
            return notFound("no directed variant is filed under the id \"$variantId\"")
        }
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(state))
    }

    /**
     * Files the caller's comment on the sense's thread and answers 201 with
     * the stored comment. The body is `{"body": "…"}`; the service trims it
     * and requires 1 to 2000 code points, answering 400
     * `invalid_request` outside those bounds with nothing stored. An unknown
     * sense is 404 `not_found`.
     */
    @PostMapping("/senses/{senseId}/comments")
    fun addComment(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestBody(required = false) body: String?,
        @PathVariable senseId: UUID,
    ): ResponseEntity<String> {
        val principal = principalOf(authorization) ?: return unauthorized()
        refuseNonAccount(principal)?.let { return it }
        if (!isConcreteJson(contentType)) {
            return apiErrorEnvelope(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
        val request = try {
            DomainJson.mapper.readValue(body, CommentRequest::class.java)
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid {\"body\": …} document: ${clipMessage(failure.message)}",
            )
        }
        val comment = try {
            community.addComment(principal, senseId, request.body)
        } catch (failure: NotAnAccountException) {
            return unauthorized()
        } catch (failure: TermsRequiredException) {
            return termsRequired()
        } catch (failure: CommentBodyRejectedException) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, failure.message)
        } catch (failure: UnknownSenseException) {
            return notFound("no stored sense is filed under the id \"$senseId\"")
        }
        return ResponseEntity
            .status(201)
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(comment))
    }

    /**
     * #380: the account's existing counterpart likes on the sense —
     * `{"items":[{"variantId":…,"liked":…,"count":…}]}` with one entry per
     * accepted outgoing variant, sorted by variant id. The route is
     * account-only and answers `Cache-Control: no-store` on success: the
     * like states are the caller's, and a cached answer would outlive the
     * account's next write. No terms acceptance is required for this read.
     * An absent or removed sense is 404 `not_found` after the account
     * check; a malformed sense id is the 400 `invalid_request` the path
     * binding answers.
     */
    @GetMapping("/senses/{senseId}/counterpart-likes")
    fun readCounterpartLikes(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @PathVariable senseId: UUID,
    ): ResponseEntity<String> {
        val principal = principalOf(authorization) ?: return unauthorized()
        refuseNonAccount(principal)?.let { return it }
        val items = try {
            community.readCounterpartLikes(principal, senseId)
        } catch (failure: UnknownSenseException) {
            return notFound("no stored sense is filed under the id \"$senseId\"")
        }
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .body(wireBody(CounterpartLikePage(items)))
    }

    /**
     * One page of the sense's thread, newest first — `{items, nextBefore}`
     * with the service's page size — and no credential of any kind: an
     * anonymous reader may read. A malformed `before` is 400
     * `invalid_request`; an unknown sense is 404 `not_found`.
     */
    @GetMapping("/senses/{senseId}/comments")
    fun readThread(
        @RequestParam(name = "before", required = false) before: String?,
        @PathVariable senseId: UUID,
    ): ResponseEntity<String> {
        val cursor = try {
            before?.let { parseCursor(it) }
        } catch (failure: ApiException) {
            return apiErrorEnvelope(failure.code, failure.message)
        }
        val page = try {
            community.readThread(senseId, cursor)
        } catch (failure: UnknownSenseException) {
            return notFound("no stored sense is filed under the id \"$senseId\"")
        }
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(page))
    }

    /**
     * A non-UUID path value is refused before the handlers run, the same
     * envelope wording [KnowledgeController] uses for its sense id.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun handleTypeMismatch(failure: MethodArgumentTypeMismatchException): ResponseEntity<String> =
        apiErrorEnvelope(
            ApiErrorCode.INVALID_REQUEST,
            "\"${failure.name}\" is not a value the contract accepts for this request " +
                "(expected ${failure.requiredType?.simpleName ?: "the contract's type"})",
        )

    /**
     * A storage or transaction failure anywhere in a handler — including the
     * session resolution in [principalOf], which runs outside every per-route
     * try block — is the retryable `503 storage_failure`, the same verdict the
     * handlers return for it.
     */
    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun handleStorageFailure(failure: Exception): ResponseEntity<String> = storageFailure()

    /**
     * The caller's resolved principal, or `null` for every refusal — the
     * same single 401 convention [IdentityController] pins.
     */
    private fun principalOf(authorization: String?): SessionPrincipal? {
        val credential = authorization
            ?.takeIf { it.startsWith(BEARER_PREFIX) }
            ?.removePrefix(BEARER_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return credential?.let { sessions.resolve(it) }
    }

    /**
     * A resolved non-account principal is the same 401 as an unknown
     * credential, answered before Content-Type or JSON so a missing or
     * unreadable body cannot turn that refusal into a 400 or 415. The same
     * order [AccountDeletionController] uses for its confirm body.
     */
    private fun refuseNonAccount(principal: SessionPrincipal): ResponseEntity<String>? =
        try {
            community.requireAccount(principal)
            null
        } catch (failure: NotAnAccountException) {
            unauthorized()
        }

    /** The write refusal for an absent credential or a non-account session. */
    private fun unauthorized() = apiErrorEnvelope(
        ApiErrorCode.UNAUTHORIZED,
        "this route needs an account session credential in the Authorization: Bearer header",
    )

    /** The contribution refusal for an account without accepted terms. */
    private fun termsRequired() = apiErrorEnvelope(
        ApiErrorCode.TERMS_REQUIRED,
        "contributing to the community requires accepting the terms first",
    )

    private fun notFound(message: String) = apiErrorEnvelope(ApiErrorCode.NOT_FOUND, message)

    /** The storage verdict, worded as [ApiErrorHandler] words it for the other routes. */
    private fun storageFailure(): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")

    /** The exclusive cursor: one decimal comment id, exactly as the wire spells it. */
    private fun parseCursor(before: String): Long =
        DECIMAL.matchEntire(before)?.groupValues?.get(1)?.toLongOrNull()
            ?: throw ApiException(
                ApiErrorCode.INVALID_REQUEST,
                "before must be a decimal comment id, got: ${clipMessage(before)}",
            )

    /**
     * A concrete JSON media type — the same check [PrincipalDataController]
     * makes of its bodies; a missing or unparseable Content-Type is as
     * unsupported as a wrong one.
     */
    private fun isConcreteJson(contentType: String?): Boolean {
        val parsed = try {
            contentType?.let { MediaType.parseMediaType(it) }
        } catch (failure: InvalidMediaTypeException) {
            null
        }
        val subtype = parsed?.subtype?.lowercase()
        return parsed != null &&
            parsed.isConcrete &&
            parsed.type.equals("application", ignoreCase = true) &&
            (subtype == "json" || (subtype?.endsWith("+json") == true && !subtype.contains('*')))
    }

    /** The acceptance route's body: one terms id, nothing else. */
    private data class TermsAcceptanceRequest(val termsId: String)

    /** The comment route's body: one body string, nothing else. */
    private data class CommentRequest(val body: String)

    /** #380's counterpart-like read's answer: the required items array. */
    private data class CounterpartLikePage(val items: List<CounterpartLike>)

    private companion object {
        private const val BEARER_PREFIX = "Bearer "
        val DECIMAL = Regex("([0-9]+)")
    }
}
