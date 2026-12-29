package dev.phrasematch.android.history

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.IdentityClient
import dev.phrasematch.android.account.SessionCredentialStore
import dev.phrasematch.android.account.StoredSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.PhraseKey
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.contract.WireJson
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.FetchedCard
import dev.phrasematch.android.network.PhraseMatchClient
import dev.phrasematch.android.persistence.CardStore
import dev.phrasematch.android.persistence.DeviceHistoryEntry
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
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

// ---------------------------------------------------------------------------
// The shared harness (issue #83)
//
// Everything here is coroutine-controlled, in the shape the reference tests use:
// each history and card call parks on a continuation the test releases by hand,
// the store's flows answer with the rows and snapshots the test seeded and with
// every later change, and connectivity is a flag the test flips. Delivery is
// never raced against a network or a disk: opening a scope, a page arriving after
// its refresh was superseded, a card landing after its selection was replaced, a
// revision saved while a selection is open — each is a step the test performs.
//
// The cursor stays a String end to end: no test here parses "9007199254740993"
// (2^53 + 1) into a number, so the string a page's `nextBefore` carried is the
// exact string re-requested on load and on retry, with no precision to lose.
// ---------------------------------------------------------------------------

/** A parked client call a test releases by hand: it records abandonment the way a
 *  parked stream does, so "the request really arrived and was then retired" is a
 *  comparison and not an assumption. */
private class Call<T>(private val ignoresCancellation: Boolean = false) {
    private var waiter: CancellableContinuation<T>? = null

    /** Set instead of [waiter] for a call that answers even after its caller was
     *  cancelled, so a late result really reaches the view model's own guards. */
    private var stubborn: Continuation<T>? = null
    private var settled: Result<T>? = null

    /** Whether the collecting coroutine went away before the call settled. */
    var abandoned = false
        private set

    suspend fun await(): T {
        val done = settled
        if (done != null) return done.getOrThrow()
        if (ignoresCancellation) return suspendCoroutine { stubborn = it }
        return suspendCancellableCoroutine { continuation ->
            waiter = continuation
            continuation.invokeOnCancellation {
                abandoned = true
                if (waiter === continuation) waiter = null
            }
        }
    }

    fun complete(value: T) {
        stubborn?.let {
            stubborn = null
            it.resumeWith(Result.success(value))
            return
        }
        val waiting = waiter
        if (waiting != null) {
            waiter = null
            waiting.resume(value) { }
        } else {
            settled = Result.success(value)
        }
    }

    fun fail(error: Throwable) {
        val waiting = waiter
        if (waiting != null) {
            waiter = null
            waiting.resumeWith(Result.failure(error))
        } else {
            settled = Result.failure(error)
        }
    }
}

/** One `history` call, with the arguments it was made with. */
private class HistoryCall(val credential: String, val limit: Int, val before: String?, ignoresCancellation: Boolean) {
    private val call = Call<HistoryPage>(ignoresCancellation)
    val abandoned: Boolean get() = call.abandoned
    fun complete(page: HistoryPage) = call.complete(page)
    fun fail(error: Throwable) = call.fail(error)
    suspend fun await(): HistoryPage = call.await()
}

/** One `fetchCard` call, with the id it was made for. */
private class CardCall(val id: UUID, ignoresCancellation: Boolean) {
    private val call = Call<FetchedCard>(ignoresCancellation)
    val abandoned: Boolean get() = call.abandoned
    fun complete(card: FetchedCard) = call.complete(card)
    fun fail(error: Throwable) = call.fail(error)
    suspend fun await(): FetchedCard = call.await()
}

/** The client half of the seam: one parked call per request, each carrying its
 *  arguments so a request's cursor and limit are a comparison, not an inference. */
private class FakeHistoryClient : PhraseMatchClient {
    val historyCalls = mutableListOf<HistoryCall>()
    val cardCalls = mutableListOf<CardCall>()
    val historyCallCount: Int get() = historyCalls.size
    val cardCallCount: Int get() = cardCalls.size

    /** Calls made while this is set answer even after their caller was cancelled. */
    var ignoresCancellation = false

    override fun lookup(phrase: String): Flow<LookupEvent> =
        throw UnsupportedOperationException("the history surface streams no lookups")

    override suspend fun history(credential: String, limit: Int, before: String?): HistoryPage {
        val call = HistoryCall(credential, limit, before, ignoresCancellation)
        historyCalls += call
        return call.await()
    }

    override suspend fun fetchCard(id: UUID): FetchedCard {
        val call = CardCall(id, ignoresCancellation)
        cardCalls += call
        return call.await()
    }

    override suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard =
        throw UnsupportedOperationException("the history surface saves no cards")
}

/** The store half of the seam. It keeps the two collections independently, as
 *  Room does: the server merge is idempotent per history id and never appends
 *  device history, and [upsert] is a guarded cache write that never appends
 *  device history either — the only thing that appends a row is
 *  [recordCompletion], which the history surface must never reach. */
private class FakeHistoryStore : CardStore {
    private val deviceFlow = MutableStateFlow(emptyList<DeviceHistoryEntry>())
    private val serverById = linkedMapOf<String, HistoryItem>()
    private val serverFlow = MutableStateFlow(emptyList<HistoryItem>())
    private val cards = mutableMapOf<String, CardEnvelope>()
    private val changes = MutableStateFlow(emptyMap<String, CardEnvelope>())

    /** Cache writes from [upsert] alone — never a completion. */
    var cacheWrites = 0
        private set
    var upserts = 0
        private set
    var merges = 0
        private set

    /** A completion is the only writer of device history; history must never invoke it. */
    val completedCards = mutableListOf<String>()

    /** Makes every merge and upsert throw, as a full disk does. */
    var failWrites = false

    fun seedDevice(entries: List<DeviceHistoryEntry>) {
        deviceFlow.value = entries
    }

