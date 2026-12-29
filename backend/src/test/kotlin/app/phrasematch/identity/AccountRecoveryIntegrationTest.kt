package app.phrasematch.identity

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.http.DeviceTokenOwner
import app.phrasematch.storage.POSTGRES_TEST_IMAGE
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpStatusCode
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * GH-290's account-recovery suite on real PostgreSQL: every test drives the
 * production application — Flyway migrates the container (including V6's
 * `deletion_requested_at` column), [SeedCards] seeds it, and the routes are
 * called over real HTTP against a real Tomcat — because the criteria are about
 * the whole path from an HTTP request to stored rows. The harness is the one
 * the deletion suite uses: the same deterministic fake verifier (a token
 * string maps to a [VerifiedGoogleIdentity] carrying the nonce the nonce
 * route just issued), the same fixed clock, and `deletion_requested_at` set
 * with SQL relative to that fixed clock, so the recovery window's boundary is
 * judged against instants this suite controls.
 *
 * The criteria these cases pin:
 * - AC1 (`signing in during the window offers the restore and writes
 *   nothing`): a sign-in to an account deleted 29 days before the clock
 *   answers 409 `account_deletion_pending` — not retryable — and leaves
 *   `deletion_requested_at`, `display_name`, and the account, session, and
 *   nonce row counts unchanged, the offer's nonce spendable by the
 *   confirmation;
 * - AC2 (`confirming restores the account with the same principal`): posting
 *   the same token to the restore route then answers 201 with the original
 *   principalId, sets `deletion_requested_at` to NULL, spends the nonce, and
 *   the account's earlier history is readable with the new credential;
 * - AC3 (`the window closes at exactly thirty days`): with
 *   `deletion_requested_at` 30 days minus one microsecond before the clock,
 *   `/google` answers 409 and `/restore` 201; with exactly 30 days, both
 *   answer 401 and write nothing — the boundary is `createdAt -
 *   RECOVERY_WINDOW` itself, not a microsecond past it;
 * - AC4 (`restore on an active account is a normal sign in`): `/restore` on
 *   an account whose `deletion_requested_at` is NULL answers 201 with its
 *   principalId, exactly like the sign-in route;
 * - AC5 (`restore needs the same session and nonce as sign in`): `/restore`
 *   with no Bearer credential, or with a token whose nonce was not issued to
 *   the calling session, answers 401 and leaves `deletion_requested_at`
 *   unchanged.
 *
 * AC6 (the closed error code table) is pinned by
 * `CardValidationTest.apiErrorCodesCarryTheContractStatusesAndRetryability`.
 *
 * The container database is shared by the suite, so every assertion about
 * counts is scoped to the principals or the provider subject its own test
 * created.
 */
@Testcontainers
class AccountRecoveryIntegrationTest {

    private companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        private val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()

        /** Every instant in this suite comes from a clock fixed at this value:
         *  the fraction is deliberately finer than a microsecond, so the
         *  truncation `timestamptz` needs is visible in what is stored. */
        val FIXED_NOW: Instant = Instant.parse("2026-01-01T00:00:00.123456789Z")

        /** What PostgreSQL keeps of [FIXED_NOW]: the instant every exchange,
         *  nonce, and window boundary in this suite is judged against. */
        val STORED_NOW: Instant = FIXED_NOW.truncatedTo(ChronoUnit.MICROS)

        /** The confirmation body the deletion route's success case submits. */
        const val CONFIRMED = """{"confirm":"DELETE"}"""

