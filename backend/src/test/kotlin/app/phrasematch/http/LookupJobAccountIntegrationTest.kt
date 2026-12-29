package app.phrasematch.http

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CardContent
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.GeneratedProvenance
import app.phrasematch.domain.LookupPreview
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.identity.SessionService
import app.phrasematch.lookup.GenerationPipeline
import app.phrasematch.lookup.GenerationQuota
import app.phrasematch.lookup.LookupJobWorker
import app.phrasematch.lookup.PipelineJobProcessor
import app.phrasematch.provider.KnowledgeGenerationProvider
import app.phrasematch.provider.KnowledgeGenerationRequest
import app.phrasematch.provider.KnowledgeGenerationResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.JooqJobResultCommit
import app.phrasematch.storage.JooqLookupJobStore
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import app.phrasematch.storage.SeedCards
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #297: a signed-in writer's lookup jobs carry their account principal —
 * `POST /api/v1/lookup-jobs` and its optional `X-Session-Credential` header,
 * driven over real HTTP by `java.net.http.HttpClient` against the production
 * application on a real Tomcat and the pinned Testcontainers PostgreSQL of #146,
 * set up as [LookupJobReplayIntegrationTest] sets itself up: Flyway migrates the
 * container (including V18's nullable `lookup_jobs.principal_id`),
 * [SeedCards] seeds it, and every criterion below is met by a request the
 * container answered and a row read back from the container, not by a call into
 * the controller.
 *
 * The account sessions are the rows a real sign-in writes, written directly
 * rather than through the exchange routes: a `google_accounts` row for a fresh
 * principal and an `anonymous_sessions` session row naming that principal —
 * exactly the shape V5 documents ("`anonymous_sessions` keeps its V3 name and
 * holds every live session, anonymous or account-owned"), with the credential
 * stored as the SHA-256 verifier [SessionService.resolve] probes. The anonymous
 * comparison credential is a real session issued by the production
 * `POST /api/v1/sessions/anonymous` route, whose principal carries no
 * `google_accounts` row, so an AC2 refusal can only be the account check — the
 * credential resolves, and the principal is simply not an account.
 *
 * What each test proves, against the ticket's criteria:
 *
 * - AC1 `signedInSubmitStoresAccountPrincipalOnTheJob` — a submit with a valid
 *   account credential is admitted, and the job row carries that account's
 *   `principal_id` beside the device-token owner; the job then runs to a stored
 *   hit through the real worker, and its one history row carries the same
 *   account principal, so the lookup is scoped to the account (#158's commit
 *   takes the job's owner).
 * - AC2 `anonymousSessionCredentialIsUnauthorized` — a session whose principal
 *   is not an account answers `401 unauthorized` before admission: no job, no
 *   event, and the `Idempotency-Key` is still unused on the next submit.
 * - AC3 `absentAccountHeaderStoresDeviceTokenDigest` — with no
 *   `X-Session-Credential`, the job row stores a null `principal_id` and the
 *   device token's SHA-256 digest, stamped version 8, as its owner.
 * - AC4 `idempotentReplayKeepsTheFirstPrincipal` — replaying a signed-in
 *   submit keeps the first submit's principal: with the same credential, with
 *   another account's credential on the same device, and with no credential at
 *   all, the job row still carries the principal the first submit stored, and
 *   no second job exists.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LookupJobAccountIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        /** A seed fixture, so a stored hit needs no provider and no quota at all. */
        private const val SEED_FIXTURE = "contract/fixtures/seed/dirty-laundry.json"

        /** The provenance a generation in this suite would file. */
        private val PROVENANCE = GeneratedProvenance("fixture", "deterministic-fake-1", "prompt-v1")

        private const val WAIT_MILLISECONDS = 30_000L
    }

    private lateinit var application: ConfigurableApplicationContext
    private lateinit var http: HttpClient
    private var port: Int = 0

    private val jdbc: JdbcTemplate get() = application.getBean(JdbcTemplate::class.java)
    private val jobStore: JooqLookupJobStore get() = application.getBean(JooqLookupJobStore::class.java)
    private val commit: JooqJobResultCommit get() = application.getBean(JooqJobResultCommit::class.java)
    private val cards: CardStore get() = application.getBean(CardStore::class.java)
    private val quota: GenerationQuota get() = application.getBean(GenerationQuota::class.java)
    private val seedCards: SeedCards get() = application.getBean(SeedCards::class.java)

    @BeforeAll
    fun startProductionApplication() {
        application = SpringApplicationBuilder(PhraseMatchApplication::class.java).run(
            "--server.address=127.0.0.1",
            "--server.port=0",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            // #399: lift every anonymous rate limit so the shared 127.0.0.1
            // address counters cannot make this suite's submits fail; the
            // rate-limit suite sets its own tight limits.
            "--phrasematch.lookup.rate-limit.anonymous-submits-per-token-per-hour=1000",
            "--phrasematch.lookup.rate-limit.anonymous-submits-per-address-per-hour=1000",
            "--phrasematch.lookup.rate-limit.anonymous-generations-per-token-per-day=1000",
            "--phrasematch.lookup.rate-limit.anonymous-generations-per-address-per-day=1000",
        )
        port = (application as ServletWebServerApplicationContext).webServer!!.port
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    }

    @AfterAll
    fun closeProductionApplication() {
        if (::application.isInitialized) {
            application.close()
        }
    }

    /**
     * A clean ledger, history and card library for every test, exactly as
     * [LookupJobReplayIntegrationTest] clears them: the job counts, the principal
     * reads and the history assertions all read what these tables hold, so a row
     * left over from another test would be a false positive rather than a fact.
     */
    @BeforeEach
    fun clearLedgerHistoryAndCardLibrary() {
        jdbc.execute(
            "TRUNCATE TABLE lookup_jobs, lookup_job_events, lookup_history, generation_quota_reservations RESTART IDENTITY CASCADE",
        )
        // CASCADE takes the derived card tables with the document rows.
        jdbc.execute("TRUNCATE TABLE card_documents RESTART IDENTITY CASCADE")
        seedCards.seedAll()
    }

    // ───────────────────────────────────────────────────────────────── AC1: signed in

    /**
     * AC1 and the ticket's first example: a submit carrying a valid account
     * session credential is admitted, and the job row stores that account's
     * `principal_id` — read back from the row, not from the response, which does
     * not carry it — beside the device-token owner the job already carries.
     *
     * The criterion's "and later history row" half runs the job to completion
     * through the real worker on a stored hit, so #158's commit writes the job's
     * one `lookup_history` row: that row is scoped to the same account principal,
     * which is what makes the signed-in writer's lookup come back from the server
     * as the account's. The provider is never reached — the phrase is a seeded
     * card — so the history row is the commit's own write.
     */
    @Test
    fun signedInSubmitStoresAccountPrincipalOnTheJob() {
        val device = deviceToken("gh297-ac1")
        val account = createAccountSession("gh297-ac1")
        val phrase = seedPhrase()

        val created = submit(device, newKey(), phrase, sessionCredential = account.credential)
        assertEquals(201, created.status, "AC1: a signed-in submit with a valid account credential is admitted")
        val jobId = created.body.path("jobId").asText()
        assertTrue(jobId.isNotBlank(), "AC1: the 201 body names the job it created")

        assertEquals(
            account.principalId.toString(),
            principalIdOf(jobId),
            "AC1: the job row carries the account principal of the X-Session-Credential",
        )
        assertEquals(
            DeviceTokenOwner.of(device).value.toString(),
            ownerIdOf(jobId),
            "AC1: and still carries the device-token owner the job was submitted with",
        )

        val provider = ControlledGenerationProvider(contentOf(SEED_FIXTURE))
        assertTrue(workerFor(provider).runOnce(), "AC1: the admitted job is claimable")
        provider.assertNeverCalled()
        assertEquals("completed", jobStatusOf(jobId), "AC1: the stored-hit job completed")

        assertEquals(
            listOf(account.principalId.toString()),
            historyPrincipalIds(phrase),
            "AC1: the job's history row takes the same owner — the account principal",
        )
    }

    // ─────────────────────────────────────────── AC2: an anonymous session is refused

    /**
     * AC2 and the ticket's third example: `X-Session-Credential` holding an
     * anonymous session — one that resolves, but whose principal carries no
     * `google_accounts` row — answers `401 unauthorized`, the session surface's
     * own code, and it is a refusal before admission like every other credential
     * refusal on this route: no job, no event, and the key the refused submit
     * carried is still spendable on the next one.
     *
     * The fixture is built so the account check is the only thing that can
     * refuse: the session is issued by the production anonymous-session route
     * and is asserted current and accountless before the submit goes out.
     */
    @Test
    fun anonymousSessionCredentialIsUnauthorized() {
        val device = deviceToken("gh297-ac2")
        val issued = postForJson("/api/v1/sessions/anonymous")
        assertEquals(201, issued.status, "the anonymous session is issued")
        val credential = issued.body.path("credential").asText()
        val principalId = issued.body.path("principalId").asText()
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_accounts WHERE principal_id = ?::uuid", principalId),
            "the refused session's principal is not an account, so only the account check can refuse it",
        )

        val key = newKey()
        val phrase = seedPhrase()

        val refused = submit(device, key, phrase, sessionCredential = credential)
        assertEquals(401, refused.status, "AC2: an anonymous session in X-Session-Credential is 401")
        assertEquals("unauthorized", refused.body.path("code").asText(), "AC2: the session surface's own 401 code")
        assertEquals(0, countJobs(), "AC2: the refusal created no job")
        assertEquals(0, countEvents(), "AC2: and no event")

        val admitted = submit(device, key, phrase)
        assertEquals(201, admitted.status, "AC2: the refused submit left the Idempotency-Key unused")
        assertEquals(1, countJobs(), "AC2: and the retry is the only job")
    }

    /**
     * The other two refused credentials: one no session row matches, and an
     * account's own session past its expiry. Both are the same
     * `401 unauthorized` before admission.
     */
    @Test
    fun unknownAndExpiredSessionCredentialsAreUnauthorized() {
        val device = deviceToken("gh297-refused")
        val expired = createAccountSession("gh297-expired")
        jdbc.update(
            "UPDATE anonymous_sessions SET created_at = CURRENT_TIMESTAMP - interval '2 days', " +
                "expires_at = CURRENT_TIMESTAMP - interval '1 day' WHERE principal_id = ?",
            expired.principalId,
        )

        for (credential in listOf(SessionService.newCredential(), expired.credential)) {
            val refused = submit(device, newKey(), seedPhrase(), sessionCredential = credential)
            assertEquals(401, refused.status, "an unknown or expired session credential is 401")
            assertEquals("unauthorized", refused.body.path("code").asText(), "the session surface's own 401 code")
        }
        assertEquals(0, countJobs(), "neither refusal created a job")
        assertEquals(0, countEvents(), "and no event")
    }

    // ───────────────────────────────────────────────────── AC3: anonymous by absence

    /**
     * AC3 and the ticket's second example: with only the device token and no
     * `X-Session-Credential`, the job is admitted under the device-token digest
     * alone — a null `principal_id` on the row, and an owner id that is the
     * token's SHA-256 digest: its first sixteen bytes with the version nibble
     * stamped 8 and the variant nibble the RFC 4122 one, the same derivation
     * [LookupJobReplayIntegrationTest]'s AC11 pins. The digest comparison is
     * made against the digest computed here from the token, so the assertion is
     * on the stored bytes and not on another helper's output.
     */
    @Test
    fun absentAccountHeaderStoresDeviceTokenDigest() {
        val device = deviceToken("gh297-ac3")

        val created = submit(device, newKey(), seedPhrase(), sessionCredential = null)
        assertEquals(201, created.status, "AC3: a device-token-only submit is admitted")
        val jobId = created.body.path("jobId").asText()

        assertNull(principalIdOf(jobId), "AC3: the job row's principal_id is null without the header")

        val digestHex = MessageDigest.getInstance("SHA-256")
            .digest(device.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
        val storedHex = ownerIdOf(jobId).replace("-", "")
        assertEquals(32, storedHex.length, "AC3: the owner id is the digest's first sixteen bytes")
        assertEquals(digestHex.substring(0, 12), storedHex.substring(0, 12), "AC3: the stored owner is the token digest's prefix")
        assertEquals('8', storedHex[12], "AC3: the digest's version nibble is stamped 8")
        assertEquals(digestHex.substring(13, 16), storedHex.substring(13, 16), "AC3: the digest's other bytes are stored unchanged")
        val variantNibble = ((digestHex.substring(16, 17).toInt(16) and 0x3) or 0x8)
        assertEquals(
            variantNibble.toString(16),
            storedHex[16].toString(),
            "AC3: the variant nibble carries the RFC 4122 stamp",
        )
        assertEquals(digestHex.substring(17, 32), storedHex.substring(17, 32), "AC3: and the rest of the digest is the stored owner")
    }

    // ────────────────────────────────────────────────── AC4: replay keeps the owner

    /**
     * AC4 and the ticket's idempotency rule: an idempotent replay keeps the
     * first submit's owner. The first signed-in submit stores its account's
     * principal; the same key replayed — with that same credential, with a
     * *different* account's credential on the same device (the key is scoped to
     * the device token, so it resolves to the same job), and with no credential
     * at all — answers `200` for that one job every time, and the row still
     * carries the principal the first submit stored in every one of them. A
     * replay writes nothing, which is what keeps "the first submit's owner"
     * true rather than merely true today.
     */
    @Test
    fun idempotentReplayKeepsTheFirstPrincipal() {
        val device = deviceToken("gh297-ac4")
        val first = createAccountSession("gh297-ac4-first")
        val second = createAccountSession("gh297-ac4-second")
        val key = newKey()
        val phrase = seedPhrase()

        val created = submit(device, key, phrase, sessionCredential = first.credential)
        assertEquals(201, created.status, "AC4: the signed-in submit is admitted")
        val jobId = created.body.path("jobId").asText()
        assertEquals(first.principalId.toString(), principalIdOf(jobId), "AC4: the first submit's principal is stored")

        val sameCredential = submit(device, key, phrase, sessionCredential = first.credential)
        assertEquals(200, sameCredential.status, "AC4: the same key replays")
        assertEquals(jobId, sameCredential.body.path("jobId").asText(), "AC4: the replay names the same job")
        assertEquals(first.principalId.toString(), principalIdOf(jobId), "AC4: the replay keeps the first principal")

        val otherAccount = submit(device, key, phrase, sessionCredential = second.credential)
        assertEquals(200, otherAccount.status, "AC4: another account's credential on the same device replays too")
        assertEquals(jobId, otherAccount.body.path("jobId").asText(), "AC4: the replay is still the first submit's job")
        assertEquals(
            first.principalId.toString(),
            principalIdOf(jobId),
            "AC4: and the second account does not become the job's owner",
        )

        val headerless = submit(device, key, phrase, sessionCredential = null)
        assertEquals(200, headerless.status, "AC4: a replay with no credential at all still resolves to the job")
        assertEquals(jobId, headerless.body.path("jobId").asText(), "AC4: the same job, once more")
        assertEquals(first.principalId.toString(), principalIdOf(jobId), "AC4: the stored principal is untouched")

        assertEquals(1, countJobs(), "AC4: none of the replays admitted a second job")
    }

    // ───────────────────────────────────────────────────────────────────── harness

    /** The device token this suite uses for one scenario: unique per scenario, so owners never collide. */
    private fun deviceToken(scenario: String): String = "gh297-$scenario-token"

    /** A fresh idempotency key: §3 requires a caller-chosen string, and byte-exact reuse is the point. */
    private fun newKey(): String = "gh297-" + UUID.randomUUID()

    private fun seedPhrase(): String = contentOf(SEED_FIXTURE).source.phrase

    /**
     * One account session, written the way the sign-in exchange leaves it: a
     * `google_accounts` row for a fresh principal and a current
     * `anonymous_sessions` row naming that principal, with the credential
     * stored as the SHA-256 verifier [SessionService.resolve] probes. The
     * subject and email are unique per scenario, so each test's account is its
     * own in the shared container database.
     */
    private fun createAccountSession(scenario: String): AccountSession {
        val principalId = UUID.randomUUID()
        val credential = SessionService.newCredential()
        jdbc.update(
            "INSERT INTO google_accounts (principal_id, provider_subject, email, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
            principalId,
            "gh297-$scenario-subject",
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

    private fun contentOf(fixturePath: String): CardContent =
        DomainJson.mapper.readValue(fixtureText(fixturePath), CardContent::class.java)

    private fun fixtureText(fixturePath: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(fixturePath)) {
            "$fixturePath is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    /** `POST /api/v1/lookup-jobs` with the device token and an optional account session credential. */
    private fun submit(token: String, key: String, phrase: String, sessionCredential: String? = null): Response {
        val builder = HttpRequest.newBuilder(uri("/api/v1/lookup-jobs"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $token")
            .header("Idempotency-Key", key)
            .POST(HttpRequest.BodyPublishers.ofString(lookupBody(phrase), StandardCharsets.UTF_8))
        sessionCredential?.let { builder.header("X-Session-Credential", it) }
        return send(builder.build())
    }

    private fun postForJson(path: String): Response =
        send(
            HttpRequest.newBuilder(uri(path))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
        )

    private fun uri(path: String): URI = URI.create("http://127.0.0.1:$port$path")

    private fun send(request: HttpRequest): Response {
        val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val body = String(response.body(), StandardCharsets.UTF_8)
        return Response(
            response.statusCode(),
            if (body.isEmpty()) DomainJson.mapper.createObjectNode() else DomainJson.readDocument(body),
        )
    }

    // ─── the worker side: the stored hit runs through the real ledger and commit

    /** The production processing port over the production pipeline, as [LookupJobReplayIntegrationTest] wires it. */
    private fun workerFor(provider: KnowledgeGenerationProvider): LookupJobWorker =
        LookupJobWorker(
            jobStore,
            commit,
            PipelineJobProcessor(
                GenerationPipeline(
                    cards,
                    quota,
                    provider,
                    commit,
                    jobStore,
                    Clock.systemUTC(),
                    { System.nanoTime() },
                ),
                jobStore,
            ),
            Clock.systemUTC(),
        )

    /**
     * The controlled provider for a stored hit: it counts calls so the test can
     * assert the pipeline never dispatched to it, and answers the fixture if one
     * ever does.
     */
    private class ControlledGenerationProvider(private val content: CardContent) : KnowledgeGenerationProvider {

        val calls = AtomicInteger(0)

        override fun generate(
            request: KnowledgeGenerationRequest,
            onPreview: (LookupPreview) -> Unit,
        ): KnowledgeGenerationResult {
            calls.incrementAndGet()
            onPreview(LookupPreview(content.meaning, TargetLanguage.DE, content.targets.first().variants.first()))
            return KnowledgeGenerationResult.Generated(content, PROVENANCE)
        }

        fun assertNeverCalled() {
            assertEquals(0, calls.get(), "the stored hit never dispatches to the provider")
        }
    }

    // ─── what storage actually holds, read through JDBC rather than through a seam

    private fun countJobs(): Int = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM lookup_jobs", Int::class.java))

    private fun countEvents(): Int = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM lookup_job_events", Int::class.java))

    private fun rowCount(sql: String, vararg args: Any?): Int = checkNotNull(jdbc.queryForObject(sql, Int::class.java, *args))

    /** The job row's account principal as text, or null when the row carries none. */
    private fun principalIdOf(jobId: String): String? =
        jdbc.query(
            "SELECT principal_id::text AS principal_id FROM lookup_jobs WHERE id = ?::uuid",
            { rs, _ -> rs.getString("principal_id") },
            jobId,
        ).single()

    private fun ownerIdOf(jobId: String): String =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT owner_id::text FROM lookup_jobs WHERE id = ?::uuid",
                String::class.java,
                jobId,
            ),
        )

    private fun jobStatusOf(jobId: String): String =
        checkNotNull(jdbc.queryForObject("SELECT status FROM lookup_jobs WHERE id = ?::uuid", String::class.java, jobId))

    /** Every `lookup_history.principal_id` for [phrase], in row order — the job's owner, or null. */
    private fun historyPrincipalIds(phrase: String): List<String?> =
        jdbc.queryForList(
            "SELECT principal_id::text FROM lookup_history WHERE phrase = ? ORDER BY id",
            String::class.java,
            phrase,
        )

    private data class Response(val status: Int, val body: JsonNode)
}