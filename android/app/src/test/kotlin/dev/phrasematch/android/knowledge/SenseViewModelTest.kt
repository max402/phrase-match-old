package dev.phrasematch.android.knowledge

import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.AccountState
import dev.phrasematch.android.account.CurrentSession
import dev.phrasematch.android.account.IdentityClient
import dev.phrasematch.android.account.IssuedNonce
import dev.phrasematch.android.account.IssuedSession
import dev.phrasematch.android.account.SessionCredentialStore
import dev.phrasematch.android.account.StoredSession
import dev.phrasematch.android.community.Comment
import dev.phrasematch.android.community.CommentThread
import dev.phrasematch.android.community.CommunityClient
import dev.phrasematch.android.community.LikeState
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// #260's sense view model: the one stored read opening a sense earns, and the
// explicit Retry that is the only thing that repeats it.
//
// The client is a fake the test feeds, so every ordering is a step the test
// performs rather than a window it hopes to hit: an answer that arrives while
// the destination is re-running its open effect, a failure the writer then
// presses Retry over, a read the view model is closed while it is still open.
// The exact sense id and target language travel through every assertion, because
// "loaded the same sense again" means that pair and nothing else.
//
// The projection bodies are the #151 fixture's, with its pinned ids — the two
// approved German candidates of one source sense and the directed edges that
// project them — so a counterpart here carries the shape the store serves.
//
// Acceptance criteria proved here:
// - AC2: opening a sense calls SenseClient.sense exactly once, with the sense id
//   the route named and the language of the input that led here;
// - AC4: a failed load leaves a retryable verdict for the screen's Retry, and
//   Retry reads the same sense again.
// The rest of the cases prove the two rules the screen renders from: an empty
// projection is an answer rather than a failure (AC3's `sense.empty`), a failure
// that said a retry would not help offers nothing, and a read whose caller went
// away is neither an answer nor a failure.
//
// #262 adds the like toggle's own cases, over a fake CommunityClient the test
// feeds the same way: AC1's signed-in tap sends one setLike for the opposite of
// the shown state and shows the server's answer; AC2's anonymous tap sends
// nothing at all and puts the account-required state up; AC3's failed request
// leaves the previous like state standing and reports the failure.
//
// The review round adds what the toggle's entry point owes a real app: the
// account check reads the session owner's *stored* session, so a fresh owner
// over a saved live account recognizes it on the first tap without a Settings
// visit; the write slot is reserved before that check runs, so repeated taps
// produce at most one write; the server's terms gate refuses a fresh account's
// first like until the separately delivered terms flow has accepted, and the
// next tap is the successful first write; and like state belongs to one
// account — a changed account's first tap is a like, and a late answer from
// the previous account is discarded.

class SenseViewModelTest {

    // ---- AC2: one opening, one request ----------------------------------------

    @Test
    fun openingLoadsOnce() = senseTest { harness ->
        harness.client.enqueue(Answer.Pending)
        harness.viewModel.open()
        // A destination re-created while the read is still running re-runs its
        // open effect, and a second request for the same sense is not what that
        // re-run earns.
        harness.viewModel.open()

        advanceUntilIdle()

        assertEquals(1, harness.client.calls.size)
        assertEquals(REQUESTED_SENSE, harness.client.calls[0].first)
        assertEquals(INPUT_LANGUAGE, harness.client.calls[0].second)
        assertTrue(harness.state.loading)
        assertEquals(INPUT_LANGUAGE, harness.state.targetLanguage)

        harness.client.answer(projection())
        advanceUntilIdle()

        assertEquals(listOf(REQUESTED_SENSE to INPUT_LANGUAGE), harness.client.calls)
        assertEquals(listOf("sense read -> ok counterparts=2"), harness.log)
        assertFalse(harness.state.loading)
        assertEquals(projection(), harness.state.projection)
        assertNull(harness.state.failure)

        // And once the sense has answered, opening it again sends nothing either:
        // what is on screen is the answer this opening was for.
        harness.viewModel.open()
        advanceUntilIdle()

        assertEquals(listOf(REQUESTED_SENSE to INPUT_LANGUAGE), harness.client.calls)
    }

