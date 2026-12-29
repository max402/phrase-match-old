package app.phrasematch.http

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.identity.SessionService
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import app.phrasematch.storage.SeedCards
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import org.junit.jupiter.api.AfterEach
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

/**
 * #309: anonymous lookups are rate-limited by device token and by client
 * address, and a signed-in writer is not — every case below is one or more real
 * HTTP requests against the production application on a real Tomcat and the
 * pinned Testcontainers PostgreSQL of #146, set up as
 * [LookupJobAccountIntegrationTest] sets itself up: Flyway migrates the
 * container (including V19's two ledgers), [SeedCards] seeds it, and each
 * criterion is met by a request the container answered and a ledger row read
 * back from the container, not by a call into the controller.
 *
 * **Each test runs the limits it names.** The four settings are bound once at
 * startup, so every test starts its own application against the one container
 * with the allowances the criterion needs — the owner's "tests inject limit 1"
 * answer — and closes it again. A test's device tokens are unique to it and the
 * two ledgers are truncated before it, so no row another test left behind can
 * be read as its allowance.
 *
 * What each test proves, against the ticket's criteria:
 *
 * - AC1 `secondSubmitWithTheSameTokenIsRateLimited` — one anonymous submit per
 *   device token per hour: the second submit with that token answers `429
 *   rate_limited`, retryable, and no second job row exists.
 * - AC2 `secondTokenFromTheSameAddressIsRateLimited` — one anonymous submit per
 *   client address per hour: a second, freshly minted device token from the
 *   same address is refused, which is the whole reason the address scope
 *   exists.
 * - AC3 `idempotentReplayDoesNotConsumeASecondSlot` — a replay of a bound
 *   `Idempotency-Key` answers `200` under a limit of 1, and the ledger still
 *   holds exactly one counted submit: a replay costs the caller nothing.
 * - AC4 `storedHitDoesNotConsumeGenerationAllowance` — a submit answered from a
 *   stored card spends no generation, so a following miss is admitted too under
 *   a generation limit of 1.
 * - AC5 `generationMissOverLimitCreatesNoJob` — a second anonymous miss for a
 *   different phrase answers `429 rate_limited` and creates no second job.
 * - AC6 `signedInSubmitSkipsAnonymousLimits` — two submits carrying a valid
 *   account `X-Session-Credential` are both admitted under a token limit of 1
 *   (the owner's Q2 B: an account keeps only #154's quota).
 * - AC7 `forwardedForDoesNotChangeTheAddressKey` — `X-Forwarded-For: 8.8.8.8`
 *   changes nothing: both submits are counted against the address the container
 *   reports, so the second is refused, and no ledger row is keyed by the header.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LookupRateLimitIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        /** The seed fixture whose phrase is a stored hit, so no provider is reached. */
        private const val STORED_HIT_FIXTURE = "contract/fixtures/seed/tighten-screws.json"

        /** A phrase no stored card answers, so a submit of it is a generation. */
        private const val MISS_PHRASE = "делать из мухи слона"

        /** Another miss, distinct from [MISS_PHRASE], so it names another canonical key. */
        private const val OTHER_MISS_PHRASE = "бить баклуши"
    }

    private lateinit var application: ConfigurableApplicationContext
    private lateinit var http: HttpClient

    private val jdbc: JdbcTemplate get() = application.getBean(JdbcTemplate::class.java)
    private val seedCards: SeedCards get() = application.getBean(SeedCards::class.java)

    @AfterEach
    fun closeProductionApplication() {
        if (::application.isInitialized) {
            application.close()
        }
    }

    // ─────────────────────────────────────────────── AC1: the token's own budget

    /**
     * AC1 and the ticket's first example: with one anonymous submit allowed per
     * device token per hour, a second submit from that token is `429
     * rate_limited` — retryable, because the refusal is a window and not a
     * verdict about the request — and it created no second job.
     *
     * The refusal is also visible in the ledger: the first submit charged one
     * row to the token and one to the address, and the refused one charged
     * neither, so a refusal consumes no allowance of either kind.
     */
    @Test
    fun secondSubmitWithTheSameTokenIsRateLimited() {
        val started = startAppWithLimits(submitsPerTokenPerHour = 1)
        val device = deviceToken("ac1")

        val first = submit(device, newKey(), seedPhrase(), started.port)
        assertEquals(201, first.status, "AC1: the first anonymous submit of the hour is admitted")

        // A miss rather than the stored hit, so no other §3 rule — an active job
        // for one canonical key, above all — can be the answer this is.
        val second = submit(device, newKey(), MISS_PHRASE, started.port)
        assertEquals(429, second.status, "AC1: the second submit from the same token is refused")
        assertRateLimitedEnvelope(second, "AC1")

        assertEquals(1, countJobs(), "AC1: the refusal created no second job")
        assertEquals(1, countedSubmits(SCOPE_TOKEN, tokenSubject(device)), "AC1: the refused submit consumed no token slot")
        assertEquals(1, countedSubmits(SCOPE_ADDRESS, LOOPBACK), "AC1: and no address slot either")
        assertEquals(0, generationCount(SCOPE_TOKEN, tokenSubject(device)), "AC1: the submit limit answers before any generation is asked for")
    }

    // ───────────────────────────────────────────── AC2: minting a token buys nothing

    /**
     * AC2 and the ticket's second example: with one anonymous submit allowed
     * per client address per hour, a second submission from a *freshly minted*
     * device token — a token the ledger has never seen — is refused, because
     * device tokens are free to make and the address is the budget that holds.
     */
    @Test
    fun secondTokenFromTheSameAddressIsRateLimited() {
        val started = startAppWithLimits(submitsPerAddressPerHour = 1)

        val first = submit(deviceToken("ac2-first"), newKey(), seedPhrase(), started.port)
        assertEquals(201, first.status, "AC2: the first submit of the hour is admitted")

        val secondToken = deviceToken("ac2-second")
        val second = submit(secondToken, newKey(), MISS_PHRASE, started.port)
        assertEquals(429, second.status, "AC2: a fresh token from the same address is refused")
        assertRateLimitedEnvelope(second, "AC2")

        assertEquals(1, countJobs(), "AC2: the refusal created no second job")
        assertEquals(
            0,
            countedSubmits(SCOPE_TOKEN, tokenSubject(secondToken)),
            "AC2: the refused token was never charged, so its own budget is untouched",
        )
    }

    // ────────────────────────────────────────────────── AC3: a replay is not a submit

    /**
     * AC3 and the ticket's third example: an idempotent replay of a bound
     * `Idempotency-Key` answers `200` even under a token limit of 1, because a
     * replay creates no job and reaches no provider and so spends no second
     * unit of the caller's allowance. The ledger proves it: after the replay the
     * token still holds exactly one counted submit.
     */
    @Test
    fun idempotentReplayDoesNotConsumeASecondSlot() {
        val started = startAppWithLimits(submitsPerTokenPerHour = 1)
        val device = deviceToken("ac3")
        val key = newKey()

        val first = submit(device, key, seedPhrase(), started.port)
        assertEquals(201, first.status, "AC3: the first submit is admitted and spends the token's whole allowance")
        assertEquals(1, countedSubmits(SCOPE_TOKEN, tokenSubject(device)), "AC3: and is counted once")

        val replay = submit(device, key, seedPhrase(), started.port)
        assertEquals(200, replay.status, "AC3: the replay of a bound key answers 200 under a limit of 1")
        assertEquals(
            first.body.path("jobId").asText(),
            replay.body.path("jobId").asText(),
            "AC3: and names the job the first submit created",
        )

        assertEquals(1, countedSubmits(SCOPE_TOKEN, tokenSubject(device)), "AC3: the replay consumed no second slot")
        assertEquals(1, countJobs(), "AC3: and admitted no second job")
    }

    // ──────────────────────────────────────────── AC4: a stored hit costs nothing

    /**
     * AC4 and the ticket's fourth example: a submit whose canonical lookup key
     * holds a stored card never reaches a provider, so it spends no generation.
     * Under a generation limit of 1 the stored hit and a following miss are both
     * admitted — the miss is the one generation the allowance holds.
     */
    @Test
    fun storedHitDoesNotConsumeGenerationAllowance() {
        val started = startAppWithLimits(generationsPerTokenPerDay = 1)
        val device = deviceToken("ac4")

        // The phrase must really be a stored hit, or the case below would be
        // two misses and would prove nothing about a stored card.
        assertEquals(
            1,
            storedCardRows(seedPhrase()),
            "AC4: the fixture's phrase is stored under its canonical key, so the route reads a card for it",
        )

        val storedHit = submit(device, newKey(), seedPhrase(), started.port)
        assertEquals(201, storedHit.status, "AC4: the stored hit is admitted")
        assertEquals(0, generationCount(SCOPE_TOKEN, tokenSubject(device)), "AC4: and spent no generation")

        val miss = submit(device, newKey(), MISS_PHRASE, started.port)
        assertEquals(201, miss.status, "AC4: the miss after it is admitted too — the allowance was never spent")
        assertEquals(1, generationCount(SCOPE_TOKEN, tokenSubject(device)), "AC4: the miss is the one generation charged")
        assertEquals(2, countJobs(), "AC4: both submits created their own job")
    }

    // ───────────────────────────────────────────── AC5: the generation's own budget

    /**
     * AC5 and the ticket's fifth example: the generation allowance is spent by
     * misses, so a second anonymous miss for a different phrase — a different
     * canonical key, so `lookup_in_progress` cannot be the answer — is `429
     * rate_limited` and creates no second job.
     */
    @Test
    fun generationMissOverLimitCreatesNoJob() {
        val started = startAppWithLimits(generationsPerTokenPerDay = 1)
        val device = deviceToken("ac5")

        val first = submit(device, newKey(), MISS_PHRASE, started.port)
        assertEquals(201, first.status, "AC5: the first anonymous miss is admitted")
        assertEquals(1, generationCount(SCOPE_TOKEN, tokenSubject(device)), "AC5: and charged the day's one generation")

        val second = submit(device, newKey(), OTHER_MISS_PHRASE, started.port)
        assertEquals(429, second.status, "AC5: the second anonymous miss is refused")
        assertRateLimitedEnvelope(second, "AC5")

        assertEquals(1, countJobs(), "AC5: the refusal created no second job")
        assertEquals(1, generationCount(SCOPE_TOKEN, tokenSubject(device)), "AC5: and charged no second generation")
    }

    // ───────────────────────────────────────── AC6: an account is not rate limited

    /**
     * AC6 and the owner's Q2 B on #309: a signed-in writer skips every limit
     * this ticket adds and keeps only #154's per-job generation quota. Two
     * submits under one device token with a token limit of 1 are both `201`,
     * because neither is an anonymous submit — and neither is counted, so the
     * anonymous ledger stays empty for an account's whole allowance.
     */
    @Test
    fun signedInSubmitSkipsAnonymousLimits() {
        val started = startAppWithLimits(submitsPerTokenPerHour = 1)
        val device = deviceToken("ac6")
        val account = createAccountSession("ac6")

        val first = submit(device, newKey(), seedPhrase(), started.port, sessionCredential = account.credential)
        assertEquals(201, first.status, "AC6: the signed-in submit is admitted under a token limit of 1")

        // A different phrase, so the second submit is not refused by §3's
        // `lookup_in_progress` for the first one's canonical key: the only rule
        // that could refuse it is a #309 limit, and there is none for an account.
        val second = submit(device, newKey(), MISS_PHRASE, started.port, sessionCredential = account.credential)
        assertEquals(201, second.status, "AC6: and so is the second one")
        assertEquals(2, countJobs(), "AC6: both created their own job")

        assertEquals(0, countedSubmits(SCOPE_TOKEN, tokenSubject(device)), "AC6: no anonymous submit was counted")
        assertEquals(0, generationCount(SCOPE_TOKEN, tokenSubject(device)), "AC6: and no anonymous generation either")
    }

    // ─────────────────────────────────────────── AC7: the address the server sees

    /**
     * AC7 and the ticket's last example: `X-Forwarded-For` is a header the
     * caller writes, so the ledger counts the address the servlet container
     * reports. Two anonymous submits from different tokens carrying
     * `X-Forwarded-For: 8.8.8.8` under an address limit of 1 still share the
     * loopback budget — the second is refused, and no row is keyed by the
     * address the header claimed.
     */
    @Test
    fun forwardedForDoesNotChangeTheAddressKey() {
        val started = startAppWithLimits(submitsPerAddressPerHour = 1)

        val first = submit(deviceToken("ac7-first"), newKey(), seedPhrase(), started.port, forwardedFor = "8.8.8.8")
        assertEquals(201, first.status, "AC7: the first submit is admitted")

        val second = submit(deviceToken("ac7-second"), newKey(), MISS_PHRASE, started.port, forwardedFor = "8.8.8.8")
        assertEquals(429, second.status, "AC7: the second submit shares the address the container reported")
        assertRateLimitedEnvelope(second, "AC7")

        assertEquals(1, countJobs(), "AC7: the refusal created no second job")
        assertEquals(
            0,
            countedSubmits(SCOPE_ADDRESS, FORWARDED_FOR),
            "AC7: X-Forwarded-For is never the address subject",
        )
        assertEquals(1, countedSubmits(SCOPE_ADDRESS, LOOPBACK), "AC7: the container's own address is")
    }

    // ───────────────────────────────────────────────────────────────── harness

    /** The two scope spellings the V19 ledgers use. */
    private val SCOPE_TOKEN = "token"
    private val SCOPE_ADDRESS = "address"

    /** The address the container reports for a loopback test client. */
    private val LOOPBACK = "127.0.0.1"

    /** The address [forwardedFor] sends, which must never become a subject. */
    private val FORWARDED_FOR = "8.8.8.8"

    /**
     * Starts the production application against the test container on an
     * ephemeral port with the four #309 allowances given the way a deployment
     * gives them: command-line arguments, which outrank the packaged
     * `application.yml`. The settings are bound once at startup, so a restart
     * is the only way a test can set them — and it is why every test gets its
     * own application.
     *
     * Both #309 ledgers and the job ledger are emptied before the first request
     * and the seed library is loaded back, so a count read below is this test's
     * own usage and nothing another test left behind.
     */
    private fun startAppWithLimits(
        submitsPerTokenPerHour: Int = 30,
        submitsPerAddressPerHour: Int = 60,
        generationsPerTokenPerDay: Int = 10,
        generationsPerAddressPerDay: Int = 20,
    ): StartedApp {
        if (::application.isInitialized) {
            application.close()
        }
        application = SpringApplicationBuilder(PhraseMatchApplication::class.java)
            .run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
                "--phrasematch.lookup.rate-limit.anonymous-submits-per-token-per-hour=$submitsPerTokenPerHour",
                "--phrasematch.lookup.rate-limit.anonymous-submits-per-address-per-hour=$submitsPerAddressPerHour",
                "--phrasematch.lookup.rate-limit.anonymous-generations-per-token-per-day=$generationsPerTokenPerDay",
                "--phrasematch.lookup.rate-limit.anonymous-generations-per-address-per-day=$generationsPerAddressPerDay",
            )
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

        jdbc.execute("TRUNCATE TABLE lookup_rate_limit_submit, lookup_rate_limit_generation RESTART IDENTITY")
        jdbc.execute(
            "TRUNCATE TABLE lookup_jobs, lookup_job_events, lookup_history, generation_quota_reservations RESTART IDENTITY CASCADE",
        )
        // CASCADE takes the derived card tables with the document rows, so the
        // stored hit of AC4 and AC5 is seeded back in.
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        seedCards.seedAll()

        return StartedApp((application as ServletWebServerApplicationContext).webServer!!.port)
    }

    private class StartedApp(val port: Int)

    /** The device token this suite uses for one scenario: unique per scenario, so subjects never collide. */
    private fun deviceToken(scenario: String): String = "gh309-$scenario-token"

    /** A fresh idempotency key: §3 requires a caller-chosen string, and byte-exact reuse is the point. */
    private fun newKey(): String = "gh309-" + UUID.randomUUID()

    /** The phrase a stored card answers, read from the seed fixture rather than typed twice. */
    private fun seedPhrase(): String = contentOf(STORED_HIT_FIXTURE).source.phrase

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(fixtureText(fixturePath), CardContent::class.java)

    private fun fixtureText(fixturePath: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(fixturePath)) {
            "$fixturePath is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    /**
     * One account session, written the way the sign-in exchange leaves it: a
     * `google_accounts` row for a fresh principal and a current
     * `anonymous_sessions` row naming that principal, with the credential
     * stored as the SHA-256 verifier [SessionService.resolve] probes. That row
     * in `google_accounts` is what makes the principal an account, which is the
     * only thing this route's account check asks.
     */
    private fun createAccountSession(scenario: String): AccountSession {
        val principalId = UUID.randomUUID()
        val credential = SessionService.newCredential()
        jdbc.update(
            "INSERT INTO google_accounts (principal_id, provider_subject, email, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
            principalId,
            "gh309-$scenario-subject",
            "$scenario@example.com",
        )
        jdbc.update(
            "INSERT INTO anonymous_sessions (id, principal_id, credential_verifier, created_at, expires_at) " +
                "VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + interval '1 day')",
            UUID.randomUUID(),
            principalId,
            SessionService.verifierOf(credential),
        )
        return AccountSession(principalId, credential)
    }

    private data class AccountSession(val principalId: UUID, val credential: String)

    private fun lookupBody(phrase: String): String =
        """{"phrase":${DomainJson.mapper.writeValueAsString(phrase)},"sourceLanguage":"ru","targetLanguages":["de","en"]}"""

    /** `POST /api/v1/lookup-jobs` with the device token, an optional account credential and an optional forwarded address. */
    private fun submit(
        token: String,
        key: String,
        phrase: String,
        targetPort: Int,
        sessionCredential: String? = null,
        forwardedFor: String? = null,
    ): Response {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$targetPort/api/v1/lookup-jobs"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $token")
            .header("Idempotency-Key", key)
            .POST(HttpRequest.BodyPublishers.ofString(lookupBody(phrase), StandardCharsets.UTF_8))
        sessionCredential?.let { builder.header("X-Session-Credential", it) }
        forwardedFor?.let { builder.header("X-Forwarded-For", it) }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
        val body = String(response.body(), StandardCharsets.UTF_8)
        return Response(
            response.statusCode(),
            if (body.isEmpty()) DomainJson.mapper.createObjectNode() else DomainJson.readDocument(body),
        )
    }

    /** §8's `429 rate_limited` envelope, exactly as the ticket fixes it. */
    private fun assertRateLimitedEnvelope(response: Response, ac: String) {
        assertEquals("rate_limited", response.body.path("code").asText(), "$ac: the refusal carries §8's rate_limited code")
        assertEquals("Too many lookups. Try again later.", response.body.path("message").asText(), "$ac: with §8's fixed message")
        assertEquals(true, response.body.path("retryable").asBoolean(), "$ac: and retryable true")
    }

    // ─── what the two ledgers hold, read through JDBC rather than through a seam

    private fun countJobs(): Int = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM lookup_jobs", Int::class.java))

    /** How many card rows [phrase] names under the canonical key the route reads. */
    private fun storedCardRows(phrase: String): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM card_documents WHERE source_language = 'ru' AND normalized_phrase = ?",
                Int::class.java,
                PhraseNormalization.normalize(phrase),
            ),
        )

    /** How many submits the [scope]/[subject] ledger has counted in the current window. */
    private fun countedSubmits(scope: String, subject: String): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM lookup_rate_limit_submit WHERE scope = ? AND subject = ?",
                Int::class.java,
                scope,
                subject,
            ),
        )

    /**
     * The [scope]/[subject] generation counter for the UTC day, or 0 when it
     * holds no row. The day is computed here rather than with the database's
     * `CURRENT_DATE` so the read asks for the day the store charges, whichever
     * timezone the container's session runs in.
     */
    private fun generationCount(scope: String, subject: String): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT coalesce(sum(count), 0)::int FROM lookup_rate_limit_generation " +
                    "WHERE scope = ? AND subject = ? AND utc_date = ?",
                Int::class.java,
                scope,
                subject,
                LocalDate.now(ZoneOffset.UTC),
            ),
        )

    /** The subject the ledger counts [token] under: the SHA-256 digest the route hands the store. */
    private fun tokenSubject(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(StandardCharsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte) }

    private data class Response(val status: Int, val body: JsonNode)
}