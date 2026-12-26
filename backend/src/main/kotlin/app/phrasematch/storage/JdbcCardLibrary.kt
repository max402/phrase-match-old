package app.phrasematch.storage

import app.phrasematch.domain.Card
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.HistoryItem
import app.phrasematch.domain.HistoryPage
import app.phrasematch.domain.SourceLanguage
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate

/**
 * The [CardLibrary] on Spring JDBC against PostgreSQL, in the same style as
 * [JdbcCardStore]: explicit [TransactionTemplate] boundaries that hold SQL and
 * finished values only — the edit's content JSON is serialized and its
 * timestamp formatted through [forPostgres] before the transaction opens —
 * and READ COMMITTED isolation doing the work at each statement boundary.
 *
 * The correction is one compare-and-set statement,
 * `UPDATE ... WHERE id = ? AND revision = ?`: under READ COMMITTED a racing
 * writer's committed revision makes the loser's predicate match zero rows, so
 * two writers holding one original revision get exactly one Applied and one
 * Stale no matter how the two transactions interleave, and the stale writer's
 * re-read of the current card sees the winner.
 */
@Repository
class JdbcCardLibrary(
    private val jdbc: JdbcTemplate,
    private val transactions: TransactionTemplate,
) : CardLibrary {

    override fun findCardById(id: UUID): Card? =
        jdbc.query(CardRows.SELECT_CARD_SQL + " WHERE id = ?", CardRows.rowMapper, id)
            .firstOrNull()

    override fun pageHistory(limit: Int, before: Long?): HistoryPage {
        require(limit in CardLibrary.MIN_HISTORY_LIMIT..CardLibrary.MAX_HISTORY_LIMIT) {
            "history limit must be ${CardLibrary.MIN_HISTORY_LIMIT}-${CardLibrary.MAX_HISTORY_LIMIT}, got $limit"
        }
        require(before == null || before >= 0) { "history cursor must not be negative, got $before" }

        // One row past the page decides "another page exists" without a second
        // query: the extra row is never returned, only its existence.
        val pageSize = limit + 1
        val fetched =
            if (before == null) {
                jdbc.query(SELECT_HISTORY_SQL, HistoryRowMapper, pageSize)
            } else {
                jdbc.query(SELECT_HISTORY_BEFORE_SQL, HistoryRowMapper, before, pageSize)
            }

        val items = fetched.take(limit).map { row ->
            HistoryItem(
                id = row.id.toString(),
                cardId = row.cardId.toString(),
                phrase = row.phrase,
                sourceLanguage = sourceLanguageOf(row.sourceLanguage),
                lookedUpAt = row.lookedUpAt,
            )
        }
        // §4 and the architect note: when another page exists the cursor is the
        // last *returned* item's id, as a decimal string; at the end it is null.
        val nextBefore = if (fetched.size > limit) items.last().id else null
        return HistoryPage(items, nextBefore)
    }

    override fun applyRevision(edit: CardEdit): CardEditOutcome {
        val contentJson = DomainJson.mapper.writeValueAsString(edit.content)
        val stampedAt = edit.editedAt.forPostgres()
        return checkNotNull(
            transactions.execute {
                val current = selectCardById(edit.cardId) ?: return@execute CardEditOutcome.Missing
                if (current.revision != edit.expectedRevision) {
                    // The row moved on between the caller's read and this
                    // write: report the conflict with the card as it stands
                    // now (§4: re-read the current card on conflict). The
                    // increment is deliberately computed only after this
                    // comparison: an expected revision of Long.MAX_VALUE
                    // against an ordinary card is a stale revision, not an
                    // overflow — the overflow would only be reachable when
                    // the card itself sits at the widest revision there is.
                    return@execute CardEditOutcome.Stale(current)
                }
                val newRevision = Math.addExact(edit.expectedRevision, 1)
                val updated = jdbc.update(
                    UPDATE_CARD_REVISION_SQL,
                    contentJson,
                    stampedAt,
                    newRevision,
                    edit.cardId,
                    edit.expectedRevision,
                )
                if (updated == 1) {
                    CardEditOutcome.Applied(
                        selectCardById(edit.cardId)
                            ?: error("card ${edit.cardId} vanished inside its own edit transaction"),
                    )
                } else {
                    // A concurrent transaction committed after the check above
                    // but before this statement's predicate was evaluated: the
                    // UPDATE matched zero rows and the re-read is the winner.
                    CardEditOutcome.Stale(selectCardById(edit.cardId))
                }
            },
        )
    }

    private fun selectCardById(id: UUID): Card? =
        jdbc.query(CardRows.SELECT_CARD_SQL + " WHERE id = ?", CardRows.rowMapper, id)
            .firstOrNull()

    private fun sourceLanguageOf(wireValue: String): SourceLanguage =
        SourceLanguage.entries.firstOrNull { it.wireValue == wireValue }
            ?: error("stored history row carries unknown source language \"$wireValue\"")

    private data class HistoryRow(
        val id: Long,
        val cardId: UUID,
        val phrase: String,
        val sourceLanguage: String,
        val lookedUpAt: Instant,
    )

    private object HistoryRowMapper : RowMapper<HistoryRow> {
        override fun mapRow(rs: ResultSet, rowNum: Int): HistoryRow =
            HistoryRow(
                id = rs.getLong("id"),
                cardId = rs.getObject("card_id", UUID::class.java),
                phrase = rs.getString("phrase"),
                sourceLanguage = rs.getString("source_language"),
                lookedUpAt = rs.getObject("looked_up_at", OffsetDateTime::class.java).toInstant(),
            )
    }

    private companion object {
        // GH-156's reverse isolation, widened by #170 for the durable job path:
        // the shared table carries principal-owned rows (V4) and job owners, and
        // the v1 local PoC path serves the installation-local history — the
        // legacy unowned rows plus the rows a durable lookup job recorded.
        // #170's owner id is the SHA-256 prefix of the caller's device token
        // stamped as a version 8 UUID, while session and account principals are
        // random version 4 UUIDs, so the version nibble alone tells the two
        // kinds of owner apart and a session principal's rows stay hidden here
        // exactly as GH-156 required (PrincipalDataIntegrationTest). The
        // predicate is part of the row selection, applied before the cursor and
        // the limit, so `nextBefore` is derived from these rows alone.
        // The `card_id IS NOT NULL` filter skips cardless rows — a failed
        // job's own history row and V12's `ON DELETE SET NULL` leftovers —
        // which this reader cannot represent yet; #318 removes it when
        // HistoryItem.cardId becomes nullable.
        const val SELECT_HISTORY_SQL = """
            SELECT id, card_id, phrase, source_language, looked_up_at
            FROM lookup_history
            WHERE (principal_id IS NULL OR substring(principal_id::text, 15, 1) = '8')
              AND card_id IS NOT NULL
            ORDER BY id DESC
            LIMIT ?
        """

        // #318 removes the `card_id IS NOT NULL` filter when HistoryItem.cardId
        // becomes nullable (see SELECT_HISTORY_SQL above).
        const val SELECT_HISTORY_BEFORE_SQL = """
            SELECT id, card_id, phrase, source_language, looked_up_at
            FROM lookup_history
            WHERE (principal_id IS NULL OR substring(principal_id::text, 15, 1) = '8')
              AND id < ? AND card_id IS NOT NULL
            ORDER BY id DESC
            LIMIT ?
        """

        // The whole correction in one statement: the row moves to the next
        // revision only while it still carries the expected one, and only
        // content and updated_at change — identity, source, normalized key,
        // and the provenance columns survive untouched (§3, §5 step 5).
        const val UPDATE_CARD_REVISION_SQL = """
            UPDATE card_documents
            SET content = ?::jsonb, updated_at = ?::timestamptz, revision = ?
            WHERE id = ? AND revision = ?
        """
    }
}
