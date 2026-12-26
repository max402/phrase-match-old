package dev.phrasematch.android.editor

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextClearance
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.app.AppContainer
import dev.phrasematch.android.app.AppNavigation
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.configuration.NetworkPolicy
import dev.phrasematch.android.configuration.SettingsStore
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CardOrigin
import dev.phrasematch.android.contract.CardSource
import dev.phrasematch.android.contract.CardTarget
import dev.phrasematch.android.contract.CardVariant
import dev.phrasematch.android.contract.CardWarning
import dev.phrasematch.android.contract.CompleteEvent
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.fixture.FixtureBackend
import dev.phrasematch.android.fixture.TestAppContainer
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.FetchedCard
import dev.phrasematch.android.network.PhraseMatchClient
import dev.phrasematch.android.persistence.CardStore
import dev.phrasematch.android.persistence.DeviceHistoryEntry
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-128 on device: the rendered card-correction editor and its navigation.
 *
 * The state-renderer tests drive [CardEditorScreen] with a real
 * [CardEditorViewModel] over a gated fake client, a counting fake store and a
 * connectivity flag — every rendering rule (loading, retry-open, the ready
 * form with both targets and every approved editable field bound, the draft's
 * validation verdicts, saving, the conflict comparison that distinguishes the
 * draft from the persisted values, and the discard confirmation that retains
 * the draft on cancel) is asserted there against the very operations the
 * screen wires to the ViewModel.
 *
 * The end-to-end tests launch the real [MainActivity] over a
 * [TestAppContainer] pointed at the [FixtureBackend], so the real navigation
 * host is what runs: a completed lookup's Edit action and an opened history
 * card's Edit action each open the real editor on the card's own UUID, and
 * the editor renders both targets under an English-only visibility while the
 * lookup result itself shows the English target only.
 *
 * Acceptance criteria:
 * - AC1  lookup and history open the selected card's editor;
 * - AC2  both targets and all approved editable fields appear;
 * - AC3  the conflict display distinguishes the draft from persisted values;
 * - AC4  cancelling the discard retains the draft.
 */
@RunWith(AndroidJUnit4::class)
class CardEditorScreenTest {

    // One Compose rule for the whole class: the state-renderer tests set
    // content on it directly, and the end-to-end tests launch MainActivity
    // through an ActivityScenario whose compose root this rule's registry
    // picks up like any other window.
    @get:Rule
    val composeRule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val backends = mutableListOf<FixtureBackend>()
    private val containers = mutableListOf<TestAppContainer>()
    private val scenarios = mutableListOf<ActivityScenario<MainActivity>>()
    private val databaseNames = mutableListOf<String>()

    // The renderer harness's resources, ended in tearDown: the fake sessions'
    // scopes and the ViewModels parked on them.
    private val scopes = mutableListOf<CoroutineScope>()
    private val viewModels = mutableListOf<CardEditorViewModel>()

    @After
    fun tearDown() {
        // Scenarios first (their activities read the container), then the
        // containers (their database must close before its file goes), then
        // the servers — whose close reports an unclaimed unexpected route,
        // a failure the test must not swallow. The renderer's own ViewModels
        // come last: they hold nothing the scenarios read.
        scenarios.forEach { runCatching { it.close() } }
        scenarios.clear()
        val closed = containers.map { runCatching { it.close() } } +
            backends.map { runCatching { it.close() } }
        containers.clear()
        backends.clear()
        databaseNames.forEach { name ->
            runCatching { instrumentation.targetContext.getDatabasePath(name).delete() }
        }
        databaseNames.clear()
        viewModels.forEach { vm -> runCatching { vm.close() } }
        viewModels.clear()
        scopes.forEach { scope -> runCatching { scope.cancel() } }
        scopes.clear()
        closed.filter { it.isFailure }.forEach { throw it.exceptionOrNull()!! }
    }

    // ---- Fixtures and launch helpers (end-to-end) -------------------------------

    private fun startFixture(): Pair<FixtureBackend, TestAppContainer> {
        val backend = FixtureBackend(instrumentation.context.assets)
        val url = backend.start()
        backends += backend
        val name = "card-editor-screen-test-${UUID.randomUUID()}"
        databaseNames += name
        val container = TestAppContainer(
            databaseName = name,
            endpoint = BackendEndpoint.parse(url.toString()),
            initiallyOffline = false,
        )
        containers += container
        return backend to container
    }

    /** Launch the real activity over the installed container and wait for
     *  its lookup input. */
    private fun launchApp(): ActivityScenario<MainActivity> {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenarios += scenario
        composeRule.waitUntil(10_000) { exists("lookup.input") }
        return scenario
    }

    private fun exists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun awaitRequest(backend: FixtureBackend) {
        composeRule.waitUntil(10_000) { backend.requestCount >= 1 }
    }