    @Test
    fun openingAfterAFailedReadSendsNothing() = senseTest { harness ->
        harness.client.enqueue(Answer.Err(ClientFailure.Timeout))
        harness.viewModel.open()

        advanceUntilIdle()

        assertEquals(MobileFailure.Timeout, harness.state.failure)

        // The verdict stands until the writer acts on it: opening the same sense
        // again is Retry's job, not the destination's.
        harness.viewModel.open()
        advanceUntilIdle()

        assertEquals(listOf(REQUESTED_SENSE to INPUT_LANGUAGE), harness.client.calls)
        assertEquals(MobileFailure.Timeout, harness.state.failure)
    }

    // ---- AC4: Retry reads this same sense again --------------------------------

    @Test
    fun retryReloadsTheSameSense() = senseTest { harness ->
        harness.client.enqueue(Answer.Err(ClientFailure.Unreachable))
        harness.viewModel.open()
        advanceUntilIdle()

        // The verdict is the one the lookup surface already gives for the same
        // way an exchange ended, and it is retryable — which is why the screen
        // puts a Retry beside it (SenseScreenTest proves the control itself).
        assertEquals(MobileFailure.Unreachable, harness.state.failure)
        assertTrue(requireNotNull(harness.state.failure).retryable)
        assertFalse(harness.state.loading)
        assertNull(harness.state.projection)

        harness.client.enqueue(Answer.Of(projection()))
        harness.viewModel.retry()
        advanceUntilIdle()

        // The retry asks for exactly what the opening asked for: this sense, in
        // the language the writer came from.
        assertEquals(
            listOf(REQUESTED_SENSE to INPUT_LANGUAGE, REQUESTED_SENSE to INPUT_LANGUAGE),
            harness.client.calls,
        )
        assertEquals(
            listOf("sense read -> failed retryable=true", "sense read -> ok counterparts=2"),
            harness.log,
        )
        assertEquals(projection(), harness.state.projection)
        assertNull(harness.state.failure)
        assertFalse(harness.state.loading)
    }

    @Test
    fun aFailureThatSaidRetryWouldNotHelpSendsNothing() = senseTest { harness ->
        harness.client.enqueue(Answer.Err(ClientFailure.InvalidResponse))
        harness.viewModel.open()
        advanceUntilIdle()

        val failure = requireNotNull(harness.state.failure)
        assertFalse(failure.retryable)

        harness.viewModel.retry()
        advanceUntilIdle()

        assertEquals(listOf(REQUESTED_SENSE to INPUT_LANGUAGE), harness.client.calls)
        assertEquals(MobileFailure.InvalidResponse, harness.state.failure)
    }

    // ---- AC3's half that is the view model's: an empty projection is an answer -

    @Test
    fun anEmptyProjectionIsAnAnswerNotAFailure() = senseTest { harness ->
        harness.client.enqueue(Answer.Of(emptyProjection()))
        harness.viewModel.open()
        advanceUntilIdle()

        assertEquals(emptyProjection(), harness.state.projection)
        assertTrue(requireNotNull(harness.state.projection).counterparts.isEmpty())
        assertNull(harness.state.failure)
        assertFalse(harness.state.loading)
        assertEquals(listOf("sense read -> ok counterparts=0"), harness.log)
    }

    // ---- #262 AC1: a signed-in tap sends the like once and shows it liked ----

    @Test
    fun likeSendsOnceAndShowsLiked() = senseTest { harness ->
        harness.client.enqueue(Answer.Of(projection()))
        harness.viewModel.open()
        advanceUntilIdle()

        // The tap on an unliked counterpart asks for exactly one like of the
        // directed variant, and a second tap while that request is still in
        // flight sends nothing: one like is one request.
        harness.community.enqueue(LikeAnswer.Pending)
        harness.viewModel.toggleLike(LIKED_VARIANT)
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertEquals(listOf(LIKED_VARIANT to true), harness.community.likeCalls)
        assertEquals(LIKED_VARIANT, harness.state.likePendingId)
        assertTrue(harness.state.likeStates.isEmpty())

        // The server's own answer is the only thing that changes what the
        // toggle shows: liked, with the count the server reported.
        harness.community.answerLike(LikeState(liked = true, count = 3))
        advanceUntilIdle()

        assertEquals(
            LikeState(liked = true, count = 3),
            harness.state.likeStates[LIKED_VARIANT],
        )
        assertNull(harness.state.likePendingId)
        assertNull(harness.state.likeFailure)

        // The toggle is a toggle: the next tap asks for the opposite
        // direction and shows the state the server answers with.
        harness.community.enqueue(LikeAnswer.Of(LikeState(liked = false, count = 2)))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertEquals(
            listOf(LIKED_VARIANT to true, LIKED_VARIANT to false),
            harness.community.likeCalls,
        )
        assertEquals(
            LikeState(liked = false, count = 2),
            harness.state.likeStates[LIKED_VARIANT],
        )
        assertEquals(
            listOf("sense read -> ok counterparts=2", "like -> ok liked=true", "like -> ok liked=false"),
            harness.log,
        )
    }

