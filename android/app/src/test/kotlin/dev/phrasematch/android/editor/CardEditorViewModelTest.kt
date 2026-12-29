package dev.phrasematch.android.editor

import dev.phrasematch.android.configuration.BackendEndpoint
import java.io.IOException
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CardOrigin
import dev.phrasematch.android.contract.CardSource
import dev.phrasematch.android.contract.CardTarget
import dev.phrasematch.android.contract.CardVariant
import dev.phrasematch.android.contract.CardWarning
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
import java.util.UUID
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// ---------------------------------------------------------------------------
// The editor harness (#84)
//
// Everything here is coroutine-controlled, exactly as the lookup harness controls
// a stream: the client parks each GET and each PUT until the test answers it, the
// store parks its write on a gate the test opens, connectivity is a flag the test
// flips, and the dirty registry records every report it is given. A conflict, a
// re-read that fails, a callback that arrives after its editor was retired — each
// is a step the test performs, never a window it hopes to hit.
//
// The harness lives in this file so the shared-vectors suite can drive the very
// same seams the behavioural tests drive.
// ---------------------------------------------------------------------------

/** The card every test edits. */
internal val editorCardId: UUID = UUID.fromString("5c1a7bd4-9e02-4f6b-8d37-2a6c0b5e1f94")

/** Another card, for the selection change that supersedes one under test. */
internal val otherCardId: UUID = UUID.fromString("8f2b6c19-4a73-4e58-b0d6-91ce27af4035")

/** The card content every editor starts from: the repository's seed fixture,
 *  decoded through the same boundary the client decodes a GET body with, so the
 *  draft the editor seeds is a document the contract actually carries. */
internal val seedContent: CardContent = WireJson.decodeContent(FixtureLoader.text("seed/dirty-laundry.json"))

/** The card with [id] at [revision] carrying [content], as a GET answer. */
internal fun editorCard(
    revision: Long,
    content: CardContent = seedContent,
    id: UUID = editorCardId,
): CardEnvelope = CardEnvelope(
    id = id.toString(),
    revision = revision,
    updatedAt = "2026-12-22T12:00:00.000Z",
    provenance = Provenance.Seed,
    content = content,
)

/** The strong ETag a card's revision belongs to. */
internal fun etagOf(card: CardEnvelope): String = "\"${card.revision}\""

/** [card] as the backend returns it after accepting an edit: later revision, the
 *  submitted content, and its own wording in the meaning so "the saved content is
 *  on screen" cannot be satisfied by the card that was there before. */
internal fun savedAs(card: CardEnvelope, revision: Long, content: CardContent): CardEnvelope = card.copy(
    revision = revision,
    updatedAt = "2026-12-23T09:15:00.000Z",
    content = content,
)

/** The writer's edit of [card]: the meaning rewritten and one English example
 *  reworded, with nothing about the list structure touched. */
internal fun editedDraft(card: CardEnvelope): CardContent = card.content.let { content ->
    content.copy(
        meaning = "${content.meaning} — the writer's correction",
        targets = content.targets.mapIndexed { index, target ->
            if (index == 1) target.copy(variants = target.variants.map { it.copy(example = "${it.example} (reworded)") }) else target
        },
    )
}

/** [card] with one warning added to the second target: the same draft the writer
 *  typed now faces a card whose warning count diverged from it. The added warning
 *  is a distinct phrase, so the diverged card is a document in its own right and
 *  the divergence is a count and not a collision. */
internal fun withDivergedStructure(card: CardEnvelope): CardEnvelope = card.copy(
    content = card.content.copy(
        targets = card.content.targets.mapIndexed { index, target ->
            if (index == 1) {
                target.copy(warnings = target.warnings + CardWarning(phrase = "to wash one's own linen", note = "A different idiom again: one's own business, cleaned in public."))
            } else {
                target
            }
        },
    ),
)

/** [content] with one English variant dropped: the draft no longer has a slot for
 *  an entry the persisted card keeps, which is the structure verdict the form
 *  cannot represent. */
internal fun withOneVariantRemoved(content: CardContent): CardContent = content.copy(
    targets = content.targets.mapIndexed { index, target ->
        if (index == 1) target.copy(variants = target.variants.drop(1)) else target
    },
)

/** One 4-byte UTF-8 character (a code point in the supplementary plane, so it is
 *  four bytes on the wire and one to the schema's length keywords) repeated [count]
 *  times. The whole-body cap is a byte verdict on fields the schema counts in code
 *  points, which is exactly the gap this character straddles. */
internal fun fatText(count: Int): String = buildString { repeat(count) { append("😀") } }

/** A content document with the card's full list structure — two targets, three
 *  ranked variants and three warnings each, four usage notes — whose every note,
 *  example and phrase is filled to [noteLength] or the phrase maximum of 160 code
 *  points with 4-byte characters.
 *
 *  Every phrase is a different one, so no duplicate or warning-collision rule is
 *  in play and the only thing that varies between two documents built this way is
 *  their length. At 400 code points per note the UTF-8 body is well above the
 *  request cap while no field is above its own limit — the shape of a correction
 *  that is too long as a whole; at 200 the same shape fits. */
internal fun wideContent(noteLength: Int): CardContent {
    val markers = listOf("a", "b", "c")
    val variants = markers.map { marker ->
        CardVariant(
            phrase = fatText(159) + marker,
            register = fatText(60),
            closenessNote = fatText(noteLength),
            example = fatText(noteLength),
        )
    }
    val warnings = listOf("d", "e", "f").map { marker ->
        CardWarning(phrase = fatText(159) + marker, note = fatText(noteLength))
    }
    return CardContent(
        source = CardSource(phrase = fatText(159) + "s", language = "ru"),
        meaning = fatText(noteLength),
        targets = listOf(
            CardTarget(language = "de", variants = variants, warnings = warnings),
            CardTarget(language = "en", variants = variants, warnings = warnings),
        ),
        usageNotes = List(4) { fatText(noteLength) },
        origin = CardOrigin(status = "unknown", note = fatText(noteLength)),
    )
}