    private fun typePhrase(phrase: String) {
        composeRule.onNodeWithTag("lookup.input").performTextInput(phrase)
    }

    /** The visible texts of every node carrying [tag], in traversal order. */
    private fun taggedTexts(tag: String): List<String> =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        }

    /** Presses the control tagged [tag] through its OnClick semantics action:
     *  the form is taller than the screen, so a touch that could land below
     *  the fold is the trap #82's round settled. */
    private fun pressTag(tag: String) {
        composeRule.onNodeWithTag(tag)
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    /** Asserts the form field tagged [tag] holds exactly [expected]: the
     *  field's own editable text — a text field's merged `Text` semantics
     *  carries the field's label, not its value, so `assertTextEquals` on a
     *  field compares the wrong string. */
    private fun assertFieldText(tag: String, expected: String) {
        val nodes = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes()
        assertEquals("expected exactly one field tagged $tag", 1, nodes.size)
        assertEquals(
            "the field tagged $tag holds unexpected text",
            expected,
            nodes[0].config.getOrNull(SemanticsProperties.EditableText)?.text,
        )
    }

    /** The texts of every rendered card-meaning node, in traversal order. The
     *  comparison sections are the only `CardDetail` renderers in these
     *  tests, so each entry is what its section holds. */
    private fun comparedMeanings(): List<String> =
        composeRule.onAllNodesWithTag("card.meaning").fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        }

    // ---- The renderer harness's fakes ------------------------------------------

    /** One card read or save parked until the test answers it. */
    internal class Gate {
        val deferred = CompletableDeferred<FetchedCard>()
        var answered = false
    }

    /** The client half of the seam: every card call parks until the test
     *  answers the oldest open one, exactly as the ViewModel's own test
     *  harness does — a conflict, a re-read and a save are steps the test
     *  performs, never a window it hopes to hit. */
    internal class GatedClient : PhraseMatchClient {

        private val lock = Any()
        private val pending = ArrayDeque<Gate>()

        val gets = mutableListOf<UUID>()
        val puts = mutableListOf<PutCall>()

        data class PutCall(val id: UUID, val content: CardContent, val revision: Long)

        override fun lookup(phrase: String): Flow<LookupEvent> =
            throw UnsupportedOperationException("the editor sends no lookup request")

        override suspend fun history(limit: Int, before: String?): HistoryPage =
            throw UnsupportedOperationException("the editor sends no history request")

        override suspend fun fetchCard(id: UUID): FetchedCard {
            val gate = Gate()
            synchronized(lock) { gets += id; pending.addLast(gate) }
            return gate.deferred.await()
        }

        override suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard {
            val gate = Gate()
            synchronized(lock) { puts += PutCall(id, content, revision); pending.addLast(gate) }
            return gate.deferred.await()
        }

        /** Answer the oldest unanswered call with [card]. */
        fun answerNext(card: CardEnvelope) {
            val gate = synchronized(lock) {
                assertTrue("no call is open to answer", pending.firstOrNull { !it.answered } != null)
                pending.first { !it.answered }.also { it.answered = true }
            }
            gate.deferred.complete(FetchedCard(card, "\"${card.revision}\""))
        }

        /** End the oldest unanswered call with [error]. */
        fun failNext(error: Throwable) {
            val gate = synchronized(lock) {
                pending.first { !it.answered }.also { it.answered = true }
            }
            gate.deferred.completeExceptionally(error)
        }

        val openCalls: Int get() = synchronized(lock) { pending.count { !it.answered } }
        val callCount: Int get() = synchronized(lock) { gets.size + puts.size }
    }

    /** The store half of the seam: a counting snapshot cache. */
    internal open class RecordingStore : CardStore {

        private val snapshots = mutableMapOf<String, CardEnvelope>()

        /** The cards handed to [upsert], oldest first. */
        val upserts = mutableListOf<CardEnvelope>()

        override suspend fun card(id: UUID): CardEnvelope? = snapshots[id.toString()]

        override suspend fun card(phrase: String): CardEnvelope? =
            throw UnsupportedOperationException("the editor reads no snapshot by phrase")

        override fun observeCard(id: UUID): Flow<CardEnvelope?> = flowOf(snapshots[id.toString()])

        override suspend fun upsert(card: CardEnvelope) {
            upserts += card
            snapshots[card.id] = card
        }

        override suspend fun recordCompletion(
            card: CardEnvelope,
            submittedPhrase: String,
            completedAt: Instant,
        ) = throw UnsupportedOperationException("the editor records no completion")

        override fun deviceHistory(): Flow<List<DeviceHistoryEntry>> = flowOf(emptyList())

        override suspend fun mergeServerHistory(page: HistoryPage) {
            throw UnsupportedOperationException("the editor merges no history")
        }

        override fun serverHistory(): Flow<List<HistoryItem>> = flowOf(emptyList())

        override suspend fun clearAll() {
            throw UnsupportedOperationException("the editor clears no scope")
        }
    }

    /** The connectivity the editor is told about. */
    internal class FixedNetwork(private val online: Boolean) : NetworkMonitor {
        private val state = MutableStateFlow(online)
        override val connected: StateFlow<Boolean> = state.asStateFlow()
    }

    /** The callback counters the renderer tests assert against. */
    internal class Callbacks {
        val backs = AtomicInteger()
        val saved = CopyOnWriteArrayList<CardEnvelope>()
    }

    /** Build one editor over fresh fakes: a gated client, a counting store,
     *  an online monitor and a session whose scope this test owns. */
    internal class RendererHarness {
        val client = GatedClient()
        val store = RecordingStore()
        val callbacks = Callbacks()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val viewModel = CardEditorViewModel(
            session = BackendSession(
                id = UUID.randomUUID(),
                endpoint = BackendEndpoint.parse("http://127.0.0.1:8080"),
                client = client,
                store = store,
                scope = scope,
            ),
            networkMonitor = FixedNetwork(online = true),
        )
    }

    private fun newHarness(): RendererHarness = RendererHarness().also {
        scopes += it.scope
        viewModels += it.viewModel
    }

    /** Render [CardEditorScreen] over a real ViewModel, counting the back
     *  navigations and collecting the dispatched saved snapshots. */
    private fun showEditor(harness: RendererHarness) {
        composeRule.setContent {
            CardEditorScreen(
                viewModel = harness.viewModel,
                onBack = { harness.callbacks.backs.incrementAndGet() },
                onSaved = { envelope -> harness.callbacks.saved += envelope },
            )
        }
    }

    /** Start the open and answer its read with [card], landing EDITING. */
    private fun openToEditing(harness: RendererHarness, card: CardEnvelope) {
        showEditor(harness)
        harness.viewModel.open(UUID.fromString(card.id))
        composeRule.waitUntil(10_000) { harness.client.callCount == 1 }
        harness.client.answerNext(card)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.EDITING
        }
        composeRule.waitUntil(10_000) { exists("editor.meaning") }
    }

    // ---- AC2: the ready form binds every approved field, both targets ------------

    @Test
    fun theReadyFormShowsBothTargetsAndEveryApprovedEditableField() {
        val harness = newHarness()
        val card = testCard()
        openToEditing(harness, card)

        // The source is readonly: rendered as text, carrying no editable text.
        composeRule.onNodeWithTag("editor.source.phrase").assertTextEquals(SOURCE_PHRASE)
        composeRule.onAllNodesWithTag("editor.source.phrase")
            .fetchSemanticsNodes()
            .forEach { node ->
                assertTrue(
                    "the source renders an editable field",
                    node.config.getOrNull(SemanticsProperties.EditableText) == null,
                )
            }

        // The meaning and both targets render whatever the app's visibility
        // is: the editor is bound to the whole card, so both targets are on
        // screen side by side, in their array order.
        assertFieldText("editor.meaning", MEANING)
        composeRule.waitUntil(10_000) { taggedTexts("editor.target.heading").size == 2 }
        assertEquals(listOf("German", "English"), taggedTexts("editor.target.heading"))

        // Every existing variant's four fields, in the second target too.
        assertFieldText("editor.variant.1.0.phrase", "dig into someone's dirty laundry")
        assertFieldText("editor.variant.1.0.register", "idiomatic")
        assertFieldText("editor.variant.1.0.closeness", "Exact English counterpart.")
        assertFieldText("editor.variant.1.0.example", "An English example sentence.")
        assertFieldText("editor.variant.1.1.phrase", "to dig up dirt on someone")
        assertFieldText("editor.variant.0.0.phrase", "in fremder schmutziger Wäsche wühlen")

        // The existing warning's phrase and note.
        assertFieldText("editor.warning.1.0.phrase", "to air one's dirty laundry")
        assertFieldText(
            "editor.warning.1.0.note",
            "Airing means making it public, by the owners themselves.",
        )

        // The existing usage notes and the origin's status and note.
        assertFieldText("editor.usageNote.0", "The Russian verb stresses repeated, fiddling digging.")
        assertFieldText("editor.origin.status", "unknown")
        assertFieldText("editor.origin.note", "No origin asserted.")

        // The card is valid and its structure matches: the ViewModel's own
        // flags enable both controls.
        composeRule.onNodeWithTag("editor.save").assertIsEnabled()
        composeRule.onNodeWithTag("editor.reload").assertIsEnabled()
    }

    @Test
    fun typingIntoAFieldEditsTheDraftThroughTheViewModel() {
        val harness = newHarness()
        openToEditing(harness, testCard())

        // The writer's edit reaches the ViewModel as a whole-content edit.
        val meaning = composeRule.onNodeWithTag("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        meaning.performTextInput(EDITED_MEANING)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.draft?.meaning == EDITED_MEANING
        }
        assertFieldText("editor.meaning", EDITED_MEANING)
        // An edit that keeps the card valid keeps Save enabled.
        composeRule.onNodeWithTag("editor.save").assertIsEnabled()
    }

    // ---- The validation state ----------------------------------------------------

    @Test
    fun aBlankMeaningIsRefusedOnScreenAndSaveStaysDisabledUntilItIsFixed() {
        val harness = newHarness()
        openToEditing(harness, testCard())

        val meaning = composeRule.onNodeWithTag("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.INVALID
        }

        // The draft's own verdict is on screen, and nothing was sent.
        composeRule.onNodeWithTag("editor.validation").assertExists()
        composeRule.onNodeWithTag("editor.validation.issue.0").assertExists()
        composeRule.onNodeWithTag("editor.save").assertIsNotEnabled()
        assertEquals(1, harness.client.callCount)

        // Fixing the draft re-states the verdict and re-enables Save.
        meaning.performTextInput(MEANING)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.EDITING
        }
        composeRule.onNodeWithTag("editor.validation").assertDoesNotExist()
        composeRule.onNodeWithTag("editor.save").assertIsEnabled()
    }

    // ---- The loading and retry-open states ---------------------------------------

    @Test
    fun theFailedOpenSaysSoAndItsRetryReopensTheEditor() {
        val harness = newHarness()
        showEditor(harness)

        // The initial open, in flight: nothing to bind yet.
        harness.viewModel.open(UUID.fromString(CARD_ID_STR))
        composeRule.waitUntil(10_000) { harness.client.callCount == 1 }
        composeRule.onNodeWithTag("editor.loading").assertExists()

        // The open failed: the failure is the whole screen, and its retry is
        // the open path again — a second read, not a save.
        harness.client.failNext(ClientFailure.Unreachable)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.LOADING_FAILED
        }
        composeRule.onNodeWithTag("failure.message").assertExists()
        composeRule.onNodeWithTag("editor.meaning").assertDoesNotExist()

        pressTag("lookup.retry")
        composeRule.waitUntil(10_000) { harness.client.callCount == 2 }
        composeRule.onNodeWithTag("editor.loading").assertExists()

        harness.client.answerNext(testCard(revision = 7))
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.EDITING
        }
        // The retried open seeds the draft at the revision it read.
        assertEquals(7L, harness.viewModel.state.value.submitRevision)
        assertFieldText("editor.meaning", MEANING)
    }

    // ---- The saving state and the saved dispatch ----------------------------------

    @Test
    fun savingShowsProgressAndADispatchedSavedSnapshot() {
        val harness = newHarness()
        openToEditing(harness, testCard())

        pressTag("editor.save")
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.SAVING
        }
        composeRule.onNodeWithTag("editor.saving").assertExists()
        composeRule.onNodeWithTag("editor.save").assertIsNotEnabled()
        assertEquals(1, harness.client.puts.size)

        // The stored card lands: the snapshot is dispatched once, and the
        // device store already holds it — which is what lookup's stored hits
        // and the history read from.
        val stored = testCard(revision = 2, meaning = EDITED_MEANING)
        harness.client.answerNext(stored)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.SAVED
        }
        composeRule.waitUntil(10_000) { harness.callbacks.saved.size == 1 }
        assertEquals(listOf(stored), harness.callbacks.saved.toList())
        assertEquals(listOf(stored), harness.store.upserts.toList())
    }

    // ---- AC3 + draft retention + disabled Save after a conflict -------------------

    @Test
    fun aConflictKeepsTheDraftOnScreenAndDisablesSaveBesideTheComparison() {
        val harness = newHarness()
        val opened = testCard(revision = 1)
        openToEditing(harness, opened)

        // The writer's correction, typed into the form.
        val meaning = composeRule.onNodeWithTag("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        meaning.performTextInput(EDITED_MEANING)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.draft?.meaning == EDITED_MEANING
        }

        // The save meets the 412: the conflict is announced and the one
        // automatic re-read is on its way. Nothing is known to be current
        // yet, so there is no comparison and Save stays disabled.
        pressTag("editor.save")
        composeRule.waitUntil(10_000) { harness.client.puts.size == 1 }
        harness.client.failNext(ClientFailure.Conflict)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.CONFLICT
        }
        composeRule.waitUntil(10_000) { harness.client.gets.size == 2 }
        composeRule.onNodeWithTag("editor.conflict.pending").assertExists()
        composeRule.onNodeWithTag("editor.conflict").assertDoesNotExist()
        composeRule.onNodeWithTag("editor.save").assertIsNotEnabled()

        // The re-read answers with a newer card whose warning count diverged
        // from the retained draft's: the comparison stays visible, the
        // draft's text stays on screen, and Save stays disabled.
        val reRead = testCard(revision = 2, meaning = PERSISTED_MEANING, divergedStructure = true)
        harness.client.answerNext(reRead)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.persistedForReview != null
        }

        // The two sections are distinct by construction and by content: they
        // are the only card renderers on this screen, and the two meanings
        // they carry are the draft's own and the card exactly as the read
        // found it — under their own named headings.
        composeRule.onNodeWithTag("editor.conflict").assertExists()
        composeRule.onNodeWithTag("editor.structure.diverged").assertExists()
        val compared = comparedMeanings()
        assertEquals(2, compared.size)
        assertTrue(compared.contains(EDITED_MEANING))
        assertTrue(compared.contains(PERSISTED_MEANING))
        assertEquals(listOf("Your draft"), taggedTexts("editor.comparison.draft.heading"))
        assertEquals(listOf("Stored on the server"), taggedTexts("editor.comparison.persisted.heading"))

        // The draft is retained and unsubmittable: the form's field still
        // carries the writer's text, and Save is disabled beside the
        // diverged structure.
        assertFieldText("editor.meaning", EDITED_MEANING)
        composeRule.onNodeWithTag("editor.save").assertIsNotEnabled()
        // Exactly one PUT and one re-read: nothing else is automatic.
        assertEquals(1, harness.client.puts.size)
        assertEquals(2, harness.client.gets.size)
    }

    @Test
    fun aFailedConflictReReadRemovesThePendingLineAndLeavesReloadAvailable() {
        val harness = newHarness()
        openToEditing(harness, testCard(revision = 1))

        // The writer's correction, typed into the form.
        val meaning = composeRule.onNodeWithTag("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        meaning.performTextInput(EDITED_MEANING)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.draft?.meaning == EDITED_MEANING
        }

        // The save meets the 412 and the one automatic re-read is on its
        // way: the pending line stands beside nothing yet.
        pressTag("editor.save")
        composeRule.waitUntil(10_000) { harness.client.puts.size == 1 }
        harness.client.failNext(ClientFailure.Conflict)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.CONFLICT
        }
        composeRule.waitUntil(10_000) { harness.client.gets.size == 2 }
        composeRule.onNodeWithTag("editor.conflict.pending").assertExists()

        // The re-read itself fails: it will never finish, so the failure
        // replaces the pending line, the draft is retained, Save stays
        // disabled — the revision is unknown — and Reload is the way to a
        // number worth submitting against.
        harness.client.failNext(ClientFailure.Unreachable)
        composeRule.waitUntil(10_000) { harness.viewModel.state.value.failure != null }
        composeRule.onNodeWithTag("editor.conflict.pending").assertDoesNotExist()
        composeRule.onNodeWithTag("failure.message").assertExists()
        composeRule.onNodeWithTag("editor.reload").assertIsEnabled()
        assertFieldText("editor.meaning", EDITED_MEANING)
        composeRule.onNodeWithTag("editor.save").assertIsNotEnabled()

        // The writer's way forward is the deliberate reload: it reads again,
        // keeps the retained draft, and its answer re-enables Save.
        pressTag("editor.reload")
        composeRule.waitUntil(10_000) { harness.client.gets.size == 3 }
        harness.client.answerNext(testCard(revision = 2, meaning = PERSISTED_MEANING))
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.RELOADED
        }
        assertFieldText("editor.meaning", EDITED_MEANING)
        composeRule.onNodeWithTag("editor.save").assertIsEnabled()
        assertEquals(1, harness.client.puts.size)
        assertEquals(3, harness.client.gets.size)
    }

    // ---- The deliberate reload for review ------------------------------------------

    @Test
    fun aReloadKeepsTheDraftAndPutsTheCurrentCardOnReview() {
        val harness = newHarness()
        openToEditing(harness, testCard(revision = 1))

        val meaning = composeRule.onNodeWithTag("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        meaning.performTextInput(EDITED_MEANING)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.draft?.meaning == EDITED_MEANING
        }

        // The deliberate re-read: the draft is retained while it runs, and
        // the reload's answer puts the current card on review without
        // touching the draft.
        pressTag("editor.reload")
        composeRule.waitUntil(10_000) { harness.client.gets.size == 2 }
        composeRule.onNodeWithTag("editor.loading").assertExists()
        assertFieldText("editor.meaning", EDITED_MEANING)

        val reloaded = testCard(revision = 5, meaning = PERSISTED_MEANING)
        harness.client.answerNext(reloaded)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.RELOADED
        }
        composeRule.onNodeWithTag("editor.conflict").assertExists()
        // The comparison distinguishes the retained draft from the card the
        // reload found, and the draft is untouched.
        val compared = comparedMeanings()
        assertEquals(2, compared.size)
        assertTrue(compared.contains(EDITED_MEANING))
        assertTrue(compared.contains(PERSISTED_MEANING))
        assertFieldText("editor.meaning", EDITED_MEANING)

        // The reload moved the revision the next save submits against, and
        // the structures match: the ViewModel's flags enable Save again for
        // the one explicit re-submit.
        assertEquals(5L, harness.viewModel.state.value.submitRevision)
        composeRule.onNodeWithTag("editor.save").assertIsEnabled()
        assertEquals(0, harness.client.puts.size)
    }

    // ---- AC4: cancel versus confirm on Back ----------------------------------------

    @Test
    fun cancellingTheDiscardRetainsTheDraftAndConfirmingLeaves() {
        val harness = newHarness()
        openToEditing(harness, testCard())

        // Make the editor dirty through the form.
        val meaning = composeRule.onNodeWithTag("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        meaning.performTextInput(EDITED_MEANING)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.draft?.meaning == EDITED_MEANING
        }

        // A dirty back navigation asks first.
        pressTag("editor.back")
        composeRule.waitUntil(10_000) { exists("editor.discard") }
        assertEquals(0, harness.callbacks.backs.get())

        // Cancelling changes nothing: the dialog goes and the draft stays.
        pressTag("editor.discard.dismiss")
        composeRule.waitUntil(10_000) { !exists("editor.discard") }
        assertEquals(0, harness.callbacks.backs.get())
        assertFieldText("editor.meaning", EDITED_MEANING)
        composeRule.waitUntil(10_000) { harness.viewModel.isDirty }

        // Asking again and confirming is the only way past the dialog.
        pressTag("editor.back")
        composeRule.waitUntil(10_000) { exists("editor.discard") }
        pressTag("editor.discard.confirm")
        composeRule.waitUntil(10_000) { harness.callbacks.backs.get() == 1 }
        composeRule.waitUntil(10_000) { !exists("editor.discard") }
    }

    @Test
    fun aCleanEditorLeavesWithoutAConfirmation() {
        val harness = newHarness()
        openToEditing(harness, testCard())

        // Nothing was written: Back is the host's back navigation.
        pressTag("editor.back")
        composeRule.waitUntil(10_000) { harness.callbacks.backs.get() == 1 }
        composeRule.onNodeWithTag("editor.discard").assertDoesNotExist()
    }

    // ---- AC1 + AC2 end to end: the real navigation host -----------------------------

    @Test
    fun englishOnlyVisibilityFiltersTheLookupResultButNotTheEditor() {
        // A container of the app's own making, over a client that answers the
        // lookup with a completed card and the card read with itself — and
        // over settings that show the English target only.
        val card = testCard()
        val client = ScriptedClient(
            lookupEvents = listOf(
                LookupEvent.Accepted(requestId = "1"),
                LookupEvent.Complete(CompleteEvent(card, servedFrom = "generated")),
            ),
            cardAnswer = card,
        )
        val store = RecordingStore()
        val settingsState = MutableStateFlow(
            AppSettings(baseUrl = "http://127.0.0.1:8080", targets = TargetVisibility.ENGLISH),
        )
        val settingsStore = object : SettingsStore {
            override val settings: Flow<AppSettings> = settingsState.asStateFlow()
            override suspend fun save(settings: AppSettings) {
                settingsState.value = settings
            }
        }
        val container = AppContainer(
            settingsStore = settingsStore,
            networkMonitor = FixedNetwork(online = true),
            networkPolicy = NetworkPolicy.installed(),
            clientFactory = { client },
            storeFactory = { _, _ -> store },
            database = null,
            containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                .also { scopes += it },
        )

        composeRule.setContent { AppNavigation(container = container) }
        composeRule.waitUntil(10_000) { exists("lookup.input") }

        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }

        // Under the English-only visibility the result itself shows the
        // English target only.
        composeRule.waitUntil(10_000) { taggedTexts("card.target.heading").isNotEmpty() }
        assertEquals(listOf("English"), taggedTexts("card.target.heading"))

        // The completed card's editor action opens the real editor on the
        // card's own UUID.
        composeRule.onNodeWithTag("card.edit")
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        composeRule.waitUntil(10_000) { exists("editor.screen") }

        // The editor renders both targets whatever the visibility is, with
        // every approved field bound.
        composeRule.waitUntil(10_000) { taggedTexts("editor.target.heading").size == 2 }
        assertEquals(listOf("German", "English"), taggedTexts("editor.target.heading"))
        assertFieldText("editor.meaning", MEANING)
        composeRule.onNodeWithTag("editor.source.phrase").assertTextEquals(SOURCE_PHRASE)
    }

    @Test
    fun aSavedCorrectionReplacesTheLookupCardBeforePoppingBackEvenWhenTheStoreRefusesTheWrite() {
        // The storage-refusal path T2's review names: the editor's own store
        // write fails, so store observation can never move the lookup — only
        // the saved snapshot's dispatch through `applyCorrection` can.
        val card = testCard(revision = 1)
        val saved = testCard(revision = 2, meaning = EDITED_MEANING)
        val client = ScriptedClient(
            lookupEvents = listOf(
                LookupEvent.Accepted(requestId = "1"),
                LookupEvent.Complete(CompleteEvent(card, servedFrom = "generated")),
            ),
            cardAnswer = card,
            saveAnswer = saved,
        )
        val store = RefusingUpsertStore()
        val settingsState = MutableStateFlow(
            AppSettings(baseUrl = "http://127.0.0.1:8080", targets = TargetVisibility.ENGLISH),
        )
        val settingsStore = object : SettingsStore {
            override val settings: Flow<AppSettings> = settingsState.asStateFlow()
            override suspend fun save(settings: AppSettings) {
                settingsState.value = settings
            }
        }
        val container = AppContainer(
            settingsStore = settingsStore,
            networkMonitor = FixedNetwork(online = true),
            networkPolicy = NetworkPolicy.installed(),
            clientFactory = { client },
            storeFactory = { _, _ -> store },
            database = null,
            containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                .also { scopes += it },
        )

        composeRule.setContent { AppNavigation(container = container) }
        composeRule.waitUntil(10_000) { exists("lookup.input") }

        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        composeRule.waitUntil(10_000) { taggedTexts("card.meaning") == listOf(MEANING) }

        // Open the editor on the completed card, correct the meaning and
        // save: the stored answer is the newer revision.
        composeRule.onNodeWithTag("card.edit")
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        composeRule.waitUntil(10_000) { exists("editor.screen") }
        composeRule.waitUntil(10_000) { exists("editor.meaning") }

        val meaning = composeRule.onNodeWithTag("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        meaning.performTextInput(EDITED_MEANING)
        // The correction has reached the field before the save is pressed.
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("editor.meaning").fetchSemanticsNodes()
                .singleOrNull()
                ?.config
                ?.getOrNull(SemanticsProperties.EditableText)
                ?.text == EDITED_MEANING
        }
        pressTag("editor.save")

        // The save lands and the editor pops back: the lookup's shown card
        // is the stored snapshot, not the pre-save one.
        composeRule.waitUntil(10_000) { !exists("editor.screen") }
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        composeRule.waitUntil(10_000) { taggedTexts("card.meaning") == listOf(EDITED_MEANING) }
        assertEquals(listOf(EDITED_MEANING), taggedTexts("card.meaning"))
    }

    /** A client that answers the one lookup with fixed events and every card
     *  call with a fixed answer — the save with its own stored answer when
     *  one is given. */
    private class ScriptedClient(
        private val lookupEvents: List<LookupEvent>,
        private val cardAnswer: CardEnvelope,
        private val saveAnswer: CardEnvelope = cardAnswer,
    ) : PhraseMatchClient {

        override fun lookup(phrase: String): Flow<LookupEvent> =
            kotlinx.coroutines.flow.flow { lookupEvents.forEach { emit(it) } }

        override suspend fun history(limit: Int, before: String?): HistoryPage =
            throw UnsupportedOperationException("unused")

        override suspend fun fetchCard(id: UUID): FetchedCard =
            FetchedCard(cardAnswer, "\"${cardAnswer.revision}\"")

        override suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard =
            FetchedCard(saveAnswer, "\"${saveAnswer.revision}\"")
    }

    /** A store whose snapshot write is refused: the storage-failure path the
     *  editor reports beside a landed save, where the dispatched snapshot is
     *  the only thing that can move the surfaces showing the card. */
    private class RefusingUpsertStore : RecordingStore() {
        override suspend fun upsert(card: CardEnvelope) {
            throw IllegalStateException("the device store refuses the write")
        }
    }

    @Test
    fun completedLookupCardOpensTheEditorEndToEnd() {
        val (backend, _) = startFixture()
        backend.enqueueFixture("mvp/job-generated.sse")
        launchApp()

        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        awaitRequest(backend)
        backend.releasePreview()
        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }

        // The completed card's editor action opens the real editor: the
        // destination is connected (GH-128), and the editor's own read of
        // the card is a route this fixture does not model — the contract's
        // refusal stands beside the opened editor, and the test claims it so
        // the backend can close cleanly.
        composeRule.onNodeWithTag("card.edit")
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        composeRule.waitUntil(10_000) { exists("editor.screen") }
        composeRule.onNodeWithTag("editor.back").assertExists()
        composeRule.waitUntil(10_000) { exists("failure.message") }
        assertEquals(
            listOf("GET /api/v1/cards/$FIXTURE_CARD_ID"),
            backend.takeUnexpectedRoutes(),
        )
    }

    @Test
    fun historyCardOpensTheEditorEndToEnd() {
        val (backend, container) = startFixture()
        // One completed lookup, cached on this device: the history row opens
        // the cached card, and its Edit action carries the card's UUID.
        runBlocking {
            container.session.store.recordCompletion(testCard(), PHRASE, DEVICE_TIME)
        }
        launchApp()

        composeRule.onNodeWithTag("navigation.history").performClick()
        composeRule.waitUntil(10_000) { exists("history.row") }
        composeRule.onAllNodesWithTag("history.row")[0].performClick()
        composeRule.waitUntil(10_000) { exists("history.card") }

        // The card's current revision is fetched, and the fixture's refusal
        // for the route it does not model stands beside the cached card.
        awaitRequest(backend)
        composeRule.waitUntil(10_000) { exists("failure.message") }
        assertEquals(
            listOf("GET /api/v1/cards/$CARD_ID_STR"),
            backend.takeUnexpectedRoutes(),
        )

        // The Edit action opens the real editor on the card's own UUID; its
        // own read is the fixture's next unexpected route.
        composeRule.onNodeWithTag("card.edit")
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        composeRule.waitUntil(10_000) { exists("editor.screen") }
        composeRule.onNodeWithTag("editor.back").assertExists()
        var editorRoutes: List<String> = emptyList()
        composeRule.waitUntil(10_000) {
            val routes = backend.takeUnexpectedRoutes()
            if (routes.isNotEmpty()) editorRoutes = routes
            routes.isNotEmpty()
        }
        assertEquals(listOf("GET /api/v1/cards/$CARD_ID_STR"), editorRoutes)
    }

    internal companion object {
        const val CARD_ID_STR = "5c1a7bd4-9e02-4f6b-8d37-2a6c0b5e1f94"

        /** The fixture's completed card, from `mvp/job-generated.sse`, whose complete frame is the wire fixture's own. */
        const val FIXTURE_CARD_ID = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"

        val DEVICE_TIME: Instant = Instant.parse("2026-12-11T10:05:30Z")
        const val PHRASE = "делать из мухи слона"
        const val SOURCE_PHRASE = "копаться в грязном белье"
        const val MEANING = "Prying into other people's hidden, unpleasant affairs."
        const val EDITED_MEANING = "Prying into other people's affairs — the writer's correction."
        const val PERSISTED_MEANING = "Prying into other people's affairs, re-read from the server."

        // ---- The card every renderer test edits --------------------------------------

        internal fun testCard(
            revision: Long = 1L,
            meaning: String = MEANING,
            divergedStructure: Boolean = false,
        ): CardEnvelope {
            val content = CardContent(
                source = CardSource(phrase = SOURCE_PHRASE, language = "ru"),
                meaning = meaning,
                targets = listOf(
                    CardTarget(
                        language = "de",
                        variants = listOf(
                            CardVariant(
                                phrase = "in fremder schmutziger Wäsche wühlen",
                                register = "idiomatic",
                                closenessNote = "Closest German idiom.",
                                example = "Ein deutsches Beispiel.",
                            ),
                        ),
                        warnings = emptyList(),
                    ),
                    CardTarget(
                        language = "en",
                        variants = listOf(
                            CardVariant(
                                phrase = "dig into someone's dirty laundry",
                                register = "idiomatic",
                                closenessNote = "Exact English counterpart.",
                                example = "An English example sentence.",
                            ),
                            CardVariant(
                                phrase = "to dig up dirt on someone",
                                register = "informal",
                                closenessNote = "Looser match.",
                                example = "Another English example.",
                            ),
                        ),
                        warnings = listOf(
                            CardWarning(
                                phrase = "to air one's dirty laundry",
                                note = "Airing means making it public, by the owners themselves.",
                            ),
                        ),
                    ),
                ),
                usageNotes = listOf("The Russian verb stresses repeated, fiddling digging."),
                origin = CardOrigin(status = "unknown", note = "No origin asserted."),
            )
            return CardEnvelope(
                id = CARD_ID_STR,
                revision = revision,
                updatedAt = "2026-12-22T12:00:00.000Z",
                provenance = Provenance.Seed,
                content = if (divergedStructure) {
                    // The re-read's answer in the ticket's worked example: one
                    // more English warning, so the warning count diverged from
                    // the retained draft's.
                    content.copy(
                        targets = content.targets.mapIndexed { index, target ->
                            if (index == 1) {
                                target.copy(
                                    warnings = target.warnings + CardWarning(
                                        phrase = "to wash one's own linen",
                                        note = "A different idiom: one's own business, cleaned in public.",
                                    ),
                                )
                            } else {
                                target
                            }
                        },
                    )
                } else {
                    content
                },
            )
        }
    }
}

