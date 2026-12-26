package dev.phrasematch.android.community

import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.AccountState
import dev.phrasematch.android.account.CurrentSession
import dev.phrasematch.android.account.IdentityClient
import dev.phrasematch.android.account.IssuedNonce
import dev.phrasematch.android.account.IssuedSession
import dev.phrasematch.android.account.SessionCredentialStore
import dev.phrasematch.android.account.StoredSession
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// #264's proposal view model: the `proposal.open` action that opens the
// correction form prefilled from the shown sense, the kept drafts, and the
// one submit that files the correction for moderator review.
//
// The client is a fake the test feeds and the session owner is the production
// AccountSessionManager over fakes, so every ordering is a step the test
// performs rather than a window it hopes to hit. Every call lands in one
// trace, and the trace is what proves the ACs: "files the drafts against
// the sense's revision" is the recorded arguments and nothing else, and
// "keeps the drafts" is the state beside the recorded refusal.
//
// The signed-in fact comes from the real session owner: the harness seeds a
// stored account session, and the form's opening refreshes it into SignedIn
// — the same path the app takes when the writer already signed in through
// Settings.
//
// Acceptance criteria proved here:
// - AC2: successfulSubmitShowsPending — a landed submit (the 201, and the
//   200 a repeat answers with, are both the client's success) puts the view
//   model in the pending state, and the opening prefills the label from the
//   shown sense's gloss and carries its revision;
// - AC3: failedSubmitKeepsTheDraft — a failed submit (the ticket's 409
//   stale_base included) keeps both draft texts unchanged and shows the
//   failure beside them;
// - AC4: anonymousSubmitSendsNothing — an anonymous writer's submit makes no
//   client call at all and lands in the account-required state.

class ProposalViewModelTest {

    // ---- AC2: a successful submit is the pending state ------------------------

    @Test
    fun successfulSubmitShowsPending() = proposalTest { harness ->
        harness.store.seed(accountSession())
        harness.viewModel.openForm(GLOSS, BASE_REVISION)
        advanceUntilIdle()

        // The opening prefilled the label from the shown sense's gloss, the
        // form is open, and the stored account session made the writer signed
        // in — the same trace the app's opening produces.
        assertTrue(harness.state.formOpen)
        assertEquals(GLOSS, harness.state.label)
        assertEquals(BASE_REVISION, harness.state.baseRevision)
        assertEquals(AccountState.SignedIn, harness.manager.state.value)
        assertTrue(harness.state.signedIn)
        assertFalse(harness.state.pending)

        // The submit files the drafts against the sense's revision: the
        // 201's stored pending row is the client's success, and the view
        // model is in the pending state.
        harness.client.enqueue(SubmitAnswer.Of(pendingProposal()))
        harness.viewModel.submit()
        advanceUntilIdle()

        assertEquals(
            listOf("store read $BACKEND_KEY", "client submit $SENSE_ID $BASE_REVISION label=$GLOSS note=null"),
            harness.trace,
        )
        assertEquals(listOf("$SENSE_ID $BASE_REVISION label=$GLOSS note=null"), harness.client.submissions)
        assertTrue(harness.state.pending)
        assertFalse(harness.state.submitting)
        assertNull(harness.state.failure)
        // The shown content did not change and the drafts are still the
        // writer's: the proposal awaits a moderator.
        assertEquals(GLOSS, harness.state.label)
    }

    @Test
    fun aRepeatSubmitAnsweredWithTheStoredRowIsAlsoPending() = proposalTest { harness ->
        harness.store.seed(accountSession())
        harness.viewModel.openForm(GLOSS, BASE_REVISION)
        advanceUntilIdle()

        // The identical pending submission answers 200 with the stored row —
        // the client already treats both as success, so this is the same
        // pending state.
        harness.client.enqueue(SubmitAnswer.Of(pendingProposal()))
        harness.viewModel.submit()
        advanceUntilIdle()

        assertTrue(harness.state.pending)
        assertFalse(harness.state.submitting)
    }

    @Test
    fun aBlankNoteIsNoNoteAtAll() = proposalTest { harness ->
        harness.store.seed(accountSession())
        harness.viewModel.openForm(GLOSS, BASE_REVISION)
        advanceUntilIdle()

        // A note that trims to nothing is no note — the same reading the
        // backend's own optional field takes — so the request omits it.
        harness.viewModel.noteChanged("   ")
        harness.client.enqueue(SubmitAnswer.Of(pendingProposal()))
        harness.viewModel.submit()
        advanceUntilIdle()

        assertEquals(listOf("$SENSE_ID $BASE_REVISION label=$GLOSS note=null"), harness.client.submissions)
        assertTrue(harness.state.pending)
    }

