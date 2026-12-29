package app.phrasematch.storage

import app.phrasematch.lookup.AttemptOwner
import app.phrasematch.lookup.LookupAttemptHistory
import app.phrasematch.storage.jooq.tables.LookupHistory
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.jooq.impl.DSL
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * #399: the [LookupAttemptHistory] on jOOQ against V20's `lookup_history`.
 *
 * One insert in its own transaction, tried once — the route answers the
 * original refusal whether or not this lands, so a failure here is a
 * warning the caller logs, never a second status. An account owner files the
 * row under the account with a null `device_owner_id`; a device owner files
 * it under the owner id in both `principal_id` and `device_owner_id`, which
 * is what makes the row unattached until sign-in moves its `principal_id`.
 * The row carries no card — a refusal resolved none — and its `outcome` is
 * the refusal's error code.
 */
@Repository
class JooqLookupAttemptHistory(dataSource: DataSource) : LookupAttemptHistory {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val history = LookupHistory.LOOKUP_HISTORY

    override fun recordAttempt(owner: AttemptOwner, phrase: String, sourceLanguage: String?, outcome: String, at: Instant) {
        // Microseconds before the write: timestamptz keeps microseconds, so
        // the stored value and the read-back value are equal.
        val stamp = at.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC)
        translatingFailures("the refused lookup attempt was not recorded") {
            dsl.transaction { configuration ->
                val insert = DSL.using(configuration)
                    .insertInto(history)
                    .set(history.CARD_ID, null as UUID?)
                    .set(history.PHRASE, phrase)
                    .set(history.SOURCE_LANGUAGE, sourceLanguage)
                    .set(history.LOOKED_UP_AT, stamp)
                    .set(history.OUTCOME, outcome)
                when (owner) {
                    is AttemptOwner.Account ->
                        insert.set(history.PRINCIPAL_ID, owner.principalId).setNull(history.DEVICE_OWNER_ID)
                    is AttemptOwner.Device ->
                        insert
                            .set(history.PRINCIPAL_ID, owner.owner.value)
                            .set(history.DEVICE_OWNER_ID, owner.owner.value)
                }.execute()
            }
        }
    }

    /**
     * jOOQ reports a failed statement as its own `DataAccessException`,
     * outside Spring's DAO hierarchy. The route's refusal verdict is decided
     * on that hierarchy, so the failure is translated at this boundary
     * rather than leaking a jOOQ type into the HTTP layer, exactly as
     * [JooqLookupJobStore] does.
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
