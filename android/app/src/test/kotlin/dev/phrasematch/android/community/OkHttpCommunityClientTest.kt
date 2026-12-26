package dev.phrasematch.android.community

import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.AccountState
import dev.phrasematch.android.account.CurrentSession
import dev.phrasematch.android.account.IdentityClient
import dev.phrasematch.android.account.IssuedNonce
import dev.phrasematch.android.account.IssuedSession
import dev.phrasematch.android.account.SessionCredentialStore
import dev.phrasematch.android.account.StoredSession
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.newHttpClient
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// The community client against MockWebServer (GH-261, part of #4): every
// acceptance criterion is proved with exact recorded requests. AC1 —
// acceptTerms, setLike (PUT and DELETE) and addComment each send one request
// with the Bearer credential to the route #160 defines, with the one-property
// bodies the routes require; AC2 — thread decodes the comments in the
// server's order and keeps nextBefore; AC3 — a 401 invalidates the credential
// the request used (the store's read-then-clear trace and the Anonymous
// state) and makes no second request. The `unauthorized` code stays outside
// the envelopeError decoding, so that refusal is classified by its HTTP
// status, while `terms_required` is in the set (GH-381): the terms refusal
// arrives with its decoded envelope beside the 403; plus the wrong-status and
// unknown-field strictness and a recognized envelope code riding along on a
// non-success status. The report route (GH-265) is covered by
// reportSendsTargetAndReason and repeatedReportIsSuccess: one authenticated
// POST carrying the contract's three fields, and both the 201 new and the
// 200 repeat answers treated as success — and by
// anExpiredAccountSendsNoReportAndStaysAnonymous, where the account expires
// and the report fails locally as a 401 with no request and no anonymous
// session created.
//
// The session is a real AccountSessionManager over a fake store holding one
// live account session, and every collaborator call — store reads and clears,
// identity-client calls — is recorded into one shared trace, so "the
// credential came from the stored session", "no second request" and "only the
// 401 clears" are proved by the exact trace sequences.
//
// The counterpart-like read (#380) is covered by
// readCounterpartLikesUsesAccountAndPreservesPrefix,
// counterpartLikeReadRejectsMalformedSuccess and
// counterpartLikeReadInvalidatesOnUnauthorizedWithoutRetry: one prefixed
// authenticated GET decoded into the ID-keyed map, the three malformed 200
// bodies (a missing liked field, a duplicate variantId, a negative count)
// each an InvalidResponse, and a 401 invalidating the used credential with
// no second request.

class OkHttpCommunityClientTest {

    private lateinit var server: MockWebServer
    private lateinit var endpoint: BackendEndpoint
    private lateinit var trace: MutableList<String>
    private lateinit var store: FakeSessionStore
    private lateinit var identity: FakeIdentityClient
    private lateinit var manager: AccountSessionManager

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        endpoint = BackendEndpoint.parse(server.url("/pm").toString())
        trace = mutableListOf()
        // One live account session: the manager reuses it with a single store
        // read and never needs the identity client.
        store = FakeSessionStore(trace, StoredSession(ACCOUNT_PRINCIPAL, CREDENTIAL, LATER, isAccount = true))
        identity = FakeIdentityClient(trace)
        manager = AccountSessionManager(BACKEND_KEY, identity, store, pinnedClock())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- harness --------------------------------------------------------------

    private fun client(): OkHttpCommunityClient {
        val configuration = ClientConfiguration(endpoint)
        return OkHttpCommunityClient(configuration, manager, newHttpClient(configuration))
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

    private fun pinnedClock(): Clock = Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC)

    private fun commentJson(id: Long, body: String, createdAt: String = "2026-01-02T03:04:05Z"): String =
        """{"id":$id,"senseId":"$SENSE_ID","authorPrincipalId":"$ACCOUNT_PRINCIPAL","body":"$body","createdAt":"$createdAt"}"""

    // ---- AC1: each write sends one authenticated request ------------------------

