package app.phrasematch.storage

import app.phrasematch.domain.HistoryItem
import app.phrasematch.domain.HistoryPage
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.identity.PrincipalDataStore
import app.phrasematch.identity.SessionPrincipal
import app.phrasematch.identity.UserPreferences
import app.phrasematch.storage.jooq.tables.GoogleAccounts
import app.phrasematch.storage.jooq.tables.LookupHistory
import app.phrasematch.storage.jooq.tables.PrincipalPreferences
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository

/**
 * GH-156: the [PrincipalDataStore] on jOOQ against PostgreSQL, in the same
 * style as [JooqSessionStore]: one short exchange with the database per
 * operation against generated models, no transaction seam, and finished
 * values only.
 *
 * The scoping rule lives in the history reads: the owner predicate is part
 * of the row selection itself — `WHERE principal_id = ?` before any cursor
 * or limit — so a cursor copied from another principal's history selects an
 * id range within this owner's rows only, the `nextBefore` cursor is derived
 * from this owner's rows alone, and the legacy unscoped rows (V4's NULL
 * `principal_id`, the local PoC path's) can never match an owner predicate.
 *
 * Instants are truncated to microseconds before they are written, the
 * precision PostgreSQL `timestamptz` keeps (the [forPostgres] decision
 * [JdbcCardStore] settled), so a recorded lookup reads back exactly as
 * recorded.
 */
@Repository
class JooqPrincipalDataStore(dataSource: DataSource) : PrincipalDataStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val history = LookupHistory.LOOKUP_HISTORY

    private val preferences = PrincipalPreferences.PRINCIPAL_PREFERENCES

    private val accounts = GoogleAccounts.GOOGLE_ACCOUNTS

    override fun pageHistory(owner: LookupOwnerId, limit: Int, before: Long?): HistoryPage {
        require(limit in CardLibrary.MIN_HISTORY_LIMIT..CardLibrary.MAX_HISTORY_LIMIT) {
            "history limit must be ${CardLibrary.MIN_HISTORY_LIMIT}-${CardLibrary.MAX_HISTORY_LIMIT}, got $limit"
        }
        require(before == null || before >= 0) { "history cursor must not be negative, got $before" }

        // Owner filtering first: the cursor and the limit below only ever
        // narrow this owner's rows, never the shared table. The
        // CARD_ID.isNotNull filter skips a failed job's cardless row, which
        // this reader cannot represent yet — #318 removes it when
        // HistoryItem.cardId becomes nullable.
        val ownerPredicate = history.PRINCIPAL_ID.eq(owner.value).and(history.CARD_ID.isNotNull)
        val scoped = before?.let { cursor -> ownerPredicate.and(history.ID.lt(cursor)) } ?: ownerPredicate

        // One row past the page decides "another page exists" without a second
        // query, and that extra row is this owner's too — the existence check
        // counts only rows the owner predicate already selected.
        val fetched = dsl
            .select(history.ID, history.CARD_ID, history.PHRASE, history.SOURCE_LANGUAGE, history.LOOKED_UP_AT)
            .from(history)
            .where(scoped)
            .orderBy(history.ID.desc())
            .limit(limit + 1)
            .fetch()

        val items = fetched.take(limit).map { row ->
            HistoryItem(
                id = row[history.ID].toString(),
                cardId = row[history.CARD_ID].toString(),
                phrase = row[history.PHRASE],
                sourceLanguage = sourceLanguageOf(row[history.SOURCE_LANGUAGE]),
                lookedUpAt = row.get(history.LOOKED_UP_AT, Instant::class.java),
            )
        }
        val nextBefore = if (fetched.size > limit) items.last().id else null
        return HistoryPage(items, nextBefore)
    }

    override fun recordLookup(
        owner: LookupOwnerId,
        cardId: UUID,
        phrase: String,
        sourceLanguage: SourceLanguage,
        lookedUpAt: Instant,
    ) {
        dsl.insertInto(history)
            .set(history.CARD_ID, cardId)
            .set(history.PHRASE, phrase)
            .set(history.SOURCE_LANGUAGE, sourceLanguage.wireValue)
            .set(history.PRINCIPAL_ID, owner.value)
            // Microseconds before the write: timestamptz keeps microseconds,
            // so the stored value and the read-back value are equal.
            .set(history.LOOKED_UP_AT, lookedUpAt.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC))
            .execute()
    }

    override fun getPreferences(principal: SessionPrincipal): UserPreferences {
        val row = dsl
            .select(preferences.TARGET_LANGUAGES, preferences.UI_LANGUAGE)
            .from(preferences)
            .where(preferences.PRINCIPAL_ID.eq(principal.principalId))
            .fetchOne()
            ?: return UserPreferences.DEFAULT
        return UserPreferences(
            targetLanguages = targetLanguagesOf(row[preferences.TARGET_LANGUAGES].toList()),
            uiLanguage = row[preferences.UI_LANGUAGE],
        )
    }

    override fun updatePreferences(principal: SessionPrincipal, preferences: UserPreferences): UserPreferences {
        val targets = preferences.targetLanguages.map { it.wireValue }.toTypedArray()
        dsl.insertInto(this.preferences)
            .set(this.preferences.PRINCIPAL_ID, principal.principalId)
            .set(this.preferences.TARGET_LANGUAGES, targets)
            .set(this.preferences.UI_LANGUAGE, preferences.uiLanguage)
            .onDuplicateKeyUpdate()
            .set(this.preferences.TARGET_LANGUAGES, targets)
            .set(this.preferences.UI_LANGUAGE, preferences.uiLanguage)
            .execute()
        // The answer is the stored result re-read, so what a client is told
        // it saved is what the database holds for that principal.
        return getPreferences(principal)
    }

    /**
     * GH-289: whether `google_accounts` carries [owner] — the same read-only
     * `fetchExists` on the same table [app.phrasematch.identity.AccountDeletionStore]
     * answers for the account routes, so the history read route's account
     * check and the account routes' own check cannot drift apart.
     */
    override fun isAccount(owner: LookupOwnerId): Boolean =
        dsl.fetchExists(dsl.selectOne().from(accounts).where(accounts.PRINCIPAL_ID.eq(owner.value)))

    private fun targetLanguagesOf(stored: List<String>): List<TargetLanguage> =
        stored.map { wireValue ->
            TargetLanguage.entries.firstOrNull { it.wireValue == wireValue }
                ?: error("stored preferences carry unknown target language \"$wireValue\"")
        }

    private fun sourceLanguageOf(wireValue: String): SourceLanguage =
        SourceLanguage.entries.firstOrNull { it.wireValue == wireValue }
            ?: error("stored history row carries unknown source language \"$wireValue\"")
}