    fun seedServer(items: List<HistoryItem>) {
        for (item in items) serverById[item.id] = item
        serverFlow.value = orderedServer()
    }

    fun seedCard(card: CardEnvelope) {
        cards[card.id] = card
        changes.value = cards.toMap()
    }

    // Newest first by the numeric value of the id: more significant digits first,
    // then lexicographic within an equal length — the order the contract's decimal
    // ids sort in, which for canonical ids without leading zeros is this exactly.
    private fun orderedServer(): List<HistoryItem> =
        serverById.values.sortedWith(
            compareByDescending<HistoryItem> { it.id.length }.thenByDescending { it.id },
        )

    override suspend fun card(id: UUID): CardEnvelope? = cards[id.toString()]

    override suspend fun card(phrase: String): CardEnvelope? {
        val key = PhraseKey.normalize(phrase)
        return cards.values.firstOrNull { PhraseKey.normalize(it.content.source.phrase) == key }
    }

    override fun observeCard(id: UUID): Flow<CardEnvelope?> = changes.map { it[id.toString()] }

    override suspend fun recordCompletion(card: CardEnvelope, submittedPhrase: String, completedAt: Instant) {
        completedCards += card.id
        deviceFlow.value += DeviceHistoryEntry(UUID.randomUUID(), UUID.fromString(card.id), submittedPhrase, completedAt)
        val held = cards[card.id]
        if (held == null || held.revision <= card.revision) {
            cards[card.id] = card
            changes.value = cards.toMap()
        }
    }

    override suspend fun upsert(card: CardEnvelope) {
        check(!failWrites) { "disk full" }
        upserts += 1
        val held = cards[card.id]
        if (held == null || held.revision <= card.revision) {
            cacheWrites += 1
            cards[card.id] = card
            changes.value = cards.toMap()
        }
        // A cache write on its own appends no device-history row.
    }

    override fun deviceHistory(): Flow<List<DeviceHistoryEntry>> = deviceFlow

    override suspend fun mergeServerHistory(page: HistoryPage) {
        check(!failWrites) { "disk full" }
        merges += 1
        for (item in page.items) serverById[item.id] = item
        serverFlow.value = orderedServer()
        // Device history is a separate collection: merging a page never appends to it.
    }

    var clearServerHistoryCalls = 0
        private set

    override suspend fun clearServerHistory() {
        clearServerHistoryCalls += 1
        serverById.clear()
        serverFlow.value = emptyList()
    }

    override fun serverHistory(): Flow<List<HistoryItem>> = serverFlow

    override suspend fun clearAll() {
        throw UnsupportedOperationException("the history surface clears no scope")
    }

    fun serverIds(): List<String> = serverFlow.value.map { it.id }
    fun deviceEntries(): List<DeviceHistoryEntry> = deviceFlow.value
}

/** The connectivity the view model is told about, which the test flips. */
private class FakeNetwork(connected: Boolean) : NetworkMonitor {
    private val flow = MutableStateFlow(connected)
    override val connected: StateFlow<Boolean> = flow
    fun set(connected: Boolean) {
        flow.value = connected
    }
}

/** Every line the view model logged, for the hygiene check. */
private class LogRecorder {
    val lines = mutableListOf<String>()
    fun record(line: String) {
        lines += line
    }
}

// ---- fixtures ---------------------------------------------------------------

private const val CARD_A = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"
private const val CARD_B = "8c1e5f0a-9b73-4d6e-a2f4-1d5b6e7c8a90"
private val CARD_A_ID: UUID = UUID.fromString(CARD_A)
private val CARD_B_ID: UUID = UUID.fromString(CARD_B)

/** The cursor the ticket names: 2^53 + 1, the first integer a double cannot
 *  represent exactly, and the exact `nextBefore` of the contract's own history
 *  page fixture. */
private const val BIG_CURSOR = "9007199254740993"

private val seedContent: CardContent = WireJson.decodeContent(FixtureLoader.text("seed/dirty-laundry.json"))

private fun cardAt(id: String, revision: Long, meaning: String): CardEnvelope = CardEnvelope(
    id = id,
    revision = revision,
    updatedAt = "2026-12-19T08:30:00.000Z",
    provenance = Provenance.Seed,
    content = seedContent.copy(meaning = meaning),
)

private fun fetchedCard(card: CardEnvelope): FetchedCard = FetchedCard(card, "\"" + card.revision + "\"")

private fun item(id: String, cardId: String, phrase: String): HistoryItem =
    HistoryItem(id = id, cardId = cardId, phrase = phrase, sourceLanguage = "ru", lookedUpAt = "2026-12-11T10:00:00Z")

private fun pageOf(items: List<HistoryItem>, nextBefore: String?): HistoryPage = HistoryPage(items, nextBefore)

/** A history screen under test: one parked client, one independent store, one
 *  connectivity flag, one log sink, and a collector recording every published
 *  state. The session hangs off the test dispatcher with its job parented to the
 *  test job, so cancelling it is one line and nothing outlives the test. */
private class MemorySessionStore(initial: StoredSession?) : SessionCredentialStore {
    var stored: StoredSession? = initial
    override suspend fun read(backendKey: String): StoredSession? = stored
    override suspend fun write(backendKey: String, session: StoredSession) {
        stored = session
    }

    override suspend fun clear(backendKey: String) {
        stored = null
    }
}

private class NoopIdentityClient : IdentityClient {
    override suspend fun createAnonymous() = throw UnsupportedOperationException()
    override suspend fun current(credential: String) = throw UnsupportedOperationException()
    override suspend fun googleNonce(credential: String) = throw UnsupportedOperationException()
    override suspend fun exchangeGoogle(credential: String, idToken: String) = throw UnsupportedOperationException()
    override suspend fun restoreGoogle(credential: String, idToken: String) = throw UnsupportedOperationException()
    override suspend fun deleteAccount(credential: String) = throw UnsupportedOperationException()
}

