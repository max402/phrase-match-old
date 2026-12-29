package dev.phrasematch.android.lookup

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CompleteEvent
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.PhraseKey
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.contract.WireJson
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.FetchedCard
import dev.phrasematch.android.network.PhraseMatchClient
import dev.phrasematch.android.network.SseParser
import dev.phrasematch.android.persistence.CardStore
import dev.phrasematch.android.persistence.DeviceHistoryEntry
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

// ---------------------------------------------------------------------------
// The shared harness (issue #80)
//
// Everything here is coroutine-controlled: the client hands out one stream per
// collection that the test feeds frame by frame, the store gates its two calls
// on gates the test opens by hand, connectivity is a flag the test flips, and the
// clock returns one pinned instant. Delivery is therefore never raced against a
// network or a disk: each ordering the contract names — a snapshot that arrives
// after its own request already answered, a terminal event queued behind a
// cancellation, a second submission that starts while the first is open — is a
// step the test performs rather than a window it hopes to hit.
//
// The harness lives in this file so the scenario suite can drive the very same
// seams the behavioural tests drive; the only difference between the two is which
// dispatcher `Dispatchers.Main` is swapped for: [UnconfinedTestDispatcher] runs
// every resumption where it is queued, which is what makes a whole scenario
// reproducible line by line, while [StandardTestDispatcher] queues resumptions,
// which is what lets a test retire a request *between* an operation resuming and
// the code that resumes it running — the interleaving the identity guards exist
// for.
// ---------------------------------------------------------------------------

/** The phrase every test submits: mixed case, a doubled space inside and spaces
 *  around. A client that trimmed, re-cased or otherwise rewrote what the user
 *  typed instead of keeping it fails here rather than in review. */
internal val submittedPhrase = "делать  из МУХИ слона "

/** Another phrase, for the submission that supersedes or follows one under test.
 *  It is deliberately not seeded anywhere, so its cache read misses. */
internal val replacementPhrase = "второй  раз"

/** A phrase carrying U+0001: a Unicode category `Cc` control character, which the
 *  shared admission rule refuses outright. Spelled with [Character.toString] so
 *  the character itself never sits invisibly in this file. */
internal val controlCharacterPhrase = "а" + Character.toString(0x01) + "б"

/** The event frames one wire fixture carries, in frame order, decoded through the
 *  same [SseParser] and frame decoding the client itself uses. */
internal fun wireEvents(fixture: String): List<LookupEvent> =
    SseParser()
        .feed(FixtureLoader.bytes("wire/$fixture"))
        .mapNotNull { frame -> frame.decodeEvent() }

/** Everything up to and including a delivery's `preview`, which is what the
 *  `eof-after-preview`, `cancel-after-preview` and `supersede-after-preview`
 *  stimuli deliver before the user acts. */
internal fun framesBeforeTerminal(events: List<LookupEvent>): List<LookupEvent> =
    events.takeWhile { it !is LookupEvent.Complete && it !is LookupEvent.LookupError }

/** The `complete` frame a delivery carries, when it carries one. */
internal fun completeEvent(events: List<LookupEvent>): CompleteEvent? =
    events.filterIsInstance<LookupEvent.Complete>().firstOrNull()?.result

/** The card a delivery's `complete` carries, when it carries one. */
internal fun completeCard(events: List<LookupEvent>): CardEnvelope? = completeEvent(events)?.card

/** This scope's cached snapshot, as a card the backend's `complete` could not be
 *  confused with: another id and its own wording, decoded from a real contract
 *  fixture so its shape is the shape the store actually keeps. */
internal fun cachedSnapshot(): CardEnvelope = CardEnvelope(
    id = "5c1a7bd4-9e02-4f6b-8d37-2a6c0b5e1f94",
    revision = 3,
    updatedAt = "2026-12-19T08:30:00.000Z",
    provenance = Provenance.Seed,
    content = WireJson.decodeContent(FixtureLoader.text("seed/dirty-laundry.json")),
)

/** A revision-newer copy of [card], as an editor's saved correction returns it:
 *  same id, later revision, its own meaning text so "the newer card is on screen"
 *  cannot be satisfied by the old one. */
internal fun corrected(card: CardEnvelope, meaning: String): CardEnvelope = card.copy(
    revision = card.revision + 4,
    updatedAt = "2026-12-22T12:00:00.000Z",
    content = card.content.copy(meaning = meaning),
)

/** One thing a driven stream was handed. */
internal sealed interface Delivery {
    data class Frame(val event: LookupEvent) : Delivery
    data class Failed(val error: Throwable) : Delivery
    data object End : Delivery
}

/** One collection of one lookup, driven by the test.
 *
 *  The stream records three separate facts, because the ticket's claims are about
 *  three different things: [frames] are what a live collector was handed, [late]
 *  are what the harness delivered *after* the collector had gone away — the frames
 *  a connected stream would still have sent, which a harness that dropped them
 *  instead would test nothing — and [abandoned] says the collection really stopped,
 *  which is the transport being retired rather than merely ignored.
 *
 *  Nothing here is time-based: a collection parks until the test hands it
 *  something, and a `finish` is what an EOF with no terminal event looks like to a
 *  consumer that already read the frames it did get. */
internal class FakeStream internal constructor(val phrase: String) {

    private val queued = ArrayDeque<Delivery>()
    private var waiter: CancellableContinuation<Delivery>? = null

    /** Whether a collector started this stream: one collection is one POST. */
    var collected = false
        private set

    /** Whether the collecting coroutine went away. */
    var abandoned = false
        private set

    /** Frames handed to a collector that was still there. */
    val frames = mutableListOf<LookupEvent>()

    /** Deliveries the harness made after the collector had gone. */
    val late = mutableListOf<Delivery>()

    var closed = false
        private set

    /** The frames a live collector took, before [late] was ever consulted. */
    val deliveredFrames: List<LookupEvent> get() = frames.toList()

    internal suspend fun next(): Delivery {
        collected = true
        if (queued.isNotEmpty()) return queued.removeFirst()
        if (closed) return Delivery.End
        return suspendCancellableCoroutine { continuation ->
            waiter = continuation
            continuation.invokeOnCancellation {
                abandoned = true
                if (waiter === continuation) waiter = null
            }
        }
    }

    /** Hand the collector one event. */
    fun yield(event: LookupEvent) = deliver(Delivery.Frame(event))

    /** End the stream by throwing, which is how the typed client reports an
     *  unreachable backend, an expired deadline or a stream that broke before its
     *  result. */
    fun fail(error: Throwable) = deliver(Delivery.Failed(error))

    /** End the stream quietly: an EOF with no terminal event. */
    fun finish() = deliver(Delivery.End)

    private fun deliver(delivery: Delivery) {
        if (abandoned) {
            late += delivery
            return
        }
        val waiting = waiter
        if (waiting != null) {
            waiter = null
            if (delivery is Delivery.Frame) frames += delivery.event
            // The `onCancellation` half is the collector going away between this call
            // and its resumption. A delivery is a value and not a resource, so there
            // is nothing to undo — but coroutines 1.11 makes saying so explicit.
            waiting.resume(delivery) { }
        } else {
            if (delivery is Delivery.End || delivery is Delivery.Failed) closed = true
            queued.addLast(delivery)
        }
    }
}

/** The client half of the seam: counted calls, counted collections, and one driven
 *  stream per collection.
 *
 *  [calls] counts `lookup(phrase:)` invocations and [posts] counts *collections*,
 *  because the contract ties the request to the collection: an uncollected Flow
 *  sends nothing, and collecting twice is two lookups. Both are recorded with the
 *  phrase exactly as submitted, so "exactly one request, for the text as typed" is
 *  a count and a string comparison rather than an inference. */
internal class FakeClient : PhraseMatchClient {

    val calls = mutableListOf<String>()
    val posts = mutableListOf<String>()
    val streams = mutableListOf<FakeStream>()

    override fun lookup(phrase: String): Flow<LookupEvent> {
        calls += phrase
        return flow {
            val stream = FakeStream(phrase)
            streams += stream
            posts += phrase
            var open = true
            while (open) {
                when (val delivery = stream.next()) {
                    is Delivery.End -> open = false
                    is Delivery.Failed -> throw delivery.error
                    is Delivery.Frame -> emit(delivery.event)
                }
            }
        }
    }

