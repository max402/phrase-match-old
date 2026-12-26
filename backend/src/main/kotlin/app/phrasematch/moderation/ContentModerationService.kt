package app.phrasematch.moderation

import app.phrasematch.community.Report
import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.identity.AdminPrincipal
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service

/**
 * #165: the content moderation service — a moderator reads the report
 * queue, decides a pending report, and edits or removes the reported
 * content (part of #3; #162's reporting files the queue rows and #164's
 * proposal review is the audit writer beside this one).
 *
 * The policy this service settles on, recorded as the owner's "all
 * defaults" answer on #165 (Default A on the report-moderation question):
 *
 * - A report is `pending`, `dismissed`, or `actioned`. The queue is the
 *   still-pending rows, **oldest first** under the store's increasing
 *   identity — the same queue rule #164 settled for proposals.
 * - **A decision happens once**: a report that is no longer pending
 *   carries no further transition — a repeated decision is a conflict that
 *   writes nothing, so the recorded audit trail holds exactly one entry per
 *   decision.
 * - **Dismiss closes a report and changes nothing**: the reported content
 *   stays readable exactly as it was.
 * - **Actioned applies a content action**: the decision carries the edit or
 *   removal it acted on — and the content acted on is **the content the
 *   report was filed against**; a decision naming another row is refused
 *   with nothing written — and the action, the report transition and the
 *   audit append land in **one transaction** — a failed audit write rolls
 *   the content change and the report status back with it.
 * - The approved target types are **comments and senses**, and the approved
 *   content actions are **edit and remove**. A removal is a **tombstone**:
 *   the row survives with a stored `removed_at` instant, public reads hide
 *   removed content, and the audit entry is what shows the item was removed
 *   — a repeated removal answers the recorded `removed` status without
 *   appending a duplicate content-removal event.
 * - The audit keeps #164's field set — actor, action, target, reason and
 *   timestamp — one entry per decision: a dismissed report's entry names
 *   the report, and an actioned decision's entry names the content action
 *   it applied. A decision whose removal found its content already
 *   tombstoned — a second report of one comment — appends no second
 *   content-removal event, but its own entry names the report with the
 *   `actioned` action, so the decision keeps its moderator, reason and
 *   timestamp.
 * - An edit is bounded by the same rule the content it edits was written
 *   with: a comment body 1–2000 code points and a sense's published label
 *   (its stored gloss) 1–200 code points after trimming, counted with
 *   [PhraseNormalization.codePointLength] — #160's and #161's bounds.
 *
 * Every stored instant is taken from the injected [Clock] and truncated to
 * the microseconds `timestamptz` keeps, the same rule `ProposalService` and
 * `ReportingService` follow.
 *
 * The persistence seams are [ReportModerationStore] and
 * [CommentModerationStore], implemented by `JooqCommunityStore` (the store
 * that already owns the report and comment tables), and [SenseModerationStore],
 * implemented by `JooqKnowledgeStore` (the store that owns the sense table) —
 * each in the style of [ProposalModerationStore]: the stores answer stored
 * facts and perform the writes, one decision or one content action per
 * transaction, and the verdicts below are this service's. The ticket
 * proposed one `ModerationResult` for both entry points; the two verdict
 * families carry different facts, so each gets its own sealed type here, the
 * way #164 kept `ModerationResult` distinct from the store's own
 * `DecideProposalOutcome`.
 */

/**
 * The report-decision vocabulary: [wireValue] is how the decision route and
 * the body's `decision` field spell the verdict, and [statusValue] is the
 * report status V15's review CHECK admits — the verdict as the report's
 * stored state spells it.
 */
enum class ReportDecisionKind(val wireValue: String, val statusValue: String) {
    /** The report is closed with no change to the reported content. */
    DISMISS("dismiss", "dismissed"),

    /** The report is closed by applying the content action it carries. */
    ACTIONED("actioned", "actioned"),
}

/** What kind of content a moderation action targets: the approved target types. */
enum class ModerationTargetType(val wireValue: String) {
    /** A `sense_comments` row — one comment on one sense's thread. */
    COMMENT("comment"),

    /** A `senses` row — one stored sense. */
    SENSE("sense"),
}

