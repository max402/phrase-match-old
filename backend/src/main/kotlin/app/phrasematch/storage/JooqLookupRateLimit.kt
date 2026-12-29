package app.phrasematch.storage

import app.phrasematch.lookup.LookupRateLimitProperties
import app.phrasematch.storage.jooq.tables.LookupRateLimitGeneration
import app.phrasematch.storage.jooq.tables.LookupRateLimitSubmit
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import javax.sql.DataSource
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.jooq.impl.DSL
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * #399: the [LookupRateLimit] on jOOQ against V19's two ledger tables, in the
 * same generated-model, `DSL.using(dataSource)`, one-unit-of-work-per-operation
 * shape as [JooqLookupJobStore].
 *
 * Each check is one transaction, and the transaction starts by taking two
 * advisory locks — `pg_advisory_xact_lock(hashtextextended('<scope>:<subject>', 0))`
 * for the token and then for the address, always in that order, so two
 * concurrent checks can never deadlock on each other. Under those locks the
 * transaction reads both scopes' counts and increments both only when both
 * are below their limits; when either is at its limit, neither moves, which
 * is what keeps a second submit with a different token from the same address
 * — or a second token from the same address — from spending a slot the
 * other scope did not have.
 *
 * The submit window is the rolling hour: rows with `occurred_at > now - 1 hour`
 * count, and the two subjects' older rows are deleted in the same transaction
 * so the table only ever holds the window each check looks at. The
 * generation window is the UTC date of `now`, held as one counter row per
 * scope, subject and date.
 *
 * Instants are truncated to microseconds before they are written or compared,
 * the precision `timestamptz` keeps, so a `now` the caller holds and the row
 * the window counts agree.
 */
