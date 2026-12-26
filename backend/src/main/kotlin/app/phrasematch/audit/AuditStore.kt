package app.phrasematch.audit

import java.time.Instant
import java.util.UUID

/**
 * #164: the audit-write seam — the first audit writer of the moderation
 * surface (part of #3).
 *
 * The owner's "all defaults" answer on #164 fixes the retained audit field
 * set: actor, action, target, reason and timestamp. [AuditEntry] is exactly
 * that set and nothing else — no request identifiers, no provider payloads,
 * no free-form context — because the privacy rule the community surface
 * follows ("retain only necessary moderation/audit evidence") is what this
 * table answers.
 *
 * The entry is a stored fact, not a verdict: the moderation service decides
 * the action and supplies the actor the administrator boundary accepted, and
 * the store writes what it is given. [append] is a standalone write. The
 * moderation decision writes the same audit row on the transaction that
 * checks the proposal state and the published base revision and applies an
 * approved change, so a failed audit write rolls the publication and the
 * proposal status back with it, and a committed decision always has its
 * audit row.
 */

/**
 * One recorded moderation action: the [AuditStore.append] value.
 *
 * [actorPrincipalId] is the accepted administrator's principal — what an
 * administrative action is audited against, the `AdminPrincipal` the
 * authorization boundary issued. [action] is one of the verdict vocabulary
 * constants below, [targetKind] names what was acted on, and exactly one of
 * [targetId] and [targetUuid] names its row: the bigint identity a comment
 * or a report carries, or the dashed UUID a sense carries (#165 — V15 pins
 * that exactly one is set). [reason] is the moderator's stated reason or
 * `null` when the decision carried none, and [createdAt] is the stored
 * instant the caller truncated to the microseconds `timestamptz` keeps, the
 * rule every stored instant here follows.
 */
data class AuditEntry(
    val actorPrincipalId: UUID,
    val action: String,
    val targetKind: String,
    val targetId: Long? = null,
    val targetUuid: UUID? = null,
    val reason: String?,
    val createdAt: Instant,
) {
    companion object {
        /** The approval verdict, as the audit and the proposal status spell it. */
        const val ACTION_APPROVE = "approve"

        /** The rejection verdict, as the audit and the proposal status spell it. */
        const val ACTION_REJECT = "reject"

        /** The dismissal verdict, as the audit and the report status spell it (#165). */
        const val ACTION_DISMISS = "dismiss"

        /** The edit verdict, as the audit spells a replaced comment body or sense gloss (#165). */
        const val ACTION_EDIT = "edit"

        /** The removal verdict, as the audit spells a tombstoned comment or sense (#165). */
        const val ACTION_REMOVE = "remove"

        /**
         * The actioned-decision verdict, as the audit spells a report's own
         * transition when the decision it lands with applied no new content
         * change — a second report of one comment whose removal found the row
         * already tombstoned (#165). The content keeps its single removal
         * event; this entry records the moderator, the report, the reason and
         * the instant of the decision that closed it.
         */
        const val ACTION_ACTIONED = "actioned"

        /** The target kind #164's audit writer records: a change proposal. */
        const val TARGET_KIND_PROPOSAL = "proposal"

        /** The target kind #165's report decisions record: a filed report. */
        const val TARGET_KIND_REPORT = "report"

        /** The target kind #165's content moderation records: a comment row. */
        const val TARGET_KIND_COMMENT = "comment"

        /** The target kind #165's content moderation records: a sense row. */
        const val TARGET_KIND_SENSE = "sense"
    }
}

/**
 * The persistence seam that records audit entries, implemented by
 * `JooqAuditStore`. It stores entries and answers nothing — the audit is
 * write-only here: the queue and the decision verdicts read the proposal
 * store, not the audit trail.
 */
interface AuditStore {
    /**
     * Records [entry] as its own unit of work. The moderation decision
     * writes the same row on its transaction DSL; a failed insert there
     * fails that transaction, which is the rollback the ticket's
     * audit-failure case proves.
     */
    fun append(entry: AuditEntry): Unit
}