/**
 * The content a moderation action targets: its kind and the stored row's id
 * as the target kind's route spells it — a comment by `sense_comments`'s
 * decimal cursor id, a sense by its dashed UUID — the same opaque wire text
 * #162's report target carries, for the same reason the two tables do not
 * share an id shape.
 */
data class ModerationTarget(val type: ModerationTargetType, val id: String)

/**
 * The content-action vocabulary: [wireValue] is how the moderation routes
 * and the audit entry's action spell the verdict.
 */
enum class ContentActionKind(val wireValue: String) {
    /** The stored text is replaced with the action's text. */
    EDIT("edit"),

    /** The row is tombstoned: a stored `removed_at`, never a deletion. */
    REMOVE("remove"),
}

/**
 * One content action: [kind] is the verdict and [text] is the replacement
 * text an [ContentActionKind.EDIT] carries — required, trimmed and bounded
 * by the service — or `null` for a [ContentActionKind.REMOVE], whose text
 * the route ignores.
 */
data class ContentAction(
    val kind: ContentActionKind,
    val text: String?,
)

/**
 * The content an actioned report decision acted on: the [target] the action
 * was applied to and the [action] itself. The store applies it only when it
 * is the content the report was filed against — a decision whose content
 * names another row is refused with nothing written, and the reported
 * content stays public until its own report is decided.
 */
data class ContentDecision(
    val target: ModerationTarget,
    val action: ContentAction,
)

/**
 * One report decision: [kind] is the verdict, [content] is the content
 * decision an [ReportDecisionKind.ACTIONED] decision carries and a
 * [ReportDecisionKind.DISMISS] decision must not, and [reason] is the
 * moderator's stated reason or `null` when the decision carries none —
 * retained in the audit entry as given, whether or not a decision states one.
 */
data class ReportDecision(
    val kind: ReportDecisionKind,
    val content: ContentDecision?,
    val reason: String?,
)

/**
 * The stored fact one report decision is written from, all of it already
 * settled before the transaction opens: [reportId] names the row, [kind]
 * and [content] are the verdict and the content decision it carries,
 * [actorPrincipalId] is the accepted administrator's principal, and
 * [decidedAt] is the service's truncated instant.
 */
data class ReportDecisionCommand(
    val reportId: Long,
    val kind: ReportDecisionKind,
    val content: ContentDecision?,
    val actorPrincipalId: UUID,
    val reason: String?,
    val decidedAt: Instant,
)

/**
 * The stored facts one report decision is made from, in the ticket's order:
 * the report row lock, the state check, then the content action, the status
 * transition and the audit append. [ReportMissing] is an id no report row
 * carries; [AlreadyDecided] carries the status the row already holds;
 * [UnknownContentTarget] carries the decision's content target when no
 * stored comment or sense is filed under it, or when the content is not the
 * content the report was filed against; [Decided] carries the report as it
 * is stored after the transition.
 */
sealed interface DecideReportOutcome {
    /** No report is filed under the id. Nothing was written. */
    data object ReportMissing : DecideReportOutcome

    /** The report is not pending: its stored [status], no transition made. */
    data class AlreadyDecided(val status: String) : DecideReportOutcome

    /**
     * The decision's content names a target no row carries, or is not the
     * content the report was filed against. Nothing was written.
     */
    data class UnknownContentTarget(val target: ModerationTarget) : DecideReportOutcome

    /** The decision was stored: [report] as stored after the transition. */
    data class Decided(val report: Report) : DecideReportOutcome
}

/**
 * The stored fact one standalone comment moderation is written from:
 * [commentId] names the row, [action] is the edit or removal,
 * [actorPrincipalId] is the accepted administrator's principal, and
 * [actedAt] is the service's truncated instant.
 */
data class CommentModerationCommand(
    val commentId: Long,
    val action: ContentAction,
    val actorPrincipalId: UUID,
    val actedAt: Instant,
)

/**
 * The stored facts one comment moderation answers: [CommentMissing] is an id
 * no comment row carries; [Edited] carries the stored replacement body;
 * [Removed] carries whether the row was live when this action arrived
 * (`false`) or already carried a tombstone (`true` — the recorded status
 * the repeat answers, with no duplicate audit entry).
 */
