package dev.phrasematch.android.lookup

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.fixture.FixtureBackend
import dev.phrasematch.android.fixture.TestAppContainer
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-88: the deterministic emulator smoke — a streamed lookup and an offline
 * reopening through the actual app (issue #88).
 *
 * One test, two phases, on the real [MainActivity] over the [TestAppContainer]
 * seam and the gated [FixtureBackend]:
 *
 * 1. **The lookup.** The generated contract fixture is submitted in the main
 *    activity, and the exchange is observed stage by stage behind the server's
 *    own gates: progress while both gates are closed, the preliminary preview
 *    after [FixtureBackend.releasePreview], and the completed card with both
 *    expected final variants — the German and the English mountain/molehill
 *    ones — after [FixtureBackend.releaseTerminal]. Each stage is asserted
 *    before the next gate opens, so progress, preview and completion are
 *    observed *in that order* (AC2).
 * 2. **The offline reopening.** The dependencies are closed and recreated with
 *    the *same* Room database file — the same constructor, the same
 *    [TestAppContainer.databaseName] — and the device reports offline. The
 *    previous device history item is opened from the app's own history screen,
 *    and the card it points to is the same card from the file-backed database,
 *    with [FixtureBackend.requestCount] unchanged: zero new requests
 *    (AC3).
 *
 * The ticket's worked example, end to end: делать из мухи слона → German and
 * English mountain/molehill variants → the same card from history after the
 * offline recreation, with the request count unchanged.
 *
 * Acceptance criteria:
 * - AC1  this named smoke executes and passes on the emulator;
 * - AC2  it observes progress, preview and completion in that order;
 * - AC3  the offline reopen uses the same file-backed database and makes zero
 *        new requests.
 */
@RunWith(AndroidJUnit4::class)
class LookupSmokeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private var backend: FixtureBackend? = null
    private var databaseName: String = ""
    private var container: TestAppContainer? = null
    private var scenario: ActivityScenario<MainActivity>? = null

    @After
    fun tearDown() {
        // Scenarios first (their activities read the container), then the
        // containers (their database must close before its file goes), then
        // the servers — whose close reports an unclaimed unexpected route,
        // a failure the test must not swallow.
        runCatching { scenario?.close() }
        scenario = null
        val closedContainer = runCatching { container?.close() }
        container = null
        val closedBackend = runCatching { backend?.close() }
        backend = null
        if (databaseName.isNotEmpty()) {
            runCatching { instrumentation.targetContext.getDatabasePath(databaseName).delete() }
            databaseName = ""
        }
        listOf(closedContainer, closedBackend)
            .filter { it.isFailure }
            .forEach { throw it.exceptionOrNull()!! }
    }

    @Test
    fun lookupAndOfflineHistory() {
        // ---- Phase 1: the streamed lookup in the main activity -----------------

        val fixture = FixtureBackend(instrumentation.context.assets)
        val endpoint = fixture.start()
        backend = fixture
        databaseName = "lookup-smoke-test-${UUID.randomUUID()}"
        container = TestAppContainer(
            databaseName = databaseName,
            endpoint = BackendEndpoint.parse(endpoint.toString()),
            initiallyOffline = false,
        )
        fixture.enqueueFixture("mvp/job-generated.sse")
        launchApp()

        // Submit the generated fixture in the main activity.
        typePhrase(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        composeRule.waitUntil(10_000) { backend!!.requestCount >= 2 }

        // Progress first: both gates are still closed, so neither the preview
        // nor the completion can have gone out, and the cancellation control
        // stands beside the in-flight request.
        composeRule.waitUntil(10_000) { exists("lookup.progress") }
        composeRule.onNodeWithTag("lookup.cancel").assertExists()
        composeRule.onNodeWithTag("lookup.preview").assertDoesNotExist()
        composeRule.onNodeWithTag("lookup.complete").assertDoesNotExist()

        // The preliminary result: the preview gate opens, the previewed variant
        // is on screen, and the terminal frame is still behind its own gate.
        fixture.releasePreview()
        composeRule.waitUntil(10_000) { exists("lookup.preview") }
        composeRule.onNodeWithTag("lookup.complete").assertDoesNotExist()
        composeRule.onNodeWithTag("preview.preliminary").assertExists()
        composeRule.onNodeWithTag("preview.meaning")
            .assertTextContains(PREVIEW_MEANING)
        assertTrue(
            "the previewed variant is not on screen",
            taggedTexts("card.variant.phrase").any { it.contains(GERMAN_VARIANT) },
        )

        // The terminal frame: the completed card carries both expected final
        // variants — the German and the English mountain/molehill ones.
        fixture.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        val completedVariants = taggedTexts("card.variant.phrase")
        assertTrue(
            "the German variant is missing from the completed card: $completedVariants",
            completedVariants.any { it.contains(GERMAN_VARIANT) },
        )
        assertTrue(
            "the English variant is missing from the completed card: $completedVariants",
            completedVariants.any { it.contains(ENGLISH_VARIANT) },
        )
        assertEquals(2, fixture.requestCount)

        // The completion's own write, landed in the device store: it is the
        // history item the offline reopen below opens.
        composeRule.waitUntil(10_000) { deviceHistory().size == 1 }

        // ---- Phase 2: close the dependencies, reopen the same file offline -----

        // The same Room database file, the same endpoint, and a device that
        // reports offline before the first request: reopening is the same
        // constructor called again, which is the reopen rule TestAppContainer
        // documents.
        runCatching { scenario?.close() }
        scenario = null
        runCatching { container?.close() }
        val reopened = TestAppContainer(
            databaseName = databaseName,
            endpoint = BackendEndpoint.parse(endpoint.toString()),
            initiallyOffline = true,
        )
        container = reopened
        assertTrue("the reopened device does not report offline", reopened.isOffline)

        launchApp()

        // Open the previous device history item. The row's phrase text node
        // is absorbed into the row's merged click semantics, so its tag is
        // read through the unmerged tree.
        press("navigation.history")
        composeRule.waitUntil(10_000) { existsUnmerged("history.row.phrase") }
        // The offline status stands beside the rows the file still holds.
        composeRule.onNodeWithTag("history.offline").assertExists()
        assertEquals(listOf(PHRASE), unmergedTaggedTexts("history.row.phrase"))

        composeRule.onAllNodesWithTag("history.row")[0].performClick()
        composeRule.waitUntil(10_000) { exists("history.card") }

        // The same card from the file-backed database — the submitted phrase
        // and both expected final variants — and the reopen made no request:
        // the request count of the one streamed lookup is the whole count.
        composeRule.onNodeWithTag("card.source.phrase").assertTextContains(PHRASE)
        val reopenedVariants = taggedTexts("card.variant.phrase")
        assertTrue(
            "the reopened card lost the German variant: $reopenedVariants",
            reopenedVariants.any { it.contains(GERMAN_VARIANT) },
        )
        assertTrue(
            "the reopened card lost the English variant: $reopenedVariants",
            reopenedVariants.any { it.contains(ENGLISH_VARIANT) },
        )
        assertEquals(2, fixture.requestCount)
    }

    // ---- Helpers ----------------------------------------------------------------

    private fun launchApp() {
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        composeRule.waitUntil(10_000) { exists("lookup.input") }
    }

    private fun typePhrase(phrase: String) {
        composeRule.onNodeWithTag("lookup.input").performTextInput(phrase)
    }

    private fun exists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** Whether a node carrying [tag] exists in the *unmerged* tree: a history
     *  row's phrase text node is absorbed into the row's merged click
     *  semantics, so its own tag is only readable unmerged. */
    private fun existsUnmerged(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()

    /** The visible texts of every node carrying [tag] in the unmerged tree. */
    private fun unmergedTaggedTexts(tag: String): List<String> =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        }

    /** The visible texts of every node carrying [tag], in traversal order. */
    private fun taggedTexts(tag: String): List<String> =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        }

    /** Press a control through its click semantics rather than a touch. */
    private fun press(tag: String) {
        composeRule.onNodeWithTag(tag)
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    /** The device-history rows the reopened store holds, as they were kept. */
    private fun deviceHistory(): List<String> = runBlocking {
        requireNotNull(container).session.store.deviceHistory().first().map { it.phrase }
    }

    private companion object {
        const val PHRASE = "делать из мухи слона"
        const val PREVIEW_MEANING =
            "To blow up a trivial matter into a big issue: treating a small problem as if it were huge."
        const val GERMAN_VARIANT = "aus einer Mücke einen Elefanten machen"
        const val ENGLISH_VARIANT = "to make a mountain out of a molehill"
    }
}