    @Test
    fun writesSendOneAuthenticatedRequest() = runBlocking {
        server.enqueue(jsonResponse(204, ""))
        server.enqueue(jsonResponse(200, """{"liked":true,"count":3}"""))
        server.enqueue(jsonResponse(200, """{"liked":false,"count":2}"""))
        server.enqueue(jsonResponse(201, commentJson(7, "hello")))

        val client = client()
        client.acceptTerms()
        val liked = client.setLike(VARIANT_ID, liked = true)
        val unliked = client.setLike(VARIANT_ID, liked = false)
        val comment = client.addComment(SENSE_ID, "hello")

        // The returned values are the server's, decoded.
        assertEquals(LikeState(liked = true, count = 3), liked)
        assertEquals(LikeState(liked = false, count = 2), unliked)
        assertEquals(Comment(7, SENSE_ID, ACCOUNT_PRINCIPAL, "hello", "2026-01-02T03:04:05Z"), comment)

        // The acceptance: one POST to the #160 route, the Bearer credential,
        // and the body is exactly {"termsId":"dev-1"}.
        val terms = takeRequest()
        assertEquals("POST", terms.method)
        assertEquals("/pm/api/v1/terms/acceptance", terms.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", terms.getHeader("Authorization"))
        assertEquals("""{"termsId":"dev-1"}""", terms.body.readUtf8())
        assertEquals("application/json", terms.getHeader("Content-Type"))

        // The like: one PUT to the variant's like route.
        val like = takeRequest()
        assertEquals("PUT", like.method)
        assertEquals("/pm/api/v1/variants/$VARIANT_ID/like", like.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", like.getHeader("Authorization"))

        // The unlike: one DELETE of the same route.
        val unlike = takeRequest()
        assertEquals("DELETE", unlike.method)
        assertEquals("/pm/api/v1/variants/$VARIANT_ID/like", unlike.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", unlike.getHeader("Authorization"))

        // The comment: one POST to the sense's comment route, and the body is
        // exactly {"body":"hello"}.
        val posted = takeRequest()
        assertEquals("POST", posted.method)
        assertEquals("/pm/api/v1/senses/$SENSE_ID/comments", posted.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", posted.getHeader("Authorization"))
        assertEquals("""{"body":"hello"}""", posted.body.readUtf8())
        assertEquals("application/json", posted.getHeader("Content-Type"))

        // One request per method: no retries and no follow-up calls.
        assertEquals(4, server.requestCount)

        // The credential came from the stored session: each write made exactly
        // one store read, and the identity client was never asked for one.
        assertEquals(
            List(4) { "store read $BACKEND_KEY" },
            trace,
        )
    }

    // ---- AC2: the thread keeps the server's order -------------------------------

    @Test
    fun threadKeepsServerOrder() = runBlocking {
        // The server's page: the three newest comments newest first, with the
        // exclusive cursor past the page.
        server.enqueue(
            jsonResponse(
                200,
                """{"items":[${commentJson(21, "comment-21")},${commentJson(20, "comment-20")},${commentJson(19, "comment-19")}],"nextBefore":19}""",
            )
        )

        val page = client().thread(SENSE_ID)

        assertEquals(
            "the decoded comments keep the server's order",
            listOf(21L, 20L, 19L),
            page.items.map { it.id },
        )
        assertEquals(
            "every item decodes to the comment the server served at its place",
            listOf("comment-21", "comment-20", "comment-19"),
            page.items.map { it.body },
        )
        assertEquals(19L, page.nextBefore ?: throw AssertionError("the exclusive cursor survived the decode"))

        val request = takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/pm/api/v1/senses/$SENSE_ID/comments", request.url.encodedPath)
        // The merged route takes no credential: the read authenticates as nobody.
        assertNull(request.getHeader("Authorization"))
        assertEquals(1, server.requestCount)

        // The read needs no session at all: no store read and no identity call.
        assertTrue(trace.isEmpty())
    }

    @Test
    fun aThreadAtItsEndCarriesNoCursor() = runBlocking {
        server.enqueue(jsonResponse(200, """{"items":[],"nextBefore":null}"""))

        val page = client().thread(SENSE_ID)

        assertEquals(emptyList<Comment>(), page.items)
        assertNull(page.nextBefore)
        assertEquals(1, server.requestCount)
    }

    // ---- the report (#265): one authenticated POST; 200 and 201 succeed -----

    @Test
    fun reportSendsTargetAndReason() = runBlocking {
        // A new report answers 201 with the stored row.
        server.enqueue(jsonResponse(201, """{"reportId":5,"status":"pending"}"""))

        client().report(ReportTarget(ReportTargetType.COMMENT, "c1"), ReportReason.SPAM)

        val request = takeRequest()
        // One POST to the #162 route under the endpoint's prefix, the Bearer
        // credential, and the body is exactly the three fields, in the
        // contract's order.
        assertEquals("POST", request.method)
        assertEquals("/pm/api/v1/reports", request.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", request.getHeader("Authorization"))
        assertEquals("""{"targetType":"comment","targetId":"c1","reason":"spam"}""", request.body.readUtf8())
        assertEquals("application/json", request.getHeader("Content-Type"))

        // One request: no retries and no follow-up calls, and the credential
        // came from the stored session with a single store read.
        assertEquals(1, server.requestCount)
        assertEquals(listOf("store read $BACKEND_KEY"), trace)
    }

    @Test
    fun anExpiredAccountSendsNoReportAndStaysAnonymous() = runBlocking {
        // The account session the app believed in expires while the thread is
        // open: the clock advances to the session's own expiry, which is
        // already gone — the backend's sessions are valid *until* that instant.
        val clock = MutableClock(Instant.parse(NOW))
        val expiredStore = FakeSessionStore(trace, StoredSession(ACCOUNT_PRINCIPAL, CREDENTIAL, LATER, isAccount = true))
        val expiredIdentity = FakeIdentityClient(trace)
        val expiredManager = AccountSessionManager(BACKEND_KEY, expiredIdentity, expiredStore, clock)
        val configuration = ClientConfiguration(endpoint)
        val expiredClient = OkHttpCommunityClient(configuration, expiredManager, newHttpClient(configuration))

        // The reader's account expires while the thread is open: equality
        // with the expiry is already gone.
        clock.now = Instant.parse(LATER)

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { expiredClient.report(ReportTarget(ReportTargetType.COMMENT, "c1"), ReportReason.SPAM) }
        }

        // The local account-required failure: the 401 the account-only route
        // itself answers, and no request of any kind reached the server — no
        // anonymous session was minted to carry it.
        assertEquals(401, failure.status)
        assertEquals(0, server.requestCount)

        // The manager read the store once, republished the anonymous state,
        // wrote nothing back, and never asked the identity client for one.
        assertEquals(listOf("store read $BACKEND_KEY"), trace)
        assertEquals(AccountState.Anonymous, expiredManager.state.value)
        assertEquals(StoredSession(ACCOUNT_PRINCIPAL, CREDENTIAL, LATER, isAccount = true), expiredStore.snapshot())
    }

    @Test
    fun repeatedReportIsSuccess() = runBlocking {
        // The same account reporting the same target again answers 200 with
        // the stored row — a success, not a refusal: the call simply returns.
        server.enqueue(jsonResponse(200, """{"reportId":5,"status":"pending"}"""))

        client().report(ReportTarget(ReportTargetType.COMMENT, "c1"), ReportReason.ABUSE)

        val request = takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/pm/api/v1/reports", request.url.encodedPath)
        assertEquals("""{"targetType":"comment","targetId":"c1","reason":"abuse"}""", request.body.readUtf8())
        assertEquals(1, server.requestCount)
    }

    // ---- #380: the account's existing counterpart likes --------------------------

    @Test
    fun readCounterpartLikesUsesAccountAndPreservesPrefix() = runBlocking {
        server.enqueue(
            jsonResponse(
                200,
                """{"items":[{"variantId":"$VARIANT_ID","liked":true,"count":2},""" +
                    """{"variantId":"$VARIANT_ID_TWO","liked":false,"count":0}]}""",
            )
        )

        val states = client().readCounterpartLikes(SENSE_ID)

        // The stubbed entries decode into the ID-keyed map, each with the
        // server's liked value and count.
        assertEquals(
            mapOf(
                VARIANT_ID to LikeState(liked = true, count = 2),
                VARIANT_ID_TWO to LikeState(liked = false, count = 0),
            ),
            states,
        )

        // One GET to the route under the endpoint's path prefix, with the
        // account bearer: the prefix survives and the credential is the
        // stored account's.
        val request = takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/pm/api/v1/senses/$SENSE_ID/counterpart-likes", request.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", request.getHeader("Authorization"))
        assertEquals(1, server.requestCount)

        // The credential came from the stored session: one store read, and
        // the identity client was never asked for one.
        assertEquals(listOf("store read $BACKEND_KEY"), trace)
    }

    @Test
    fun counterpartLikeReadRejectsMalformedSuccess() = runBlocking {
        // A missing `liked` field …
        server.enqueue(jsonResponse(200, """{"items":[{"variantId":"$VARIANT_ID","count":1}]}"""))
        // … a duplicate variantId …
        server.enqueue(
            jsonResponse(
                200,
                """{"items":[{"variantId":"$VARIANT_ID","liked":true,"count":1},""" +
                    """{"variantId":"$VARIANT_ID","liked":false,"count":0}]}""",
            )
        )
        // … and a negative count, each in its own 200 body.
        server.enqueue(jsonResponse(200, """{"items":[{"variantId":"$VARIANT_ID","liked":true,"count":-1}]}"""))

        val client = client()
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client.readCounterpartLikes(SENSE_ID) }
        }
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client.readCounterpartLikes(SENSE_ID) }
        }
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client.readCounterpartLikes(SENSE_ID) }
        }
        assertEquals(3, server.requestCount)

        // None of these is a 401, so nothing is invalidated.
        assertEquals(3, trace.count { it == "store read $BACKEND_KEY" })
    }

    @Test
    fun counterpartLikeReadInvalidatesOnUnauthorizedWithoutRetry() = runBlocking {
        server.enqueue(
            jsonResponse(
                401,
                """{"code":"unauthorized","message":"this route needs an account session credential in the Authorization: Bearer header","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().readCounterpartLikes(SENSE_ID) }
        }

        assertEquals(401, failure.status)
        // `unauthorized` is outside the envelopeError set: the status is the verdict.
        assertNull(failure.error)

        val request = takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/pm/api/v1/senses/$SENSE_ID/counterpart-likes", request.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", request.getHeader("Authorization"))

        // No second request: the invalidation is not a retry.
        assertEquals(1, server.requestCount)

        // The credential the request used was invalidated: one store read for
        // the account credential, then the read-and-clear the manager's
        // invalidate runs — and nothing written back.
        assertEquals(
            listOf("store read $BACKEND_KEY", "store read $BACKEND_KEY", "store clear $BACKEND_KEY"),
            trace,
        )
        assertNull(store.snapshot())
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    // ---- AC3: a 401 invalidates the used credential, once -----------------------

    @Test
    fun unauthorizedInvalidatesWithoutRetry() = runBlocking {
        // The 401 envelope's code is `unauthorized`, which is not in the
        // Android envelopeError set: the status alone must decide.
        server.enqueue(
            jsonResponse(
                401,
                """{"code":"unauthorized","message":"this route needs an account session credential in the Authorization: Bearer header","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().setLike(VARIANT_ID, liked = true) }
        }

        assertEquals(401, failure.status)
        // `unauthorized` is outside the envelopeError set: the status is the verdict.
        assertNull(failure.error)

        val request = takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/pm/api/v1/variants/$VARIANT_ID/like", request.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", request.getHeader("Authorization"))

        // No second request: the invalidation is not a retry.
        assertEquals(1, server.requestCount)

        // The credential the request used was invalidated: one store read for
        // the session, then the read-and-clear the manager's invalidate runs
        // (it clears only when the credential matches the stored one) — and
        // nothing written back.
        assertEquals(
            listOf("store read $BACKEND_KEY", "store read $BACKEND_KEY", "store clear $BACKEND_KEY"),
            trace,
        )
        assertNull(store.snapshot())
        assertEquals(AccountState.Anonymous, manager.state.value)
    }

    @Test
    fun unauthorizedOnTheCommentRouteInvalidatesToo() = runBlocking {
        server.enqueue(
            jsonResponse(
                401,
                """{"code":"unauthorized","message":"this route needs an account session credential","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().addComment(SENSE_ID, "hello") }
        }

        assertEquals(401, failure.status)
        assertNull(failure.error)
        assertEquals(1, server.requestCount)
        assertEquals(
            listOf("store read $BACKEND_KEY", "store read $BACKEND_KEY", "store clear $BACKEND_KEY"),
            trace,
        )
        assertNull(store.snapshot())
    }

    // ---- the other refusals: status verdicts, no invalidation -------------------

    @Test
    fun termsRequiredIsAHttp403AndKeepsTheSession() = runBlocking {
        // `terms_required` is in the envelopeError set (GH-381), so the 403
        // arrives with its decoded envelope beside the status verdict — and
        // only a 401 clears the credential.
        server.enqueue(
            jsonResponse(
                403,
                """{"code":"terms_required","message":"contributing to the community requires accepting the terms first","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().setLike(VARIANT_ID, liked = true) }
        }

        assertEquals(403, failure.status)
        val error = requireNotNull(failure.error) { "the decoded envelope rides along with the 403" }
        assertEquals(ApiError("terms_required", "contributing to the community requires accepting the terms first", false), error)
        assertEquals(false, error.retryable)
        assertEquals(1, server.requestCount)
        assertEquals("a 403 leaves the stored session alone", listOf("store read $BACKEND_KEY"), trace)
        assertEquals(
            StoredSession(ACCOUNT_PRINCIPAL, CREDENTIAL, LATER, isAccount = true),
            store.snapshot(),
        )
    }

    @Test
    fun aRecognizedEnvelopeCodeAccompaniesItsStatus() = runBlocking {
        // A 404 not_found IS in the envelopeError set, so the decoded error
        // travels with the status verdict — and, being no 401, clears nothing.
        server.enqueue(
            jsonResponse(
                404,
                """{"code":"not_found","message":"no stored sense is filed under the id","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().addComment(SENSE_ID, "hello") }
        }

        assertEquals(404, failure.status)
        assertEquals(
            ApiError("not_found", "no stored sense is filed under the id", false),
            failure.error,
        )
        assertEquals(listOf("store read $BACKEND_KEY"), trace)
    }

    // ---- a success with the wrong status is an invalid response -------------------

    @Test
    fun successWithTheWrongStatusIsInvalidResponse() = runBlocking {
        // A 200 where the acceptance route answers 204 …
        server.enqueue(jsonResponse(200, ""))
        // … a 201 where the like route answers 200 …
        server.enqueue(jsonResponse(201, """{"liked":true,"count":1}"""))
        // … and a 200 where the comment POST answers 201.
        server.enqueue(jsonResponse(200, commentJson(7, "hello")))

        val client = client()
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client.acceptTerms() }
        }
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client.setLike(VARIANT_ID, liked = true) }
        }
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client.addComment(SENSE_ID, "hello") }
        }
        assertEquals(3, server.requestCount)
        // None of these is a 401, so nothing is invalidated.
        assertEquals(3, trace.count { it == "store read $BACKEND_KEY" })
    }

    // ---- unknown fields are refused, not skipped ------------------------------------

    @Test
    fun unknownFieldsInASuccessAreRefused() = runBlocking {
        server.enqueue(
            jsonResponse(200, """{"liked":true,"count":1,"extra":true}""")
        )

        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client().setLike(VARIANT_ID, liked = true) }
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun anUndecodableThreadBodyIsAnInvalidResponse() = runBlocking {
        server.enqueue(jsonResponse(200, "not-json"))

        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client().thread(SENSE_ID) }
        }
        assertEquals(1, server.requestCount)
    }

    // ---- fakes --------------------------------------------------------------------

    /** A clock the test moves: [instant] returns whatever [now] holds, so a
     *  session's expiry can be crossed without waiting for it. */
    private class MutableClock(initial: Instant) : Clock() {
        var now: Instant = initial

        override fun withZone(zone: ZoneId): Clock = this
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun instant(): Instant = now
    }

    /** The identity client the manager would only need for a session the
     *  store does not hold; every call is recorded, so an unexpected one
     *  shows up in the trace. */
    private class FakeIdentityClient(private val trace: MutableList<String>) : IdentityClient {

        override suspend fun createAnonymous(): IssuedSession {
            trace += "client createAnonymous"
            return IssuedSession(ACCOUNT_PRINCIPAL, CREDENTIAL, LATER)
        }

        override suspend fun current(credential: String): CurrentSession {
            trace += "client current $credential"
            throw UnsupportedOperationException("the community client resolves no credential itself")
        }

        override suspend fun googleNonce(credential: String): IssuedNonce {
            trace += "client googleNonce $credential"
            throw UnsupportedOperationException("the community client signs no one in")
        }

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client exchangeGoogle $credential"
            throw UnsupportedOperationException("the community client signs no one in")
        }

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client restoreGoogle $credential"
            throw UnsupportedOperationException("the community client restores no session")
        }

        override suspend fun deleteAccount(credential: String) {
            trace += "client deleteAccount $credential"
            throw UnsupportedOperationException("the community client deletes no account")
        }
    }

    /** The session store, recording every read and clear into the same
     *  [trace], so the 401 invalidation is proved by the exact sequence. */
    private class FakeSessionStore(
        private val trace: MutableList<String>,
        initial: StoredSession? = null,
    ) : SessionCredentialStore {

        private var stored: StoredSession? = initial

        /** The stored session as it stands now, without joining the trace. */
        fun snapshot(): StoredSession? = stored

        override suspend fun read(backendKey: String): StoredSession? {
            require(backendKey == BACKEND_KEY) { "the manager asked for another backend: $backendKey" }
            trace += "store read $BACKEND_KEY"
            return stored
        }

        override suspend fun write(backendKey: String, session: StoredSession) {
            require(backendKey == BACKEND_KEY) { "the manager wrote another backend: $backendKey" }
            trace += "store write $BACKEND_KEY ${session.credential}"
            stored = session
        }

        override suspend fun clear(backendKey: String) {
            require(backendKey == BACKEND_KEY) { "the manager cleared another backend: $backendKey" }
            trace += "store clear $BACKEND_KEY"
            stored = null
        }
    }

    private companion object {

        /** The one backend the manager here owns. */
        const val BACKEND_KEY = "https://pilot.example.org/pm"

        /** The stored session's credential, and the instant the clock is pinned to. */
        const val CREDENTIAL = "acct-1"
        const val NOW = "2026-01-01T00:00:00Z"

        /** An instant still ahead of [NOW]: the stored session is live. */
        const val LATER = "2026-01-31T00:00:00Z"

        const val ACCOUNT_PRINCIPAL = "22222222-2222-2222-2222-222222222222"
        const val VARIANT_ID = "33333333-3333-3333-3333-333333333333"
        const val VARIANT_ID_TWO = "55555555-5555-5555-5555-555555555555"
        const val SENSE_ID = "44444444-4444-4444-4444-444444444444"
    }
}
