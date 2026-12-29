package dev.phrasematch.android.account

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.newHttpClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

// The identity client against MockWebServer (GH-254): every acceptance
// criterion is proved with exact recorded requests — AC1 one POST to
// <prefix>/api/v1/sessions/anonymous returning the three fields, AC2 the
// Bearer credential on both Google routes, AC3 the exchange body being
// exactly {"idToken":"t"} under application/json, AC4 a 401 ending as
// ClientFailure.Http(401) classified by status while `unauthorized` stays
// out of the envelopeError decoding, AC5 a 201 body without `credential`
// ending as ClientFailure.InvalidResponse — plus the current route, the
// wrong-status and unknown-field strictness, and a recognized envelope code
// riding along on a non-success status. GH-258's DELETE /api/v1/account is
// proved as one confirmed DELETE with the Bearer credential and the exact
// {"confirm":"DELETE"} body, and its non-success statuses as status verdicts.

class OkHttpIdentityClientTest {

    private lateinit var server: MockWebServer
    private lateinit var endpoint: BackendEndpoint

    private val principalId = "11111111-1111-1111-1111-111111111111"
    private val expiresAt = "2026-01-01T00:00:00Z"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        endpoint = BackendEndpoint.parse(server.url("/pm").toString())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- harness --------------------------------------------------------------

    private fun client(deviceToken: (suspend () -> String)? = null): OkHttpIdentityClient {
        val configuration = ClientConfiguration(endpoint)
        return OkHttpIdentityClient(configuration, newHttpClient(configuration), deviceToken)
    }