        /** The 409 envelope's fixed wording. */
        const val OFFER_MESSAGE = "this account is scheduled for deletion; confirm to restore it"
    }

    /** The contexts this suite starts, closed after each test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    // ── AC1: the sign-in route offers the restore and writes nothing ─────────

    @Test
    fun `signing in during the window offers the restore and writes nothing`() {
        val subject = newSubject()
        val app = startApp()

        // A real account, a real confirmed delete — which marks the row and
        // revokes its sessions — and the request aged to 29 days before the
        // fixed clock, inside the 30-day window.
        val account = signedInAccount(app, subject)
        val deleted = deleteAccount(app.port, account.credential, CONFIRMED)
        assertEquals(204, deleted.status.value(), "the confirmed delete answers 204, got: $deleted")
        val pending = STORED_NOW.minus(Duration.ofDays(29))
        assertEquals(1, setDeletionRequestedAt(subject, pending), "the test aged the one account row")
        assertEquals(pending, deletionRequestedAt(subject), "the aged request is what the window judges")

        // A fresh installation signs in to the pending account, carrying a
        // different display profile so the unchanged `display_name` below
        // proves the offer wrote nothing.
        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val token = "gh290-offer-token-" + UUID.randomUUID()
        val nonce = prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan.new@example.com", "Rowan Newname"))

        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")
        val noncesBefore = rowCount("SELECT count(*) FROM google_sign_in_nonces")

        val offered = exchange(app.port, installation.credential, token)
        assertEquals(409, offered.status.value(), "AC1: the sign-in offers the restore, got: $offered")
        assertEquals("account_deletion_pending", offered.body.path("code").asText(), "AC1: the offer's envelope code")
        assertEquals(false, offered.body.path("retryable").asBoolean(), "AC1: the offer is not retryable")
        assertEquals(OFFER_MESSAGE, offered.body.path("message").asText(), "AC1: the offer's fixed wording")

        assertEquals(pending, deletionRequestedAt(subject), "AC1: deletion_requested_at is unchanged")
        assertEquals(
            listOf(listOf("rowan@example.com", "Rowan Writer")),
            rows("SELECT email, display_name FROM google_accounts WHERE provider_subject = ?", subject),
            "AC1: the offer rolled the profile refresh back with the transaction",
        )
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "AC1: no account row written")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "AC1: no session row written")
        assertEquals(noncesBefore, rowCount("SELECT count(*) FROM google_sign_in_nonces"), "AC1: no nonce row written")
        assertEquals(
            200,
            current(app.port, installation.credential).status.value(),
            "AC1: the offer left the caller's own session current",
        )
        // The offer's nonce is still spendable: the 409 rolled the exchange's
        // transaction back, nonce consumption included, so the same token can
        // confirm (AC2 proves the confirmation itself).
        assertEquals(
            1,
            rowCount(
                "SELECT count(*) FROM google_sign_in_nonces WHERE nonce_verifier = ?",
                SessionService.verifierOf(nonce),
            ),
            "AC1: the offer's nonce row survived the rolled-back transaction",
        )
    }

    // ── AC2: confirming restores the account with the same principal ─────────

    @Test
    fun `confirming restores the account with the same principal`() {
        val subject = newSubject()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        val account = signedInAccount(app, subject)
        // The account's history before the delete: rows the restore has to
        // leave readable.
        val phrase = "gh290-ac2-lookup-" + UUID.randomUUID()
        store.recordLookup(LookupOwnerId(UUID.fromString(account.principalId)), cardId, phrase, SourceLanguage.RU, FIXED_NOW)
        assertEquals(204, deleteAccount(app.port, account.credential, CONFIRMED).status.value())
        val pending = STORED_NOW.minus(Duration.ofDays(29))
        assertEquals(1, setDeletionRequestedAt(subject, pending))

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val token = "gh290-restore-token-" + UUID.randomUUID()
        val nonce = prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))

        // Step one, the offer: 409, nothing written.
        val offered = exchange(app.port, installation.credential, token)
        assertEquals(409, offered.status.value(), "the sign-in offers the restore first, got: $offered")

        // Step two, the confirmation: the same request, to the restore route.
        val restored = restore(app.port, installation.credential, token)
        assertEquals(201, restored.status.value(), "AC2: the confirmation answers 201, got: $restored")
        val issued = issuedOf(restored)
        assertEquals(account.principalId, issued.principalId, "AC2: the restore lands on the original principal")
        assertNotEquals(account.credential, issued.credential, "AC2: and a fresh credential")
        assertEquals(
            STORED_NOW.plus(SessionService.SESSION_TTL),
            issued.expiresAt,
            "AC2: the restored session lives as long as any other, from the injected clock",
        )
        assertNull(deletionRequestedAt(subject), "AC2: deletion_requested_at is NULL after the restore")
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_sign_in_nonces WHERE nonce_verifier = ?", SessionService.verifierOf(nonce)),
            "AC2: the confirmation is what spends the offer's nonce",
        )

        // The restored account is whole: its credential resolves to it, and
        // the history it owned before the delete is readable with it.
        assertEquals(200, current(app.port, issued.credential).status.value())
        assertEquals(
            account.principalId,
            current(app.port, issued.credential).body.path("principalId").asText(),
        )
        val history = getHistory(app.port, issued.credential)
        assertEquals(200, history.status.value(), "AC2: the history route answers the restored session")
        assertTrue(
            phrase in historyPhrases(app.port, issued.credential),
            "AC2: the account's earlier history is readable with the new credential: ${historyPhrases(app.port, issued.credential)}",
        )
    }

    // ── GH-399 AC39: a restore with a device token attaches digest history ───

    @Test
    fun restoreWithDeviceTokenAttachesDeviceHistory() {
        val subject = newSubject()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()
        val deviceToken = "gh399-ac39-device-token"
        val digestOwner = DeviceTokenOwner.of(deviceToken)

        val account = signedInAccount(app, subject)
        assertEquals(204, deleteAccount(app.port, account.credential, CONFIRMED).status.value())
        assertEquals(1, setDeletionRequestedAt(subject, STORED_NOW.minus(Duration.ofDays(29))))

        // The device owner's history, stored under the digest in both owner
        // columns while the account sits in its deletion window.
        val phrase = "gh399-ac39-digest-lookup"
        store.recordLookup(digestOwner, cardId, phrase, SourceLanguage.RU, FIXED_NOW)

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val token = "gh399-ac39-restore-token-" + UUID.randomUUID()
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val restored = restoreWithDeviceToken(app.port, installation.credential, token, deviceToken)

        assertEquals(201, restored.status.value(), "AC39: the restore with a device token answers 201, got: $restored")
        assertEquals(
            account.principalId,
            issuedOf(restored).principalId,
            "AC39: the restore lands on the original principal",
        )
        assertNull(deletionRequestedAt(subject), "AC39: deletion_requested_at is NULL after the restore")
        assertEquals(
            listOf(listOf(account.principalId, digestOwner.value.toString())),
            rows("SELECT principal_id::text, device_owner_id::text FROM lookup_history WHERE phrase = ?", phrase),
            "AC39: the restore moved the digest-owned row to the account, keeping its device owner",
        )
    }

    // ── AC3: the window closes at exactly thirty days ────────────────────────

    @Test
    fun `the window closes at exactly thirty days`() {
        val subject = newSubject()
        val app = startApp()
        signedInAccount(app, subject)

        // One microsecond inside the window: the request sits 30 days minus
        // one microsecond before the clock, so it is still after the cutoff
        // `createdAt - RECOVERY_WINDOW`.
        val openByOneMicro = STORED_NOW.minus(Duration.ofDays(30)).plus(1, ChronoUnit.MICROS)
        assertEquals(1, setDeletionRequestedAt(subject, openByOneMicro))

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val token = "gh290-boundary-open-token-" + UUID.randomUUID()
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))

        val offered = exchange(app.port, installation.credential, token)
        assertEquals(409, offered.status.value(), "AC3: one microsecond inside the window still offers the restore, got: $offered")
        assertEquals("account_deletion_pending", offered.body.path("code").asText())

        val restored = restore(app.port, installation.credential, token)
        assertEquals(201, restored.status.value(), "AC3: and one microsecond inside the window still restores, got: $restored")
        assertNull(deletionRequestedAt(subject), "AC3: the restore cleared the request")

        // Exactly thirty days: the request sits at the cutoff itself, which
        // `isAfter` does not include — both routes refuse and write nothing.
        val exactlyClosed = STORED_NOW.minus(Duration.ofDays(30))
        assertEquals(1, setDeletionRequestedAt(subject, exactlyClosed))

        val second = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val closedToken = "gh290-boundary-closed-token-" + UUID.randomUUID()
        prepareSignIn(app, second.credential, closedToken, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")
        val noncesBefore = rowCount("SELECT count(*) FROM google_sign_in_nonces")

        val refusedSignIn = exchange(app.port, second.credential, closedToken)
        assertEquals(401, refusedSignIn.status.value(), "AC3: at exactly thirty days the sign-in is the 401, got: $refusedSignIn")
        assertEquals("unauthorized", refusedSignIn.body.path("code").asText())
        assertEquals(false, refusedSignIn.body.path("retryable").asBoolean())

        // The same token, unspent: the closed-window refusal rolled the
        // transaction back like every other refusal in the exchange.
        val refusedRestore = restore(app.port, second.credential, closedToken)
        assertEquals(401, refusedRestore.status.value(), "AC3: and the restore route is the same 401, got: $refusedRestore")
        assertEquals("unauthorized", refusedRestore.body.path("code").asText())

        assertEquals(exactlyClosed, deletionRequestedAt(subject), "AC3: neither refusal touched the column")
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "AC3: nothing written")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "AC3: nothing written")
        assertEquals(noncesBefore, rowCount("SELECT count(*) FROM google_sign_in_nonces"), "AC3: the nonces rolled back unspent")
        assertEquals(
            200,
            current(app.port, second.credential).status.value(),
            "AC3: the caller's session is still current after both refusals",
        )
    }

    // ── AC4: restore on an active account is a normal sign in ────────────────

    @Test
    fun `restore on an active account is a normal sign in`() {
        val subject = newSubject()
        val app = startApp()

        // An account that is not pending deletion: its
        // `deletion_requested_at` was never set.
        val account = signedInAccount(app, subject)
        assertNull(deletionRequestedAt(subject), "the account is active before the restore")

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val token = "gh290-active-token-" + UUID.randomUUID()
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))

        val restored = restore(app.port, installation.credential, token)
        assertEquals(201, restored.status.value(), "AC4: the restore route signs an active account in, got: $restored")
        val issued = issuedOf(restored)
        assertEquals(account.principalId, issued.principalId, "AC4: with its principalId, like the sign-in route")
        assertNotEquals(account.credential, issued.credential, "AC4: and a fresh credential")
        assertNull(deletionRequestedAt(subject), "AC4: the column stays NULL")
        assertEquals(
            401,
            current(app.port, installation.credential).status.value(),
            "AC4: it rotated the installation's session out, exactly like the sign-in route",
        )
        assertEquals(200, current(app.port, issued.credential).status.value())
        assertEquals(
            account.principalId,
            current(app.port, issued.credential).body.path("principalId").asText(),
        )
    }

    // ── AC5: restore needs the same session and nonce as sign in ─────────────

    @Test
    fun `restore needs the same session and nonce as sign in`() {
        val subject = newSubject()
        val app = startApp()
        val account = signedInAccount(app, subject)
        assertEquals(204, deleteAccount(app.port, account.credential, CONFIRMED).status.value())
        val pending = STORED_NOW.minus(Duration.ofDays(29))
        assertEquals(1, setDeletionRequestedAt(subject, pending))

        // No Bearer credential at all: the route's own 401, before the body
        // or the exchange are reached.
        val unauthenticated = restoreBody(app.port, null, """{"idToken":"gh290-any-token"}""")
        assertEquals(401, unauthenticated.status.value(), "AC5: the restore route needs a session credential, got: $unauthenticated")
        assertEquals("unauthorized", unauthenticated.body.path("code").asText())
        assertEquals(pending, deletionRequestedAt(subject), "AC5: the column is unchanged")

        // A token whose nonce was issued to another session: the exchange's
        // own nonce rule, unchanged by the restore route.
        val issuedTo = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val ownToken = "gh290-own-nonce-token-" + UUID.randomUUID()
        val ownNonce = prepareSignIn(app, issuedTo.credential, ownToken, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val caller = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val foreignToken = "gh290-foreign-nonce-token-" + UUID.randomUUID()
        app.tokens[foreignToken] = VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer").copy(nonce = ownNonce)

        val refused = restore(app.port, caller.credential, foreignToken)
        assertEquals(401, refused.status.value(), "AC5: a nonce not issued to the calling session is refused, got: $refused")
        assertEquals("unauthorized", refused.body.path("code").asText())
        assertEquals(pending, deletionRequestedAt(subject), "AC5: the column is unchanged")
        assertEquals(
            1,
            rowCount("SELECT count(*) FROM google_sign_in_nonces WHERE nonce_verifier = ?", SessionService.verifierOf(ownNonce)),
            "AC5: the refusal did not spend the foreign nonce",
        )

        // Positive control: the refusals changed nothing, so the session the
        // nonce was issued to still confirms the restore with its own token.
        val restored = restore(app.port, issuedTo.credential, ownToken)
        assertEquals(201, restored.status.value(), "AC5: the nonce's own session restores, got: $restored")
        assertEquals(account.principalId, issuedOf(restored).principalId)
        assertNull(deletionRequestedAt(subject), "AC5: the confirmation is what clears the column")
    }

    // ── regression: a deletion racing an ordinary sign-in is not bypassed ────

    /**
     * PR #307's review: the exchange used to read `deletion_requested_at`
     * without locking the account row, so a normal sign-in could read a NULL
     * snapshot, a concurrent deletion could then mark the account and revoke
     * its sessions, and the sign-in would still refresh the profile and
     * insert a fresh session — leaving the account pending deletion with a
     * usable credential, bypassing the confirmation the route offers. The
     * store now reads the principal id and the deletion request in one
     * `SELECT ... FOR UPDATE` and holds that lock through the session
     * issuance, so either the sign-in judges the deletion the delete
     * committed, or the delete waits for the sign-in's transaction.
     *
     * Deterministic on PostgreSQL: an out-of-application transaction locks
     * the account row with `SELECT ... FOR UPDATE` — which, unlike an
     * `UPDATE`, sets no `xmax`, so the exchange's `ON CONFLICT DO NOTHING`
     * insert skips without waiting — starts the sign-in, and observes it
     * blocked on the row's lock before marking the deletion and committing.
     * The fixed store is blocked at its locked read, before judging the
     * deletion, and answers the 409 offer; the unfixed store — which had
     * already read the deletion request as NULL — is blocked one statement
     * later, on the profile refresh's `UPDATE`, and would answer the
     * bypassing 201 with a session inserted behind the committed deletion.
     */
    @Test
    fun `a deletion racing an ordinary sign in cannot be bypassed`() {
        val subject = newSubject()
        val app = startApp()
        val account = signedInAccount(app, subject)

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val token = "gh290-race-token-" + UUID.randomUUID()
        val nonce = prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val pending = STORED_NOW.minus(Duration.ofDays(29))

        val accountSessions = "SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?"
        val sessionsBefore = rowCount(accountSessions, UUID.fromString(account.principalId))

        // An out-of-application transaction that holds the account row's lock
        // — and nothing else yet: the deletion mark follows only once the
        // sign-in is observed blocked, so the read it judges is forced.
        // `.use` closes the connection (and so releases the lock) even when
        // waitUntil or a later assertion fails, so a failed race case cannot
        // stall the rest of the suite.
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { marker ->
            marker.autoCommit = false
            marker.prepareStatement(
                "SELECT principal_id FROM google_accounts WHERE provider_subject = ? FOR UPDATE",
            ).use { statement ->
                statement.setObject(1, subject)
                statement.executeQuery()
            }

            // The sign-in starts against the locked row.
            val racing = CompletableFuture.supplyAsync { exchange(app.port, installation.credential, token) }

            // Wait until the sign-in is actually waiting on the account row's
            // lock, so neither the mark below nor the commit can race its read.
            assertTrue(
                waitUntil {
                    rowCount("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE '%google_accounts%'") > 0
                },
                "the sign-in must block on the account row's lock",
            )

            // Mark the deletion now, in the transaction that holds the lock, and
            // commit: the fixed store judges this committed request; the unfixed
            // store read NULL before blocking and would sign the account in
            // behind it.
            marker.prepareStatement(
                "UPDATE google_accounts SET deletion_requested_at = ?::timestamptz WHERE provider_subject = ?",
            ).use { statement ->
                statement.setObject(1, pending.toString())
                statement.setObject(2, subject)
                statement.executeUpdate()
            }
            marker.commit()
            val offered = racing.get(30, TimeUnit.SECONDS)

            assertEquals(409, offered.status.value(), "the sign-in judges the committed deletion, got: $offered")
            assertEquals("account_deletion_pending", offered.body.path("code").asText(), "the race answers the 409 restore offer")
            assertEquals(false, offered.body.path("retryable").asBoolean())
            assertEquals(pending, deletionRequestedAt(subject), "the deletion request stands")
            assertEquals(
                1,
                rowCount("SELECT count(*) FROM google_sign_in_nonces WHERE nonce_verifier = ?", SessionService.verifierOf(nonce)),
                "the 409 rolled the nonce consumption back, as every other refusal does",
            )
            assertEquals(
                sessionsBefore,
                rowCount(accountSessions, UUID.fromString(account.principalId)),
                "no session row was written behind the committed deletion",
            )
            assertEquals(
                200,
                current(app.port, installation.credential).status.value(),
                "the caller's own session is still current",
            )
        }
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /** A provider subject of its own, so each test's account assertions cannot
     *  be disturbed by another test's rows in the shared container database. */
    private fun newSubject(): String = "gh290-subject-" + UUID.randomUUID()

    /**
     * Signs one installation into [subject] through the real routes — an
     * anonymous session, a nonce for it, and the exchange — and returns the
     * account session.
     */
    private fun signedInAccount(app: StartedApp, subject: String, token: String = "gh290-token-" + UUID.randomUUID()): Issued {
        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val account = issuedOf(exchange(app.port, installation.credential, token))
        assertEquals(201, account.status, "the sign-in issues the account session")
        return account
    }

    /**
     * Ages the account's `deletion_requested_at` with SQL relative to the
     * fixed clock, returning how many rows it changed. The instant travels as
     * a string with the `timestamptz` cast, the way the suite's other
     * out-of-application writes do.
     */
    private fun setDeletionRequestedAt(subject: String, requestedAt: Instant): Int =
        executeUpdate(
            "UPDATE google_accounts SET deletion_requested_at = ?::timestamptz WHERE provider_subject = ?",
            requestedAt.toString(),
            subject,
        )

    /** The account's stored `deletion_requested_at`, or null. */
    private fun deletionRequestedAt(subject: String): Instant? =
        storedInstant("SELECT deletion_requested_at FROM google_accounts WHERE provider_subject = ?", subject)

    /**
     * The sign-in pair the exchange routes require: issue a nonce for
     * [credential]'s session, then teach the fake verifier that [token]
     * verifies to [identity] carrying exactly that nonce. Returns the nonce,
     * so a test can prove the refusal left it spendable.
     */
    private fun prepareSignIn(app: StartedApp, credential: String, token: String, identity: VerifiedGoogleIdentity): String {
        val issued = postBearer(app.port, "/api/v1/sessions/google/nonce", credential)
        assertEquals(201, issued.status.value(), "the nonce route issues a nonce for a current session, got: $issued")
        val nonce = issued.body.path("nonce").asText()
        app.tokens[token] = identity.copy(nonce = nonce)
        return nonce
    }

    /** `POST /api/v1/sessions/google` with a Bearer session credential. */
    private fun exchange(port: Int, credential: String, idToken: String): HttpResult =
        exchangeBody(port, credential, idToken, "/api/v1/sessions/google")

    /** `POST /api/v1/sessions/google/restore` — GH-290's confirmation. */
    private fun restore(port: Int, credential: String, idToken: String): HttpResult =
        exchangeBody(port, credential, idToken, "/api/v1/sessions/google/restore")

    /** `POST /api/v1/sessions/google/restore` carrying an `X-Device-Token` header, as #399's clients send it. */
    private fun restoreWithDeviceToken(port: Int, credential: String, idToken: String, deviceToken: String): HttpResult {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/google/restore"))
            .header("Content-Type", "application/json")
            .header("X-Device-Token", deviceToken)
            .POST(HttpRequest.BodyPublishers.ofString("""{"idToken":"$idToken"}"""))
        builder.header("Authorization", "Bearer $credential")
        return send(builder.build())
    }

    private fun exchangeBody(port: Int, credential: String?, idToken: String, path: String): HttpResult {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"idToken":"$idToken"}"""))
        credential?.let { builder.header("Authorization", "Bearer $it") }
        return send(builder.build())
    }

    /** The restore route with a chosen Authorization header and raw body. */
    private fun restoreBody(port: Int, credential: String?, body: String): HttpResult {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/google/restore"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        credential?.let { builder.header("Authorization", "Bearer $it") }
        return send(builder.build())
    }

    private fun post(port: Int, path: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
    )

    private fun postBearer(port: Int, path: String, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .header("Authorization", "Bearer $credential")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
    )

    /**
     * `DELETE /api/v1/account` with the Bearer credential and the JSON media
     * type the confirmed body travels with.
     */
    private fun deleteAccount(port: Int, credential: String, body: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/account"))
            .header("Authorization", "Bearer $credential")
            .header("Content-Type", "application/json")
            .method("DELETE", HttpRequest.BodyPublishers.ofString(body))
            .build(),
    )

    private fun current(port: Int, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/current"))
            .header("Authorization", "Bearer $credential")
            .GET()
            .build(),
    )

    private fun getHistory(port: Int, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/history"))
            .header("Authorization", "Bearer $credential")
            .GET()
            .build(),
    )

    /** The phrases one page of a principal's history holds. */
    private fun historyPhrases(port: Int, credential: String): List<String> =
        getHistory(port, credential).body.path("items").map { it.path("phrase").asText() }

    /**
     * Starts the production application against the test container on an
     * ephemeral port, with [TestConfiguration] supplying the fixed clock and
     * the deterministic fake verifier for this test's tokens.
     */
    private fun startApp(
        tokens: MutableMap<String, VerifiedGoogleIdentity> = mutableMapOf(),
    ): StartedApp {
        TestConfiguration.state = TestState(FixedClock.of(FIXED_NOW), tokens)
        // Command-line arguments, not builder `.properties(...)`: those are
        // default properties the packaged application.yml outranks, and the run
        // would silently target the compose database instead of the container.
        val context = SpringApplicationBuilder(PhraseMatchApplication::class.java, TestConfiguration::class.java)
            .run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
            )
        startedApps += context
        return StartedApp(context, (context as ServletWebServerApplicationContext).webServer!!.port, tokens)
    }

    private class StartedApp(
        val context: ConfigurableApplicationContext,
        val port: Int,
        /** The same table [TestConfiguration]'s fake verifier reads. */
        val tokens: MutableMap<String, VerifiedGoogleIdentity>,
    )

    private data class HttpResult(val status: HttpStatusCode, val body: JsonNode, val raw: String)

    /** A 201 session body, in one shape. */
    private data class Issued(val status: Int, val principalId: String, val credential: String, val expiresAt: Instant)

    private fun issuedOf(result: HttpResult) = Issued(
        result.status.value(),
        result.body.path("principalId").asText(),
        result.body.path("credential").asText(),
        CanonicalUtc.parse(result.body.path("expiresAt").asText()),
    )

    private fun send(request: HttpRequest): HttpResult {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        val raw = response.body()
        val body = if (raw.isEmpty()) com.fasterxml.jackson.databind.node.MissingNode.getInstance() else readJson(raw)
        return HttpResult(HttpStatusCode.valueOf(response.statusCode()), body, raw)
    }

    private fun readJson(body: String): JsonNode = app.phrasematch.domain.DomainJson.mapper.readTree(body)

    private fun <T> withConnection(action: (Connection) -> T): T =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            action(connection)
        }

    /** Every row of [sql] as strings, in column order. */
    private fun rows(sql: String, vararg values: Any?): List<List<String?>> = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                val width = result.metaData.columnCount
                val found = mutableListOf<List<String?>>()
                while (result.next()) {
                    found += (1..width).map { column -> result.getObject(column)?.toString() }
                }
                found
            }
        }
    }

    private fun rowCount(sql: String, vararg values: Any?): Int = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                assertTrue(result.next(), "the count query must answer: $sql")
                result.getInt(1)
            }
        }
    }

    /**
     * The first column of the first row, read as an instant, or `null` when
     * the row or the column is empty. `timestamptz` is read through
     * [java.time.OffsetDateTime]: the driver refuses a direct `Instant`
     * conversion for that type.
     */
    private fun storedInstant(sql: String, vararg values: Any?): Instant? = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                if (!result.next()) return@use null
                result.getObject(1, OffsetDateTime::class.java)?.toInstant()
            }
        }
    }

    /** Polls [condition] every 50 ms until it holds or [timeout] passes. */
    private fun waitUntil(timeout: Duration = Duration.ofSeconds(20), condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return false
    }

    /** Runs an UPDATE outside the application, returning how many rows it changed. */
    private fun executeUpdate(sql: String, vararg values: Any?): Int = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }

    /** Any stored card id: the fixture history rows hang off a real card. */
    private fun firstStoredCardId(): UUID = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT id FROM card_documents ORDER BY id LIMIT 1").use { result ->
                assertTrue(result.next(), "the seeded cards must be stored")
                result.getObject("id", UUID::class.java)
            }
        }
    }

    /** The clock every instant in this suite is computed from. */
    private class FixedClock private constructor(private val now: Instant, private val zone: ZoneId) : Clock() {
        companion object {
            fun of(instant: Instant): FixedClock = FixedClock(instant, ZoneOffset.UTC)
        }

        override fun instant(): Instant = now

        override fun getZone(): ZoneId = zone

        override fun withZone(zone: ZoneId): Clock = FixedClock(now, zone)
    }

    /** What [TestConfiguration]'s beans hand back for the current test. */
    private class TestState(
        val clock: Clock,
        val tokens: MutableMap<String, VerifiedGoogleIdentity>,
    )

    /**
     * The test-side primary beans: the fixed clock every exchange and window
     * boundary is judged from, and the deterministic [GoogleTokenVerifier]
     * the exchange routes resolve their tokens through. The state is handed
     * over through the companion because `SpringApplicationBuilder` takes
     * classes, and the tests of this suite run one at a time.
     */
    @Configuration
    private class TestConfiguration {

        companion object {
            @Volatile
            var state: TestState? = null
        }

        @Bean
        @Primary
        fun testSessionClock(): Clock = state!!.clock

        @Bean
        @Primary
        fun testGoogleTokenVerifier(): GoogleTokenVerifier = GoogleTokenVerifier { idToken ->
            state!!.tokens[idToken]
                ?: throw GoogleTokenRejectedException("the test verifier knows no such token")
        }
    }
}
