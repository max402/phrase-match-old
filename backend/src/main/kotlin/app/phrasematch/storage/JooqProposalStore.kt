package app.phrasematch.storage

import app.phrasematch.community.Proposal
import app.phrasematch.community.ProposalDraft
import app.phrasematch.community.ProposalStore
import app.phrasematch.community.SubmitProposalResult
import app.phrasematch.storage.jooq.tables.CommunityProposals
import app.phrasematch.storage.jooq.tables.Senses
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * #161: the proposal table on jOOQ against PostgreSQL, using the same
 * generated models (#147) and the same `DSL.using(dataSource)` pattern as
 * [JooqCommunityStore] and [JooqKnowledgeStore], and translating jOOQ's own
 * `DataAccessException` into Spring's hierarchy at this boundary exactly as
 * both of them do — the route's 503 `storage_failure` verdict is decided on
 * Spring's hierarchy, so a jOOQ failure that never crosses it would leak.
 *
 * This is the [ProposalStore] implementation: stored facts and values only.
 * One submit is one jOOQ-managed transaction that locks the sense's row —
 * its absence answers `null`, the 404 verdict — compares its revision with
 * the draft's base, checks for the still-pending duplicate, and inserts, in
 * the ticket's order; the lock serializes overlapping identical submits so
 * the second waits and sees the first pending row. The verdicts (404, 409,
 * 200, 201) stay the proposal service's. The list is the caller's own rows,
 * newest first under the table's increasing identity, the way the comment
 * thread pages.
 *
 * Instants arrive already truncated to the microseconds `timestamptz` keeps
 * ([ProposalService] truncates them, as `CommunityService` does) and are
 * written as UTC offsets; the proposal's id is the table's generated
 * identity, read back from the insert that assigned it.
 */
@Repository
class JooqProposalStore(dataSource: DataSource) : ProposalStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val proposals = CommunityProposals.COMMUNITY_PROPOSALS

    private val senses = Senses.SENSES

    override fun submit(draft: ProposalDraft): SubmitProposalResult? =
        translatingFailures("the proposal was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The sense's row is the ticket's 404 and 409 fact source:
                // an id no row carries stores nothing, and the row's revision
                // is the base the draft is compared against. A removed sense
                // (#165's tombstone) is no longer proposeable: its published
                // content leaves the public read path with it, so the queue
                // takes no changes to hidden content — the store's null is
                // the route's 404, the same one an unknown sense answers. The
                // lock holds that row through the duplicate check and the
                // insert, so two overlapping identical submits cannot both
                // miss the pending row: the second waits, then answers the
                // first.
                val senseRow = tx
                    .select(senses.REVISION)
                    .from(senses)
                    .where(senses.ID.eq(draft.senseId).and(senses.REMOVED_AT.isNull))
                    .forUpdate()
                    .fetchOne()
                    ?: return@transactionResult null
                val currentRevision = senseRow.get(senses.REVISION)
                if (currentRevision != draft.baseRevision) {
                    return@transactionResult SubmitProposalResult.StaleBase(currentRevision)
                }

                // The duplicate rule: the same proposer, sense, base revision,
                // label and note while the earlier row is still pending. A
                // null note matches only a null note — `= NULL` would match
                // nothing. The base revision is part of the rule: an approval
                // advances the sense's revision, so the same text against a
                // new revision is a new proposal, not the stale pending row.
                val noteCondition = if (draft.note == null) {
                    proposals.NOTE.isNull
                } else {
                    proposals.NOTE.eq(draft.note)
                }
                val duplicate = tx
                    .selectFrom(proposals)
                    .where(
                        proposals.PROPOSER_PRINCIPAL_ID.eq(draft.proposerPrincipalId)
                            .and(proposals.SENSE_ID.eq(draft.senseId))
                            .and(proposals.BASE_REVISION.eq(draft.baseRevision))
                            .and(proposals.LABEL.eq(draft.label))
                            .and(proposals.STATUS.eq(Proposal.STATUS_PENDING))
                            .and(noteCondition),
                    )
                    .orderBy(proposals.ID.desc())
                    .limit(1)
                    .fetchOne()
                if (duplicate != null) {
                    return@transactionResult SubmitProposalResult.Duplicate(readProposal(duplicate))
                }

                // The stored instant is the one written, and the id is the
                // identity the insert assigned: the route serves what the row
                // holds, read back from the insert that filed it.
                val inserted = tx
                    .insertInto(proposals)
                    .set(proposals.SENSE_ID, draft.senseId)
                    .set(proposals.BASE_REVISION, draft.baseRevision)
                    .set(proposals.PROPOSER_PRINCIPAL_ID, draft.proposerPrincipalId)
                    .set(proposals.LABEL, draft.label)
                    .set(proposals.NOTE, draft.note)
                    .set(proposals.STATUS, Proposal.STATUS_PENDING)
                    .set(proposals.CREATED_AT, draft.createdAt.atOffset(ZoneOffset.UTC))
                    .returningResult(
                        proposals.ID,
                        proposals.SENSE_ID,
                        proposals.BASE_REVISION,
                        proposals.LABEL,
                        proposals.NOTE,
                        proposals.STATUS,
                        proposals.CREATED_AT,
                    )
                    .fetchOne()
                    ?: error("the proposal insert returned no row")

                SubmitProposalResult.Created(readProposal(inserted))
            }
        }

    override fun listFor(proposerPrincipalId: UUID): List<Proposal> =
        translatingFailures("the proposals could not be read") {
            // The caller's own rows only, newest first under the identity the
            // store assigns — the same ordering rule the comment thread pages.
            dsl.selectFrom(proposals)
                .where(proposals.PROPOSER_PRINCIPAL_ID.eq(proposerPrincipalId))
                .orderBy(proposals.ID.desc())
                .fetch { record -> readProposal(record) }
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
     * at this boundary, the same translation [JooqCommunityStore] and
     * [JooqKnowledgeStore] make.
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