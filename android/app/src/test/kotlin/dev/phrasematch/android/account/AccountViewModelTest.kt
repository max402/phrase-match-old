package dev.phrasematch.android.account

import android.content.ContextWrapper
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.persistence.CardStore
import dev.phrasematch.android.persistence.DeviceHistoryEntry
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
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

/**
 * GH-257 (issue #257, part of #4) on the JVM: the Settings account section's
 * view model over the real [AccountSessionManager], plus GH-258's account
 * deletion — a successful deletion signs out and clears the local data once,
 * a refused one keeps the session and the data behind the account error, and
 * a 401 signs out without clearing anything.
 *
 * The sign-in exchange and the deletion run through the production session
 * owner — a fake identity client, a fake session store and a fake card store
 * record every call into one shared trace, and the fake
 * [GoogleIdTokenProvider] records the nonce it was handed and whether the
 * attempt had already been published. That trace is what proves the ACs:
 * "the provider received the server's nonce" is the recorded nonce equal to
 * the one the fake backend minted, and the silent, failed and deleted
 * outcomes are the final [AccountUiState] beside the exact calls that ran.
 *
 * CI has no Google account, so the credential-manager provider is never used
 * here.
 */
class AccountViewModelTest {

    // ---- AC1: a successful sign-in ends signed in with the server's nonce --