// ---- the gated seams -------------------------------------------------------

/** One client call parked until the test answers it.
 *
 *  [await] is what the view model does; [complete] and [fail] are what the test
 *  does. An answer that arrives after the caller went away is recorded in [late]
 *  instead of dropped: the wire really did answer, and a harness that discarded
 *  the answer would be testing the fake's memory rather than the view model's
 *  guards. */
internal class Parked<T> {

    private var waiter: CancellableContinuation<T>? = null
    private var outcome: Result<T>? = null

    /** The caller's coroutine went away before the answer arrived. */
    var abandoned = false
        private set

    /** The answer the harness gave after the caller had gone. */
    var late: Result<T>? = null
        private set

    /** Whether an answer has been given at all, before or after the caller left. */
    var answered = false
        private set

    suspend fun await(): T {
        outcome?.let { return it.getOrThrow() }
        return suspendCancellableCoroutine { continuation ->
            waiter = continuation
            continuation.invokeOnCancellation {
                abandoned = true
                if (waiter === continuation) waiter = null
            }
        }
    }

    fun complete(value: T) = settle(Result.success(value))

    fun fail(error: Throwable) = settle(Result.failure(error))

    private fun settle(outcome: Result<T>) {
        answered = true
        if (abandoned) {
            late = outcome
            return
        }
        this.outcome = outcome
        val waiting = waiter
        waiter = null
        waiting?.resumeWith(outcome)
    }
}

/** One card read or save the editor performed. */
internal sealed interface ClientCall {
    data class Get(val id: UUID) : ClientCall
    data class Put(val id: UUID, val content: CardContent, val revision: Long) : ClientCall
}

/** The client half of the seam: every JSON card call is recorded and parked, in
 *  call order, until the test answers the oldest open one.
 *
 *  Both card operations return a [FetchedCard], so they share one pending queue:
 *  answering "next" answers the next call the editor actually made, which is what
 *  lets a test count the one automatic re-read a stale PUT earned without naming a
 *  call index that a different implementation order would move. */
internal class FakeEditorClient : PhraseMatchClient {

    /** Every card call, in the order the editor made them. */
    val calls = mutableListOf<ClientCall>()

    /** The parked calls in the same order, oldest first. */
    val parked = mutableListOf<Parked<FetchedCard>>()

    override fun lookup(phrase: String): Flow<LookupEvent> = flow {
        throw UnsupportedOperationException("the editor sends no lookup request")
    }

    override suspend fun history(credential: String, limit: Int, before: String?): HistoryPage =
        throw UnsupportedOperationException("the editor sends no history request")

    override suspend fun fetchCard(id: UUID): FetchedCard {
        calls += ClientCall.Get(id)
        val call = Parked<FetchedCard>()
        parked += call
        return call.await()
    }

    override suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard {
        calls += ClientCall.Put(id, content, revision)
        val call = Parked<FetchedCard>()
        parked += call
        return call.await()
    }

    /** The GETs, oldest first. */
    val gets: List<UUID> get() = calls.filterIsInstance<ClientCall.Get>().map { it.id }

    /** The PUTs, oldest first. */
    val puts: List<ClientCall.Put> get() = calls.filterIsInstance<ClientCall.Put>()

    /** The card the call at [index] was asked about, or the one it was asked to
     *  save. */
    fun callAt(index: Int): ClientCall = calls[index]

    /** Answer the oldest unanswered call with [card]. */
    fun completeNext(card: CardEnvelope) {
        val call = parked.first { !it.answered }
        call.complete(FetchedCard(card, etagOf(card)))
    }

    /** End the oldest unanswered call with [error], which is how the typed client
     *  reports a `412`, an unreachable backend or an expired deadline. */
    fun failNext(error: Throwable) {
        val call = parked.first { !it.answered }
        call.fail(error)
    }

    /** Answer every call still open with [card], for the tests that only need the
     *  editor to stop waiting. */
    fun drainRemaining(card: CardEnvelope) {
        parked.filter { !it.answered }.forEach { it.complete(FetchedCard(card, etagOf(card))) }
    }

    /** Every answer the harness gave after its caller had gone away. */
    fun lateAnswers(): List<Result<FetchedCard>> = parked.mapNotNull { it.late }
}

/** The store half of the seam.
 *
 *  It models the cache and the device history as two collections the real store
 *  keeps separate: [upsert] writes the snapshot alone — a correction is not a
 *  lookup, and a cache write on its own appends no device-history row — while
 *  [recordCompletion] is the only call that appends a row. [historyRows] therefore
 *  says how many device-history rows this scope holds no matter which method wrote
 *  them, which is what "the edit added no history" has to be measured against. */
internal class FakeEditorStore : CardStore {

    private val snapshots = mutableMapOf<String, CardEnvelope>()
    private val history = mutableListOf<DeviceHistoryEntry>()
    private val changes = MutableStateFlow(emptyMap<String, CardEnvelope>())

    /** The cards handed to [upsert], oldest first. */
    val upserts = mutableListOf<CardEnvelope>()

    /** The completions handed to [recordCompletion], oldest first. */
    val completions = mutableListOf<String>()

    /** The device-history rows this scope holds. */
    val historyRows: List<DeviceHistoryEntry> get() = history.toList()

    /** Set to make the snapshot write refuse, which is the store failing on the
     *  editor's own half of a save. */
    var upsertFailure: Throwable? = null

    /** Set to park the snapshot write until the test completes it. */
    var upsertGate: CompletableDeferred<Unit>? = null

    fun seed(card: CardEnvelope) {
        snapshots[card.id] = card
        changes.value = snapshots.toMap()
    }

    fun snapshotOf(id: UUID): CardEnvelope? = snapshots[id.toString()]

    override suspend fun card(id: UUID): CardEnvelope? = snapshots[id.toString()]