    private fun jsonResponse(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(10, TimeUnit.SECONDS)
            ?: throw AssertionError("no request reached the server within 10s")

    /** The recorded request's URL; a recorded request always carries one. */
    private val RecordedRequest.url: okhttp3.HttpUrl
        get() = requestUrl ?: throw AssertionError("the recorded request carries no URL")

    private fun issuedSessionJson(
        principal: String = principalId,
        credential: String = "abc",
        expires: String = expiresAt,
    ): String =
        """{"principalId":"$principal","credential":"$credential","expiresAt":"$expires"}"""

    // ---- AC1: one anonymous POST under the prefix ------------------------------

    @Test
    fun createAnonymousPostsOnceUnderThePrefix() = runBlocking {
        server.enqueue(jsonResponse(201, issuedSessionJson()))

        val session = client().createAnonymous()

        assertEquals(
            IssuedSession(principalId, "abc", expiresAt),
            session,
        )
        val request = takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/pm/api/v1/sessions/anonymous", request.url.encodedPath)
        // Exactly one POST: the client issues no follow-up call.
        assertEquals(1, server.requestCount)
    }

    // ---- #288 AC4: all four routes are served under /api/v1 ---------------------

    @Test
    fun identityRoutesUseApiV1() = runBlocking {
        server.enqueue(jsonResponse(201, issuedSessionJson()))
        server.enqueue(
            jsonResponse(200, """{"principalId":"$principalId","expiresAt":"$expiresAt"}""")
        )
        server.enqueue(
            jsonResponse(201, """{"nonce":"nonce-1","expiresAt":"$expiresAt"}""")
        )
        server.enqueue(jsonResponse(201, issuedSessionJson(credential = "acct")))

        val identity = client()
        identity.createAnonymous()
        identity.current("cred-1")
        identity.googleNonce("cred-1")
        identity.exchangeGoogle("cred-1", "t")

        val anonymous = takeRequest()
        assertEquals("POST", anonymous.method)
        assertEquals("/pm/api/v1/sessions/anonymous", anonymous.url.encodedPath)

        val current = takeRequest()
        assertEquals("GET", current.method)
        assertEquals("/pm/api/v1/sessions/current", current.url.encodedPath)
        assertEquals("Bearer cred-1", current.getHeader("Authorization"))

        val nonce = takeRequest()
        assertEquals("POST", nonce.method)
        assertEquals("/pm/api/v1/sessions/google/nonce", nonce.url.encodedPath)
        assertEquals("Bearer cred-1", nonce.getHeader("Authorization"))

        val exchange = takeRequest()
        assertEquals("POST", exchange.method)
        assertEquals("/pm/api/v1/sessions/google", exchange.url.encodedPath)
        assertEquals("Bearer cred-1", exchange.getHeader("Authorization"))
        assertEquals(4, server.requestCount)
    }

    // ---- AC2: the Bearer credential on both Google routes ----------------------

    @Test
    fun googleRoutesSendTheBearerCredential() = runBlocking {
        server.enqueue(
            jsonResponse(201, """{"nonce":"nonce-1","expiresAt":"$expiresAt"}""")
        )
        server.enqueue(jsonResponse(201, issuedSessionJson(credential = "acct")))

        val identity = client()
        val nonce = identity.googleNonce("cred-1")
        val session = identity.exchangeGoogle("cred-1", "t")

        assertEquals(IssuedNonce("nonce-1", expiresAt), nonce)
        assertEquals(IssuedSession(principalId, "acct", expiresAt), session)

        val nonceRequest = takeRequest()
        assertEquals("POST", nonceRequest.method)
        assertEquals("/pm/api/v1/sessions/google/nonce", nonceRequest.url.encodedPath)
        assertEquals("Bearer cred-1", nonceRequest.getHeader("Authorization"))

        val exchangeRequest = takeRequest()
        assertEquals("POST", exchangeRequest.method)
        assertEquals("/pm/api/v1/sessions/google", exchangeRequest.url.encodedPath)
        assertEquals("Bearer cred-1", exchangeRequest.getHeader("Authorization"))
        assertEquals(2, server.requestCount)
    }

    // ---- AC3: the exchange body is only the ID token ----------------------------

    @Test
    fun exchangeSendsOnlyTheIdToken() = runBlocking {
        server.enqueue(jsonResponse(201, issuedSessionJson(principalId, "acct")))

        client().exchangeGoogle("cred-1", "t")

        val request = takeRequest()
        assertEquals("""{"idToken":"t"}""", request.body.readUtf8())
        assertEquals("application/json", request.getHeader("Content-Type"))
    }

    @Test
    fun exchangeSendsDeviceToken() = runBlocking {
        // AC18 (#398): the exchange request to /api/v1/sessions/google
        // carries X-Device-Token equal to the supplied token.
        server.enqueue(jsonResponse(201, issuedSessionJson(principalId, "acct")))

        client(deviceToken = { "dt" }).exchangeGoogle("cred-1", "t")

        val request = takeRequest()
        assertEquals("/pm/api/v1/sessions/google", request.url.encodedPath)
        assertEquals("dt", request.getHeader("X-Device-Token"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun restoreSendsDeviceToken() = runBlocking {
        // AC19 (#398): the restore request carries X-Device-Token equal
        // to the supplied token.
        server.enqueue(jsonResponse(201, issuedSessionJson(credential = "acct-restored")))

        client(deviceToken = { "dt" }).restoreGoogle("cred-1", "t")

        val request = takeRequest()
        assertEquals("/pm/api/v1/sessions/google/restore", request.url.encodedPath)
        assertEquals("dt", request.getHeader("X-Device-Token"))
        assertEquals(1, server.requestCount)
    }

    // ---- GH-299 AC1: the restore route replays the exchange ---------------------

    @Test
    fun restorePostsTheExchangeBodyToTheRestoreRoute() = runBlocking {
        server.enqueue(jsonResponse(201, issuedSessionJson(credential = "acct-restored")))

        val session = client().restoreGoogle("cred-1", "t")

        assertEquals(IssuedSession(principalId, "acct-restored", expiresAt), session)
        val request = takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/pm/api/v1/sessions/google/restore", request.url.encodedPath)
        assertEquals("Bearer cred-1", request.getHeader("Authorization"))
        assertEquals("""{"idToken":"t"}""", request.body.readUtf8())
        assertEquals("application/json", request.getHeader("Content-Type"))
        // Exactly one POST: the client confirms once and issues no follow-up call.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aRestoredAccountOutsideItsWindowIsAnHttpFailure() {
        // The restore route answers the same refusals as the exchange, and a
        // closed recovery window is the plain 401 — the envelope code
        // `unauthorized` is not in the set, so the status is the verdict.
        server.enqueue(
            jsonResponse(
                401,
                """{"code":"unauthorized","message":"the recovery window has closed","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().restoreGoogle("cred-1", "t") }
        }

        assertEquals(401, failure.status)
        assertNull(failure.error)
        val request = takeRequest()
        assertEquals("/pm/api/v1/sessions/google/restore", request.url.encodedPath)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun theRestoreOfferDecodesWithItsEnvelopeCode() {
        // The 409 the exchange answers is now a recognized envelope code, so it
        // rides along with the status the restore route reports it on.
        server.enqueue(
            jsonResponse(
                409,
                """{"code":"account_deletion_pending","message":"confirm to restore it","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().exchangeGoogle("cred-1", "t") }
        }

        assertEquals(409, failure.status)
        assertEquals(
            ApiError("account_deletion_pending", "confirm to restore it", false),
            failure.error,
        )
    }

    // ---- GH-258 AC1: the deletion is one confirmed DELETE ------------------------

    @Test
    fun deleteAccountSendsOneConfirmedDelete() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))

        client().deleteAccount("cred-1")

        val request = takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/pm/api/v1/account", request.url.encodedPath)
        assertEquals("Bearer cred-1", request.getHeader("Authorization"))
        assertEquals("""{"confirm":"DELETE"}""", request.body.readUtf8())
        assertEquals("application/json", request.getHeader("Content-Type"))
        // Exactly one DELETE: the client retries nothing and issues no
        // follow-up call after the 204.
        assertEquals(1, server.requestCount)
    }

    // ---- GH-258: the deletion's failure verdicts ----------------------------------

    @Test
    fun deleteAccountNonSuccessIsAnHttpVerdict() {
        // The 503 a storage failure answers with, and the 401 of a credential
        // the backend no longer knows: both are ClientFailure.Http classified
        // by the status, and neither is retried.
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(401))

        val identity = client()
        val unavailable = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { identity.deleteAccount("cred-1") }
        }
        assertEquals(503, unavailable.status)

        val unauthorized = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { identity.deleteAccount("cred-1") }
        }
        assertEquals(401, unauthorized.status)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun deleteAccountSuccessThatIsNotNoContentIsInvalidResponse() = runBlocking {
        // A 200 where the route answers 204 is not this route's success.
        server.enqueue(MockResponse().setResponseCode(200))

        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client().deleteAccount("cred-1") }
        }
        assertEquals(1, server.requestCount)
    }

    // ---- AC4: a 401 is an HTTP-status verdict ------------------------------------

    @Test
    fun unauthorizedIsHttp401() {
        // The 401 envelope's code is `unauthorized`, which is not in the
        // Android envelopeError set: the status alone must decide.
        server.enqueue(
            jsonResponse(
                401,
                """{"code":"unauthorized","message":"this route needs a session credential","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().current("stale-credential") }
        }

        assertEquals(401, failure.status)
        assertNull(failure.error)
        val request = takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/pm/api/v1/sessions/current", request.url.encodedPath)
        assertEquals("Bearer stale-credential", request.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun unreadableErrorBodyKeepsTheStatus() {
        server.enqueue(
            jsonResponse(401, """{"code":"unauthorized","message":"cut off","retryable":false}""")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().current("stale-credential") }
        }

        assertEquals(401, failure.status)
        assertNull(failure.error)
    }

    // ---- AC5: a 201 body without the credential -----------------------------------

    @Test
    fun missingCredentialIsInvalidResponse() {
        server.enqueue(
            jsonResponse(201, """{"principalId":"$principalId","expiresAt":"$expiresAt"}""")
        )

        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client().createAnonymous() }
        }
        assertEquals(1, server.requestCount)
    }

    // ---- the current route's success shape ------------------------------------------

    @Test
    fun currentReturnsTheResolvedSession() = runBlocking {
        server.enqueue(
            jsonResponse(200, """{"principalId":"$principalId","expiresAt":"$expiresAt"}""")
        )

        val current = client().current("cred-1")

        assertEquals(CurrentSession(principalId, expiresAt), current)
        val request = takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/pm/api/v1/sessions/current", request.url.encodedPath)
        assertEquals("Bearer cred-1", request.getHeader("Authorization"))
    }

    // ---- a success with the wrong status is an invalid response ----------------------

    @Test
    fun successWithTheWrongStatusIsInvalidResponse() = runBlocking {
        // A 200 where the creation route answers 201 …
        server.enqueue(jsonResponse(200, issuedSessionJson()))
        // … and a 201 where the current route answers 200.
        server.enqueue(
            jsonResponse(201, """{"principalId":"$principalId","expiresAt":"$expiresAt"}""")
        )

        val identity = client()
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { identity.createAnonymous() }
        }
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { identity.current("cred-1") }
        }
        assertEquals(2, server.requestCount)
    }

    // ---- unknown fields are refused, not skipped ---------------------------------------

    @Test
    fun unknownFieldsAreRefused() {
        server.enqueue(
            jsonResponse(
                201,
                """{"principalId":"$principalId","credential":"abc","expiresAt":"$expiresAt","extra":true}""",
            )
        )

        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client().createAnonymous() }
        }
    }

    // ---- a recognized envelope code rides along on a failure --------------------------

    @Test
    fun envelopeErrorAccompaniesItsStatus() {
        // 400 invalid_request IS in the envelopeError set, so the decoded
        // error travels with the status verdict.
        server.enqueue(
            jsonResponse(
                400,
                """{"code":"invalid_request","message":"the request body is not one valid document","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().exchangeGoogle("cred-1", "t") }
        }

        assertEquals(400, failure.status)
        assertEquals(
            ApiError("invalid_request", "the request body is not one valid document", false),
            failure.error,
        )
    }
}