    @Test
    fun signInPassesTheNonceAndEndsSignedIn() = accountTest { harness ->
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertEquals(
            "the provider was handed the nonce the backend minted for this session",
            "nonce-1",
            harness.providerSeenNonce,
        )
        assertTrue(
            "the attempt was published before the provider was called, so the screen " +
                "shows it while the credential manager's sheet is up",
            harness.inProgressWhenProviderCalled,
        )
        assertEquals(
            "session, nonce, ID token for that nonce, exchange, account session stored",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
                "cards clearServerHistory",
            ),
            harness.trace,
        )
        assertTrue(harness.state.signedIn)
        assertFalse(harness.state.inProgress)
        assertFalse(harness.state.failed)
        assertEquals(AccountState.SignedIn, harness.manager.state.value)
    }

    // ---- AC20 (feature 3): a successful sign-in drops the cached server history --

    @Test
    fun signInClearsCachedServerHistory() = accountTest { harness ->
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertTrue("the sign-in still ends signed in", harness.state.signedIn)
        assertEquals(
            "the cached server history is dropped once, right after the session lands",
            1,
            harness.cards.clearServerHistoryCalls,
        )
    }

    @Test
    fun aFailingCacheClearDoesNotFailTheSignIn() = accountTest { harness ->
        harness.cards.clearServerHistoryFailure = RuntimeException("cache table gone")

        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertTrue("the sign-in still ends signed in", harness.state.signedIn)
        assertFalse("the cache-clear failure is not shown as a sign-in failure", harness.state.failed)
        assertEquals(1, harness.cards.clearServerHistoryCalls)
    }

    // ---- AC2: a cancelled sign-in is silent ---------------------------------

    @Test
    fun cancelledSignInIsSilent() = accountTest { harness ->
        harness.providerFailure = GoogleSignInCancelled()

        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertEquals(
            "the cancelled attempt stops at the provider: no exchange, no store change",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
            ),
            harness.trace,
        )
        assertFalse("a cancellation signs nobody in", harness.state.signedIn)
        assertFalse("a cancellation is not a failure: nothing is shown", harness.state.failed)
        assertFalse(harness.state.inProgress)
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
    }

    // ---- AC3: a rejected exchange fails without staying in flight -----------

    @Test
    fun rejectedExchangeShowsFailure() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(401, null)

        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertEquals(
            "the rejected exchange ran once and wrote no account session",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
            ),
            harness.trace,
        )
        assertTrue("a rejected exchange is a failure the section shows", harness.state.failed)
        assertFalse("the attempt is over, so nothing is in flight", harness.state.inProgress)
        assertFalse(harness.state.signedIn)
        assertEquals(
            "the session the user can still use is untouched",
            StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false),
            harness.store.snapshot(),
        )
    }

    // ---- GH-299 AC4: the offer asks, it does not restore ----------------------

    @Test
    fun pendingDeletionAsksBeforeRestoring() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )

        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertEquals(
            "the exchange ran once and offered the restore: no restore request followed",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
            ),
            harness.trace,
        )
        assertTrue("the section asks whether to restore", harness.state.restoreOffered)
        assertFalse("the writer is not signed in yet", harness.state.signedIn)
        assertFalse("an offer is not a failure", harness.state.failed)
        assertFalse("the attempt is over, so nothing is in flight", harness.state.inProgress)
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
        assertEquals(
            "the session the writer can still use is untouched",
            StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false),
            harness.store.snapshot(),
        )
    }

    // ---- GH-299 AC5: confirming restores once ---------------------------------

    @Test
    fun confirmRestoreSignsIn() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()
        assertTrue(harness.state.restoreOffered)

        // Tapped twice: the request is taken and the field cleared before it
        // goes out, so the second tap has nothing left to send.
        harness.viewModel.confirmRestore()
        harness.viewModel.confirmRestore()
        advanceUntilIdle()

        assertEquals(
            "one restore request replays the refused exchange and stores its answer",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "client restoreGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
                "cards clearServerHistory",
            ),
            harness.trace,
        )
        assertTrue("the confirmed restore signs the writer in", harness.state.signedIn)
        assertFalse("the question is answered, so the dialog is gone", harness.state.restoreOffered)
        assertFalse(harness.state.inProgress)
        assertFalse(harness.state.failed)
        assertEquals(AccountState.SignedIn, harness.manager.state.value)
    }

    // ---- GH-299 AC6: declining sends nothing ----------------------------------

    @Test
    fun declineRestoreSendsNothing() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()
        assertTrue(harness.state.restoreOffered)

        harness.viewModel.declineRestore()
        // A confirmation arriving after the refusal has nothing left to send.
        harness.viewModel.confirmRestore()
        advanceUntilIdle()

        assertEquals(
            "the declined offer sends no restore request at all",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
            ),
            harness.trace,
        )
        assertFalse(harness.state.restoreOffered)
        assertFalse("declining signs nobody in", harness.state.signedIn)
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
        assertEquals(
            StoredSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER, isAccount = false),
            harness.store.snapshot(),
        )
    }

    // ---- GH-299 AC7: a refused restore is a failure ---------------------------

    @Test
    fun failedRestoreShowsError() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )
        harness.client.restoreFailure = ClientFailure.Http(401, null)
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        harness.viewModel.confirmRestore()
        advanceUntilIdle()

        assertEquals(
            "the restore route ran once after the offer and is not retried",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "client restoreGoogle anon-1 token-for-nonce-1",
            ),
            harness.trace,
        )
        assertTrue("a refused restore is a failure the section shows", harness.state.failed)
        assertFalse("the question is over, so the dialog is gone", harness.state.restoreOffered)
        assertFalse("the refused restore signed nobody in", harness.state.signedIn)
        assertFalse(harness.state.inProgress)
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
    }

    // ---- GH-299: a new sign-in drops an unanswered offer ----------------------

    @Test
    fun aNewSignInDropsTheUnansweredOffer() = accountTest { harness ->
        harness.client.exchangeFailure = ClientFailure.Http(
            409,
            ApiError("account_deletion_pending", "confirm to restore it", false),
        )
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()
        assertTrue(harness.state.restoreOffered)

        harness.client.exchangeFailure = null
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        assertFalse("the second attempt answered the question by replacing it", harness.state.restoreOffered)
        assertTrue(harness.state.signedIn)
        assertEquals(
            "the second attempt signed in without restoring the first offer",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store read $BACKEND_KEY",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
                "cards clearServerHistory",
            ),
            harness.trace,
        )
    }

    // ---- the screen's entry point -------------------------------------------

    @Test
    fun startSignInRunsTheAttemptInTheViewModelScope() = accountTest { harness ->
        harness.viewModel.startSignIn(ContextWrapper(null))
        advanceUntilIdle()

        assertTrue(harness.state.signedIn)
        assertFalse(harness.state.inProgress)
        assertFalse(harness.state.failed)
    }

    // ---- GH-258 AC2: a successful deletion signs out and clears local data --

    @Test
    fun successfulDeletionSignsOutAndClearsLocalData() = accountTest { harness ->
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()
        assertTrue("the account is signed in before the deletion", harness.state.signedIn)

        harness.viewModel.deleteAccount()
        advanceUntilIdle()

        assertEquals(
            "the sign-in sequence, then the stored session's own credential on the " +
                "deletion route once, the session invalidated, the local data cleared once",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
                "cards clearServerHistory",
                "store read $BACKEND_KEY",
                "client deleteAccount acct-1",
                "store read $BACKEND_KEY",
                "store clear $BACKEND_KEY",
                "cards clearAll",
            ),
            harness.trace,
        )
        assertEquals("the local data was cleared exactly once", 1, harness.cards.clearAllCalls)
        assertFalse("the deletion signed the account out", harness.state.signedIn)
        assertFalse("a successful deletion shows no failure", harness.state.failed)
        assertFalse(harness.state.inProgress)
        assertNull(
            "the stored session is gone",
            harness.store.snapshot(),
        )
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
    }

    // ---- GH-258 AC3: a failed deletion keeps the session and the data -------

    @Test
    fun failedDeletionKeepsSessionAndData() = accountTest { harness ->
        harness.client.deleteFailure = ClientFailure.Http(503, null)
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        harness.viewModel.deleteAccount()
        advanceUntilIdle()

        assertEquals(
            "the sign-in sequence, then the one failed deletion attempt — the session " +
                "owner and the card store are never reached again",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
                "cards clearServerHistory",
                "store read $BACKEND_KEY",
                "client deleteAccount acct-1",
            ),
            harness.trace,
        )
        assertEquals("no local data was cleared", 0, harness.cards.clearAllCalls)
        assertTrue("the failed deletion is the account error", harness.state.failed)
        assertTrue("the session survived the failure", harness.state.signedIn)
        assertFalse(harness.state.inProgress)
        assertEquals(
            "the stored account session is untouched",
            StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true),
            harness.store.snapshot(),
        )
        assertEquals(AccountState.SignedIn, harness.manager.state.value)
    }

    // ---- GH-258 AC4: a 401 signs out without clearing local data ------------

    @Test
    fun unauthorizedDeletionKeepsLocalData() = accountTest { harness ->
        harness.client.deleteFailure = ClientFailure.Http(401, null)
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()

        harness.viewModel.deleteAccount()
        advanceUntilIdle()

        assertEquals(
            "the sign-in sequence, then the one refused deletion, the session " +
                "invalidated — and the card store never reached",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
                "cards clearServerHistory",
                "store read $BACKEND_KEY",
                "client deleteAccount acct-1",
                "store read $BACKEND_KEY",
                "store clear $BACKEND_KEY",
            ),
            harness.trace,
        )
        assertEquals("the 401 kept every row of local data", 0, harness.cards.clearAllCalls)
        assertFalse("the refused credential signed the account out", harness.state.signedIn)
        assertFalse("a 401 shows the signed-out state, not the account error", harness.state.failed)
        assertFalse(harness.state.inProgress)
        assertNull(harness.store.snapshot())
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
    }

    // ---- GH-258 AC2, review: the caller being cancelled cannot interrupt ----

    @Test
    fun successfulDeletionStillClearsWhenTheCallerIsCancelled() = accountTest { harness ->
        harness.viewModel.signIn(standIn())
        advanceUntilIdle()
        assertTrue("the account is signed in before the deletion", harness.state.signedIn)

        // The backend answers only when the test releases it; cancelling the
        // caller mid-flight must not abort the deletion or its cleanup — the
        // backend may already have deleted the account, and a second delete
        // could only get a 401 that keeps local data.
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        harness.client.deleteStarted = started
        harness.client.deleteRelease = release

        val job = launch { harness.viewModel.deleteAccount() }
        started.await()
        job.cancel()
        release.complete(Unit)
        job.cancelAndJoin()

        assertEquals(
            "the deletion completed under the cancelled caller: the session " +
                "invalidated and the local data cleared once",
            listOf(
                "store read $BACKEND_KEY",
                "client createAnonymous",
                "store write $BACKEND_KEY anon-1 anonymous",
                "client googleNonce anon-1",
                "idToken nonce-1",
                "client exchangeGoogle anon-1 token-for-nonce-1",
                "store write $BACKEND_KEY acct-1 account",
                "cards clearServerHistory",
                "store read $BACKEND_KEY",
                "client deleteAccount acct-1",
                "store read $BACKEND_KEY",
                "store clear $BACKEND_KEY",
                "cards clearAll",
            ),
            harness.trace,
        )
        assertEquals("the local data was cleared exactly once", 1, harness.cards.clearAllCalls)
        assertNull(
            "the stored session is gone despite the cancelled caller",
            harness.store.snapshot(),
        )
        assertFalse("the cancelled deletion still signed the account out", harness.state.signedIn)
        assertFalse("a successful deletion shows no failure", harness.state.failed)
        assertFalse(harness.state.inProgress)
        assertEquals(AccountState.Anonymous, harness.manager.state.value)
    }

    // ---- harness ------------------------------------------------------------

    /** A JVM unit test has no Android runtime, and the fake provider never
     *  reads the context it is handed: an erased null stands in for one. The
     *  cast goes through a type parameter so the compiler inserts no null
     *  check on it. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> standIn(): T = null as T

    /** Run [body] against a [Harness] whose main dispatcher is the test
     *  dispatcher, letting the view model's collector attach before the body
     *  runs. */
    private fun accountTest(body: suspend TestScope.(Harness) -> Unit) {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val harness = Harness()
                advanceUntilIdle()
                body(harness)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** The production session owner over fakes, plus the fake provider and
     *  the view model under test — every collaborator recording into [trace]. */
    private inner class Harness {

        val trace = mutableListOf<String>()
        val client = FakeIdentityClient(trace)
        val store = FakeSessionStore(trace)
        val manager = AccountSessionManager(BACKEND_KEY, client, store, pinnedClock())

        /** The nonce the fake provider was last handed. */
        var providerSeenNonce: String? = null

        /** Whether `inProgress` was already true when the provider was called. */
        var inProgressWhenProviderCalled: Boolean = false

        /** Set to make the fake provider fail; the exchange fails via [client]. */
        var providerFailure: Throwable? = null

        val provider = GoogleIdTokenProvider { _, nonce ->
            trace += "idToken $nonce"
            providerSeenNonce = nonce
            inProgressWhenProviderCalled = viewModel.state.value.inProgress
            providerFailure?.let { throw it }
            "token-for-$nonce"
        }

        /** The lines the view model logged, kept out of the call [trace]. */
        val logs = mutableListOf<String>()

        /** The card store the successful deletion clears, recording into [trace]. */
        val cards = FakeCardStore(trace)

        val viewModel: AccountViewModel = AccountViewModel(manager, cards, provider) { logs += it }

        /** The state on screen right now, read from the flow itself. */
        val state: AccountUiState get() = viewModel.state.value
    }

    private fun pinnedClock(): Clock = Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC)

    /** The identity client under test is told about, recording into [trace]. */
    private class FakeIdentityClient(private val trace: MutableList<String>) : IdentityClient {

        /** Set to make the exchange route refuse with this failure. */
        var exchangeFailure: Throwable? = null

        /** Set to make the restore route refuse with this failure. */
        var restoreFailure: Throwable? = null

        /** Set to make the deletion route refuse with this failure. */
        var deleteFailure: Throwable? = null

        /** Completed when the deletion route is entered, so a test can cancel
         *  the caller while the DELETE is in flight. */
        var deleteStarted: CompletableDeferred<Unit>? = null

        /** Awaited inside the deletion route, so a test can decide when the
         *  backend answers; null lets it answer immediately. */
        var deleteRelease: CompletableDeferred<Unit>? = null

        override suspend fun createAnonymous(): IssuedSession {
            trace += "client createAnonymous"
            return IssuedSession(ANONYMOUS_PRINCIPAL, "anon-1", LATER)
        }

        override suspend fun current(credential: String): CurrentSession {
            trace += "client current $credential"
            throw UnsupportedOperationException("the sign-in flow resolves no credential")
        }

        override suspend fun googleNonce(credential: String): IssuedNonce {
            trace += "client googleNonce $credential"
            return IssuedNonce("nonce-1", LATER)
        }

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client exchangeGoogle $credential $idToken"
            exchangeFailure?.let { throw it }
            return IssuedSession(ACCOUNT_PRINCIPAL, "acct-1", LATER)
        }

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession {
            trace += "client restoreGoogle $credential $idToken"
            restoreFailure?.let { throw it }
            return IssuedSession(ACCOUNT_PRINCIPAL, "acct-1", LATER)
        }

        override suspend fun deleteAccount(credential: String) {
            trace += "client deleteAccount $credential"
            deleteStarted?.complete(Unit)
            deleteRelease?.await()
            deleteFailure?.let { throw it }
        }
    }

    /** The card store the view model clears on a successful deletion (GH-258),
     *  recording its one method of interest into [trace]. */
    private class FakeCardStore(private val trace: MutableList<String>) : CardStore {

        var clearAllCalls = 0
            private set

        var clearServerHistoryCalls = 0
            private set

        /** Set to make the server-history cache clear fail. */
        var clearServerHistoryFailure: Throwable? = null

        override suspend fun clearAll() {
            trace += "cards clearAll"
            clearAllCalls += 1
        }

        override suspend fun clearServerHistory() {
            trace += "cards clearServerHistory"
            clearServerHistoryCalls += 1
            clearServerHistoryFailure?.let { throw it }
        }

        override suspend fun card(id: UUID): CardEnvelope? =
            throw UnsupportedOperationException("the deletion flow reads no card")

        override suspend fun card(phrase: String): CardEnvelope? =
            throw UnsupportedOperationException("the deletion flow reads no card")

        override fun observeCard(id: UUID): Flow<CardEnvelope?> = flowOf(null)

        override suspend fun recordCompletion(card: CardEnvelope, submittedPhrase: String, completedAt: Instant) {
            throw UnsupportedOperationException("the deletion flow records no completion")
        }

        override suspend fun upsert(card: CardEnvelope) {
            throw UnsupportedOperationException("the deletion flow upserts no card")
        }

        override fun deviceHistory(): Flow<List<DeviceHistoryEntry>> = flowOf(emptyList())

        override suspend fun mergeServerHistory(page: HistoryPage) {
            throw UnsupportedOperationException("the deletion flow merges no history")
        }

        override fun serverHistory(): Flow<List<HistoryItem>> = flowOf(emptyList())
    }

    /** The session store under test is told about, recording into [trace]. */
    private class FakeSessionStore(private val trace: MutableList<String>) : SessionCredentialStore {

        private var stored: StoredSession? = null

        fun snapshot(): StoredSession? = stored

        override suspend fun read(backendKey: String): StoredSession? {
            require(backendKey == BACKEND_KEY) { "the view model asked another backend: $backendKey" }
            trace += "store read $backendKey"
            return stored
        }

        override suspend fun write(backendKey: String, session: StoredSession) {
            require(backendKey == BACKEND_KEY) { "the view model wrote another backend: $backendKey" }
            trace += "store write $backendKey ${session.credential} " +
                (if (session.isAccount) "account" else "anonymous")
            stored = session
        }

        override suspend fun clear(backendKey: String) {
            require(backendKey == BACKEND_KEY) { "the view model cleared another backend: $backendKey" }
            trace += "store clear $backendKey"
            stored = null
        }
    }

    private companion object {

        const val BACKEND_KEY = "https://pilot.example.org/pm"
        const val NOW = "2026-01-01T00:00:00Z"
        const val LATER = "2026-01-31T00:00:00Z"

        const val ANONYMOUS_PRINCIPAL = "11111111-1111-1111-1111-111111111111"
        const val ACCOUNT_PRINCIPAL = "22222222-2222-2222-2222-222222222222"
    }
}