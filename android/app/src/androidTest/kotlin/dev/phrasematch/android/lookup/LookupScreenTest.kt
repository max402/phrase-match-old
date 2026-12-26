package dev.phrasematch.android.lookup

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.app.AppNavigation
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CardOrigin
import dev.phrasematch.android.contract.CardSource
import dev.phrasematch.android.contract.CardVariant
import dev.phrasematch.android.contract.CompleteEvent
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.contract.PreviewEvent
import dev.phrasematch.android.fixture.FixtureBackend
import dev.phrasematch.android.fixture.TestAppContainer
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-58/8 on device: the assembled lookup screen and its navigation.
 *
 * The state-renderer tests drive [LookupScreen] with supplied immutable
 * [LookupScreenState] values and callback counters — every rendering rule
 * (progress and cancellation while work is active, stored hits as plain
 * completions, the editor gated on a completed card, the cached snapshot
 * beside a refresh or a failure, retry only for retryable failures, the
 * storage warning beside — never over — its card) is asserted there.
 *
 * The end-to-end tests launch the real [MainActivity] over a
 * [TestAppContainer] pointed at the gated [FixtureBackend], so the real
 * client, the real per-session [LookupViewModel] and the real navigation
 * host are what run: paste-then-look-up end to end, a stored hit with no
 * preview, activity recreation that does not resubmit an active request, a
 * target-only change that keeps the running ViewModel, a backend replacement
 * that clears the prior session's content, the unconfigured installation's
 * navigation to Settings, and the UUID-carrying card routes.
 *
 * Acceptance criteria:
 * - AC1  typing and pasting never invoke submission;
 * - AC2  keyboard Search and the Look up button use one submission callback;
 * - AC3  submitting displays progress and cancellation controls;
 * - AC4  stored hits render directly as completed results;
 * - AC5  a provisional card cannot open the editor;
 * - AC6  cached content remains visible during refresh;
 * - AC7  retry appears only for retryable failures;
 * - AC8  an unconfigured installation offers navigation to Settings;
 * - AC9  a storage warning does not hide a completed card;
 * - AC10 the software keyboard does not make submission unreachable;
 * - AC11 activity recreation preserves the lookup without a second POST;
 * - AC12 target visibility changes preserve the active ViewModel;
 * - AC13 backend replacement removes the prior session's visible content;
 * - AC14 navigation arguments contain UUIDs only for card destinations;
 * - AC15 this suite plus the existing bootstrap instrumentation tests pass.
 */
@RunWith(AndroidJUnit4::class)
class LookupScreenTest {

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

    @After
    fun tearDown() {
        // Scenarios first (their activities read the container), then the
        // containers (their database must close before its file goes), then
        // the servers — whose close reports an unclaimed unexpected route,
        // a failure the test must not swallow.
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
        closed.filter { it.isFailure }.forEach { throw it.exceptionOrNull()!! }
    }

    // ---- Fixtures and launch helpers ------------------------------------------

    private fun startFixture(): Pair<FixtureBackend, TestAppContainer> {
        val backend = FixtureBackend(instrumentation.context.assets)
        val url = backend.start()
        backends += backend
        val name = "lookup-screen-test-${UUID.randomUUID()}"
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

    /** Wait for the job exchange's two requests — the submit and the events
     *  call — to have reached the fixture backend. */
    private fun awaitRequest(backend: FixtureBackend) {
        composeRule.waitUntil(10_000) { backend.requestCount >= 2 }
    }

    private fun typePhrase(phrase: String) {
        composeRule.onNodeWithTag("lookup.input").performTextInput(phrase)
    }

    private fun pastePhrase(phrase: String) {
        val clipboard = instrumentation.targetContext
            .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("phrase", phrase))
        val input = composeRule.onNodeWithTag("lookup.input")
        input.performClick()
        input.performSemanticsAction(SemanticsActions.PasteText) { it() }
        composeRule.waitUntil(10_000) { editableText() == phrase }
    }

