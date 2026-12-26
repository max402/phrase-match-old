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
import org.junit.Before
import org.junit.Test

// The proposal client against MockWebServer (GH-264, part of #4): every
// acceptance criterion is proved with exact recorded requests. AC1 —
// submit sends one POST to <prefix>/api/v1/proposals with the Bearer
// credential and the merged request's fields, and the stored pending row it
// answers with is decoded; the identical repeat's 200 is the same success; a
// missing note travels as no note property at all; and mine reads the
// caller's own list with one authenticated GET. The 401 invalidates the
// credential the request used — the store's read-then-clear trace and the
// Anonymous state — with no second request; `stale_base` is outside the
// envelopeError set, so that refusal is classified by its HTTP status. Plus
// the wrong-status and unknown-field strictness.
//
// The session is a real AccountSessionManager over a fake store holding one
// live account session, and every collaborator call — store reads and clears,
// identity-client calls — is recorded into one shared trace, so "the
// credential came from the stored session" and "only the 401 clears" are
// proved by the exact trace sequences, as in the community client's tests.

class ProposalClientTest {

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

    private fun client(): OkHttpProposalClient {
        val configuration = ClientConfiguration(endpoint)
        return OkHttpProposalClient(configuration, manager, newHttpClient(configuration))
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

    private fun proposalJson(note: String?): String =
        """{"id":$PROPOSAL_ID,"senseId":"$SENSE_ID","baseRevision":$BASE_REVISION,"label":"$LABEL","note":${if (note == null) "null" else "\"$note\""},"status":"pending","createdAt":"$CREATED_AT"}"""

    // ---- AC1: one authenticated POST with the merged request fields ----------

    @Test
    fun submitPostsOneProposalToApiV1() = runBlocking {
        // A new proposal answers 201 with the stored pending row.
        server.enqueue(jsonResponse(201, proposalJson("please review")))

        val proposal = client().submit(SENSE_ID, BASE_REVISION, ProposalChange(LABEL, "please review"))

        // The returned value is the server's stored row, decoded — pending,
        // with the exact instant string it sent.
        assertEquals(
            Proposal(PROPOSAL_ID, SENSE_ID, BASE_REVISION, LABEL, "please review", "pending", CREATED_AT),
            proposal,
        )

        val request = takeRequest()
        // One POST to the #161 route under the endpoint's prefix, the Bearer
        // credential, and the body is exactly the merged request's fields.
        assertEquals("POST", request.method)
        assertEquals("/pm/api/v1/proposals", request.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", request.getHeader("Authorization"))
        assertEquals(
            """{"senseId":"$SENSE_ID","baseRevision":$BASE_REVISION,"label":"$LABEL","note":"please review"}""",
            request.body.readUtf8(),
        )
        assertEquals("application/json", request.getHeader("Content-Type"))

        // One request: no retries and no follow-up calls, and the credential
        // came from the stored session with a single store read.
        assertEquals(1, server.requestCount)
        assertEquals(listOf("store read $BACKEND_KEY"), trace)
    }

    @Test
    fun submitWithoutANoteSendsNoNoteProperty() = runBlocking {
        // The optional note field: no note means no note property at all —
        // the same reading the backend's own optional field takes — and the
        // stored row without a note decodes with a null note.
        server.enqueue(jsonResponse(201, proposalJson(null)))

        val proposal = client().submit(SENSE_ID, BASE_REVISION, ProposalChange(LABEL, null))

        assertEquals(
            Proposal(PROPOSAL_ID, SENSE_ID, BASE_REVISION, LABEL, null, "pending", CREATED_AT),
            proposal,
        )

        val request = takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/pm/api/v1/proposals", request.url.encodedPath)
        assertEquals(
            """{"senseId":"$SENSE_ID","baseRevision":$BASE_REVISION,"label":"$LABEL"}""",
            request.body.readUtf8(),
        )
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aRepeatSubmitAnsweredWith200IsTheSameSuccess() = runBlocking {
        // The identical pending submission answers 200 with the stored row it
        // repeats: a success, not a refusal — the stored pending row decodes.
        server.enqueue(jsonResponse(200, proposalJson(null)))

        val proposal = client().submit(SENSE_ID, BASE_REVISION, ProposalChange(LABEL, null))

        assertEquals(
            Proposal(PROPOSAL_ID, SENSE_ID, BASE_REVISION, LABEL, null, "pending", CREATED_AT),
            proposal,
        )
        val request = takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/pm/api/v1/proposals", request.url.encodedPath)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun mineListSendsOneAuthenticatedGet() = runBlocking {
        // The caller's own proposals, newest first, as the server serves
        // them.
        server.enqueue(
            jsonResponse(
                200,
                """{"items":[${proposalJson("please review")},{"id":6,"senseId":"$SENSE_ID","baseRevision":1,"label":"older label","note":null,"status":"rejected","createdAt":"2026-12-24T08:00:00Z"}]}""",
            )
        )

        val proposals = client().mine()

        assertEquals(
            listOf(
                Proposal(PROPOSAL_ID, SENSE_ID, BASE_REVISION, LABEL, "please review", "pending", CREATED_AT),
                Proposal(6L, SENSE_ID, 1L, "older label", null, "rejected", "2026-12-24T08:00:00Z"),
            ),
            proposals,
        )

        val request = takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/pm/api/v1/proposals", request.url.encodedPath)
        assertEquals("Bearer $CREDENTIAL", request.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
        assertEquals(listOf("store read $BACKEND_KEY"), trace)
    }

    // ---- the 401 rule: invalidate the used credential, no retry ---------------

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
            runBlocking { client().submit(SENSE_ID, BASE_REVISION, ProposalChange(LABEL, null)) }
        }

        assertEquals(401, failure.status)
        // `unauthorized` is outside the envelopeError set: the status is the verdict.
        assertNull(failure.error)

        val request = takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/pm/api/v1/proposals", request.url.encodedPath)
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

    // ---- the stale-base refusal: classified by its status, not its code --------

    @Test
    fun staleBaseIsAHttp409AndKeepsTheSession() = runBlocking {
        // `stale_base` is not in the envelopeError set either, so the 409 is
        // classified by its status — and only a 401 clears the credential.
        server.enqueue(
            jsonResponse(
                409,
                """{"code":"stale_base","message":"the proposal's base revision is not the sense's current revision; the sense is at revision 3","retryable":false}""",
            )
        )

        val failure = assertThrows(ClientFailure.Http::class.java) {
            runBlocking { client().submit(SENSE_ID, BASE_REVISION, ProposalChange(LABEL, null)) }
        }

        assertEquals(409, failure.status)
        assertNull(failure.error)
        assertEquals(1, server.requestCount)
        assertEquals("a 409 leaves the stored session alone", listOf("store read $BACKEND_KEY"), trace)
        assertEquals(
            StoredSession(ACCOUNT_PRINCIPAL, CREDENTIAL, LATER, isAccount = true),
            store.snapshot(),
        )
    }

    // ---- a success with the wrong status is an invalid response ----------------

    @Test
    fun successWithTheWrongStatusIsInvalidResponse() = runBlocking {
        // A 204 where a new proposal answers 201 …
        server.enqueue(jsonResponse(204, ""))
        // … and a 201 where the list route answers 200 with items.
        server.enqueue(jsonResponse(201, """{"items":[]}"""))

        val client = client()
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client.submit(SENSE_ID, BASE_REVISION, ProposalChange(LABEL, null)) }
        }
        // A 201 where the list route answers 200 with items is not either.
        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client.mine() }
        }
        assertEquals(2, server.requestCount)
        // Neither is a 401, so nothing is invalidated.
        assertEquals(2, trace.count { it == "store read $BACKEND_KEY" })
    }

    // ---- unknown fields are refused, not skipped --------------------------------

    @Test
    fun unknownFieldsInASuccessAreRefused() = runBlocking {
        server.enqueue(
            jsonResponse(
                201,
                """{"id":9,"senseId":"$SENSE_ID","baseRevision":2,"label":"$LABEL","note":null,"status":"pending","createdAt":"$CREATED_AT","extra":true}""",
            )
        )

        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client().submit(SENSE_ID, BASE_REVISION, ProposalChange(LABEL, null)) }
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun anUndecodableListBodyIsAnInvalidResponse() = runBlocking {
        server.enqueue(jsonResponse(200, "not-json"))

        assertThrows(ClientFailure.InvalidResponse::class.java) {
            runBlocking { client().mine() }
        }
        assertEquals(1, server.requestCount)
    }

    // ---- fakes --------------------------------------------------------------------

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
            throw UnsupportedOperationException("the proposal client resolves no credential itself")
        }

        override suspend fun googleNonce(credential: String): IssuedNonce {
            trace += "client googleNonce $credential"
            throw UnsupportedOperationException("the proposal client signs no one in")
        }

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client exchangeGoogle $credential"
            throw UnsupportedOperationException("the proposal client signs no one in")
        }

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client restoreGoogle $credential"
            throw UnsupportedOperationException("the proposal client restores no session")
        }

        override suspend fun deleteAccount(credential: String) {
            trace += "client deleteAccount $credential"
            throw UnsupportedOperationException("the proposal client deletes no account")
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
        const val SENSE_ID = "44444444-4444-4444-4444-444444444444"

        const val PROPOSAL_ID = 9L
        const val BASE_REVISION = 2L
        const val LABEL = "tighten the screws"
        const val CREATED_AT = "2026-12-25T10:00:00.123456Z"
    }
}