    override suspend fun history(credential: String, limit: Int, before: String?): HistoryPage =
        throw UnsupportedOperationException("the lookup surface sends no JSON requests")

    override suspend fun fetchCard(id: UUID): FetchedCard =
        throw UnsupportedOperationException("the lookup surface sends no JSON requests")

    override suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard =
        throw UnsupportedOperationException("the lookup surface sends no JSON requests")
}

/** A one-shot gate a test opens by hand.
 *
 *  The two store calls a submission starts have to stay *running* while the test
 *  retires the submission that started them, and only a suspension keeps one open.
 *  Opening is an explicit act, so the test says when a parked call may finish
 *  instead of guessing how long it would take; an already-open gate does not
 *  suspend, so a test that needs no gate never touches one. */
internal class Gate {

    private var isOpen = false
    private var waiter: CancellableContinuation<Unit>? = null

    /** How many times a coroutine parked here. */
    var waits = 0
        private set

    suspend fun await() {
        waits += 1
        if (isOpen) return
        suspendCancellableCoroutine { continuation ->
            waiter = continuation
            continuation.invokeOnCancellation {
                if (waiter === continuation) waiter = null
            }
        }
    }

    fun openNow() {
        isOpen = true
        val waiting = waiter
        waiter = null
        waiting?.resume(Unit) { }
    }
}

/** One completion the store was asked to record. */
internal data class Completion(
    val card: CardEnvelope,
    val submittedPhrase: String,
    val completedAt: Instant,
)

/** The store half of the seam.
 *
 *  It counts the two collections separately, exactly as the vectors do:
 *  [recordCompletion] is the one local transaction that writes both, but its cache
 *  write is revision-guarded (ADR 0001 item 9), so a completion arriving at an
 *  older revision of a card this scope already holds appends its history row and
 *  leaves the snapshot alone. [cacheWrites] and [historyWrites] therefore differ in
 *  exactly that case and nowhere else, which is what makes a vector's 1/1 mean the
 *  one commit it is supposed to mean.
 *
 *  Reads are counted too, because "reading adds nothing" is half of the write
 *  budget: a snapshot read must happen for a valid submission and must still write
 *  nothing. */
internal class FakeStore : CardStore {

    private val snapshots = mutableMapOf<String, CardEnvelope>()
    private val byId = mutableMapOf<String, CardEnvelope>()
    private val deviceHistory = MutableStateFlow(emptyList<DeviceHistoryEntry>())

    /** The id-keyed snapshots as a flow source, so [observeCard] answers with every
     *  later change and not only with the card that happened to be cached when a
     *  collector arrived. A save the test makes after a completion has to reach the
     *  screen the way the real store's own flow reaches it. */
    private val changes = MutableStateFlow(emptyMap<String, CardEnvelope>())

    var reads = 0
        private set
    var cacheWrites = 0
        private set
    var historyWrites = 0
        private set
    val completions = mutableListOf<Completion>()

    /** Failed lookups recorded through recordFailure: counted separately from
     *  [historyWrites], which counts recordCompletion calls only. */
    val failureRecords = mutableListOf<FailureRecord>()
    data class FailureRecord(val phrase: String, val outcome: String, val at: Instant)

    override suspend fun recordFailure(phrase: String, outcome: String, at: Instant) {
        failureRecords += FailureRecord(phrase, outcome, at)
    }
    val upserted = mutableListOf<CardEnvelope>()

    var readGate: Gate? = null
    var writeGate: Gate? = null
    var readFailure: Throwable? = null
    var writeFailure: Throwable? = null

    /** Seed [phrase]'s snapshot, normalized the way the real store normalizes it. */
    fun seed(phrase: String, card: CardEnvelope) {
        snapshots[PhraseKey.normalize(phrase)] = card
        byId[card.id] = card
        changes.value = byId.toMap()
    }

    /** The snapshot this scope holds for [phrase]. */
    fun snapshotFor(phrase: String): CardEnvelope? = snapshots[PhraseKey.normalize(phrase)]

    fun snapshotOf(id: String): CardEnvelope? = byId[id]

    override suspend fun card(id: UUID): CardEnvelope? = byId[id.toString()]

    override suspend fun card(phrase: String): CardEnvelope? {
        reads += 1
        readGate?.await()
        readFailure?.let { throw it }
        return snapshots[PhraseKey.normalize(phrase)]
    }

    override fun observeCard(id: UUID): Flow<CardEnvelope?> = changes.map { it[id.toString()] }

    override suspend fun recordCompletion(card: CardEnvelope, submittedPhrase: String, completedAt: Instant) {
        completions += Completion(card, submittedPhrase, completedAt)
        writeGate?.await()
        writeFailure?.let { throw it }
        // The store's own guard: a completion may not downgrade a newer snapshot,
        // yet its history row is appended in the same transaction either way.
        val held = byId[card.id]
        commit(
            card,
            submittedPhrase,
            completedAt,
            writeSnapshot = held == null || held.revision <= card.revision,
        )
    }

    override suspend fun upsert(card: CardEnvelope) {
        upserted += card
        val held = byId[card.id]
        if (held == null || held.revision <= card.revision) {
            commit(card, card.content.source.phrase, Instant.EPOCH, writeSnapshot = true)
        }
    }

    private fun commit(card: CardEnvelope, phrase: String, completedAt: Instant, writeSnapshot: Boolean) {
        historyWrites += 1
        deviceHistory.value += DeviceHistoryEntry(UUID.randomUUID(), UUID.fromString(card.id), phrase, completedAt)
        if (writeSnapshot) {
            cacheWrites += 1
            byId[card.id] = card
            snapshots[PhraseKey.normalize(phrase)] = card
        }
        changes.value = byId.toMap()
    }

    override fun deviceHistory(): Flow<List<DeviceHistoryEntry>> = deviceHistory

    override suspend fun mergeServerHistory(page: HistoryPage) {
        throw UnsupportedOperationException("the lookup surface merges no history")
    }

    override fun serverHistory(): Flow<List<HistoryItem>> = flowOf(emptyList())

    override suspend fun clearAll() {
        throw UnsupportedOperationException("the lookup surface clears no scope")
    }

    /** The device-history rows this scope holds, for asserting a row carries the
     *  text as submitted. */
    fun historyEntries(): List<DeviceHistoryEntry> = deviceHistory.value
}

/** The connectivity the view model is told about, which the test flips. */
internal class FakeNetwork(connected: Boolean) : NetworkMonitor {
    private val flow = MutableStateFlow(connected)
    override val connected: StateFlow<Boolean> = flow
    fun set(connected: Boolean) {
        flow.value = connected
    }
}

/** A clock that answers with one pinned instant and counts being read, so the
 *  timestamp a device-history row carries is a comparison rather than an
 *  approximation. */
internal class PinnedClock(val fixedAt: Instant) : Clock() {
    var reads = 0
        private set

    override fun instant(): Instant {
        reads += 1
        return fixedAt
    }

    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
}

/** Every line the view model logged, plus the state transitions read back out of
 *  them.
 *
 *  Taking the vectors' state sequences out of the log rather than out of a
 *  test-only property is deliberate: the transitions the vectors compare are the
 *  transitions the app reports, and the log-hygiene criterion has to inspect the
 *  very same lines. */
internal class LogRecorder {
    val lines = mutableListOf<String>()

    fun record(line: String) {
        lines += line
    }

    /** The state names the log says the screen moved through, in order. A line is
     *  written only when the name changed, so this is already the collapsed
     *  sequence the vectors compare against. */
    fun stateNames(): List<String> = lines.mapNotNull { line ->
        val prefix = "lookup state -> "
        if (!line.startsWith(prefix)) return@mapNotNull null
        line.substring(prefix.length).takeWhile { it != ' ' }
    }
}

/** A lookup screen under test: one driven client, one counted store, one
 *  connectivity flag, one pinned clock, one log sink, and a collector that records
 *  every screen state the [StateFlow] publishes.
 *
 *  The session is built over the test's own dispatcher with its job parented to the
 *  test job, so cancelling it — which is what replacing a backend does — is one line
 *  of test code, and nothing outlives the test that started it. */
