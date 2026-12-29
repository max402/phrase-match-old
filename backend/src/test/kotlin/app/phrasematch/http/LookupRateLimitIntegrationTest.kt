package app.phrasematch.http

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.SessionService
import app.phrasematch.lookup.LookupRateLimitProperties
import app.phrasematch.storage.JooqLookupRateLimit
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import app.phrasematch.storage.RateLimitDecision
import app.phrasematch.storage.SeedCards
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #399's anonymous rate limits (#309) on real PostgreSQL: each test starts
 * the production application against the pinned Testcontainers container
 * with its own four limits, because the criteria are about which scope —
 * device token or client address, submit hour or generation day — refuses
 * a submit, and a shared context could not hold one limit at a time.
 *
 * - AC1 `secondSubmitWithTheSameTokenIsRateLimited` — token submit limit 1:
 *   the second submit with the same token answers 429 `rate_limited` and
 *   only one job row exists.
 * - AC2 `secondTokenFromTheSameAddressIsRateLimited` — address submit limit
 *   1: a second token from the same address answers 429.
 * - AC3 `idempotentReplayDoesNotConsumeASecondSlot` — token submit limit 1:
 *   replaying the first key and body answers 200 and the submit count stays
 *   1.
 * - AC4 `storedHitDoesNotConsumeGenerationAllowance` — token generation
 *   limit 1: a stored hit and then a miss are both admitted.
 * - AC5 `generationMissOverLimitCreatesNoJob` — token generation limit 1:
 *   one admitted miss, then a different miss answers 429 and only one job
 *   row exists.
 * - AC6 `signedInSubmitSkipsAnonymousLimits` — token submit limit 1: two
 *   submits with a valid account credential both answer 201.
 * - AC7 `forwardedForDoesNotChangeTheAddressKey` — address submit limit 1:
 *   two anonymous submits with different tokens and `X-Forwarded-For:
 *   8.8.8.8` — the second answers 429, so the forwarded header changed
 *   nothing.
 * - AC8 `concurrentSubmitsUnderLimitOneAdmitOneJob` — token submit limit
 *   1: two concurrent submits with the same token and different keys and
 *   phrases create exactly one job.
 * - AC9 `submitSlotFreesAfterOneHour` — the rolling hour: a check at T is
 *   allowed, at T+59m59s limited, at T+1h allowed.
 * - AC10 `generationAllowanceResetsOnTheNextUtcDay` — the UTC day: a check
 *   at 23:59:00Z is allowed, at 23:59:30Z limited, at the next day's
 *   00:00:00Z allowed.
 * - AC11 `defaultLimitsAreBound` — with no override the bound limits are
 *   30, 60, 10 and 20.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LookupRateLimitIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        /** A seed fixture, so a stored hit needs no provider and no quota at all. */
        private const val SEED_FIXTURE = "contract/fixtures/seed/dirty-laundry.json"

        /** The fake generation fixture: its canonical key holds no seed, so a miss generates. */
        private const val GENERATED_FIXTURE = "contract/fixtures/fake/make-mountain.json"

        private const val WAIT_MILLISECONDS = 30_000L
    }

    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    private val http: HttpClient get() = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    /**
     * A clean ledger, history, allowance and card library for every test:
     * the rate-limit counters are shared by address across the suite, so a
     * row left over from another test would be a false positive.
     */
    private fun clearLedgerHistoryAndCardLibrary(context: ConfigurableApplicationContext) {
        val jdbc = context.getBean(JdbcTemplate::class.java)
        jdbc.execute(
            "TRUNCATE TABLE lookup_jobs, lookup_job_events, lookup_history, generation_quota_reservations, " +
                "lookup_rate_limit_submit, lookup_rate_limit_generation RESTART IDENTITY CASCADE",
        )
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        context.getBean(SeedCards::class.java).seedAll()
    }

    private fun startApp(
        tokenSubmitLimit: Int = 1000,
        addressSubmitLimit: Int = 1000,
        tokenGenerationLimit: Int = 1000,
        addressGenerationLimit: Int = 1000,
    ): StartedApp {
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java).run(
            "--server.address=127.0.0.1",
            "--server.port=0",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            "--phrasematch.lookup.rate-limit.anonymous-submits-per-token-per-hour=$tokenSubmitLimit",
            "--phrasematch.lookup.rate-limit.anonymous-submits-per-address-per-hour=$addressSubmitLimit",
            "--phrasematch.lookup.rate-limit.anonymous-generations-per-token-per-day=$tokenGenerationLimit",
            "--phrasematch.lookup.rate-limit.anonymous-generations-per-address-per-day=$addressGenerationLimit",
        )
        startedApps += context
        val app = StartedApp(context, (context as ServletWebServerApplicationContext).webServer!!.port)
        clearLedgerHistoryAndCardLibrary(context)
        return app
    }

    // ─────────────────────────────────────────────────────────────────── AC1

    @Test
    fun secondSubmitWithTheSameTokenIsRateLimited() {
        val app = startApp(tokenSubmitLimit = 1)
        val token = deviceToken("ac1")
        val phrase = generatedPhrase()

        val first = submit(app, token, newKey(), phrase)
        assertEquals(201, first.status, "AC1: the first submit is admitted")
        assertEquals(1, countJobs(app), "AC1: one job row after the first submit")

        val second = submit(app, token, newKey(), phrase)
        assertEquals(429, second.status, "AC1: the second submit with the same token is refused")
        assertEquals("rate_limited", second.body.path("code").asText(), "AC1: §8's rate_limited")
        assertEquals("Too many lookups. Try again later.", second.body.path("message").asText(), "AC1: the fixed message")
        assertEquals(true, second.body.path("retryable").booleanValue(), "AC1: a rate limit is retryable")
        assertEquals(1, countJobs(app), "AC1: the refused submit created no second job")
    }

    // ─────────────────────────────────────────────────────────────────── AC2

    @Test
    fun secondTokenFromTheSameAddressIsRateLimited() {
        val app = startApp(addressSubmitLimit = 1)

        val first = submit(app, deviceToken("ac2-first"), newKey(), generatedPhrase())
        assertEquals(201, first.status, "AC2: the first token is admitted")

        val second = submit(app, deviceToken("ac2-second"), newKey(), generatedPhrase())
        assertEquals(429, second.status, "AC2: a second token from the same address is refused")
        assertEquals("rate_limited", second.body.path("code").asText(), "AC2: §8's rate_limited")
        assertEquals(1, countJobs(app), "AC2: the refused submit created no second job")
    }

    // ─────────────────────────────────────────────────────────────────── AC3

    @Test
    fun idempotentReplayDoesNotConsumeASecondSlot() {
        val app = startApp(tokenSubmitLimit = 1)
        val token = deviceToken("ac3")
        val key = newKey()
        val phrase = generatedPhrase()

        assertEquals(201, submit(app, token, key, phrase).status, "AC3: the first submit is admitted")
        val tokenSubject = tokenHex(token)
        assertEquals(1, submitCount(app, "token", tokenSubject), "AC3: one submit slot spent")

        val replay = submit(app, token, key, phrase)
        assertEquals(200, replay.status, "AC3: the same key and body replays")
        assertEquals(1, submitCount(app, "token", tokenSubject), "AC3: the replay spent no second slot")
        assertEquals(1, countJobs(app), "AC3: the replay created no second job")
    }

    // ─────────────────────────────────────────────────────────────────── AC4

    @Test
    fun storedHitDoesNotConsumeGenerationAllowance() {
        val app = startApp(tokenGenerationLimit = 1)
        val token = deviceToken("ac4")

        val stored = submit(app, token, newKey(), seedPhrase())
        assertEquals(201, stored.status, "AC4: the stored hit is admitted")
        val tokenSubject = tokenHex(token)
        assertEquals(0, generationCount(app, "token", tokenSubject), "AC4: a stored hit spends no generation allowance")

        val miss = submit(app, token, newKey(), generatedPhrase())
        assertEquals(201, miss.status, "AC4: the miss after the stored hit is admitted")
        assertEquals(2, countJobs(app), "AC4: both submits admitted a job")
    }

    // ─────────────────────────────────────────────────────────────────── AC5

    @Test
    fun generationMissOverLimitCreatesNoJob() {
        val app = startApp(tokenGenerationLimit = 1)
        val token = deviceToken("ac5")

        val first = submit(app, token, newKey(), generatedPhrase())
        assertEquals(201, first.status, "AC5: the first miss is admitted")

        val second = submit(app, token, newKey(), "другое выражение из мухи слона")
        assertEquals(429, second.status, "AC5: a different miss over the generation limit is refused")
        assertEquals("rate_limited", second.body.path("code").asText(), "AC5: §8's rate_limited")
        assertEquals(1, countJobs(app), "AC5: the refused miss created no second job")
    }

    // ─────────────────────────────────────────────────────────────────── AC6

    @Test
    fun signedInSubmitSkipsAnonymousLimits() {
        val app = startApp(tokenSubmitLimit = 1)
        val device = deviceToken("ac6")
        val account = createAccountSession(app, "gh399-ac6")

        val first = submit(app, device, newKey(), seedPhrase(), sessionCredential = account.credential)
        assertEquals(201, first.status, "AC6: the first signed-in submit is admitted")
        val second = submit(app, device, newKey(), generatedPhrase(), sessionCredential = account.credential)
        assertEquals(201, second.status, "AC6: the second signed-in submit skips the limit too")
        assertEquals(2, countJobs(app), "AC6: both signed-in submits admitted a job")
    }

    // ─────────────────────────────────────────────────────────────────── AC7

    @Test
    fun forwardedForDoesNotChangeTheAddressKey() {
        val app = startApp(addressSubmitLimit = 1)

        val first = submit(app, deviceToken("ac7-first"), newKey(), generatedPhrase(), forwardedFor = "8.8.8.8")
        assertEquals(201, first.status, "AC7: the first submit is admitted")
        val second = submit(app, deviceToken("ac7-second"), newKey(), generatedPhrase(), forwardedFor = "8.8.8.8")
        assertEquals(429, second.status, "AC7: the second submit from the same real address is refused despite the forwarded header")
        assertEquals("rate_limited", second.body.path("code").asText(), "AC7: §8's rate_limited")
        assertEquals(1, countJobs(app), "AC7: the refused submit created no second job")
    }

    // ─────────────────────────────────────────────────────────────────── AC8

    @Test
    fun concurrentSubmitsUnderLimitOneAdmitOneJob() {
        val app = startApp(tokenSubmitLimit = 1)
        val token = deviceToken("ac8")

        val gate = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf("фраза раз", "фраза два").map { phrase ->
                executor.submit<Response> {
                    gate.await(WAIT_MILLISECONDS, java.util.concurrent.TimeUnit.MILLISECONDS)
                    submit(app, token, newKey(), phrase)
                }
            }
            gate.countDown()
            val responses = futures.map { it.get(WAIT_MILLISECONDS, java.util.concurrent.TimeUnit.MILLISECONDS) }
            assertEquals(listOf(201, 429), responses.map { it.status }.sorted(), "AC8: exactly one of the concurrent submits is admitted")
            assertEquals(1, countJobs(app), "AC8: exactly one job exists")
        } finally {
            executor.shutdownNow()
        }
    }

    // ─────────────────────────────────────────────────────────────────── AC9

    @Test
    fun submitSlotFreesAfterOneHour() {
        val app = startApp(tokenSubmitLimit = 1, addressSubmitLimit = 1000)
        val rateLimit = app.context.getBean(JooqLookupRateLimit::class.java)
        val digest = ByteArray(32) { 7 }
        val t = Instant.parse("2026-12-28T10:00:00Z")

        assertEquals(RateLimitDecision.Allowed, rateLimit.checkSubmit(digest, "127.0.0.1", t), "AC9: the first check at T is allowed")
        assertEquals(RateLimitDecision.Limited, rateLimit.checkSubmit(digest, "127.0.0.1", t.plusSeconds(59 * 60 + 59)), "AC9: one minute short of the hour the slot is still spent")
        assertEquals(RateLimitDecision.Allowed, rateLimit.checkSubmit(digest, "127.0.0.1", t.plusSeconds(3600)), "AC9: at exactly one hour the slot has freed")
    }

    // ────────────────────────────────────────────────────────────────── AC10

    @Test
    fun generationAllowanceResetsOnTheNextUtcDay() {
        val app = startApp(tokenGenerationLimit = 1, addressGenerationLimit = 1000)
        val rateLimit = app.context.getBean(JooqLookupRateLimit::class.java)
        val digest = ByteArray(32) { 9 }

        assertEquals(RateLimitDecision.Allowed, rateLimit.checkGeneration(digest, "127.0.0.1", Instant.parse("2026-12-28T23:59:00Z")), "AC10: the first check of the day is allowed")
        assertEquals(RateLimitDecision.Limited, rateLimit.checkGeneration(digest, "127.0.0.1", Instant.parse("2026-12-28T23:59:30Z")), "AC10: the second check on the same UTC day is limited")
        assertEquals(RateLimitDecision.Allowed, rateLimit.checkGeneration(digest, "127.0.0.1", Instant.parse("2026-12-29T00:00:00Z")), "AC10: the allowance resets on the next UTC day")
    }

    // ────────────────────────────────────────────────────────────────── AC11

    @Test
    fun defaultLimitsAreBound() {
        // No rate-limit overrides: the bound properties take their defaults,
        // the owner's settled numbers.
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java).run(
            "--server.address=127.0.0.1",
            "--server.port=0",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
        )
        startedApps += context
        val properties = context.getBean(LookupRateLimitProperties::class.java)
        assertEquals(30, properties.anonymousSubmitsPerTokenPerHour, "AC11: the default token submit limit")
        assertEquals(60, properties.anonymousSubmitsPerAddressPerHour, "AC11: the default address submit limit")
        assertEquals(10, properties.anonymousGenerationsPerTokenPerDay, "AC11: the default token generation limit")
        assertEquals(20, properties.anonymousGenerationsPerAddressPerDay, "AC11: the default address generation limit")
    }

    // ─────────────────────────────────────────────────────────────── harness

    private data class StartedApp(val context: ConfigurableApplicationContext, val port: Int)

    private fun deviceToken(scenario: String): String = "gh399-$scenario-token"

    private fun newKey(): String = "gh399-" + UUID.randomUUID()

    private fun generatedPhrase(): String = contentOf(GENERATED_FIXTURE).source.phrase

    private fun seedPhrase(): String = contentOf(SEED_FIXTURE).source.phrase

    private fun lookupBody(phrase: String): String =
        """{"phrase":${DomainJson.mapper.writeValueAsString(phrase)},"sourceLanguage":"ru","targetLanguages":["de","en"]}"""

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(fixtureText(fixturePath), CardContent::class.java)

    private fun fixtureText(fixturePath: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(fixturePath)) {
            "$fixturePath is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun submit(
        app: StartedApp,
        token: String,
        key: String,
        phrase: String,
        sessionCredential: String? = null,
        forwardedFor: String? = null,
    ): Response {
        val builder = HttpRequest.newBuilder(uri(app.port, "/api/v1/lookup-jobs"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $token")
            .header("Idempotency-Key", key)
            .POST(HttpRequest.BodyPublishers.ofString(lookupBody(phrase), StandardCharsets.UTF_8))
        sessionCredential?.let { builder.header("X-Session-Credential", it) }
        forwardedFor?.let { builder.header("X-Forwarded-For", it) }
        return send(builder.build())
    }

    private fun uri(port: Int, path: String): URI = URI.create("http://127.0.0.1:$port$path")

    private fun send(request: HttpRequest): Response {
        val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val body = String(response.body(), StandardCharsets.UTF_8)
        return Response(
            response.statusCode(),
            if (body.isEmpty()) DomainJson.mapper.createObjectNode() else DomainJson.readDocument(body),
        )
    }

    private fun jdbc(app: StartedApp): JdbcTemplate = app.context.getBean(JdbcTemplate::class.java)

    private fun countJobs(app: StartedApp): Int =
        checkNotNull(jdbc(app).queryForObject("SELECT count(*) FROM lookup_jobs", Int::class.java))

    private fun submitCount(app: StartedApp, scope: String, subject: String): Int =
        checkNotNull(
            jdbc(app).queryForObject(
                "SELECT count(*) FROM lookup_rate_limit_submit WHERE scope = ? AND subject = ?",
                Int::class.java,
                scope,
                subject,
            ),
        )

    private fun generationCount(app: StartedApp, scope: String, subject: String): Int =
        checkNotNull(
            jdbc(app).queryForObject(
                "SELECT coalesce(sum(count), 0)::int FROM lookup_rate_limit_generation WHERE scope = ? AND subject = ?",
                Int::class.java,
                scope,
                subject,
            ),
        )

    /** The rate-limit token subject: the lowercase hex of the token's SHA-256 digest. */
    private fun tokenHex(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }

    /**
     * One account session, written the way the sign-in exchange leaves it: a
     * `google_accounts` row for a fresh principal and a current
     * `anonymous_sessions` row naming that principal, with the credential
     * stored as the SHA-256 verifier [SessionService.resolve] probes.
     */
    private fun createAccountSession(app: StartedApp, scenario: String): AccountSession {
        val principalId = UUID.randomUUID()
        val credential = SessionService.newCredential()
        jdbc(app).update(
            "INSERT INTO google_accounts (principal_id, provider_subject, email, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
            principalId,
            "gh399-$scenario-subject",
            "$scenario@example.com",
        )
        jdbc(app).update(
            "INSERT INTO anonymous_sessions (id, principal_id, credential_verifier, created_at, expires_at) " +
                "VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + interval '1 day')",
            UUID.randomUUID(),
            principalId,
            SessionService.verifierOf(credential),
        )
        return AccountSession(principalId, credential)
    }

    private data class AccountSession(val principalId: UUID, val credential: String)

    private data class Response(val status: Int, val body: JsonNode)
}
