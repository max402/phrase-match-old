package app.phrasematch.lookup

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

/**
 * #399: the anonymous lookup rate limits of #309, bound from
 * `phrasematch.lookup.rate-limit` — the rolling-hour submit limits per device
 * token and per client address, and the UTC-day generation limits per device
 * token and per client address. The defaults are the owner's settled numbers
 * (30 and 60 submits per hour; 10 and 20 generations per day), and
 * `application.yml` writes the same four values so an unset setting takes the
 * default either way. Signed-in writers skip every limit in this ticket, so
 * these numbers bound anonymous use only.
 *
 * Kept apart from [LookupProperties] because the rate limits are a different
 * concern with its own prefix: a deployment tunes them without touching the
 * lookup mode.
 */
@ConfigurationProperties(prefix = "phrasematch.lookup.rate-limit")
data class LookupRateLimitProperties(
    val anonymousSubmitsPerTokenPerHour: Int = 30,
    val anonymousSubmitsPerAddressPerHour: Int = 60,
    val anonymousGenerationsPerTokenPerDay: Int = 10,
    val anonymousGenerationsPerAddressPerDay: Int = 20,
)

/** Registers [LookupRateLimitProperties] so its values are bound at startup. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LookupRateLimitProperties::class)
class LookupRateLimitPropertiesConfiguration
