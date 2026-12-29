package app.phrasematch.http

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.HistoryItem
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.identity.PrincipalDataStore
import app.phrasematch.lookup.AttemptOwner
import app.phrasematch.lookup.LookupAttemptHistory
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-156's principal-scoped data suite on real PostgreSQL, now carrying
 * GH-289's account-only history read: every test drives the production
 * application — Flyway migrates the container, the principal-scoped routes
 * are called over real HTTP against a real Tomcat, and the fixture history
 * is written through the durable-job history write interface
 * ([PrincipalDataStore.recordLookup]) — because the criteria are about the
 * whole path from a Bearer credential to a stored, owner-scoped row and back.
 *
 * - GH-289 AC1: two signed-in accounts each read
 *   `GET /api/v1/history`, and each page holds only that account's phrases.
 * - GH-289 AC2: an anonymous session's read answers 401 `unauthorized`.
 * - GH-289 AC3: a digest-owned anonymous row that has not been attached to
 *   the account is absent from the account's page.
 * - GH-156's scoping, on accounts instead of anonymous sessions:
 *   interleaved rows return only the owner's rows over both pages, and a
 *   cursor copied from the other account exposes no row of it.
 * - Reverse isolation: a legacy unowned row (V4's NULL `principal_id`) is
 *   invisible to every account, and the unscoped, session-less read it used
 *   to have is gone — an unauthenticated read answers 401.
 * - GH-156's preference isolation: an update changes only the
 *   authenticated principal's row; the other principal keeps seeing its own
 *   (default) preferences.
 * - The migration test asserts the selected fate of the legacy row — the
 *   shared PoC history stays unowned (`principal_id` NULL) and is readable
 *   by no account until it is attached.
 *
 * The routes bind the principal from the session: a final case pins that
 * every principal-scoped data route answers 401 without a resolvable
 * credential, while the preferences route still serves an anonymous
 * installation and the history route does not.
 */
@Testcontainers
class PrincipalDataIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        private val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()

        /** Fixed instants the fixture lookups are recorded at. */
        private val FIXED_LOOKUP_AT: Instant = Instant.parse("2026-01-01T00:00:00Z")
    }

    /** The contexts this suite starts, closed after each test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    // ── GH-289 AC1: each account's page holds only that account's rows ───────

    @Test
    fun accountHistoryReturnsOnlyThatAccountsRows() {
        val app = startApp()
        val accountA = createAccountSession(app.port, "gh289-ac1-a")
        val accountB = createAccountSession(app.port, "gh289-ac1-b")
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        // Interleaved lookups of the two accounts, recorded through the
        // history write interface the durable jobs use.
        val fixture = listOf(
            Triple(accountA.principalId, "gh289-ac1-a1", 1),
            Triple(accountB.principalId, "gh289-ac1-b1", 2),
            Triple(accountA.principalId, "gh289-ac1-a2", 3),
            Triple(accountB.principalId, "gh289-ac1-b2", 4),
        )
        for ((principalId, phrase, _) in fixture) {
            store.recordLookup(LookupOwnerId(principalId), cardId, phrase, SourceLanguage.RU, FIXED_LOOKUP_AT)
        }
        val idsById = storedIdsByPhrase(fixture.map { it.second })
        val aIds = fixture.filter { it.first == accountA.principalId }.map { idsById.getValue(it.second) }.toSet()
        val bIds = fixture.filter { it.first == accountB.principalId }.map { idsById.getValue(it.second) }.toSet()

        // A's first page, capped at one row: A's newest row only, and the
        // walk's cursor is A's own newer row's id — never one of B's
        // interleaved ids.
        val aFirst = getHistory(app.port, accountA.credential, "limit=1")
        assertEquals(200, aFirst.status.value())
        assertEquals(
            listOf("gh289-ac1-a2"),
            aFirst.body.path("items").map { it.path("phrase").asText() },
            "A's page holds only A's rows",
        )
        val bPhrases = fixture.filter { it.first == accountB.principalId }.map { it.second }.toSet()
        assertTrue(aFirst.body.path("items").map { it.path("phrase").asText() }.none { it in bPhrases },
            "no B row appears on A's page")
        val aNextBefore = aFirst.body.path("nextBefore").asText()
        assertEquals(idsById.getValue("gh289-ac1-a2").toString(), aNextBefore, "the cursor is A's own newest id")
        assertTrue(aNextBefore.toLong() in aIds, "nextBefore is derived from A's rows only")
        assertTrue(aNextBefore.toLong() !in bIds, "nextBefore is never one of B's ids")

        // A's walk continues to its only other row, then ends explicitly.
        val aSecond = getHistory(app.port, accountA.credential, "limit=1&before=$aNextBefore")
        assertEquals(200, aSecond.status.value())
        assertEquals(
            listOf("gh289-ac1-a1"),
            aSecond.body.path("items").map { it.path("phrase").asText() },
            "A's second page holds A's oldest row and nothing else",
        )
        assertTrue(aSecond.body.path("nextBefore").isNull, "A's walk ends explicitly")

        // B's page: only B's rows, and the same rule from the other side.
        val bPage = getHistory(app.port, accountB.credential)
        assertEquals(200, bPage.status.value())
        val bSeen = bPage.body.path("items").map { it.path("phrase").asText() }
        assertEquals(listOf("gh289-ac1-b2", "gh289-ac1-b1"), bSeen, "B's page holds only B's rows")
        val bAllIds = bPage.body.path("items").map { it.path("id").asLong() }
        assertTrue(bAllIds.all { it in bIds }, "every id on B's page is one of B's own history ids")
        assertTrue(bAllIds.none { it in aIds }, "no A id appears on B's page")
    }

    // ── GH-289 AC2: an anonymous session's read is unauthorized ──────────────

    @Test
    fun anonymousHistoryReadIsUnauthorized() {
        val app = startApp()
        val anonymous = createSession(app.port)
        val store = app.context.getBean(PrincipalDataStore::class.java)
        assertTrue(
            !store.isAccount(LookupOwnerId(anonymous.principalId)),
            "the fixture is built so the account check is the only thing that can refuse: " +
                "the session resolves, and its principal carries no google_accounts row",
        )

        val refused = getHistory(app.port, anonymous.credential)
        assertEquals(401, refused.status.value(), "an anonymous session's history read is refused")
        assertEquals("unauthorized", refused.body.path("code").asText())
        assertEquals(false, refused.body.path("retryable").asBoolean())

        // And the headerless read is the same refusal.
        val headerless = getHistoryRaw(app.port)
        assertEquals(401, headerless.statusCode(), "an unauthenticated history read is refused alike")
        assertEquals("unauthorized", readJson(headerless.body()).path("code").asText())
    }

    // ── GH-289 AC3: an unattached digest-owned row is hidden ─────────────────

    @Test
    fun unattachedDeviceHistoryIsHiddenFromAccounts() {
        val app = startApp()
        val account = createAccountSession(app.port, "gh289-ac3")
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        // The anonymous installation's own lookup, stored the way the job
        // ledger stores it: owned by the device-token digest, not by any
        // account — and attaching rows on sign-in is out of this ticket's
        // scope, so the row stays unattached.
        val device = "gh289-ac3-device-token"
        val digestOwner = DeviceTokenOwner.of(device)
        store.recordLookup(digestOwner, cardId, "gh289-ac3-digest-row", SourceLanguage.RU, FIXED_LOOKUP_AT)
        store.recordLookup(LookupOwnerId(account.principalId), cardId, "gh289-ac3-account-row", SourceLanguage.RU, FIXED_LOOKUP_AT)

        // The fixture is built so the visibility rule is the only thing at
        // play: both rows are stored, and the digest owner is not an account.
        val idsById = storedIdsByPhrase(listOf("gh289-ac3-digest-row", "gh289-ac3-account-row"))
        assertEquals(
            digestOwner.value.toString(),
            storedPrincipalIdOf(idsById.getValue("gh289-ac3-digest-row")),
            "the unattached row is stored under the device-token digest",
        )
        assertTrue(!store.isAccount(digestOwner), "the digest owner is an installation, not an account")

        val page = getHistory(app.port, account.credential)
        assertEquals(200, page.status.value())
        val phrases = page.body.path("items").map { it.path("phrase").asText() }
        assertEquals(
            listOf("gh289-ac3-account-row"),
            phrases,
            "the account's page holds its own row and not the unattached digest-owned one",
        )
        assertTrue(!("gh289-ac3-digest-row" in phrases), "the digest-owned row not yet attached is absent")
    }

    // ── GH-156 scoping on accounts: interleaved rows, one owner's walk ───────

    @Test
    fun interleavedFixtureReturnsOnlyTheOwnersRowsOverBothPages() {
        val app = startApp()
        val a = createAccountSession(app.port, "gh156-ac1-a")
        val b = createAccountSession(app.port, "gh156-ac1-b")
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        // Interleaved A and B lookups, recorded through the history write
        // interface the durable jobs will use.
        val fixture = listOf(
            Triple(a.principalId, "gh156-ac1-a1", 1),
            Triple(b.principalId, "gh156-ac1-b1", 2),
            Triple(a.principalId, "gh156-ac1-a2", 3),
            Triple(b.principalId, "gh156-ac1-b2", 4),
            Triple(a.principalId, "gh156-ac1-a3", 5),
        )
        for ((principalId, phrase, _) in fixture) {
            store.recordLookup(LookupOwnerId(principalId), cardId, phrase, SourceLanguage.RU, FIXED_LOOKUP_AT)
        }
        val idsById = storedIdsByPhrase(fixture.map { it.second })
        val aIds = fixture.filter { it.first == a.principalId }.map { idsById.getValue(it.second) }.toSet()
        val bIds = fixture.filter { it.first == b.principalId }.map { idsById.getValue(it.second) }.toSet()

        // Page one of A's history: only A's two newest rows, and the cursor
        // that continues the walk is A's own second id — derived from A's
        // rows alone, never one of B's interleaved ids.
        val first = getHistory(app.port, a.credential, "limit=2")
        assertEquals(200, first.status.value())
        val firstPhrases = first.body.path("items").map { it.path("phrase").asText() }
        assertEquals(listOf("gh156-ac1-a3", "gh156-ac1-a2"), firstPhrases, "page one holds only A's newest rows")
        val nextBefore = first.body.path("nextBefore").asText()
        assertEquals(
            idsById.getValue("gh156-ac1-a2").toString(),
            nextBefore,
            "nextBefore must be A's own id, not a B id interleaved with it",
        )
        assertTrue(nextBefore.toLong() in aIds, "nextBefore is derived from A's rows only")
        assertTrue(nextBefore.toLong() !in bIds, "nextBefore is never one of B's ids")

        // Page two continues the same owner-scoped walk: A's oldest row,
        // then the explicit end.
        val second = getHistory(app.port, a.credential, "limit=2&before=$nextBefore")
        assertEquals(200, second.status.value())
        val secondPhrases = second.body.path("items").map { it.path("phrase").asText() }
        assertEquals(listOf("gh156-ac1-a1"), secondPhrases, "page two holds A's oldest row and nothing else")
        assertTrue(second.body.path("nextBefore").isNull, "the walk ends explicitly at A's last row")

        // Over both pages, only A's rows: every id and every phrase is A's.
        val walkedPhrases = firstPhrases + secondPhrases
        val aPhrases = fixture.filter { it.first == a.principalId }.map { it.second }.toSet()
        val bPhrases = fixture.filter { it.first == b.principalId }.map { it.second }.toSet()
        assertEquals(aPhrases, walkedPhrases.toSet(), "both pages together return exactly A's rows")
        assertTrue(walkedPhrases.none { it in bPhrases }, "no B row appears on either page")
        val allIds = (first.body.path("items") + second.body.path("items")).map { it.path("id").asLong() }
        assertTrue(allIds.all { it in aIds }, "every returned id is one of A's own history ids")
    }

    // ── GH-156 scoping: a cursor copied from the other account ───────────────

    @Test
    fun aCursorCopiedFromTheOtherPrincipalDoesNotExposeItsRow() {
        val app = startApp()
        val a = createAccountSession(app.port, "gh156-ac2-a")
        val b = createAccountSession(app.port, "gh156-ac2-b")
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        val fixture = listOf(
            Triple(a.principalId, "gh156-ac2-a1", 1),
            Triple(b.principalId, "gh156-ac2-b1", 2),
            Triple(a.principalId, "gh156-ac2-a2", 3),
            Triple(b.principalId, "gh156-ac2-b2", 4),
        )
        for ((principalId, phrase, _) in fixture) {
            store.recordLookup(LookupOwnerId(principalId), cardId, phrase, SourceLanguage.RU, FIXED_LOOKUP_AT)
        }
        val idsById = storedIdsByPhrase(fixture.map { it.second })

        // A copies a cursor from B's own history — B's newer row id, which
        // sits above B's older row. An unscoped walk below that cursor would
        // return B's older row; the owner predicate must refuse it.
        val bCursor = idsById.getValue("gh156-ac2-b2")
        val scoped = getHistory(app.port, a.credential, "before=$bCursor")
        assertEquals(200, scoped.status.value())
        val phrases = scoped.body.path("items").map { it.path("phrase").asText() }
        assertEquals(
            listOf("gh156-ac2-a2", "gh156-ac2-a1"),
            phrases,
            "the cursor filters A's rows only; B's older row below the same cursor stays invisible",
        )
        assertTrue(
            phrases.none { it.startsWith("gh156-ac2-b") },
            "a cursor copied from B must not expose a B row",
        )
    }

    // ── Reverse isolation: an unowned legacy row is visible to no account ────

    @Test
    fun theLegacyUnownedRowIsVisibleToNoAccountAmongInterleavedOwnedRows() {
        val app = startApp()
        val a = createAccountSession(app.port, "gh289-legacy-a")
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        // Legacy shared-PoC rows (unowned, the way the running PoC wrote
        // them) interleaved with A's principal-owned rows in insertion
        // order, so legacy and principal ids genuinely interleave.
        insertLegacyHistoryRow(cardId, "gh289-legacy-1")
        store.recordLookup(LookupOwnerId(a.principalId), cardId, "gh289-legacy-a1", SourceLanguage.RU, FIXED_LOOKUP_AT)
        insertLegacyHistoryRow(cardId, "gh289-legacy-2")
        store.recordLookup(LookupOwnerId(a.principalId), cardId, "gh289-legacy-a2", SourceLanguage.RU, FIXED_LOOKUP_AT)
        insertLegacyHistoryRow(cardId, "gh289-legacy-3")

        val idsById = storedIdsByPhrase(
            listOf("gh289-legacy-1", "gh289-legacy-2", "gh289-legacy-3", "gh289-legacy-a1", "gh289-legacy-a2"),
        )
        val legacyIds = listOf("gh289-legacy-1", "gh289-legacy-2", "gh289-legacy-3")
            .map { idsById.getValue(it) }.toSet()
        val aIds = listOf("gh289-legacy-a1", "gh289-legacy-a2").map { idsById.getValue(it) }.toSet()

        // A's page: only A's rows, and the legacy rows interleaved above and
        // below them never appear — the owner predicate excludes a NULL
        // principal_id, and the unscoped, session-less read is gone.
        val page = getHistory(app.port, a.credential)
        assertEquals(200, page.status.value())
        val phrases = page.body.path("items").map { it.path("phrase").asText() }
        assertEquals(
            listOf("gh289-legacy-a2", "gh289-legacy-a1"),
            phrases,
            "the account's page returns only its own rows among the interleaved legacy rows",
        )
        assertTrue(phrases.none { it.startsWith("gh289-legacy-") && !it.startsWith("gh289-legacy-a") },
            "no legacy row appears on the account's page")
        val allIds = page.body.path("items").map { it.path("id").asLong() }
        assertTrue(allIds.all { it in aIds }, "every returned id is one of A's own history ids")
        assertTrue(allIds.none { it in legacyIds }, "no legacy id appears on the account's page")

        // A cursor at the newest legacy row's id — above every interleaved
        // row — still exposes no legacy row: A's whole walk comes back.
        val withLegacyCursor = getHistory(app.port, a.credential, "before=${idsById.getValue("gh289-legacy-3")}")
        assertEquals(200, withLegacyCursor.status.value())
        assertEquals(
            listOf("gh289-legacy-a2", "gh289-legacy-a1"),
            withLegacyCursor.body.path("items").map { it.path("phrase").asText() },
            "even under the newest legacy row's id as a cursor the account sees only its own rows",
        )

        // The unscoped path is gone: a read with no credential is refused.
        val sessionless = getHistoryRaw(app.port)
        assertEquals(401, sessionless.statusCode(), "the unscoped, session-less history read no longer exists")
        assertEquals("unauthorized", readJson(sessionless.body()).path("code").asText())
    }

    // ── GH-156's preference isolation: an update changes only its row ────────

    @Test
    fun aPreferenceUpdateChangesOnlyTheAuthenticatedPrincipalRow() {
        val app = startApp()
        val a = createSession(app.port)
        val b = createSession(app.port)

        // B, who has never saved, reads the approved defaults.
        val bDefaults = getPreferences(app.port, b.credential)
        assertEquals(200, bDefaults.status.value())
        assertEquals(
            """{"targetLanguages":["de","en"],"uiLanguage":"en"}""",
            bDefaults.body.toString(),
            "a principal without a stored row reads the approved defaults",
        )

        // A updates its targets and UI language; the answer is what A stored.
        val updated = putPreferences(app.port, a.credential, """{"targetLanguages":["en"],"uiLanguage":"fr"}""")
        assertEquals(200, updated.status.value())
        assertEquals(
            """{"targetLanguages":["en"],"uiLanguage":"fr"}""",
            updated.body.toString(),
            "the update answers with the stored result",
        )

        // A reads back its own update; B still sees its own preferences.
        val aRead = getPreferences(app.port, a.credential)
        assertEquals(
            """{"targetLanguages":["en"],"uiLanguage":"fr"}""",
            aRead.body.toString(),
            "A reads back the preferences it saved",
        )
        val bAfter = getPreferences(app.port, b.credential)
        assertEquals(
            """{"targetLanguages":["de","en"],"uiLanguage":"en"}""",
            bAfter.body.toString(),
            "B still sees its own preferences after A's update",
        )

        // At the storage level, A's update wrote exactly one row — A's — and
        // B's later update touched only B's row.
        val afterA = storedPreferenceOwners()
        assertEquals(listOf(a.principalId).sorted(), afterA, "A's update created only A's preferences row")

        // A saves a different document. The upsert must rewrite A's existing
        // row rather than insert a second one.
        val rewritten = putPreferences(app.port, a.credential, """{"targetLanguages":["de"],"uiLanguage":"en"}""")
        assertEquals(200, rewritten.status.value())
        assertEquals(
            """{"targetLanguages":["de"],"uiLanguage":"en"}""",
            rewritten.body.toString(),
            "A's rewrite answers with the stored result",
        )
        val aRewritten = getPreferences(app.port, a.credential)
        assertEquals(200, aRewritten.status.value())
        assertEquals(
            """{"targetLanguages":["de"],"uiLanguage":"en"}""",
            aRewritten.body.toString(),
            "A reads back the second document it saved",
        )
        assertEquals(
            listOf(a.principalId).sorted(),
            storedPreferenceOwners(),
            "A's rewrite left exactly one preferences row, still A's",
        )

        putPreferences(app.port, b.credential, """{"targetLanguages":["de"],"uiLanguage":"de"}""")
        assertEquals(
            listOf(a.principalId, b.principalId).sorted(),
            storedPreferenceOwners(),
            "both principals now hold their own row",
        )
        val aStill = getPreferences(app.port, a.credential)
        assertEquals(
            """{"targetLanguages":["de"],"uiLanguage":"en"}""",
            aStill.body.toString(),
            "B's update left A's rewritten row untouched",
        )
    }

    // ── The migration's fate of the legacy row under the account read ────────

    @Test
    fun theMigrationLeavesTheLegacyRowUnownedAndServedToNoAccount() {
        // A database of its own so the migration can be observed step by
        // step: stop at V3, write the legacy row the way the running PoC
        // would have, then migrate to the present.
        val legacy = PostgreSQLContainer(POSTGRES_TEST_IMAGE)
        legacy.start()
        try {
            Flyway.configure()
                .dataSource(legacy.jdbcUrl, legacy.username, legacy.password)
                .locations("classpath:db/migration")
                .target("3")
                .load()
                .migrate()

            // The legacy row: a shared PoC history entry with no principal —
            // the V1 shape, before the scoping column exists.
            val legacyCardId = UUID.randomUUID()
            DriverManager.getConnection(legacy.jdbcUrl, legacy.username, legacy.password).use { connection ->
                connection.prepareStatement(
                    """
                    INSERT INTO card_documents
                        (id, source_language, normalized_phrase, content, revision, origin, updated_at)
                    VALUES (?, 'ru', 'gh156 legacy phrase', '{}'::jsonb, 1, 'seed', '2026-01-01T00:00:00Z'::timestamptz)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, legacyCardId)
                    statement.execute()
                }
                connection.prepareStatement(
                    """
                    INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at)
                    VALUES (?, 'gh156-legacy', 'ru', '2026-01-01T00:00:00Z'::timestamptz)
                    """.trimIndent(),
                ).use {
                    it.setObject(1, legacyCardId)
                    it.execute()
                }
            }

            // Migrate to the present: V4 runs over the legacy row.
            Flyway.configure()
                .dataSource(legacy.jdbcUrl, legacy.username, legacy.password)
                .locations("classpath:db/migration")
                .load()
                .migrate()

            // The selected fate (Default A): the legacy row survives, keeps a
            // NULL owner, and is transferred to no one.
            DriverManager.getConnection(legacy.jdbcUrl, legacy.username, legacy.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(
                        "SELECT principal_id FROM lookup_history WHERE phrase = 'gh156-legacy'",
                    ).use { result ->
                        assertTrue(result.next(), "the legacy row survives the migration")
                        assertNull(result.getObject("principal_id"), "the legacy row keeps a NULL owner")
                        assertTrue(!result.next(), "exactly one legacy row")
                    }
                }
            }

            val app = startApp(
                jdbcUrl = legacy.jdbcUrl,
                username = legacy.username,
                password = legacy.password,
            )

            // The unscoped, session-less read is gone...
            val sessionless = getHistoryRaw(app.port)
            assertEquals(401, sessionless.statusCode(), "the history read now answers account sessions only")
            assertEquals("unauthorized", readJson(sessionless.body()).path("code").asText())

            // ...and no account sees the unowned legacy row, not even with
            // its id copied as a cursor: it belongs to nobody until a later
            // ticket attaches it.
            val account = createAccountSession(app.port, "gh156-legacy-account", legacy.jdbcUrl, legacy.username, legacy.password)
            val scoped = getHistory(app.port, account.credential)
            assertEquals(200, scoped.status.value())
            assertEquals(
                emptyList<String>(),
                scoped.body.path("items").map { it.path("phrase").asText() },
                "the unowned legacy row is invisible to the account",
            )
            assertTrue(scoped.body.path("nextBefore").isNull, "an empty scoped history ends explicitly")
        } finally {
            legacy.stop()
        }
    }

    // ── The principal is bound on every principal-scoped data route ─────────

    @Test
    fun everyPrincipalDataRouteRefusesACallerWithoutAResolvedSession() {
        val app = startApp()
        val anonymous = createSession(app.port)
        val account = createAccountSession(app.port, "gh289-refusals")

        val refusals = listOf(
            http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/history")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            ),
            http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/preferences")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            ),
            http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.port}/api/v1/preferences"))
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString("""{"targetLanguages":["de"],"uiLanguage":"de"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            ),
        )
        for (refused in refusals) {
            assertEquals(401, refused.statusCode(), "a headerless request must be refused")
            assertEquals("unauthorized", readJson(refused.body()).path("code").asText())
        }

        val unknown = getHistory(app.port, "not-a-real-credential")
        assertEquals(401, unknown.status.value(), "an unknown credential is refused alike")
        assertEquals("unauthorized", unknown.body.path("code").asText())

        // The positive controls: the issued credentials bind the principal on
        // the routes each one serves — the account reads its history, and the
        // preferences route still serves the anonymous installation.
        assertEquals(200, getHistory(app.port, account.credential).status.value())
        assertEquals(200, getPreferences(app.port, anonymous.credential).status.value())
    }

    // ── GH-399 AC30: a failed attempt surfaces with a null cardId ────────────

    @Test
    fun historyPageIncludesFailedAttemptWithNullCardId() {
        val app = startApp()
        val account = createAccountSession(app.port, "gh399-ac30")
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val attempts = app.context.getBean(LookupAttemptHistory::class.java)
        val cardId = firstStoredCardId()

        store.recordLookup(
            LookupOwnerId(account.principalId), cardId, "gh399-ac30-done", SourceLanguage.RU, FIXED_LOOKUP_AT,
        )
        attempts.recordAttempt(
            AttemptOwner.Account(account.principalId),
            "gh399-ac30-refused",
            "ru",
            "invalid_request",
            FIXED_LOOKUP_AT,
        )

        val page = getHistory(app.port, account.credential)
        assertEquals(200, page.status.value())
        val items = page.body.path("items")
        assertEquals(2, items.size(), "the account's page holds the completed lookup and the refused attempt")
        val failed = items.single { it.path("phrase").asText() == "gh399-ac30-refused" }
        assertTrue(failed.path("cardId").isNull, "the failed attempt's cardId is null")
        assertEquals("invalid_request", failed.path("outcome").asText(), "the failed attempt names its outcome")
        assertEquals("ru", failed.path("sourceLanguage").asText(), "the failed attempt keeps its source language")
        val done = items.single { it.path("phrase").asText() == "gh399-ac30-done" }
        assertTrue(done.path("cardId").isTextual, "the completed lookup still carries its card")
        assertEquals("completed", done.path("outcome").asText(), "the completed lookup's outcome is completed")
    }

    // ── GH-399 AC31: the domain still requires a card for a completed item ───

    @Test
    fun completedHistoryItemStillRequiresCardId() {
        assertThrows(IllegalArgumentException::class.java, {
            HistoryItem(
                id = "1",
                cardId = null,
                phrase = "gh399-ac31",
                sourceLanguage = "ru",
                lookedUpAt = FIXED_LOOKUP_AT,
                outcome = "completed",
            )
        }, "a completed history item without a cardId violates the invariant")
    }

    // ── GH-399 AC32: a completed row with no card is hidden ──────────────────

    @Test
    fun completedRowWithoutACardIsHidden() {
        val app = startApp()
        val account = createAccountSession(app.port, "gh399-ac32")
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        store.recordLookup(
            LookupOwnerId(account.principalId), cardId, "gh399-ac32-visible", SourceLanguage.RU, FIXED_LOOKUP_AT,
        )
        // A row no production writer writes — outcome completed with no card —
        // planted raw, the way a legacy row is: the read filter must hide it.
        insertHistoryRow(
            principalId = account.principalId,
            deviceOwnerId = null,
            cardId = null,
            phrase = "gh399-ac32-cardless-completed",
            sourceLanguage = "ru",
            outcome = "completed",
        )

        val page = getHistory(app.port, account.credential)
        assertEquals(200, page.status.value())
        assertEquals(
            listOf("gh399-ac32-visible"),
            page.body.path("items").map { it.path("phrase").asText() },
            "a completed row whose card is null is hidden from the page",
        )
    }

    // ── GH-399 AC42: anonymous history is the unattached rows only ───────────

    @Test
    fun anonymousHistoryReadRequiresNullPrincipal() {
        val app = startApp()
        val attempts = app.context.getBean(LookupAttemptHistory::class.java)
        val device = "gh399-ac42-device-token"
        val digestOwner = DeviceTokenOwner.of(device)
        val accountId = UUID.randomUUID()

        // Unattached: principal_id and device_owner_id both the device owner.
        attempts.recordAttempt(
            AttemptOwner.Device(digestOwner),
            "gh399-ac42-unattached",
            "ru",
            "invalid_request",
            FIXED_LOOKUP_AT,
        )
        // Attached to an account: principal_id moved, device_owner_id kept.
        insertHistoryRow(
            principalId = accountId,
            deviceOwnerId = digestOwner.value,
            cardId = firstStoredCardId(),
            phrase = "gh399-ac42-attached",
            sourceLanguage = "ru",
            outcome = "completed",
        )

        val page = app.context.getBean(PrincipalDataStore::class.java)
            .pageAnonymousHistory(digestOwner, limit = 50, before = null)
        assertEquals(
            listOf("gh399-ac42-unattached"),
            page.items.map { it.phrase },
            "anonymous history holds only the rows still owned by the device itself",
        )
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /**
     * Starts the production application on an ephemeral port against [jdbcUrl]
     * (the shared test container by default), with Flyway migrating and the
     * seed cards loading as they do in production.
     */
    private fun startApp(
        jdbcUrl: String = postgres.jdbcUrl,
        username: String = postgres.username,
        password: String = postgres.password,
    ): StartedApp {
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java)
            .run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=$jdbcUrl",
                "--spring.datasource.username=$username",
                "--spring.datasource.password=$password",
            )
        startedApps += context
        val port = (context as ServletWebServerApplicationContext).webServer!!.port
        return StartedApp(context, port)
    }

    private class StartedApp(val context: ConfigurableApplicationContext, val port: Int)

    private data class Session(val principalId: UUID, val credential: String)

    private data class HttpResult(val status: org.springframework.http.HttpStatusCode, val body: JsonNode)

    private fun createSession(port: Int): Session {
        val response = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/anonymous"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(201, response.statusCode(), "session creation answers 201")
        val body = readJson(response.body())
        return Session(UUID.fromString(body.path("principalId").asText()), body.path("credential").asText())
    }

    /**
     * One account session, written the way the sign-in exchange leaves it: a
     * `google_accounts` row for a fresh principal and a current
     * `anonymous_sessions` row naming that principal, with the credential
     * stored as the SHA-256 verifier `SessionService.resolve` probes. The
     * subject and email are unique per scenario, so each test's account is
     * its own in the database.
     */
    private fun createAccountSession(
        port: Int,
        scenario: String,
        jdbcUrl: String = postgres.jdbcUrl,
        username: String = postgres.username,
        password: String = postgres.password,
    ): Session {
        val principalId = UUID.randomUUID()
        val credential = app.phrasematch.identity.SessionService.newCredential()
        DriverManager.getConnection(jdbcUrl, username, password).use { connection ->
            connection.prepareStatement(
                "INSERT INTO google_accounts (principal_id, provider_subject, email, created_at) " +
                    "VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
            ).use { statement ->
                statement.setObject(1, principalId)
                statement.setString(2, "$scenario-subject")
                statement.setString(3, "$scenario@example.com")
                statement.execute()
            }
            connection.prepareStatement(
                "INSERT INTO anonymous_sessions (id, principal_id, credential_verifier, created_at, expires_at) " +
                    "VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + interval '1 day')",
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, principalId)
                statement.setString(3, app.phrasematch.identity.SessionService.verifierOf(credential))
                statement.execute()
            }
        }
        return Session(principalId, credential)
    }

    private fun getHistory(port: Int, credential: String, query: String? = null): HttpResult {
        val url = "http://127.0.0.1:$port/api/v1/history" + (query?.let { "?$it" } ?: "")
        return send(
            HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer $credential")
                .GET()
                .build(),
        )
    }

    /** The history read with no credential at all. */
    private fun getHistoryRaw(port: Int): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/history")).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun getPreferences(port: Int, credential: String): HttpResult {
        return send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/preferences"))
                .header("Authorization", "Bearer $credential")
                .GET()
                .build(),
        )
    }

    private fun putPreferences(port: Int, credential: String, json: String): HttpResult {
        return send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/preferences"))
                .header("Authorization", "Bearer $credential")
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json))
                .build(),
        )
    }

    private fun send(request: HttpRequest): HttpResult {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return HttpResult(org.springframework.http.HttpStatusCode.valueOf(response.statusCode()), readJson(response.body()))
    }

    private fun readJson(body: String): JsonNode = DomainJson.mapper.readTree(body)

    /** A shared-PoC history row the way the running PoC wrote it: no principal. */
    private fun insertLegacyHistoryRow(cardId: UUID, phrase: String) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement(
                "INSERT INTO lookup_history (card_id, phrase, source_language, looked_up_at) " +
                    "VALUES (?, ?, 'ru', '2026-01-01T00:00:00Z'::timestamptz)",
            ).use { statement ->
                statement.setObject(1, cardId)
                statement.setString(2, phrase)
                statement.execute()
            }
        }
    }

    /**
     * One history row written raw, so a fixture can plant a shape no
     * production writer produces — a completed row with no card, or an
     * attached row with both owner columns set. The `::uuid`/`::text` casts
     * keep a null parameter typed for PostgreSQL.
     */
    private fun insertHistoryRow(
        principalId: UUID?,
        deviceOwnerId: UUID?,
        cardId: UUID?,
        phrase: String,
        sourceLanguage: String?,
        outcome: String,
    ) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement(
                "INSERT INTO lookup_history (principal_id, device_owner_id, card_id, phrase, source_language, " +
                    "looked_up_at, outcome) VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?::text, " +
                    "'2026-01-01T00:00:00Z'::timestamptz, ?)",
            ).use { statement ->
                statement.setObject(1, principalId)
                statement.setObject(2, deviceOwnerId)
                statement.setObject(3, cardId)
                statement.setString(4, phrase)
                statement.setString(5, sourceLanguage)
                statement.setString(6, outcome)
                statement.execute()
            }
        }
    }

    /** Any stored card id: the fixture history rows hang off a real card. */
    private fun firstStoredCardId(): UUID =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT id FROM card_documents ORDER BY id LIMIT 1").use { result ->
                    assertTrue(result.next(), "the seeded cards must be stored")
                    result.getObject("id", UUID::class.java)
                }
            }
        }

    /** The stored history id of each named fixture phrase. */
    private fun storedIdsByPhrase(phrases: List<String>): Map<String, Long> {
        val placeholders = phrases.joinToString(", ") { "?" }
        return DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement(
                "SELECT phrase, id FROM lookup_history WHERE phrase IN ($placeholders)",
            ).use { statement ->
                phrases.forEachIndexed { index, phrase -> statement.setString(index + 1, phrase) }
                statement.executeQuery().use { result ->
                    val found = mutableMapOf<String, Long>()
                    while (result.next()) {
                        found[result.getString("phrase")] = result.getLong("id")
                    }
                    assertEquals(phrases.toSet(), found.keys, "every fixture phrase must be stored exactly once")
                    found
                }
            }
        }
    }

    /** The stored row's `principal_id` as text, or null when the row is unowned. */
    private fun storedPrincipalIdOf(historyId: Long): String? =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.prepareStatement("SELECT principal_id::text FROM lookup_history WHERE id = ?").use { statement ->
                statement.setLong(1, historyId)
                statement.executeQuery().use { result ->
                    assertTrue(result.next(), "the fixture history row must be stored")
                    result.getString("principal_id")
                }
            }
        }

    /** The principals holding a preferences row, in row order. */
    private fun storedPreferenceOwners(): List<UUID> =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT principal_id FROM principal_preferences ORDER BY principal_id").use { result ->
                    val owners = mutableListOf<UUID>()
                    while (result.next()) {
                        owners += result.getObject("principal_id", UUID::class.java)
                    }
                    owners.sorted()
                }
            }
        }
}