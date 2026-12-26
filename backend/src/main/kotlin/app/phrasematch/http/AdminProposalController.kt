package app.phrasematch.http

import app.phrasematch.community.Proposal
import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.AdminPrincipal
import app.phrasematch.moderation.ModerationAction
import app.phrasematch.moderation.ModerationResult
import app.phrasematch.moderation.ProposalDecision
import app.phrasematch.moderation.ProposalModerationService
import org.springframework.dao.DataAccessException
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestAttribute
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * #164: the moderation routes — `GET /api/v1/admin/proposals` and
 * `POST /api/v1/admin/proposals/{id}/decision` — in the administration tree
 * [AdminAccessFilter] guards, so the #163 boundary answers every refusal
 * ahead of these handlers: an absent or unreadable credential is the 401
 * `unauthorized` envelope and a resolved principal without a current grant
 * is the 403 `admin_required` envelope, in every mode. What reaches a
 * handler here already holds an accepted [AdminPrincipal], which the
 * controller reads from the request attribute the filter set rather than
 * resolving a credential of its own — the actor an audit entry names is the
 * one the boundary accepted.
 *
 * The queue is the still-pending proposals, oldest first, as
 * `{items:[proposal]}` — the order the owner's answer fixes.
 *
 * A decision carries `{"decision": "approve" | "reject", "reason": "…"}` —
 * `reason` optional ([DomainJson]'s strict rules refuse every other
 * property; any other `decision` value is 400 `invalid_request`). An
 * approval publishes the proposed label and advances the sense's revision;
 * a rejection publishes nothing; both answer 200 with the stored proposal
 * as it stands after the transition, and both leave exactly one audit
 * entry. The conflicts are the envelopes: an approval whose base revision
 * is not the sense's current revision is `409 stale_base` with the
 * proposal still pending and nothing published, an approval against a
 * tombstoned sense is `409 sense_removed` with the proposal still pending
 * (a rejection stays available), a decision on a proposal
 * that already carries a verdict is `409 proposal_already_decided` with
 * the recorded verdict untouched, an id no proposal carries is
 * `404 not_found`, and a storage or transaction failure is the retryable
 * `503 storage_failure` — which for a decision also means the publication
 * and the status rolled back with the failed audit write.
 */
@RestController
@RequestMapping("/api/v1/admin/proposals")
class AdminProposalController(
    private val moderation: ProposalModerationService,
) {

    /**
     * The still-pending proposals, oldest first, as `{items:[proposal]}`.
     * A moderator with an empty queue reads an empty list.
     */
    @GetMapping
    fun queue(
        @RequestAttribute(name = AdminAccessFilter.ADMIN_PRINCIPAL_ATTRIBUTE) admin: AdminPrincipal,
    ): ResponseEntity<String> {
        val items = try {
            moderation.pendingQueue(admin)
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(AdminProposalQueue(items)))
    }

    /**
     * Decides the proposal [proposalId]: the decision transitions the
     * proposal, publishes an approved label in the same transaction, and
     * records the audit entry — or answers the conflict envelope with
     * nothing written. The body is
     * `{"decision": "approve" | "reject", "reason": "…"}`, `reason`
     * optional.
     */
    @PostMapping("/{proposalId}/decision")
    fun decide(
        @RequestAttribute(name = AdminAccessFilter.ADMIN_PRINCIPAL_ATTRIBUTE) admin: AdminPrincipal,
        @PathVariable proposalId: Long,
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestBody(required = false) body: String?,
    ): ResponseEntity<String> {
        if (!isConcreteJson(contentType)) {
            return apiErrorEnvelope(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
        val request = try {
            DomainJson.mapper.readValue(body, DecisionRequest::class.java)
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid {\"decision\": \"approve\" | \"reject\", " +
                    "\"reason\": \"…\"} document: ${clipMessage(failure.message)}",
            )
        }
        val action = when (request.decision) {
            ModerationAction.APPROVE.wireValue -> ModerationAction.APPROVE
            ModerationAction.REJECT.wireValue -> ModerationAction.REJECT
            else -> return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the decision must be \"approve\" or \"reject\", got: ${clipMessage(request.decision)}",
            )
        }
        val result = try {
            moderation.decideProposal(admin, proposalId, ProposalDecision(action, request.reason))
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return when (result) {
            is ModerationResult.Approved -> decided(result.proposal)
            is ModerationResult.Rejected -> decided(result.proposal)
            is ModerationResult.StaleBase -> apiErrorEnvelope(
                ApiErrorCode.STALE_BASE,
                "the proposal's base revision is not the sense's current revision; " +
                    "the sense is at revision ${result.currentRevision}",
            )
            is ModerationResult.SenseRemoved -> apiErrorEnvelope(
                ApiErrorCode.SENSE_REMOVED,
                "the proposal's sense was removed; an approval would publish to hidden content",
            )
            is ModerationResult.AlreadyDecided -> apiErrorEnvelope(
                ApiErrorCode.PROPOSAL_ALREADY_DECIDED,
                "the proposal already carries the verdict \"${result.status}\"; a decision happens once",
            )
            is ModerationResult.UnknownProposal -> notFound(
                "no change proposal is filed under the id ${result.proposalId}",
            )
        }
    }

    private fun notFound(message: String) = apiErrorEnvelope(ApiErrorCode.NOT_FOUND, message)

    /** The decided proposal as stored after its transition, the 200 both verdicts answer. */
    private fun decided(proposal: Proposal): ResponseEntity<String> =
        ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(proposal))

    /** The storage verdict, worded as [ApiErrorHandler] words it for the other routes. */
    private fun storageFailure(): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")

    /**
     * A concrete JSON media type — the same check [ProposalController]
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

    /** The decision route's body: the two fields the contract names, nothing else. */
    private data class DecisionRequest(
        val decision: String,
        val reason: String? = null,
    )

    /** The queue route's answer: the pending proposals, oldest first. */
    private data class AdminProposalQueue(val items: List<Proposal>)
}
