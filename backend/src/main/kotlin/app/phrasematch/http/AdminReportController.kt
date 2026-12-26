package app.phrasematch.http

import app.phrasematch.community.Report
import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.AdminPrincipal
import app.phrasematch.moderation.ContentAction
import app.phrasematch.moderation.ContentActionKind
import app.phrasematch.moderation.ContentDecision
import app.phrasematch.moderation.ContentModerationResult
import app.phrasematch.moderation.ContentModerationService
import app.phrasematch.moderation.InvalidContentTextException
import app.phrasematch.moderation.ModerationTarget
import app.phrasematch.moderation.ModerationTargetType
import app.phrasematch.moderation.ReportDecision
import app.phrasematch.moderation.ReportDecisionKind
import app.phrasematch.moderation.ReportModerationResult
import java.time.Instant
import java.util.UUID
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
 * #165: the report moderation routes — `GET /api/v1/admin/reports`,
 * `POST /api/v1/admin/reports/{reportId}/decision`, and
 * `POST /api/v1/admin/moderation` — in the administration tree
 * [AdminAccessFilter] guards, so the #163 boundary answers every refusal
 * ahead of these handlers: an absent or unreadable credential is the 401
 * `unauthorized` envelope and a resolved principal without a current grant
 * is the 403 `admin_required` envelope, in every mode. What reaches a
 * handler here already holds an accepted [AdminPrincipal], which the
 * controller reads from the request attribute the filter set rather than
 * resolving a credential of its own — the actor an audit entry names is the
 * one the boundary accepted.
 *
 * The queue is the still-pending reports, oldest first, as
 * `{items:[report]}` — the owner's queue rule, #164's for proposals.
 *
 * A decision carries `{"decision": "dismiss" | "actioned", "content": …,
 * "reason": …}` — `reason` optional ([DomainJson]'s strict rules refuse
 * every other property; any other `decision` value is 400
 * `invalid_request`). A dismissal carries no `content` and changes nothing;
 * an action carries `content`
 * `{"targetType": "comment" | "sense", "targetId": "…", "action": "edit" |
 * "remove", "text": "…"}` — `text` required for an edit, ignored for a
 * removal — and the content action, the report transition and the audit
 * append land in one transaction. Both verdicts answer 200 with the stored
 * report as it stands after the transition; a decision on a report that
 * already carries a verdict is `409 report_already_decided` with the
 * recorded verdict untouched; an id no report carries, and an actioned
 * decision whose content names a target no row carries, are `404
 * not_found`; a text outside the bound of the content it edits is `400
 * invalid_request`; and a storage or transaction failure is the retryable
 * `503 storage_failure` — which for a decision also means the content
 * change and the status rolled back with the failed audit write.
 *
 * The moderation route carries the same content decision with no report in
 * the loop: `{"targetType": …, "targetId": …, "action": "edit" | "remove",
 * "text": …}` answers 200 with the stored result — an edit's stored text
 * and, for a sense, the published revision it advanced — or the recorded
 * `removed` status, a repeat removal included, with no duplicate audit
 * entry.
 */