    override suspend fun card(phrase: String): CardEnvelope? =
        throw UnsupportedOperationException("the editor reads no snapshot by phrase")

    override fun observeCard(id: UUID): Flow<CardEnvelope?> = changes.map { it[id.toString()] }

    override suspend fun upsert(card: CardEnvelope) {
        upserts += card
        upsertGate?.await()
        upsertFailure?.let { throw it }
        val held = snapshots[card.id]
        if (held == null || held.revision <= card.revision) {
            snapshots[card.id] = card
            changes.value = snapshots.toMap()
        }
    }

    override suspend fun recordCompletion(card: CardEnvelope, submittedPhrase: String, completedAt: java.time.Instant) {
        completions += submittedPhrase
        history += DeviceHistoryEntry(UUID.randomUUID(), UUID.fromString(card.id), submittedPhrase, completedAt)
    }

    override fun deviceHistory(): Flow<List<DeviceHistoryEntry>> = flowOf(history.toList())

    override suspend fun mergeServerHistory(page: HistoryPage) {
        throw UnsupportedOperationException("the editor merges no history")
    }

    override fun serverHistory(): Flow<List<HistoryItem>> = flowOf(emptyList())

    override suspend fun clearAll() {
        throw UnsupportedOperationException("the editor clears no scope")
    }
}

/** The connectivity the editor is told about, which the test flips. */
internal class FakeEditorNetwork(connected: Boolean) : NetworkMonitor {
    private val state = MutableStateFlow(connected)
    override val connected: StateFlow<Boolean> = state
    fun set(connected: Boolean) {
        state.value = connected
    }
}

/** The dirty reports the editor made, in order. */
internal class FakeDirtyRegistry {
    val reports = mutableListOf<Pair<UUID, Boolean>>()

    fun record(owner: UUID, dirty: Boolean) {
        reports += owner to dirty
    }

    /** The dirty verdicts alone, oldest first. */
    fun verdicts(): List<Boolean> = reports.map { it.second }

    /** The owner every report named. */
    fun owners(): List<UUID> = reports.map { it.first }.distinct()
}

/** An editor under test: one parked client, one counted store, one connectivity
 *  flag, one dirty registry, and a collector recording every state the flow
 *  publishes.
 *
 *  The session is built over the test's own dispatcher with its job parented to the
 *  test job, so cancelling it — which is what replacing a backend does — is one line
 *  of test code, and nothing outlives the test that started it. */
internal class EditorHarness(
    testScope: TestScope,
    connected: Boolean = true,
) {
    val client = FakeEditorClient()
    val store = FakeEditorStore()
    val network = FakeEditorNetwork(connected)
    val dirty = FakeDirtyRegistry()

    val session: BackendSession = BackendSession(
        id = UUID.randomUUID(),
        endpoint = BackendEndpoint.parse("http://127.0.0.1:8080"),
        client = client,
        store = store,
        scope = CoroutineScope(testScope.coroutineContext + SupervisorJob()),
    )

    val viewModel = CardEditorViewModel(
        session = session,
        networkMonitor = network,
        reportDirtyState = dirty::record,
    )

    /** Every state the flow published, in order, including the initial one. */
    val states = mutableListOf<CardEditState>()

    init {
        testScope.backgroundScope.launch {
            viewModel.state.collect { states += it }
        }
    }

    /** The state on screen right now, read from the flow itself. */
    val state: CardEditState get() = viewModel.state.value

    /** Start the initial read of [cardId] and leave it parked, which is what makes
     *  "the answer arrives after the editor moved on" a step the test performs. */
    fun startOpen(cardId: UUID = editorCardId) {
        viewModel.open(cardId)
    }

    /** Open [cardId] and answer its read with [card], landing EDITING. */
    fun openToEditing(card: CardEnvelope = editorCard(revision = 3)): CardEnvelope {
        startOpen(card.id.let { UUID.fromString(it) })
        client.completeNext(card)
        return card
    }

    /** Type [draft] into the form. */
    fun type(draft: CardContent) {
        viewModel.updateDraft(draft)
    }

    /** Press Save. */
    fun pressSave() {
        viewModel.save()
    }

    /** Answer the parked PUT with [card]: the save was accepted. */
    fun acceptSave(card: CardEnvelope) {
        client.completeNext(card)
    }

    /** End the parked PUT with [error], which is how the typed client reports a
     *  non-conflict status, an unreachable backend or an expired deadline. */
    fun failSaveWith(error: Throwable) {
        client.failNext(error)
    }

    /** Answer the parked PUT with `412`. */
    fun rejectSaveWithConflict() {
        client.failNext(ClientFailure.Conflict)
    }

    /** Answer the parked read (the initial open, or the one automatic re-read) with
     *  [card]. */
    fun answerReadWith(card: CardEnvelope) {
        client.completeNext(card)
    }

    /** End the parked read with [error]. */
    fun failReadWith(error: Throwable) {
        client.failNext(error)
    }

    /** Retire everything this harness started: the editor's own teardown, then the
     *  session scope its work hangs off. */
    fun close() {
        viewModel.close()
        session.scope.cancel()
    }
}

/** Run [body] against an [EditorHarness] whose main dispatcher is the test
 *  dispatcher, so the editor's work runs where the test can drive it and settles
 *  before the next line of the test.
 *
 *  The collector is let attach before the body runs, so the first state an action
 *  publishes is never the one recorded in place of the one before it. */
