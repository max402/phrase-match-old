package dev.phrasematch.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CardOrigin
import dev.phrasematch.android.contract.CardSource
import dev.phrasematch.android.contract.CompleteEvent
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.fixture.FixtureBackend
import dev.phrasematch.android.fixture.TestAppContainer
import dev.phrasematch.android.history.HistoryCardScreen
import dev.phrasematch.android.history.HistoryScreenState
import dev.phrasematch.android.lookup.LookupState
import dev.phrasematch.android.lookup.LookupScreenState
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-251: the target switch on a card.
 *
 * The component test drives [TargetSelector] directly — the current value is
 * marked selected and a tap reports the tapped option exactly once. The
 * integration tests launch the real [MainActivity] over a [TestAppContainer]
 * pointed at the gated [FixtureBackend], so the real navigation host and the
 * real [dev.phrasematch.android.app.AppContainer] are what run: after a
 * `stored.sse` lookup a tap on `target.german` lands in the container's
 * stored settings, and switching targets sends no request at all — switching
 * is display-only, both sections returning from the card already on screen.
 * A host that passes no callback sees no selector (AC4).
 *
 * Acceptance criteria:
 * - AC1  tapping `target.german` on a BOTH card calls onSelect with GERMAN
 *        exactly once;
 * - AC2  after a `stored.sse` lookup, the tap leaves the container's
 *        settings.targets at GERMAN;
 * - AC3  the FixtureBackend's requestCount is unchanged by the switch, and
 *        tapping `target.both` afterwards brings both sections back without
 *        a new request;
 * - AC4  `LookupResult` with no callback renders no `target.both` node.
 */
