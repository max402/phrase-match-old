package app.phrasematch.http

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.AdminAuthorizationConfiguration
import app.phrasematch.identity.AdminGrantProperties
import app.phrasematch.identity.DevelopmentMode
import app.phrasematch.identity.DevelopmentProperties
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.MissingNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-163: administrator authority, exercised on the real application — Flyway
 * migrates a Testcontainers PostgreSQL, [app.phrasematch.storage.SeedCards]
 * seeds it, and every case below is one or more real HTTP requests against a
 * real Tomcat, because the criteria are about where a request is refused and
 * what the database looks like afterwards.
 *
 * Three principals are prepared once per run, through the application's own
 * routes and tables, and every request below presents a real credential of one
 * of them:
 *
 * - an **enrolled administrator**: a session issued by
 *   `POST /api/v1/sessions/anonymous` whose principal also carries a
 *   `google_accounts` row — the account principal an enrollment names — and
 *   whose id the mode context's `phrasematch.admin.principal-ids` lists;
 * - an **ordinary account**: the same kind of account principal, granted
 *   nothing;
 * - an **installation session**: a live session with no account row, listed in
 *   no grant, which separates the boundary's two decisions — a current
 *   credential authenticates, and only a grant authorizes — from each other and
 *   from the account question.
 *
 * The modes are selected where a deployment selects them — by the real
 * `phrasematch.development.mode` setting, carried on the command line the way
 * `PHRASEMATCH_DEVELOPMENT_MODE` carries it in the environment — and the
 * administrator grant likewise, so "revoked" is the same act a deployment
 * performs: the id leaves the list.
 *
 * - AC1: a call with no session credential gets the authentication refusal, and
 *   an ordinary account gets the authorization refusal, at every route the
 *   boundary guards — in both modes for the administration tree.
 * - AC2: the same credential of a principal the grant list no longer names is
 *   refused at the boundary, while it still resolves as a session.
 * - AC3: in PoC mode the revision-safe v1 correction contract behaves exactly
 *   as before, for an anonymous caller and for a signed-in non-administrator.
 * - AC4: in shared mode an ordinary account can neither read the account-scoped
 *   v1 history nor apply a v1 edit, and the card's revision does not move; the
 *   history route itself answers only the rows of the account its credential
 *   belongs to, so an administrator's read reports the administrator's own rows
 *   and nothing else (GH-289).
 */