private class Harness(
    testScope: TestScope,
    connected: Boolean = true,
    signedIn: Boolean = true,
) {
    val client = FakeHistoryClient()
    val store = FakeHistoryStore()
    val network = FakeNetwork(connected)
    val log = LogRecorder()
    val sessionStore = MemorySessionStore(
        if (signedIn) {
            StoredSession(
                principalId = "account-1",
                credential = "acct-credential",
                expiresAt = "2027-01-01T00:00:00Z",
                isAccount = true,
            )
        } else {
            null
        },
    )
    val account = AccountSessionManager(
        BackendEndpoint.parse("http://127.0.0.1:8080").backendKey,
        NoopIdentityClient(),
        sessionStore,
        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
    )

    val session: BackendSession = BackendSession(
        id = UUID.randomUUID(),
        endpoint = BackendEndpoint.parse("http://127.0.0.1:8080"),
        client = client,
        store = store,
        account = account,
        scope = CoroutineScope(testScope.coroutineContext + SupervisorJob()),
    )

    val viewModel = HistoryViewModel(session, network, log::record)

    /** Every state the flow published, in order, including the initial one. */
    val states = mutableListOf<HistoryScreenState>()

    init {
        testScope.backgroundScope.launch {
            viewModel.state.collect { states += it }
        }
    }

    /** The state on screen right now, read from the flow itself. */
    val state: HistoryScreenState get() = viewModel.state.value

    fun close() {
        viewModel.close()
        session.scope.cancel()
    }
}

/** Run [body] against a [Harness] whose main dispatcher is the test dispatcher,
 *  letting the observed collectors attach before the body runs. */
