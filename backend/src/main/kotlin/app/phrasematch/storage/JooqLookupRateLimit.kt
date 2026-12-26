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
 * #309: the [LookupRateLimit] on jOOQ against PostgreSQL, over the V19
 * `lookup_rate_limit_submit` and `lookup_rate_limit_generation` tables, in the
 * same shape as [JooqGenerationQuota] — generated models (#147),
 * `DSL.using(dataSource)`, one unit of work per operation, finished values out.
 *
 * The limits are [LookupRateLimitProperties]'s settings, bound once at startup;
 * this store decides nothing about *who* is limited — the route asks for an
 * anonymous caller only, and a signed-in account never reaches this class.
 *
 * **One transaction, one decision, both scopes.** [checkSubmit] and
 * [checkGeneration] each:
 *
 * 1. Take a transaction-scoped PostgreSQL advisory lock per scope, token first
 *    and address second, in that fixed order. The locks are what make the count
 *    and the write one decision: every submit of one token and one address,
 *    from every connection, serializes on them, so a concurrent caller waits
 *    out this transaction instead of racing its count. A fixed order is what
 *    keeps two callers with two different tokens behind one address from
 *    deadlocking. The locks die with the transaction, exactly like the ones
 *    [JooqGenerationQuota] takes, so a crashed holder costs nothing.
 * 2. Count the token's and the address's usage — the rows inside the rolling
 *    hour for a submit, the day's counter for a generation.
 * 3. Refuse when *either* count has reached its limit, writing nothing: a
 *    caller over one limit is over it in the other, and incrementing neither
 *    keeps both ledgers in step. This is what makes two concurrent anonymous
 *    submits under a limit of 1 admit exactly one.
 * 4. Otherwise charge *both* scopes and answer [RateLimitDecision.Allowed]: an
 *    append-only row per scope for a submit, and an increment-or-create of the
 *    day's counter for a generation.
 *
 * The clock is the caller's, never the database's: [now] is the counted
 * instant and the edge of the window in the same value, truncated to the
 * microsecond `timestamptz` stores before either use, so a value a test pins is
 * the value the row holds and the boundary a fixed clock decides is the boundary
 * production gets.
 *
 * Nothing here ages a row out on purpose. A submit's rolling hour is a window
 * over `occurred_at` that opens by itself as its rows leave it; a generation's
 * UTC day is the primary key, so tomorrow's counter is a row that does not
 * exist yet. Old rows are never deleted by this store — they are simply outside
 * the window the next count reads.
 */
@Repository
class JooqLookupRateLimit(
    dataSource: DataSource,
    private val limits: LookupRateLimitProperties,
) : LookupRateLimit {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val submits = LookupRateLimitSubmit.LOOKUP_RATE_LIMIT_SUBMIT

    private val generations = LookupRateLimitGeneration.LOOKUP_RATE_LIMIT_GENERATION

    override fun checkSubmit(deviceTokenDigest: ByteArray, remoteAddr: String, now: Instant): RateLimitDecision =
        translatingFailures("the anonymous submit rate limit was not checked") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)
                val chargedAt = now.truncatedTo(ChronoUnit.MICROS)
                val windowStartedAt = chargedAt.minus(HOUR_SECONDS, ChronoUnit.SECONDS)

                val scopes = submitScopes(deviceTokenDigest, remoteAddr)
                lockBothScopes(tx, scopes)

                for ((scope, subject, limit) in scopes) {
                    val used = tx.fetchCount(
                        submits,
                        submits.SCOPE.eq(scope)
                            .and(submits.SUBJECT.eq(subject))
                            .and(submits.OCCURRED_AT.gt(windowStartedAt.atOffset(ZoneOffset.UTC))),
                    )
                    if (used >= limit) {
                        return@transactionResult RateLimitDecision.Limited
                    }
                }

                // Both scopes are charged together, or neither is: a submit that
                // is admitted spends one unit of the token's hour and one of the
                // address's.
                for ((scope, subject, _) in scopes) {
                    tx.insertInto(submits)
                        .set(submits.SCOPE, scope)
                        .set(submits.SUBJECT, subject)
                        .set(submits.OCCURRED_AT, chargedAt.atOffset(ZoneOffset.UTC))
                        .execute()
                }

                RateLimitDecision.Allowed
            }
        }

    override fun checkGeneration(deviceTokenDigest: ByteArray, remoteAddr: String, now: Instant): RateLimitDecision =
        translatingFailures("the anonymous generation rate limit was not checked") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)
                val chargedAt = now.truncatedTo(ChronoUnit.MICROS)
                val utcDate = chargedAt.atZone(ZoneOffset.UTC).toLocalDate()

                val scopes = generationScopes(deviceTokenDigest, remoteAddr)
                lockBothScopes(tx, scopes)

                for ((scope, subject, limit) in scopes) {
                    val used = tx.fetchCount(
                        generations,
                        generations.SCOPE.eq(scope)
                            .and(generations.SUBJECT.eq(subject))
                            .and(generations.UTC_DATE.eq(utcDate)),
                    )
                    // The counter is the usage, so a day's first generation is
                    // the row this writes and every later one is the increment
                    // below. A limit below one — a setting that charges nothing
                    // at all — refuses here, because zero used is already at it.
                    if (used >= limit) {
                        return@transactionResult RateLimitDecision.Limited
                    }
                    if (used == 0) {
                        tx.insertInto(generations)
                            .set(generations.SCOPE, scope)
                            .set(generations.SUBJECT, subject)
                            .set(generations.UTC_DATE, utcDate)
                            .set(generations.COUNT, 1)
                            .execute()
                    } else {
                        tx.update(generations)
                            .set(generations.COUNT, generations.COUNT.plus(1))
                            .where(
                                generations.SCOPE.eq(scope)
                                    .and(generations.SUBJECT.eq(subject))
                                    .and(generations.UTC_DATE.eq(utcDate)),
                            )
                            .execute()
                    }
                }

                RateLimitDecision.Allowed
            }
        }

    /**
     * The two `(scope, subject, limit)` triples a submit check reads, token
     * first: the fixed order [lockBothScopes] takes the advisory locks in, so two
     * concurrent callers can never hold one lock and wait for the other. A
     * subject is the token's lowercase hex digest or the address as reported.
     */
    private fun submitScopes(deviceTokenDigest: ByteArray, remoteAddr: String): List<Triple<String, String, Int>> =
        listOf(
            Triple(SCOPE_TOKEN, tokenSubjectOf(deviceTokenDigest), limits.anonymousSubmitsPerTokenPerHour),
            Triple(SCOPE_ADDRESS, remoteAddr, limits.anonymousSubmitsPerAddressPerHour),
        )

    /** The same two scopes with the generation settings, in the same order. */
    private fun generationScopes(deviceTokenDigest: ByteArray, remoteAddr: String): List<Triple<String, String, Int>> =
        listOf(
            Triple(SCOPE_TOKEN, tokenSubjectOf(deviceTokenDigest), limits.anonymousGenerationsPerTokenPerDay),
            Triple(SCOPE_ADDRESS, remoteAddr, limits.anonymousGenerationsPerAddressPerDay),
        )

    /**
     * Serializes each scope's whole allowance, from every connection, on one
     * transaction-scoped advisory lock. Keyed by scope and subject and not by
     * the window, so a caller that straddles a window boundary — the UTC day
     * rolling between two generations — takes the same lock as the caller on
     * either side of it, exactly as GH-348's quota lock does. The scopes arrive
     * already ordered token first, which is what keeps two callers behind one
     * address from waiting on each other's locks in opposite orders.
     */
    private fun lockBothScopes(tx: DSLContext, scopes: List<Triple<String, String, Int>>) {
        for ((scope, subject, _) in scopes) {
            tx.execute("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "$scope:$subject")
        }
    }

    /**
     * The subject a token is counted under: the lowercase hex of the SHA-256
     * digest [LookupRateLimit] is typed with, which is what the ledger stores —
     * never the token itself.
     */
    private fun tokenSubjectOf(deviceTokenDigest: ByteArray): String =
        deviceTokenDigest.joinToString(separator = "") { byte -> "%02x".format(byte) }

    /**
     * jOOQ reports a failed statement as its own `DataAccessException`, outside
     * Spring's DAO hierarchy, while the route's storage verdict — §8's 503
     * `storage_failure` — is decided on that hierarchy. The failure is therefore
     * translated at this boundary, the way [JooqLookupJobStore] translates it.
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
        /** The device-token scope, spelled as the V19 check constraint spells it. */
        const val SCOPE_TOKEN: String = "token"

        /** The client-address scope, spelled as the V19 check constraint spells it. */
        const val SCOPE_ADDRESS: String = "address"

        /** One hour in seconds: the length of the rolling submit window. */
        const val HOUR_SECONDS: Long = 3_600
    }
}