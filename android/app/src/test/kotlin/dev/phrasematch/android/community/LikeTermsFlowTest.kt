package dev.phrasematch.android.community

import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.CurrentSession
import dev.phrasematch.android.account.IdentityClient
import dev.phrasematch.android.account.IssuedNonce
import dev.phrasematch.android.account.IssuedSession
import dev.phrasematch.android.account.SessionCredentialStore
import dev.phrasematch.android.account.StoredSession
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.newHttpClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// #381's like terms flow against MockWebServer: the refused like PUT, the
// shared-dialog verdicts, the acceptance, and the replay are proved with the
// complete recorded request trace — every case observes the exact HTTP the
// server saw, and "nothing more was sent" is a bounded quiet window after
// the last expected request, never an unwaited absence.
//
// The flow runs on a single-threaded scope over the production
// OkHttpCommunityClient — the credential-bound overloads — so the ordering
// is a step the test performs: a latch parks a response until the test
// releases it, and the live-credential check is a test-owned value the
// account-change case moves underneath the operation.
//
// Acceptance criteria proved here:
// - AC3: dismissedTermsSendsNoAcceptanceOrReplay — only the original
//   refused PUT after a dismissal;
// - AC4: acceptanceFailureKeepsThePendingLike — a failed terms POST leaves
//   the dialog available with a failure and sends no repeat PUT before an
//   explicit confirmation;
// - AC5: repeatedConfirmSendsOneAcceptanceAndOneReplay — exactly one
//   acceptance and one replay after a parked acceptance and repeated
//   confirms;
// - AC6: otherForbiddenResponseDoesNotPrompt — forbidden_origin and an
//   empty 403 are ordinary failures;
// - AC7: accountChangeDuringAcceptancePreventsReplay — an account change
//   during the acceptance retires the operation;
// - AC8: clearedDestinationDropsLateRefusal — a cleared flow drops a late
//   refusal;
// - AC9: refusedReplayDoesNotPromptAgain — a replay's terms_required is an
//   ordinary failure, never a second prompt.

class LikeTermsFlowTest {

    private lateinit var server: MockWebServer
    private lateinit var dispatcher: LikeTestDispatcher
    private lateinit var executor: ExecutorService
    private lateinit var scope: CoroutineScope
    private lateinit var flow: LikeTermsFlow

    /** The credential the live-account check answers with; the account-change
     *  case moves it to another value while the operation is in flight. */
    @Volatile
    private var liveCredential: String? = CREDENTIAL

    /** Every delivered like, as the variant id and the server's state. */
    private val results = CopyOnWriteArrayList<Pair<String, LikeState>>()

    @Before
    fun setUp() {
        server = MockWebServer()
        dispatcher = LikeTestDispatcher()
        server.dispatcher = dispatcher
        server.start()
        // The credential-bound overloads never resolve a session, so the
        // session owner's collaborators say so if any of them is walked.
        val manager = AccountSessionManager(BACKEND_KEY, WalkingIdentityClient, WalkingSessionStore)
        executor = Executors.newSingleThreadExecutor()
        scope = CoroutineScope(executor.asCoroutineDispatcher() + Job())
        flow = newFlow(manager) { credential -> credential == liveCredential }
    }

    @After
    fun tearDown() {
        scope.coroutineContext[Job]!!.cancel()
        executor.shutdownNow()
        server.shutdown()
    }

    // ---- AC3: dismissal discards the pending operation ------------------------

    @Test
    fun dismissedTermsSendsNoAcceptanceOrReplay() {
        dispatcher.likeReplies.addLast(termsRequired403())
        flow.start(VARIANT_ID, CREDENTIAL)

        val waiting = awaitState { it is LikeTermsState.AwaitingTerms } as LikeTermsState.AwaitingTerms
        assertEquals(VARIANT_ID, waiting.variantId)
        assertNull(waiting.failure)

        // The dismissal discards the operation: no acceptance, no replay.
        flow.dismissTerms()
        assertEquals(LikeTermsState.Idle, flow.state.value)

        // The trace contains only the initial refused PUT ...
        val put = takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/pm/api/v1/variants/$VARIANT_ID/like", put.requestUrl!!.encodedPath)
        assertEquals("Bearer $CREDENTIAL", put.getHeader("Authorization"))

        // ... and a bounded quiet window after it proves nothing more left.
        assertNull("nothing follows the dismissal", server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)
        assertTrue(results.isEmpty())
    }

