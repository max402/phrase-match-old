package dev.phrasematch.android.sharing

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.inputmethod.InputMethodManager
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.fixture.FixtureBackend
import dev.phrasematch.android.fixture.TestAppContainer
import java.io.Closeable
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-88: the incoming-text integration cases (issue #88).
 *
 * The compact activity's unit-level rules are pinned by `TextLookupActivityTest`
 * and `IncomingTextParserTest`; these are the ticket's separate integration
 * cases through the real activities over the [TestAppContainer] seam and the
 * gated [FixtureBackend]:
 *
 * - an **explicit submission** in the compact activity is the one act that
 *   sends — it completes the shared lookup — and afterwards the main
 *   activity's own draft field is unchanged (AC4): the hand-off prefilled a
 *   different field on a different view model, and it is gone;
 * - a finished shared lookup returns **no replacement text** to the origin
 *   selection: a caller that started the activity for a result gets the
 *   ordinary cancelled result with no data — not even `EXTRA_PROCESS_TEXT` —
 *   even when the shared lookup completed first.
 *
 * Acceptance criteria:
 * - AC4  the incoming-text integration test leaves the main activity's draft
 *        intact;
 * - the explicit submission sends exactly one request and completes;
 * - the origin selection receives no result text.
 */
@RunWith(AndroidJUnit4::class)
class IncomingTextIntegrationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val backends = mutableListOf<FixtureBackend>()
    private val containers = mutableListOf<TestAppContainer>()
    private val scenarios = mutableListOf<Closeable>()
    private val databaseNames = mutableListOf<String>()

    @After
    fun tearDown() {
        // Scenarios first (their activities read the container), then the
        // containers, then the servers — whose close reports an unclaimed
        // unexpected route, a failure the test must not swallow.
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

    // ---- AC4 plus the explicit submission: the main draft survives ---------------

    @Test
    fun anExplicitSharedSubmissionLeavesTheMainActivityDraftIntact() {
        val (fixture, _) = startFixture()
        fixture.enqueueFixture("mvp/job-stored.sse")

        val main = ActivityScenario.launch(MainActivity::class.java)
        scenarios += main
        composeRule.waitUntil(10_000) { exists("lookup.input") }

        // A draft in the main activity's own field, on its own view model.
        composeRule.onNodeWithTag("lookup.input").performTextInput(DRAFT)
        composeRule.waitUntil(10_000) { editableText() == DRAFT }
        assertEquals(0, fixture.requestCount)

        // The hand-off comes from the writing app, so it is started *from* the
        // main activity — which is stopped by it, never replaced by it.
        main.onActivity { activity ->
            activity.startActivity(handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, SHARE_PHRASE))
        }
        composeRule.waitUntil(10_000) { SHARE_PHRASE in fieldTexts() }
        // Receiving text sends nothing: the explicit submission is the only
        // act that does.
        assertEquals(0, fixture.requestCount)

        // The explicit submission on the compact screen: one request, and the
        // shared lookup completes from the stored fixture. Both screens hold
        // a `lookup.submit`, so the press picks the one on the shared
        // screen's own root.
        pressOnTheSharedScreen("lookup.submit")
        composeRule.waitUntil(10_000) { fixture.requestCount >= 2 }
        fixture.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        assertEquals(2, fixture.requestCount)

        press("shared.done")

        // Back on the main screen, its own field still holds the draft: the
        // hand-off prefilled a different field on a different view model, and
        // it is gone with the compact activity.
        // (The draft is what remains of the main screen's own work.)
        composeRule.waitUntil(10_000) {
            val texts = fieldTexts()
            texts.contains(DRAFT) && texts.none { it.contains(SHARE_PHRASE) }
        }
        assertEquals(2, fixture.requestCount)

        // The shared screen is fully gone before the test returns, so the
        // next test in the suite starts from a quiet activity stack.
        composeRule.waitUntil(10_000) { !exists("shared.done") }

        // And the keyboard this test's typing showed is hidden again, with
        // the hidden state waited for and the framework's re-evaluation of
        // the hide allowed to settle: a keyboard still up — or still being
        // re-evaluated — when the next test launches makes that test's first
        // back press land as an IME hide instead of reaching the screen,
        // which is the race this suite's back-press test loses.
        composeRule.waitForIdle()
        main.onActivity { activity ->
            val inputMethod =
                activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            inputMethod.hideSoftInputFromWindow(
                activity.window.decorView.applicationWindowToken,
                0,
            )
        }
        composeRule.waitUntil(10_000) {
            var visible = true
            main.onActivity { activity ->
                visible = WindowInsetsCompat.toWindowInsetsCompat(
                    activity.window.decorView.rootWindowInsets,
                ).isVisible(WindowInsetsCompat.Type.ime())
            }
            !visible
        }
        Thread.sleep(IMM_SETTLE_MILLIS)
    }

    // ---- No result text returned to the origin selection --------------------------

    @Test
    fun aCompletedSharedLookupReturnsNoReplacementTextToTheOrigin() {
        val (fixture, _) = startFixture()
        fixture.enqueueFixture("mvp/job-stored.sse")

        // A caller that wants a result back — which is how a text-selection
        // menu starts the compact activity.
        val scenario = ActivityScenario.launchActivityForResult<TextLookupActivity>(
            handOff(Intent.ACTION_PROCESS_TEXT, Intent.EXTRA_PROCESS_TEXT, PHRASE),
        )
        scenarios += scenario
        composeRule.waitUntil(10_000) { exists("lookup.input") && exists("shared.done") }

        // The explicit submission completes the shared lookup first: the
        // question is what leaving returns *after* there is something to
        // return.
        press("lookup.submit")
        composeRule.waitUntil(10_000) { fixture.requestCount >= 2 }
        fixture.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        assertEquals(2, fixture.requestCount)

        press("shared.done")
        composeRule.waitUntil(30_000) { runCatching { scenario.result }.isSuccess }

        // The ordinary cancelled result with no data at all: no replacement
        // text, not even `EXTRA_PROCESS_TEXT`, so the origin selection it
        // came from is kept.
        assertEquals(Activity.RESULT_CANCELED, scenario.result.resultCode)
        assertNull("the caller was handed replacement text", scenario.result.resultData)
        assertFalse(
            "the result carried EXTRA_PROCESS_TEXT",
            scenario.result.resultData?.hasExtra(Intent.EXTRA_PROCESS_TEXT) == true,
        )
    }

    // ---- Fixtures and helpers ------------------------------------------------------

    private fun startFixture(): Pair<FixtureBackend, TestAppContainer> {
        val fixture = FixtureBackend(instrumentation.context.assets)
        val url = fixture.start()
        backends += fixture
        val name = "incoming-text-integration-test-${UUID.randomUUID()}"
        databaseNames += name
        val container = TestAppContainer(
            databaseName = name,
            endpoint = BackendEndpoint.parse(url.toString()),
            initiallyOffline = false,
        )
        containers += container
        return fixture to container
    }

    /** An intent aimed at the compact activity, as another app's chooser would
     *  build one: the action, `text/plain`, and that action's own extra. */
    private fun handOff(action: String, extraName: String, text: String): Intent =
        Intent(instrumentation.targetContext, TextLookupActivity::class.java)
            .setAction(action)
            .setType(PLAIN_TEXT)
            .putExtra(extraName, text)

    /** Every node carrying [tag]. An activity the platform has stopped and not
     *  yet recreated owns no compose root at all, and the semantics read
     *  reports that as an error rather than as no nodes — during a hand-off
     *  between two activities that is simply "not yet", so only that case
     *  reads as no nodes. */
    private fun nodesWithTag(tag: String): List<SemanticsNode> =
        try {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes()
        } catch (betweenActivities: IllegalStateException) {
            if (betweenActivities.message?.startsWith(NO_COMPOSE_HIERARCHIES) == true) {
                emptyList()
            } else {
                throw betweenActivities
            }
        }

    private fun exists(tag: String): Boolean = nodesWithTag(tag).isNotEmpty()

    /** The editable text of every `lookup.input` field, one entry per field:
     *  two fields at once means two activities are on screen — the main one
     *  and the compact one — each with its own view model. */
    private fun fieldTexts(): List<String> =
        nodesWithTag("lookup.input")
            .map { node -> node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty() }

    private fun editableText(): String = fieldTexts().joinToString(separator = "")

    /** Press a control through its click semantics rather than a touch: the
     *  compact column scrolls, so a button can sit below the fold. */
    private fun press(tag: String) {
        composeRule.onNodeWithTag(tag)
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    /** Press the [tag] control that belongs to the compact screen's own
     *  compose root: while the main activity is stopped behind it, both
     *  screens are composed and a shared tag such as `lookup.submit` is
     *  ambiguous, so the candidate on the root that also holds `shared.done`
     *  is the one this presses. */
    private fun pressOnTheSharedScreen(tag: String) {
        val sharedRoots = nodesWithTag("shared.done").map { it.rootId() }
        val candidates = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes()
        val index = candidates.indexOfFirst { it.rootId() in sharedRoots }
        assertTrue(
            "no $tag on the shared screen among ${candidates.size} candidate(s)",
            index >= 0,
        )
        composeRule.onAllNodesWithTag(tag)[index]
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    /** The id of this node's semantics root, so two nodes can be compared for
     *  belonging to the same compose root. */
    private fun SemanticsNode.rootId(): Int {
        var node = this
        while (node.parent != null) node = node.parent!!
        return node.id
    }

    private companion object {
        /** The pause that lets the IME state machine finish re-evaluating a
         *  hide before the next test launches. */
        const val IMM_SETTLE_MILLIS = 2_000L

        const val PLAIN_TEXT = "text/plain"
        const val PHRASE = "делать из мухи слона"
        const val SHARE_PHRASE = "копаться в грязном белье"
        const val DRAFT = "закрутить гайки"

        /** The wording the compose semantics read reports for a process with no
         *  compose root. */
        const val NO_COMPOSE_HIERARCHIES = "No compose hierarchies found"
    }
}