package app.phrasematch.storage

import app.phrasematch.audit.AuditEntry
import app.phrasematch.knowledge.CounterpartCandidate
import app.phrasematch.knowledge.CounterpartProjection
import app.phrasematch.knowledge.CounterpartRanker
import app.phrasematch.knowledge.KnowledgeSeed
import app.phrasematch.knowledge.StoredLookupPort
import app.phrasematch.knowledge.StoredLookupRequest
import app.phrasematch.knowledge.StoredLookupResult
import app.phrasematch.knowledge.seedAssertionId
import app.phrasematch.knowledge.seedEvidenceId
import app.phrasematch.knowledge.seedExpressionId
import app.phrasematch.knowledge.seedMeaningKnotId
import app.phrasematch.knowledge.seedSenseId
import app.phrasematch.moderation.ContentActionKind
import app.phrasematch.moderation.ModerateSenseOutcome
import app.phrasematch.moderation.SenseModerationCommand
import app.phrasematch.moderation.SenseModerationStore
import app.phrasematch.storage.jooq.tables.AssertionEvidence
import app.phrasematch.storage.jooq.tables.DirectedAssertions
import app.phrasematch.storage.jooq.tables.Evidence
import app.phrasematch.storage.jooq.tables.Expressions
import app.phrasematch.storage.jooq.tables.MeaningKnots
import app.phrasematch.storage.jooq.tables.Senses
import java.sql.SQLException
import java.time.ZoneOffset
import javax.sql.DataSource
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * #150: the directed knowledge tables on jOOQ against PostgreSQL, using the
 * same generated models (#147) and the same `DSL.using(dataSource)` pattern as
 * [JooqSessionStore]. This is the first store of the sense-level knowledge
 * graph (#108's reviewed ontology); the V1 card catalog in `card_documents`
 * is a separate catalog that coexists with it — nothing here reads or writes
 * the V1 tables.
 *
 * [importSeed] is the whole import in one jOOQ-managed transaction: every
 * insert is `ON CONFLICT DO NOTHING` against a name-based uuid derived from
 * the record's own key ([KnowledgeSeed]'s id functions), so importing the
 * same seed twice re-derives the same rows and skips them — repeatability is
 * the conflict skip, not a delete-then-reload — and a failure partway through
 * rolls the entire seed back rather than leaving a partial graph. Validation
 * runs before the transaction opens, so a seed naming an undeclared sense
 * never reaches an insert.
 *
 * Direction is stored, never inferred: one seed assertion produces exactly
 * one `directed_assertions` row from source to target. The reverse direction
 * exists only if a seed says so, which is the modeling invariant the UNIQUE
 * pair constraint on `(source_sense_id, target_sense_id)` makes structural.
 *
 * #165 adds the [SenseModerationStore] seam to this class — the store that
 * owns the sense table writes the sense edits and removals, in the same
 * style: one moderation is one jOOQ-managed transaction of the sense row
 * lock, the edit or tombstone, and the audit insert, so a failed audit
 * insert rolls both back with it. A removal is a tombstone (V15's
 * `removed_at`): the row survives, a repeat removal writes nothing and
 * records no duplicate audit entry, and [find] hides a removed sense like
 * any removed content — its navigation read answers [StoredLookupResult.NotFound]
 * and a removed sense leaves every counterpart projection. The verdicts
 * (the route's envelopes) stay the moderation service's.
 */
@Repository
class JooqKnowledgeStore(dataSource: DataSource) : StoredLookupPort, SenseModerationStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val expressions = Expressions.EXPRESSIONS

    private val meaningKnots = MeaningKnots.MEANING_KNOTS

    private val senses = Senses.SENSES

    private val evidence = Evidence.EVIDENCE

    private val assertions = DirectedAssertions.DIRECTED_ASSERTIONS

    private val assertionEvidence = AssertionEvidence.ASSERTION_EVIDENCE

    /**
     * Imports one approved seed in a single transaction: meaning knots,
     * expressions, senses, evidence, the directed assertions between senses,
     * and the assertion-evidence links, each insert skipping the rows a
     * previous import already filed under the same name-derived ids.
     *
     * @throws IllegalStateException when [KnowledgeSeed.problems] is not
     * empty, or when an already-stored assertion is re-imported under
     * another kind; nothing is written in either case.
     */
    internal fun importSeed(seed: KnowledgeSeed) {
        val problems = seed.problems()
        check(problems.isEmpty()) {
            "the knowledge seed failed validation, importing nothing: ${problems.joinToString("; ")}"
        }

        val expressionByKey = seed.expressions.associateBy { it.key }

        dsl.transactionResult { configuration ->
            val tx = DSL.using(configuration)

            for (knot in seed.meaningKnots) {
                tx.insertInto(meaningKnots)
                    .set(meaningKnots.ID, seedMeaningKnotId(knot.key))
                    .set(meaningKnots.LABEL, knot.label)
                    .set(meaningKnots.KNOT_KEY, knot.key)
                    .onConflictDoNothing()
                    .execute()
            }

            for (expression in seed.expressions) {
                tx.insertInto(this.expressions)
                    .set(this.expressions.ID, seedExpressionId(expression.language, expression.normalizedText))
                    .set(this.expressions.LANGUAGE, expression.language)
                    .set(this.expressions.DISPLAY_TEXT, expression.displayText)
                    .set(this.expressions.NORMALIZED_TEXT, expression.normalizedText)
                    .onConflictDoNothing()
                    .execute()
            }

            for (expression in seed.expressions) {
                for (sense in expression.senses) {
                    tx.insertInto(senses)
                        .set(senses.ID, seedSenseId(expression.language, expression.normalizedText, sense.key))
                        .set(senses.EXPRESSION_ID, seedExpressionId(expression.language, expression.normalizedText))
                        .set(senses.SENSE_KEY, sense.key)
                        .set(senses.GLOSS, sense.gloss)
                        .set(senses.MEANING_KNOT_ID, seedMeaningKnotId(sense.meaningKnot))
                        .onConflictDoNothing()
                        .execute()
                }
            }

            for (assertion in seed.directedAssertions) {
                val sourceExpression = expressionByKey.getValue(assertion.source.expression)
                val targetExpression = expressionByKey.getValue(assertion.target.expression)
                val sourceSenseId = seedSenseId(sourceExpression.language, sourceExpression.normalizedText, assertion.source.sense)
                val targetSenseId = seedSenseId(targetExpression.language, targetExpression.normalizedText, assertion.target.sense)
                val assertionId = seedAssertionId(sourceSenseId, targetSenseId)

                tx.insertInto(assertions)
                    .set(assertions.ID, assertionId)
                    .set(assertions.SOURCE_SENSE_ID, sourceSenseId)
                    .set(assertions.TARGET_SENSE_ID, targetSenseId)
                    .set(assertions.KIND, assertion.kind)
                    .set(assertions.REVIEW_STATUS, assertion.reviewStatus)
                    .set(assertions.RANK, assertion.rank)
                    .onConflictDoNothing()
                    .execute()

                // #352: the assertion id covers only the directed pair, so a
                // re-import under another kind skips on the conflict instead
                // of overwriting — the stored kind is the one meaning the
                // pair keeps, and a contradicting claim must fail the import
                // rather than leave its evidence silently linked to the
                // opposite claim. The stored review_status and rank are not
                // compared: they are review's, not the seed's, to change.
                val storedKind = tx
                    .select(assertions.KIND)
                    .from(assertions)
                    .where(assertions.ID.eq(assertionId))
                    .fetchOne(assertions.KIND)
                check(storedKind == assertion.kind) {
                    "the directed assertion " +
                        "${assertion.source.expression}#${assertion.source.sense} -> " +
                        "${assertion.target.expression}#${assertion.target.sense} " +
                        "is stored as kind \"$storedKind\" but the seed imports it as kind \"${assertion.kind}\""
                }

                for (reference in assertion.evidence) {
                    val evidenceId = seedEvidenceId(reference.source, reference.locator)
                    tx.insertInto(evidence)
                        .set(this.evidence.ID, evidenceId)
                        .set(this.evidence.SOURCE, reference.source)
                        .set(this.evidence.LOCATOR, reference.locator)
                        .onConflictDoNothing()
                        .execute()
                    tx.insertInto(assertionEvidence)
                        .set(assertionEvidence.ASSERTION_ID, assertionId)
                        .set(assertionEvidence.EVIDENCE_ID, evidenceId)
                        .onConflictDoNothing()
                        .execute()
                }
            }
        }
    }

    /**
     * #151's stored lookup port: the exact-sense read behind
     * `GET /api/v2/senses/{senseId}`.
     *
     * The query is the ticket's filter-before-projection rule made literal:
     * one statement walks the source sense's *outgoing* assertions
     * (`source_sense_id = the requested sense`), keeps only the approved
     * ones (#108's vocabularies: `kind = 'variant'`,
     * `review_status = 'accepted'` — unreviewed and rejected claims stay
     * invisible), and joins to the target sense's expression to keep only
     * the rows whose language is the requested target. A candidate in
     * another language never reaches the ranking, so an exact usable hit
     * is one read plus [CounterpartRanker]'s pure ordering — no provider,
     * no embedding, no generation.
     *
     * A sense that exists answers [StoredLookupResult.Found] with its
     * projection even when the filter leaves no counterpart (the walk
     * simply found nothing approved in that language); a sense id no row
     * carries answers [StoredLookupResult.NotFound].
     */
    override fun find(request: StoredLookupRequest): StoredLookupResult =
        translatingFailures("stored sense lookup") {
            // GH-165: a removed sense is hidden like any removed content —
            // its navigation read answers the same NotFound an unknown id
            // answers, and the audit entry is what records the removal.
            // #353: the same locked read also carries the requested sense's
            // own stored facts — its revision and gloss — so the projection
            // answers what the sense is, not only what it points at.
            val senseRow = dsl
                .select(senses.REVISION, senses.GLOSS)
                .from(senses)
                .where(senses.ID.eq(request.senseId).and(senses.REMOVED_AT.isNull))
                .fetchOne()
                ?: return@translatingFailures StoredLookupResult.NotFound

            val candidates = dsl
                .select(
                    assertions.ID,
                    assertions.TARGET_SENSE_ID,
                    assertions.RANK,
                    senses.GLOSS,
                    expressions.LANGUAGE,
                    expressions.DISPLAY_TEXT,
                )
                .from(assertions)
                .join(senses).on(assertions.TARGET_SENSE_ID.eq(senses.ID))
                .join(expressions).on(senses.EXPRESSION_ID.eq(expressions.ID))
                .where(assertions.SOURCE_SENSE_ID.eq(request.senseId))
                .and(assertions.KIND.eq("variant"))
                .and(assertions.REVIEW_STATUS.eq("accepted"))
                // GH-165: a removed target sense leaves every projection —
                // public reads hide removed content.
                .and(senses.REMOVED_AT.isNull)
                .and(expressions.LANGUAGE.eq(request.targetLanguage.wireValue))
                .fetch { record ->
                    CounterpartCandidate(
                        assertionId = record.get(assertions.ID),
                        targetSenseId = record.get(assertions.TARGET_SENSE_ID),
                        language = record.get(expressions.LANGUAGE),
                        displayText = record.get(expressions.DISPLAY_TEXT),
                        gloss = record.get(senses.GLOSS),
                        storedRank = record.get(assertions.RANK),
                    )
                }

            StoredLookupResult.Found(
                CounterpartProjection(
                    schemaVersion = CounterpartProjection.SCHEMA_VERSION,
                    senseId = request.senseId,
                    targetLanguage = request.targetLanguage,
                    revision = checkNotNull(senseRow.get(senses.REVISION)) { "the stored sense carries no revision" },
                    gloss = checkNotNull(senseRow.get(senses.GLOSS)) { "the stored sense carries no gloss" },
                    counterparts = CounterpartRanker.rank(candidates),
                ),
            )
        }

    // ── #165: standalone sense moderation ────────────────────────────────────

    override fun moderate(command: SenseModerationCommand): ModerateSenseOutcome =
        translatingFailures("the sense moderation was not stored") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                // The row lock and the tombstone read in one locked select,
                // so two overlapping moderations serialize.
                val row = tx
                    .select(senses.REVISION, senses.REMOVED_AT)
                    .from(senses)
                    .where(senses.ID.eq(command.senseId))
                    .forUpdate()
                    .fetchOne()
                    ?: return@transactionResult ModerateSenseOutcome.SenseMissing

                when (command.action.kind) {
                    ContentActionKind.EDIT -> {
                        val gloss = command.action.text ?: error("an edit carries no text")
                        val revision = row.get(senses.REVISION)
                        // An edit is a published change: the stored gloss is
                        // the sense's published label (#161's reading) and
                        // the revision advances by one, the way #164's
                        // approval does.
                        tx.update(senses)
                            .set(senses.GLOSS, gloss)
                            .set(senses.REVISION, revision + 1)
                            .where(senses.ID.eq(command.senseId))
                            .execute()
                        insertAuditEntry(
                            tx,
                            AuditEntry(
                                actorPrincipalId = command.actorPrincipalId,
                                action = AuditEntry.ACTION_EDIT,
                                targetKind = AuditEntry.TARGET_KIND_SENSE,
                                targetUuid = command.senseId,
                                reason = null,
                                createdAt = command.actedAt,
                            ),
                        )
                        ModerateSenseOutcome.Edited(gloss, revision + 1)
                    }
                    ContentActionKind.REMOVE -> {
                        if (row.get(senses.REMOVED_AT) != null) {
                            // The recorded status the repeat answers: the
                            // row already carries a tombstone, so nothing is
                            // written and no duplicate audit entry joins.
                            ModerateSenseOutcome.Removed(alreadyRemoved = true)
                        } else {
                            tx.update(senses)
                                .set(senses.REMOVED_AT, command.actedAt.atOffset(ZoneOffset.UTC))
                                .where(senses.ID.eq(command.senseId))
                                .execute()
                            insertAuditEntry(
                                tx,
                                AuditEntry(
                                    actorPrincipalId = command.actorPrincipalId,
                                    action = AuditEntry.ACTION_REMOVE,
                                    targetKind = AuditEntry.TARGET_KIND_SENSE,
                                    targetUuid = command.senseId,
                                    reason = null,
                                    createdAt = command.actedAt,
                                ),
                            )
                            ModerateSenseOutcome.Removed(alreadyRemoved = false)
                        }
                    }
                }
            }
        }

    /**
     * jOOQ reports a failed statement as its own `DataAccessException`,
     * outside Spring's DAO hierarchy, so the route's storage verdict —
     * 503 `storage_failure`, decided on Spring's hierarchy by the shared
     * error handler — would never see it. The failure is translated at this
     * boundary, the same translation [JooqSessionStore] makes, rather than
     * leaking a jOOQ type into the HTTP layer.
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