    // ---- AC4: a failed acceptance keeps the pending like ----------------------

    @Test
    fun acceptanceFailureKeepsThePendingLike() {
        dispatcher.likeReplies.addLast(termsRequired403())
        // The acceptance route answers a 503 with no decodable envelope — a
        // non-invalidation failure.
        dispatcher.acceptanceReplies.addLast(MockResponse().setResponseCode(503))

        flow.start(VARIANT_ID, CREDENTIAL)
        awaitState { it is LikeTermsState.AwaitingTerms }

        flow.acceptTerms()

        // The failed acceptance leaves the dialog available, with the
        // failure the app's own mapping gives for a 5xx with no envelope.
        val withFailure = awaitState { it is LikeTermsState.AwaitingTerms && it.failure != null } as LikeTermsState.AwaitingTerms
        assertEquals(VARIANT_ID, withFailure.variantId)
        assertEquals(MobileFailure.Unreachable, withFailure.failure)

        // No repeat PUT before an explicit confirmation: the refused PUT and
        // the failed acceptance are the only requests.
        val put = takeRequest()
        assertEquals("PUT", put.method)
        val post = takeRequest()
        assertEquals("POST", post.method)
        assertTrue(post.requestUrl!!.encodedPath.endsWith("/api/v1/terms/acceptance"))
        assertEquals(2, server.requestCount)
        assertNull("no repeat PUT before the confirmation", server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))

        // An explicit new confirmation is the retry, and it lands: the
        // acceptance, then the replay, then the delivered like.
        dispatcher.acceptanceReplies.addLast(MockResponse().setResponseCode(204))
        dispatcher.likeReplies.addLast(likeOk())
        flow.acceptTerms()