sealed interface ModerateCommentOutcome {
    /** No comment is filed under the id. Nothing was written. */
    data object CommentMissing : ModerateCommentOutcome

    /** The body was replaced: [body] as stored after the edit. */
    data class Edited(val body: String) : ModerateCommentOutcome

    /** The row is tombstoned, or already was: [alreadyRemoved]. */
    data class Removed(val alreadyRemoved: Boolean) : ModerateCommentOutcome
}

/**
 * The stored fact one standalone sense moderation is written from:
 * [senseId] names the row, [action] is the edit or removal,
 * [actorPrincipalId] is the accepted administrator's principal, and
 * [actedAt] is the service's truncated instant.
 */
data class SenseModerationCommand(
    val senseId: UUID,
    val action: ContentAction,
    val actorPrincipalId: UUID,
    val actedAt: Instant,
)

/**
 * The stored facts one sense moderation answers: [SenseMissing] is an id no
 * sense row carries; [Edited] carries the stored replacement gloss and the
 * published revision the sense now holds — an edit is a published change, so
 * it advances the revision by one, the way #164's approval does; [Removed]
 * carries whether the row was live when this action arrived (`false`) or
 * already carried a tombstone (`true`).
 */
sealed interface ModerateSenseOutcome {
    /** No sense is filed under the id. Nothing was written. */
    data object SenseMissing : ModerateSenseOutcome

    /** The gloss was replaced and the revision advanced: [gloss] and [revision] as stored. */
    data class Edited(val gloss: String, val revision: Long) : ModerateSenseOutcome

    /** The row is tombstoned, or already was: [alreadyRemoved]. */
    data class Removed(val alreadyRemoved: Boolean) : ModerateSenseOutcome
}

/**
 * The report-decision verdict the route turns into its answer: [Decided]
 * carries the stored report as it stands after the transition;
 * [AlreadyDecided] is the repeat-decision conflict that writes nothing;
 * [UnknownReport] and [UnknownContentTarget] are the two ids no row
 * carries. The ticket proposed the shared [ModerationResult] here too; its
 * proposal-specific variants (the stale base, the published revision) carry
 * no meaning for a report, so this family is its own.
 */
sealed interface ReportModerationResult {
    /** The report was decided: the route's 200. */
    data class Decided(val report: Report) : ReportModerationResult

    /** The report already carries this or another verdict: the route's 409. */
    data class AlreadyDecided(val status: String) : ReportModerationResult

    /** No report is filed under the id: the route's 404. */
    data class UnknownReport(val reportId: Long) : ReportModerationResult

    /**
     * The decision's content names no stored comment or sense, or is not the
     * content the report was filed against: the route's 404.
     */
    data class UnknownContentTarget(val target: ModerationTarget) : ReportModerationResult
}

/**
 * The content-moderation verdict the route turns into its answer: [Edited]
 * carries the stored replacement text and — for a sense, the published
 * revision the edit advanced — [Removed] answers the recorded `removed`
 * status, including for a repeat removal, and [UnknownTarget] is the id no
 * row carries.
 */
sealed interface ContentModerationResult {
    /** The text was replaced: [text] as stored, [revision] the published revision for a sense edit. */
    data class Edited(val target: ModerationTarget, val text: String, val revision: Long?) : ContentModerationResult

    /** The row is tombstoned, or already was: the route's 200 either way, with no duplicate audit entry. */
    data class Removed(val target: ModerationTarget) : ContentModerationResult

    /** No comment or sense is filed under the target id: the route's 404. */
    data class UnknownTarget(val target: ModerationTarget) : ContentModerationResult
}

/** An edit text outside the bound of the content it edits, after trimming: the route's 400. */
class InvalidContentTextException(message: String) : RuntimeException(message)

/**
 * The persistence seam the report decisions work through, implemented by
 * `JooqCommunityStore`, which owns the report and comment tables and writes
 * the audit entry on the same transaction DSL. One decision is one
 * transaction: the report row lock, the state check, the content action, the
 * status transition, and the audit insert — so the audit-failure case rolls
 * all of them back together.
 */
interface ReportModerationStore {
    /**
     * The still-pending reports, oldest first under the store's increasing
     * identity — the queue the owner's answer orders, the same rule #164
     * settled for the proposal queue.
     */
    fun pendingReports(): List<Report>