internal fun editorTest(
    dispatcher: TestDispatcher = UnconfinedTestDispatcher(),
    connected: Boolean = true,
    body: suspend TestScope.(EditorHarness) -> Unit,
): Unit {
    Dispatchers.setMain(dispatcher)
    try {
        runTest(dispatcher) {
            val harness = EditorHarness(this, connected)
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

/** The phases a test watched the editor move through, consecutive repeats dropped —
 *  the same collapse the shared vectors use for state sequences. */
internal fun EditorHarness.phases(): List<CardEditPhase> {
    val collapsed = mutableListOf<CardEditPhase>()
    for (published in states) {
        if (collapsed.lastOrNull() != published.phase) collapsed += published.phase
    }
    return collapsed
}

/** Every validation code reported for [path], in the order the validator emitted
 *  them. */
internal fun CardEditState.codesFor(path: String): List<String> =
    validationErrors.filter { it.path == path }.map { it.code }

/** Whether [path] carries [code] among this state's validation problems. */
internal fun CardEditState.hasIssue(path: String, code: String): Boolean =
    validationErrors.any { it.path == path && it.code == code }

// ---------------------------------------------------------------------------
// The behavioural tests
// ---------------------------------------------------------------------------

class CardEditorViewModelTest {

    /**
     * AC: opening reads the card over the network and seeds the whole draft at the
     * revision that read reported.
     */
    @Test
    fun openSeedsTheFullDraftAtTheRevisionTheBackendReported() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))

        assertEquals(listOf(editorCardId), harness.client.gets)
        assertEquals(1, harness.client.calls.size)
        assertEquals(CardEditPhase.EDITING, harness.state.phase)
        assertEquals(editorCardId, harness.state.cardId)
        assertEquals(opened.content, harness.state.draft)
        assertEquals(3L, harness.state.submitRevision)
        assertNull(harness.state.persistedForReview)
        assertNull(harness.state.saved)
        assertTrue(harness.state.validationErrors.isEmpty())
        assertNull(harness.state.failure)
        assertTrue(harness.viewModel.canSubmit)
        assertTrue(harness.viewModel.canReload)
        assertTrue(harness.viewModel.structureMatchesPersisted)
        assertFalse(harness.viewModel.isDirty)
        assertEquals(listOf(CardEditPhase.IDLE, CardEditPhase.LOADING, CardEditPhase.EDITING), harness.phases())
    }

    /**
     * AC: an open on a device the monitor reports as offline never reaches a network,
     * and its retry is the open path once the device has one again.
     */
    @Test
    fun offlineOpenSendsNothingAndItsRetryIsTheOpenPath() = editorTest(connected = false) { harness ->
        harness.startOpen()
        advanceUntilIdle()

        assertTrue(harness.client.calls.isEmpty())
        assertEquals(listOf(CardEditPhase.IDLE, CardEditPhase.LOADING, CardEditPhase.LOADING_FAILED), harness.phases())
        assertEquals(CardEditPhase.LOADING_FAILED, harness.state.phase)
        assertEquals(MobileFailure.Offline, harness.state.failure)
        assertTrue(harness.state.failure!!.retryable)
        assertNull(harness.state.draft)
        assertNull(harness.state.submitRevision)
        assertFalse(harness.viewModel.canSubmit)
        assertFalse(harness.viewModel.canReload)
        assertFalse(harness.viewModel.isDirty)

        // Nothing resubmits when connectivity returns: the monitor is a state, not an
        // event, and only the writer's next action starts a request.
        harness.network.set(true)
        advanceUntilIdle()
        assertTrue(harness.client.calls.isEmpty())

        harness.viewModel.retryOpen()
        assertEquals(1, harness.client.gets.size)
        harness.answerReadWith(editorCard(revision = 3))
        assertEquals(CardEditPhase.EDITING, harness.state.phase)
        assertEquals(seedContent, harness.state.draft)
        assertEquals(3L, harness.state.submitRevision)

        // A retry asked for in EDITING is not an open retry and sends nothing.
        harness.viewModel.retryOpen()
        advanceUntilIdle()
        assertEquals(1, harness.client.gets.size)
    }

    /**
     * AC: a failed initial read is retried through the open path, never through the
     * reload path, because it has no draft to retain.
     */
    @Test
    fun failedOpenIsRetriedThroughTheOpenPathAndNotTheReloadPath() = editorTest { harness ->
        harness.startOpen()
        harness.failReadWith(ClientFailure.Unreachable)

        assertEquals(CardEditPhase.LOADING_FAILED, harness.state.phase)
        assertEquals(MobileFailure.Unreachable, harness.state.failure)
        assertTrue(harness.state.failure!!.retryable)

        // The reload path is not offered for a read that never seeded a draft.
        assertFalse(harness.viewModel.canReload)
        harness.viewModel.reloadCurrent()
        advanceUntilIdle()
        assertEquals(1, harness.client.calls.size)

        harness.viewModel.retryOpen()
        assertEquals(2, harness.client.calls.size)
        assertEquals(ClientCall.Get(editorCardId), harness.client.callAt(1))
        harness.answerReadWith(editorCard(revision = 9))
        assertEquals(CardEditPhase.EDITING, harness.state.phase)
        assertEquals(9L, harness.state.submitRevision)
        assertNull(harness.state.failure)
    }

    /**
     * AC1: a stale PUT earns exactly one automatic uncached GET and no automatic PUT,
     * and the retained draft is re-stated against the card that read found.
     */
    @Test
    fun stalePutStartsExactlyOneAutomaticGetAndNoAutomaticPut() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.pressSave()

        assertEquals(ClientCall.Put(editorCardId, edit, 3L), harness.client.puts[0])
        harness.rejectSaveWithConflict()
        assertEquals(CardEditPhase.CONFLICT, harness.state.phase)
        // The automatic half of a stale save is one GET and nothing else: the re-read is
        // already on its way, and no second PUT has been sent or even started.
        assertEquals(
            listOf(ClientCall.Get(editorCardId), ClientCall.Put(editorCardId, edit, 3L), ClientCall.Get(editorCardId)),
            harness.client.calls,
        )
        assertEquals(1, harness.client.puts.size)
        // A reload now would only cancel the automatic GET and start another.
        assertFalse(harness.viewModel.canReload)
        harness.viewModel.reloadCurrent()
        assertEquals(2, harness.client.gets.size)

        // The one automatic re-read answers with the card the stored one is at now.
        val current = editorCard(revision = 4, content = seedContent.copy(meaning = "Someone else rewrote the meaning."))
        harness.answerReadWith(current)

        assertEquals(CardEditPhase.CONFLICT, harness.state.phase)
        assertEquals(edit, harness.state.draft)
        assertEquals(current, harness.state.persistedForReview)
        assertEquals(4L, harness.state.submitRevision)
        assertTrue(harness.viewModel.structureMatchesPersisted)
        assertTrue(harness.viewModel.canSubmit)
        assertTrue(harness.viewModel.isDirty)

        // And nothing re-submits behind it: one PUT so far, two GETs — the open and the
        // automatic re-read — and nothing more once everything has settled.
        advanceUntilIdle()
        assertEquals(1, harness.client.puts.size)
        assertEquals(listOf(editorCardId, editorCardId), harness.client.gets)

        // The one explicit re-submit is the writer's act, against the fresh revision.
        harness.pressSave()
        assertEquals(ClientCall.Put(editorCardId, edit, 4L), harness.client.puts[1])
    }

    /**
     * AC2: a conflict whose re-read failed leaves the current revision unknown, which
     * blocks resubmission until a read the writer asked for answers.
     */
    @Test
    fun conflictWithAFailedRereadBlocksResubmissionUntilAReadAnswers() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.pressSave()
        harness.rejectSaveWithConflict()
        // The one automatic re-read fails, so what the backend holds now is unknown.
        harness.failReadWith(ClientFailure.Unreachable)

        assertEquals(CardEditPhase.CONFLICT, harness.state.phase)
        assertNull(harness.state.persistedForReview)
        assertEquals(3L, harness.state.submitRevision)
        assertEquals(edit, harness.state.draft)
        assertEquals(MobileFailure.Unreachable, harness.state.failure)
        assertTrue(harness.state.failure!!.retryable)
        assertFalse(harness.viewModel.canSubmit)
        assertTrue(harness.viewModel.canReload)
        assertTrue(harness.viewModel.structureMatchesPersisted)

        // Blocked: an explicit save sends nothing at all — no PUT, no fresh GET.
        harness.pressSave()
        advanceUntilIdle()
        assertEquals(1, harness.client.puts.size)
        assertEquals(2, harness.client.gets.size)

        // The way forward is the deliberate re-read; it moves the revision the save
        // carries without touching the draft.
        harness.viewModel.reloadCurrent()
        assertEquals(3, harness.client.gets.size)
        val current = editorCard(revision = 4, content = seedContent.copy(meaning = "Someone else rewrote the meaning."))
        harness.answerReadWith(current)

        assertEquals(CardEditPhase.RELOADED, harness.state.phase)
        assertEquals(current, harness.state.persistedForReview)
        assertEquals(4L, harness.state.submitRevision)
        assertEquals(edit, harness.state.draft)
        assertNull(harness.state.failure)
        assertTrue(harness.viewModel.canSubmit)

        harness.pressSave()
        assertEquals(ClientCall.Put(editorCardId, edit, 4L), harness.client.puts[1])
    }

    /**
     * AC2: a conflict whose re-read found a card with a different structure keeps the
     * draft and blocks resubmission until the draft matches the card it would replace.
     */
    @Test
    fun conflictWithADivergedStructureBlocksResubmission() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.pressSave()
        harness.rejectSaveWithConflict()

        val diverged = withDivergedStructure(editorCard(revision = 4))
        harness.answerReadWith(diverged)

        assertEquals(CardEditPhase.CONFLICT, harness.state.phase)
        assertEquals(diverged, harness.state.persistedForReview)
        assertEquals(4L, harness.state.submitRevision)
        assertEquals(edit, harness.state.draft)
        assertFalse(harness.viewModel.structureMatchesPersisted)
        assertTrue(harness.state.hasIssue("targets[1].warnings", "structure_changed"))
        assertFalse(harness.viewModel.canSubmit)
        assertTrue(harness.viewModel.canReload)

        // Blocked: the explicit save sends nothing, and no read happens on its own.
        harness.pressSave()
        advanceUntilIdle()
        assertEquals(1, harness.client.puts.size)
        assertEquals(2, harness.client.gets.size)

        // The writer reproduces the structure the re-read showed: the verdict follows
        // the card on review, and only then is the one re-submit eligible.
        val matched = editedDraft(diverged)
        harness.type(matched)
        assertTrue(harness.state.validationErrors.isEmpty())
        assertTrue(harness.viewModel.structureMatchesPersisted)
        assertTrue(harness.viewModel.canSubmit)
        assertEquals(CardEditPhase.CONFLICT, harness.state.phase)

        harness.pressSave()
        assertEquals(ClientCall.Put(editorCardId, matched, 4L), harness.client.puts[1])
    }

    /**
     * AC3: a draft these checks refuse keeps every character the writer typed, sends
     * nothing, and re-opens submission as soon as the refused field is fixed.
     */
    @Test
    fun validationRefusalPreservesTheDraftAndSendsNothing() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val refused = editedDraft(opened).copy(meaning = "   ")
        harness.type(refused)

        assertEquals(CardEditPhase.INVALID, harness.state.phase)
        assertEquals(refused, harness.state.draft)
        assertTrue(harness.state.hasIssue("meaning", "blank"))
        assertFalse(harness.viewModel.canSubmit)
        assertNull(harness.state.failure)

        harness.pressSave()
        advanceUntilIdle()
        assertEquals(1, harness.client.calls.size)
        assertEquals(CardEditPhase.INVALID, harness.state.phase)
        assertEquals(refused, harness.state.draft)

        val fixed = editedDraft(opened)
        harness.type(fixed)
        assertEquals(CardEditPhase.EDITING, harness.state.phase)
        assertTrue(harness.state.validationErrors.isEmpty())
        assertTrue(harness.viewModel.canSubmit)

        harness.pressSave()
        harness.acceptSave(savedAs(opened, revision = 4, content = fixed))
        assertEquals(CardEditPhase.SAVED, harness.state.phase)
        assertEquals(1, harness.client.puts.size)
        assertEquals(ClientCall.Put(editorCardId, fixed, 3L), harness.client.puts[0])
    }

    /**
     * AC3: a save that failed at the transport keeps the draft and the revision it
     * submitted against, so the writer's own retry repeats exactly that request.
     */
    @Test
    fun transportFailurePreservesDraftAndRevisionForOneExplicitRetry() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.pressSave()
        harness.failSaveWith(ClientFailure.Timeout)

        assertEquals(CardEditPhase.FAILED, harness.state.phase)
        assertEquals(MobileFailure.Timeout, harness.state.failure)
        assertTrue(harness.state.failure!!.retryable)
        assertEquals(edit, harness.state.draft)
        assertEquals(3L, harness.state.submitRevision)
        assertTrue(harness.viewModel.canSubmit)
        assertTrue(harness.viewModel.canReload)
        assertTrue(harness.viewModel.isDirty)

        // Nothing retried by itself while the failure was being reported.
        advanceUntilIdle()
        assertEquals(1, harness.client.puts.size)

        harness.pressSave()
        assertEquals(ClientCall.Put(editorCardId, edit, 3L), harness.client.puts[1])
        harness.acceptSave(savedAs(opened, revision = 4, content = edit))
        assertEquals(CardEditPhase.SAVED, harness.state.phase)
        assertFalse(harness.viewModel.isDirty)
    }

    /**
     * AC3: the 32 KiB UTF-8 cap on a PUT body is enforced here, before the request, as
     * a `payload_too_large` verdict on the body — the draft survives it, nothing is
     * sent, and shortening a note is what makes the save eligible again.
     */
    @Test
    fun aBodyAboveThePutCapIsRefusedLocallyAndAShortherBodyIsSent() = editorTest { harness ->
        val overCap = wideContent(noteLength = 400)
        val insideCap = wideContent(noteLength = 200)
        assertTrue(WireJson.encodeContent(overCap).size > MAX_PUT_BODY_BYTES)
        assertTrue(WireJson.encodeContent(insideCap).size <= MAX_PUT_BODY_BYTES)

        val opened = harness.openToEditing(editorCard(revision = 3, content = insideCap))
        assertTrue(harness.state.validationErrors.isEmpty())
        assertTrue(harness.viewModel.canSubmit)

        // Every field of `overCap` is still within its own limit: only the whole body is
        // not, and the editor is the layer that owns that verdict.
        harness.type(overCap)
        assertEquals(CardEditPhase.INVALID, harness.state.phase)
        assertEquals(listOf(PATH_BODY to CODE_PAYLOAD_TOO_LARGE), harness.state.validationErrors.map { it.path to it.code })
        assertEquals(overCap, harness.state.draft)
        assertTrue(harness.viewModel.structureMatchesPersisted)
        assertFalse(harness.viewModel.canSubmit)

        harness.pressSave()
        advanceUntilIdle()
        assertEquals(1, harness.client.calls.size)
        assertEquals(overCap, harness.state.draft)

        harness.type(insideCap)
        assertEquals(CardEditPhase.EDITING, harness.state.phase)
        assertTrue(harness.viewModel.canSubmit)

        harness.pressSave()
        assertEquals(ClientCall.Put(editorCardId, insideCap, 3L), harness.client.puts[0])
        harness.acceptSave(savedAs(opened, revision = 4, content = insideCap))
        assertEquals(CardEditPhase.SAVED, harness.state.phase)
    }

    /**
     * AC4: an accepted edit writes the stored card into this scope's cache and adds no
     * device-history row — a correction is a second look at the card, not a second
     * lookup — and the editor adopts the card the backend returned.
     */
    @Test
    fun successfulSaveUpsertsTheSnapshotAndWritesNoDeviceHistory() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        harness.store.seed(opened)
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.pressSave()

        val returned = savedAs(opened, revision = 4, content = edit.copy(meaning = "${edit.meaning} | as stored"))
        harness.acceptSave(returned)

        assertEquals(listOf(returned), harness.store.upserts)
        assertEquals(returned, harness.store.snapshotOf(editorCardId))
        assertTrue(harness.store.completions.isEmpty())
        assertTrue(harness.store.historyRows.isEmpty())

        assertEquals(CardEditPhase.SAVED, harness.state.phase)
        assertEquals(returned.content, harness.state.draft)
        assertEquals(4L, harness.state.submitRevision)
        assertEquals(FetchedCard(returned, "\"4\""), harness.state.saved)
        assertNull(harness.state.persistedForReview)
        assertNull(harness.state.failure)
        assertFalse(harness.viewModel.isDirty)
        assertTrue(harness.viewModel.canSubmit)
        assertEquals(1, harness.client.gets.size)
        assertEquals(1, harness.client.puts.size)
    }

    /**
     * AC4: a snapshot write that refuses takes nothing back from an accepted save. The
     * stored card is adopted and the device says beside it that its own copy did not
     * land.
     */
    @Test
    fun aRefusedSnapshotWriteIsReportedBesideTheSavedCard() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.store.upsertFailure = IOException("the disk refused the write")
        harness.pressSave()

        val returned = savedAs(opened, revision = 4, content = edit)
        harness.acceptSave(returned)

        assertEquals(CardEditPhase.SAVED, harness.state.phase)
        assertEquals(MobileFailure.Storage, harness.state.failure)
        assertTrue(harness.state.failure!!.retryable)
        assertEquals(returned.content, harness.state.draft)
        assertEquals(4L, harness.state.submitRevision)
        assertFalse(harness.viewModel.isDirty)
        assertTrue(harness.viewModel.canSubmit)
    }

    /**
     * AC4: the save reached the backend, so closing the editor while the snapshot
     * write is still running does not lose the snapshot.
     */
    @Test
    fun aSnapshotWriteSurvivesTheEditorBeingCancelled() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)
        val gate = CompletableDeferred<Unit>()
        harness.store.upsertGate = gate
        harness.pressSave()
        val returned = savedAs(opened, revision = 4, content = edit)
        harness.acceptSave(returned)

        harness.viewModel.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(returned, harness.store.snapshotOf(editorCardId))
        assertEquals(CardEditPhase.IDLE, harness.state.phase)
    }

    /** Typing after a save reopens the editor; the saved content itself does not. */
    @Test
    fun editingAfterASaveLeavesTheSavedPhase() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.pressSave()
        harness.acceptSave(savedAs(opened, revision = 4, content = edit))

        harness.type(edit)
        assertEquals(CardEditPhase.SAVED, harness.state.phase)

        harness.type(edit.copy(meaning = "${edit.meaning} | more"))
        assertEquals(CardEditPhase.EDITING, harness.state.phase)

        harness.pressSave()
        harness.acceptSave(savedAs(opened, revision = 5, content = edit))
        harness.type(edit.copy(meaning = "   "))
        assertEquals(CardEditPhase.INVALID, harness.state.phase)
    }

    /** A retired session runs no job, so no action may leave the editor waiting. */
    @Test
    fun actionsOnARetiredSessionLeaveTheEditorWhereItWas() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        harness.type(editedDraft(opened))
        harness.session.scope.cancel()

        harness.pressSave()
        harness.viewModel.reloadCurrent()
        harness.startOpen(otherCardId)

        assertEquals(CardEditPhase.EDITING, harness.state.phase)
        assertEquals(editorCardId, harness.state.cardId)
        assertEquals(1, harness.client.calls.size)
    }

    /**
     * The editor registers its dirty state with the session owner under one identity:
     * clean after a read, dirty on the first change, clean when the save lands, and
     * unregistered when it closes — including a close with unsaved work.
     */
    @Test
    fun dirtyStateIsRegisteredWithTheSessionOwnerAndClearedOnClose() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        assertTrue(harness.dirty.reports.isEmpty())

        val edit = editedDraft(opened)
        harness.type(edit)
        assertTrue(harness.viewModel.isDirty)
        assertEquals(listOf(true), harness.dirty.verdicts())
        assertEquals(listOf(harness.viewModel.editorId), harness.dirty.owners())

        // The backend answers with its own wording of the content, and adopting it is
        // what makes the editor clean: the writer's text is now what is stored.
        val returned = savedAs(opened, revision = 4, content = edit.copy(meaning = "${edit.meaning} | as stored"))
        harness.pressSave()
        harness.acceptSave(returned)
        assertFalse(harness.viewModel.isDirty)
        assertEquals(listOf(true, false), harness.dirty.verdicts())

        // The text the writer submitted is not what the backend holds, so putting it
        // back into the field is unsaved work again; the stored content is not.
        harness.type(edit)
        assertTrue(harness.viewModel.isDirty)
        assertEquals(listOf(true, false, true), harness.dirty.verdicts())

        harness.type(returned.content)
        assertFalse(harness.viewModel.isDirty)
        assertEquals(listOf(true, false, true, false), harness.dirty.verdicts())

        // Closing drops the registration: an editor that is gone holds no unsaved work.
        harness.viewModel.close()
        assertEquals(listOf(true, false, true, false), harness.dirty.verdicts())
        assertEquals(listOf(harness.viewModel.editorId), harness.dirty.owners())
    }

    /**
     * AC5: a read that was superseded by a selection change cannot paint the editor it
     * was retired for.
     */
    @Test
    fun aSupersededReadLandsNowhere() = editorTest { harness ->
        harness.startOpen(editorCardId)
        harness.startOpen(otherCardId)

        // The retired read answers first, with the card it was asked about.
        harness.answerReadWith(editorCard(revision = 5))
        assertEquals(otherCardId, harness.state.cardId)
        assertEquals(CardEditPhase.LOADING, harness.state.phase)
        assertNull(harness.state.draft)
        assertEquals(1, harness.client.lateAnswers().size)

        harness.answerReadWith(editorCard(revision = 7, id = otherCardId))
        assertEquals(otherCardId, harness.state.cardId)
        assertEquals(CardEditPhase.EDITING, harness.state.phase)
        assertEquals(7L, harness.state.submitRevision)
        assertFalse(harness.viewModel.isDirty)
        assertEquals(listOf(editorCardId, otherCardId), harness.client.gets)
        assertEquals(
            listOf(CardEditPhase.IDLE, CardEditPhase.LOADING, CardEditPhase.EDITING),
            harness.phases(),
        )
    }

    /**
     * AC5: cancelling the editor retires the save in flight — its answer arrives too
     * late to paint anything, and because the exchange itself was cancelled the
     * snapshot it would have written is not written either.
     */
    @Test
    fun aCancelledSaveCannotPaintTheEditor() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.pressSave()
        assertEquals(CardEditPhase.SAVING, harness.state.phase)

        harness.viewModel.cancel()
        assertEquals(CardEditPhase.IDLE, harness.state.phase)
        assertNull(harness.state.cardId)
        assertNull(harness.state.draft)
        assertFalse(harness.viewModel.isDirty)

        harness.acceptSave(savedAs(opened, revision = 4, content = edit))
        advanceUntilIdle()

        assertEquals(CardEditPhase.IDLE, harness.state.phase)
        assertTrue(harness.store.upserts.isEmpty())
        assertTrue(harness.store.historyRows.isEmpty())
        assertEquals(1, harness.client.puts.size)
        assertEquals(
            listOf(CardEditPhase.IDLE, CardEditPhase.LOADING, CardEditPhase.EDITING, CardEditPhase.SAVING, CardEditPhase.IDLE),
            harness.phases(),
        )
    }

    /**
     * AC5: replacing the backend cancels the session's scope, and a read that was in
     * flight against the old session cannot reach the editor afterwards.
     */
    @Test
    fun aReadOpenOnARetiredSessionLandsNowhere() = editorTest { harness ->
        harness.startOpen(editorCardId)
        harness.session.scope.cancel()

        harness.answerReadWith(editorCard(revision = 3))
        advanceUntilIdle()

        assertEquals(CardEditPhase.LOADING, harness.state.phase)
        assertNull(harness.state.draft)
        assertNull(harness.state.submitRevision)
        assertTrue(harness.client.lateAnswers().isNotEmpty())

        // The retired session starts nothing new either.
        harness.viewModel.retryOpen()
        advanceUntilIdle()
        assertEquals(1, harness.client.calls.size)
    }

    /**
     * A deliberate reload reads the current card and moves the revision the next save
     * carries, while leaving the draft exactly as the writer left it.
     */
    @Test
    fun reloadCurrentReadsTheCardWithoutTouchingTheDraft() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)

        harness.viewModel.reloadCurrent()
        assertEquals(CardEditPhase.LOADING, harness.state.phase)
        assertEquals(edit, harness.state.draft)
        assertEquals(2, harness.client.calls.size)
        assertEquals(ClientCall.Get(editorCardId), harness.client.callAt(1))

        // A reload asked for while a read is in flight sends nothing.
        harness.viewModel.reloadCurrent()
        advanceUntilIdle()
        assertEquals(2, harness.client.calls.size)

        val current = editorCard(revision = 5, content = seedContent.copy(meaning = "Someone else's rewrite."))
        harness.answerReadWith(current)

        assertEquals(CardEditPhase.RELOADED, harness.state.phase)
        assertEquals(current, harness.state.persistedForReview)
        assertEquals(5L, harness.state.submitRevision)
        assertEquals(edit, harness.state.draft)
        assertTrue(harness.viewModel.isDirty)
        assertTrue(harness.viewModel.canSubmit)

        harness.pressSave()
        assertEquals(ClientCall.Put(editorCardId, edit, 5L), harness.client.puts[0])
    }

    /**
     * A failed deliberate reload keeps the draft, says which read failed, and stays on
     * the reload path so the writer can ask again.
     */
    @Test
    fun reloadFailureKeepsTheDraftAndRetriesThroughTheSamePath() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val edit = editedDraft(opened)
        harness.type(edit)

        harness.viewModel.reloadCurrent()
        harness.failReadWith(ClientFailure.Timeout)

        assertEquals(CardEditPhase.RELOAD_FAILED, harness.state.phase)
        assertEquals(MobileFailure.Timeout, harness.state.failure)
        assertEquals(edit, harness.state.draft)
        assertEquals(3L, harness.state.submitRevision)
        assertFalse(harness.viewModel.canSubmit)
        assertTrue(harness.viewModel.canReload)
        assertTrue(harness.viewModel.isDirty)

        harness.viewModel.reloadCurrent()
        assertEquals(3, harness.client.gets.size)
        val current = editorCard(revision = 6)
        harness.answerReadWith(current)
        assertEquals(CardEditPhase.RELOADED, harness.state.phase)
        assertEquals(6L, harness.state.submitRevision)
        assertNull(harness.state.failure)
        assertTrue(harness.viewModel.canSubmit)
    }

    /**
     * The list structure is compared against the card the first save would replace too,
     * not only against a re-read card: an entry the form cannot show is reported instead
     * of silently PUT away.
     */
    @Test
    fun anEditThatChangesTheListStructureBlocksTheFirstSave() = editorTest { harness ->
        val opened = harness.openToEditing(editorCard(revision = 3))
        val trimmed = withOneVariantRemoved(opened.content)
        harness.type(trimmed)

        assertEquals(CardEditPhase.INVALID, harness.state.phase)
        assertEquals(trimmed, harness.state.draft)
        assertTrue(harness.state.hasIssue("targets[1].variants", "structure_changed"))
        assertFalse(harness.viewModel.structureMatchesPersisted)
        assertFalse(harness.viewModel.canSubmit)

        harness.pressSave()
        advanceUntilIdle()
        assertEquals(1, harness.client.calls.size)
        assertTrue(harness.client.calls.first() is ClientCall.Get)

        // A reload shows the entry the draft dropped; matching the structure again opens
        // submission, because the comparison is against the card on review.
        harness.viewModel.reloadCurrent()
        harness.answerReadWith(opened.copy(revision = 4))
        assertEquals(CardEditPhase.RELOADED, harness.state.phase)
        assertFalse(harness.viewModel.canSubmit)

        harness.type(opened.content.copy(meaning = "${opened.content.meaning} | kept both variants"))
        assertTrue(harness.state.validationErrors.isEmpty())
        assertTrue(harness.viewModel.canSubmit)
    }

    /**
     * The source travels verbatim: a canonically equivalent spelling of the stored
     * source — which the shared normalization would accept as the same phrase — is
     * refused, because the card is filed under the source it was written with.
     */
    @Test
    fun aCanonicallyEquivalentSourceRewriteIsRefused() = editorTest { harness ->
        val storedSource = CardSource(phrase = "копаться в грязное бельё", language = "ru")
        val opened = harness.openToEditing(editorCard(revision = 3, content = seedContent.copy(source = storedSource)))

        // The draft's spelling decomposes the stored ё into е + COMBINING DIAERESIS: one
        // NFC step apart, which is why normalization alone could not refuse it.
        val equivalent = storedSource.phrase.dropLast(1) + "е\u0308"
        assertEquals(storedSource.phrase, PhraseKey.normalize(equivalent))
        assertFalse(equivalent == storedSource.phrase)

        val draft = editedDraft(opened).copy(source = CardSource(equivalent, "ru"))
        harness.type(draft)

        assertEquals(CardEditPhase.INVALID, harness.state.phase)
        assertEquals(draft, harness.state.draft)
        assertTrue(harness.state.hasIssue("source.phrase", "source_changed"))
        assertFalse(harness.viewModel.canSubmit)

        harness.pressSave()
        advanceUntilIdle()
        assertEquals(1, harness.client.calls.size)
    }

}