internal class Harness(
    testScope: TestScope,
    connected: Boolean = true,
    configured: Boolean = true,
) {
    val client = FakeClient()
    val store = FakeStore()
    val network = FakeNetwork(connected)
    val clock = PinnedClock(Instant.parse("2026-12-22T10:00:00Z"))
    val log = LogRecorder()

    val session: BackendSession? =
        if (!configured) null
        else BackendSession(
            id = UUID.randomUUID(),
            endpoint = BackendEndpoint.parse("http://127.0.0.1:8080"),
            client = client,
            store = store,
            scope = CoroutineScope(testScope.coroutineContext + SupervisorJob()),
        )

    val viewModel = LookupViewModel(session, network, clock, log::record)

    /** Every screen state the flow published, in order, including the initial one. */
    val states = mutableListOf<LookupScreenState>()

    init {
        testScope.backgroundScope.launch {
            viewModel.state.collect { states += it }
        }
    }

    /** The state on screen right now, read from the flow itself.
     *
     *  [states] is what a subscriber actually received, which is not the same thing:
     *  a [StateFlow] conflates updates a collector has not taken yet, and a collector
     *  on a queueing dispatcher takes them when it is next run. Sequences are compared
     *  through [stateNames] and the log, which is what the vectors compare too; "what
     *  does the user see now" is the flow's own current value. */
    val state: LookupScreenState get() = viewModel.state.value

    /** The collapsed state names a subscriber received, oldest first. */
    fun stateNames(): List<String> = collapse(states.map { it.lookup.scenarioName })

    /** Retire everything this harness started: the view model's own teardown, then
     *  the session scope its work hangs off. */
    fun close() {
        viewModel.close()
        session?.scope?.cancel()
    }
}

/** Drop consecutive repeats, which is how the shared vectors compare sequences
 *  (ADR 0001 item 3). */
internal fun collapse(names: List<String>): List<String> {
    val collapsed = mutableListOf<String>()
    for (name in names) {
        if (collapsed.lastOrNull() != name) collapsed += name
    }
    return collapsed
}

/** Run [body] against a [Harness] whose main dispatcher is the test dispatcher, so
 *  the view model's work runs where the test can drive it and settles before the
 *  next line of the test.
 *
 *  The collector is let attach before the body runs, so the first state a submission
 *  publishes is never the one that gets recorded instead of the one before it. */
