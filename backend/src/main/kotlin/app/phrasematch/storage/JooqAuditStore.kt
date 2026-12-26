package app.phrasematch.storage

import app.phrasematch.audit.AuditEntry
import app.phrasematch.audit.AuditStore
import app.phrasematch.community.Proposal
import app.phrasematch.moderation.DecideProposalOutcome
import app.phrasematch.moderation.ModerationAction
import app.phrasematch.moderation.ModerationDecision
import app.phrasematch.moderation.ProposalModerationStore
import app.phrasematch.storage.jooq.tables.CommunityProposals
import app.phrasematch.storage.jooq.tables.ModerationAudit
import app.phrasematch.storage.jooq.tables.Senses
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import javax.sql.DataSource
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * #164: the audit table and the proposal decision transaction on jOOQ
 * against PostgreSQL, using the same generated models (#147) and the same
 * `DSL.using(dataSource)` pattern as [JooqProposalStore] and
 * [JooqCommunityStore], and translating jOOQ's own `DataAccessException`
 * into Spring's hierarchy at this boundary exactly as both of them do.
 *
 * This is both seams' implementation: [AuditStore], the audit-write seam,
 * and [ProposalModerationStore], the decision seam. [append] is a
 * standalone write on this store's own DSL handle. [decide] writes the
 * same audit row through [insertAudit] on the transaction DSL. The
 * decision is the ticket's one-transaction rule made literal: the
 * proposal row lock, the state check, the sense's published base revision
 * check and update, the status transition, and the audit insert are a
 * single jOOQ-managed transaction, so a failed audit insert rolls the
 * publication and the proposal status back with it and a committed
 * decision always has its audit row.
 *
 * The queue is the still-pending rows oldest first under the table's
 * increasing identity — the order the owner's answer fixes. The verdicts
 * (the conflict answers and the route's envelopes) stay the moderation
 * service's; this class answers stored facts and performs the writes.
 *
 * Instants arrive already truncated to the microseconds `timestamptz` keeps
 * (the moderation service truncates them, as `ProposalService` does) and are
 * written as UTC offsets.
 */
@Repository
class JooqAuditStore(dataSource: DataSource) : AuditStore, ProposalModerationStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val audits = ModerationAudit.MODERATION_AUDIT

    private val proposals = CommunityProposals.COMMUNITY_PROPOSALS

    private val senses = Senses.SENSES

    override fun append(entry: AuditEntry): Unit =
        translatingFailures("the audit entry was not stored") {
            // Standalone write: this handle is not decide()'s transaction
            // DSL, so a caller that needs the audit row to join a decision
            // must go through decide(), which inserts on that transaction.
            insertAudit(dsl, entry)
        }

    override fun pendingQueue(): List<Proposal> =
        translatingFailures("the proposal queue could not be read") {
            // The owner's queue order: the still-pending rows, oldest first
            // under the identity the store assigned — the same increasing id
            // that makes the proposer's own list a newest-first read.
            dsl.selectFrom(proposals)
                .where(proposals.STATUS.eq(Proposal.STATUS_PENDING))
                .orderBy(proposals.ID.asc())
                .fetch { record -> readProposal(record) }
        }

    override fun decide(decision: ModerationDecision): DecideProposalOutcome =
        translatingFailures("the proposal decision was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The state check: the proposal row is locked for the whole
                // transaction, so two overlapping decisions serialize — the
                // second waits, then sees the first's verdict and answers the
                // repeat-decision conflict instead of deciding again.
                val proposalRow = tx
                    .selectFrom(proposals)
                    .where(proposals.ID.eq(decision.proposalId))
                    .forUpdate()
                    .fetchOne()
                    ?: return@transactionResult DecideProposalOutcome.ProposalMissing
                val proposal = readProposal(proposalRow)
                if (proposal.status != Proposal.STATUS_PENDING) {
                    return@transactionResult DecideProposalOutcome.AlreadyDecided(proposal.status)
                }

                // The published base revision check, and the approved change.
                // A rejection publishes nothing, so it checks no revision and
                // moves no projection: a stale proposal may still be declined.
                var publishedRevision = proposal.baseRevision
                if (decision.action == ModerationAction.APPROVE) {
                    val senseRow = tx
                        .select(senses.REVISION, senses.REMOVED_AT)
                        .from(senses)
                        .where(senses.ID.eq(proposal.senseId))
                        .forUpdate()
                        .fetchOne()
                        // The sense's row cannot be missing: V11 files the
                        // proposal under it with an on-delete cascade, so the
                        // row lock above proved the sense exists.
                        ?: error("no sense row for proposal ${decision.proposalId} after the row lock")
                    if (senseRow.get(senses.REMOVED_AT) != null) {
                        // GH-165: the sense is tombstoned, so an approval
                        // would publish to a row every read path hides. The
                        // conflict answers before any write — the proposal
                        // remains pending and the projection is untouched.
                        // A rejection publishes nothing and stays available.
                        return@transactionResult DecideProposalOutcome.SenseRemoved
                    }
                    val currentRevision = senseRow.get(senses.REVISION)
                    if (currentRevision != proposal.baseRevision) {
                        // The stale base: a conflict that stays unpublished —
                        // the proposal remains pending and the projection is
                        // untouched.
                        return@transactionResult DecideProposalOutcome.StaleBase(currentRevision)
                    }

                    // The approved change lands on the published projection:
                    // the sense's stored gloss is its published label (#161's
                    // reading), and the revision advances — #161's apply is
                    // what moves it, per V11's own comment.
                    tx.update(senses)
                        .set(senses.GLOSS, proposal.label)
                        .set(senses.REVISION, currentRevision + 1)
                        .where(senses.ID.eq(proposal.senseId))
                        .execute()
                    publishedRevision = currentRevision + 1
                }

                // The status transition, into the review vocabulary V14's
                // CHECK admits.
                tx.update(proposals)
                    .set(proposals.STATUS, decision.action.statusValue)
                    .where(proposals.ID.eq(decision.proposalId))
                    .execute()

                // The audit insert, inside this same transaction: the failed
                // insert rolls the publication and the status change back
                // with it, which is the ticket's rollback case.
                val auditAction = when (decision.action) {
                    ModerationAction.APPROVE -> AuditEntry.ACTION_APPROVE
                    ModerationAction.REJECT -> AuditEntry.ACTION_REJECT
                }
                insertAudit(
                    tx,
                    AuditEntry(
                        actorPrincipalId = decision.actorPrincipalId,
                        action = auditAction,
                        targetKind = AuditEntry.TARGET_KIND_PROPOSAL,
                        targetId = proposal.id,
                        reason = decision.reason,
                        createdAt = decision.decidedAt,
                    ),
                )

                DecideProposalOutcome.Applied(proposal.copy(status = decision.action.statusValue), publishedRevision)
            }
        }

    /**
     * One audit row on [context]. [append] passes the store's standalone
     * handle; [decide] passes the transaction DSL so the insert joins the
     * decision.
     */
    private fun insertAudit(context: DSLContext, entry: AuditEntry) {
        context.insertInto(audits)
            .set(audits.ACTOR_PRINCIPAL_ID, entry.actorPrincipalId)
            .set(audits.ACTION, entry.action)
            .set(audits.TARGET_KIND, entry.targetKind)
            // GH-165: exactly one of the two target names is set — the
            // bigint identity a comment or report carries, or the dashed
            // UUID a sense carries — and V15's shape CHECK pins it.
            .set(audits.TARGET_ID, entry.targetId)
            .set(audits.TARGET_UUID, entry.targetUuid)
            .set(audits.REASON, entry.reason)
            .set(audits.CREATED_AT, entry.createdAt.atOffset(ZoneOffset.UTC))
            .execute()
    }

    /** One stored row as the [Proposal] value, the stored instant as it is. */
    private fun readProposal(row: Record): Proposal =
        Proposal(
            id = row.get(proposals.ID),
            senseId = row.get(proposals.SENSE_ID),
            baseRevision = row.get(proposals.BASE_REVISION),
            label = row.get(proposals.LABEL),
            note = row.get(proposals.NOTE),
            status = row.get(proposals.STATUS),
            createdAt = row.get(proposals.CREATED_AT, Instant::class.java),
        )

    /**
     * jOOQ reports a failed statement as its own `DataAccessException`,
     * outside Spring's DAO hierarchy, so the route's storage verdict —
     * 503 `storage_failure` — would never see it. The failure is translated
     * at this boundary, the same translation [JooqProposalStore] and
     * [JooqCommunityStore] make.
     */
    private fun <T> translatingFailures(task: String, statements: () -> T): T =
        try {
            statements()
        } catch (failure: JooqDataAccessException) {
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException(task, "", sql)
        }
}
