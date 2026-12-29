package app.phrasematch.http

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.SessionService
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import app.phrasematch.storage.SeedCards
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #399's history rows for refused submits (#317, #318) on real PostgreSQL:
 * every refused submit that carries a phrase and a device token earns one
 * `lookup_history` row with a null card and the refusal's outcome, while
 * the refusals before the body can be read — no token, a non-JSON media
 * type, an empty or over-long phrase — earn none.
 *
 * - AC13 `emptyPhraseWritesNoHistoryAndNoJob` — `""` answers 400 and the
 *   ledger and history stay empty.
 * - AC14 `overlongPhraseWritesNoHistory` — 161 code points answers 400
 *   with no history row.
 * - AC15 `missingTokenWritesNoHistory` — no `Authorization` answers 401
 *   `job_unauthorized` with no history row.
 * - AC16 `unsupportedMediaTypeWritesNoHistory` — `text/plain` answers 415
 *   with no history row.
 * - AC17 `rateLimitedSubmitWritesHistory` — over the token limit the 429
 *   writes one `rate_limited` row, card_id null, owned by the token's
 *   device owner in both columns.
 * - AC18 `unsupportedLanguageWritesHistory` — `sourceLanguage: "de"`
 *   writes one `invalid_request` row keeping `"de"` as source_language.
 * - AC19 `missingKeyWritesHistory` — no `Idempotency-Key` writes one
 *   `missing_idempotency_key` row.
 * - AC20 `badSessionCredentialWritesDeviceHistory` — an unknown
 *   `X-Session-Credential` writes one device-owned `unauthorized` row.
 * - AC21 `signedInRefusalIsOwnedByTheAccount` — a refusal with a valid
 *   account credential writes the row under the account, device_owner_id
 *   null.
 * - AC22 `idempotencyConflictWritesHistory` — a spent key with a different
 *   request writes one `idempotency_conflict` row for the second phrase.
 * - AC23 `lookupInProgressWritesHistory` — a second submit for a phrase
 *   with an active job writes one `lookup_in_progress` row.
 * - AC24 `storageFailureWritesHistory` — a failing `lookup_jobs` insert
 *   answers 503 and writes one `storage_failure` row.
 * - AC25 `failedHistoryWriteKeepsTheOriginalResponse` — a failing
 *   `lookup_history` insert still answers the original 400.
 * - AC26 `replayWritesNoHistory` — replaying a bound key writes no second
 *   history row.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LookupAttemptHistoryIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        /** A seed fixture, so a stored hit needs no provider and no quota at all. */
        private const val SEED_FIXTURE = "contract/fixtures/seed/dirty-laundry.json"

        /** The fake generation fixture: its canonical key holds no seed, so a miss generates. */
        private const val GENERATED_FIXTURE = "contract/fixtures/fake/make-mountain.json"
    }

    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    private val http: HttpClient get() = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    /**
     * A clean ledger, history, allowance, accounts and card library for
     * every test, then the seed fixtures — started with the token submit
     * limit the test needs, because the rate-limit rows are shared by
     * address across the suite.
     */
    private fun startApp(tokenSubmitLimit: Int = 1000): StartedApp {
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java).run(
            "--server.address=127.0.0.1",
            "--server.port=0",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            "--phrasematch.lookup.rate-limit.anonymous-submits-per-token-per-hour=$tokenSubmitLimit",
            "--phrasematch.lookup.rate-limit.anonymous-submits-per-address-per-hour=1000",
            "--phrasematch.lookup.rate-limit.anonymous-generations-per-token-per-day=1000",
            "--phrasematch.lookup.rate-limit.anonymous-generations-per-address-per-day=1000",
        )
        startedApps += context
        val app = StartedApp(context, (context as ServletWebServerApplicationContext).webServer!!.port)
        val jdbc = app.context.getBean(JdbcTemplate::class.java)
        jdbc.execute(
            "TRUNCATE TABLE lookup_jobs, lookup_job_events, lookup_history, generation_quota_reservations, " +
                "lookup_rate_limit_submit, lookup_rate_limit_generation, google_accounts, anonymous_sessions " +
                "RESTART IDENTITY CASCADE",
        )
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        app.context.getBean(SeedCards::class.java).seedAll()
        return app
    }

    private fun jdbcOf(app: StartedApp): JdbcTemplate = app.context.getBean(JdbcTemplate::class.java)

    // ────────────────────────────────────────────────────────────────── AC13

    @Test
    fun emptyPhraseWritesNoHistoryAndNoJob() {
        val app = startApp()
        val response = submit(app, deviceToken("ac13"), newKey(), "")
        assertEquals(400, response.status, "AC13: an empty phrase is a held 400")
        assertEquals("invalid_request", response.body.path("code").asText(), "AC13: §8's invalid_request")
        assertEquals(0, countJobs(app), "AC13: the refusal admitted no job")
        assertEquals(0, historyRows(app).size, "AC13: an empty phrase writes no history row")
    }

    // ────────────────────────────────────────────────────────────────── AC14

    @Test
    fun overlongPhraseWritesNoHistory() {
        val app = startApp()
        val response = submit(app, deviceToken("ac14"), newKey(), "а".repeat(161))
        assertEquals(400, response.status, "AC14: 161 code points is a held 400")
        assertEquals("invalid_request", response.body.path("code").asText(), "AC14: §8's invalid_request")
        assertEquals(0, countJobs(app), "AC14: the refusal admitted no job")
        assertEquals(0, historyRows(app).size, "AC14: an over-long phrase writes no history row")
    }

    // ────────────────────────────────────────────────────────────────── AC15

    @Test
    fun missingTokenWritesNoHistory() {
        val app = startApp()
        val response = post(app, token = null, key = newKey(), body = lookupBody(generatedPhrase()))
        assertEquals(401, response.status, "AC15: no token is a refusal before anything else")
        assertEquals("job_unauthorized", response.body.path("code").asText(), "AC15: §8's job_unauthorized")
        assertEquals(0, countJobs(app), "AC15: the refusal admitted no job")
        assertEquals(0, historyRows(app).size, "AC15: job_unauthorized writes no history row")
    }

    // ────────────────────────────────────────────────────────────────── AC16

    @Test
    fun unsupportedMediaTypeWritesNoHistory() {
        val app = startApp()
        val response = post(
            app,
            token = deviceToken("ac16"),
            key = newKey(),
            body = lookupBody(generatedPhrase()),
            contentType = "text/plain",
        )
        assertEquals(415, response.status, "AC16: a non-JSON media type is refused before the body is read")
        assertEquals(0, countJobs(app), "AC16: the refusal admitted no job")
        assertEquals(0, historyRows(app).size, "AC16: a 415 writes no history row")
    }

    // ────────────────────────────────────────────────────────────────── AC17

    @Test
    fun rateLimitedSubmitWritesHistory() {
        val app = startApp(tokenSubmitLimit = 1)
        val token = deviceToken("ac17")
        val phrase = generatedPhrase()
        assertEquals(201, submit(app, token, newKey(), phrase).status, "AC17: the first submit is admitted")

        val second = submit(app, token, newKey(), phrase)
        assertEquals(429, second.status, "AC17: the second submit is over the limit")
        assertEquals("rate_limited", second.body.path("code").asText(), "AC17: §8's rate_limited")
        assertEquals(1, countJobs(app), "AC17: the refused submit created no second job")

        val rows = historyRows(app)
        assertEquals(1, rows.size, "AC17: the 429 writes one history row")
        val row = rows.single()
        assertEquals(phrase, row.phrase, "AC17: the row carries the refused phrase")
        assertNull(row.cardId, "AC17: the row's card_id is null")
        assertEquals("rate_limited", row.outcome, "AC17: the row's outcome is the refusal's code")
        val owner = DeviceTokenOwner.of(token).value.toString()
        assertEquals(owner, row.principalId, "AC17: principal_id is the device owner")
        assertEquals(owner, row.deviceOwnerId, "AC17: device_owner_id is the device owner")
    }

    // ────────────────────────────────────────────────────────────────── AC18

    @Test
    fun unsupportedLanguageWritesHistory() {
        val app = startApp()
        val response = post(
            app,
            token = deviceToken("ac18"),
            key = newKey(),
            body = lookupBody(generatedPhrase(), sourceLanguage = "de"),
        )
        assertEquals(400, response.status, "AC18: an unsupported source language is a held 400")
        assertEquals("invalid_request", response.body.path("code").asText(), "AC18: §8's invalid_request")
        assertEquals(0, countJobs(app), "AC18: the refusal admitted no job")

        val rows = historyRows(app)
        assertEquals(1, rows.size, "AC18: the refusal writes one history row")
        val row = rows.single()
        assertEquals(generatedPhrase(), row.phrase, "AC18: the row carries the refused phrase")
        assertNull(row.cardId, "AC18: the row's card_id is null")
        assertEquals("de", row.sourceLanguage, "AC18: the row keeps the unsupported source language")
        assertEquals("invalid_request", row.outcome, "AC18: the row's outcome is the refusal's code")
    }

    // ────────────────────────────────────────────────────────────────── AC19

    @Test
    fun missingKeyWritesHistory() {
        val app = startApp()
        val response = post(app, token = deviceToken("ac19"), key = null, body = lookupBody(generatedPhrase()))
        assertEquals(400, response.status, "AC19: no Idempotency-Key is a held 400")
        assertEquals("missing_idempotency_key", response.body.path("code").asText(), "AC19: §8's missing_idempotency_key")
        assertEquals(0, countJobs(app), "AC19: the refusal admitted no job")

        val rows = historyRows(app)
        assertEquals(1, rows.size, "AC19: the refusal writes one history row")
        val row = rows.single()
        assertNull(row.cardId, "AC19: the row's card_id is null")
        assertEquals("missing_idempotency_key", row.outcome, "AC19: the row's outcome is the refusal's code")
    }

    // ────────────────────────────────────────────────────────────────── AC20

    @Test
    fun badSessionCredentialWritesDeviceHistory() {
        val app = startApp()
        val token = deviceToken("ac20")
        val response = submit(
            app,
            token,
            newKey(),
            generatedPhrase(),
            sessionCredential = "not-a-real-credential",
        )
        assertEquals(401, response.status, "AC20: an unknown session credential is refused")
        assertEquals("unauthorized", response.body.path("code").asText(), "AC20: §8's unauthorized")
        assertEquals(0, countJobs(app), "AC20: the refusal admitted no job")

        val rows = historyRows(app)
        assertEquals(1, rows.size, "AC20: the refusal writes one history row")
        val row = rows.single()
        assertEquals(generatedPhrase(), row.phrase, "AC20: the row carries the refused phrase")
        assertNull(row.cardId, "AC20: the row's card_id is null")
        assertEquals("unauthorized", row.outcome, "AC20: the row's outcome is the refusal's code")
        val owner = DeviceTokenOwner.of(token).value.toString()
        assertEquals(owner, row.principalId, "AC20: principal_id is the device owner")
        assertEquals(owner, row.deviceOwnerId, "AC20: device_owner_id is the device owner")
    }

    // ────────────────────────────────────────────────────────────────── AC21

    @Test
    fun signedInRefusalIsOwnedByTheAccount() {
        val app = startApp()
        val account = createAccountSession(app, "gh399-ac21")
        val response = post(
            app,
            token = deviceToken("ac21"),
            key = newKey(),
            body = lookupBody(generatedPhrase(), sourceLanguage = "de"),
            sessionCredential = account.credential,
        )
        assertEquals(400, response.status, "AC21: an unsupported source language is a held 400")
        assertEquals(0, countJobs(app), "AC21: the refusal admitted no job")

        val rows = historyRows(app)
        assertEquals(1, rows.size, "AC21: the refusal writes one history row")
        val row = rows.single()
        assertEquals(account.principalId.toString(), row.principalId, "AC21: the row belongs to the account")
        assertNull(row.deviceOwnerId, "AC21: an account row has no device owner")
    }

    // ────────────────────────────────────────────────────────────────── AC22

    @Test
    fun idempotencyConflictWritesHistory() {
        val app = startApp()
        val token = deviceToken("ac22")
        val key = newKey()
        assertEquals(201, submit(app, token, key, generatedPhrase()).status, "AC22: the first submit binds the key")

        val second = submit(app, token, key, "другое выражение из мухи слона")
        assertEquals(409, second.status, "AC22: a spent key with a different request is a conflict")
        assertEquals("idempotency_conflict", second.body.path("code").asText(), "AC22: §8's idempotency_conflict")
        assertEquals(1, countJobs(app), "AC22: the conflict admitted no second job")

        val rows = historyRows(app)
        assertEquals(1, rows.size, "AC22: the conflict writes one history row")
        val row = rows.single()
        assertEquals("другое выражение из мухи слона", row.phrase, "AC22: the row carries the refused phrase")
        assertNull(row.cardId, "AC22: the row's card_id is null")
        assertEquals("idempotency_conflict", row.outcome, "AC22: the row's outcome is the refusal's code")
    }

    // ────────────────────────────────────────────────────────────────── AC23

    @Test
    fun lookupInProgressWritesHistory() {
        val app = startApp()
        val token = deviceToken("ac23")
        val phrase = generatedPhrase()
        assertEquals(201, submit(app, token, newKey(), phrase).status, "AC23: the first submit admits a job")

        val second = submit(app, token, newKey(), phrase)
        assertEquals(409, second.status, "AC23: a second submit for the active phrase is refused")
        assertEquals("lookup_in_progress", second.body.path("code").asText(), "AC23: §8's lookup_in_progress")
        assertEquals(1, countJobs(app), "AC23: the refusal admitted no second job")

        val rows = historyRows(app)
        assertEquals(1, rows.size, "AC23: the refusal writes one history row")
        val row = rows.single()
        assertEquals(phrase, row.phrase, "AC23: the row carries the refused phrase")
        assertNull(row.cardId, "AC23: the row's card_id is null")
        assertEquals("lookup_in_progress", row.outcome, "AC23: the row's outcome is the refusal's code")
    }

    // ────────────────────────────────────────────────────────────────── AC24

    @Test
    fun storageFailureWritesHistory() {
        val app = startApp()
        installInsertBlocker(app, "lookup_jobs", "gh399_block_job_insert")
        try {
            val response = submit(app, deviceToken("ac24"), newKey(), generatedPhrase())
            assertEquals(503, response.status, "AC24: a failing insert answers storage_failure")
            assertEquals("storage_failure", response.body.path("code").asText(), "AC24: §8's storage_failure")
            assertEquals(0, countJobs(app), "AC24: no job was admitted")
        } finally {
            dropInsertBlocker(app, "lookup_jobs", "gh399_block_job_insert")
        }

        val rows = historyRows(app)
        assertEquals(1, rows.size, "AC24: the failure writes one history row")
        val row = rows.single()
        assertNull(row.cardId, "AC24: the row's card_id is null")
        assertEquals("storage_failure", row.outcome, "AC24: the row's outcome is the refusal's code")
    }

    // ────────────────────────────────────────────────────────────────── AC25

    @Test
    fun failedHistoryWriteKeepsTheOriginalResponse() {
        val app = startApp()
        installInsertBlocker(app, "lookup_history", "gh399_block_history_insert")
        try {
            val response = post(
                app,
                token = deviceToken("ac25"),
                key = newKey(),
                body = lookupBody(generatedPhrase(), sourceLanguage = "de"),
            )
            assertEquals(400, response.status, "AC25: the original 400 survives a failed history write")
            assertEquals("invalid_request", response.body.path("code").asText(), "AC25: §8's invalid_request")
            assertEquals(0, countJobs(app), "AC25: the refusal admitted no job")
        } finally {
            dropInsertBlocker(app, "lookup_history", "gh399_block_history_insert")
        }
        assertEquals(0, historyRows(app).size, "AC25: the blocked insert left no row")
    }

    // ────────────────────────────────────────────────────────────────── AC26

    @Test
    fun replayWritesNoHistory() {
        val app = startApp()
        val token = deviceToken("ac26")
        val key = newKey()
        val phrase = generatedPhrase()
        assertEquals(201, submit(app, token, key, phrase).status, "AC26: the first submit is admitted")

        val replay = submit(app, token, key, phrase)
        assertEquals(200, replay.status, "AC26: the same key and body replays")
        assertEquals(1, countJobs(app), "AC26: the replay created no second job")
        assertEquals(0, historyRows(app).size, "AC26: a replay writes no history row")
    }

    // ─────────────────────────────────────────────────────────────── harness

    private data class StartedApp(val context: ConfigurableApplicationContext, val port: Int)

    private fun deviceToken(scenario: String): String = "gh399-$scenario-token"

    private fun newKey(): String = "gh399-" + UUID.randomUUID()

    private fun generatedPhrase(): String = contentOf(GENERATED_FIXTURE).source.phrase

    private fun lookupBody(phrase: String, sourceLanguage: String = "ru"): String =
        """{"phrase":${DomainJson.mapper.writeValueAsString(phrase)},"sourceLanguage":${DomainJson.mapper.writeValueAsString(sourceLanguage)},"targetLanguages":["de","en"]}"""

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
    ): Response = post(
        app,
        token = token,
        key = key,
        body = lookupBody(phrase),
        sessionCredential = sessionCredential,
    )

    private fun post(
        app: StartedApp,
        token: String?,
        key: String?,
        body: String,
        contentType: String = "application/json",
        sessionCredential: String? = null,
    ): Response {
        val builder = HttpRequest.newBuilder(uri(app.port, "/api/v1/lookup-jobs"))
            .header("Content-Type", contentType)
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
        token?.let { builder.header("Authorization", "Bearer $it") }
        key?.let { builder.header("Idempotency-Key", it) }
        sessionCredential?.let { builder.header("X-Session-Credential", it) }
        return send(app, builder.build())
    }

    private fun uri(port: Int, path: String): URI = URI.create("http://127.0.0.1:$port$path")

    private fun send(app: StartedApp, request: HttpRequest): Response {
        val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val body = String(response.body(), StandardCharsets.UTF_8)
        return Response(
            response.statusCode(),
            if (body.isEmpty()) DomainJson.mapper.createObjectNode() else DomainJson.readDocument(body),
        )
    }

    private fun countJobs(app: StartedApp): Int =
        checkNotNull(jdbcOf(app).queryForObject("SELECT count(*) FROM lookup_jobs", Int::class.java))

    private val ROW_HISTORY: RowMapper<HistoryRow> = RowMapper { rs, _ ->
        HistoryRow(
            phrase = rs.getString("phrase"),
            cardId = rs.getString("card_id"),
            sourceLanguage = rs.getString("source_language"),
            outcome = rs.getString("outcome"),
            principalId = rs.getString("principal_id"),
            deviceOwnerId = rs.getString("device_owner_id"),
        )
    }

    private fun historyRows(app: StartedApp): List<HistoryRow> =
        jdbcOf(app).query(
            "SELECT phrase, card_id::text AS card_id, source_language, outcome, " +
                "principal_id::text AS principal_id, device_owner_id::text AS device_owner_id " +
                "FROM lookup_history ORDER BY id",
            ROW_HISTORY,
        )

    /** A trigger that refuses every insert into [table], for the failure-path criteria. */
    private fun installInsertBlocker(app: StartedApp, table: String, trigger: String) {
        jdbcOf(app).execute(
            "CREATE OR REPLACE FUNCTION gh399_block_insert() RETURNS trigger AS \$\$ " +
                "BEGIN RAISE EXCEPTION 'blocked by $trigger'; RETURN NULL; END; \$\$ LANGUAGE plpgsql",
        )
        jdbcOf(app).execute("DROP TRIGGER IF EXISTS $trigger ON $table")
        jdbcOf(app).execute(
            "CREATE TRIGGER $trigger BEFORE INSERT ON $table FOR EACH ROW EXECUTE FUNCTION gh399_block_insert()",
        )
    }

    private fun dropInsertBlocker(app: StartedApp, table: String, trigger: String) {
        jdbcOf(app).execute("DROP TRIGGER IF EXISTS $trigger ON $table")
        jdbcOf(app).execute("DROP FUNCTION IF EXISTS gh399_block_insert()")
    }

    /**
     * One account session, written the way the sign-in exchange leaves it: a
     * `google_accounts` row for a fresh principal and a current
     * `anonymous_sessions` row naming that principal, with the credential
     * stored as the SHA-256 verifier [SessionService.resolve] probes.
     */
    private fun createAccountSession(app: StartedApp, scenario: String): AccountSession {
        val principalId = UUID.randomUUID()
        val credential = SessionService.newCredential()
        jdbcOf(app).update(
            "INSERT INTO google_accounts (principal_id, provider_subject, email, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
            principalId,
            "gh399-$scenario-subject",
            "$scenario@example.com",
        )
        jdbcOf(app).update(
            "INSERT INTO anonymous_sessions (id, principal_id, credential_verifier, created_at, expires_at) " +
                "VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + interval '1 day')",
            UUID.randomUUID(),
            principalId,
            SessionService.verifierOf(credential),
        )
        return AccountSession(principalId, credential)
    }

    private data class AccountSession(val principalId: UUID, val credential: String)

    private data class HistoryRow(
        val phrase: String,
        val cardId: String?,
        val sourceLanguage: String?,
        val outcome: String,
        val principalId: String,
        val deviceOwnerId: String?,
    )

    private data class Response(val status: Int, val body: JsonNode)
}