internal fun lookupTest(
    dispatcher: TestDispatcher = UnconfinedTestDispatcher(),
    connected: Boolean = true,
    configured: Boolean = true,
    body: suspend TestScope.(Harness) -> Unit,
): Unit {
    Dispatchers.setMain(dispatcher)
    try {
        runTest(dispatcher) {
            val harness = Harness(this, connected, configured)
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

/** Hand [stream] every frame of [events] in order. */
internal fun Harness.deliverAll(events: List<LookupEvent>, streamIndex: Int = 0) {
    val stream = client.streams[streamIndex]
    for (event in events) stream.yield(event)
}

// ---------------------------------------------------------------------------
// The behavioural tests
// ---------------------------------------------------------------------------

/**
 * GH-58/6 (issue #80) on the JVM: what a submission may and may not send, when a
 *  cached snapshot may appear and what it may not overwrite, how many writes a
 *  completion owes, and how retirement, cancellation, session replacement and view
 *  model clearance silence work that is still in flight.
 *
 *  The shared lookup vectors themselves run in [MobileScenarioTest]; the failure
 *  mapping runs in [MobileFailureTest]. This file drives the seams around them,
 *  frame by frame and gate by gate, so that every ordering named in ADR 0001 is a
 *  step the test performs.
 */
class LookupViewModelTest {

    // ---- what a submission sends -------------------------------------------

    /** AC2: text the shared admission rule refuses sends no request and — there
     *  being no phrase to key a snapshot on — reads nothing either. The screen says
     *  what was refused instead of pretending to look. */
    @Test
    fun invalidInputSendsNoRequestAndReadsNothing() = lookupTest { harness ->
        val cases = listOf(
            "" to "nothing typed at all",
            "   \n " to "whitespace only, which normalizes away",
            controlCharacterPhrase to "a control character inside",
            "а".repeat(161) to "161 code points, one over the contract's maximum",
        )
        harness.store.seed(submittedPhrase, cachedSnapshot())
        for ((phrase, why) in cases) {
            harness.viewModel.submit(phrase)
            advanceUntilIdle()

            assertEquals("$why: sent a lookup", 0, harness.client.calls.size)
            assertEquals("$why: collected a stream", 0, harness.client.posts.size)
            assertEquals("$why: read the cache", 0, harness.store.reads)
            assertEquals("$why: wrote the cache", 0, harness.store.cacheWrites)
            assertEquals("$why: the delivery state", LookupState.Failed(MobileFailure.InvalidInput), harness.state.lookup)
            assertEquals("$why: the failure", MobileFailure.InvalidInput, harness.state.failure)
            assertFalse("$why: offered a retry of refused text", harness.state.failure!!.retryable)
            assertFalse("$why: said a refresh was running", harness.state.isRefreshing)
        }
        // Refused input clears the snapshot rather than leaving the previous
        // phrase's card under the text that replaced it.
        assertNull(harness.state.cachedCard)
    }

    /** AC3: with no backend there is no address to submit to. Nothing is sent, and
     *  an explicit retry sends nothing either — the missing configuration is the
     *  whole reason the lookup failed. */
    @Test
    fun absentConfigurationSendsNoRequestAndNeverRetries() = lookupTest(configured = false) { harness ->
        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()

        assertEquals(0, harness.client.calls.size)
        assertEquals(0, harness.client.posts.size)
        assertEquals(LookupState.Failed(MobileFailure.NotConfigured), harness.state.lookup)
        assertEquals(MobileFailure.NotConfigured, harness.state.failure)
        assertFalse(harness.state.failure!!.retryable)
        assertFalse(harness.state.isRefreshing)

        harness.viewModel.retry()
        advanceUntilIdle()
        assertEquals("retrying without a backend sent a request anyway", 0, harness.client.calls.size)
        assertEquals(LookupState.Failed(MobileFailure.NotConfigured), harness.state.lookup)
    }

    /** AC4: a submission the connectivity monitor has confirmed as disconnected
     *  never leaves the device — but it still reads the phrase's snapshot, because
     *  that read is the only thing an offline submission can answer with. The lookup
     *  itself fails, retryably, with the snapshot beside it when there is one and
     *  with nothing when there is not. */
    @Test
    fun confirmedOfflineSubmissionSendsNoRequestButStillReadsTheSnapshot() {
        lookupTest(connected = false) { harness ->
            val snapshot = cachedSnapshot()
            harness.store.seed(submittedPhrase, snapshot)

            harness.viewModel.submit(submittedPhrase)
            advanceUntilIdle()

            assertEquals("an offline submission sent a lookup", 0, harness.client.calls.size)
            assertEquals("an offline submission collected a stream", 0, harness.client.posts.size)
            assertEquals("an offline submission read the snapshot once", 1, harness.store.reads)
            assertEquals(LookupState.Failed(MobileFailure.Offline), harness.state.lookup)
            assertEquals(MobileFailure.Offline, harness.state.failure)
            assertTrue("an offline lookup must be retryable by explicit resubmission", harness.state.failure!!.retryable)
            assertSame("the snapshot belongs beside the offline failure", snapshot, harness.state.cachedCard)
            assertFalse("nothing was being refreshed", harness.state.isRefreshing)
            assertEquals(0, harness.store.cacheWrites)
            assertEquals(0, harness.store.historyWrites)
        }

        lookupTest(connected = false) { harness ->
            harness.viewModel.submit(submittedPhrase)
            advanceUntilIdle()

            assertEquals(0, harness.client.calls.size)
            assertEquals(1, harness.store.reads)
            assertEquals(LookupState.Failed(MobileFailure.Offline), harness.state.lookup)
            assertEquals(MobileFailure.Offline, harness.state.failure)
            assertTrue(harness.state.failure!!.retryable)
            assertNull("an offline miss has no snapshot to show", harness.state.cachedCard)
            assertEquals(listOf("submitting", "failed"), harness.log.stateNames())
        }
    }

    /** AC5: every valid configured online submission starts exactly one stream,
     *  collected exactly once, for the text exactly as typed — including its case,
     *  its doubled space and its surrounding spaces. */
    @Test
    fun eachValidOnlineSubmissionStartsExactlyOneLookupForTheTextAsTyped() = lookupTest { harness ->
        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        assertEquals(1, harness.client.calls.size)
        assertEquals("collecting the Flow is what sends the POST", 1, harness.client.posts.size)
        assertEquals(submittedPhrase, harness.client.calls.single())
        assertEquals(submittedPhrase, harness.client.streams.single().phrase)

        harness.client.streams.single().finish()
        harness.viewModel.submit(replacementPhrase)
        advanceUntilIdle()

        assertEquals(2, harness.client.calls.size)
        assertEquals(2, harness.client.posts.size)
        assertEquals(listOf(submittedPhrase, replacementPhrase), harness.client.calls)
        assertEquals(2, harness.client.streams.size)
    }

    // ---- the snapshot and the refresh --------------------------------------

    /** AC6: the snapshot becomes observable while the stream is still owed its
     *  first frame. The read is gated so this is an ordering the test performed,
     *  not a race it won: the read is reached, the test opens it, and only then is
     *  the screen read — before a single frame has been handed over. */
    @Test
    fun storedCardBecomesReadableBeforeTheNetworkAnswers() = lookupTest { harness ->
        val snapshot = cachedSnapshot()
        harness.store.seed(submittedPhrase, snapshot)
        harness.store.readGate = Gate()

        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()

        assertEquals("the cache read was never reached", 1, harness.store.reads)
        assertNull("the snapshot reached the screen before the read answered", harness.state.cachedCard)
        assertEquals(LookupState.Submitting, harness.state.lookup)
        assertTrue("a live refresh was running", harness.state.isRefreshing)

        harness.store.readGate!!.openNow()
        advanceUntilIdle()

        assertSame("the snapshot is on screen", snapshot, harness.state.cachedCard)
        assertEquals(LookupState.Submitting, harness.state.lookup)
        assertEquals("no frame had been handed to the collector yet", 0, harness.client.streams.single().deliveredFrames.size)
        assertEquals(listOf(submittedPhrase), harness.client.posts)

        harness.deliverAll(wireEvents("generated.sse"))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        assertEquals(LookupState.Complete(completeEvent(wireEvents("generated.sse"))!!), harness.state.lookup)
        assertFalse(harness.state.isRefreshing)
    }

    /** AC7: `accepted` confirms the backend has the request, which is not content.
     *  A stream that answers with nothing else establishes neither a completed card
     *  nor a provisional one, and writes nothing. */
    @Test
    fun acceptedAloneIsProgressAndNotContent() = lookupTest { harness ->
        val snapshot = cachedSnapshot()
        harness.store.seed(submittedPhrase, snapshot)

        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(listOf(LookupEvent.Accepted("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27")))
        advanceUntilIdle()

        assertEquals("accepted established content", LookupState.Submitting, harness.state.lookup)
        assertSame("the snapshot is what is on screen, untouched", snapshot, harness.state.cachedCard)
        assertTrue("the refresh is still running", harness.state.isRefreshing)
        assertNull(harness.state.failure)
        assertEquals(0, harness.store.historyWrites)
        assertEquals(0, harness.store.cacheWrites)
    }

    /** AC8: a terminal `lookup_error` clears the preview it followed and keeps the
     *  snapshot it raced, because ADR 0001 item 11 separates the two halves of the
     *  screen. The failure carries the server's own code and flag. */
    @Test
    fun terminalFailureClearsProvisionalContentAndKeepsTheSnapshot() = lookupTest { harness ->
        val snapshot = cachedSnapshot()
        harness.store.seed(submittedPhrase, snapshot)

        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(
            listOf(
                LookupEvent.Accepted("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"),
                wireEvents("generated.sse").filterIsInstance<LookupEvent.Preview>().single(),
            ),
        )
        advanceUntilIdle()
        assertTrue("the preview never reached the screen", harness.state.lookup is LookupState.Provisional)

        harness.client.streams.single().yield(
            LookupEvent.LookupError(
                wireEvents("error.sse").filterIsInstance<LookupEvent.LookupError>().single().error,
            ),
        )
        advanceUntilIdle()

        val lookup = harness.state.lookup
        assertTrue("a terminal failure left provisional content on screen: $lookup", lookup is LookupState.Failed)
        assertEquals(
            MobileFailure.Generation("unsupported_phrase", false),
            (lookup as LookupState.Failed).failure,
        )
        assertSame("a failed refresh keeps the snapshot beside it", snapshot, harness.state.cachedCard)
        assertFalse(harness.state.isRefreshing)
        assertEquals(0, harness.store.historyWrites)
        assertEquals(0, harness.store.cacheWrites)
    }

    /** AC14 (feature 3): a lookup failing with provider_timeout records one
     *  device-history failure with that outcome. */
    @Test
    fun failedLookupRecordsItsOutcomeOnce() = lookupTest { harness ->
        harness.viewModel.submit(submittedPhrase)
        harness.client.streams.single().yield(
            LookupEvent.LookupError(ApiError("provider_timeout", "Provider timed out.", true)),
        )
        advanceUntilIdle()

        assertEquals(
            listOf(FakeStore.FailureRecord(submittedPhrase, "provider_timeout", harness.clock.fixedAt)),
            harness.store.failureRecords,
        )
        assertEquals(0, harness.store.historyWrites)
    }

    /** AC15 (feature 3): a superseded lookup records no failure. */
    @Test
    fun supersededLookupRecordsNoFailure() = lookupTest { harness ->
        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(framesBeforeTerminal(wireEvents("generated.sse")))
        advanceUntilIdle()
        harness.viewModel.submit(replacementPhrase)
        advanceUntilIdle()

        // The retired stream's late failure lands nowhere and records nothing.
        harness.client.streams.first().yield(
            LookupEvent.LookupError(ApiError("provider_timeout", "Provider timed out.", true)),
        )
        advanceUntilIdle()

        assertTrue("a superseded lookup recorded a failure", harness.store.failureRecords.isEmpty())
    }

    /** An offline submit records one failure with the local-only outcome. */
    @Test
    fun offlineSubmitRecordsNoResponseFailure() = lookupTest(connected = false) { harness ->
        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()

        assertEquals(
            listOf(FakeStore.FailureRecord(submittedPhrase, "no_response", harness.clock.fixedAt)),
            harness.store.failureRecords,
        )
    }

    /** A stream that reaches its end without a terminal event is an interrupted,
     *  retryable lookup — the same verdict the typed client reports for the same
     *  bytes, so a collector cannot be left watching content that will never finish. */
    @Test
    fun aStreamThatEndsBeforeItsTerminalEventIsAnInterruptedLookup() = lookupTest { harness ->
        harness.store.seed(submittedPhrase, cachedSnapshot())

        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(framesBeforeTerminal(wireEvents("generated.sse")))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        val lookup = harness.state.lookup
        assertTrue("an EOF with no terminal event did not fail the lookup: $lookup", lookup is LookupState.Failed)
        val failure = (lookup as LookupState.Failed).failure
        assertSame(MobileFailure.Interrupted, failure)
        assertTrue("an interrupted lookup must be explicitly retryable", failure.retryable)
        assertEquals(listOf("submitting", "provisional", "failed"), harness.log.stateNames())
        assertEquals(0, harness.store.historyWrites)
    }

    /** A transport failure ends up as the category [FailureMapper] gives it, not as
     *  an exception the screen has to interpret. */
    @Test
    fun transportFailuresLandAsTheMappedCategory() = lookupTest { harness ->
        val cases = listOf(
            ClientFailure.Timeout to MobileFailure.Timeout,
            ClientFailure.Unreachable to MobileFailure.Unreachable,
            ClientFailure.Disconnected to MobileFailure.Interrupted,
            ClientFailure.InvalidResponse to MobileFailure.InvalidResponse,
            ClientFailure.Http(503, ApiError("busy", "The backend is busy.", true)) to MobileFailure.Http("busy", true),
            ClientFailure.Http(503, null) to MobileFailure.Unreachable,
        )
        for ((transport, wanted) in cases) {
            harness.client.streams.toList().forEach { it.finish() }
            harness.viewModel.submit(submittedPhrase)
            advanceUntilIdle()
            harness.client.streams.last().fail(transport)
            advanceUntilIdle()
            val statesAtVerdict = harness.states.size

            val failure = (harness.state.lookup as? LookupState.Failed)?.failure
            assertEquals("$transport left the screen at ${harness.state.lookup}", wanted, failure)
            assertEquals("the failure half is set beside the lookup half", failure, harness.state.failure)
            assertEquals(
                "a transport failure repainted the screen after its own verdict",
                statesAtVerdict,
                harness.states.size,
            )
        }
    }

    // ---- the completion write ----------------------------------------------

    /** AC9: a completed lookup is recorded exactly once, with the text exactly as
     *  submitted and the injected clock's instant, in the one call that writes both
     *  collections. */
    @Test
    fun completionRecordsTheTypedTextAndTheInjectedInstantExactlyOnce() = lookupTest { harness ->
        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(wireEvents("generated.sse"))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        assertEquals("recordCompletion is the one transaction: it was called once", 1, harness.store.completions.size)
        val completion = harness.store.completions.single()
        assertEquals(submittedPhrase, completion.submittedPhrase)
        assertEquals(harness.clock.fixedAt, completion.completedAt)
        assertEquals(1, harness.clock.reads)
        // The card the stream delivered, byte for byte: a fixture re-parsed is an
        // equal card, not the same object.
        assertEquals(completeCard(wireEvents("generated.sse")), completion.card)
        assertEquals(1, harness.store.cacheWrites)
        assertEquals(1, harness.store.historyWrites)

        val row = harness.store.historyEntries().single()
        assertEquals("a device-history row keeps the text as submitted", submittedPhrase, row.phrase)
        assertEquals(completion.completedAt, row.completedAt)

        // The preview never reaches storage: only the completion writes, and it
        // writes once.
        assertEquals(listOf("submitting", "provisional", "complete"), harness.log.stateNames())
    }

    /** AC10: a save that failed is said beside a card that arrived. The delivered
     *  result stays on screen as the successful result, and [MobileFailure.Storage]
     *  is the separate warning — never a replacement of the result. */
    @Test
    fun storageFailureLeavesTheCompletedCardVisibleWithItsOwnWarning() = lookupTest { harness ->
        harness.store.writeFailure = IOException("the disk refused the write")
        val delivered = completeCard(wireEvents("generated.sse"))!!

        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(wireEvents("generated.sse"))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        assertEquals(LookupState.Complete(CompleteEvent(delivered, "generated")), harness.state.lookup)
        assertEquals("the delivered card is what the user reads", delivered, (harness.state.lookup as LookupState.Complete).result.card)
        assertSame(MobileFailure.Storage, harness.state.failure)
        assertTrue("the same submission may be saved next time", harness.state.failure!!.retryable)
        assertFalse(harness.state.isRefreshing)
        assertEquals("the rolled-back completion wrote nothing", 0, harness.store.cacheWrites)
        assertEquals("the rolled-back completion wrote no history row", 0, harness.store.historyWrites)
        assertEquals(1, harness.store.completions.size)
        assertTrue(harness.log.lines.contains("completion save failed -> storage"))
    }

    /** AC11: a completion may not put an older revision back on screen. The store
     *  keeps the higher revision of a card a completion re-delivers, and a screen
     *  showing the lower one would then disagree with the cache it reads — so the
     *  newer snapshot stays in view while the history row is still appended. */
    @Test
    fun lowerRevisionCompletionCannotDowngradeAKnownNewerSnapshot() = lookupTest { harness ->
        val delivered = completeCard(wireEvents("generated.sse"))!!
        val newer = corrected(delivered, "A corrected copy of this card, saved from the editor.")
        harness.store.seed(submittedPhrase, newer)

        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(wireEvents("generated.sse"))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        val lookup = harness.state.lookup
        assertTrue("the completion did not land: $lookup", lookup is LookupState.Complete)
        val shown = (lookup as LookupState.Complete).result.card
        assertEquals("the completion downgraded the displayed card", newer.revision, shown.revision)
        assertSame("the newer snapshot stays on screen", newer, shown)
        assertSame("and the snapshot beside it is the same newer card", newer, harness.state.cachedCard)
        assertEquals(delivered, harness.store.completions.single().card)
        assertEquals("the store's own guard suppressed the older snapshot", 0, harness.store.cacheWrites)
        assertEquals("the history row is appended either way", 1, harness.store.historyWrites)
        assertEquals(newer.revision, harness.store.snapshotOf(delivered.id)!!.revision)
    }

    /** AC11 with the read and the delivery the other way round: the newer revision is
     *  already in the store when the `complete` lands, because the read that would have
     *  said so is still in flight. Comparing against the card in hand is then not
     *  enough — the store holds a newer copy of the very card being displayed, and a
     *  screen that only ever looked at what the stream handed it would show the
     *  pre-correction revision for as long as the user stayed on it. The displayed card
     *  is therefore watched in the store. */
    @Test
    fun aNewerRevisionAlreadyInTheStoreReplacesADeliveryThatBeatTheCacheRead() = lookupTest { harness ->
        val delivered = completeCard(wireEvents("generated.sse"))!!
        val newer = corrected(delivered, "The correction saved while this lookup was still running.")
        harness.store.seed(submittedPhrase, newer)
        harness.store.readGate = Gate()

        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        assertEquals("the cache read never parked on the gate", 1, harness.store.readGate!!.waits)
        assertNull("the gated read answered before anything could hold it back", harness.state.cachedCard)

        harness.deliverAll(wireEvents("generated.sse"))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        val landedFirst = harness.state.lookup
        assertTrue("the completion did not land: $landedFirst", landedFirst is LookupState.Complete)
        assertEquals(
            "the older delivered revision stayed on screen over the newer one the store holds",
            newer,
            (landedFirst as LookupState.Complete).result.card,
        )
        assertSame(newer, harness.state.cachedCard)

        // Only now does the read that knows about the newer card finish — after its own
        // request already answered, which is why it is the watch and not this read that
        // put the newer card up.
        harness.store.readGate!!.openNow()
        advanceUntilIdle()

        assertTrue(
            "the late read overwrote the answer its own request had already given: ${harness.log.lines}",
            harness.log.lines.contains("cache snapshot ignored -> late"),
        )
        assertSame("the newer revision is still what the user reads", newer, (harness.state.lookup as LookupState.Complete).result.card)
        assertSame("and the snapshot beside it", newer, harness.state.cachedCard)
        assertEquals(newer.revision, harness.store.snapshotOf(delivered.id)!!.revision)
        assertEquals("the completion is still the only recordCompletion call", 1, harness.store.completions.size)
        assertEquals("the store's own guard suppressed the older snapshot", 0, harness.store.cacheWrites)
        assertEquals("the history row is appended either way", 1, harness.store.historyWrites)
        assertEquals(listOf(submittedPhrase), harness.client.posts)
    }

    /** AC11 the third way: the newer revision is saved *after* this lookup completed,
     *  which is what saving from the editor or from history does to a card a lookup
     *  just resolved to. The screen follows the store, and following it writes nothing:
     *  the store call is the test's own, so any row beyond the one it performed came
     *  from the projection. */
    @Test
    fun aRevisionSavedAfterTheLookupCompletedReplacesTheCardOnScreen() = lookupTest { harness ->
        val delivered = completeCard(wireEvents("generated.sse"))!!

        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(wireEvents("generated.sse"))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        assertEquals(LookupState.Complete(CompleteEvent(delivered, "generated")), harness.state.lookup)
        assertEquals(delivered, harness.state.cachedCard)

        val newer = corrected(delivered, "Saved from the editor after this lookup completed.")
        harness.store.upsert(newer)
        advanceUntilIdle()
        // `upsert` performs a store write of its own, and this fake counts a store write
        // in its history count; anything beyond the count taken here came from the
        // projection and not from the store.
        val writesFromTheStoreWrite = harness.store.historyWrites

        val shown = harness.state.lookup
        assertTrue("the newer saved revision never reached the screen: $shown", shown is LookupState.Complete)
        assertSame("the screen still shows the pre-save revision", newer, (shown as LookupState.Complete).result.card)
        assertSame("the snapshot beside it moved too", newer, harness.state.cachedCard)
        assertEquals("the screen disagrees with the store", newer, harness.store.snapshotFor(submittedPhrase))

        assertEquals("observing the store wrote device history", writesFromTheStoreWrite, harness.store.historyWrites)
        assertEquals("the submission's own completion remains the only recordCompletion", 1, harness.store.completions.size)
        assertEquals("following the store sent a lookup", listOf(submittedPhrase), harness.client.posts)
        assertEquals(
            "following the store published a state the delivery never reached",
            listOf("submitting", "provisional", "complete"),
            harness.log.stateNames(),
        )
    }

    // ---- retirement: cancellation, supersession and clearance ---------------

    /** AC12: cancelling retires the request, and retiring means *cancelling the
     *  collection* — the transport underneath stops instead of running on to a
     *  result nobody will see. Provisional content goes; the snapshot stays, because
     *  cancellation is a change of what the user is watching and not a deletion of
     *  what the device knows. */
    @Test
    fun cancellationRetiresTheTransportClearsProvisionalContentAndKeepsTheSnapshot() = lookupTest { harness ->
        val snapshot = cachedSnapshot()
        harness.store.seed(submittedPhrase, snapshot)
        val events = framesBeforeTerminal(wireEvents("generated.sse"))
        val late = completeEvent(wireEvents("generated.sse"))!!

        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(events)
        advanceUntilIdle()
        assertTrue("the screen never showed the preview", harness.state.lookup is LookupState.Provisional)

        harness.viewModel.cancel()
        advanceUntilIdle()

        assertEquals(LookupState.Idle, harness.state.lookup)
        assertNull(harness.state.failure)
        assertFalse(harness.state.isRefreshing)
        assertSame("cancellation kept the snapshot", snapshot, harness.state.cachedCard)
        assertTrue("the collection was not cancelled, so the transport is still running", harness.client.streams.single().abandoned)
        assertEquals(0, harness.store.historyWrites)
        assertEquals(listOf("submitting", "provisional", "idle"), harness.log.stateNames())

        // The frame a connected stream would still have sent, arriving behind the
        // cancellation: it changes nothing, on screen or in either store.
        harness.client.streams.single().yield(LookupEvent.Complete(late))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        assertEquals("a late complete repainted a cancelled lookup", LookupState.Idle, harness.state.lookup)
        assertSame(snapshot, harness.state.cachedCard)
        // Both deliveries land after the collector went away: the complete a live
        // transport would still have sent, and the end of the stream. Counting the
        // frames rather than the deliveries keeps the point — the refused `complete`
        // really arrived — while saying nothing about how the fake closed out.
        assertEquals("the cancelled stream was handed its late complete, and refused it", 1, harness.client.streams.single().late.count { it is Delivery.Frame })
        assertEquals("the cancelled stream was not handed its end either", 2, harness.client.streams.single().late.size)
        assertEquals(0, harness.store.historyWrites)
        assertEquals("a cancelled lookup added no state", listOf("submitting", "provisional", "idle"), harness.log.stateNames())
    }

    /** Cancellation of the collecting coroutine is cancellation, not a failure: it
     *  is rethrown where it is caught, so no category is ever reported for it. The
     *  stream itself throws a [CancellationException] here, without the collector
     *  having been cancelled, which is what the client reports when a call is
     *  cancelled under it. */
    @Test
    fun aCancelledStreamIsNotReportedAsAFailure() = lookupTest(dispatcher = StandardTestDispatcher()) { harness ->
        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        harness.client.streams.single().yield(LookupEvent.Accepted("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"))
        advanceUntilIdle()

        harness.client.streams.single().fail(CancellationException("the call was cancelled"))
        advanceUntilIdle()

        assertEquals("cancellation was reported as a user-facing failure", LookupState.Submitting, harness.state.lookup)
        assertNull(harness.state.failure)
        assertEquals(0, harness.store.historyWrites)
        assertFalse("an unexpected exception was swallowed: ${harness.log.lines}", harness.log.lines.any { it.contains("ignored") })
    }

    /** AC13: a cache read that answers after its request has been superseded may not
     *  replace the newer request's state.
     *
     *  The read is opened *before* the superseding submission and the queue is left
     *  unrun, so the retired request really does have an answer in hand: the store
     *  holds a card under the submitted phrase, the read reached it, and only the
     *  gate standing in for the trip back held it off. Retirement cancels the read's
     *  job, so the answer is discarded instead of painted, and nothing the retired
     *  submission found ever joins the newer request's screen.
     *
     *  Cancellation is what carries this claim, and it cannot reach every one: the
     *  claim that needs the view model's own request identity is the completion write
     *  a retirement deliberately leaves running, which
     *  [aCompletionWriteThatOutlivesItsLookupIsDroppedByTheRequestIdentity] checks. */
    @Test
    fun lateCacheReadCannotReplaceTheNewerRequestsState() = lookupTest(dispatcher = StandardTestDispatcher()) { harness ->
        val stale = cachedSnapshot()
        harness.store.seed(submittedPhrase, stale)
        harness.store.readGate = Gate()

        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        assertEquals("the first read never parked on the gate", 1, harness.store.reads)
        assertEquals("the gate never held a read", 1, harness.store.readGate!!.waits)
        assertNull("the read answered before anything held it back", harness.state.cachedCard)
        assertEquals(
            "the store held no snapshot under the submitted phrase, so the read had nothing late to deliver",
            stale,
            harness.store.snapshotFor(submittedPhrase),
        )

        harness.store.readGate!!.openNow() // the answer for request one is in hand
        harness.viewModel.submit(replacementPhrase) // and only then is it superseded
        advanceUntilIdle()

        assertNull("a retired request's snapshot reached the newer request's screen", harness.state.cachedCard)
        assertEquals(
            "something reported a snapshot the retired submission had read: ${harness.log.lines}",
            listOf("cache read -> miss"),
            harness.log.lines.filter { line -> line.startsWith("cache read -> ") },
        )
        assertEquals(LookupState.Submitting, harness.state.lookup)
        assertEquals("the newer request is not what the screen is showing", "submitting", harness.state.lookup.scenarioName)
        assertEquals("the superseded request wrote a cache snapshot", 0, harness.store.cacheWrites)
        assertEquals("the superseded request wrote a history row", 0, harness.store.historyWrites)
        assertTrue("the superseded request's transport was retired", harness.client.streams.first().abandoned)
        assertEquals("the two submissions did not each read the snapshot", 2, harness.store.reads)
        assertEquals(listOf(submittedPhrase, replacementPhrase), harness.client.posts)
    }

    /** AC14: a `complete` that arrives after its request was retired starts no
     *  history write, for either store.
     *
     *  Two orderings are checked, because retiring a submission cancels its
     *  collection and they differ only in *where* the frame is refused: a frame handed
     *  to a stream whose collector already went away is refused at the transport
     *  boundary, and a frame the transport had already handed over — the collector was
     *  resumed with it, the queue left unrun — is overtaken by the retirement before
     *  the collector's next line runs. The fake records every delivery it made, so
     *  "the frame arrived and changed nothing" is a comparison and not an assumption.
     *
     *  Neither ordering needs the view model's own identity check to hold: retirement
     *  cancels the work. Where that check is the only thing left is the completion
     *  write a retirement deliberately lets finish, which
     *  [aCompletionWriteThatOutlivesItsLookupIsDroppedByTheRequestIdentity] checks. */
    @Test
    fun retiredRequestsLateCompleteStartsNoHistoryWrite() {
        lookupTest { harness ->
            harness.viewModel.submit(submittedPhrase)
            harness.deliverAll(framesBeforeTerminal(wireEvents("generated.sse")))
            advanceUntilIdle()
            assertTrue(harness.state.lookup is LookupState.Provisional)

            harness.viewModel.submit(replacementPhrase)
            advanceUntilIdle()

            harness.client.streams.first().yield(LookupEvent.Complete(completeEvent(wireEvents("generated.sse"))!!))
            advanceUntilIdle()

            assertEquals(
                "the retired stream was never handed its late complete, so nothing was tested",
                1,
                harness.client.streams.first().late.size,
            )
            assertEquals("a retired request's complete wrote a history row", 0, harness.store.historyWrites)
            assertEquals(0, harness.store.cacheWrites)
            assertEquals(0, harness.store.completions.size)
            assertEquals("submitting", harness.state.lookup.scenarioName)
        }

        lookupTest(dispatcher = StandardTestDispatcher()) { harness ->
            harness.viewModel.submit(submittedPhrase)
            advanceUntilIdle()
            harness.client.streams.single().yield(LookupEvent.Accepted("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"))
            advanceUntilIdle()

            // The complete is delivered — the collector is resumed with it — and the
            // queue is left unrun, so the collector wakes into a retired request.
            harness.client.streams.single().yield(LookupEvent.Complete(completeEvent(wireEvents("generated.sse"))!!))
            harness.viewModel.cancel()
            advanceUntilIdle()

            val retired = harness.client.streams.single()
            assertEquals(
                "the complete never reached the collector this submission was streaming to, so nothing was tested",
                listOf<LookupEvent>(
                    LookupEvent.Accepted("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"),
                    LookupEvent.Complete(completeEvent(wireEvents("generated.sse"))!!),
                ),
                retired.deliveredFrames,
            )
            assertTrue("the collector was not retired along with its request", retired.abandoned)
            assertFalse(
                "a retired request painted its completion: ${harness.log.lines}",
                harness.log.lines.contains("lookup state -> complete"),
            )
            assertEquals(0, harness.store.completions.size)
            assertEquals(0, harness.store.historyWrites)
            assertEquals(
                "cancelling a lookup in flight should end it at idle: ${harness.log.lines}",
                LookupState.Idle,
                harness.state.lookup,
            )
        }
    }

    /** AC14 on the one path retirement does not cancel, which is the path the view
     *  model's own request identity exists for.
     *
     *  A completion is claimed before its write is awaited and guarded after it, so a
     *  write that comes back after its lookup was superseded still finishes — the row
     *  belongs to the lookup that completed, not to whatever the screen is showing —
     *  and the store call here really does return late, because the test is holding it
     *  on a gate the test opens. What it may not do is report itself: a storage
     *  warning from a retired submission would be read as a verdict on the request the
     *  user is watching now, and cancelling the job would not have prevented anything
     *  because the call had already returned. The log line is the proof the outcome
     *  reached the guard instead of never having run.
     *
     *  A save that *succeeded* is dropped by the same guard for the same reason; this
     *  drives the refusal because a refusal is the part a screen would otherwise show. */
    @Test
    fun aCompletionWriteThatOutlivesItsLookupIsDroppedByTheRequestIdentity() = lookupTest(dispatcher = StandardTestDispatcher()) { harness ->
        harness.store.writeGate = Gate()

        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        harness.deliverAll(wireEvents("generated.sse"))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        assertEquals("the completed lookup did not claim its write", 1, harness.store.completions.size)
        assertEquals("the gate never held the write", 1, harness.store.writeGate!!.waits)

        harness.viewModel.submit(replacementPhrase)
        advanceUntilIdle()
        assertEquals("the newer submission is not what the screen moved on to", LookupState.Submitting, harness.state.lookup)

        // The retired lookup's save fails, after its lookup has been superseded.
        harness.store.writeFailure = IOException("the disk refused the write")
        harness.store.writeGate!!.openNow()
        advanceUntilIdle()

        assertTrue(
            "the retired lookup's save was turned away without reaching its guard: ${harness.log.lines}",
            harness.log.lines.contains("completion save ignored -> late"),
        )
        assertNull("a retired lookup's storage warning was read as a verdict on the newer request", harness.state.failure)
        assertFalse(
            "a retired lookup's storage warning was reported as the newer request's verdict: ${harness.log.lines}",
            harness.log.lines.contains("completion save failed -> storage"),
        )
        assertNull("the newer request was given the retired lookup's snapshot", harness.state.cachedCard)
        assertEquals(0, harness.store.cacheWrites)
        assertEquals(0, harness.store.historyWrites)
        assertNull("the retired lookup's rolled-back save left a snapshot behind", harness.store.snapshotFor(submittedPhrase))
        assertEquals(LookupState.Submitting, harness.state.lookup)
    }

    /** Replacing the backend cancels the session's scope (issue #79), and every
     *  request, read and save started here hangs off that same job: an abandoned
     *  lookup stops consuming a provider slot and nothing it reports lands. */
    @Test
    fun sessionCancellationStopsEveryOperationItStarted() = lookupTest { harness ->
        harness.store.seed(submittedPhrase, cachedSnapshot())

        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        harness.deliverAll(framesBeforeTerminal(wireEvents("generated.sse")))
        advanceUntilIdle()
        assertTrue(harness.state.lookup is LookupState.Provisional)

        harness.session!!.scope.cancel()
        harness.client.streams.single().yield(LookupEvent.Complete(completeEvent(wireEvents("generated.sse"))!!))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        assertTrue("the abandoned stream was not cancelled", harness.client.streams.single().abandoned)
        assertEquals(0, harness.store.completions.size)
        assertEquals(0, harness.store.historyWrites)
        assertTrue("a dead session repainted the screen: ${harness.states.map { it.lookup.scenarioName }}", harness.state.lookup is LookupState.Provisional)
    }

    /** Clearance is the same teardown: nothing keeps running, and nothing that is
     *  already in flight lands afterwards. */
    @Test
    fun closingTheViewModelStopsItReportingOrWriting() = lookupTest { harness ->
        harness.store.seed(submittedPhrase, cachedSnapshot())

        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        harness.deliverAll(framesBeforeTerminal(wireEvents("generated.sse")))
        advanceUntilIdle()
        val seen = harness.states.toList()

        harness.viewModel.close()
        harness.client.streams.single().yield(LookupEvent.Complete(completeEvent(wireEvents("generated.sse"))!!))
        harness.client.streams.single().finish()
        advanceUntilIdle()

        assertEquals("a closed view model published another screen state", seen, harness.states)
        assertEquals(0, harness.store.completions.size)
        assertTrue("the stream outlived the view model", harness.client.streams.single().abandoned)
    }

    // ---- explicit retry and corrections ------------------------------------

    /** AC15: an explicit retry re-sends the original submitted spelling, not
     *  whatever is in the field now, and only for a failure that says a retry is a
     *  real option. */
    @Test
    fun retryResendsTheOriginalSubmittedSpellingOnlyForRetryableFailures() = lookupTest { harness ->
        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        harness.client.streams.single().fail(ClientFailure.Unreachable)
        advanceUntilIdle()
        assertSame(MobileFailure.Unreachable, harness.state.failure)

        harness.viewModel.setPhrase("something the user typed while waiting")
        harness.viewModel.retry()
        advanceUntilIdle()

        assertEquals(listOf(submittedPhrase, submittedPhrase), harness.client.posts)
        assertEquals(LookupState.Submitting, harness.state.lookup)
        assertNull("a retry clears the failure it replaces", harness.state.failure)
        assertEquals("the input field is left to the user", "something the user typed while waiting", harness.state.phrase)

        // A refusal is not a retry: the same text reaches the same answer.
        harness.client.streams.last().yield(
            LookupEvent.LookupError(wireEvents("error.sse").filterIsInstance<LookupEvent.LookupError>().single().error),
        )
        advanceUntilIdle()
        assertEquals(MobileFailure.Generation("unsupported_phrase", false), harness.state.failure)
        assertFalse(harness.state.failure!!.retryable)

        harness.viewModel.retry()
        advanceUntilIdle()
        assertEquals("retrying a non-retryable failure sent a request", 2, harness.client.posts.size)

        // Nothing to retry on a screen that reports no failure.
        harness.client.streams.last().yield(LookupEvent.Complete(completeEvent(wireEvents("generated.sse"))!!))
        advanceUntilIdle()
        harness.viewModel.retry()
        advanceUntilIdle()
        assertEquals(2, harness.client.posts.size)
    }

    /** AC16: a saved correction replaces what the lookup surface shows for the card
     *  it corrected, and creates no device-history entry: this device saw one lookup
     *  complete for this phrase, and a second look at that lookup is not a second
     *  lookup. A card for another id, or an older revision, changes nothing. */
    @Test
    fun applyCorrectionReplacesTheDisplayedCardWithoutAHistoryEntryOrADowngrade() = lookupTest { harness ->
        val delivered = completeCard(wireEvents("generated.sse"))!!

        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(wireEvents("generated.sse"))
        harness.client.streams.single().finish()
        advanceUntilIdle()
        assertEquals(1, harness.store.historyWrites)
        val writes = harness.store.historyWrites
        val states = harness.states.size

        val saved = corrected(delivered, "The saved correction, as the editor returned it.")
        harness.viewModel.applyCorrection(saved)
        advanceUntilIdle()

        val lookup = harness.state.lookup
        assertTrue("the correction did not reach the screen: $lookup", lookup is LookupState.Complete)
        assertSame(saved, (lookup as LookupState.Complete).result.card)
        assertSame("the snapshot beside it moved too", saved, harness.state.cachedCard)
        assertEquals("a correction wrote a device-history entry", writes, harness.store.historyWrites)
        // A projection is no completion, so it reaches neither collection. The store
        // cannot be made to see it from outside: [cacheWrites] counts only the one
        // guarded transaction `recordCompletion` performs, which this submission
        // performed once — the correction added nothing to it.
        assertEquals("the submission's own completion remains the only snapshot write", 1, harness.store.cacheWrites)
        assertEquals(
            "a correction changed the delivery state, and so the transition sequence",
            collapse(listOf("idle", "submitting", "provisional", "complete")),
            harness.stateNames(),
        )
        assertEquals("a correction published more than the corrected screen state", states + 1, harness.states.size)

        // Another card's correction must not replace this lookup's result.
        harness.viewModel.applyCorrection(corrected(cachedSnapshot(), "A different card entirely."))
        advanceUntilIdle()
        assertSame(saved, (harness.state.lookup as LookupState.Complete).result.card)

        // An older revision must not replace a newer one.
        harness.viewModel.applyCorrection(delivered)
        advanceUntilIdle()
        assertSame("an older revision downgraded the displayed card", saved, (harness.state.lookup as LookupState.Complete).result.card)

        // Cancellation leaves a completed card in view, and a correction reaching it
        // afterwards is still only a projection: the history count never moves.
        harness.viewModel.cancel()
        harness.viewModel.applyCorrection(corrected(saved, "Yet another revision."))
        advanceUntilIdle()
        assertEquals(writes, harness.store.historyWrites)
    }

    /** The card the user corrects is the card on screen, and a cached snapshot is on
     *  screen beside a *failed* refresh too — which is exactly the case that sends the
     *  user to the editor, since the refresh gave them nothing new. Saving that
     *  correction replaces the snapshot and leaves the verdict the lookup reached alone:
     *  the failure is what this submission decided, and a projection is not a new
     *  decision. Nothing is written, for either collection. */
    @Test
    fun applyCorrectionUpdatesACachedCardBesideAFailedLookupAndKeepsTheFailure() = lookupTest { harness ->
        val snapshot = cachedSnapshot()
        harness.store.seed(submittedPhrase, snapshot)

        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        assertSame("the snapshot never reached the screen", snapshot, harness.state.cachedCard)
        assertEquals(LookupState.Submitting, harness.state.lookup)

        harness.client.streams.single().fail(ClientFailure.Timeout)
        advanceUntilIdle()

        assertEquals(LookupState.Failed(MobileFailure.Timeout), harness.state.lookup)
        assertSame(MobileFailure.Timeout, harness.state.failure)
        assertSame("a failed refresh keeps the snapshot beside it", snapshot, harness.state.cachedCard)

        val saved = corrected(snapshot, "The correction saved while the refresh had failed.")
        harness.viewModel.applyCorrection(saved)
        advanceUntilIdle()

        assertSame("the saved correction did not replace the displayed cached card", saved, harness.state.cachedCard)
        assertEquals(
            "a correction rewrote the verdict this lookup reached",
            LookupState.Failed(MobileFailure.Timeout),
            harness.state.lookup,
        )
        assertSame("and dropped the failure beside the corrected card", MobileFailure.Timeout, harness.state.failure)
        assertTrue("the failure keeps its explicit retry", harness.state.failure!!.retryable)
        assertFalse(harness.state.isRefreshing)
        assertEquals("a correction wrote device history", 0, harness.store.historyWrites)
        assertEquals("a correction wrote a snapshot", 0, harness.store.cacheWrites)
        assertEquals(listOf("submitting", "failed"), harness.log.stateNames())
    }

    // ---- silence: no automatic anything ------------------------------------

    /** AC17: connectivity coming back is not an event this type acts on. Nothing
     *  replays a failed, cancelled or superseded lookup; the user's next submission
     *  is the only thing that starts a request. */
    @Test
    fun connectivityRestorationStartsNoRequest() = lookupTest(connected = false) { harness ->
        val snapshot = cachedSnapshot()
        harness.store.seed(submittedPhrase, snapshot)

        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()
        assertEquals(MobileFailure.Offline, harness.state.failure)

        harness.network.set(true)
        advanceUntilIdle()

        assertEquals("the connection coming back sent a lookup", 0, harness.client.calls.size)
        assertEquals(LookupState.Failed(MobileFailure.Offline), harness.state.lookup)
        assertSame(snapshot, harness.state.cachedCard)
        assertFalse(harness.state.isRefreshing)
        assertEquals(listOf("submitting", "failed"), harness.log.stateNames())

        // And the snapshot alone is never a reason to send anything.
        harness.store.seed(replacementPhrase, snapshot)
        harness.viewModel.submit(replacementPhrase)
        advanceUntilIdle()
        assertEquals("a cache hit started a refresh of its own accord", 1, harness.client.calls.size)
    }

    /** Typing is not a lookup, and it is not a reason to throw away what the last
     *  one produced. */
    @Test
    fun setPhraseChangesTheInputFieldOnly() = lookupTest { harness ->
        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(wireEvents("generated.sse"))
        harness.client.streams.single().finish()
        advanceUntilIdle()
        val completed = harness.state

        harness.viewModel.setPhrase("а")
        advanceUntilIdle()

        assertEquals("а", harness.state.phrase)
        assertEquals("typing changed the delivery half of the screen", completed.lookup, harness.state.lookup)
        assertSame("typing discarded the snapshot", completed.cachedCard, harness.state.cachedCard)
        assertFalse(harness.state.isRefreshing)
        assertEquals("typing started a lookup", 1, harness.client.calls.size)
        assertEquals(1, harness.store.reads)
    }

    /** AC18: the log carries state names, failure tokens and outcomes — never the
     *  submitted phrase, never a card body, never a response body. A backend's own
     *  code string is response content, so it goes out as the token of the situation
     *  it was reported in, and nothing else.
     *
     *  The run below is a whole successful lookup followed by a refused one and an
     *  offline one, so the lines the assertion inspects are the lines the app would
     *  really have written. */
    @Test
    fun logsCarryStateNamesOnlyNeverThePhraseOrAResponseBody() = lookupTest { harness ->
        val generated = wireEvents("generated.sse")
        harness.viewModel.submit(submittedPhrase)
        harness.deliverAll(generated)
        harness.client.streams.single().finish()
        advanceUntilIdle()

        harness.viewModel.submit(controlCharacterPhrase)
        advanceUntilIdle()
        harness.network.set(false)
        harness.viewModel.submit(submittedPhrase)
        advanceUntilIdle()

        assertTrue("nothing was logged, so this proves nothing", harness.log.lines.isNotEmpty())
        val privateWriting = listOf(
            "МУХИ", // the submitted phrase, as typed
            "мухи", // and its normalized spelling
            "слона",
            "делать",
            "второй", // any other phrase a test has ever submitted here
            (completeCard(generated)!!.content.meaning.split(" ").take(4).joinToString(" ")), // a card body
            completeCard(generated)!!.content.targets.first().variants.first().phrase, // a variant phrase
            completeCard(generated)!!.content.targets.first().variants.first().example, // an example sentence
            completeCard(generated)!!.id, // the card's own identity
            "a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27", // the stream's request id
            "unsupported_phrase", // a backend code, which is response content
            "Provider", // an envelope message
        )
        for (line in harness.log.lines) {
            for (private in privateWriting) {
                assertFalse("log line $line leaks $private", line.contains(private, ignoreCase = true))
            }
        }
        assertTrue(
            "the log line a storage failure produced was not just a token: ${harness.log.lines}",
            harness.log.lines.filter { it.contains("failure=") }.all { it.startsWith("lookup state -> ") },
        )
    }
}