@Testcontainers
class AdminAuthorizationIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        private val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()

        /** The administration tree's probe path: a route the moderators will own. */
        private const val ADMIN_PROBE_PATH = "/api/v1/admin/cards"

        /**
         * The run's three principals, prepared once: anonymous sessions issued
         * through the real route (GH-155), and `google_accounts` rows for the
         * two that are accounts (GH-159's durable identity).
         */
        private val fixtures: Principals by lazy { Principals.bootstrap() }
    }

    /** The contexts this suite started, closed after each test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    // ── where the two runtime modes and the grant list are decided ───────────

    @Nested
    inner class ConfigurationBinding {

        /**
         * The runner loads the production `application.yml` through
         * [ConfigDataApplicationContextInitializer], which is what puts its
         * `${PHRASEMATCH_DEVELOPMENT_MODE:poc}` and
         * `${PHRASEMATCH_ADMIN_PRINCIPAL_IDS:}` placeholders in the
         * environment: "unset" below is the real default chain, and a test
         * property named `PHRASEMATCH_…` rides the same resolution the real
         * environment variable does. No server or database starts.
         */
        private val runner = ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withUserConfiguration(AdminAuthorizationConfiguration::class.java)

        @Test
        fun `an unset development mode means the local poc mode`() {
            runner.run { context ->
                assertEquals(
                    "poc",
                    context.environment.getProperty("phrasematch.development.mode"),
                    "application.yml resolves the unset setting to poc",
                )
                assertEquals(
                    DevelopmentMode.POC,
                    context.getBean(DevelopmentProperties::class.java).developmentMode,
                    "and an unset deployment keeps the trust the v1 routes were built for",
                )
            }
        }

        @Test
        fun `the development mode setting selects shared mode`() {
            runner
                .withPropertyValues("PHRASEMATCH_DEVELOPMENT_MODE=shared")
                .run { context ->
                    assertEquals(
                        DevelopmentMode.SHARED,
                        context.getBean(DevelopmentProperties::class.java).developmentMode,
                        "the placeholder carries PHRASEMATCH_DEVELOPMENT_MODE into the setting",
                    )
                }
            runner
                .withPropertyValues("phrasematch.development.mode=shared")
                .run { context ->
                    assertEquals(DevelopmentMode.SHARED, context.getBean(DevelopmentProperties::class.java).developmentMode)
                }
        }

        @Test
        fun `an invalid development mode fails context startup`() {
            for (spelling in listOf("Shared", "shared_development", "poc-mode")) {
                runner
                    .withPropertyValues("phrasematch.development.mode=$spelling")
                    .run { context ->
                        assertTrue(
                            context.startupFailure != null,
                            "\"$spelling\" is not one of the two accepted values, so it must fail startup " +
                                "rather than choose a trust boundary by default",
                        )
                    }
            }
        }

        @Test
        fun `an unset administrator grant list enrols nobody`() {
            runner.run { context ->
                assertEquals(
                    "",
                    context.environment.getProperty("phrasematch.admin.principal-ids"),
                    "the setting's default is the empty list",
                )
                assertEquals(
                    emptySet<UUID>(),
                    context.getBean(AdminGrantProperties::class.java).grantedPrincipalIds,
                    "an unconfigured deployment has no administrator rather than a default one",
                )
            }
        }

        @Test
        fun `the grant setting parses each enrolled principal id`() {
            val first = UUID.randomUUID()
            val second = UUID.randomUUID()
            runner
                .withPropertyValues("phrasematch.admin.principal-ids=$first, $second,")
                .run { context ->
                    assertEquals(
                        setOf(first, second),
                        context.getBean(AdminGrantProperties::class.java).grantedPrincipalIds,
                        "blanks around entries and a trailing separator are the operator's to leave",
                    )
                }
        }

        @Test
        fun `a principal id the setting cannot read fails context startup`() {
            runner
                .withPropertyValues("phrasematch.admin.principal-ids=${UUID.randomUUID()}, not-a-principal-id")
                .run { context ->
                    val failure = context.startupFailure
                    assertNotNull(failure, "a grant entry that is not a principal id must fail startup")
                    assertTrue(
                        generateSequence(failure as Throwable?) { it.cause }
                            .any { it.message?.contains("not-a-principal-id") == true },
                        "and the failure names the entry the operator mistyped",
                    )
                }
        }
    }

    // ── AC3: the local PoC installation keeps exactly what it had ────────────

    @Nested
    inner class PocModeCompatibility {

        @Test
        fun `the anonymous revision-safe correction still applies and stale saves still lose`() {
            val app = startPocMode()
            val cardId = anySeedCardId()
            val read = get(app.port, cardPath(cardId))
            assertEquals(200, read.status, "the card read is open to an anonymous caller in poc mode")
            val etag = requireNotNull(read.etag) { "GET states the revision the save must carry" }
            val revision = read.json.path("revision").asInt()

            val saved = put(app.port, cardPath(cardId), ifMatch = etag, body = read.json.path("content").toString())
            assertEquals(200, saved.status, "the PoC correction applies: ${saved.raw}")
            assertEquals(revision + 1, saved.json.path("revision").asInt(), "the save raises the revision by one")
            assertEquals("\"${revision + 1}\"", saved.etag, "and states the revision it stored")

            val stale = put(app.port, cardPath(cardId), ifMatch = etag, body = read.json.path("content").toString())
            assertEnvelope(stale, "stale_revision", 412)
            assertEquals(
                revision + 1,
                get(app.port, cardPath(cardId)).json.path("revision").asInt(),
                "the stale save leaves the winner stored",
            )
        }

        @Test
        fun `the history read is account-only even in poc mode`() {
            val app = startPocMode()
            val cardId = anySeedCardId()
            insertHistoryRow(cardId, "poc unscoped probe")

            // GH-289 removed the unscoped, session-less read: the single
            // history route answers account sessions only, and poc mode's
            // trust boundary does not reopen it — an unauthenticated read is
            // the authentication refusal.
            assertEnvelope(get(app.port, "/api/v1/history?limit=100"), "unauthorized", 401)
        }

        @Test
        fun `a signed-in non-administrator keeps the legacy correction and history paths`() {
            val app = startPocMode()
            val cardId = anySeedCardId()

            for (credential in listOf(fixtures.ordinaryCredential, fixtures.installationCredential)) {
                val read = get(app.port, cardPath(cardId), credential = credential)
                assertEquals(200, read.status, "the card read stays open in poc mode: ${read.raw}")
                val revision = read.json.path("revision").asInt()
                val saved = put(
                    app.port,
                    cardPath(cardId),
                    ifMatch = requireNotNull(read.etag) { "GET states the revision the save must carry" },
                    body = read.json.path("content").toString(),
                    credential = credential,
                )
                assertEquals(
                    200,
                    saved.status,
                    "an ordinary account and an installation session save in poc mode exactly as an " +
                        "anonymous caller does, so no existing client changes: revision was $revision, got ${saved.raw}",
                )
                assertEquals(revision + 1, saved.json.path("revision").asInt(), "and the save raises the revision as usual")
            }

            val history = get(app.port, "/api/v1/history", credential = fixtures.ordinaryCredential)
            assertEquals(200, history.status, "and the account-scoped history read answers the account's own page: ${history.raw}")
        }

        @Test
        fun `the administration tree is administrator-only in poc mode too`() {
            val app = startPocMode(enrolled = listOf(fixtures.adminId))

            assertEnvelope(get(app.port, "$ADMIN_PROBE_PATH/${anySeedCardId()}"), "unauthorized", 401)
            assertEnvelope(
                get(app.port, "$ADMIN_PROBE_PATH/${anySeedCardId()}", credential = fixtures.ordinaryCredential),
                "admin_required",
                403,
            )
            assertEnvelope(
                get(app.port, "$ADMIN_PROBE_PATH/${anySeedCardId()}", credential = fixtures.installationCredential),
                "admin_required",
                403,
            )

            // The positive control in the other mode's setting: poc mode does not
            // open the administration tree, it only leaves the legacy paths alone.
            val administered = get(app.port, "$ADMIN_PROBE_PATH/${anySeedCardId()}", credential = fixtures.adminCredential)
            assertEquals(
                404,
                administered.status,
                "the enrolled administrator passes the boundary and reaches MVC, which has no " +
                    "moderator route to answer it yet: ${administered.raw}",
            )
        }
    }

    // ── AC1, AC2, AC4: the shared development deployment ────────────────────

    @Nested
    inner class SharedMode {

        @Test
        fun `a call with no session credential gets the authentication refusal at every guarded route`() {
            val app = startSharedMode(enrolled = listOf(fixtures.adminId))
            val cardId = anySeedCardId()

            assertEnvelope(get(app.port, "$ADMIN_PROBE_PATH/$cardId"), "unauthorized", 401)
            assertEnvelope(
                put(app.port, cardPath(cardId), ifMatch = "\"1\"", body = "{}"),
                "unauthorized",
                401,
            )
            assertEnvelope(get(app.port, "/api/v1/history"), "unauthorized", 401)

            // What the boundary does not touch: a published card read, and the
            // session route that mints the credential in the first place.
            assertEquals(200, get(app.port, cardPath(cardId)).status, "reading a published card needs no session")
            assertEquals(
                201,
                post(app.port, "/api/v1/sessions/anonymous").status,
                "issuing an anonymous session stays open in shared mode",
            )
        }

        @Test
        fun `an ordinary account at an admin endpoint is refused with 403`() {
            val app = startSharedMode(enrolled = listOf(fixtures.adminId))
            val cardId = anySeedCardId()

            assertEnvelope(
                get(app.port, "$ADMIN_PROBE_PATH/$cardId", credential = fixtures.ordinaryCredential),
                "admin_required",
                403,
            )
            assertEnvelope(
                get(app.port, "$ADMIN_PROBE_PATH/$cardId", credential = fixtures.installationCredential),
                "admin_required",
                403,
            )

            val administered = get(app.port, "$ADMIN_PROBE_PATH/$cardId", credential = fixtures.adminCredential)
            assertEquals(
                404,
                administered.status,
                "the grant is what separates the administrator from the account: ${administered.raw}",
            )
        }

        @Test
        fun `an ordinary account cannot apply a v1 direct correction and the revision does not move`() {
            val app = startSharedMode(enrolled = listOf(fixtures.adminId))
            val cardId = anySeedCardId()
            val read = get(app.port, cardPath(cardId))
            val revision = read.json.path("revision").asInt()

            val refused = put(
                app.port,
                cardPath(cardId),
                ifMatch = requireNotNull(read.etag) { "GET states the revision" },
                body = read.json.path("content").toString(),
                credential = fixtures.ordinaryCredential,
            )
            assertEnvelope(refused, "admin_required", 403)
            val after = get(app.port, cardPath(cardId))
            assertEquals(revision, after.json.path("revision").asInt(), "the refused save changed nothing in storage")
            assertEquals(read.etag, after.etag, "and the card still carries the revision it was read at")

            // An installation session, which proves nothing about who the user
            // is, is refused the same way; and the enrolled administrator's
            // identical save goes through.
            assertEnvelope(
                put(
                    app.port,
                    cardPath(cardId),
                    ifMatch = requireNotNull(after.etag) { "GET states the revision" },
                    body = after.json.path("content").toString(),
                    credential = fixtures.installationCredential,
                ),
                "admin_required",
                403,
            )
            val administered = put(
                app.port,
                cardPath(cardId),
                ifMatch = requireNotNull(after.etag) { "GET states the revision" },
                body = after.json.path("content").toString(),
                credential = fixtures.adminCredential,
            )
            assertEquals(200, administered.status, "the enrolled administrator's save applies: ${administered.raw}")
            assertEquals(revision + 1, administered.json.path("revision").asInt())
        }

        @Test
        fun `the guard follows a percent-encoded spelling of the correction route`() {
            val app = startSharedMode(enrolled = listOf(fixtures.adminId))
            val cardId = anySeedCardId()
            val read = get(app.port, cardPath(cardId))
            val revision = read.json.path("revision").asInt()
            // `v1` spelled one layer of percent-encoding deeper: the container
            // decodes the path before it matches the filter mapping and MVC's
            // route, so this is the same route and the guard must see it — the
            // spelling `ApiRequestGuard`'s own lesson is about.
            val encoded = "/api/%76%31/cards/$cardId"

            assertEnvelope(
                put(app.port, encoded, ifMatch = "\"$revision\"", body = "{}", credential = fixtures.ordinaryCredential),
                "admin_required",
                403,
                "an encoded spelling of the correction route is the correction route",
            )
            assertEquals(
                revision,
                get(app.port, cardPath(cardId)).json.path("revision").asInt(),
                "and the refused save still changed nothing",
            )

            val administered = put(
                app.port,
                encoded,
                ifMatch = "\"$revision\"",
                body = read.json.path("content").toString(),
                credential = fixtures.adminCredential,
            )
            assertEquals(
                200,
                administered.status,
                "the same spelling reaches the route for an administrator: ${administered.raw}",
            )
            assertEquals(revision + 1, administered.json.path("revision").asInt())
        }

        @Test
        fun `an ordinary account is refused at the history route and an administrator reads only their own rows`() {
            val app = startSharedMode(enrolled = listOf(fixtures.adminId))
            val cardId = anySeedCardId()
            val unscopedRow = insertHistoryRow(cardId, "installation-local lookup")
            val ordinaryRow = insertHistoryRow(cardId, "ordinary-owned lookup", ownerPrincipalId = fixtures.ordinaryId)
            val adminRow = insertHistoryRow(cardId, "administrator-owned lookup", ownerPrincipalId = fixtures.adminId)

            // The boundary still fronts the route in shared mode, ahead of
            // the controller's account check: an ordinary account's read is
            // the authorization refusal.
            assertEnvelope(get(app.port, "/api/v1/history", credential = fixtures.ordinaryCredential), "admin_required", 403)

            // GH-289 moved the scoped read to /api/v1 and deleted the
            // unscoped controller: the old v2 spelling answers 404.
            assertEquals(404, get(app.port, "/api/v2/history?limit=100", credential = fixtures.ordinaryCredential).status)

            // The route itself is account-scoped: the administrator's page
            // holds only the rows the administrator owns — never the
            // installation-local row #156 left unscoped, and never the
            // ordinary account's row (returning another account's rows to an
            // administrator is out of #289's scope).
            val administered = get(app.port, "/api/v1/history?limit=100", credential = fixtures.adminCredential)
            assertEquals(200, administered.status, "the administrator reads their own history: ${administered.raw}")
            assertTrue(
                historyIds(administered.json).contains(adminRow),
                "the administrator sees the row their own account owns: ${administered.raw}",
            )
            assertTrue(
                !historyIds(administered.json).contains(unscopedRow),
                "the installation-local row stays invisible: ${administered.raw}",
            )
            assertTrue(
                !historyIds(administered.json).contains(ordinaryRow),
                "the ordinary account's row stays invisible to the administrator: ${administered.raw}",
            )
        }

        @Test
        fun `a revoked administrator grant fails at the authorization boundary`() {
            // The grant is live: the same credential saves a card in a shared
            // deployment that lists its principal.
            val enrolled = startSharedMode(enrolled = listOf(fixtures.adminId))
            val cardId = anySeedCardId()
            val read = get(enrolled.port, cardPath(cardId))
            val saved = put(
                enrolled.port,
                cardPath(cardId),
                ifMatch = requireNotNull(read.etag) { "GET states the revision" },
                body = read.json.path("content").toString(),
                credential = fixtures.adminCredential,
            )
            assertEquals(200, saved.status, "the enrolled principal saves: ${saved.raw}")
            val revision = saved.json.path("revision").asInt()
            enrolled.context.close()
            startedApps.remove(enrolled.context)

            // Revocation is removal: the deployment restarts with the id out of
            // the list — some other administrator's id stays in it, so the refusal
            // is about this principal and not about an empty list — while the
            // credential and the account row are unchanged.
            val revoked = startSharedMode(enrolled = listOf(UUID.randomUUID().toString()))
            val stillSignedIn = get(revoked.port, "/api/v1/sessions/current", credential = fixtures.adminCredential)
            assertEquals(200, stillSignedIn.status, "the session is untouched by revocation: ${stillSignedIn.raw}")
            assertEquals(fixtures.adminId, stillSignedIn.json.path("principalId").asText())

            assertEnvelope(
                get(revoked.port, "$ADMIN_PROBE_PATH/$cardId", credential = fixtures.adminCredential),
                "admin_required",
                403,
            )
            val before = get(revoked.port, cardPath(cardId))
            val refused = put(
                revoked.port,
                cardPath(cardId),
                ifMatch = requireNotNull(before.etag) { "GET states the revision" },
                body = before.json.path("content").toString(),
                credential = fixtures.adminCredential,
            )
            assertEnvelope(refused, "admin_required", 403)
            val after = get(revoked.port, cardPath(cardId))
            assertEquals(
                revision,
                after.json.path("revision").asInt(),
                "the revoked principal's next save changes nothing: it is refused at the boundary",
            )
            assertEquals(before.etag, after.etag, "and the card still carries the revision it was read at")
        }

        @Test
        fun `an expired session of an enrolled administrator is the authentication refusal`() {
            val app = startSharedMode(enrolled = listOf(fixtures.adminId))
            // GH-155's expiry CHECK wants `expires_at > created_at`, so both ends
            // of the window move together. The suite shares one container
            // database, so the credential is put back current for the rest of the
            // run as soon as this case has its answer.
            update(
                "UPDATE anonymous_sessions SET created_at = now() - interval '31 days', " +
                    "expires_at = now() - interval '1 hour' WHERE principal_id = '${fixtures.adminId}'",
            )
            try {
                val cardId = anySeedCardId()
                assertEnvelope(
                    get(app.port, "$ADMIN_PROBE_PATH/$cardId", credential = fixtures.adminCredential),
                    "unauthorized",
                    401,
                )
                assertEnvelope(
                    get(app.port, "/api/v1/history", credential = fixtures.adminCredential),
                    "unauthorized",
                    401,
                    "the grant is never consulted for a credential that is no longer current",
                )
                assertEnvelope(
                    put(app.port, cardPath(cardId), ifMatch = "\"1\"", body = "{}", credential = fixtures.adminCredential),
                    "unauthorized",
                    401,
                    "a grant turns a refused credential into nothing different",
                )
            } finally {
                update(
                    "UPDATE anonymous_sessions SET created_at = now(), expires_at = now() + interval '30 days' " +
                        "WHERE principal_id = '${fixtures.adminId}'",
                )
            }
        }

        @Test
        fun `shared mode leaves published reads and the account routes open to an ordinary account`() {
            val app = startSharedMode(enrolled = listOf(fixtures.adminId))
            val cardId = anySeedCardId()

            assertEquals(200, get(app.port, cardPath(cardId)).status, "the card read is published knowledge")
            val read = get(app.port, cardPath(cardId), credential = fixtures.ordinaryCredential)
            assertEquals(200, read.status, "and an account reads it without a grant")
            assertEquals("\"${read.json.path("revision").asInt()}\"", read.etag, "with the same ETag contract")

            val issued = post(app.port, "/api/v1/sessions/anonymous")
            assertEquals(201, issued.status, "a new installation still gets its session")

            val preferences = get(app.port, "/api/v1/preferences", credential = fixtures.ordinaryCredential)
            assertEquals(200, preferences.status, "the principal-scoped routes #156 defined stay theirs: ${preferences.raw}")
            assertEquals("en", preferences.json.path("uiLanguage").asText())
        }
    }

    // ── harness ─────────────────────────────────────────────────────────────

    /** A running application this suite started, and the port it answers on. */
    private class StartedApp(val context: ConfigurableApplicationContext, val port: Int)

    private fun startPocMode(enrolled: List<String> = emptyList()): StartedApp =
        startApp(DevelopmentMode.POC, enrolled)

    private fun startSharedMode(enrolled: List<String>): StartedApp =
        startApp(DevelopmentMode.SHARED, enrolled)

    /**
     * Starts the production application against the test container on an
     * ephemeral port, with the mode and the grant list given the way a
     * deployment gives them: command-line arguments, which outrank every config
     * file (builder defaults would be outranked by the packaged
     * `application.yml` and silently select the compose database instead).
     */
    private fun startApp(mode: DevelopmentMode, enrolled: List<String>): StartedApp {
        val arguments = mutableListOf(
            "--server.address=127.0.0.1",
            "--server.port=0",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            "--phrasematch.development.mode=${mode.configValue}",
        )
        if (enrolled.isNotEmpty()) {
            arguments += "--phrasematch.admin.principal-ids=${enrolled.joinToString(",")}"
        }
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java).run(*arguments.toTypedArray())
        startedApps += context
        return StartedApp(context, (context as ServletWebServerApplicationContext).webServer!!.port)
    }

    private class Response(val status: Int, val raw: String, val etag: String?) {
        val json: JsonNode = if (raw.isBlank()) MissingNode.getInstance() else DomainJson.mapper.readTree(raw)
    }

    /** §4's envelope read whole: the shape, the code, its status and retry behavior. */
    private fun assertEnvelope(
        response: Response,
        code: String,
        status: Int,
        note: String = "",
    ) {
        assertEquals(status, response.status, "$code refusal status${if (note.isEmpty()) "" else " — $note"}: ${response.raw}")
        val document = response.json
        assertEquals(
            setOf("code", "message", "retryable"),
            document.fieldNames().asSequence().toSet(),
            "the refusal is the error envelope, and nothing else: ${response.raw}",
        )
        assertEquals(code, document.path("code").asText(), "the envelope names the refusal: ${response.raw}")
        assertEquals(false, document.path("retryable").asBoolean(), "$code is not retryable: ${response.raw}")
        assertTrue(document.path("message").asText().isNotBlank(), "the envelope says why: ${response.raw}")
    }

    private fun cardPath(cardId: String) = "/api/v1/cards/$cardId"

    private fun get(port: Int, path: String, credential: String? = null): Response =
        exchange(port, path, method = "GET", credential = credential)

    private fun post(port: Int, path: String, credential: String? = null): Response =
        exchange(port, path, method = "POST", credential = credential)

    private fun put(
        port: Int,
        path: String,
        ifMatch: String,
        body: String,
        credential: String? = null,
    ): Response = exchange(port, path, method = "PUT", ifMatch = ifMatch, body = body, credential = credential)

    private fun exchange(
        port: Int,
        path: String,
        method: String,
        ifMatch: String? = null,
        body: String? = null,
        credential: String? = null,
    ): Response {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it, StandardCharsets.UTF_8) } ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) builder.header("Content-Type", "application/json")
        if (ifMatch != null) builder.header("If-Match", ifMatch)
        if (credential != null) builder.header("Authorization", "Bearer $credential")
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        return Response(response.statusCode(), response.body(), response.headers().firstValue("ETag").orElse(null))
    }

    /** The ids one history page reports, as the contract spells them: decimal strings. */
    private fun historyIds(page: JsonNode): List<String> =
        page.path("items").map { it.path("id").asText() }

    // --- the database behind the application ---------------------------------

    /** The first seeded card's id: [app.phrasematch.storage.SeedCards] seeds at every start. */
    private fun anySeedCardId(): String =
        oneValue("SELECT id::text FROM card_documents ORDER BY id LIMIT 1")

    /**
     * Records one completed lookup the way the storage layer does — `JdbcCardStore`
     * writes the row under the key's source language, which for this contract is
     * `ru` alone — and returns its id: an unscoped row (no `principal_id`,
     * #156's legacy fate) when [ownerPrincipalId] is null, and an owned row
     * otherwise.
     */
    private fun insertHistoryRow(cardId: String, phrase: String, ownerPrincipalId: String? = null): String {
        val owner = if (ownerPrincipalId == null) "" else ", principal_id"
        val ownerValue = if (ownerPrincipalId == null) "" else ", '$ownerPrincipalId'::uuid"
        return oneValue(
            "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at$owner) " +
                "VALUES ('$cardId'::uuid, '$phrase', 'ru', now()$ownerValue) RETURNING id::text",
        )
    }

    private fun oneValue(sql: String): String =
        withConnection { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    assertTrue(result.next(), "the query returned no row: $sql")
                    result.getString(1)
                }
            }
        }

    private fun update(sql: String) {
        withConnection { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }

    private fun <T> withConnection(block: (java.sql.Connection) -> T): T =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use(block)

    /**
     * The run's principals. Anonymous sessions come from the real creation
     * route (each a fresh installation principal and its one-time credential);
     * the two account principals get the `google_accounts` row that makes a
     * principal an account, which is the enrollment target the setting lists.
     * The sessions outlive the context that issued them, which is GH-155's own
     * contract, so the mode contexts below can authenticate them.
     */
    private class Principals(
        val adminId: String,
        val adminCredential: String,
        val ordinaryId: String,
        val ordinaryCredential: String,
        val installationCredential: String,
    ) {

        companion object {
            fun bootstrap(): Principals {
                val app = SpringApplicationBuilder(PhraseMatchApplication::class.java)
                    .run(
                        "--server.address=127.0.0.1",
                        "--server.port=0",
                        "--spring.datasource.url=${postgres.jdbcUrl}",
                        "--spring.datasource.username=${postgres.username}",
                        "--spring.datasource.password=${postgres.password}",
                    )
                try {
                    val port = (app as ServletWebServerApplicationContext).webServer!!.port
                    val admin = anonymousSession(port)
                    val ordinary = anonymousSession(port)
                    val installation = anonymousSession(port)
                    linkAsAccount(admin.first, "dev-administrator")
                    linkAsAccount(ordinary.first, "ordinary-account")
                    return Principals(admin.first, admin.second, ordinary.first, ordinary.second, installation.second)
                } finally {
                    app.close()
                }
            }

            /** Issues one anonymous session through the route that issues it. */
            private fun anonymousSession(port: Int): Pair<String, String> {
                val response = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/anonymous"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8),
                )
                assertEquals(201, response.statusCode(), "the anonymous session route issues the run's principals: ${response.body()}")
                val body = DomainJson.mapper.readTree(response.body())
                return body.path("principalId").asText() to body.path("credential").asText()
            }

            private fun linkAsAccount(principalId: String, subject: String) {
                DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeUpdate(
                            "INSERT INTO google_accounts (principal_id, provider_subject, email, display_name, created_at) " +
                                "VALUES ('$principalId'::uuid, '$subject', '$subject@example.invalid', '$subject', now())",
                        )
                    }
                }
            }
        }
    }
}