    /** The editable text of the single `lookup.input` field, as the
     *  semantics configuration reports it. */
    private fun editableText(): String =
        composeRule.onAllNodesWithTag("lookup.input").fetchSemanticsNodes()
            .joinToString(separator = "") { node ->
                node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
            }

    /** The visible texts of every node carrying [tag], in traversal order. */
    private fun taggedTexts(tag: String): List<String> =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        }

    // ---- The state-renderer harness -------------------------------------------

    /** The callback counters the renderer tests assert against. */
    private class Callbacks {
        val phraseChanges = AtomicInteger()
        val submissions = AtomicInteger()
        val cancellations = AtomicInteger()
        val retries = AtomicInteger()
        val edits = CopyOnWriteArrayList<UUID>()
        val settingsOpens = AtomicInteger()
    }

    /** Render [LookupScreen] over an immutable initial state whose phrase the
     *  harness edits locally, counting every callback. */
    private fun showScreen(
        initial: LookupScreenState,
        targets: TargetVisibility = TargetVisibility.BOTH,
        callbacks: Callbacks = Callbacks(),
    ) {
        composeRule.setContent {
            var state by remember { mutableStateOf(initial) }
            LookupScreen(
                state = state,
                targets = targets,
                onPhraseChange = { value ->
                    callbacks.phraseChanges.incrementAndGet()
                    state = state.copy(phrase = value)
                },
                onSubmit = { callbacks.submissions.incrementAndGet() },
                onCancel = { callbacks.cancellations.incrementAndGet() },
                onRetry = { callbacks.retries.incrementAndGet() },
                onEdit = { id -> callbacks.edits += id },
                onSettings = { callbacks.settingsOpens.incrementAndGet() },
            )
        }
    }

    // ---- Immutable states the renderer tests are supplied ---------------------

    private fun sampleCard(id: String = CARD_ID): CardEnvelope = CardEnvelope(
        id = id,
        revision = 1L,
        updatedAt = "2026-12-11T10:05:00.412377Z",
        provenance = Provenance.Seed,
        content = CardContent(
            source = CardSource(phrase = PHRASE, language = "ru"),
            meaning = "To blow up a trivial matter into a big issue.",
            targets = emptyList(),
            usageNotes = emptyList(),
            origin = CardOrigin(status = "unknown", note = "No origin asserted."),
        ),
    )

    private fun samplePreview(): PreviewEvent = PreviewEvent(
        meaning = "To blow up a trivial matter into a big issue.",
        language = "de",
        variant = CardVariant(
            phrase = "aus einer Mücke einen Elefanten machen",
            register = "idiomatic",
            closenessNote = "Exact German counterpart.",
            example = "Ständig machen sie aus einer Mücke einen Elefanten.",
        ),
    )

    // ---- AC1: typing and pasting never submit ---------------------------------

    @Test
    fun typingNeverInvokesSubmission() {
        val callbacks = Callbacks()
        showScreen(LookupScreenState(), callbacks = callbacks)

        composeRule.onNodeWithTag("lookup.input").performTextInput("tighten the screws")
        composeRule.onNodeWithTag("lookup.input").assertTextContains("tighten the screws")
        assertTrue(callbacks.phraseChanges.get() > 0)
        assertEquals(0, callbacks.submissions.get())
    }

    @Test
    fun pastingNeverInvokesSubmission() {
        val callbacks = Callbacks()
        showScreen(LookupScreenState(), callbacks = callbacks)

        // The native paste menu path: the clipboard lands in the editable
        // field, and still nothing is submitted. The paste arrives through
        // the input method, so wait for it to land, then read the field's
        // own editable text — the semantics read this suite's waits have
        // already proven reliable for this field.
        pastePhrase(PHRASE)
        composeRule.waitUntil(10_000) { editableText().contains(PHRASE) }
        assertTrue(
            "the input field showed: \"${editableText()}\"",
            editableText().contains(PHRASE),
        )
        assertTrue(callbacks.phraseChanges.get() > 0)
        assertEquals(0, callbacks.submissions.get())
    }

    // ---- AC2: one submission callback for both paths ---------------------------

    @Test
    fun keyboardSearchAndLookupButtonUseOneSubmissionCallback() {
        val callbacks = Callbacks()
        showScreen(LookupScreenState(), callbacks = callbacks)

        composeRule.onNodeWithTag("lookup.submit").performClick()
        assertEquals(1, callbacks.submissions.get())

        // The keyboard's Search action goes through the very same callback.
        // The field's configured Search action: the same door the Look up
        // button uses.
        composeRule.onNodeWithTag("lookup.input").performImeAction()
        assertEquals(2, callbacks.submissions.get())
        assertEquals(0, callbacks.cancellations.get())
    }

    // ---- AC3: submitting shows progress and cancellation -----------------------

    @Test
    fun submittingShowsProgressAndCancellationControls() {
        val callbacks = Callbacks()
        showScreen(LookupScreenState(lookup = LookupState.Submitting), callbacks = callbacks)

        composeRule.onNodeWithTag("lookup.progress").assertExists()
        composeRule.onNodeWithTag("lookup.cancel").assertExists()

        composeRule.onNodeWithTag("lookup.cancel").performClick()
        assertEquals(1, callbacks.cancellations.get())
    }

    @Test
    fun provisionalAlsoShowsProgressAndCancellationControls() {
        val callbacks = Callbacks()
        showScreen(
            LookupScreenState(
                lookup = LookupState.Provisional(samplePreview()),
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("lookup.progress").assertExists()
        composeRule.onNodeWithTag("lookup.preview").assertExists()
        composeRule.onNodeWithTag("lookup.cancel").assertExists()

        composeRule.onNodeWithTag("lookup.cancel").performClick()
        assertEquals(1, callbacks.cancellations.get())
    }

    // ---- AC4: stored hits render directly as completed results -----------------

    @Test
    fun storedHitRendersDirectlyAsACompletedResult() {
        showScreen(
            LookupScreenState(
                lookup = LookupState.Complete(
                    CompleteEvent(card = sampleCard(), servedFrom = "stored"),
                ),
            ),
        )

        composeRule.onNodeWithTag("lookup.complete").assertExists()
        // A stored hit never passed through a preview, and the renderer needs
        // no special case to show it as a plain completion.
        composeRule.onNodeWithTag("lookup.preview").assertDoesNotExist()
        composeRule.onNodeWithTag("card.edit").assertExists()
    }

    // ---- AC5: a provisional card cannot open the editor ------------------------

    @Test
    fun provisionalCardCannotOpenTheEditor() {
        showScreen(
            LookupScreenState(lookup = LookupState.Provisional(samplePreview())),
        )
        composeRule.onNodeWithTag("card.edit").assertDoesNotExist()
    }

    @Test
    fun completedCardOpensTheEditorWithTheCardsOwnUuid() {
        val callbacks = Callbacks()
        val cardId = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"
        showScreen(
            LookupScreenState(
                lookup = LookupState.Complete(
                    CompleteEvent(card = sampleCard(cardId), servedFrom = "generated"),
                ),
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("card.edit").performClick()
        assertEquals(listOf(UUID.fromString(cardId)), callbacks.edits.toList())
    }

    // ---- AC6: cached content remains visible during refresh --------------------

    @Test
    fun cachedContentRemainsVisibleDuringARefresh() {
        showScreen(
            LookupScreenState(
                lookup = LookupState.Submitting,
                cachedCard = sampleCard(),
                isRefreshing = true,
            ),
        )

        // The snapshot stays readable beside the in-flight refresh, labelled
        // as what it is.
        composeRule.onNodeWithTag("lookup.cached").assertExists()
        composeRule.onNodeWithTag("lookup.progress").assertExists()
        composeRule.onNodeWithText(SAMPLE_MEANING).assertExists()
    }

    // ---- AC7: retry only for retryable failures --------------------------------

    @Test
    fun retryableFailureOffersRetryAndItReachesTheCallback() {
        val callbacks = Callbacks()
        showScreen(
            LookupScreenState(
                lookup = LookupState.Failed(MobileFailure.Timeout),
                failure = MobileFailure.Timeout,
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("lookup.retry").assertExists().performClick()
        assertEquals(1, callbacks.retries.get())
    }

    @Test
    fun nonRetryableFailureOffersNoRetry() {
        val callbacks = Callbacks()
        showScreen(
            LookupScreenState(
                lookup = LookupState.Failed(MobileFailure.InvalidInput),
                failure = MobileFailure.InvalidInput,
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("failure.message").assertExists()
        composeRule.onNodeWithTag("lookup.retry").assertDoesNotExist()
    }

    // ---- AC8: an unconfigured installation offers Settings ---------------------

    @Test
    fun unconfiguredFailureOffersNavigationToSettings() {
        val callbacks = Callbacks()
        showScreen(
            LookupScreenState(
                lookup = LookupState.Failed(MobileFailure.NotConfigured),
                failure = MobileFailure.NotConfigured,
            ),
            callbacks = callbacks,
        )

        composeRule.onNodeWithTag("failure.message").assertExists()
        composeRule.onNodeWithTag("navigation.settings").assertExists().performClick()
        assertEquals(1, callbacks.settingsOpens.get())
    }

    @Test
    fun unconfiguredInstallationReachesSettingsFromTheFailure() {
        val (_, container) = startFixture()
        // An explicit clear: the installation has no backend at all.
        runBlocking { container.appContainer.apply(AppSettings(baseUrl = null)) }

        launchApp()
        composeRule.waitUntil(10_000) { exists("settings.unconfigured") }

        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        composeRule.waitUntil(10_000) { exists("failure.message") }

        // The refusal offers the way to a backend, and it navigates.
        composeRule.onNodeWithTag("navigation.settings").performClick()
        composeRule.waitUntil(10_000) { exists("settings.url") }
    }

    // ---- AC9: a storage warning does not hide the completed card ---------------

    @Test
    fun storageWarningStandsBesideTheCompletedCard() {
        showScreen(
            LookupScreenState(
                lookup = LookupState.Complete(
                    CompleteEvent(card = sampleCard(), servedFrom = "generated"),
                ),
                failure = MobileFailure.Storage,
            ),
        )

        // The lookup succeeded: the card stays fully readable and the device
        // says its own copy did not land, beside it.
        composeRule.onNodeWithTag("lookup.complete").assertExists()
        composeRule.onNodeWithText(SAMPLE_MEANING).assertExists()
        composeRule.onNodeWithTag("failure.message").assertExists()
    }

    // ---- AC10: the keyboard does not make submission unreachable ---------------

    @Test
    fun submissionStaysReachableInAKeyboardShrunkWindow() {
        val callbacks = Callbacks()
        // A viewport roughly what the keyboard leaves: the input and its Look
        // up button sit at the top and stay on screen while the result column
        // scrolls, and the button is pressable.
        composeRule.setContent {
            var state by remember {
                mutableStateOf(
                    LookupScreenState(
                        phrase = PHRASE,
                        lookup = LookupState.Submitting,
                        cachedCard = sampleCard(),
                        isRefreshing = true,
                    ),
                )
            }
            Box(modifier = Modifier.height(240.dp)) {
                LookupScreen(
                    state = state,
                    targets = TargetVisibility.BOTH,
                    onPhraseChange = { value ->
                        callbacks.phraseChanges.incrementAndGet()
                        state = state.copy(phrase = value)
                    },
                    onSubmit = { callbacks.submissions.incrementAndGet() },
                    onCancel = { callbacks.cancellations.incrementAndGet() },
                    onRetry = { callbacks.retries.incrementAndGet() },
                    onEdit = { id -> callbacks.edits += id },
                    onSettings = { callbacks.settingsOpens.incrementAndGet() },
                )
            }
        }

        composeRule.onNodeWithTag("lookup.submit").assertExists().assertIsDisplayed()
        composeRule.onNodeWithTag("lookup.submit").performClick()
        assertEquals(1, callbacks.submissions.get())
    }

    // ---- AC11: recreation does not resubmit an active request ------------------

    @Test
    fun activityRecreationPreservesTheLookupWithoutASecondPost() {
        val (backend, _) = startFixture()
        backend.enqueueFixture("mvp/job-generated.sse")
        val scenario = launchApp()

        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        awaitRequest(backend)
        composeRule.waitUntil(10_000) { exists("lookup.progress") }

        // Recreate the activity while the request is still in flight: the
        // per-session ViewModel — and with it the running lookup — belongs
        // to the ViewModelStore the recreation retains.
        scenario.recreate()
        composeRule.waitUntil(10_000) { exists("lookup.input") }

        // The same lookup is still on screen, and it was not sent again:
        // its job exchange is the submit and the events call, both here.
        composeRule.onNodeWithTag("lookup.input").assertTextContains(PHRASE)
        composeRule.onNodeWithTag("lookup.progress").assertExists()
        assertEquals(2, backend.requestCount)

        // Frames go out in order: the terminal frame waits behind the
        // preview gate even when the test never asserts on the preview.
        backend.releasePreview()
        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        assertEquals(2, backend.requestCount)
    }

    @Test
    fun activityRecreationStaysOnSettings() {
        startFixture()
        val scenario = launchApp()
        composeRule.onNodeWithTag("settings.open").performClick()
        composeRule.waitUntil(10_000) { exists("settings.url") }

        scenario.recreate()
        composeRule.waitForIdle()

        // The recreation keeps the current destination: the session id is
        // unchanged, so nothing pops the restored stack back to lookup.
        composeRule.onNodeWithTag("settings.url").assertExists()
    }

    @Test
    fun restorationWithANewSessionOfTheSameBackendStaysOnSettings() {
        val (_, first) = startFixture()
        // A second container over the same backend stands in for a new
        // process: the same backend key under a fresh session id.
        val name = "lookup-screen-test-${UUID.randomUUID()}"
        databaseNames += name
        val second = TestAppContainer(name, first.endpoint, initiallyOffline = false)
        containers += second
        var container = first.appContainer
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { AppNavigation(container) }
        composeRule.onNodeWithTag("settings.open").performClick()
        composeRule.waitUntil(10_000) { exists("settings.url") }

        container = second.appContainer
        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("settings.url").assertExists()
    }

    // ---- AC12: target visibility keeps the active ViewModel --------------------

    @Test
    fun targetVisibilityChangePreservesTheActiveViewModel() {
        val (backend, container) = startFixture()
        backend.enqueueFixture("mvp/job-generated.sse")
        launchApp()

        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        awaitRequest(backend)
        backend.releasePreview()
        composeRule.waitUntil(10_000) { exists("lookup.preview") }

        // A target-only settings change: the same backend key keeps the
        // session, and the session identity is the ViewModel's key.
        runBlocking {
            container.appContainer.apply(
                AppSettings(
                    baseUrl = container.appContainer.settings.value.baseUrl,
                    targets = TargetVisibility.GERMAN,
                ),
            )
        }

        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }

        // The one job exchange completed on the preserved ViewModel — no
        // second submit — and the visibility change is live on the completed
        // card.
        assertEquals(2, backend.requestCount)
        assertEquals(listOf("German"), taggedTexts("card.target.heading"))
    }

    // ---- AC13: backend replacement clears the prior session's content ----------

    @Test
    fun backendReplacementRemovesThePriorSessionsVisibleContent() {
        val (backend, container) = startFixture()
        backend.enqueueFixture("mvp/job-generated.sse")
        launchApp()

        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        awaitRequest(backend)
        backend.releasePreview()
        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }

        // Replace the backend: a different key mints a fresh session and,
        // with it, a fresh ViewModel whose visible state starts empty.
        runBlocking {
            container.appContainer.apply(AppSettings(baseUrl = "http://127.0.0.1:9"))
        }

        composeRule.waitUntil(10_000) { !exists("lookup.complete") }
        composeRule.onNodeWithTag("lookup.preview").assertDoesNotExist()
        composeRule.onNodeWithTag("card.edit").assertDoesNotExist()
        composeRule.onNodeWithTag("lookup.progress").assertDoesNotExist()
    }

    // ---- AC14: UUIDs travel only through card-destination arguments ------------

    @Test
    fun navigationArgumentsCarryUuidsOnlyForCardDestinations() {
        val (backend, _) = startFixture()
        backend.enqueueFixture("mvp/job-generated.sse")
        launchApp()

        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        awaitRequest(backend)
        backend.releasePreview()
        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }

        // The History action is live: GH-127 connected the history
        // destination.
        composeRule.onNodeWithTag("navigation.history").assertIsEnabled()

        // The completed card's editor action carries the card's UUID — and
        // it reaches the next screen as that destination's argument, never
        // as part of some other route. The card is taller than the screen,
        // so the action is invoked through its click semantics rather than
        // a touch that could land below the fold. GH-128 connected the
        // editor destination: the real card-correction screen opens, and its
        // own read of the card is a route this fixture does not model — the
        // contract's refusal stands beside the opened editor, and the test
        // claims it so the backend can close cleanly.
        composeRule.onNodeWithTag("card.edit")
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        composeRule.waitUntil(10_000) { exists("editor.screen") }
        composeRule.onNodeWithTag("editor.back").assertExists()
        composeRule.waitUntil(10_000) { exists("failure.message") }
        assertEquals(
            listOf("GET /api/v1/cards/$CARD_ID"),
            backend.takeUnexpectedRoutes(),
        )

        // Back is the lookup again, and the settings route carries no card
        // id at all.
        Espresso.pressBack()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        composeRule.onNodeWithTag("settings.open").performClick()
        composeRule.waitUntil(10_000) { exists("settings.url") }
    }

    // ---- The ticket's worked example, end to end -------------------------------

    @Test
    fun pasteThenLookUpShowsProgressPreviewAndTheCompletedCard() {
        val (backend, _) = startFixture()
        backend.enqueueFixture("mvp/job-generated.sse")
        launchApp()

        // Paste: an editable input and zero requests.
        pastePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.input").assertTextContains(PHRASE)
        assertEquals(0, backend.requestCount)

        // Look up: progress and cancellation while the exchange is staged.
        composeRule.onNodeWithTag("lookup.submit").performClick()
        awaitRequest(backend)
        composeRule.waitUntil(10_000) { exists("lookup.progress") }
        composeRule.onNodeWithTag("lookup.cancel").assertExists()

        // The optional preliminary result, then the completed card.
        backend.releasePreview()
        composeRule.waitUntil(10_000) { exists("lookup.preview") }
        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        composeRule.onNodeWithTag("card.source.phrase").assertTextContains(PHRASE)
        assertEquals(2, backend.requestCount)
    }

    @Test
    fun storedHitStreamsStraightToACompletedCard() {
        val (backend, _) = startFixture()
        backend.enqueueFixture("mvp/job-stored.sse")
        launchApp()

        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        awaitRequest(backend)
        // The stored fixture carries no preview at all: releasing the
        // terminal gate is the whole exchange.
        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        composeRule.onNodeWithTag("lookup.preview").assertDoesNotExist()
        composeRule.onNodeWithTag("card.edit").assertExists()
    }

    private companion object {
        const val PHRASE = "делать из мухи слона"
        const val CARD_ID = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"
        const val SAMPLE_MEANING = "To blow up a trivial matter into a big issue."
    }
}
