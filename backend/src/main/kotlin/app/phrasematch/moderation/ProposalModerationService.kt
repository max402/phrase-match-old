package app.phrasematch.moderation

import app.phrasematch.community.Proposal
import app.phrasematch.identity.AdminPrincipal
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service

/**
 * #164: the proposal moderation service — a moderator reads the approved
 * queue and decides a pending proposal, and an approved decision is what
 * publishes the proposed change (part of #3; #161's submission leaves the
 * published projection untouched).
 *
 * The policy this service settles on, recorded as the owner's "all
 * defaults" answer on #164 (Default A on the review question):
 *
 * - A proposal is `pending`, `approved`, or `rejected`. The queue is the
 *   still-pending rows, **oldest first** under the store's increasing
 *   identity.
 * - A decision is made behind the #163 administrator boundary: the actor is
 *   the accepted [AdminPrincipal] the boundary issued, never a header a
 *   route trusts on its own.
 * - **Approval publishes**: in one transaction the proposal's state and the
 *   published base revision are checked, the approved label lands on the
 *   sense — the sense's stored gloss is its published label, #161's reading
 *   — the sense's revision advances, and the audit row is recorded. A stale
 *   base is a conflict and stays unpublished: the proposal remains pending
 *   and nothing of the projection moves.
 * - **A decision happens once**: a proposal that is no longer pending
 *   carries no further transition — a repeated decision is a conflict that
 *   writes nothing, so the recorded audit trail holds exactly one entry per
 *   proposal.
 * - The audit keeps the owner's field set — actor, action, target, reason
 *   and timestamp — appended **inside the same transaction**, so a failed
 *   audit write rolls the publication and the proposal status back with it.
 *
 * Every stored instant is taken from the injected [Clock] and truncated to
 * the microseconds `timestamptz` keeps, the same rule `ProposalService` and
 * `CommunityService` follow.
 *
 * The persistence seam is [ProposalModerationStore], implemented by
 * `JooqAuditStore` in the style of [app.phrasematch.community.ProposalStore]:
 * the store answers stored facts and performs the writes — the state check,
 * the base revision check, the projection change, the status transition and
 * the audit append are one transaction — and the verdicts below are this
 * service's.
 */

/**
 * The decision vocabulary: [wireValue] is how the decision route, the audit
 * entry's action and the migration's action CHECK spell the verdict, and
 * [statusValue] is the proposal status V14's review CHECK admits — the
 * verdict as the proposal's stored state spells it.
 */
enum class ModerationAction(val wireValue: String, val statusValue: String) {
    /** The proposal is accepted and its label is published. */
    APPROVE("approve", "approved"),

    /** The proposal is declined; nothing is published. */
    REJECT("reject", "rejected"),
}

/**
 * One decision the moderator made: [action] is the verdict and [reason] is
 * the stated reason or `null` when the decision carries none. The reason is
 * retained in the audit entry as given — the field set the owner's answer
 * fixes keeps it whether or not a decision states one.
 */
data class ProposalDecision(
    val action: ModerationAction,
    val reason: String?,
)

/**
 * The stored fact one decision is written from, all of it already settled
 * before the transaction opens: [proposalId] names the row, [action] and
 * [reason] are the verdict, [actorPrincipalId] is the accepted
 * administrator's principal, and [decidedAt] is the service's truncated
 * instant.
 */
data class ModerationDecision(
    val proposalId: Long,
    val action: ModerationAction,
    val reason: String?,
    val actorPrincipalId: UUID,
    val decidedAt: Instant,
)

/**
 * The stored facts one decision is made from, in the ticket's order: the
 * state check first, then the published base revision check, then the
 * writes. [ProposalMissing] is an id no proposal row carries;
 * [AlreadyDecided] carries the status the row already holds;
 * [StaleBase] carries the sense's current revision when the proposal's base
 * is not it; [SenseRemoved] is an approval against a tombstoned sense,
 * which publishes nothing and leaves the proposal pending; [Applied] carries
 * the decided proposal as it is stored after the transition and the
 * published revision the sense now holds (the base revision for a rejection,
 * which publishes nothing).
 */
sealed interface DecideProposalOutcome {
    /** No proposal is filed under the id. Nothing was written. */
    data object ProposalMissing : DecideProposalOutcome

    /** The proposal is not pending: its stored [status], no transition made. */
    data class AlreadyDecided(val status: String) : DecideProposalOutcome

    /** The sense has moved on: its current [currentRevision], nothing published. */
    data class StaleBase(val currentRevision: Long) : DecideProposalOutcome

    /**
     * The proposed sense already carries a tombstone (GH-165): an approval
     * would publish to a row every read path hides, so the conflict answers
     * before any write and the proposal remains pending.
     */
    data object SenseRemoved : DecideProposalOutcome

    /** The decision was stored: [proposal] as stored after the transition, [publishedRevision] the sense holds. */
    data class Applied(val proposal: Proposal, val publishedRevision: Long) : DecideProposalOutcome
}

