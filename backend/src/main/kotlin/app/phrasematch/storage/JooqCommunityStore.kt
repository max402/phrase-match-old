package app.phrasematch.storage

import app.phrasematch.audit.AuditEntry
import app.phrasematch.community.Comment
import app.phrasematch.community.CommentPage
import app.phrasematch.community.CommunityStore
import app.phrasematch.community.CounterpartLike
import app.phrasematch.community.LikeState
import app.phrasematch.community.Report
import app.phrasematch.community.ReportReason
import app.phrasematch.community.ReportResult
import app.phrasematch.community.ReportTarget
import app.phrasematch.community.ReportTargetType
import app.phrasematch.community.ReportingStore
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.moderation.CommentModerationCommand
import app.phrasematch.moderation.CommentModerationStore
import app.phrasematch.moderation.ContentActionKind
import app.phrasematch.moderation.ContentDecision
import app.phrasematch.moderation.DecideReportOutcome
import app.phrasematch.moderation.ModerateCommentOutcome
import app.phrasematch.moderation.ModerationTarget
import app.phrasematch.moderation.ModerationTargetType
import app.phrasematch.moderation.ReportDecisionCommand
import app.phrasematch.moderation.ReportDecisionKind
import app.phrasematch.moderation.ReportModerationStore
import app.phrasematch.storage.jooq.tables.DirectedAssertions
import app.phrasematch.storage.jooq.tables.Expressions
import app.phrasematch.storage.jooq.tables.GoogleAccounts
import app.phrasematch.storage.jooq.tables.Reports
import app.phrasematch.storage.jooq.tables.SenseComments
import app.phrasematch.storage.jooq.tables.Senses
import app.phrasematch.storage.jooq.tables.TermsAcceptances
import app.phrasematch.storage.jooq.tables.VariantLikes
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * #160: the community tables on jOOQ against PostgreSQL, using the same
 * generated models (#147) and the same `DSL.using(dataSource)` pattern as
 * [JooqSessionStore] and [JooqKnowledgeStore], and translating jOOQ's own
 * `DataAccessException` into Spring's hierarchy at this boundary exactly as
 * both of them do — the route's 503 `storage_failure` verdict is decided on
 * Spring's hierarchy, so a jOOQ failure that never crosses it would leak.
 *
 * This is the [CommunityStore] implementation: stored facts and values only.
 * The account and terms checks are the read-only `google_accounts` and
 * `terms_acceptances` probes; a like, comment, or thread read whose subject
 * id no row carries answers `null` rather than raising, so the 401, 403, 404
 * verdicts stay the community service's. The like's write and its count, and
 * the comment's existence check and insert, each run in one jOOQ-managed
 * transaction, the way [JooqKnowledgeStore.importSeed] keeps one import whole.
 *
 * Instants arrive already truncated to the microseconds `timestamptz` keeps
 * ([CommunityService] truncates them, as `SessionService` does) and are
 * written as UTC offsets; the comment's cursor id is the table's generated
 * identity, read back from the insert that assigned it.
 *
 * #162 adds the [ReportingStore] seam to this class, implemented in the
 * same style: one report is one jOOQ-managed transaction that checks the
 * target's existence — a `sense_comments` row for a comment, a `senses`
 * row for a sense — answers `null` for an id no row carries (the 404
 * verdict), and inserts under the unique constraint the repeat conflicts
 * on. The insert and its conflict are one statement, so two overlapping
 * identical reports cannot both store a row: the loser skips its insert
 * and reads the winner's stored row back inside the same transaction. The
 * verdicts (404, 200, 201) stay the reporting service's. The stored
 * `target_id` is the canonical spelling of the parsed id — the decimal of
 * a comment cursor, the dashed lowercase UUID of a sense — so every
 * spelling of one target ("07" and "7", an uppercase and a lowercase
 * UUID) conflicts on the same row rather than storing its own.
 *
 * #165 adds the [ReportModerationStore] and [CommentModerationStore] seams
 * to this class, implemented in the same style: the queue is the
 * still-pending reports oldest first; one report decision is one jOOQ-managed
 * transaction — the report row lock, the state check, the check that an
 * actioned decision's content is the content the report was filed against,
 * the content action on the comment or sense table, the status transition
 * into V15's review vocabulary, and the audit insert on the same transaction
 * DSL — so a failed audit insert rolls the content change and the status
 * back with it; and one standalone comment moderation is the same shape
 * without the report. A removal is a tombstone: the row survives with a
 * stored `removed_at` (V15), a repeat removal — through a second report of
 * one comment included — appends no duplicate content-removal event, though
 * a report decision that lands with an already-tombstoned removal still
 * records its own `actioned` audit entry naming the report, so the second
 * decision keeps its moderator, reason and instant; and the thread
 * read below hides tombstoned comments — the public read path's half of the
 * owner's approved visibility.
 */
@Repository
class JooqCommunityStore(dataSource: DataSource) :
    CommunityStore,
    ReportingStore,
    ReportModerationStore,
    CommentModerationStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val accounts = GoogleAccounts.GOOGLE_ACCOUNTS

    private val acceptances = TermsAcceptances.TERMS_ACCEPTANCES

    private val likes = VariantLikes.VARIANT_LIKES

    private val assertions = DirectedAssertions.DIRECTED_ASSERTIONS

    private val senses = Senses.SENSES

    private val expressions = Expressions.EXPRESSIONS

    private val comments = SenseComments.SENSE_COMMENTS

    private val reports = Reports.REPORTS

    override fun isAccount(principalId: UUID): Boolean =
        translatingFailures("the account check failed") {
            dsl.fetchCount(accounts.where(accounts.PRINCIPAL_ID.eq(principalId))) > 0
        }

    override fun hasAcceptedTerms(principalId: UUID, termsId: String): Boolean =
        translatingFailures("the terms check failed") {
            dsl.fetchCount(
                acceptances.where(acceptances.PRINCIPAL_ID.eq(principalId).and(acceptances.TERMS_ID.eq(termsId))),
            ) > 0
        }

    override fun acceptTerms(principalId: UUID, termsId: String, acceptedAt: Instant) {
        translatingFailures("the terms acceptance was not stored") {
            dsl.insertInto(acceptances)
                .set(acceptances.PRINCIPAL_ID, principalId)
                .set(acceptances.TERMS_ID, termsId)
                .set(acceptances.ACCEPTED_AT, acceptedAt.atOffset(ZoneOffset.UTC))
                // The primary key is the repeat: an acceptance the principal
                // already holds conflicts here and is skipped, not doubled.
                .onConflictDoNothing()
                .execute()
        }
    }

    override fun setLike(principalId: UUID, variantId: UUID, liked: Boolean, now: Instant): LikeState? =
        translatingFailures("the like was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The like hangs on #151's directed edge: a `directed_assertions`
                // row of kind `variant`. An id no such row carries stores nothing.
                val variantStored = tx.fetchCount(
                    assertions.where(assertions.ID.eq(variantId).and(assertions.KIND.eq("variant")))
                ) > 0
                if (!variantStored) return@transactionResult null

                if (liked) {
                    tx.insertInto(likes)
                        .set(likes.PRINCIPAL_ID, principalId)
                        .set(likes.VARIANT_ID, variantId)
                        .set(likes.CREATED_AT, now.atOffset(ZoneOffset.UTC))
                        // At most one like per account and directed variant:
                        // a repeated like conflicts on the primary key and is
                        // skipped, not doubled.
                        .onConflictDoNothing()
                        .execute()
                } else {
                    tx.deleteFrom(likes)
                        .where(likes.PRINCIPAL_ID.eq(principalId).and(likes.VARIANT_ID.eq(variantId)))
                        .execute()
                }

                // The count is the variant's whole like set — every account's
                // rows on this edge, which is why liking A->B leaves B->A's
                // count at zero: the reverse direction is its own edge row.
                val count = tx.fetchCount(likes.where(likes.VARIANT_ID.eq(variantId))).toLong()
                LikeState(liked = liked, count = count)
            }
        }

    override fun addComment(principalId: UUID, senseId: UUID, body: String, now: Instant): Comment? =
        translatingFailures("the comment was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // A removed sense is no longer commentable: its whole thread
                // leaves the public read path with the sense, so a comment
                // filed here would be stored and never visible — the store's
                // null is the route's 404, the same one an unknown sense
                // answers.
                val senseStored = tx.fetchCount(
                    senses.where(senses.ID.eq(senseId).and(senses.REMOVED_AT.isNull)),
                ) > 0
                if (!senseStored) return@transactionResult null

                // The cursor id is the table's generated identity, read back
                // from the insert that assigned it, and the stored instant is
                // the one written — the thread serves what the row holds.
                val row = tx.insertInto(comments)
                    .set(comments.SENSE_ID, senseId)
                    .set(comments.AUTHOR_PRINCIPAL_ID, principalId)
                    .set(comments.BODY, body)
                    .set(comments.CREATED_AT, now.atOffset(ZoneOffset.UTC))
                    .returningResult(comments.ID, comments.CREATED_AT)
                    .fetchOne()
                    ?: error("the comment insert returned no row")

                Comment(
                    id = row.get(comments.ID),
                    senseId = senseId,
                    authorPrincipalId = principalId,
                    body = body,
                    createdAt = row.get(comments.CREATED_AT, Instant::class.java),
                )
            }
        }

    override fun readThread(senseId: UUID, before: Long?): CommentPage? =
        translatingFailures("the comment thread could not be read") {
            // GH-165: a removed sense is hidden like any removed content —
            // its whole thread leaves the public read path with it.
            val senseStored = dsl.fetchCount(
                senses.where(senses.ID.eq(senseId).and(senses.REMOVED_AT.isNull)),
            ) > 0
            if (!senseStored) return@translatingFailures null

            // Newest first under the exclusive cursor; one row past the page
            // size tells whether a next page exists, so nextBefore is null
            // exactly at the end of the thread. GH-165: tombstoned comments
            // are hidden — the public read path omits removed content, and
            // the audit entry is what records the removal.
            val cursor = if (before == null) DSL.trueCondition() else comments.ID.lt(before)
            val rows = dsl.select(
                comments.ID,
                comments.SENSE_ID,
                comments.AUTHOR_PRINCIPAL_ID,
                comments.BODY,
                comments.CREATED_AT,
            )
                .from(comments)
                .where(comments.SENSE_ID.eq(senseId).and(comments.REMOVED_AT.isNull).and(cursor))
                .orderBy(comments.ID.desc())
                .limit(CommentPage.PAGE_SIZE + 1)
                .fetch { record ->
                    Comment(
                        id = record.get(comments.ID),
                        senseId = record.get(comments.SENSE_ID),
                        authorPrincipalId = record.get(comments.AUTHOR_PRINCIPAL_ID),
                        body = record.get(comments.BODY),
                        createdAt = record.get(comments.CREATED_AT, Instant::class.java),
                    )
                }

            val items = rows.take(CommentPage.PAGE_SIZE)
            CommentPage(
                items = items,
                nextBefore = if (rows.size > CommentPage.PAGE_SIZE) items.last().id else null,
            )
        }

    /**
     * #380: the account's existing counterpart likes on one sense, in one
     * SQL statement — the source sense's visibility, the eligible variants,
     * the caller's membership and the total count share one snapshot under
     * the default isolation level, which is what makes the read consistent
     * for every toggle the app offers.
     *
     * The eligibility predicates are the ones [JooqKnowledgeStore.find]
     * stores by: a `variant`-kind, `accepted` outgoing assertion whose
     * target sense is not removed and whose target expression speaks one of
     * the two approved languages. The source sense is left-joined so its
     * row — and its `removed_at` — answers even when no variant is
     * eligible: an absent sense returns no row (`null`), a removed sense
     * returns its tombstone (`null`), and a visible sense with no eligible
     * variants returns one row with no variant (an empty list).
     */
    override fun readCounterpartLikes(principalId: UUID, senseId: UUID): List<CounterpartLike>? =
        translatingFailures("the counterpart like read failed") {
            // The target's eligibility, spelled exactly as the projection's
            // find() spells it: an accepted variant edge may only point at a
            // non-removed sense whose expression speaks an approved language.
            val targetEligible = DSL.exists(
                DSL.select(DSL.inline(1))
                    .from(senses)
                    .join(expressions).on(expressions.ID.eq(senses.EXPRESSION_ID))
                    .where(
                        senses.ID.eq(assertions.TARGET_SENSE_ID)
                            .and(senses.REMOVED_AT.isNull)
                            .and(expressions.LANGUAGE.`in`(APPROVED_TARGET_LANGUAGES)),
                    ),
            )

            // The caller's membership and the variant's whole like set, each
            // a correlated subquery on the variant's own row, so every
            // eligible variant answers its own liked value and count. The
            // membership subquery reads at most one row — the like primary
            // key is (principal_id, variant_id) — and answers false when it
            // finds none, so every entry carries an explicit liked value.
            val likedField = DSL.coalesce(
                DSL.field(
                    DSL.select(DSL.inline(true))
                        .from(likes)
                        .where(likes.VARIANT_ID.eq(assertions.ID).and(likes.PRINCIPAL_ID.eq(principalId)))
                        .limit(1),
                ),
                DSL.inline(false),
            )
            val countField = DSL.field(
                DSL.select(DSL.count(likes.VARIANT_ID))
                    .from(likes)
                    .where(likes.VARIANT_ID.eq(assertions.ID)),
            )

            val rows = dsl
                .select(senses.REMOVED_AT, assertions.ID, likedField, countField)
                .from(senses)
                .leftJoin(assertions)
                .on(
                    assertions.SOURCE_SENSE_ID.eq(senses.ID)
                        .and(assertions.KIND.eq("variant"))
                        .and(assertions.REVIEW_STATUS.eq("accepted"))
                        .and(targetEligible),
                )
                .where(senses.ID.eq(senseId))
                .orderBy(assertions.ID.asc())
                .fetch()

            val source = rows.firstOrNull() ?: return@translatingFailures null
            if (source.get(senses.REMOVED_AT) != null) return@translatingFailures null
            if (source.get(assertions.ID) == null) return@translatingFailures emptyList()

            rows.map { record ->
                CounterpartLike(
                    variantId = record.get(assertions.ID),
                    liked = record.get(likedField),
                    // jOOQ counts in Int; the wire count is a signed 64-bit integer.
                    count = record.get(countField).toLong(),
                )
            }
        }

    override fun submit(
        reporterPrincipalId: UUID,
        target: ReportTarget,
        reason: ReportReason,
        createdAt: Instant,
    ): ReportResult? =
        translatingFailures("the report was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The target's row is the ticket's 404 fact source: an id
                // no stored comment or sense carries stores nothing. The two
                // target tables do not share an id shape — a comment is
                // named by its decimal cursor, a sense by its dashed UUID —
                // so each kind reads the text against its own table, and
                // text that kind cannot spell matches nothing.
                //
                // The unique constraint compares `target_id` as text, so
                // the row stores one canonical spelling of the id — the
                // parsed value, never the request text: an uppercase and a
                // lowercase UUID name one sense, and "7", "07" and "+7" one
                // comment — and every spelling of one target then conflicts
                // on the same row instead of storing its own.
                val canonicalTargetId = when (target.type) {
                    ReportTargetType.COMMENT -> target.id.toLongOrNull()?.toString()
                    ReportTargetType.SENSE -> runCatching { UUID.fromString(target.id) }.getOrNull()?.toString()
                }
                if (canonicalTargetId == null) return@transactionResult null

                val targetStored = when (target.type) {
                    ReportTargetType.COMMENT -> tx.fetchCount(comments.where(comments.ID.eq(canonicalTargetId.toLong()))) > 0
                    ReportTargetType.SENSE -> tx.fetchCount(senses.where(senses.ID.eq(UUID.fromString(canonicalTargetId)))) > 0
                }
                if (!targetStored) return@transactionResult null

                // A repeat report is the unique constraint's conflict: the
                // insert skips it rather than storing a second row, and the
                // stored row — this account's earlier report of the same
                // target, whatever its reason — is read back inside the same
                // transaction, so two overlapping identical reports answer
                // the same stored row and store one row between them.
                val inserted = tx
                    .insertInto(reports)
                    .set(reports.REPORTER_PRINCIPAL_ID, reporterPrincipalId)
                    .set(reports.TARGET_TYPE, target.type.wireValue)
                    .set(reports.TARGET_ID, canonicalTargetId)
                    .set(reports.REASON, reason.wireValue)
                    .set(reports.STATUS, Report.STATUS_PENDING)
                    .set(reports.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
                    .onConflictDoNothing()
                    .execute() > 0

                val row = tx
                    .selectFrom(reports)
                    .where(
                        reports.REPORTER_PRINCIPAL_ID.eq(reporterPrincipalId)
                            .and(reports.TARGET_TYPE.eq(target.type.wireValue))
                            .and(reports.TARGET_ID.eq(canonicalTargetId)),
                    )
                    .fetchOne()
                    ?: error("the report select returned no row after the insert")

                if (inserted) ReportResult.Created(readReport(row)) else ReportResult.Existing(readReport(row))
            }
        }

    // ── #165: report decisions and comment moderation ────────────────────────

    override fun pendingReports(): List<Report> =
        translatingFailures("the report queue could not be read") {
            // The owner's queue rule, #164's for proposals applied to
            // reports: the still-pending rows, oldest first under the
            // identity the store assigned.
            dsl.selectFrom(reports)
                .where(reports.STATUS.eq(Report.STATUS_PENDING))
                .orderBy(reports.ID.asc())
                .fetch { record -> readReport(record) }
        }

    override fun decide(command: ReportDecisionCommand): DecideReportOutcome =
        translatingFailures("the report decision was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The state check: the report row is locked for the whole
                // transaction, so two overlapping decisions serialize — the
                // second waits, then sees the first's verdict and answers
                // the repeat-decision conflict instead of deciding again.
                val reportRow = tx
                    .selectFrom(reports)
                    .where(reports.ID.eq(command.reportId))
                    .forUpdate()
                    .fetchOne()
                    ?: return@transactionResult DecideReportOutcome.ReportMissing
                val report = readReport(reportRow)
                if (report.status != Report.STATUS_PENDING) {
                    return@transactionResult DecideReportOutcome.AlreadyDecided(report.status)
                }

                val audit: AuditEntry = if (command.kind == ReportDecisionKind.ACTIONED) {
                    val content = command.content
                        ?: error("an actioned decision carries no content decision")

                    // The decision acts on the content the report was filed
                    // against: a decision whose content names another row —
                    // the reported content's own report is still pending —
                    // is refused here, before any write, and the route
                    // answers its 404. The reported content stays public
                    // until its own report is decided.
                    if (!isReportedTarget(content.target, report.target)) {
                        return@transactionResult DecideReportOutcome.UnknownContentTarget(content.target)
                    }

                    // The decision's audit entry names the content action it
                    // applied — the ticket's "one audit event records the
                    // removal". A removal that found the row already
                    // tombstoned — a second report of one comment —
                    // appends no second content-removal event, but the
                    // decision is not unrecorded: its own `actioned` entry
                    // names the report, so the second moderator, the reason
                    // and the decision time are kept.
                    when (val applied = applyContentDecision(tx, content, command)) {
                        is AppliedContentDecision.Applied -> applied.audit
                        AppliedContentDecision.AlreadyRemoved -> AuditEntry(
                            actorPrincipalId = command.actorPrincipalId,
                            action = AuditEntry.ACTION_ACTIONED,
                            targetKind = AuditEntry.TARGET_KIND_REPORT,
                            targetId = report.id,
                            reason = command.reason,
                            createdAt = command.decidedAt,
                        )
                        AppliedContentDecision.UnknownTarget ->
                            return@transactionResult DecideReportOutcome.UnknownContentTarget(content.target)
                    }
                } else {
                    // A dismissal's audit entry names the report.
                    AuditEntry(
                        actorPrincipalId = command.actorPrincipalId,
                        action = AuditEntry.ACTION_DISMISS,
                        targetKind = AuditEntry.TARGET_KIND_REPORT,
                        targetId = report.id,
                        reason = command.reason,
                        createdAt = command.decidedAt,
                    )
                }

                // The status transition, into the review vocabulary V15's
                // CHECK admits, and the audit insert inside this same
                // transaction: the failed insert rolls the content change
                // and the status back with it.
                tx.update(reports)
                    .set(reports.STATUS, command.kind.statusValue)
                    .where(reports.ID.eq(command.reportId))
                    .execute()
                insertAuditEntry(tx, audit)

                DecideReportOutcome.Decided(report.copy(status = command.kind.statusValue))
            }
        }

    /**
     * Whether the actioned decision's [content] target is the row [reported]
     * was filed against: the same target kind, and the same stored row under
     * either spelling of its id — the report's stored `target_id` is the
     * canonical spelling #162 filed, and the decision's content id arrives
     * as request text the way a report target does.
     */
    private fun isReportedTarget(content: ModerationTarget, reported: ReportTarget): Boolean =
        content.type.wireValue == reported.type.wireValue &&
            when (content.type) {
                ModerationTargetType.COMMENT -> content.id.toLongOrNull()?.toString() == reported.id
                ModerationTargetType.SENSE ->
                    runCatching { UUID.fromString(content.id) }.getOrNull()?.toString() == reported.id
            }

    /**
     * What applying one actioned decision's content decision wrote:
     * [Applied] carries the audit entry that names the change;
     * [AlreadyRemoved] is a removal that found the row already tombstoned —
     * the row keeps its first tombstone instant and no duplicate
     * content-removal event joins, and the caller records the decision
     * itself with an `actioned` audit entry naming the report;
     * [UnknownTarget] is a target no stored comment or sense carries,
     * the id the route's 404 is made from.
     */
    private sealed interface AppliedContentDecision {
        /** The content row changed and [audit] names the change. */
        data class Applied(val audit: AuditEntry) : AppliedContentDecision

        /** The row already carried the tombstone: no content write, no content-removal event. */
        data object AlreadyRemoved : AppliedContentDecision

        /** No stored comment or sense is filed under the target: nothing written. */
        data object UnknownTarget : AppliedContentDecision
    }

    /**
     * Applies one actioned decision's [content] inside the decision's
     * transaction. An edit replaces the published text (a sense edit
     * advances its revision by one, the way #164's approval does) and its
     * audit entry names the change; a removal writes the V15 tombstone only
     * while the row is live — a row that already carries one keeps its first
     * tombstone instant and answers [AppliedContentDecision.AlreadyRemoved]
     * with no duplicate content-removal event — and a target no stored
     * comment or sense carries answers
     * [AppliedContentDecision.UnknownTarget]. An [AppliedContentDecision.AlreadyRemoved]
     * answer suppresses only the content-removal event: the decision itself
     * is still audited, by the caller's `actioned` entry naming the report.
     */
    private fun applyContentDecision(
        tx: DSLContext,
        content: ContentDecision,
        command: ReportDecisionCommand,
    ): AppliedContentDecision = run {
        when (content.target.type) {
            ModerationTargetType.COMMENT -> {
                val commentId = content.target.id.toLongOrNull() ?: return AppliedContentDecision.UnknownTarget
                val stored = tx.fetchCount(comments.where(comments.ID.eq(commentId))) > 0
                if (!stored) return AppliedContentDecision.UnknownTarget
                if (content.action.kind == ContentActionKind.REMOVE &&
                    tx.update(comments)
                        .set(comments.REMOVED_AT, command.decidedAt.atOffset(ZoneOffset.UTC))
                        .where(comments.ID.eq(commentId).and(comments.REMOVED_AT.isNull))
                        .execute() == 0
                ) {
                    // The row already carries the first decision's tombstone:
                    // nothing is written and no duplicate content-removal
                    // event joins; the decision itself is audited by the
                    // caller's actioned entry naming the report.
                    return AppliedContentDecision.AlreadyRemoved
                }
                if (content.action.kind == ContentActionKind.EDIT) {
                    tx.update(comments)
                        .set(comments.BODY, content.action.text)
                        .where(comments.ID.eq(commentId))
                        .execute()
                }
                AppliedContentDecision.Applied(
                    AuditEntry(
                        actorPrincipalId = command.actorPrincipalId,
                        action = content.action.kind.wireValue,
                        targetKind = AuditEntry.TARGET_KIND_COMMENT,
                        targetId = commentId,
                        reason = command.reason,
                        createdAt = command.decidedAt,
                    ),
                )
            }
            ModerationTargetType.SENSE -> {
                val senseId = runCatching { UUID.fromString(content.target.id) }.getOrNull()
                    ?: return AppliedContentDecision.UnknownTarget
                val senseRow = tx
                    .select(senses.REVISION, senses.REMOVED_AT)
                    .from(senses)
                    .where(senses.ID.eq(senseId))
                    .forUpdate()
                    .fetchOne()
                    ?: return AppliedContentDecision.UnknownTarget
                when (content.action.kind) {
                    ContentActionKind.EDIT -> {
                        tx.update(senses)
                            .set(senses.GLOSS, content.action.text)
                            .set(senses.REVISION, senseRow.get(senses.REVISION) + 1)
                            .where(senses.ID.eq(senseId))
                            .execute()
                    }
                    ContentActionKind.REMOVE -> {
                        if (senseRow.get(senses.REMOVED_AT) != null) {
                            // The row already carries the first decision's
                            // tombstone: nothing is written and no duplicate
                            // content-removal event joins; the decision
                            // itself is audited by the caller's actioned
                            // entry naming the report.
                            return AppliedContentDecision.AlreadyRemoved
                        }
                        tx.update(senses)
                            .set(senses.REMOVED_AT, command.decidedAt.atOffset(ZoneOffset.UTC))
                            .where(senses.ID.eq(senseId))
                            .execute()
                    }
                }
                AppliedContentDecision.Applied(
                    AuditEntry(
                        actorPrincipalId = command.actorPrincipalId,
                        action = content.action.kind.wireValue,
                        targetKind = AuditEntry.TARGET_KIND_SENSE,
                        targetUuid = senseId,
                        reason = command.reason,
                        createdAt = command.decidedAt,
                    ),
                )
            }
        }
    }

    override fun moderate(command: CommentModerationCommand): ModerateCommentOutcome =
        translatingFailures("the comment moderation was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The row lock and the tombstone read in one locked select,
                // so two overlapping moderations serialize.
                val row = tx
                    .select(comments.ID, comments.REMOVED_AT)
                    .from(comments)
                    .where(comments.ID.eq(command.commentId))
                    .forUpdate()
                    .fetchOne()
                    ?: return@transactionResult ModerateCommentOutcome.CommentMissing

                when (command.action.kind) {
                    ContentActionKind.EDIT -> {
                        val body = command.action.text ?: error("an edit carries no text")
                        tx.update(comments)
                            .set(comments.BODY, body)
                            .where(comments.ID.eq(command.commentId))
                            .execute()
                        insertAuditEntry(
                            tx,
                            AuditEntry(
                                actorPrincipalId = command.actorPrincipalId,
                                action = AuditEntry.ACTION_EDIT,
                                targetKind = AuditEntry.TARGET_KIND_COMMENT,
                                targetId = command.commentId,
                                reason = null,
                                createdAt = command.actedAt,
                            ),
                        )
                        ModerateCommentOutcome.Edited(body)
                    }
                    ContentActionKind.REMOVE -> {
                        if (row.get(comments.REMOVED_AT) != null) {
                            // The recorded status the repeat answers: the
                            // row already carries a tombstone, so nothing is
                            // written and no duplicate audit entry joins.
                            ModerateCommentOutcome.Removed(alreadyRemoved = true)
                        } else {
                            tx.update(comments)
                                .set(comments.REMOVED_AT, command.actedAt.atOffset(ZoneOffset.UTC))
                                .where(comments.ID.eq(command.commentId))
                                .execute()
                            insertAuditEntry(
                                tx,
                                AuditEntry(
                                    actorPrincipalId = command.actorPrincipalId,
                                    action = AuditEntry.ACTION_REMOVE,
                                    targetKind = AuditEntry.TARGET_KIND_COMMENT,
                                    targetId = command.commentId,
                                    reason = null,
                                    createdAt = command.actedAt,
                                ),
                            )
                            ModerateCommentOutcome.Removed(alreadyRemoved = false)
                        }
                    }
                }
            }
        }

    /** One stored row as the [Report] value, the stored instant as it is. */
    private fun readReport(row: Record): Report =
        Report(
            id = row.get(reports.ID),
            reporterPrincipalId = row.get(reports.REPORTER_PRINCIPAL_ID),
            target = ReportTarget(
                type = ReportTargetType.entries.single { it.wireValue == row.get(reports.TARGET_TYPE) },
                id = row.get(reports.TARGET_ID),
            ),
            reason = ReportReason.entries.single { it.wireValue == row.get(reports.REASON) },
            status = row.get(reports.STATUS),
            createdAt = row.get(reports.CREATED_AT, Instant::class.java),
        )

    /**
     * jOOQ reports a failed statement as its own `DataAccessException`,
     * outside Spring's DAO hierarchy, so the route's storage verdict —
     * 503 `storage_failure` — would never see it. The failure is translated
     * at this boundary, the same translation [JooqSessionStore] and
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

    private companion object {
        /** The MVP's fixed target pair — the two approved languages the
         *  projection's eligibility read spans (#380). */
        val APPROVED_TARGET_LANGUAGES = TargetLanguage.entries.map { it.wireValue }
    }
}