@RestController
@RequestMapping("/api/v1/admin")
class AdminReportController(
    private val moderation: ContentModerationService,
) {

    /**
     * The still-pending reports, oldest first, as `{items:[report]}`.
     * A moderator with an empty queue reads an empty list.
     */
    @GetMapping("/reports")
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
            .body(wireBody(AdminReportQueue(items.map(::reportItem))))
    }

    /**
     * Decides the report [reportId]: the decision transitions the report,
     * applies an actioned decision's content action in the same transaction,
     * and records the audit entry — or answers the conflict envelope with
     * nothing written. The body is
     * `{"decision": "dismiss" | "actioned", "content": {…}, "reason": "…"}`
     * with `content` required for an action and forbidden for a dismissal,
     * and `reason` optional.
     */
    @PostMapping("/reports/{reportId}/decision")
    fun decide(
        @RequestAttribute(name = AdminAccessFilter.ADMIN_PRINCIPAL_ATTRIBUTE) admin: AdminPrincipal,
        @PathVariable reportId: Long,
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
                "the request body is not one valid {\"decision\": \"dismiss\" | \"actioned\", " +
                    "\"content\": {\"targetType\": …, \"targetId\": …, \"action\": …, \"text\": …}, " +
                    "\"reason\": \"…\"} document: ${clipMessage(failure.message)}",
            )
        }
        val kind = when (request.decision) {
            ReportDecisionKind.DISMISS.wireValue -> ReportDecisionKind.DISMISS
            ReportDecisionKind.ACTIONED.wireValue -> ReportDecisionKind.ACTIONED
            else -> return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the decision must be \"dismiss\" or \"actioned\", got: ${clipMessage(request.decision)}",
            )
        }
        val content = try {
            contentDecisionOf(kind, request.content)
        } catch (failure: IllegalArgumentException) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, failure.message)
        }
        val result = try {
            moderation.decideReport(admin, reportId, ReportDecision(kind, content, request.reason))
        } catch (failure: InvalidContentTextException) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, failure.message)
        } catch (failure: IllegalArgumentException) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, failure.message)
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return when (result) {
            is ReportModerationResult.Decided -> ResponseEntity
                .ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(wireBody(reportItem(result.report)))
            is ReportModerationResult.AlreadyDecided -> apiErrorEnvelope(
                ApiErrorCode.REPORT_ALREADY_DECIDED,
                "the report already carries the verdict \"${result.status}\"; a decision happens once",
            )
            is ReportModerationResult.UnknownReport -> notFound(
                "no report is filed under the id ${result.reportId}",
            )
            is ReportModerationResult.UnknownContentTarget -> notFound(
                "no stored ${result.target.type.wireValue} filed under the id \"${result.target.id}\" " +
                    "is the content this report was filed against",
            )
        }
    }

    /**
     * Moderates content with no report in the loop: the body is
     * `{"targetType": "comment" | "sense", "targetId": "…", "action":
     * "edit" | "remove", "text": "…"}` — `text` required for an edit — and
     * the answer is the stored result: an edit's stored text and, for a
     * sense, the published revision it advanced, or the recorded `removed`
     * status (a repeat removal included, with no duplicate audit entry).
     */
    @PostMapping("/moderation")
    fun moderate(
        @RequestAttribute(name = AdminAccessFilter.ADMIN_PRINCIPAL_ATTRIBUTE) admin: AdminPrincipal,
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
            DomainJson.mapper.readValue(body, ModerationRequest::class.java)
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid {\"targetType\": \"comment\" | \"sense\", " +
                    "\"targetId\": \"…\", \"action\": \"edit\" | \"remove\", \"text\": \"…\"} " +
                    "document: ${clipMessage(failure.message)}",
            )
        }
        val target = try {
            targetOf(request.targetType, request.targetId)
        } catch (failure: IllegalArgumentException) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, failure.message)
        }
        val action = try {
            actionOf(request.action, request.text)
        } catch (failure: IllegalArgumentException) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, failure.message)
        }
        val result = try {
            moderation.moderateContent(admin, target, action)
        } catch (failure: InvalidContentTextException) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, failure.message)
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return when (result) {
            is ContentModerationResult.Edited -> ResponseEntity
                .ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    wireBody(
                        ModerationAnswer(
                            targetType = result.target.type.wireValue,
                            targetId = result.target.id,
                            action = ContentActionKind.EDIT.wireValue,
                            status = "edited",
                            text = result.text,
                            revision = result.revision,
                        ),
                    ),
                )
            is ContentModerationResult.Removed -> ResponseEntity
                .ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    wireBody(
                        ModerationAnswer(
                            targetType = result.target.type.wireValue,
                            targetId = result.target.id,
                            action = ContentActionKind.REMOVE.wireValue,
                            status = "removed",
                            text = null,
                            revision = null,
                        ),
                    ),
                )
            is ContentModerationResult.UnknownTarget -> notFound(
                "no stored ${result.target.type.wireValue} is filed under the id \"${result.target.id}\"",
            )
        }
    }

    /**
     * The decision body's `content`, checked against the decision: an
     * actioned decision carries its content decision, a dismissal carries
     * none. The wire target and action are resolved here so the service is
     * typed with values, never with request text.
     */
    private fun contentDecisionOf(
        kind: ReportDecisionKind,
        content: ContentRequest?,
    ): ContentDecision? {
        if (kind == ReportDecisionKind.DISMISS) {
            content?.let {
                throw IllegalArgumentException("a dismissed report carries no content; remove it from the body")
            }
            return null
        }
        val carried = content
            ?: throw IllegalArgumentException("an actioned report carries its content decision")
        return ContentDecision(
            target = targetOf(carried.targetType, carried.targetId),
            action = actionOf(carried.action, carried.text),
        )
    }

    /** The wire target: one of the approved target kinds and its opaque id text. */
    private fun targetOf(targetType: String, targetId: String): ModerationTarget {
        val type = ModerationTargetType.entries.firstOrNull { it.wireValue == targetType }
            ?: throw IllegalArgumentException(
                "\"${clipMessage(targetType)}\" is not a moderation target; " +
                    "expected one of ${ModerationTargetType.entries.joinToString { it.wireValue }}",
            )
        return ModerationTarget(type, targetId)
    }

    /** The wire action: one of the approved content actions and its edit text. */
    private fun actionOf(action: String, text: String?): ContentAction {
        val kind = ContentActionKind.entries.firstOrNull { it.wireValue == action }
            ?: throw IllegalArgumentException(
                "the action must be \"edit\" or \"remove\", got: ${clipMessage(action)}",
            )
        if (kind == ContentActionKind.EDIT && text.isNullOrBlank()) {
            throw IllegalArgumentException("an edit carries its replacement text in \"text\"")
        }
        return ContentAction(kind, text)
    }

    private fun notFound(message: String) = apiErrorEnvelope(ApiErrorCode.NOT_FOUND, message)

    /** The storage verdict, worded as [ApiErrorHandler] words it for the other routes. */
    private fun storageFailure(): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")

    /**
     * A concrete JSON media type — the same check [AdminProposalController]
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

    /**
     * One stored report as the wire item: the target's kind and id spelled
     * as the flat `targetType`/`targetId` pair the reporting routes use, so
     * the queue and the decision answer name a target the same way every
     * other route does.
     */
    private fun reportItem(report: Report) = ReportItem(
        id = report.id,
        reporterPrincipalId = report.reporterPrincipalId,
        targetType = report.target.type.wireValue,
        targetId = report.target.id,
        reason = report.reason.wireValue,
        status = report.status,
        createdAt = report.createdAt,
    )

    /** The decision route's body: the decision, its optional content, and the optional reason. */
    private data class DecisionRequest(
        val decision: String,
        val content: ContentRequest? = null,
        val reason: String? = null,
    )

    /** The content decision inside a decision body: the target and the action. */
    private data class ContentRequest(
        val targetType: String,
        val targetId: String,
        val action: String,
        val text: String? = null,
    )

    /** The moderation route's body: the target and the action, no report. */
    private data class ModerationRequest(
        val targetType: String,
        val targetId: String,
        val action: String,
        val text: String? = null,
    )

    /** The queue route's answer: the pending reports, oldest first. */
    private data class AdminReportQueue(val items: List<ReportItem>)

    /** One report as the wire item. */
    private data class ReportItem(
        val id: Long,
        val reporterPrincipalId: UUID,
        val targetType: String,
        val targetId: String,
        val reason: String,
        val status: String,
        val createdAt: Instant,
    )

    /** The moderation route's answer: the stored result of the action. */
    private data class ModerationAnswer(
        val targetType: String,
        val targetId: String,
        val action: String,
        val status: String,
        val text: String?,
        val revision: Long?,
    )
}