    // ---- AC3: a failed submit keeps the drafts ----------------------------------

    @Test
    fun failedSubmitKeepsTheDraft() = proposalTest { harness ->
        harness.store.seed(accountSession())
        harness.viewModel.openForm(GLOSS, BASE_REVISION)
        harness.viewModel.labelChanged(PROPOSED)
        harness.viewModel.noteChanged("please review")
        advanceUntilIdle()
        assertEquals(PROPOSED, harness.state.label)
        assertEquals("please review", harness.state.note)

        // The ticket's own example: the sense moved on — 409 stale_base, a
        // code outside the envelopeError set, so the status alone is the
        // verdict. The drafts are kept unchanged and the failure is shown
        // beside them; the writer never retypes what the server refused.
        harness.client.enqueue(SubmitAnswer.Err(ClientFailure.Http(409, null)))
        harness.viewModel.submit()
        advanceUntilIdle()

        assertEquals(
            listOf("store read $BACKEND_KEY", "client submit $SENSE_ID $BASE_REVISION label=$PROPOSED note=please review"),
            harness.trace,
        )
        assertEquals(MobileFailure.InvalidResponse, harness.state.failure)
        assertEquals(PROPOSED, harness.state.label)
        assertEquals("please review", harness.state.note)
        assertFalse(harness.state.pending)
        assertFalse(harness.state.submitting)

        // Fixing the text and submitting again is the retry: the second
        // attempt sends again with the edited drafts.
        harness.viewModel.labelChanged(PROPOSED + " v2")
        assertNull(harness.state.failure)
        harness.client.enqueue(SubmitAnswer.Of(pendingProposal()))
        harness.viewModel.submit()
        advanceUntilIdle()

        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client submit $SENSE_ID $BASE_REVISION label=$PROPOSED note=please review",
                "client submit $SENSE_ID $BASE_REVISION label=${PROPOSED} v2 note=please review",
            ),
            harness.trace,
        )
        assertTrue(harness.state.pending)
        assertNull(harness.state.failure)
    }

    @Test
    fun anUnreachableSubmitKeepsTheDraftAndOffersARetry() = proposalTest { harness ->
        harness.store.seed(accountSession())
        harness.viewModel.openForm(GLOSS, BASE_REVISION)
        harness.viewModel.labelChanged(PROPOSED)
        advanceUntilIdle()

        // The post never left: the device saw no answer. The verdict is the
        // one the rest of the app gives for the same way an exchange ended —
        // and it is retryable, which is why the form offers the submit again.
        harness.client.enqueue(SubmitAnswer.Err(ClientFailure.Unreachable))
        harness.viewModel.submit()
        advanceUntilIdle()

        assertEquals(MobileFailure.Unreachable, harness.state.failure)
        assertTrue(requireNotNull(harness.state.failure).retryable)
        assertEquals(PROPOSED, harness.state.label)
        assertFalse(harness.state.submitting)
    }

    // ---- AC4: an anonymous submit sends nothing ----------------------------------

    @Test
    fun anonymousSubmitSendsNothing() = proposalTest { harness ->
        // No session is seeded: the session owner sees an anonymous session.
        harness.viewModel.openForm(GLOSS, BASE_REVISION)
        advanceUntilIdle()
        assertFalse(harness.state.signedIn)

        harness.viewModel.submit()
        advanceUntilIdle()

        // No client call of any kind: the account-required state is the ask,
        // and the backend — which would only answer 401 for an anonymous
        // session — was never asked.
        assertTrue(harness.trace.none { it.startsWith("client submit") })
        assertTrue(harness.client.submissions.isEmpty())
        assertTrue(harness.state.accountRequired)
        assertFalse(harness.state.pending)
        assertFalse(harness.state.submitting)
        // The drafts survive the account wall: signing in and submitting
        // again is the writer's path, and nothing here took their text.
        assertEquals(GLOSS, harness.state.label)
    }

    // ---- harness ---------------------------------------------------------------

    /** Run [body] against a [Harness] whose main dispatcher is the test
     *  dispatcher, so the view model's work runs where the test can drive it
     *  and has settled by the time the test looks at it. */
    private fun proposalTest(
        body: suspend TestScope.(Harness) -> Unit,
    ) {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val harness = Harness()
                try {
                    body(harness)
                } finally {
                    harness.viewModel.close()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** One proposal form under test: a client the test feeds, the production
     *  session owner over fakes, and a log sink — every collaborator
     *  recording into one [trace]. */
    private class Harness {
        val trace = mutableListOf<String>()
        val client = FakeProposalClient(trace)
        val store = FakeSessionStore(trace)
        val identity = FakeIdentityClient()
        val manager = AccountSessionManager(BACKEND_KEY, identity, store, pinnedClock())
        val logs = mutableListOf<String>()
        val viewModel = ProposalViewModel(SENSE_ID, client, manager, logs::add)

        /** The state on screen right now, as the flow itself holds it. */
        val state: ProposalState get() = viewModel.state.value
    }

    /** One reply the fake client can give to a submit. */
    private sealed interface SubmitAnswer {
        data class Of(val proposal: Proposal) : SubmitAnswer
        data class Err(val failure: ClientFailure) : SubmitAnswer
    }

    /** The [ProposalClient] the tests drive: it records every call into the
     *  shared trace and answers with what the test queued. */
    private class FakeProposalClient(private val trace: MutableList<String>) : ProposalClient {

        /** Every `submit` call as `senseId baseRevision label=… note=…`, in
         *  order — the whole request's substance, so the recorded arguments
         *  are exactly what the writer's drafts became. */
        val submissions = mutableListOf<String>()

        private val replies = ArrayDeque<SubmitAnswer>()

        fun enqueue(answer: SubmitAnswer) {
            replies.addLast(answer)
        }

        override suspend fun submit(senseId: String, baseRevision: Long, change: ProposalChange): Proposal {
            val call = "$senseId $baseRevision label=${change.label} note=${change.note}"
            trace += "client submit $call"
            submissions += call
            return when (val answer = replies.removeFirstOrNull()) {
                is SubmitAnswer.Of -> answer.proposal
                is SubmitAnswer.Err -> throw answer.failure
                null -> throw AssertionError("the test queued no answer for the submit on $senseId")
            }
        }

        override suspend fun mine(): List<Proposal> =
            throw UnsupportedOperationException("the form files proposals and reads none back")
    }

    /** The identity routes the proposal form never walks, so every method
     *  says so rather than guessing an answer. */
    private class FakeIdentityClient : IdentityClient {
        override suspend fun createAnonymous(): IssuedSession =
            throw UnsupportedOperationException("the seeded session is never replaced")

        override suspend fun current(credential: String): CurrentSession =
            throw UnsupportedOperationException("the form walks no identity route")

        override suspend fun googleNonce(credential: String): IssuedNonce =
            throw UnsupportedOperationException("the form walks no identity route")

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession =
            throw UnsupportedOperationException("the form walks no identity route")

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession =
            throw UnsupportedOperationException("the form walks no identity route")

        override suspend fun deleteAccount(credential: String) {
            throw UnsupportedOperationException("the form deletes no account")
        }
    }

    /** The session store under test is told about, recording into [trace]. */
    private class FakeSessionStore(private val trace: MutableList<String>) : SessionCredentialStore {

        private var stored: StoredSession? = null

        fun seed(session: StoredSession) {
            stored = session
        }

        override suspend fun read(backendKey: String): StoredSession? {
            require(backendKey == BACKEND_KEY) { "the view model asked another backend: $backendKey" }
            trace += "store read $backendKey"
            return stored
        }

        override suspend fun write(backendKey: String, session: StoredSession) {
            require(backendKey == BACKEND_KEY) { "the view model wrote another backend: $backendKey" }
            trace += "store write $backendKey ${session.credential}"
            stored = session
        }

        override suspend fun clear(backendKey: String) {
            require(backendKey == BACKEND_KEY) { "the view model cleared another backend: $backendKey" }
            trace += "store clear $backendKey"
            stored = null
        }
    }

    private companion object {
        /** The clock every expiry comparison runs against. */
        fun pinnedClock(): Clock = Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC)

        const val BACKEND_KEY = "https://pilot.example.org/pm"
        const val NOW = "2026-01-01T00:00:00Z"
        const val LATER = "2026-01-31T00:00:00Z"

        const val ACCOUNT_PRINCIPAL = "22222222-2222-2222-2222-222222222222"

        const val SENSE_ID = "11111111-1111-4111-8111-111111111111"

        /** The sense's current revision: the fact the proposal is filed
         *  against, which the form's opening carries. */
        const val BASE_REVISION = 2L

        /** The shown sense's published gloss: the label the form opens
         *  prefilled with. */
        const val GLOSS = "A chain of small links"

        /** The writer's own correction of it. */
        const val PROPOSED = "A series of small links"

        /** The stored account session the seeded store carries. */
        fun accountSession(): StoredSession =
            StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true)

        /** The stored pending row the fake serves on a successful submit. */
        fun pendingProposal(label: String = GLOSS): Proposal =
            Proposal(
                id = 9L,
                senseId = SENSE_ID,
                baseRevision = BASE_REVISION,
                label = label,
                note = null,
                status = "pending",
                createdAt = "2026-12-26T09:30:00Z",
            )
    }
}