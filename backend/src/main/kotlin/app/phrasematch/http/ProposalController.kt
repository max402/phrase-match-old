package app.phrasematch.http

import app.phrasematch.community.NotAnAccountException
import app.phrasematch.community.Proposal
import app.phrasematch.community.ProposalService
import app.phrasematch.community.ProposalSubmission
import app.phrasematch.community.ProposalTextRejectedException
import app.phrasematch.community.StaleBaseRevisionException
import app.phrasematch.community.TermsRequiredException
import app.phrasematch.community.UnknownSenseException
import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.SessionPrincipal
import app.phrasematch.identity.SessionService
import java.util.UUID
import org.springframework.dao.DataAccessException
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * #161: the change-proposal routes — `POST /api/v1/proposals` and
 * `GET /api/v1/proposals` — under `/api/v1` like the rest of the
 * authenticated surface and behind the same [ApiRequestGuard] registration
 * as every other API route.
 *
 * The conventions are the community routes' ([CommunityController]): the
 * principal is bound from the `Authorization: Bearer <credential>` header
 * and resolved through [SessionService.resolve]; failures are answered as
 * envelopes returned from the handlers — an absent header, a wrong scheme,
 * an unknown credential, and an expired session all answer the same 401
 * `unauthorized`; a resolved principal that `google_accounts` does not
 * carries answers the same 401 before the body is read; an account without
 * accepted terms answers #160's 403 `terms_required`; an id no stored sense
 * carries is `404 not_found`; a base revision that is not the sense's
 * current revision is `409 stale_base`; a body this route cannot read, an
 * unknown property, and an out-of-bounds label or note are `400
 * invalid_request`; and a storage or transaction failure is the retryable
 * `503 storage_failure` with the fixed message the other routes return.
 *
 * A new proposal answers `201` with the stored row `{id, senseId,
 * baseRevision, label, note, status, createdAt}`; the same proposer, sense,
 * base revision, label and note while the earlier proposal is still pending
 * answers `200` with the stored row it repeats. The list is the caller's own
 * proposals, newest first, as `{items:[proposal]}`.
 */
@RestController
@RequestMapping("/api/v1/proposals")
class ProposalController(
    private val sessions: SessionService,
    private val proposals: ProposalService,
) {

    /**
     * Files the caller's proposal and answers 201 with the stored row, or
     * 200 with the stored pending row the submission repeats. The body is
     * `{"senseId": "…", "baseRevision": …, "label": "…", "note": "…"}` —
     * `note` optional ([DomainJson]'s strict rules refuse every other
     * property); the service trims both texts and bounds them, answering 400
     * `invalid_request` outside the owner's bounds with nothing stored.
     */
    @PostMapping
    fun submit(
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
            DomainJson.mapper.readValue(body, ProposalRequest::class.java)
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid {\"senseId\": …, \"baseRevision\": …, " +
                    "\"label\": …, \"note\": …} document: ${clipMessage(failure.message)}",
            )
        }
        val submission = try {
            proposals.propose(principal, request.senseId, request.baseRevision, request.label, request.note)
        } catch (failure: NotAnAccountException) {
            return unauthorized()
        } catch (failure: TermsRequiredException) {
            return termsRequired()
        } catch (failure: ProposalTextRejectedException) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, failure.message)
        } catch (failure: UnknownSenseException) {
            return notFound("no stored sense is filed under the id \"${request.senseId}\"")
        } catch (failure: StaleBaseRevisionException) {
            return apiErrorEnvelope(
                ApiErrorCode.STALE_BASE,
                "the proposal's base revision is not the sense's current revision; " +
                    "the sense is at revision ${failure.currentRevision}",
            )
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return when (submission) {
            is ProposalSubmission.Created -> ResponseEntity
                .status(201)
                .contentType(MediaType.APPLICATION_JSON)
                .body(wireBody(submission.proposal))
            is ProposalSubmission.Existing -> ResponseEntity
                .ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(wireBody(submission.proposal))
        }
    }

    /**
     * The caller's own proposals, newest first, as `{items:[proposal]}`.
     * An absent or unreadable credential is the same 401 the write answers;
     * a principal with no proposals reads an empty list.
     */
    @GetMapping
    fun list(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
    ): ResponseEntity<String> {
        val principal = principalOf(authorization) ?: return unauthorized()
        val items = try {
            proposals.list(principal)
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(ProposalList(items)))
    }

    /**
     * The caller's resolved principal, or `null` for every refusal — the
     * same single 401 convention [CommunityController] pins.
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
     * order [CommunityController] uses for its comment body.
     */
    private fun refuseNonAccount(principal: SessionPrincipal): ResponseEntity<String>? =
        try {
            proposals.requireAccount(principal)
            null
        } catch (failure: NotAnAccountException) {
            unauthorized()
        } catch (failure: DataAccessException) {
            storageFailure()
        } catch (failure: TransactionException) {
            storageFailure()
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

    /**
     * A concrete JSON media type — the same check [CommunityController]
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

    /** The proposal route's body: the four fields the contract names, nothing else. */
    private data class ProposalRequest(
        val senseId: UUID,
        val baseRevision: Long,
        val label: String,
        val note: String? = null,
    )

    /** The list route's answer: the caller's proposals, newest first. */
    private data class ProposalList(val items: List<Proposal>)

    private companion object {
        private const val BEARER_PREFIX = "Bearer "
    }
}