private fun historyTest(
    dispatcher: TestDispatcher = UnconfinedTestDispatcher(),
    connected: Boolean = true,
    signedIn: Boolean = true,
    body: suspend TestScope.(Harness) -> Unit,
): Unit {
    Dispatchers.setMain(dispatcher)
    try {
        runTest(dispatcher) {
            val harness = Harness(this, connected, signedIn)
            advanceUntilIdle()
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

// ---------------------------------------------------------------------------
// The behavioural tests
// ---------------------------------------------------------------------------

/**
 * GH-58/9 (issue #83) on the JVM: what opening each scope may and may not send,
 * how pagination preserves its cursor across a failure and a retry, and how a
 * superseded refresh or a superseded selection retires the work it replaced.
 */
class HistoryViewModelTest {

    // ---- what opening a scope sends -----------------------------------------

    /** AC1: the device list is this device's own store. Opening it — and having
     *  it on screen by default — sends no history request; only opening SERVER
     *  does. */
    @Test
    fun openingDeviceHistorySendsNoHistoryRequest() = historyTest { harness ->
        harness.store.seedDevice(listOf(DeviceHistoryEntry(UUID.randomUUID(), CARD_A_ID, "альфа", Instant.EPOCH)))
        assertEquals("the default scope", HistoryScope.DEVICE, harness.state.scope)

        harness.viewModel.refresh(HistoryScope.DEVICE)
        advanceUntilIdle()

        assertEquals("opening device history sent a history request", 0, harness.client.historyCallCount)
        assertEquals(HistoryScope.DEVICE, harness.state.scope)
        assertFalse("a device open is never loading a page", harness.state.loading)
        assertFalse("the device list has no next page", harness.state.hasMore)
        assertNull(harness.state.listFailure)
        assertEquals("the device rows come straight from the store", 1, harness.state.deviceRows.size)
    }

    /** Opening SERVER online requests the first page with the contract's default
     *  limit and no cursor, and hasMore mirrors a non-null `nextBefore`. */
    @Test
    fun openingServerOnlineRequestsTheFirstPageWithNoCursor() = historyTest { harness ->
        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()

        assertTrue("a first-page request was never started", harness.client.historyCallCount == 1)
        assertEquals("a first page asks for the contract default limit", 20, harness.client.historyCalls[0].limit)
        assertNull("a first page sends no cursor", harness.client.historyCalls[0].before)
        assertTrue("the first page is loading", harness.state.loading)

        harness.client.historyCalls[0].complete(
            pageOf(listOf(item("42", CARD_A, "альфа"), item("41", CARD_B, "бета")), "41"),
        )
        advanceUntilIdle()

        assertEquals(listOf("42", "41"), harness.state.serverRows.map { it.id })
        assertTrue("a non-null nextBefore means more to load", harness.state.hasMore)
        assertFalse(harness.state.loading)
        assertNull(harness.state.listFailure)
    }

    /** Opening SERVER offline reads the cached list and sends nothing: the cached
     *  server history is the whole answer, and an offline open never reaches the
     *  backend. */
    @Test
    fun openingServerOfflineSendsNoRequest() = historyTest(connected = false) { harness ->
        harness.store.seedServer(listOf(item("10", CARD_A, "альфа")))

        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()

        assertEquals("an offline server open sent a request", 0, harness.client.historyCallCount)
        assertEquals(HistoryScope.SERVER, harness.state.scope)
        assertTrue("the device is offline", harness.state.offline)
        assertFalse("an offline open is not loading", harness.state.loading)
        assertEquals("the cached server rows are the answer", listOf("10"), harness.state.serverRows.map { it.id })
    }

    // ---- account decides the list (feature 3) ------------------------------

    /** AC16: open() without an account credential makes zero history requests
     *  and clears cached server rows, selecting the device list. */
    @Test
    fun anonymousWriterNeverRequestsServerHistory() = historyTest(signedIn = false) { harness ->
        harness.store.seedServer(listOf(item("10", CARD_A, "альфа")))
        harness.store.seedDevice(listOf(DeviceHistoryEntry(UUID.randomUUID(), CARD_A_ID, "альфа", Instant.EPOCH)))

        harness.viewModel.open()
        advanceUntilIdle()

        assertEquals(0, harness.client.historyCallCount)
        assertEquals(HistoryScope.DEVICE, harness.state.scope)
        assertEquals(1, harness.store.clearServerHistoryCalls)
        assertTrue("cached server rows are cleared", harness.store.serverIds().isEmpty())
        assertEquals(1, harness.state.deviceRows.size)
    }

    /** AC17: open() with a live account session requests history with its
     *  credential and selects the server list. */
    @Test
    fun signedInWriterLoadsServerHistoryWithCredential() = historyTest(signedIn = true) { harness ->
        harness.viewModel.open()
        advanceUntilIdle()

        assertEquals(1, harness.client.historyCallCount)
        assertEquals("acct-credential", harness.client.historyCalls[0].credential)
        assertEquals(20, harness.client.historyCalls[0].limit)
        assertNull(harness.client.historyCalls[0].before)
        assertEquals(HistoryScope.SERVER, harness.state.scope)
    }

    /** AC18: a 401 history answer invalidates the sent credential and
     *  selects the device list. */
    @Test
    fun rejectedCredentialFallsBackToDeviceHistory() = historyTest(signedIn = true) { harness ->
        harness.store.seedDevice(listOf(DeviceHistoryEntry(UUID.randomUUID(), CARD_A_ID, "альфа", Instant.EPOCH)))

        harness.viewModel.open()
        advanceUntilIdle()
        harness.client.historyCalls[0].fail(ClientFailure.Http(401, null))
        advanceUntilIdle()

        assertEquals(HistoryScope.DEVICE, harness.state.scope)
        assertNull("the rejected credential is invalidated", harness.sessionStore.stored)
        assertEquals(1, harness.state.deviceRows.size)
    }

    // ---- pagination: cursor, failure and retry ------------------------------

    /** AC2 with the ticket's exact cursor: a failed later page keeps its rows and
     *  its cursor, and both the page and its retry carry the exact decimal string
     *  — 2^53 + 1, which a pipeline that round-tripped it through a double would
     *  have lost. A retried page that repeats an id adds no row, because the merge
     *  is idempotent. */
    @Test
    fun failedLaterPageKeepsCursorAndRowsAndRetryReissuesTheExactCursor() = historyTest { harness ->
        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()
        harness.client.historyCalls[0].complete(
            pageOf(
                listOf(item("9007199254740997", CARD_A, "альфа"), item(BIG_CURSOR, CARD_B, "бета")),
                BIG_CURSOR,
            ),
        )
        advanceUntilIdle()
        assertEquals(listOf("9007199254740997", BIG_CURSOR), harness.state.serverRows.map { it.id })
        assertTrue(harness.state.hasMore)

        harness.viewModel.loadMore()
        advanceUntilIdle()
        assertEquals(
            "the page was not requested with the exact cursor string",
            BIG_CURSOR,
            harness.client.historyCalls[1].before,
        )
        assertTrue("the later page is loading", harness.state.loadingMore)

        harness.client.historyCalls[1].fail(ClientFailure.Timeout)
        advanceUntilIdle()

        assertEquals("a failed page did not keep the rows it failed to extend", listOf("9007199254740997", BIG_CURSOR), harness.state.serverRows.map { it.id })
        assertEquals("a failed page did not record a retryable list failure", MobileFailure.Timeout, harness.state.listFailure)
        assertTrue("a failed page is retryable", harness.state.listFailure!!.retryable)
        assertTrue("a failed page still has more to load", harness.state.hasMore)
        assertFalse(harness.state.loadingMore)

        harness.viewModel.retry()
        advanceUntilIdle()
        assertEquals(
            "the retry did not re-request the preserved cursor exactly",
            BIG_CURSOR,
            harness.client.historyCalls[2].before,
        )

        // The retried page repeats the cursor id (a defensive-dedupe check): the
        // merge is idempotent per id, so the row appears once.
        harness.client.historyCalls[2].complete(
            pageOf(listOf(item(BIG_CURSOR, CARD_B, "бета"), item("9007199254740991", CARD_A, "gamma")), null),
        )
        advanceUntilIdle()

        assertEquals(
            "a retried page duplicated a row it already held",
            listOf("9007199254740997", BIG_CURSOR, "9007199254740991"),
            harness.store.serverIds(),
        )
        assertNull(harness.state.listFailure)
        assertFalse("a null nextBefore ends the history", harness.state.hasMore)
    }

    /** A failed first page records no cursor, so its retry re-requests the first
     *  page, not a later one. */
    @Test
    fun failedFirstPageRetriesAsFirstPageWithNoCursor() = historyTest { harness ->
        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()
        harness.client.historyCalls[0].fail(
            ClientFailure.Http(503, ApiError("storage_failure", "The storage is busy.", true)),
        )
        advanceUntilIdle()

        assertEquals(
            "a failed first page reported the server's own code and flag",
            MobileFailure.Http("storage_failure", true),
            harness.state.listFailure,
        )
        assertEquals("a failed first page has no rows", emptyList<String>(), harness.state.serverRows.map { it.id })

        harness.viewModel.retry()
        advanceUntilIdle()
        assertEquals(
            "the retry put more than one new request on the wire",
            2,
            harness.client.historyCallCount,
        )
        assertNull("a first-page retry carries a cursor", harness.client.historyCalls[1].before)

        harness.client.historyCalls[1].complete(pageOf(listOf(item("15", CARD_A, "альфа")), null))
        advanceUntilIdle()
        assertEquals(listOf("15"), harness.state.serverRows.map { it.id })
        assertNull(harness.state.listFailure)
    }

    /** Load-more pages with the cursor and stop on null; it is ignored while a
     *  request is in flight, so a double tap cannot race two requests. */
    @Test
    fun loadMorePagesWithTheCursorAndIsIgnoredWhileInFlight() = historyTest { harness ->
        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()
        harness.viewModel.loadMore()
        advanceUntilIdle()
        assertEquals("load-more raced the in-flight first page", 1, harness.client.historyCallCount)

        harness.client.historyCalls[0].complete(pageOf(listOf(item("10", CARD_A, "альфа")), "10"))
        advanceUntilIdle()

        harness.viewModel.loadMore()
        advanceUntilIdle()
        assertEquals("the page was not requested with the cursor string", "10", harness.client.historyCalls[1].before)
        harness.viewModel.loadMore()
        advanceUntilIdle()
        assertEquals("a second load-more raced the in-flight page", 2, harness.client.historyCallCount)

        harness.client.historyCalls[1].complete(pageOf(listOf(item("9", CARD_B, "бета")), null))
        advanceUntilIdle()
        assertEquals(listOf("10", "9"), harness.state.serverRows.map { it.id })
        assertFalse("a null cursor ends paging", harness.state.hasMore)

        harness.viewModel.loadMore()
        advanceUntilIdle()
        assertEquals("load-more paged past the end of history", 2, harness.client.historyCallCount)
    }

    /** Empty history is a distinct, usable state: no rows, no cursor, no failure,
     *  and Load more has nothing to page. */
    @Test
    fun emptyHistoryIsDistinguishableFromFailure() = historyTest { harness ->
        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()
        harness.client.historyCalls[0].complete(pageOf(emptyList(), null))
        advanceUntilIdle()

        assertTrue(harness.state.serverRows.isEmpty())
        assertFalse(harness.state.hasMore)
        assertNull("empty history is not a failure", harness.state.listFailure)

        harness.viewModel.loadMore()
        advanceUntilIdle()
        assertEquals("load-more paged an empty history", 1, harness.client.historyCallCount)
    }

    /** A load-more superseded by a reopen merges nothing: its page arrives after
     *  the newer first page and is dropped, so a stale page never reappears under
     *  the refresh that replaced it. */
    @Test
    fun supersededLoadMoreMergesNothingIntoANewerRefresh() =
        historyTest(dispatcher = StandardTestDispatcher()) { harness ->
            harness.viewModel.refresh(HistoryScope.SERVER)
            advanceUntilIdle()
            harness.client.historyCalls[0].complete(pageOf(listOf(item("20", CARD_A, "альфа")), "20"))
            advanceUntilIdle()

            harness.viewModel.loadMore()
            advanceUntilIdle()

            // The user reopens before the load-more page lands.
            harness.viewModel.refresh(HistoryScope.SERVER)
            advanceUntilIdle()
            assertTrue("the superseded load-more request was never retired", harness.client.historyCalls[1].abandoned)
            assertNull("a reopen carried the superseded cursor", harness.client.historyCalls[2].before)

            // The retired page arrives late — and merges nothing.
            harness.client.historyCalls[1].complete(pageOf(listOf(item("19", CARD_B, "поздняя")), null))
            advanceUntilIdle()
            assertEquals("a superseded page's row reappeared under the refresh", listOf("20"), harness.state.serverRows.map { it.id })
            assertFalse("a retired page merged into the store", harness.store.serverIds().contains("19"))

            harness.client.historyCalls[2].complete(pageOf(listOf(item("21", CARD_B, "свежая")), null))
            advanceUntilIdle()
            assertEquals(listOf("21", "20"), harness.state.serverRows.map { it.id })
            assertFalse(harness.state.loading)
        }

    // ---- selection: cached first, current when online, monotonic ------------

    /** AC4 offline: selecting a cached row shows its newest snapshot at once and
     *  sends no card request — the snapshot is the whole answer. */
    @Test
    fun offlineCachedSelectionReadsTheCacheAndFetchesNoCard() = historyTest(connected = false) { harness ->
        val cached = cardAt(CARD_A, revision = 4, meaning = "A newer cached copy of this card.")
        harness.store.seedCard(cached)

        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()

        assertEquals("an offline selection fetched a card", 0, harness.client.cardCallCount)
        assertFalse("an offline selection is not loading a card", harness.state.loadingCard)
        assertEquals("the newest cached snapshot appears with no request", cached, harness.state.selectedCard)
        assertEquals(CARD_A_ID, harness.state.selectedId)
        assertNull(harness.state.cardFailure)
    }

    /** Selecting online shows the cached snapshot immediately and shows the
     *  current revision the backend returns for an uncached card. */
    @Test
    fun selectingShowsCachedFirstThenTheCurrentRevisionForAnUncachedCard() = historyTest { harness ->
        val cached = cardAt(CARD_A, revision = 4, meaning = "The cached snapshot, shown first.")
        harness.store.seedCard(cached)

        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()
        assertEquals("the cached snapshot was not shown before the fetch answered", cached, harness.state.selectedCard)
        assertTrue("the current card is being fetched", harness.state.loadingCard)

        harness.client.cardCalls[0].complete(fetchedCard(cardAt(CARD_A, revision = 6, meaning = "A newer current revision.")))
        advanceUntilIdle()

        assertEquals("the current revision did not replace the older snapshot", 6, harness.state.selectedCard!!.revision)
        assertFalse(harness.state.loadingCard)
        assertEquals("the refreshed card was upserted", cardAt(CARD_A, 6, "A newer current revision."), harness.store.card(CARD_A_ID))

        // An uncached card shows the fetched current revision.
        harness.viewModel.select(CARD_B_ID)
        advanceUntilIdle()
        assertNull("an uncached selection shows a snapshot it does not have", harness.state.selectedCard)
        assertTrue(harness.state.loadingCard)

        harness.client.cardCalls[1].complete(fetchedCard(cardAt(CARD_B, revision = 1, meaning = "The only revision of this card.")))
        advanceUntilIdle()
        assertEquals("the uncached card did not appear after its fetch", 1, harness.state.selectedCard!!.revision)
    }

    /** The example: a selected row whose cached snapshot is newer than what the
     *  backend now returns keeps the newest cached revision — an older current
     *  revision cannot downgrade what is on screen, and the cache keeps it too. */
    @Test
    fun aSelectedRowShowsTheNewestCachedRevisionEvenWhenTheBackendIsOlder() = historyTest { harness ->
        val cached = cardAt(CARD_A, revision = 4, meaning = "The cached revision 4, saved from the editor.")
        harness.store.seedCard(cached)

        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()
        assertEquals("revision 4 did not appear immediately", 4, harness.state.selectedCard!!.revision)

        harness.client.cardCalls[0].complete(fetchedCard(cardAt(CARD_A, revision = 1, meaning = "An older revision 1 from the backend.")))
        advanceUntilIdle()

        assertEquals("the older backend revision downgraded the cached one", 4, harness.state.selectedCard!!.revision)
        assertEquals("the cache kept the newest revision too", 4, harness.store.card(CARD_A_ID)!!.revision)
    }

    /** A revision saved while the selection is open replaces the shown card: the
     *  selection watches the store, so the newest cached revision always wins and
     *  no new request is made to see it. */
    @Test
    fun aRevisionSavedWhileSelectedReplacesTheShownCardWithoutARequest() = historyTest { harness ->
        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()
        harness.client.cardCalls[0].complete(fetchedCard(cardAt(CARD_A, revision = 2, meaning = "Revision 2.")))
        advanceUntilIdle()
        assertEquals(2, harness.state.selectedCard!!.revision)
        val callsBefore = harness.client.cardCallCount

        harness.store.seedCard(cardAt(CARD_A, revision = 9, meaning = "A newer revision saved from elsewhere."))
        advanceUntilIdle()

        assertEquals("the newly saved revision did not reach the selection", 9, harness.state.selectedCard!!.revision)
        assertEquals("following the store sent a card request", callsBefore, harness.client.cardCallCount)
    }

    /** AC5: opening a history card upserts its refreshed snapshot but writes no
     *  device-history entry — reading a saved card is not a new lookup. */
    @Test
    fun openingAHistoryCardUpsertsTheSnapshotAndAddsNoDeviceHistoryEntry() = historyTest { harness ->
        harness.store.seedDevice(
            listOf(
                DeviceHistoryEntry(UUID.randomUUID(), CARD_B_ID, "альфа", Instant.EPOCH),
                DeviceHistoryEntry(UUID.randomUUID(), CARD_B_ID, "бета", Instant.EPOCH),
            ),
        )

        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()
        harness.client.cardCalls[0].complete(fetchedCard(cardAt(CARD_A, revision = 3, meaning = "The card, opened from history.")))
        advanceUntilIdle()

        assertEquals("opening a history card did not cache the refreshed snapshot", 3, harness.store.card(CARD_A_ID)!!.revision)
        assertTrue("the snapshot write came from upsert", harness.store.upserts >= 1)
        assertTrue("an upsert is a cache write", harness.store.cacheWrites >= 1)
        assertEquals("opening a history card recorded a completion", emptyList<String>(), harness.store.completedCards)
        assertEquals("opening a history card added a device-history row", 2, harness.state.deviceRows.size)
        assertEquals("opening a history card added a device-history row in the store", 2, harness.store.deviceEntries().size)
    }

    /** A card fetch that failed leaves the newest cached snapshot on screen and
     *  reports itself beside it; the list half is untouched. */
    @Test
    fun aFailedCardFetchKeepsTheCachedCardAndReportsARetryableFailureBesideIt() = historyTest { harness ->
        val cached = cardAt(CARD_A, revision = 4, meaning = "The cached snapshot.")
        harness.store.seedCard(cached)

        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()
        harness.client.cardCalls[0].fail(ClientFailure.Timeout)
        advanceUntilIdle()

        assertEquals("a failed card fetch was not reported beside the selection", MobileFailure.Timeout, harness.state.cardFailure)
        assertTrue("a failed card fetch is retryable", harness.state.cardFailure!!.retryable)
        assertEquals("a failed card fetch removed the cached card", cached, harness.state.selectedCard)
        assertFalse(harness.state.loadingCard)
        assertNull("a card failure touched the list half", harness.state.listFailure)
    }

    /** AC3: a retired selection cannot replace a newer one. Its request is retired,
     *  and a card it is still carrying when it lands cannot overwrite the selection
     *  that superseded it. */
    @Test
    fun retiredSelectionSuccessCannotReplaceANewerSelection() =
        historyTest(dispatcher = StandardTestDispatcher()) { harness ->
            harness.viewModel.select(CARD_A_ID)
            advanceUntilIdle()
            harness.viewModel.select(CARD_B_ID)
            advanceUntilIdle()
            assertTrue("the superseded selection's fetch was never retired", harness.client.cardCalls[0].abandoned)

            // The newer selection completes.
            harness.client.cardCalls[1].complete(fetchedCard(cardAt(CARD_B, revision = 3, meaning = "The newer selection.")))
            advanceUntilIdle()
            assertEquals(CARD_B_ID, harness.state.selectedId)
            assertEquals(3, harness.state.selectedCard!!.revision)

            // The older selection's card lands last and is dropped.
            harness.client.cardCalls[0].complete(fetchedCard(cardAt(CARD_A, revision = 5, meaning = "A stale success.")))
            advanceUntilIdle()
            assertEquals("a retired selection replaced the newer selection's card", CARD_B, harness.state.selectedCard!!.id)
            assertEquals("a retired selection downgraded the newer selection's revision", 3, harness.state.selectedCard!!.revision)
        }

    /** AC3 on the failure path too: a retired selection's failure cannot clobber a
     *  newer selection that is loading or loaded. */
    @Test
    fun retiredSelectionFailureCannotClobberANewerSelection() =
        historyTest(dispatcher = StandardTestDispatcher()) { harness ->
            harness.viewModel.select(CARD_A_ID)
            advanceUntilIdle()
            harness.viewModel.select(CARD_B_ID)
            advanceUntilIdle()

            // The superseded selection fails after the newer one took over.
            harness.client.cardCalls[0].fail(ClientFailure.Timeout)
            advanceUntilIdle()
            assertNull("a retired selection reported its failure on the newer selection", harness.state.cardFailure)

            harness.client.cardCalls[1].complete(fetchedCard(cardAt(CARD_B, revision = 3, meaning = "The newer selection.")))
            advanceUntilIdle()
            assertEquals(3, harness.state.selectedCard!!.revision)
            assertNull(harness.state.cardFailure)
        }

    /** Clearing the selection resets it and its late result cannot repaint. */
    @Test
    fun clearSelectionResetsAndLateResultCannotRepaint() =
        historyTest(dispatcher = StandardTestDispatcher()) { harness ->
            harness.store.seedCard(cardAt(CARD_A, revision = 4, meaning = "Cached."))
            harness.viewModel.select(CARD_A_ID)
            advanceUntilIdle()

            harness.viewModel.clearSelection()
            advanceUntilIdle()
            assertNull(harness.state.selectedId)
            assertNull(harness.state.selectedCard)
            assertFalse(harness.state.loadingCard)

            harness.client.cardCalls[0].complete(fetchedCard(cardAt(CARD_A, revision = 7, meaning = "A late card.")))
            advanceUntilIdle()
            assertNull("a cleared selection's card repainted", harness.state.selectedCard)
        }

    /** A retired card fetch that answers anyway is refused by the selection
     *  identity, not only by cancellation. */
    @Test
    fun aRetiredCardThatStillAnswersIsRefused() =
        historyTest(dispatcher = StandardTestDispatcher()) { harness ->
            harness.client.ignoresCancellation = true
            harness.viewModel.select(CARD_A_ID)
            advanceUntilIdle()
            harness.viewModel.select(CARD_B_ID)
            advanceUntilIdle()

            harness.client.cardCalls[0].complete(fetchedCard(cardAt(CARD_A, revision = 5, meaning = "A stale success.")))
            advanceUntilIdle()

            assertNull("a retired card was shown", harness.state.selectedCard)
            assertTrue("a retired card ended the newer selection's load", harness.state.loadingCard)
            assertEquals("a retired card was cached", 0, harness.store.upserts)
        }

    /** A retired page that answers anyway is refused by the list generation. */
    @Test
    fun aRetiredPageThatStillAnswersMergesNothing() =
        historyTest(dispatcher = StandardTestDispatcher()) { harness ->
            harness.client.ignoresCancellation = true
            harness.viewModel.refresh(HistoryScope.SERVER)
            advanceUntilIdle()
            harness.viewModel.refresh(HistoryScope.SERVER)
            advanceUntilIdle()

            harness.client.historyCalls[0].complete(pageOf(listOf(item("19", CARD_A, "поздняя")), "19"))
            advanceUntilIdle()

            assertEquals("a retired page merged into the store", 0, harness.store.merges)
            assertTrue("a retired page ended the newer load", harness.state.loading)
            assertFalse(harness.state.hasMore)
        }

    // ---- storage and offline failures ----------------------------------------

    /** A page the store refuses is a retryable failure that keeps the cursor. */
    @Test
    fun aFailedMergeReportsStorageAndRetryReissuesTheSameCursor() = historyTest { harness ->
        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()
        harness.client.historyCalls[0].complete(pageOf(listOf(item("20", CARD_A, "альфа")), "20"))
        advanceUntilIdle()

        harness.store.failWrites = true
        harness.viewModel.loadMore()
        advanceUntilIdle()
        harness.client.historyCalls[1].complete(pageOf(listOf(item("19", CARD_B, "бета")), null))
        advanceUntilIdle()

        assertEquals(MobileFailure.Storage, harness.state.listFailure)
        assertFalse(harness.state.loadingMore)
        assertTrue("the failed page is still there to load", harness.state.hasMore)

        harness.viewModel.retry()
        advanceUntilIdle()
        assertEquals("20", harness.client.historyCalls[2].before)
    }

    /** A card the store refuses is still shown, with the failure beside it. */
    @Test
    fun aFailedUpsertShowsTheFetchedCardAndReportsStorage() = historyTest { harness ->
        harness.store.failWrites = true
        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()
        val card = cardAt(CARD_A, revision = 3, meaning = "Fetched but not cached.")
        harness.client.cardCalls[0].complete(fetchedCard(card))
        advanceUntilIdle()

        assertEquals(card, harness.state.selectedCard)
        assertEquals(MobileFailure.Storage, harness.state.cardFailure)
        assertFalse(harness.state.loadingCard)
    }

    /** Offline, an uncached selection says why it has no card, until one arrives. */
    @Test
    fun offlineUncachedSelectionReportsOfflineUntilTheCardIsCached() = historyTest(connected = false) { harness ->
        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()

        assertEquals(MobileFailure.Offline, harness.state.cardFailure)
        assertNull(harness.state.selectedCard)
        assertEquals(0, harness.client.cardCallCount)

        harness.store.seedCard(cardAt(CARD_A, revision = 1, meaning = "Saved later."))
        advanceUntilIdle()

        assertEquals(1, harness.state.selectedCard!!.revision)
        assertNull(harness.state.cardFailure)
    }

    // ---- corrections and scope/session changes ------------------------------

    /** A correction replaces the selected card it matches, at the same or a newer
     *  revision, and writes nothing: an older revision cannot downgrade a newer
     *  card, and another selection is left alone. */
    @Test
    fun applyCorrectionReplacesTheSelectedCardAtTheNewestRevisionWithoutAWrite() =
        historyTest(dispatcher = StandardTestDispatcher()) { harness ->
            harness.viewModel.select(CARD_A_ID)
            advanceUntilIdle()
            harness.client.cardCalls[0].complete(fetchedCard(cardAt(CARD_A, revision = 2, meaning = "Revision 2.")))
            advanceUntilIdle()
            assertEquals("the selected card never reached revision 2", 2, harness.state.selectedCard!!.revision)

            harness.viewModel.applyCorrection(cardAt(CARD_A, revision = 8, meaning = "The saved correction."))
            advanceUntilIdle()
            assertEquals("the correction did not replace the shown card", 8, harness.state.selectedCard!!.revision)

            // An older revision must not downgrade the corrected card.
            harness.viewModel.applyCorrection(cardAt(CARD_A, revision = 3, meaning = "An older revision."))
            advanceUntilIdle()
            assertEquals("an older correction downgraded the newer card", 8, harness.state.selectedCard!!.revision)

            // Another card's correction must not move this selection.
            harness.viewModel.applyCorrection(cardAt(CARD_B, revision = 9, meaning = "A different card."))
            advanceUntilIdle()
            assertEquals("another card's correction moved this selection", CARD_A, harness.state.selectedCard!!.id)
            assertEquals(8, harness.state.selectedCard!!.revision)

            // A correction is a projection onto the open card: it writes nothing.
            assertEquals("a correction recorded a completion", emptyList<String>(), harness.store.completedCards)
            assertTrue("a correction wrote device history", harness.store.deviceEntries().isEmpty())
        }

    /** Changing scope resets the selection: the card being shown belonged to the
     *  list the user left. */
    @Test
    fun changingScopeResetsTheSelection() = historyTest(dispatcher = StandardTestDispatcher()) { harness ->
        harness.store.seedCard(cardAt(CARD_A, revision = 4, meaning = "Cached."))
        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()
        assertEquals(CARD_A_ID, harness.state.selectedId)

        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()

        assertNull("a scope change kept the previous selection", harness.state.selectedId)
        assertNull(harness.state.selectedCard)
    }

    /** Replacing the backend cancels the session scope, and every page, merge,
     *  selection and cache read started here hangs off that job: an abandoned
     *  request is retired and nothing it reports lands. */
    @Test
    fun sessionCancellationStopsEveryOperationItStarted() = historyTest(dispatcher = StandardTestDispatcher()) { harness ->
        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()
        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()

        harness.session.scope.cancel()
        advanceUntilIdle()
        assertTrue("the abandoned history request was never retired", harness.client.historyCalls[0].abandoned)
        assertTrue("the abandoned card request was never retired", harness.client.cardCalls[0].abandoned)

        // The responses a live exchange would still have got arrive after the
        // session died: they merge nothing and repaint nothing.
        harness.client.historyCalls[0].complete(pageOf(listOf(item("7", CARD_A, "альфа")), null))
        harness.client.cardCalls[0].complete(fetchedCard(cardAt(CARD_A, revision = 1, meaning = "Late.")))
        advanceUntilIdle()

        assertEquals("a dead session merged a page into the server list", emptyList<String>(), harness.state.serverRows.map { it.id })
        assertNull("a dead session showed a card", harness.state.selectedCard)
        assertEquals("a dead session recorded a completion", emptyList<String>(), harness.store.completedCards)
    }

    /** Closing the view model stops it publishing anything further. */
    @Test
    fun closingTheViewModelStopsItReporting() = historyTest(dispatcher = StandardTestDispatcher()) { harness ->
        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()
        val seen = harness.states.toList()

        harness.viewModel.close()
        harness.client.historyCalls[0].complete(pageOf(listOf(item("7", CARD_A, "альфа")), null))
        advanceUntilIdle()

        assertEquals("a closed view model published another state", seen, harness.states)
    }

    // ---- log hygiene --------------------------------------------------------

    /** The log carries situations and failure tokens only — never a card id, a
     *  cursor value, a phrase, a revision or a response body. */
    @Test
    fun logsCarryTokensOnlyNeverIdsCursorsPhrasesOrBodies() = historyTest(dispatcher = StandardTestDispatcher()) { harness ->
        harness.store.seedCard(cardAt(CARD_A, revision = 4, meaning = "To blow up a trivial matter."))
        harness.store.seedDevice(listOf(DeviceHistoryEntry(UUID.randomUUID(), CARD_A_ID, "закручивание гаек", Instant.EPOCH)))

        harness.viewModel.refresh(HistoryScope.SERVER)
        advanceUntilIdle()
        harness.client.historyCalls[0].complete(pageOf(listOf(item(BIG_CURSOR, CARD_A, "закручивание гаек")), BIG_CURSOR))
        advanceUntilIdle()
        harness.viewModel.loadMore()
        advanceUntilIdle()
        harness.client.historyCalls[1].fail(ClientFailure.Timeout)
        advanceUntilIdle()
        harness.viewModel.retry()
        advanceUntilIdle()
        harness.client.historyCalls[2].complete(pageOf(listOf(item("1", CARD_B, "мультипликация")), null))
        advanceUntilIdle()
        harness.viewModel.select(CARD_A_ID)
        advanceUntilIdle()
        harness.client.cardCalls[0].fail(ClientFailure.Timeout)
        advanceUntilIdle()

        assertTrue("nothing was logged, so this proves nothing", harness.log.lines.isNotEmpty())
        val privateWriting = listOf(
            CARD_A,
            CARD_B,
            BIG_CURSOR,
            "закручивание",
            "мультипликация",
            "blow up a trivial matter",
            "9007199254740997",
        )
        for (line in harness.log.lines) {
            for (private in privateWriting) {
                assertFalse("log line '$line' leaks $private", line.contains(private, ignoreCase = true))
            }
        }
    }
}