        val delivered = awaitResult()
        assertEquals(VARIANT_ID to LikeState(liked = true, count = 3), delivered)
        assertEquals(
            "the retry sends the acceptance and the replay — one each",
            4,
            server.requestCount,
        )
        assertEquals(LikeTermsState.Idle, flow.state.value)
    }

    // ---- AC5: a parked acceptance answers one confirm ---------------------------

    @Test
    fun repeatedConfirmSendsOneAcceptanceAndOneReplay() {
        dispatcher.likeReplies.addLast(termsRequired403())
        dispatcher.acceptanceGate = CountDownLatch(1)
        dispatcher.acceptanceReplies.addLast(MockResponse().setResponseCode(204))
        dispatcher.likeReplies.addLast(likeOk())

        flow.start(VARIANT_ID, CREDENTIAL)
        awaitState { it is LikeTermsState.AwaitingTerms }

        // The first confirmation sends the acceptance, which the latch parks.
        flow.acceptTerms()
        assertEquals(LikeTermsState.Accepting, flow.state.value)
        assertEquals("PUT", takeRequest().method)
        assertEquals("POST", takeRequest().method)

        // Repeated confirms while the acceptance is in flight send nothing:
        // the operation is already pending and in flight.
        flow.acceptTerms()
        flow.acceptTerms()
        assertEquals(LikeTermsState.Accepting, flow.state.value)

        // After the release: exactly one acceptance and one replay, and the
        // delivered like is the server's.
        dispatcher.acceptanceGate!!.countDown()
        val delivered = awaitResult()
        assertEquals(VARIANT_ID to LikeState(liked = true, count = 3), delivered)
        val replay = takeRequest()
        assertEquals("PUT", replay.method)
        assertEquals("/pm/api/v1/variants/$VARIANT_ID/like", replay.requestUrl!!.encodedPath)
        assertEquals("Bearer $CREDENTIAL", replay.getHeader("Authorization"))
        assertNull("one acceptance and one replay — nothing more", server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))
        assertEquals(3, server.requestCount)
        assertEquals(LikeTermsState.Idle, flow.state.value)
    }

    // ---- AC6: other 403s are ordinary failures ---------------------------------

    @Test
    fun otherForbiddenResponseDoesNotPrompt() {
        // A 403 whose decoded envelope says `forbidden_origin`: an ordinary
        // failure, and no dialog.
        dispatcher.likeReplies.addLast(
            jsonResponse(403, """{"code":"forbidden_origin","message":"origin forbidden","retryable":false}""")
        )
        flow.start(VARIANT_ID, CREDENTIAL)

        val first = awaitState { it is LikeTermsState.Failed } as LikeTermsState.Failed
        assertEquals(MobileFailure.Http("forbidden_origin", retryable = false), first.failure)
        assertEquals("PUT", takeRequest().method)

        // An empty 403 — no decodable envelope at all — is ordinary too: the
        // like flow prompts only on the decoded `terms_required`.
        dispatcher.likeReplies.addLast(MockResponse().setResponseCode(403))
        flow.start(VARIANT_ID, CREDENTIAL)

        val second = awaitState { it is LikeTermsState.Failed } as LikeTermsState.Failed
        assertEquals(MobileFailure.InvalidResponse, second.failure)
        assertEquals("PUT", takeRequest().method)

        assertTrue(results.isEmpty())
        assertEquals(2, server.requestCount)
        assertNull(server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))
    }

    // ---- AC7: an account change during the acceptance retires the operation ----

    @Test
    fun accountChangeDuringAcceptancePreventsReplay() {
        dispatcher.likeReplies.addLast(termsRequired403())
        dispatcher.acceptanceGate = CountDownLatch(1)
        dispatcher.acceptanceReplies.addLast(MockResponse().setResponseCode(204))

        flow.start(VARIANT_ID, CREDENTIAL)
        awaitState { it is LikeTermsState.AwaitingTerms }

        flow.acceptTerms()
        assertEquals(LikeTermsState.Accepting, flow.state.value)
        assertEquals("PUT", takeRequest().method)
        assertEquals("POST", takeRequest().method)

        // The live account changes to B while the acceptance is parked.
        liveCredential = SECOND_CREDENTIAL

        // A's acceptance finishes: the flow rechecks ownership before the
        // replay and retires the operation — no replay, no like update.
        dispatcher.acceptanceGate!!.countDown()
        assertEquals(LikeTermsState.Idle, awaitState { it == LikeTermsState.Idle })
        assertTrue("no like update for the retired account", results.isEmpty())
        assertEquals(2, server.requestCount)
        assertNull("no replay after the account change", server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))
    }

    // ---- AC8: a cleared flow drops a late refusal --------------------------------

    @Test
    fun clearedDestinationDropsLateRefusal() {
        dispatcher.likeGate = CountDownLatch(1)
        dispatcher.likeReplies.addLast(termsRequired403())

        flow.start(VARIANT_ID, CREDENTIAL)
        assertEquals("PUT", takeRequest().method)

        // The destination is replaced while the initial PUT is in flight:
        // the host clears the flow, invalidating the operation.
        flow.clear()
        assertEquals(LikeTermsState.Idle, flow.state.value)

        // The late terms_required refusal arrives for the retired operation:
        // a bounded quiet window proves no dialog and no result follow.
        dispatcher.likeGate!!.countDown()
        Thread.sleep(QUIET_WINDOW_MS)
        assertEquals(LikeTermsState.Idle, flow.state.value)
        assertTrue(results.isEmpty())
        assertNull("no follow-up for the retired destination", server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))
    }

    // ---- AC9: a refused replay never prompts again --------------------------------

    @Test
    fun refusedReplayDoesNotPromptAgain() {
        dispatcher.likeReplies.addLast(termsRequired403())
        dispatcher.acceptanceReplies.addLast(MockResponse().setResponseCode(204))
        // The replay is refused with `terms_required` a second time.
        dispatcher.likeReplies.addLast(termsRequired403())

        flow.start(VARIANT_ID, CREDENTIAL)
        awaitState { it is LikeTermsState.AwaitingTerms }

        flow.acceptTerms()

        // The second refusal surfaces as an ordinary failure — the writer
        // has already accepted once, and the dialog never prompts twice.
        val failed = awaitState { it is LikeTermsState.Failed } as LikeTermsState.Failed
        assertEquals(MobileFailure.Http("terms_required", retryable = false), failed.failure)
        assertTrue(results.isEmpty())

        // The trace: the refused PUT, the acceptance, and the one replay.
        assertEquals("PUT", takeRequest().method)
        assertEquals("POST", takeRequest().method)
        val replay = takeRequest()
        assertEquals("PUT", replay.method)
        assertEquals("/pm/api/v1/variants/$VARIANT_ID/like", replay.requestUrl!!.encodedPath)
        assertEquals(3, server.requestCount)
        assertNull(server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))
    }

    // ---- a 401 acceptance retires the operation --------------------------------

    @Test
    fun rejectedAcceptanceCredentialRetiresTheOperation() {
        // The real session manager over a live account session: the client's
        // 401 rule clears it, which turns the live-credential check false.
        val manager = AccountSessionManager(BACKEND_KEY, WalkingIdentityClient, SeededSessionStore())
        flow = newFlow(manager) { credential -> manager.accountCredential() == credential }
        dispatcher.likeReplies.addLast(termsRequired403())
        dispatcher.acceptanceReplies.addLast(MockResponse().setResponseCode(401))

        flow.start(VARIANT_ID, CREDENTIAL)
        awaitState { it is LikeTermsState.AwaitingTerms }
        flow.acceptTerms()

        awaitState { it == LikeTermsState.Idle }
        assertEquals("PUT", takeRequest().method)
        assertEquals("POST", takeRequest().method)
        assertNull("no replay on a rejected credential", server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))
        assertTrue(results.isEmpty())
    }

    // ---- a dismissal during the ownership check sends nothing ------------------

    @Test
    fun dismissalDuringOwnershipCheckSendsNoAcceptance() {
        val checkEntered = CountDownLatch(1)
        val checkGate = CompletableDeferred<Unit>()
        var parkCheck = false
        val manager = AccountSessionManager(BACKEND_KEY, WalkingIdentityClient, WalkingSessionStore)
        flow = newFlow(manager) {
            if (parkCheck) {
                checkEntered.countDown()
                checkGate.await()
            }
            true
        }
        dispatcher.likeReplies.addLast(termsRequired403())

        flow.start(VARIANT_ID, CREDENTIAL)
        awaitState { it is LikeTermsState.AwaitingTerms }
        parkCheck = true
        flow.acceptTerms()
        assertTrue(checkEntered.await(10, TimeUnit.SECONDS))

        flow.dismissTerms()
        checkGate.complete(Unit)

        assertEquals("PUT", takeRequest().method)
        assertNull("no acceptance after the dismissal", server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))
        assertEquals(LikeTermsState.Idle, flow.state.value)
    }

    // ---- harness -----------------------------------------------------------------

    /** A flow over the production client, for [manager]'s session. */
    private fun newFlow(
        manager: AccountSessionManager,
        isCurrentCredential: suspend (String) -> Boolean,
    ): LikeTermsFlow {
        val configuration = ClientConfiguration(BackendEndpoint.parse(server.url("/pm").toString()))
        return LikeTermsFlow(
            scope = scope,
            client = OkHttpCommunityClient(configuration, manager, newHttpClient(configuration)),
            isCurrentCredential = isCurrentCredential,
            onResult = { variantId, likeState -> results += variantId to likeState },
        )
    }

    /** Waits until the flow's state satisfies [predicate], in real time. */
    private fun awaitState(predicate: (LikeTermsState) -> Boolean): LikeTermsState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val current = flow.state.value
            if (predicate(current)) return current
            Thread.sleep(10)
        }
        throw AssertionError("the flow never reached the awaited state; last was ${flow.state.value}")
    }

    /** Waits until a like has been delivered, and returns it. */
    private fun awaitResult(): Pair<String, LikeState> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            results.firstOrNull()?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("no like was delivered within 10s")
    }

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(10, TimeUnit.SECONDS)
            ?: throw AssertionError("no request reached the server within 10s")

    private fun jsonResponse(code: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    /** The 403 the backend answers a like with while the terms are
     *  unaccepted, envelope and all. */
    private fun termsRequired403(): MockResponse = jsonResponse(
        403,
        """{"code":"terms_required","message":"contributing to the community requires accepting the terms first","retryable":false}""",
    )

    /** The like route's stored answer: the fixture's `{liked: true, count: 3}`. */
    private fun likeOk(): MockResponse = jsonResponse(200, """{"liked":true,"count":3}""")

    /** Routes the two routes the flow walks, answering each from its own
     *  queue and parking a response on its latch until the test releases
     *  it. Every request is recorded by MockWebServer itself, so the traces
     *  the tests assert are the server's, not a fake's. */
    private class LikeTestDispatcher : Dispatcher() {
        val likeReplies = ArrayDeque<MockResponse>()
        val acceptanceReplies = ArrayDeque<MockResponse>()
        var likeGate: CountDownLatch? = null
        var acceptanceGate: CountDownLatch? = null

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = requireNotNull(request.path) { "the recorded request carries no path" }
            return when {
                path.endsWith("/like") -> {
                    likeGate?.let { it.await(); likeGate = null }
                    likeReplies.removeFirstOrNull()
                        ?: throw AssertionError("no queued answer for the like PUT")
                }
                path.endsWith("/terms/acceptance") -> {
                    acceptanceGate?.let { it.await(); acceptanceGate = null }
                    acceptanceReplies.removeFirstOrNull()
                        ?: throw AssertionError("no queued answer for the acceptance")
                }
                else -> throw AssertionError("unexpected request ${request.method} $path")
            }
        }
    }

    /** The session owner's identity client: the flow's credential-bound
     *  calls never resolve a session, so every route says so. */
    private object WalkingIdentityClient : IdentityClient {
        override suspend fun createAnonymous(): IssuedSession =
            throw UnsupportedOperationException("the like flow holds its credential")

        override suspend fun current(credential: String): CurrentSession =
            throw UnsupportedOperationException("the like flow walks no identity route")

        override suspend fun googleNonce(credential: String): IssuedNonce =
            throw UnsupportedOperationException("the like flow walks no identity route")

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession =
            throw UnsupportedOperationException("the like flow walks no identity route")

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession =
            throw UnsupportedOperationException("the like flow walks no identity route")

        override suspend fun deleteAccount(credential: String) {
            throw UnsupportedOperationException("the like flow deletes no account")
        }
    }

    /** One live account session, for the trace whose 401 clears it. */
    private class SeededSessionStore : SessionCredentialStore {
        private var stored: StoredSession? = StoredSession(
            "22222222-2222-2222-2222-222222222222",
            CREDENTIAL,
            "2030-01-31T00:00:00Z",
            isAccount = true,
        )

        override suspend fun read(backendKey: String): StoredSession? = stored

        override suspend fun write(backendKey: String, session: StoredSession) {
            stored = session
        }

        override suspend fun clear(backendKey: String) {
            stored = null
        }
    }

    /** The session owner's store: walked by neither the credential-bound
     *  calls nor any trace that answers no 401. */
    private object WalkingSessionStore : SessionCredentialStore {
        override suspend fun read(backendKey: String): StoredSession? =
            throw UnsupportedOperationException("the like flow holds its credential")

        override suspend fun write(backendKey: String, session: StoredSession) {
            throw UnsupportedOperationException("the like flow writes no session")
        }

        override suspend fun clear(backendKey: String) {
            throw UnsupportedOperationException("no 401 clears anything in these traces")
        }
    }

    private companion object {
        const val BACKEND_KEY = "https://pilot.example.org/pm"
        const val CREDENTIAL = "acct-1"
        const val SECOND_CREDENTIAL = "acct-2"
        const val VARIANT_ID = "33333333-3333-3333-3333-333333333333"

        /** The bounded quiet window a "nothing more was sent" assertion
         *  watches after the last expected request. */
        const val QUIET_WINDOW_SECONDS = 1L
        const val QUIET_WINDOW_MS = 500L
    }
}