    // ---- #262 AC2: an anonymous tap asks to sign in and sends nothing --------

    @Test
    fun anonymousLikeAsksToSignIn() = senseTest { harness ->
        harness.client.enqueue(Answer.Of(projection()))
        harness.viewModel.open()
        advanceUntilIdle()

        harness.accountKey = null
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        // No client call at all — neither the community route nor anything
        // else — and the screen's account-required state is the answer.
        assertEquals(0, harness.community.likeCalls.size)
        assertTrue(harness.state.accountRequired)
        assertTrue(harness.state.likeStates.isEmpty())
        assertNull(harness.state.likePendingId)

        // Once the writer is signed in, the same tap earns the request and
        // clears the prompt.
        harness.accountKey = ACCOUNT_KEY
        harness.community.enqueue(LikeAnswer.Of(LikeState(liked = true, count = 1)))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertEquals(listOf(LIKED_VARIANT to true), harness.community.likeCalls)
        assertFalse(harness.state.accountRequired)
        assertEquals(
            LikeState(liked = true, count = 1),
            harness.state.likeStates[LIKED_VARIANT],
        )
    }

    // ---- #262 AC3: a failed request leaves the previous state standing -------

    @Test
    fun failedLikeRestoresState() = senseTest { harness ->
        harness.client.enqueue(Answer.Of(projection()))
        harness.viewModel.open()
        advanceUntilIdle()

        // A like whose request failed leaves the counterpart exactly as it
        // was — unliked — releases the toggle, and reports the failure.
        harness.community.enqueue(LikeAnswer.Err(ClientFailure.Unreachable))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertNull(harness.state.likeStates[LIKED_VARIANT])
        assertNull(harness.state.likePendingId)
        assertEquals(MobileFailure.Unreachable, harness.state.likeFailure)

        // A like that succeeded is not undone by a later failure either: the
        // failed unlike restores the liked state the last answer gave it.
        harness.community.enqueue(LikeAnswer.Of(LikeState(liked = true, count = 1)))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertEquals(
            LikeState(liked = true, count = 1),
            harness.state.likeStates[LIKED_VARIANT],
        )
        assertNull(harness.state.likeFailure)

        harness.community.enqueue(LikeAnswer.Err(ClientFailure.Timeout))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertEquals(
            listOf(
                LIKED_VARIANT to true,
                LIKED_VARIANT to true,
                LIKED_VARIANT to false,
            ),
            harness.community.likeCalls,
        )
        assertEquals(
            LikeState(liked = true, count = 1),
            harness.state.likeStates[LIKED_VARIANT],
        )
        assertNull(harness.state.likePendingId)
        assertEquals(MobileFailure.Timeout, harness.state.likeFailure)
    }

    // ---- #262 review: the entry point recognizes the saved account -----------