    /**
     * Decides [command]: `null` never arises — an id no report carries is
     * [DecideReportOutcome.ReportMissing], a row that is not pending is
     * [DecideReportOutcome.AlreadyDecided], and an actioned decision whose
     * content names a target no row carries — or is not the content the
     * report was filed against — is [DecideReportOutcome.UnknownContentTarget]
     * with nothing written; otherwise the writes land and
     * [DecideReportOutcome.Decided] answers. A removal that finds its content
     * already tombstoned — a second report of one comment — still transitions
     * the report and records its own `actioned` audit entry naming the
     * report, appending no duplicate content-removal event.
     */
    fun decide(command: ReportDecisionCommand): DecideReportOutcome
}

/**
 * The persistence seam for standalone comment moderation, implemented by
 * `JooqCommunityStore`. One moderation is one transaction: the comment row
 * lock, the edit or tombstone, and the audit insert.
 */
interface CommentModerationStore {
    /**
     * Moderates the comment [CommentModerationCommand.commentId]:
     * [ModerateCommentOutcome.CommentMissing] for an id no row carries; an
     * edit replaces the body and records its audit entry; a removal
     * tombstones a live row and records its audit entry, and answers
     * [ModerateCommentOutcome.Removed] with `alreadyRemoved = true` — no
     * duplicate audit entry — for a row that already carries a tombstone.
     */
    fun moderate(command: CommentModerationCommand): ModerateCommentOutcome
}

/**
 * The persistence seam for standalone sense moderation, implemented by
 * `JooqKnowledgeStore`, which owns the sense table. One moderation is one
 * transaction: the sense row lock, the edit or tombstone, and the audit
 * insert.
 */
interface SenseModerationStore {
    /**
     * Moderates the sense [SenseModerationCommand.senseId]:
     * [ModerateSenseOutcome.SenseMissing] for an id no row carries; an edit
     * replaces the published gloss, advances the revision by one, and
     * records its audit entry; a removal tombstones a live row and records
     * its audit entry, and answers [ModerateSenseOutcome.Removed] with
     * `alreadyRemoved = true` — no duplicate audit entry — for a row that
     * already carries a tombstone.
     */
    fun moderate(command: SenseModerationCommand): ModerateSenseOutcome
}

/**
 * The content moderation policy: the approved queue order, the report
 * decision transitions and their conflicts, the approved target types and
 * content actions with their text bounds, and the audit record every
 * decision leaves. The administrator gate is #163's boundary — a route that
 * reaches this service already holds an accepted [AdminPrincipal] — so this
 * service checks no grant of its own.
 */
