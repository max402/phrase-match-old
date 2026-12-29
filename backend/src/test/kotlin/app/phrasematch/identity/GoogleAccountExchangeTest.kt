package app.phrasematch.identity

import app.phrasematch.PhraseMatchApplication
import app.phrasematch.domain.CanonicalUtc
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.http.DeviceTokenOwner
import app.phrasematch.http.IdentityController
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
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
 * GH-159's sign-in suite on real PostgreSQL: every test drives the production
 * application — Flyway migrates the container, [SeedCards] seeds it, and the
 * identity routes are called over real HTTP against a real Tomcat — because the
 * criteria are about the whole path from an HTTP request to stored rows.
 *
 * The verifier is replaced by a deterministic fake bean: a token string maps
 * to a [VerifiedGoogleIdentity], or to the refusal an invalid credential
 * raises. Its token table is mutable and a test fills it as it goes, because a
 * sign-in's identity must carry the nonce the nonce route just issued to the
 * session that is signing in — [prepareSignIn] does that pair. Real Google
 * credentials stay out of CI (the ticket's out-of-scope list); the claims
 * policy those refusals stand for — wrong audience, expired, unreadable token —
 * is proven against the real signature and claims checks by
 * [GoogleTokenVerifierTest], which needs no Docker either. What this suite
 * proves is what the exchange does with a verdict: which rows it writes, which
 * rows it moves, which sessions it ends, and what it refuses to write at all.
 *
 * The criteria these cases pin:
 * - AC1 — a second sign-in for one verified subject returns a session for the
 *   original account principal id, whatever the token's display profile says,
 *   and the stored profile becomes the newest verified one;
 * - AC2 — a wrong audience, an expired credential, and an unreadable token each
 *   answer 401 and leave zero new account and session rows;
 * - AC3 — two installations linking to one subject share one account: each
 *   installation's history and preferences transfer to the account, each
 *   exchange ends only its own principal's sessions, and the account keeps the
 *   settings of whichever sign-in created it;
 * - AC4 — the submitted token appears in no stored field of any table, while
 *   the account row holds exactly what the token was verified to;
 * - the owner's nonce decision (2026-12-23) — `POST /api/v1/sessions/google/nonce`
 *   issues a short-lived nonce for the caller's session, and the exchange
 *   accepts the ID token only together with exactly that nonce. A token with no
 *   nonce claim, a nonce that was never issued, one issued to another session,
 *   an expired one, and a spent one are each refused with 401 and create no
 *   account row, no session row and no nonce row;
 * - the owner's repeat-sign-in decision (2026-12-23) — signing in again with
 *   the account's own session keeps the account's saved preferences, and
 *   signing into a different subject from an account session moves no account's
 *   history or settings.
 *
 * Two further cases come from the route itself: every credential and body this
 * route cannot read is refused before any row is written, and a storage failure
 * inside the exchange's transaction rolls back the consumed nonce, the account
 * row, the transferred rows, the ended installation sessions, and the new
 * session row together.
 *
 * The clock is fixed at an instant with a sub-microsecond fraction, so the
 * microsecond truncation PostgreSQL's `timestamptz` needs is visible in what is
 * stored and in what the wire returns. The container database is shared by the
 * suite, so every assertion about counts is scoped to the principals or the
 * provider subject its own test created.
 */
@Testcontainers
class GoogleAccountExchangeTest {

    private companion object {
        @Container
        @JvmStatic
        private val postgres: PostgreSQLContainer<*> = PostgreSQLContainer(POSTGRES_TEST_IMAGE)

        private val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build()

        /** Every session in this suite is issued at this instant: the fraction
         *  is deliberately finer than a microsecond. */
        val FIXED_NOW: Instant = Instant.parse("2026-01-01T00:00:00.123456789Z")

        /** What PostgreSQL keeps of [FIXED_NOW], and what must come back. */
        val STORED_NOW: Instant = FIXED_NOW.truncatedTo(ChronoUnit.MICROS)

        /** The two preferences documents this suite writes. */
        const val PREFERENCES_A = """{"targetLanguages":["de","en"],"uiLanguage":"en"}"""
        const val PREFERENCES_B = """{"targetLanguages":["en"],"uiLanguage":"de"}"""
        const val PREFERENCES_A_TEXT = "de,en/en"
        const val PREFERENCES_B_TEXT = "en/de"
    }

    /** The contexts this suite starts, closed after each test. */
    private val startedApps = mutableListOf<ConfigurableApplicationContext>()

    @AfterEach
    fun closeApps() {
        startedApps.forEach { it.close() }
        startedApps.clear()
    }

    // ── AC1: one subject, one stable account id ──────────────────────────────

    @Test
    fun aSecondSignInForOneSubjectReturnsTheOriginalAccountIdWithTheNewestProfile() {
        val subject = newSubject()
        val firstToken = "gh159-first-token-" + UUID.randomUUID()
        val secondToken = "gh159-second-token-" + UUID.randomUUID()
        val firstIdentity = VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer")
        val secondIdentity = VerifiedGoogleIdentity(subject, "rowan.w@example.com", "Rowan W. Writer")
        val app = startApp()

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        prepareSignIn(app, installation.credential, firstToken, firstIdentity)
        val first = issuedOf(exchange(app.port, installation.credential, firstToken))

        assertEquals(201, first.status, "a verified exchange issues a session")
        assertNotEquals(installation.principalId, first.principalId, "the account principal is not the installation's")
        assertEquals(
            STORED_NOW.plus(SessionService.SESSION_TTL),
            first.expiresAt,
            "the account session lives as long as an anonymous one, from the injected clock",
        )
        assertEquals(STORED_NOW, storedInstant("SELECT created_at FROM google_accounts WHERE provider_subject = ?", subject))
        assertEquals(
            listOf(listOf(first.principalId, subject, "rowan@example.com", "Rowan Writer")),
            rows(
                "SELECT principal_id::text, provider_subject, email, display_name FROM google_accounts WHERE provider_subject = ?",
                subject,
            ),
            "the account row holds the verified subject and the profile this token asserted",
        )
        assertEquals(
            listOf(listOf(SessionService.verifierOf(first.credential))),
            rows("SELECT credential_verifier FROM anonymous_sessions WHERE principal_id = ?::uuid", first.principalId),
            "the account session is stored as a verifier, like every other session",
        )
        assertEquals(STORED_NOW, storedInstant("SELECT created_at FROM anonymous_sessions WHERE principal_id = ?::uuid", first.principalId))
        assertEquals(
            STORED_NOW.plus(SessionService.SESSION_TTL),
            storedInstant("SELECT expires_at FROM anonymous_sessions WHERE principal_id = ?::uuid", first.principalId),
            "the stored expiry is the one the wire returned, to the microsecond",
        )
        assertEquals(200, current(app.port, first.credential).status.value(), "the new credential resolves")
        assertEquals(first.principalId, current(app.port, first.credential).body.path("principalId").asText())

        // The installation's own session went with the exchange.
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", installation.principalId),
            "the exchange ends the session it was called with",
        )
        assertEquals(401, current(app.port, installation.credential).status.value())

        // The same verified subject, a different display profile: AC1's repeat,
        // signed in with the account session the first exchange issued.
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        prepareSignIn(app, first.credential, secondToken, secondIdentity)
        val second = issuedOf(exchange(app.port, first.credential, secondToken))

        assertEquals(201, second.status, "a repeat sign-in issues a session too")
        assertEquals(first.principalId, second.principalId, "AC1: the repeat returns the original account id")
        assertNotEquals(first.credential, second.credential, "and a fresh credential")
        assertEquals(
            accountsBefore,
            rowCount("SELECT count(*) FROM google_accounts"),
            "no account row is added by a repeat, whatever the profile says",
        )
        assertEquals(
            1,
            rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject),
            "one subject is one account row",
        )
        assertEquals(
            listOf(listOf("rowan.w@example.com", "Rowan W. Writer")),
            rows("SELECT email, display_name FROM google_accounts WHERE provider_subject = ?", subject),
            "the display profile is refreshed from the newest verified claims",
        )
        assertEquals(200, current(app.port, second.credential).status.value(), "the new credential resolves to the account")
        assertEquals(first.principalId, current(app.port, second.credential).body.path("principalId").asText())
    }

    // ── AC2: a refused credential writes nothing ─────────────────────────────

    @Test
    fun wrongAudienceExpiredAndUnreadableCredentialsCreateNoAccountAndNoSession() {
        val subject = newSubject()
        val goodToken = "gh159-good-token-" + UUID.randomUUID()
        val wrongAudienceToken = "gh159-wrong-audience-token-" + UUID.randomUUID()
        val expiredToken = "gh159-expired-token-" + UUID.randomUUID()
        val unreadableToken = "gh159-unreadable-token-" + UUID.randomUUID()
        val app = startApp(
            rejections = mapOf(
                wrongAudienceToken to "the ID token's audience is not one of this deployment's client IDs",
                expiredToken to "the ID token has expired",
                unreadableToken to "the ID token is not a signed JWS token",
            ),
        )

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")

        for (token in listOf(wrongAudienceToken, expiredToken, unreadableToken)) {
            val refused = exchange(app.port, installation.credential, token)
            assertEquals(401, refused.status.value(), "AC2: a refused credential is the 401 envelope, got: $refused")
            assertEquals("unauthorized", refused.body.path("code").asText(), "for $token")
            assertEquals(false, refused.body.path("retryable").asBoolean(), "the refusal is not retryable for $token")
            assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "no account row for $token")
            assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "no session row for $token")
        }
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject),
            "no account exists for a subject whose every credential was refused",
        )
        assertEquals(
            200,
            current(app.port, installation.credential).status.value(),
            "a refused exchange leaves the installation's own session current",
        )

        // The positive control: the same installation, a good credential and the
        // nonce its session was just issued.
        prepareSignIn(app, installation.credential, goodToken, VerifiedGoogleIdentity(subject, null, null))
        val issued = issuedOf(exchange(app.port, installation.credential, goodToken))
        assertEquals(201, issued.status)
        assertEquals(1, rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject))
    }

    // ── AC3: two installations, one account, each session rotated out ────────

    @Test
    fun twoInstallationsForOneSubjectShareOneAccountAndEachExchangeEndsOnlyItsOwnSessions() {
        val subject = newSubject()
        val aToken = "gh159-a-token-" + UUID.randomUUID()
        val bToken = "gh159-b-token-" + UUID.randomUUID()
        val identity = VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer")
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        // Two installations of the same person, each with its own lookups and
        // its own saved preferences.
        val a = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val b = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        store.recordLookup(LookupOwnerId(UUID.fromString(a.principalId)), cardId, "gh159-ac3-a-lookup", SourceLanguage.RU, FIXED_NOW)
        store.recordLookup(LookupOwnerId(UUID.fromString(b.principalId)), cardId, "gh159-ac3-b-lookup", SourceLanguage.RU, FIXED_NOW)
        assertEquals(200, putPreferences(app.port, a.credential, PREFERENCES_A).status.value())
        assertEquals(200, putPreferences(app.port, b.credential, PREFERENCES_B).status.value())

        prepareSignIn(app, a.credential, aToken, identity)
        val aSession = issuedOf(exchange(app.port, a.credential, aToken))
        assertEquals(201, aSession.status)
        val account = aSession.principalId
        assertNotEquals(a.principalId, account, "A's installation principal is not the account principal")
        assertEquals(
            401,
            current(app.port, a.credential).status.value(),
            "AC3: the exchange rotates out of the installation session it was called with",
        )

        // Ownership transfer, seen through the API: the account's history holds
        // A's lookup, and the account reads A's saved preferences.
        assertEquals(200, current(app.port, aSession.credential).status.value())
        assertTrue(
            "gh159-ac3-a-lookup" in historyPhrases(app.port, aSession.credential),
            "the account's history holds the installation's lookup: ${historyPhrases(app.port, aSession.credential)}",
        )
        assertEquals(PREFERENCES_A_TEXT, preferencesText(getPreferences(app.port, aSession.credential).body), "a new account takes the installation's settings")

        // The second installation links to the same account, with its own nonce.
        val accountsBeforeB = rowCount("SELECT count(*) FROM google_accounts")
        prepareSignIn(app, b.credential, bToken, identity)
        val bSession = issuedOf(exchange(app.port, b.credential, bToken))

        assertEquals(201, bSession.status)
        assertEquals(account, bSession.principalId, "AC3: the second installation lands on the same account id")
        assertNotEquals(aSession.credential, bSession.credential)
        assertEquals(
            accountsBeforeB,
            rowCount("SELECT count(*) FROM google_accounts"),
            "and not on a second account row",
        )
        assertEquals(
            401,
            current(app.port, b.credential).status.value(),
            "AC3: B's installation session is rotated out too",
        )

        // Both installations' lookups are the account's now.
        val accountPhrases = historyPhrases(app.port, bSession.credential)
        assertTrue(
            listOf("gh159-ac3-a-lookup", "gh159-ac3-b-lookup").all { it in accountPhrases },
            "both transferred lookups are the account's: $accountPhrases",
        )
        assertEquals(PREFERENCES_A_TEXT, preferencesText(getPreferences(app.port, bSession.credential).body), "the account's own settings win over a second installation's")

        // Nothing is left owned by a principal that has signed in, and the
        // account holds exactly one preferences row: A's document.
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM lookup_history WHERE principal_id IN (?::uuid, ?::uuid)", a.principalId, b.principalId),
            "no history row keeps an installation owner after both sign-ins",
        )
        assertEquals(
            listOf(listOf(account, PREFERENCES_A_TEXT.substringBefore('/'), PREFERENCES_A_TEXT.substringAfter('/'))),
            rows(
                "SELECT principal_id::text, array_to_string(target_languages, ',') AS targets, ui_language FROM principal_preferences " +
                    "WHERE principal_id IN (?::uuid, ?::uuid, ?::uuid)",
                account,
                a.principalId,
                b.principalId,
            ),
            "one preferences row for the account, the installation's row dropped, nothing owned by an installation principal",
        )

        // Session rotation reaches only the calling principal: A's account
        // session survives B's sign-in, and both live sessions name the account.
        assertEquals(
            2,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", account),
            "both sign-ins leave one live session for the account principal",
        )
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id IN (?::uuid, ?::uuid)", a.principalId, b.principalId),
            "and no live session for either installation principal",
        )
        assertEquals(200, current(app.port, aSession.credential).status.value(), "A's account session outlives B's sign-in")
        assertEquals(account, current(app.port, aSession.credential).body.path("principalId").asText())
        assertEquals(200, current(app.port, bSession.credential).status.value())
        assertEquals(account, current(app.port, bSession.credential).body.path("principalId").asText())
    }

    // ── AC4: the request token reaches no stored field ───────────────────────

    @Test
    fun theSubmittedGoogleTokenAppearsInNoStoredFieldOfAnyTable() {
        val sentinel = "GH159SENTINEL" + UUID.randomUUID().toString().replace("-", "") + "GOOGLEIDTOKEN"
        val subject = newSubject()
        val app = startApp()

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        prepareSignIn(app, installation.credential, sentinel, VerifiedGoogleIdentity(subject, "writer@example.com", "W. Riter"))
        val issued = issuedOf(exchange(app.port, installation.credential, sentinel))
        assertEquals(201, issued.status, "the sentinel token is a valid exchange")

        assertEquals(
            listOf(listOf(issued.principalId, subject, "writer@example.com", "W. Riter")),
            rows(
                "SELECT principal_id::text, provider_subject, email, display_name FROM google_accounts WHERE provider_subject = ?",
                subject,
            ),
            "the account row holds what the token was verified to, not the token",
        )
        assertEquals(
            listOf(listOf(SessionService.verifierOf(issued.credential))),
            rows("SELECT credential_verifier FROM anonymous_sessions WHERE principal_id = ?::uuid", issued.principalId),
            "and the session row holds only the digest of the credential it issued",
        )

        val hits = storedValuesContaining(sentinel)
        assertEquals(emptyList<String>(), hits, "AC4: the submitted token appears in no stored text field: $hits")
        // The same scan does find a value this exchange did store, so the
        // emptiness above is the scan working, not the scan being blind.
        assertEquals(
            listOf("google_accounts.provider_subject"),
            storedValuesContaining(subject),
            "the scan reads the row the exchange wrote",
        )
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM anonymous_sessions WHERE principal_id = ?::uuid", installation.principalId),
            "the installation's session row went with the exchange, so no old row can carry the token either",
        )
    }

    // ── the nonce: only the one this server issued to this session signs in ──

    @Test
    fun aTokenWithNoNonceOrOneThisServerNeverIssuedIsRefusedAndCreatesNothing() {
        val subject = newSubject()
        val noNonceToken = "gh159-no-nonce-token-" + UUID.randomUUID()
        val neverIssuedToken = "gh159-never-issued-nonce-token-" + UUID.randomUUID()
        val goodToken = "gh159-still-spendable-token-" + UUID.randomUUID()
        val app = startApp()
        val identity = VerifiedGoogleIdentity(subject, null, null)

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))

        // A token that carries no nonce claim: the exchange has nothing to match.
        app.tokens[noNonceToken] = identity
        assertRefusedWithNothingWritten(app.port, installation.credential, noNonceToken, "a token with no nonce claim")

        // The nonce route itself needs a current session too, and says so with
        // the one envelope the session routes use.
        val unauthenticated = post(app.port, "/api/v1/sessions/google/nonce")
        assertEquals(401, unauthenticated.status.value(), "the nonce route needs a session credential, got: $unauthenticated")
        assertEquals("unauthorized", unauthenticated.body.path("code").asText())

        // A token whose nonce is a value this server never issued, presented by
        // a session that does hold an outstanding nonce of its own.
        val nonce = issuedNonce(app.port, installation.credential)
        app.tokens[neverIssuedToken] = identity.copy(nonce = "gh159-nonce-never-issued-" + UUID.randomUUID())
        assertRefusedWithNothingWritten(app.port, installation.credential, neverIssuedToken, "a nonce that was never issued")

        // Positive control: the refusals spent nothing, so the principal's own
        // outstanding nonce still signs in.
        app.tokens[goodToken] = identity.copy(nonce = nonce)
        val issued = issuedOf(exchange(app.port, installation.credential, goodToken))
        assertEquals(201, issued.status, "OD1: a refused exchange leaves the issued nonce spendable")
    }

    @Test
    fun aNonceIssuedToAnotherSessionIsRefusedAndStaysSpendableByItsOwnPrincipal() {
        val subject = newSubject()
        val foreignToken = "gh159-foreign-nonce-token-" + UUID.randomUUID()
        val goodToken = "gh159-own-nonce-token-" + UUID.randomUUID()
        val app = startApp()
        val identity = VerifiedGoogleIdentity(subject, null, null)

        val issuedTo = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val caller = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val nonce = issuedNonce(app.port, issuedTo.credential)

        app.tokens[foreignToken] = identity.copy(nonce = nonce)
        assertRefusedWithNothingWritten(app.port, caller.credential, foreignToken, "a nonce issued to another session")

        // The nonce is bound to the principal it was issued to, and a refusal by
        // somebody else did not consume it.
        app.tokens[goodToken] = identity.copy(nonce = nonce)
        assertEquals(
            201,
            exchange(app.port, issuedTo.credential, goodToken).status.value(),
            "OD1: the nonce's own principal can still spend it",
        )
    }

    @Test
    fun anExpiredNonceIsRefusedAndClearsOnTheNextIssue() {
        val subject = newSubject()
        val token = "gh159-expired-nonce-token-" + UUID.randomUUID()
        val app = startApp()
        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val nonce = prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, null, null))

        // Age the row outside the application: issued at the injected clock's
        // instant, its expiry five minutes later, both now ten minutes back.
        val aged = executeUpdate(
            "UPDATE google_sign_in_nonces SET created_at = ?::timestamptz - interval '10 minutes', " +
                "expires_at = ?::timestamptz - interval '5 minutes' WHERE nonce_verifier = ?",
            STORED_NOW.toString(),
            STORED_NOW.toString(),
            SessionService.verifierOf(nonce),
        )
        assertEquals(1, aged, "the test aged the one row it just issued")

        assertRefusedWithNothingWritten(app.port, installation.credential, token, "an expired nonce")

        issuedNonce(app.port, installation.credential)
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_sign_in_nonces WHERE nonce_verifier = ?", SessionService.verifierOf(nonce)),
            "issuing the next nonce clears the expired row",
        )
    }

    @Test
    fun aReusedNonceIsRefusedAndCreatesNoAccountOrSession() {
        val subject = newSubject()
        val firstToken = "gh159-first-use-token-" + UUID.randomUUID()
        val againToken = "gh159-second-use-token-" + UUID.randomUUID()
        val app = startApp()
        val identity = VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer")

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val nonce = prepareSignIn(app, installation.credential, firstToken, identity)
        val first = issuedOf(exchange(app.port, installation.credential, firstToken))
        assertEquals(201, first.status, "the nonce's first use signs in")
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_sign_in_nonces WHERE nonce_verifier = ?", SessionService.verifierOf(nonce)),
            "OD1: the exchange consumed the nonce row",
        )

        // A captured token, replayed with the nonce it was already spent with.
        app.tokens[againToken] = identity.copy(nonce = nonce)
        assertRefusedWithNothingWritten(app.port, first.credential, againToken, "a nonce the first exchange already spent")
    }

    // ── an account caller migrates nothing: its own data stays put ───────────

    @Test
    fun aRepeatSignInWithTheAccountSessionKeepsTheSavedPreferences() {
        val subject = newSubject()
        val firstToken = "gh159-prefs-first-token-" + UUID.randomUUID()
        val againToken = "gh159-prefs-again-token-" + UUID.randomUUID()
        val app = startApp()

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        assertEquals(200, putPreferences(app.port, installation.credential, PREFERENCES_A).status.value())

        prepareSignIn(app, installation.credential, firstToken, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val first = issuedOf(exchange(app.port, installation.credential, firstToken))
        assertEquals(201, first.status, "the installation signs in")
        assertEquals(
            PREFERENCES_A_TEXT,
            preferencesText(getPreferences(app.port, first.credential).body),
            "the new account takes the installation's settings",
        )

        // The account signs in again with its own session — a refreshed session,
        // the case OD2 is about.
        prepareSignIn(app, first.credential, againToken, VerifiedGoogleIdentity(subject, "rowan.w@example.com", "Rowan W. Writer"))
        val second = issuedOf(exchange(app.port, first.credential, againToken))

        assertEquals(201, second.status, "OD2: a repeat sign-in with the account session issues a session")
        assertEquals(first.principalId, second.principalId, "OD2: and lands on the same account")
        assertEquals(
            PREFERENCES_A_TEXT,
            preferencesText(getPreferences(app.port, second.credential).body),
            "OD2: the account kept the settings its first sign-in moved in",
        )
        assertEquals(
            listOf(listOf(first.principalId, PREFERENCES_A_TEXT.substringBefore('/'), PREFERENCES_A_TEXT.substringAfter('/'))),
            rows(
                "SELECT principal_id::text, array_to_string(target_languages, ',') AS targets, ui_language FROM principal_preferences " +
                    "WHERE principal_id IN (?::uuid, ?::uuid)",
                first.principalId,
                installation.principalId,
            ),
            "OD2: the account's own row is still there — the delete that would have removed it never ran",
        )
        assertEquals(
            listOf(listOf("rowan.w@example.com", "Rowan W. Writer")),
            rows("SELECT email, display_name FROM google_accounts WHERE provider_subject = ?", subject),
            "the display profile is still refreshed on a repeat",
        )
    }

    @Test
    fun signingIntoAnotherSubjectFromAnAccountSessionMovesNothing() {
        val subjectA = newSubject()
        val subjectB = newSubject()
        val tokenA = "gh159-move-a-token-" + UUID.randomUUID()
        val tokenB = "gh159-move-b-token-" + UUID.randomUUID()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        store.recordLookup(LookupOwnerId(UUID.fromString(installation.principalId)), cardId, "gh159-moves-nothing-lookup", SourceLanguage.RU, FIXED_NOW)
        assertEquals(200, putPreferences(app.port, installation.credential, PREFERENCES_A).status.value())
        prepareSignIn(app, installation.credential, tokenA, VerifiedGoogleIdentity(subjectA, "rowan@example.com", "Rowan Writer"))
        val accountA = issuedOf(exchange(app.port, installation.credential, tokenA))
        assertEquals(201, accountA.status, "A's installation signs in, bringing its lookup and settings with it")
        assertTrue(
            "gh159-moves-nothing-lookup" in historyPhrases(app.port, accountA.credential),
            "the installation's lookup moved to A: ${historyPhrases(app.port, accountA.credential)}",
        )

        // A's account session now signs into a different Google account.
        prepareSignIn(app, accountA.credential, tokenB, VerifiedGoogleIdentity(subjectB, "other@example.com", "Other Writer"))
        val accountB = issuedOf(exchange(app.port, accountA.credential, tokenB))

        assertEquals(201, accountB.status, "the sign-in into B succeeds")
        assertNotEquals(accountA.principalId, accountB.principalId, "B is an account of its own")
        assertEquals(
            emptyList<String>(),
            historyPhrases(app.port, accountB.credential),
            "OD2: B starts with no history — A's lookup did not follow the session it signed in from",
        )
        assertEquals(
            listOf(listOf(accountA.principalId)),
            rows("SELECT principal_id::text FROM lookup_history WHERE phrase = ?", "gh159-moves-nothing-lookup"),
            "OD2: the lookup row still names A's principal",
        )
        assertEquals(
            listOf(listOf(accountA.principalId)),
            rows(
                "SELECT principal_id::text FROM principal_preferences WHERE principal_id IN (?::uuid, ?::uuid, ?::uuid)",
                accountA.principalId,
                accountB.principalId,
                installation.principalId,
            ),
            "OD2: A's settings are still A's and B was handed no preferences row",
        )
    }

    // ── GH-399: anonymous history attaches at sign-in, by device token ───────

    @Test
    fun signInWithDeviceTokenAttachesDigestHistory() {
        val subject = newSubject()
        val token = "gh399-ac36-token-" + UUID.randomUUID()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()
        val deviceToken = "gh399-ac36-device-token"
        val digestOwner = DeviceTokenOwner.of(deviceToken)

        // The anonymous installation's lookup, stored under the device-token
        // digest in both owner columns, before any account exists.
        store.recordLookup(digestOwner, cardId, "gh399-ac36-digest-lookup", SourceLanguage.RU, FIXED_NOW)
        assertEquals(
            listOf(listOf(digestOwner.value.toString(), digestOwner.value.toString())),
            rows("SELECT principal_id::text, device_owner_id::text FROM lookup_history WHERE phrase = ?", "gh399-ac36-digest-lookup"),
            "the row starts unattached: both columns name the device owner",
        )

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val account = issuedOf(exchangeWithDeviceToken(app.port, installation.credential, token, deviceToken))
        assertEquals(201, account.status, "the exchange with a device token signs in")

        assertEquals(
            listOf(listOf(account.principalId, digestOwner.value.toString())),
            rows("SELECT principal_id::text, device_owner_id::text FROM lookup_history WHERE phrase = ?", "gh399-ac36-digest-lookup"),
            "AC36: the row moved to the account, keeping its device owner",
        )
        assertTrue(
            "gh399-ac36-digest-lookup" in historyPhrases(app.port, account.credential),
            "the attached lookup is on the account's history page",
        )
    }

    @Test
    fun signInWithoutDeviceTokenLeavesDigestHistory() {
        val subject = newSubject()
        val token = "gh399-ac37-token-" + UUID.randomUUID()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()
        val deviceToken = "gh399-ac37-device-token"
        val digestOwner = DeviceTokenOwner.of(deviceToken)

        store.recordLookup(digestOwner, cardId, "gh399-ac37-digest-lookup", SourceLanguage.RU, FIXED_NOW)

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val account = issuedOf(exchange(app.port, installation.credential, token))
        assertEquals(201, account.status, "the exchange without a device token signs in")

        assertEquals(
            listOf(listOf(digestOwner.value.toString(), digestOwner.value.toString())),
            rows("SELECT principal_id::text, device_owner_id::text FROM lookup_history WHERE phrase = ?", "gh399-ac37-digest-lookup"),
            "AC37: without the header nothing moves — the row stays unattached",
        )
        assertTrue(
            "gh399-ac37-digest-lookup" !in historyPhrases(app.port, account.credential),
            "the unattached lookup is not on the account's page",
        )
    }

    @Test
    fun accountSessionSignInMovesNoDigestHistory() {
        val subject = newSubject()
        val firstToken = "gh399-ac38-first-token-" + UUID.randomUUID()
        val againToken = "gh399-ac38-again-token-" + UUID.randomUUID()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()
        val deviceToken = "gh399-ac38-device-token"
        val digestOwner = DeviceTokenOwner.of(deviceToken)

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        prepareSignIn(app, installation.credential, firstToken, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val account = issuedOf(exchange(app.port, installation.credential, firstToken))
        assertEquals(201, account.status, "the first sign-in creates the account")

        // The device owner's history appears only after the account exists,
        // then the account signs in again carrying the device token.
        store.recordLookup(digestOwner, cardId, "gh399-ac38-digest-lookup", SourceLanguage.RU, FIXED_NOW)
        prepareSignIn(app, account.credential, againToken, VerifiedGoogleIdentity(subject, "rowan.w@example.com", "Rowan W. Writer"))
        val second = issuedOf(exchangeWithDeviceToken(app.port, account.credential, againToken, deviceToken))
        assertEquals(201, second.status, "the repeat sign-in with the account session succeeds")
        assertEquals(account.principalId, second.principalId, "and lands on the same account")

        assertEquals(
            listOf(listOf(digestOwner.value.toString(), digestOwner.value.toString())),
            rows("SELECT principal_id::text, device_owner_id::text FROM lookup_history WHERE phrase = ?", "gh399-ac38-digest-lookup"),
            "AC38: an account caller attaches nothing, header or not",
        )
    }

    @Test
    fun emptyDeviceTokenHeaderWritesNothing() {
        val subject = newSubject()
        val token = "gh399-ac40-token-" + UUID.randomUUID()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()
        val deviceToken = "gh399-ac40-device-token"
        val digestOwner = DeviceTokenOwner.of(deviceToken)

        store.recordLookup(digestOwner, cardId, "gh399-ac40-digest-lookup", SourceLanguage.RU, FIXED_NOW)
        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")
        val noncesBefore = rowCount("SELECT count(*) FROM google_sign_in_nonces")

        val refused = exchangeWithDeviceToken(app.port, installation.credential, token, "")
        assertEquals(400, refused.status.value(), "AC40: an empty device-token header is refused before anything is verified")
        assertEquals("invalid_request", refused.body.path("code").asText())

        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "no account row for an empty header")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "no session row for an empty header")
        assertEquals(noncesBefore, rowCount("SELECT count(*) FROM google_sign_in_nonces"), "the nonce is unspent by the refusal")
        assertEquals(
            listOf(listOf(digestOwner.value.toString(), digestOwner.value.toString())),
            rows("SELECT principal_id::text, device_owner_id::text FROM lookup_history WHERE phrase = ?", "gh399-ac40-digest-lookup"),
            "no history moved by the refusal",
        )
        assertEquals(
            200,
            current(app.port, installation.credential).status.value(),
            "the installation's own session is still current",
        )
    }

    @Test
    fun overlongDeviceTokenHeaderWritesNothing() {
        val subject = newSubject()
        val token = "gh399-ac41-token-" + UUID.randomUUID()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()
        val deviceToken = "gh399-ac41-device-token"
        val digestOwner = DeviceTokenOwner.of(deviceToken)

        store.recordLookup(digestOwner, cardId, "gh399-ac41-digest-lookup", SourceLanguage.RU, FIXED_NOW)
        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")
        val noncesBefore = rowCount("SELECT count(*) FROM google_sign_in_nonces")

        val refused = exchangeWithDeviceToken(
            app.port,
            installation.credential,
            token,
            "gh399-overlong-" + "d".repeat(IdentityController.MAX_DEVICE_TOKEN_CHARACTERS),
        )
        assertEquals(400, refused.status.value(), "AC41: a device token over the cap is refused before anything is verified")
        assertEquals("invalid_request", refused.body.path("code").asText())

        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "no account row for an over-long header")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "no session row for an over-long header")
        assertEquals(noncesBefore, rowCount("SELECT count(*) FROM google_sign_in_nonces"), "the nonce is unspent by the refusal")
        assertEquals(
            listOf(listOf(digestOwner.value.toString(), digestOwner.value.toString())),
            rows("SELECT principal_id::text, device_owner_id::text FROM lookup_history WHERE phrase = ?", "gh399-ac41-digest-lookup"),
            "no history moved by the refusal",
        )
    }

    // ── the exchange's one transaction, failed halfway through ───────────────

    @Test
    fun aStorageFailureInsideTheExchangeTransactionRollsBackEveryRowItWouldHaveTouched() {
        val subject = newSubject()
        val token = "gh159-rollback-token-" + UUID.randomUUID()
        val app = startApp()
        val store = app.context.getBean(PrincipalDataStore::class.java)
        val cardId = firstStoredCardId()

        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val nonce = prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, "rowan@example.com", "Rowan Writer"))
        store.recordLookup(LookupOwnerId(UUID.fromString(installation.principalId)), cardId, "gh159-rollback-lookup", SourceLanguage.RU, FIXED_NOW)
        assertEquals(200, putPreferences(app.port, installation.credential, PREFERENCES_A).status.value())
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")

        // The exchange's history transfer — the fourth statement — is made to
        // fail by removing the column it writes, inside the transaction. Then
        // every statement of that transaction has to be undone with it.
        executeDdl("ALTER TABLE lookup_history DROP COLUMN principal_id")
        try {
            val failed = exchange(app.port, installation.credential, token)
            assertEquals(503, failed.status.value(), "a storage failure is the retryable storage verdict, got: $failed")
            assertEquals("storage_failure", failed.body.path("code").asText())
            assertEquals(true, failed.body.path("retryable").asBoolean())

            assertEquals(
                0,
                rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject),
                "the account row rolled back with the failure",
            )
            assertEquals(
                sessionsBefore,
                rowCount("SELECT count(*) FROM anonymous_sessions"),
                "neither the deleted installation session nor the new account session took effect",
            )
            assertEquals(
                200,
                current(app.port, installation.credential).status.value(),
                "the caller's session is still current, because its delete rolled back too",
            )
            assertEquals(
                1,
                rowCount("SELECT count(*) FROM principal_preferences WHERE principal_id = ?::uuid", installation.principalId),
                "the preferences row never moved",
            )
        } finally {
            executeDdl("ALTER TABLE lookup_history ADD COLUMN principal_id uuid")
        }

        // The consumed nonce went back with everything else, so the client can
        // retry the sign-in it was already holding.
        assertEquals(
            1,
            rowCount(
                "SELECT count(*) FROM google_sign_in_nonces WHERE nonce_verifier = ?",
                SessionService.verifierOf(nonce),
            ),
            "the nonce row rolled back with the transaction, so the nonce was not spent by a failed exchange",
        )
        val retried = issuedOf(exchange(app.port, installation.credential, token))
        assertEquals(201, retried.status, "the same token and the same nonce sign in once the storage fault is gone")
        assertEquals(1, rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject))
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_sign_in_nonces WHERE nonce_verifier = ?", SessionService.verifierOf(nonce)),
            "and the successful retry is what spends it",
        )
    }

    @Test
    fun aStorageFailureWhileStoringANonceIsTheRetryableStorageVerdict() {
        val app = startApp()
        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))

        executeDdl("ALTER TABLE google_sign_in_nonces RENAME TO google_sign_in_nonces_away")
        try {
            val failed = postBearer(app.port, "/api/v1/sessions/google/nonce", installation.credential)
            assertEquals(503, failed.status.value(), "a failed nonce write is the storage verdict, got: $failed")
            assertEquals("storage_failure", failed.body.path("code").asText())
            assertEquals(true, failed.body.path("retryable").asBoolean())
        } finally {
            executeDdl("ALTER TABLE google_sign_in_nonces_away RENAME TO google_sign_in_nonces")
        }
    }

    // ── the route refuses what it cannot read, before writing anything ───────

    @Test
    fun anAbsentOrUnresolvableSessionCredentialIsRefusedAndWritesNothing() {
        val subject = newSubject()
        val token = "gh159-header-token-" + UUID.randomUUID()
        val app = startApp()
        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")
        val noncesBefore = rowCount("SELECT count(*) FROM google_sign_in_nonces")

        for (authorization in listOf(
            null, // no header at all
            token, // the Google token where a session credential belongs
            "Basic $token", // an unsupported scheme
            "Bearer", // the scheme word with no value
            "Bearer   ", // the scheme with a blank value
            "Bearer not-a-real-credential", // an unknown credential
        )) {
            val refused = exchangeWithHeader(app.port, authorization, token)
            assertEquals(401, refused.status.value(), "Authorization \"$authorization\" must be refused")
            assertEquals("unauthorized", refused.body.path("code").asText())
        }
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "a refused credential creates no account")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "and no session")
        assertEquals(noncesBefore, rowCount("SELECT count(*) FROM google_sign_in_nonces"), "and no nonce")
        assertEquals(
            0,
            rowCount("SELECT count(*) FROM google_accounts WHERE provider_subject = ?", subject),
            "the refused token never reached the verifier",
        )
        assertEquals(200, current(app.port, installation.credential).status.value(), "positive control: the real credential still resolves")
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, null, null))
        assertEquals(201, exchange(app.port, installation.credential, token).status.value())
    }

    @Test
    fun everyBodyThisRouteCannotReadIsRefusedBeforeTheTokenIsVerified() {
        val subject = newSubject()
        val token = "gh159-body-token-" + UUID.randomUUID()
        val app = startApp()
        val installation = issuedOf(post(app.port, "/api/v1/sessions/anonymous"))
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")

        val cases = listOf(
            // a wrong or missing media type is the §4 415, whatever the body says
            Triple("""{"idToken":"some-token"}""", "text/plain", 415),
            Triple("""{"idToken":"some-token"}""", null, 415),
            // the body is one `idToken` string: the strict wire rules refuse
            // a renamed property, an extra one, a missing one, a null, nothing
            Triple("{\"token\":\"some-token\"}", "application/json", 400),
            Triple("{\"idToken\":\"some-token\",\"extra\":1}", "application/json", 400),
            Triple("{}", "application/json", 400),
            Triple("""{"idToken":null}""", "application/json", 400),
            Triple("", "application/json", 400),
            // blank and over-long tokens are refused here, not by the verifier:
            // the fake verifier's unknown-token refusal is 401, so a 400 below
            // is this route's own check having run first
            Triple("""{"idToken":""}""", "application/json", 400),
            Triple("""{"idToken":"   "}""", "application/json", 400),
            Triple("""{"idToken":"${"a".repeat(IdentityController.MAX_ID_TOKEN_CHARACTERS + 1)}"}""", "application/json", 400),
        )
        for ((body, contentType, expected) in cases) {
            val refused = exchangeBody(app.port, "Bearer ${installation.credential}", contentType, body)
            assertEquals(expected, refused.status.value(), "body \"$body\" as $contentType must answer $expected, got: $refused")
            assertEquals(
                if (expected == 415) "unsupported_media_type" else "invalid_request",
                refused.body.path("code").asText(),
                "for body \"$body\"",
            )
        }
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "no refused body wrote an account row")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "and no session row")

        // The cap and the media-type rule are not stricter than they claim.
        // A maximal token reaches the verifier, which refuses an unknown token
        // with 401 — so the 400 on one character more was this route's own cap.
        val maximalBody = """{"idToken":"${"b".repeat(IdentityController.MAX_ID_TOKEN_CHARACTERS)}"}"""
        val maximal = exchangeBody(app.port, "Bearer ${installation.credential}", "application/json", maximalBody)
        assertEquals(401, maximal.status.value(), "a maximal token is read by the route and refused by the verifier")
        assertEquals("unauthorized", maximal.body.path("code").asText())
        prepareSignIn(app, installation.credential, token, VerifiedGoogleIdentity(subject, null, null))
        assertEquals(
            201,
            exchangeBody(
                app.port,
                "Bearer ${installation.credential}",
                "application/json; charset=UTF-8",
                """{"idToken":"$token"}""",
            ).status.value(),
            "a concrete JSON type with a parameter is accepted",
        )
        assertEquals(accountsBefore + 1, rowCount("SELECT count(*) FROM google_accounts"), "and that last exchange did create the account")
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /** A provider subject of its own, so each test's account assertions cannot
     *  be disturbed by another test's rows in the shared container database. */
    private fun newSubject(): String = "gh159-subject-" + UUID.randomUUID()

    /**
     * Starts the production application against the test container on an
     * ephemeral port, with [TestConfiguration] supplying the fixed clock and
     * the deterministic fake verifier for this test's tokens.
     */
    /**
     * The fake verifier's token table is mutable and travels with the started
     * app: a test registers the token it is about to exchange only after it has
     * the nonce the nonce route issued for that session, because the identity a
     * token answers with must carry exactly that nonce.
     */
    private fun startApp(
        tokens: MutableMap<String, VerifiedGoogleIdentity> = mutableMapOf(),
        rejections: Map<String, String> = emptyMap(),
    ): StartedApp {
        TestConfiguration.state = TestState(FixedClock.of(FIXED_NOW), tokens, rejections)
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

    private data class HttpResult(val status: HttpStatusCode, val body: JsonNode)

    /** A 201 session body, or the session a creation returned, in one shape. */
    private data class Issued(val status: Int, val principalId: String, val credential: String, val expiresAt: Instant)

    private fun issuedOf(result: HttpResult) = Issued(
        result.status.value(),
        result.body.path("principalId").asText(),
        result.body.path("credential").asText(),
        CanonicalUtc.parse(result.body.path("expiresAt").asText()),
    )

    private fun post(port: Int, path: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
    )

    /** A bodyless POST with a Bearer session credential. */
    private fun postBearer(port: Int, path: String, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .header("Authorization", "Bearer $credential")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
    )

    /**
     * `POST /api/v1/sessions/google/nonce` for [credential], returning the
     * nonce it issues: short-lived against the injected clock, and stored only
     * as its digest — the value itself is on the wire and in no column.
     */
    private fun issuedNonce(port: Int, credential: String): String {
        val issued = postBearer(port, "/api/v1/sessions/google/nonce", credential)
        assertEquals(201, issued.status.value(), "the nonce route issues a nonce for a current session, got: $issued")
        assertEquals(
            STORED_NOW.plus(GoogleAccountExchange.NONCE_TTL),
            CanonicalUtc.parse(issued.body.path("expiresAt").asText()),
            "the nonce is short-lived, from the injected clock: $issued",
        )
        val nonce = issued.body.path("nonce").asText()
        assertTrue(nonce.length >= 32, "the nonce is an opaque value of the session credential's format: $nonce")
        assertEquals(
            listOf(listOf(SessionService.verifierOf(nonce))),
            rows(
                "SELECT nonce_verifier FROM google_sign_in_nonces WHERE principal_id = ?::uuid",
                current(port, credential).body.path("principalId").asText(),
            ),
            "the stored row is the nonce's digest, bound to the calling principal",
        )
        return nonce
    }

    /**
     * The sign-in a real client performs, in the order the routes require:
     * issue a nonce for [credential]'s session, then teach the fake verifier
     * that [token] verifies to [identity] carrying exactly that nonce. Returns
     * the nonce, so a test can reuse or age it.
     */
    private fun prepareSignIn(
        app: StartedApp,
        credential: String,
        token: String,
        identity: VerifiedGoogleIdentity,
    ): String {
        val nonce = issuedNonce(app.port, credential)
        app.tokens[token] = identity.copy(nonce = nonce)
        return nonce
    }

    /**
     * Exchanges [token] for [credential] and requires the 401 with nothing
     * written: no account row, no session row, no nonce row, and the caller's
     * own session still current. Every count is taken before the request, so
     * the assertion is about this one refusal.
     */
    private fun assertRefusedWithNothingWritten(port: Int, credential: String, token: String, what: String) {
        val accountsBefore = rowCount("SELECT count(*) FROM google_accounts")
        val sessionsBefore = rowCount("SELECT count(*) FROM anonymous_sessions")
        val noncesBefore = rowCount("SELECT count(*) FROM google_sign_in_nonces")

        val refused = exchange(port, credential, token)
        assertEquals(401, refused.status.value(), "OD1: $what must be refused, got: $refused")
        assertEquals("unauthorized", refused.body.path("code").asText(), "for $what")
        assertEquals(false, refused.body.path("retryable").asBoolean(), "the refusal is not retryable for $what")
        assertEquals(accountsBefore, rowCount("SELECT count(*) FROM google_accounts"), "no account row for $what")
        assertEquals(sessionsBefore, rowCount("SELECT count(*) FROM anonymous_sessions"), "no session row for $what")
        assertEquals(noncesBefore, rowCount("SELECT count(*) FROM google_sign_in_nonces"), "no nonce row for $what")
        assertEquals(
            200,
            current(port, credential).status.value(),
            "the refused sign-in left the caller's own session current for $what",
        )
    }

    /** `POST /api/v1/sessions/google` with a Bearer session credential. */
    private fun exchange(port: Int, credential: String, idToken: String): HttpResult =
        exchangeBody(port, "Bearer $credential", "application/json", """{"idToken":"$idToken"}""")

    private fun exchangeWithHeader(port: Int, authorization: String?, idToken: String): HttpResult =
        exchangeBody(port, authorization, "application/json", """{"idToken":"$idToken"}""")

    /** `POST /api/v1/sessions/google` carrying an `X-Device-Token` header, as #399's clients send it. */
    private fun exchangeWithDeviceToken(port: Int, credential: String, idToken: String, deviceToken: String): HttpResult =
        send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/google"))
                .header("Authorization", "Bearer $credential")
                .header("X-Device-Token", deviceToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"idToken":"$idToken"}"""))
                .build(),
        )

    /** The exchange route with a chosen Authorization header, Content-Type, and body. */
    private fun exchangeBody(port: Int, authorization: String?, contentType: String?, body: String?): HttpResult {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions/google"))
            .POST(HttpRequest.BodyPublishers.ofString(body.orEmpty()))
        authorization?.let { builder.header("Authorization", it) }
        contentType?.let { builder.header("Content-Type", it) }
        return send(builder.build())
    }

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

    private fun getPreferences(port: Int, credential: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/preferences"))
            .header("Authorization", "Bearer $credential")
            .GET()
            .build(),
    )

    private fun putPreferences(port: Int, credential: String, json: String): HttpResult = send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/preferences"))
            .header("Authorization", "Bearer $credential")
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(json))
            .build(),
    )

    /** The preferences document as one comparable string: `targets/ui`. */
    private fun preferencesText(body: JsonNode): String =
        body.path("targetLanguages").joinToString(",") { it.asText() } + "/" + body.path("uiLanguage").asText()

    private fun send(request: HttpRequest): HttpResult {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return HttpResult(HttpStatusCode.valueOf(response.statusCode()), readJson(response.body()))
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
     * The first column of the first row, read as an instant. `timestamptz` is
     * read through [java.time.OffsetDateTime]: the driver refuses a direct
     * `Instant` conversion for that type.
     */
    private fun storedInstant(sql: String, vararg values: Any?): Instant? = withConnection { connection ->
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { result ->
                if (result.next()) result.getObject(1, OffsetDateTime::class.java)?.toInstant() else null
            }
        }
    }

    private fun executeDdl(sql: String) = withConnection { connection ->
        connection.createStatement().use { statement -> statement.execute(sql) }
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

    /**
     * Every `locus` in the public schema whose text column carries [needle]:
     * one probe per text column of every table, `flyway_schema_history` aside.
     *
     * The scan covers the types a token could land in — `text` and
     * `character varying`. It does not cover `jsonb` or `text[]` values, which
     * this exchange writes nowhere, nor `uuid` columns, which cannot hold a
     * Google token.
     */
    private fun storedValuesContaining(needle: String): List<String> {
        val columns: List<Pair<String, String>> = withConnection { connection ->
            connection.prepareStatement(
                "SELECT table_name, column_name FROM information_schema.columns " +
                    "WHERE table_schema = 'public' AND data_type IN ('text', 'character varying') " +
                    "AND table_name <> 'flyway_schema_history' " +
                    "ORDER BY table_name, column_name",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    val found = mutableListOf<Pair<String, String>>()
                    while (result.next()) {
                        found += result.getString("table_name") to result.getString("column_name")
                    }
                    found
                }
            }
        }
        assertTrue(columns.isNotEmpty(), "the schema must expose text columns to scan")
        return withConnection { connection ->
            columns.flatMap { column ->
                // The locus is a literal, not a parameter: PostgreSQL cannot
                // infer the type of an untyped placeholder in the select list.
                val locus = "${column.first}.${column.second}"
                val sql = "SELECT '$locus' AS locus FROM \"${column.first}\" WHERE \"${column.second}\" LIKE ?"
                val hits = mutableListOf<String>()
                connection.prepareStatement(sql).use { statement ->
                    statement.setString(1, "%$needle%")
                    statement.executeQuery().use { result ->
                        while (result.next()) {
                            hits += result.getString("locus")
                        }
                    }
                }
                hits
            }
        }
    }

    /** The clock every session in this suite is issued at. */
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
        val rejections: Map<String, String>,
    )

    /**
     * The test-side primary beans: the fixed clock the issued expiries are
     * computed from, and the deterministic [GoogleTokenVerifier] the exchange
     * route resolves its token through.
     *
     * The fake receives the token string exactly as the route received it —
     * which is what makes AC4's scan mean something — and answers it with the
     * identity or the refusal this test declared. The state is handed over
     * through the companion because `SpringApplicationBuilder` takes classes,
     * and the tests of this suite run one at a time.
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
            val current = state!!
            current.rejections[idToken]?.let { reason -> throw GoogleTokenRejectedException(reason) }
            current.tokens[idToken]
                ?: throw GoogleTokenRejectedException("the test verifier knows no such token")
        }
    }
}