@RunWith(AndroidJUnit4::class)
class TargetSelectorTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val backends = mutableListOf<FixtureBackend>()
    private val containers = mutableListOf<TestAppContainer>()
    private val scenarios = mutableListOf<ActivityScenario<MainActivity>>()
    private val databaseNames = mutableListOf<String>()

    @After
    fun tearDown() {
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

    // ---- Integration harness (the LookupScreenTest pattern) -------------------

    private fun startFixture(): Pair<FixtureBackend, TestAppContainer> {
        val backend = FixtureBackend(instrumentation.context.assets)
        val url = backend.start()
        backends += backend
        val name = "target-selector-test-${UUID.randomUUID()}"
        databaseNames += name
        val container = TestAppContainer(
            databaseName = name,
            endpoint = BackendEndpoint.parse(url.toString()),
            initiallyOffline = false,
        )
        containers += container
        return backend to container
    }

    private fun launchApp(): ActivityScenario<MainActivity> {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenarios += scenario
        composeRule.waitUntil(10_000) { exists("lookup.input") }
        return scenario
    }

    private fun exists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun awaitRequest(backend: FixtureBackend) {
        composeRule.waitUntil(10_000) { backend.requestCount >= 2 }
    }

    /** The visible texts of every node carrying [tag], in traversal order. */
    private fun taggedTexts(tag: String): List<String> =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        }

    private fun sampleCard(): CardEnvelope = CardEnvelope(
        id = CARD_ID,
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

    // ---- AC1: the tap reports the option, once ----------------------------------

    @Test
    fun tappingGermanReportsGermanOnce() {
        val selections = CopyOnWriteArrayList<TargetVisibility>()
        composeRule.setContent {
            var current by remember { mutableStateOf(TargetVisibility.BOTH) }
            MaterialTheme {
                TargetSelector(
                    targets = current,
                    onSelect = { value ->
                        selections += value
                        current = value
                    },
                )
            }
        }

        // The current value is marked selected.
        composeRule.onNodeWithTag("target.both").assertIsSelected()
        composeRule.onNodeWithTag("target.german").assertIsNotSelected()
        composeRule.onNodeWithTag("target.english").assertIsNotSelected()

        composeRule.onNodeWithTag("target.german").performClick()

        assertEquals(listOf(TargetVisibility.GERMAN), selections.toList())

        // The tapped option is now the marked one.
        composeRule.onNodeWithTag("target.german").assertIsSelected()
        composeRule.onNodeWithTag("target.both").assertIsNotSelected()
    }

    // ---- AC2/AC3: the running app stores the choice and sends nothing -----------

    /** Run a `stored.sse` lookup to its completed card in the real app. */
    private fun completeStoredLookup(backend: FixtureBackend) {
        typeAndSubmit()
        awaitRequest(backend)
        // The stored fixture carries no preview: the terminal gate is the
        // whole exchange.
        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
    }

    private fun typeAndSubmit() {
        composeRule.onNodeWithTag("lookup.input").performTextInput(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
    }

    /** Tap an option of the on-screen selector through its click semantics,
     *  which works even when the card scrolls the control below the fold. */
    private fun tapTarget(tag: String) {
        composeRule.onNodeWithTag(tag)
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    @Test
    fun selectionIsStoredByTheApp() {
        val (backend, container) = startFixture()
        backend.enqueueFixture("mvp/job-stored.sse")
        launchApp()
        completeStoredLookup(backend)

        // The switch is on the completed card: the tap goes through the real
        // navigation host's callback into the container's apply.
        tapTarget("target.german")
        composeRule.waitUntil(10_000) {
            container.appContainer.settings.value.targets == TargetVisibility.GERMAN
        }

        // The container's settings flow re-enters through the settings
        // store, so this is the persisted choice, not a screen-local one.
        assertEquals(TargetVisibility.GERMAN, container.appContainer.settings.value.targets)
    }

    @Test
    fun switchingTargetsSendsNoRequest() {
        val (backend, container) = startFixture()
        backend.enqueueFixture("mvp/job-stored.sse")
        launchApp()
        completeStoredLookup(backend)
        assertEquals(2, backend.requestCount)
        assertEquals(listOf("German", "English"), taggedTexts("card.target.heading"))

        // German only: the choice is stored and the English section drops,
        // with no new request behind it.
        tapTarget("target.german")
        composeRule.waitUntil(10_000) {
            container.appContainer.settings.value.targets == TargetVisibility.GERMAN
        }
        assertEquals(2, backend.requestCount)
        composeRule.waitUntil(10_000) {
            taggedTexts("card.target.heading") == listOf("German")
        }

        // Both again: both sections return from the card already on screen,
        // and still no new request.
        tapTarget("target.both")
        composeRule.waitUntil(10_000) {
            container.appContainer.settings.value.targets == TargetVisibility.BOTH
        }
        assertEquals(2, backend.requestCount)
        composeRule.waitUntil(10_000) {
            taggedTexts("card.target.heading") == listOf("German", "English")
        }
    }

    // ---- AC4: no callback, no selector ------------------------------------------

    @Test
    fun noSelectorWithoutCallback() {
        composeRule.setContent {
            MaterialTheme {
                // A completed card, and no target switch supplied: the host
                // sees no control that would do nothing.
                LookupResult(
                    state = LookupScreenState(
                        lookup = LookupState.Complete(
                            CompleteEvent(card = sampleCard(), servedFrom = "stored"),
                        ),
                    ),
                    targets = TargetVisibility.BOTH,
                    onRetry = {},
                    onEdit = null,
                )
            }
        }

        composeRule.onNodeWithTag("lookup.complete").assertExists()
        composeRule.onNodeWithTag("target.both").assertDoesNotExist()
        composeRule.onNodeWithTag("target.german").assertDoesNotExist()
        composeRule.onNodeWithTag("target.english").assertDoesNotExist()
    }

    // ---- The history card carries the same switch -------------------------------

    @Test
    fun historyCardShowsSelector() {
        composeRule.setContent {
            MaterialTheme {
                HistoryCardScreen(
                    state = HistoryScreenState(selectedCard = sampleCard()),
                    targets = TargetVisibility.BOTH,
                    onEdit = {},
                    onBack = {},
                    onTargetsChange = {},
                )
            }
        }

        composeRule.onNodeWithTag("target.both").assertExists()
    }

    private companion object {
        const val PHRASE = "делать из мухи слона"
        const val CARD_ID = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"
    }
}