@Repository
class JooqLookupRateLimit(
    dataSource: DataSource,
    private val properties: LookupRateLimitProperties,
) : LookupRateLimit {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val submits = LookupRateLimitSubmit.LOOKUP_RATE_LIMIT_SUBMIT

    private val generations = LookupRateLimitGeneration.LOOKUP_RATE_LIMIT_GENERATION

    override fun checkSubmit(deviceTokenDigest: ByteArray, remoteAddr: String, now: Instant): RateLimitDecision =
        translatingFailures("the anonymous submit rate limit was not checked") {
            val instant = now.truncatedTo(ChronoUnit.MICROS)
            val tokenSubject = tokenSubject(deviceTokenDigest)
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)
                lockScope(tx, SCOPE_TOKEN, tokenSubject)
                lockScope(tx, SCOPE_ADDRESS, remoteAddr)

                val windowStart = instant.minusSeconds(SUBMIT_WINDOW_SECONDS).atOffset(ZoneOffset.UTC)
                val tokenCount = countInWindow(tx, SCOPE_TOKEN, tokenSubject, windowStart)
                val addressCount = countInWindow(tx, SCOPE_ADDRESS, remoteAddr, windowStart)
                if (tokenCount >= properties.anonymousSubmitsPerTokenPerHour ||
                    addressCount >= properties.anonymousSubmitsPerAddressPerHour
                ) {
                    RateLimitDecision.Limited
                } else {
                    // Both scopes have room: count this submit under both, and
                    // drop the rows that fell out of the window for both
                    // subjects in the same transaction.
                    val stamp = instant.atOffset(ZoneOffset.UTC)
                    tx.insertInto(submits)
                        .set(submits.SCOPE, SCOPE_TOKEN)
                        .set(submits.SUBJECT, tokenSubject)
                        .set(submits.OCCURRED_AT, stamp)
                        .execute()
                    tx.insertInto(submits)
                        .set(submits.SCOPE, SCOPE_ADDRESS)
                        .set(submits.SUBJECT, remoteAddr)
                        .set(submits.OCCURRED_AT, stamp)
                        .execute()
                    deleteExpired(tx, SCOPE_TOKEN, tokenSubject, windowStart)
                    deleteExpired(tx, SCOPE_ADDRESS, remoteAddr, windowStart)
                    RateLimitDecision.Allowed
                }
            }
        }

    override fun checkGeneration(deviceTokenDigest: ByteArray, remoteAddr: String, now: Instant): RateLimitDecision =
        translatingFailures("the anonymous generation rate limit was not checked") {
            val instant = now.truncatedTo(ChronoUnit.MICROS)
            val tokenSubject = tokenSubject(deviceTokenDigest)
            val utcDate = instant.atOffset(ZoneOffset.UTC).toLocalDate()
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)
                lockScope(tx, SCOPE_TOKEN, tokenSubject)
                lockScope(tx, SCOPE_ADDRESS, remoteAddr)

                val tokenCount = countForDay(tx, SCOPE_TOKEN, tokenSubject, utcDate)
                val addressCount = countForDay(tx, SCOPE_ADDRESS, remoteAddr, utcDate)
                if (tokenCount >= properties.anonymousGenerationsPerTokenPerDay ||
                    addressCount >= properties.anonymousGenerationsPerAddressPerDay
                ) {
                    RateLimitDecision.Limited
                } else {
                    incrementForDay(tx, SCOPE_TOKEN, tokenSubject, utcDate, tokenCount)
                    incrementForDay(tx, SCOPE_ADDRESS, remoteAddr, utcDate, addressCount)
                    RateLimitDecision.Allowed
                }
            }
        }

    /** The token's subject: the lowercase hex of its SHA-256 digest. */
    private fun tokenSubject(deviceTokenDigest: ByteArray): String =
        deviceTokenDigest.joinToString(separator = "") { byte -> "%02x".format(byte) }

    /**
     * The transaction's first statements: the advisory lock on one
     * `scope:subject`, held until the transaction ends, so the counts read
     * after it cannot move under a concurrent check of the same scope.
     * Bound as a parameter, so the subject's bytes never reach the SQL text.
     */
    private fun lockScope(tx: DSLContext, scope: String, subject: String) {
        tx.fetchOne("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "$scope:$subject")
    }

    /** The rows of one scope and subject inside the rolling window. */
    private fun countInWindow(tx: DSLContext, scope: String, subject: String, windowStart: java.time.OffsetDateTime): Int =
        tx.fetchCount(
            tx.selectFrom(submits)
                .where(submits.SCOPE.eq(scope))
                .and(submits.SUBJECT.eq(subject))
                .and(submits.OCCURRED_AT.gt(windowStart)),
        )

    /** Drops one scope's and subject's rows at or before the window's start. */
    private fun deleteExpired(tx: DSLContext, scope: String, subject: String, windowStart: java.time.OffsetDateTime) {
        tx.deleteFrom(submits)
            .where(submits.SCOPE.eq(scope))
            .and(submits.SUBJECT.eq(subject))
            .and(submits.OCCURRED_AT.le(windowStart))
            .execute()
    }

    /** One scope's and subject's count for a UTC date: the counter row's value, or 0. */
    private fun countForDay(tx: DSLContext, scope: String, subject: String, utcDate: java.time.LocalDate): Int =
        tx.select(generations.COUNT)
            .from(generations)
            .where(generations.SCOPE.eq(scope))
            .and(generations.SUBJECT.eq(subject))
            .and(generations.UTC_DATE.eq(utcDate))
            .fetchOne()?.value1() ?: 0

    /** One scope's and subject's counter for a UTC date, set to [count] + 1. */
    private fun incrementForDay(tx: DSLContext, scope: String, subject: String, utcDate: java.time.LocalDate, count: Int) {
        tx.insertInto(generations)
            .set(generations.SCOPE, scope)
            .set(generations.SUBJECT, subject)
            .set(generations.UTC_DATE, utcDate)
            .set(generations.COUNT, count + 1)
            .onConflict(generations.SCOPE, generations.SUBJECT, generations.UTC_DATE)
            .doUpdate()
            .set(generations.COUNT, count + 1)
            .execute()
    }

    /**
     * jOOQ reports a failed statement as its own `DataAccessException`
     * (after its own rollback, inside a transaction), outside Spring's DAO
     * hierarchy. The job routes' storage verdict — 503 `storage_failure`
     * (§8) — is decided on that hierarchy, so the failure is translated at
     * this boundary rather than leaking a jOOQ type into the HTTP layer,
     * exactly as [JooqLookupJobStore] does.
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
        const val SCOPE_TOKEN: String = "token"
        const val SCOPE_ADDRESS: String = "address"

        /** The rolling submit window, in seconds. */
        const val SUBMIT_WINDOW_SECONDS: Long = 3600L
    }
}