@Service
class ContentModerationService(
    private val reportModeration: ReportModerationStore,
    private val commentModeration: CommentModerationStore,
    private val senseModeration: SenseModerationStore,
    private val clock: Clock,
) {

    /**
     * The still-pending reports, oldest first — the queue the moderator
     * works. [actor] is the accepted administrator the boundary issued; the
     * queue holds every pending report, whoever filed it.
     */
    fun pendingQueue(actor: AdminPrincipal): List<Report> = reportModeration.pendingReports()

    /**
     * Decides the report [reportId] per [decision]: the store checks the
     * report's state inside one transaction, applies an actioned decision's
     * content decision to the published content, transitions the report's
     * status, and records the actor, action, target, reason and timestamp
     * from the approved field set — all or nothing. [actor] is audited as
     * the action's actor.
     *
     * [reportId] is the report's database-generated numeric id — the
     * identity V13's `reports` carries; the ticket's proposed signature
     * sketched it as a `UUID`, but no uuid column keys a stored report, the
     * same deviation #164 took for proposals.
     */
    fun decideReport(
        actor: AdminPrincipal,
        reportId: Long,
        decision: ReportDecision,
    ): ReportModerationResult {
        val content = when (decision.kind) {
            ReportDecisionKind.DISMISS ->
                // A dismiss closes the report and changes nothing, so it
                // carries no content decision.
                decision.content?.let {
                    throw IllegalArgumentException("a dismissed report carries no content decision")
                }
            ReportDecisionKind.ACTIONED -> {
                val carried = decision.content
                    ?: throw IllegalArgumentException("an actioned report carries its content decision")
                ContentDecision(carried.target, validatedContent(carried.target, carried.action))
            }
        }
        val outcome = reportModeration.decide(
            ReportDecisionCommand(
                reportId = reportId,
                kind = decision.kind,
                content = content,
                actorPrincipalId = actor.principal.principalId,
                reason = decision.reason,
                decidedAt = now(),
            ),
        )
        return when (outcome) {
            is DecideReportOutcome.Decided -> ReportModerationResult.Decided(outcome.report)
            is DecideReportOutcome.AlreadyDecided -> ReportModerationResult.AlreadyDecided(outcome.status)
            is DecideReportOutcome.UnknownContentTarget ->
                ReportModerationResult.UnknownContentTarget(outcome.target)
            DecideReportOutcome.ReportMissing -> ReportModerationResult.UnknownReport(reportId)
        }
    }

    /**
     * Moderates [target] per [action], with no report in the loop: the
     * store edits or tombstones the row inside one transaction and records
     * the audit entry. A removal is a tombstone, and a repeat removal
     * answers the recorded `removed` status with no duplicate audit entry.
     * [actor] is audited as the action's actor.
     */
    fun moderateContent(
        actor: AdminPrincipal,
        target: ModerationTarget,
        action: ContentAction,
    ): ContentModerationResult {
        val validated = validatedContent(target, action)
        return when (target.type) {
            ModerationTargetType.COMMENT -> {
                val commentId = target.id.toLongOrNull()
                    ?: return ContentModerationResult.UnknownTarget(target)
                when (
                    val outcome = commentModeration.moderate(
                        CommentModerationCommand(commentId, validated, actor.principal.principalId, now()),
                    )
                ) {
                    is ModerateCommentOutcome.Edited ->
                        ContentModerationResult.Edited(target, outcome.body, revision = null)
                    is ModerateCommentOutcome.Removed -> ContentModerationResult.Removed(target)
                    ModerateCommentOutcome.CommentMissing -> ContentModerationResult.UnknownTarget(target)
                }
            }
            ModerationTargetType.SENSE -> {
                val senseId = runCatching { UUID.fromString(target.id) }.getOrNull()
                    ?: return ContentModerationResult.UnknownTarget(target)
                when (
                    val outcome = senseModeration.moderate(
                        SenseModerationCommand(senseId, validated, actor.principal.principalId, now()),
                    )
                ) {
                    is ModerateSenseOutcome.Edited ->
                        ContentModerationResult.Edited(target, outcome.gloss, outcome.revision)
                    is ModerateSenseOutcome.Removed -> ContentModerationResult.Removed(target)
                    ModerateSenseOutcome.SenseMissing -> ContentModerationResult.UnknownTarget(target)
                }
            }
        }
    }

    /**
     * The edit bound of the content the action edits: a comment body carries
     * #160's 1–2000-code-point bound and a sense's published label #161's
     * 1–200-code-point bound, both counted in code points after trimming; a
     * removal carries no text and passes through.
     */
    private fun validatedContent(target: ModerationTarget, action: ContentAction): ContentAction {
        if (action.kind == ContentActionKind.REMOVE) return action
        val text = action.text?.trim()
        val length = text?.let { PhraseNormalization.codePointLength(it) }
        val max = when (target.type) {
            ModerationTargetType.COMMENT -> MAX_COMMENT_CODE_POINTS
            ModerationTargetType.SENSE -> MAX_LABEL_CODE_POINTS
        }
        if (text == null || length == null || length < 1 || length > max) {
            val field = if (target.type == ModerationTargetType.COMMENT) "body" else "label"
            throw InvalidContentTextException(
                "a ${target.type.wireValue} $field must be 1-$max characters after trimming, got ${length ?: 0}",
            )
        }
        return action.copy(text = text)
    }

    /** The stored instant: the clock's, truncated to the microseconds timestamptz keeps. */
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        /** #160's comment bound, reused for the admin edit of a comment body. */
        const val MAX_COMMENT_CODE_POINTS = 2000

        /** #161's label bound, reused for the admin edit of a sense's published gloss. */
        const val MAX_LABEL_CODE_POINTS = 200
    }
}