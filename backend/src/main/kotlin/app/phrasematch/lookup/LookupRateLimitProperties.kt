package app.phrasematch.lookup

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

/**
 * #309: the anonymous lookup limits, bound from `phrasematch.lookup.rate-limit`
 * — the four settings `application.yml` maps onto them, with the numbers the
 * owner settled on #309 (2026-12-25, Q1 A) as their shipped defaults.
 *
 * They are the whole of this ticket's policy, and they apply to **anonymous**
 * callers only: a submit that presents a valid `X-Session-Credential` — a
 * signed-in account — skips all four and keeps only #154's per-job generation
 * quota. That asymmetry is the owner's Q2 B answer, with its accepted cost that
 * a stolen account session can still flood lookups.
 *
 * - [anonymousSubmitsPerTokenPerHour] and [anonymousSubmitsPerAddressPerHour]
 * count submits over a rolling hour: the number of counted submits in the hour
 * ending now, so a limit never waits for a fixed boundary. Minting a fresh
 * device token does not buy a fresh submit budget, because the address scope
 * counts every installation behind one client address.
 * - [anonymousGenerationsPerTokenPerDay] and [anonymousGenerationsPerAddressPerDay]
 * count *generations* — submits whose canonical lookup key has no stored card —
 * over a UTC day, which is the work a lookup actually costs.
 *
 * The settings are bound **once at startup**, like every other
 * `phrasematch.*` setting here: a change takes effect at the next backend
 * restart, never per request. Tests override them the same way a deployment
 * would, with command-line arguments on the application start.
 */
@ConfigurationProperties(prefix = "phrasematch.lookup.rate-limit")
data class LookupRateLimitProperties(
    /** Anonymous submits allowed per device token per rolling hour. */
    val anonymousSubmitsPerTokenPerHour: Int = DEFAULT_SUBMITS_PER_TOKEN_PER_HOUR,

    /** Anonymous submits allowed per client address per rolling hour. */
    val anonymousSubmitsPerAddressPerHour: Int = DEFAULT_SUBMITS_PER_ADDRESS_PER_HOUR,

    /** Anonymous generations allowed per device token per UTC day. */
    val anonymousGenerationsPerTokenPerDay: Int = DEFAULT_GENERATIONS_PER_TOKEN_PER_DAY,

    /** Anonymous generations allowed per client address per UTC day. */
    val anonymousGenerationsPerAddressPerDay: Int = DEFAULT_GENERATIONS_PER_ADDRESS_PER_DAY,
) {
    companion object {
        const val DEFAULT_SUBMITS_PER_TOKEN_PER_HOUR: Int = 30
        const val DEFAULT_SUBMITS_PER_ADDRESS_PER_HOUR: Int = 60
        const val DEFAULT_GENERATIONS_PER_TOKEN_PER_DAY: Int = 10
        const val DEFAULT_GENERATIONS_PER_ADDRESS_PER_DAY: Int = 20
    }
}

/**
 * Registers [LookupRateLimitProperties] so its values are bound and validated
 * at startup, exactly as [app.phrasematch.lookup.LookupModeConfiguration]
 * registers [LookupProperties].
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LookupRateLimitProperties::class)
class LookupRateLimitConfiguration