    @Test
    fun aSavedAccountIsRecognizedOnTheFirstTapWithoutSettings() = senseTest { harness ->
        // A fresh session owner over a store that already holds a live account
        // session — the state a relaunch starts from, before anything has
        // visited Settings — wired exactly as the production factory wires it:
        // refresh the stored session, then read the account it holds.
        val store = FakeCredentialStore(
            StoredSession(ACCOUNT_KEY, "credential-1", SAVED_EXPIRY, isAccount = true),
        )
        val manager = AccountSessionManager(BACKEND_KEY, UnusedIdentityClient(), store, pinnedClock())
        val viewModel = SenseViewModel(
            senseClient = harness.client,
            senseId = REQUESTED_SENSE,
            targetLanguage = INPUT_LANGUAGE,
            communityClient = harness.community,
            currentAccountKey = {
                manager.refresh()
                if (manager.state.value == AccountState.SignedIn) {
                    manager.session().principalId
                } else {
                    null
                }
            },
            emitLog = harness.log::add,
        )
        try {
            harness.client.enqueue(Answer.Of(projection()))
            viewModel.open()
            advanceUntilIdle()

            // No Settings visit: the tap reads the stored session, finds the
            // saved account, and sends the like once. The identity client is
            // never touched — a live stored session is reused with no request.
            harness.community.enqueue(LikeAnswer.Of(LikeState(liked = true, count = 1)))
            viewModel.toggleLike(LIKED_VARIANT)
            advanceUntilIdle()

            assertEquals(listOf(LIKED_VARIANT to true), harness.community.likeCalls)
            assertEquals(
                LikeState(liked = true, count = 1),
                viewModel.state.value.likeStates[LIKED_VARIANT],
            )
            assertFalse(viewModel.state.value.accountRequired)
            assertNull(viewModel.state.value.likeFailure)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun tapsWhileTheAccountCheckRunsProduceAtMostOneWrite() = senseTest { harness ->
        harness.client.enqueue(Answer.Of(projection()))
        harness.viewModel.open()
        advanceUntilIdle()

        // Park the account check itself — the stored-session read — and tap
        // twice while it runs.
        val gate = CompletableDeferred<Unit>()
        harness.accountKeyGate = gate
        harness.community.enqueue(LikeAnswer.Of(LikeState(liked = true, count = 1)))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        // The write slot is reserved *before* the check runs, so the second
        // tap is refused here and the screen's toggles are disabled meanwhile:
        // one write is the most the two taps can produce.
        assertEquals(LIKED_VARIANT, harness.state.likePendingId)
        assertEquals(0, harness.community.likeCalls.size)

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(LIKED_VARIANT to true), harness.community.likeCalls)
        assertEquals(
            LikeState(liked = true, count = 1),
            harness.state.likeStates[LIKED_VARIANT],
        )
        assertNull(harness.state.likePendingId)
    }

    // ---- #262 review: the terms gate and a fresh account's first like --------

    @Test
    fun aFirstLikeAfterTheTermsFlowReachesTheServer() = senseTest { harness ->
        harness.client.enqueue(Answer.Of(projection()))
        harness.viewModel.open()
        advanceUntilIdle()

        // A fresh account has not accepted the development terms: its first
        // like is refused with the server's 403 terms_required — no decodable
        // envelope, as the real client delivers it — and the refusal is the
        // failure beside the unchanged, unliked state.
        harness.community.termsGate = true
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertEquals(listOf(LIKED_VARIANT to true), harness.community.likeCalls)
        assertNull(harness.state.likeStates[LIKED_VARIANT])
        assertNull(harness.state.likePendingId)
        assertEquals(MobileFailure.InvalidResponse, harness.state.likeFailure)

        // The Android terms flow — the sense screen's comment section — files
        // the acceptance on the shared community client; the like path itself
        // never accepts terms.
        harness.community.acceptTerms()
        assertEquals(1, harness.community.termsAcceptCalls)

        // The next tap is the successful first write: the like passes the now
        // open gate, is shown liked, and the refusal's failure is cleared.
        harness.community.enqueue(LikeAnswer.Of(LikeState(liked = true, count = 1)))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        // Two client calls: the first is the gate's refusal, the second the
        // one successful setLike(id, true) the writer earned.
        assertEquals(
            listOf(LIKED_VARIANT to true, LIKED_VARIANT to true),
            harness.community.likeCalls,
        )
        assertEquals(
            LikeState(liked = true, count = 1),
            harness.state.likeStates[LIKED_VARIANT],
        )
        assertNull(harness.state.likePendingId)
        assertNull(harness.state.likeFailure)
    }

    // ---- #262 review: like state belongs to one account -----------------------

    @Test
    fun anAccountChangeMakesTheNewAccountsFirstTapALike() = senseTest { harness ->
        harness.client.enqueue(Answer.Of(projection()))
        harness.viewModel.open()
        advanceUntilIdle()

        // The first account likes the counterpart, and the server's answer is
        // what the toggle shows.
        harness.community.enqueue(LikeAnswer.Of(LikeState(liked = true, count = 1)))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertEquals(
            LikeState(liked = true, count = 1),
            harness.state.likeStates[LIKED_VARIANT],
        )

        // The writer changes account while the sense destination stands: the
        // session owner now reports a different account.
        harness.accountKey = OTHER_ACCOUNT_KEY

        // The new account's first tap is a like, not an unlike of the previous
        // account's row: the stale state is discarded before the tap decides.
        harness.community.enqueue(LikeAnswer.Of(LikeState(liked = true, count = 5)))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertEquals(
            listOf(LIKED_VARIANT to true, LIKED_VARIANT to true),
            harness.community.likeCalls,
        )
        assertEquals(
            LikeState(liked = true, count = 5),
            harness.state.likeStates[LIKED_VARIANT],
        )
    }

    @Test
    fun aLateLikeResultFromThePreviousAccountIsDiscarded() = senseTest { harness ->
        harness.client.enqueue(Answer.Of(projection()))
        harness.viewModel.open()
        advanceUntilIdle()

        // The first account's like is in flight when the account changes under
        // it.
        harness.community.enqueue(LikeAnswer.Pending)
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()
        assertEquals(LIKED_VARIANT, harness.state.likePendingId)

        harness.accountKey = OTHER_ACCOUNT_KEY
        harness.community.answerLike(LikeState(liked = true, count = 1))
        advanceUntilIdle()

        // The late answer belongs to the previous account: it changes no like
        // state and leaves no request pending.
        assertTrue(harness.state.likeStates.isEmpty())
        assertNull(harness.state.likePendingId)
        assertNull(harness.state.likeFailure)

        // The new account's first tap is a like.
        harness.community.enqueue(LikeAnswer.Of(LikeState(liked = true, count = 5)))
        harness.viewModel.toggleLike(LIKED_VARIANT)
        advanceUntilIdle()

        assertEquals(
            listOf(LIKED_VARIANT to true, LIKED_VARIANT to true),
            harness.community.likeCalls,
        )
        assertEquals(
            LikeState(liked = true, count = 5),
            harness.state.likeStates[LIKED_VARIANT],
        )
    }

    // ---- The read belongs to the view model that started it -------------------

    @Test
    fun closingStopsTheReadItStarted() = senseTest { harness ->
        harness.client.enqueue(Answer.Pending)
        harness.viewModel.open()
        advanceUntilIdle()

        assertTrue(harness.state.loading)

        harness.viewModel.close()
        advanceUntilIdle()

        // The read really went away, and a caller that left is not a failure the
        // screen is told about: the state stays as the writer left it.
        assertTrue(harness.client.abandoned)
        assertTrue(harness.state.loading)
        assertNull(harness.state.failure)

        // Nothing started after the teardown reaches the client either.
        harness.viewModel.open()
        harness.viewModel.retry()
        advanceUntilIdle()

        assertEquals(listOf(REQUESTED_SENSE to INPUT_LANGUAGE), harness.client.calls)
    }

    @Test
    fun loggedTransitionsNameSituationsNotStoredText() = senseTest { harness ->
        harness.client.enqueue(Answer.Of(projection()))
        harness.viewModel.open()
        advanceUntilIdle()

        val logged = harness.log.joinToString("\n")
        for (stored in listOf("Kette", "Den Pfad weisen", REQUESTED_SENSE, "aaaaaaaa")) {
            assertFalse("log '$logged' leaks $stored", logged.contains(stored, ignoreCase = true))
        }
    }

    // ---- Harness ----------------------------------------------------------------

    /** Run [body] against a [Harness] whose main dispatcher is the test
     *  dispatcher, so the view model's work runs where the test can drive it and
     *  has settled by the time the test looks at it. */
    private fun senseTest(
        dispatcher: TestDispatcher = UnconfinedTestDispatcher(),
        body: suspend TestScope.(Harness) -> Unit,
    ): Unit {
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val harness = Harness()
                try {
                    body(harness)
                } finally {
                    harness.close()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** One sense screen under test: a client the test feeds and a log sink.
     *
     *  The opened pair is the one the sense route carries in the app: the #151
     *  fixture's source sense, read towards the language of a Russian input. */
    private class Harness {
        val client = FakeSenseClient()
        val community = FakeCommunityClient()
        val log = CopyOnWriteArrayList<String>()

        /** The account the session owner reports for the writer, named by its
         *  principal id — what the production wiring reads from the stored
         *  session after refreshing it. Null is the anonymous writer. */
        var accountKey: String? = ACCOUNT_KEY

        /** Set to park the account check itself, so a test can act on a tap
         *  while the stored session is still being read. */
        var accountKeyGate: CompletableDeferred<Unit>? = null

        val viewModel = SenseViewModel(
            senseClient = client,
            senseId = REQUESTED_SENSE,
            targetLanguage = INPUT_LANGUAGE,
            communityClient = community,
            currentAccountKey = {
                accountKeyGate?.await()
                accountKey
            },
            emitLog = log::add,
        )

        /** The state on screen right now, as the flow itself holds it. */
        val state: SenseScreenState get() = viewModel.state.value

        /** Retire everything this harness started. */
        fun close() {
            viewModel.close()
        }
    }

    /** One reply the fake client can give to a sense read. */
    private sealed interface Answer {
        /** A projection, returned as soon as the read arrives. */
        data class Of(val projection: SenseProjection) : Answer

        /** A typed client failure, thrown at the read. */
        data class Err(val failure: ClientFailure) : Answer

        /** A read that answers only when the test releases it, so a test can act
         *  while it is still in flight. */
        data object Pending : Answer
    }

    /** The [SenseClient] the tests drive: it records the exact pair every call
     *  was made with and answers with what the test queued. */
    private class FakeSenseClient : SenseClient {
        /** Every call this client received, as the `(senseId, targetLanguage)` it
         *  was made with. */
        val calls = CopyOnWriteArrayList<Pair<String, String>>()

        /** Whether the parked read was cancelled before it answered. */
        var abandoned = false
            private set

        private val answers = ArrayDeque<Answer>()
        private var waiter: CancellableContinuation<SenseProjection>? = null

        fun enqueue(answer: Answer) {
            answers.addLast(answer)
        }

        override suspend fun sense(senseId: String, targetLanguage: String): SenseProjection {
            calls.add(senseId to targetLanguage)
            return when (val answer = answers.removeFirstOrNull()) {
                is Answer.Of -> answer.projection
                is Answer.Err -> throw answer.failure
                is Answer.Pending -> suspendCancellableCoroutine { continuation ->
                    waiter = continuation
                    continuation.invokeOnCancellation {
                        abandoned = true
                        if (waiter === continuation) waiter = null
                    }
                }

                null -> throw AssertionError("the test queued no answer for sense $senseId")
            }
        }

        /** Release the parked read with [projection]. */
        fun answer(projection: SenseProjection) {
            val waiting = checkNotNull(waiter) { "no sense read is waiting" }
            waiter = null
            waiting.resume(projection) { }
        }
    }

    /** One reply the fake community client can give to a like request. */
    private sealed interface LikeAnswer {
        /** A like state, returned as soon as the request arrives. */
        data class Of(val state: LikeState) : LikeAnswer

        /** A typed client failure, thrown at the request. */
        data class Err(val failure: ClientFailure) : LikeAnswer

        /** A request that answers only when the test releases it. */
        data object Pending : LikeAnswer
    }

    /** The [CommunityClient] the like tests drive: it records the exact
     *  `(variantId, liked)` pair every request was made with and answers with
     *  what the test queued. The routes the like toggle never touches refuse
     *  the call, so a stray use of one fails the test where it happens. */
    private class FakeCommunityClient : CommunityClient {
        /** Every like request this client received, as the
         *  `(variantId, liked)` pair it was made with. */
        val likeCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()

        /** When set, the fake stands in for the server's terms gate: every
         *  like request is refused with the 403 `terms_required` refusal — an
         *  HTTP 403 with no decodable envelope, as the real client delivers
         *  it — until the terms-flow acceptance below has landed. */
        var termsGate = false

        /** Every terms acceptance the terms flow has filed here. */
        var termsAcceptCalls = 0
            private set

        private var termsAccepted = false

        private val answers = ArrayDeque<LikeAnswer>()
        private var waiter: CancellableContinuation<LikeState>? = null

        fun enqueue(answer: LikeAnswer) {
            answers.addLast(answer)
        }

        override suspend fun setLike(variantId: String, liked: Boolean): LikeState {
            likeCalls.add(variantId to liked)
            if (termsGate && !termsAccepted) {
                throw ClientFailure.Http(HTTP_TERMS_REQUIRED, null)
            }
            return when (val answer = answers.removeFirstOrNull()) {
                is LikeAnswer.Of -> answer.state
                is LikeAnswer.Err -> throw answer.failure
                is LikeAnswer.Pending -> suspendCancellableCoroutine { continuation ->
                    waiter = continuation
                }

                null -> throw AssertionError("the test queued no answer for the like on $variantId")
            }
        }

        /** Release the parked request with [state]. */
        fun answerLike(state: LikeState) {
            val waiting = checkNotNull(waiter) { "no like request is waiting" }
            waiter = null
            waiting.resume(state) { }
        }

        override suspend fun acceptTerms() {
            // The terms flow's own call — the like path never makes it: the
            // server files the acceptance and the like gate opens.
            termsAcceptCalls += 1
            termsAccepted = true
        }

        override suspend fun thread(senseId: String): CommentThread {
            throw AssertionError("the like toggle never reads the thread")
        }

        override suspend fun addComment(senseId: String, text: String): Comment {
            throw AssertionError("the like toggle never files a comment")
        }
    }

    /** An in-memory [SessionCredentialStore]: the saved session a fresh
     *  session owner starts from, and nothing else. */
    private class FakeCredentialStore(private var stored: StoredSession?) : SessionCredentialStore {
        override suspend fun read(backendKey: String): StoredSession? = stored

        override suspend fun write(backendKey: String, session: StoredSession) {
            stored = session
        }

        override suspend fun clear(backendKey: String) {
            stored = null
        }
    }

    /** The identity client the saved-session test is told about: every route
     *  here would be a request, and the whole point is that a live stored
     *  session is reused with none. */
    private class UnusedIdentityClient : IdentityClient {
        override suspend fun createAnonymous(): IssuedSession =
            throw AssertionError("a live stored session needs no request")

        override suspend fun current(credential: String): CurrentSession =
            throw AssertionError("a live stored session needs no request")

        override suspend fun googleNonce(credential: String): IssuedNonce =
            throw AssertionError("a live stored session needs no request")

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession =
            throw AssertionError("a live stored session needs no request")

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession =
            throw AssertionError("a live stored session needs no request")

        override suspend fun deleteAccount(credential: String) {
            throw AssertionError("a live stored session needs no request")
        }
    }

    private companion object {
        /** The sense the opened route names: the #151 fixture's source sense. */
        const val REQUESTED_SENSE = "11111111-1111-4111-8111-111111111111"

        /** The language of the input that led here, as the route carries it. */
        const val INPUT_LANGUAGE = "ru"

        /** The like's subject in the like tests: the directed variant (#151
         *  edge) the projection's first counterpart was projected through. */
        const val LIKED_VARIANT = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1"

        /** The account the harness's session owner reports by default, named
         *  by its principal id — the saved account the relaunch test starts
         *  from, too. */
        const val ACCOUNT_KEY = "account-1"

        /** A different account: the one the writer signs in as after the
         *  account changed under the standing sense destination. */
        const val OTHER_ACCOUNT_KEY = "account-2"

        /** The backend key the saved-session test's owner reads its session
         *  under. */
        const val BACKEND_KEY = "backend-1"

        /** The expiry of the saved live session: after the pinned clock's
         *  instant, so the stored session is live and reused with no request. */
        const val SAVED_EXPIRY = "2027-01-01T00:00:00Z"

        /** The status of the server's missing-terms refusal on a like — the
         *  403 `terms_required`, which the Android envelopeError set does not
         *  carry, so it arrives as a bare status. */
        const val HTTP_TERMS_REQUIRED = 403

        /** The instant the saved-session test's clock is pinned to. */
        fun pinnedClock(): Clock = Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC)

        /** The projection the #151 fixture answers for [REQUESTED_SENSE]: its two
         *  approved German candidates, in the served order, with the edges that
         *  project them. */
        fun projection(): SenseProjection = SenseProjection(
            schemaVersion = SenseProjectionJson.SCHEMA_VERSION,
            senseId = REQUESTED_SENSE,
            targetLanguage = "de",
            counterparts = listOf(
                Counterpart(
                    assertionId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1",
                    targetSenseId = "22222222-2222-4222-8222-222222222222",
                    language = "de",
                    displayText = "Die Kette entlanggehen",
                    gloss = "jm entlang der Kette führen",
                ),
                Counterpart(
                    assertionId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2",
                    targetSenseId = "33333333-3333-4333-8333-333333333333",
                    language = "de",
                    displayText = "Den Pfad weisen",
                    gloss = "den Weg anzeigen",
                ),
            ),
        )

        /** The same sense with nothing stored in the requested language: the
         *  answer the stored walk gives when it finds no approved counterpart. */
        fun emptyProjection(): SenseProjection = projection().copy(counterparts = emptyList())
    }
}