/**
 * The decision verdict the route turns into its answer: [Approved] and
 * [Rejected] carry the stored proposal as it stands after the transition —
 * an approval has published the proposed label and advanced the sense's
 * revision, a rejection has published nothing. [StaleBase], [SenseRemoved]
 * and [AlreadyDecided] are the conflicts: a stale base and a tombstoned
 * sense each leave the proposal pending and the projection untouched, and a
 * repeated decision leaves the recorded verdict and its single audit entry
 * untouched. [UnknownProposal] is the id no row carries.
 */
sealed interface ModerationResult {
    /** The proposal was approved and its label published: the route's 200. */
    data class Approved(val proposal: Proposal, val publishedRevision: Long) : ModerationResult

    /** The proposal was rejected, publishing nothing: the route's 200. */
    data class Rejected(val proposal: Proposal) : ModerationResult

    /** The sense is not at the proposal's base revision: the route's 409. */
    data class StaleBase(val currentRevision: Long) : ModerationResult

    /**
     * The proposed sense is tombstoned (GH-165): the approval would publish
     * to hidden content, so the route's 409 leaves the proposal pending. A
     * rejection is not affected and still succeeds.
     */
    data object SenseRemoved : ModerationResult

    /** The proposal already carries this or another verdict: the route's 409. */
    data class AlreadyDecided(val status: String) : ModerationResult

    /** No proposal is filed under the id: the route's 404. */
    data class UnknownProposal(val proposalId: Long) : ModerationResult
}

/**
 * The persistence seam [ProposalModerationService] works through,
 * implemented by `JooqAuditStore`, which writes the audit entry on the
 * same transaction DSL as the decision. One decision is one transaction:
 * the proposal row lock, the state check, the sense's revision check and
 * update, the status transition, and the audit insert — so the
 * audit-failure case rolls all of them back together.
 */
interface ProposalModerationStore {
    /**
     * The still-pending proposals, oldest first under the store's
     * increasing identity — the queue the owner's answer orders.
     */
    fun pendingQueue(): List<Proposal>

    /**
     * Decides [decision]: `null` never arises — an id no proposal carries
     * is [DecideProposalOutcome.ProposalMissing], a row that is not pending
     * is [DecideProposalOutcome.AlreadyDecided], an approval whose sense
     * already carries a tombstone is [DecideProposalOutcome.SenseRemoved],
     * and an approval whose base revision is not the sense's current
     * revision is [DecideProposalOutcome.StaleBase], both with nothing
     * written; otherwise the writes land and
     * [DecideProposalOutcome.Applied] answers.
     */
    fun decide(decision: ModerationDecision): DecideProposalOutcome
}

/**
 * The moderation policy: the approved queue order, the decision
 * transitions and their conflicts, and the audit record every decision
 * leaves. The administrator gate is #163's boundary — a route that reaches
 * this service already holds an accepted [AdminPrincipal] — so this service
 * checks no grant of its own.
 */
@Service
class ProposalModerationService(
    private val moderation: ProposalModerationStore,
    private val clock: Clock,
) {

    /**
     * The still-pending proposals, oldest first — the queue the moderator
     * works. [actor] is the accepted administrator the boundary issued; the
     * queue holds every pending proposal, whoever proposed it.
     */
    fun pendingQueue(actor: AdminPrincipal): List<Proposal> = moderation.pendingQueue()

    /**
     * Decides the proposal [proposalId] per [decision]: the store checks
     * the proposal's state and the published base revision inside one
     * transaction, applies an approved change to the published projection,
     * transitions the proposal's status, and records the actor, action,
     * target, reason and timestamp from the approved field set — all or
     * nothing. [actor] is audited as the action's actor.
     *
     * [proposalId] is the proposal's database-generated numeric id — the
     * identity V11's `community_proposals` carries, which is what makes the
     * queue an id-ordered read; the ticket's proposed signature sketched it
     * as a `UUID`, but no uuid column keys a stored proposal.
     */
    fun decideProposal(
        actor: AdminPrincipal,
        proposalId: Long,
        decision: ProposalDecision,
    ): ModerationResult {
        val outcome = moderation.decide(
            ModerationDecision(
                proposalId = proposalId,
                action = decision.action,
                reason = decision.reason,
                actorPrincipalId = actor.principal.principalId,
                decidedAt = now(),
            ),
        )
        return when (outcome) {
            is DecideProposalOutcome.Applied -> when (decision.action) {
                ModerationAction.APPROVE ->
                    ModerationResult.Approved(outcome.proposal, outcome.publishedRevision)
                ModerationAction.REJECT ->
                    ModerationResult.Rejected(outcome.proposal)
            }
            is DecideProposalOutcome.StaleBase -> ModerationResult.StaleBase(outcome.currentRevision)
            DecideProposalOutcome.SenseRemoved -> ModerationResult.SenseRemoved
            is DecideProposalOutcome.AlreadyDecided -> ModerationResult.AlreadyDecided(outcome.status)
            DecideProposalOutcome.ProposalMissing -> ModerationResult.UnknownProposal(proposalId)
        }
    }

    /** The stored instant: the clock's, truncated to the microseconds timestamptz keeps. */
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}
