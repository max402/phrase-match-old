package dev.phrasematch.android.sharing

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.text.style.UnderlineSpan
import android.text.SpannableString
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.fixture.FixtureBackend
import dev.phrasematch.android.fixture.TestAppContainer
import java.io.Closeable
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
 * GH-58/11 on device: the compact activity another app opens (issue #85).
 *
 * Every test here launches the real [TextLookupActivity] with a real [Intent]
 * over the [TestAppContainer]'s production `AppContainer`, pointed at the gated
 * [FixtureBackend]: so the platform's own intent resolution, the activity's own
 * reading of extras and `ClipData`, the real per-activity [SharedLookupHost] and
 * [LookupViewModel][dev.phrasematch.android.lookup.LookupViewModel], the real
 * OkHttp client and the real Room database are what run. The pure
 * [IncomingTextParser] rules are pinned without a device by
 * `IncomingTextParserTest`; this suite is where the values that feed them — the
 * extras, the clip's representations, a repeat delivery, a rotation, the result
 * the caller is handed — come from the platform itself.
 *
 * Acceptance criteria:
 * - AC1  both platform actions resolve to this activity;
 * - AC2  each action reads its own extra;
 * - AC3  a styled `CharSequence` arrives as plain editable text;
 * - AC4  one value in the extra and in an identical clip item is one hand-off;
 * - AC5  a second clip item, and a clip item that carries a URI, are refused;
 * - AC6  receiving text sends nothing;
 * - AC7  shared text is judged by the main phrase-admission rule;
 * - AC8  a completed shared lookup appears in the device history the main
 *        activity shows;
 * - AC9  a completed shared card stays readable offline;
 * - AC10 an unconfigured installation offers Settings;
 * - AC11 rotation keeps the writer's own edits and the running lookup;
 * - AC12 a new intent retires the previous shared lookup;
 * - AC13 Done and Back finish with no replacement text;
 * - AC14 the main activity's own draft survives a shared lookup untouched;
 * - AC16 this suite and `IncomingTextParserTest` pass.
 */
@RunWith(AndroidJUnit4::class)
class TextLookupActivityTest {

    // One Compose rule for the class: the compact screen's semantics are picked
    // up from the launched activity's compose root exactly as the lookup suite
    // picks up MainActivity's.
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

    // ---- Fixtures and launch helpers ------------------------------------------

    private fun startFixture(): Pair<FixtureBackend, TestAppContainer> {
        val backend = FixtureBackend(instrumentation.context.assets)
        val url = backend.start()
        backends += backend
        val name = "text-lookup-activity-test-${UUID.randomUUID()}"
        databaseNames += name
        val container = TestAppContainer(
            databaseName = name,
            endpoint = BackendEndpoint.parse(url.toString()),
            initiallyOffline = false,
        )
        containers += container
        return backend to container
    }

    /** An intent aimed at this component, as another app's chooser would build
     *  one: the action, `text/plain`, and that action's own extra. */
    private fun handOff(action: String, extraName: String, text: CharSequence?): Intent =
        Intent(instrumentation.targetContext, TextLookupActivity::class.java)
            .setAction(action)
            .setType(PLAIN_TEXT)
            .putExtra(extraName, text)

    /** Launch the compact activity and wait for its own screen. Both tags are
     *  required because a test may already hold a main-activity field on screen:
     *  `shared.done` is the compact screen's own control. */
    private fun launchShared(intent: Intent): ActivityScenario<TextLookupActivity> {
        val scenario = ActivityScenario.launch<TextLookupActivity>(intent)
        scenarios += scenario
        composeRule.waitUntil(10_000) { exists("lookup.input") && exists("shared.done") }
        return scenario
    }

    /** Launch the compact activity as a caller that wants a result back — which
     *  is how a text-selection menu starts it — and wait for its screen. */
    private fun launchSharedForResult(intent: Intent): ActivityScenario<TextLookupActivity> {
        val scenario = ActivityScenario.launchActivityForResult<TextLookupActivity>(intent)
        scenarios += scenario
        composeRule.waitUntil(10_000) { exists("lookup.input") && exists("shared.done") }
        return scenario
    }

    /** The result the finished compact activity handed back. [Espresso.pressBack]
     *  and a Done click both finish the activity, so the wait is on the delivery
     *  rather than on any node. */
    private fun awaitResult(scenario: ActivityScenario<TextLookupActivity>) {
        composeRule.waitUntil(30_000) { runCatching { scenario.result }.isSuccess }
    }

    /** Every node carrying [tag]. An activity the platform has stopped and not yet
     *  recreated owns no compose root at all, and the semantics read reports that as
     *  an error rather than as no nodes — during a hand-off between two activities
     *  that is simply "not yet", so only that case reads as no nodes. */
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

    /** The editable text of every `lookup.input` field, one entry per field, as
     *  the semantics configuration reports it. Two fields at once means two
     *  activities are on screen — the main one and the compact one — each with its
     *  own view model, which is the point AC14 states. */
    private fun fieldTexts(): List<String> =
        nodesWithTag("lookup.input")
            .map { node -> node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty() }

    /** The text of the one `lookup.input` field the compact screen holds. */
    private fun editableText(): String = fieldTexts().joinToString(separator = "")

    /** The visible texts of every node carrying [tag], in traversal order. */
    private fun taggedTexts(tag: String): List<String> =
        nodesWithTag(tag).map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        }

    /** The wording the compact screen reported for a refused hand-off. */
    private fun errorText(): String = taggedTexts("share.error").joinToString(separator = "")

    /** Press a control through its click semantics rather than a touch: the
     *  compact column scrolls, so a button can sit below the fold. */
    private fun press(tag: String) {
        composeRule.onNodeWithTag(tag)
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    private fun submit() = press("lookup.submit")

    /** The device-history rows the app's own store holds — the same store the
     *  main activity's history screen reads, because both activities share the
     *  one application container. */
    private fun deviceHistory(container: TestAppContainer): List<String> = runBlocking {
        container.session.store.deviceHistory().first().map { entry -> entry.phrase }
    }

    // ---- AC1: both platform actions resolve to this activity -------------------

    @Test
    fun bothPlatformActionsResolveToTheShareActivity() {
        val pm = instrumentation.targetContext.packageManager
        listOf(Intent.ACTION_SEND, Intent.ACTION_PROCESS_TEXT).forEach { action ->
            val intent = Intent(action)
                .setType(PLAIN_TEXT)
                .setPackage(instrumentation.targetContext.packageName)
            val resolved = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            val name = requireNotNull(resolved)?.activityInfo?.name
            assertEquals(TextLookupActivity::class.java.name, name)
        }
    }

    // ---- AC2, AC3, AC6: each action reads its own extra, and nothing is sent ---

    @Test
    fun shareReadsItsOwnExtraAndSendsNothing() {
        val (backend, _) = startFixture()
        launchShared(handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, SHARE_PHRASE))

        assertEquals(SHARE_PHRASE, editableText())
        assertTrue("the share screen reported an error", !exists("share.error"))
        assertEquals(0, backend.requestCount)
    }

    @Test
    fun textSelectionReadsItsOwnExtraAndSendsNothing() {
        val (backend, _) = startFixture()
        launchShared(handOff(Intent.ACTION_PROCESS_TEXT, Intent.EXTRA_PROCESS_TEXT, PHRASE))

        assertEquals(PHRASE, editableText())
        assertTrue("the share screen reported an error", !exists("share.error"))
        assertEquals(0, backend.requestCount)
    }

    @Test
    fun aStyledCharSequenceArrivesAsPlainText() {
        val (backend, _) = startFixture()
        // A styled span from the originating app — a selection copy carries
        // them — becomes the field's plain characters: the spans describe
        // presentation, and the phrase is the text.
        val styled = SpannableString(PHRASE).apply { setSpan(UnderlineSpan(), 0, length, 0) }
        launchShared(handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, styled))

        assertEquals(PHRASE, editableText())
        assertEquals(0, backend.requestCount)
    }

    // ---- AC4, AC5: the clip's representations ---------------------------------

    @Test
    fun oneValueInTheExtraAndInTheClipIsOneHandOff() {
        val (backend, _) = startFixture()
        val intent = handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, SHARE_PHRASE)
            .apply { clipData = ClipData.newPlainText("t", SHARE_PHRASE) }
        launchShared(intent)

        assertEquals(SHARE_PHRASE, editableText())
        assertTrue("a duplicated representation was refused", !exists("share.error"))
        assertEquals(0, backend.requestCount)
    }

    @Test
    fun aSecondIndependentClipItemIsRefused() {
        val (backend, _) = startFixture()
        val clip = ClipData.newPlainText("t", SHARE_PHRASE).apply { addItem(ClipData.Item(OTHER)) }
        val intent = handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, SHARE_PHRASE)
            .apply { clipData = clip }
        launchShared(intent)

        assertTrue("two independent items were accepted", exists("share.error"))
        assertEquals("", editableText())
        assertEquals(0, backend.requestCount)
    }

    @Test
    fun aClipItemCarryingAUriIsRefusedAsAnAttachment() {
        val (backend, _) = startFixture()
        // Text *and* a URI on one item: the URI is why the hand-off was made, and
        // this activity refuses it as an attachment rather than reading the text
        // and dropping the URI — and it never opens the URI.
        val attached = ClipData.Item(SHARE_PHRASE, null, null, Uri.parse("content://files/1"))
        val clip = ClipData(ClipDescription("t", arrayOf(PLAIN_TEXT)), attached)
        val intent = handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, SHARE_PHRASE)
            .apply { clipData = clip }
        launchShared(intent)

        assertTrue("an attached item was accepted", exists("share.error"))
        val shown = errorText()
        assertTrue("the refusal said nothing", shown.isNotEmpty())
        assertTrue("the refusal echoed the shared text: \"$shown\"", !shown.contains(SHARE_PHRASE))
        assertEquals("", editableText())
        assertEquals(0, backend.requestCount)
    }

    // ---- AC7: the shared text goes through the main phrase rule ----------------

    @Test
    fun blankSharedTextIsRefusedByThePhraseRuleAndSendsNothing() {
        val (backend, _) = startFixture()
        launchShared(handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, "   "))
        assertEquals("   ", editableText())

        submit()
        composeRule.waitUntil(10_000) { exists("failure.message") }

        // The same words the typed path uses, and no request: the shared text
        // earned no more leniency than a typed one would.
        assertEquals(0, backend.requestCount)
    }

    // ---- AC6, AC8: an explicit submission is the only thing that sends ---------

    @Test
    fun anExplicitSubmissionSendsOneJobAndRecordsOneHistoryRow() {
        val (backend, container) = startFixture()
        backend.enqueueFixture("mvp/job-stored.sse")
        launchShared(handOff(Intent.ACTION_PROCESS_TEXT, Intent.EXTRA_PROCESS_TEXT, PHRASE))
        assertEquals(0, backend.requestCount)

        submit()
        composeRule.waitUntil(10_000) { backend.requestCount >= 2 }
        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        assertEquals(2, backend.requestCount)

        // A completed shared lookup belongs to the shared store, so the main
        // activity's history shows it too.
        composeRule.waitUntil(10_000) { deviceHistory(container).size == 1 }
        assertEquals(listOf(PHRASE), deviceHistory(container))
    }

    // ---- AC9: a completed shared card stays readable offline -------------------

    @Test
    fun aCompletedSharedCardStaysReadableOffline() {
        val (backend, container) = startFixture()
        backend.enqueueFixture("mvp/job-stored.sse")
        // The cache keys on the card's own phrase, so this is the phrase whose
        // completed card the device can answer a second submission from.
        launchShared(handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, PHRASE))

        submit()
        composeRule.waitUntil(10_000) { backend.requestCount >= 2 }
        backend.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        // The completion's own write, landed: it is what the offline resubmit reads.
        composeRule.waitUntil(10_000) { deviceHistory(container).isNotEmpty() }

        container.setOffline(true)
        submit()
        // Only the offline resubmit produces these two together: the completed card
        // still on screen before it carries neither the snapshot label nor a failure.
        composeRule.waitUntil(10_000) { exists("lookup.cached") && exists("failure.message") }

        // The device's own copy is what is on screen, and nothing left the device.
        assertTrue("the first answer is still on screen", !exists("lookup.complete"))
        assertEquals(2, backend.requestCount)
    }

    // ---- AC11: rotation keeps the writer's edits and the running lookup --------

    @Test
    fun rotationPreservesEditedTextAndTheActiveLookup() {
        val (backend, _) = startFixture()
        backend.enqueueFixture("mvp/job-generated.sse")
        val scenario = launchShared(handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, SHARE_PHRASE))

        submit()
        composeRule.waitUntil(10_000) { backend.requestCount >= 2 }
        composeRule.waitUntil(10_000) { exists("lookup.progress") }

        // The writer edits the shared text while the lookup is still running.
        composeRule.onNodeWithTag("lookup.input").performTextReplacement(EDITED)

        scenario.recreate()
        composeRule.waitUntil(10_000) { exists("lookup.input") && exists("shared.done") }

        // Their own text, not the hand-off's, and the same request still in
        // flight — sent once, not re-sent by the recreation.
        assertEquals(EDITED, editableText())
        assertTrue("the recreation dropped the running lookup", exists("lookup.progress"))
        assertEquals(2, backend.requestCount)

        backend.releasePreview()
        backend.releaseTerminal()
    }

    // ---- AC12: a new intent retires the previous shared lookup -----------------

    @Test
    fun aNewIntentRetiresThePreviousSharedLookup() {
        val (backend, _) = startFixture()
        backend.enqueueFixture("mvp/job-generated.sse")
        val intent = handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, SHARE_PHRASE)
        val scenario = launchShared(intent)

        submit()
        composeRule.waitUntil(10_000) { backend.requestCount >= 2 }
        composeRule.waitUntil(10_000) { exists("lookup.progress") }

        // A second share while this screen is up: same component, action and
        // type — the only difference is the text — so the running instance takes
        // it as a new hand-off rather than a repaint.
        val newIntent = handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, OTHER)
        scenario.onActivity { activity ->
            instrumentation.callActivityOnNewIntent(activity, newIntent)
        }

        composeRule.waitUntil(10_000) { editableText() == OTHER }
        // The retired hand-off has nothing left to show and nothing left to send.
        assertTrue("the retired lookup is still on screen", !exists("lookup.progress"))
        assertEquals(2, backend.requestCount)
    }

    // ---- AC13: leaving returns nothing the caller did not ask for --------------

    @Test
    fun doneFinishesWithNoReplacementText() {
        startFixture()
        val scenario = launchSharedForResult(
            handOff(Intent.ACTION_PROCESS_TEXT, Intent.EXTRA_PROCESS_TEXT, PHRASE),
        )

        press("shared.done")
        awaitResult(scenario)

        assertEquals(Activity.RESULT_CANCELED, scenario.result.resultCode)
        assertEquals(null, scenario.result.resultData)
    }

    @Test
    fun backFinishesWithNoReplacementText() {
        startFixture()
        val scenario = launchSharedForResult(
            handOff(Intent.ACTION_PROCESS_TEXT, Intent.EXTRA_PROCESS_TEXT, PHRASE),
        )

        // The back key does what Done does, under this activity's own callback.
        Espresso.pressBackUnconditionally()
        awaitResult(scenario)

        assertEquals(Activity.RESULT_CANCELED, scenario.result.resultCode)
        assertEquals(null, scenario.result.resultData)
    }

    // ---- AC10: an unconfigured installation offers Settings --------------------

    @Test
    fun anUnconfiguredSharedLookupOffersSettings() {
        val (_, container) = startFixture()
        // An explicit clear: the installation has no backend at all.
        runBlocking { container.appContainer.apply(AppSettings(baseUrl = null)) }

        launchShared(handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, SHARE_PHRASE))
        submit()
        composeRule.waitUntil(10_000) { exists("failure.message") }

        composeRule.waitUntil(10_000) { exists("navigation.settings") }
        press("navigation.settings")
        composeRule.waitUntil(10_000) { exists("settings.url") }

        // Back leaves Settings again, on the compact screen it came from.
        Espresso.pressBackUnconditionally()
        composeRule.waitUntil(10_000) { exists("shared.done") }
    }

    // ---- AC14: the main activity's own work is untouched -----------------------

    @Test
    fun aSharedLookupLeavesTheMainActivitysDraftIntact() {
        val (backend, _) = startFixture()
        val main = ActivityScenario.launch(MainActivity::class.java)
        scenarios += main
        composeRule.waitUntil(10_000) { exists("lookup.input") }

        // A draft in the main activity's own field, on its own view model.
        composeRule.onNodeWithTag("lookup.input").performTextInput(DRAFT)
        composeRule.waitUntil(10_000) { editableText() == DRAFT }
        assertEquals(0, backend.requestCount)

        // The hand-off comes from the writing app, so it is started *from* the main
        // activity — which is stopped by it, never replaced by it.
        main.onActivity { activity ->
            activity.startActivity(handOff(Intent.ACTION_SEND, Intent.EXTRA_TEXT, SHARE_PHRASE))
        }
        composeRule.waitUntil(10_000) { SHARE_PHRASE in fieldTexts() }

        press("shared.done")

        // Back on the main screen, its own field still holds the draft: the hand-off
        // prefilled a different field on a different view model, and it is gone.
        composeRule.waitUntil(10_000) {
            val texts = fieldTexts()
            texts.contains(DRAFT) && !texts.any { text -> text.contains(SHARE_PHRASE) }
        }
        assertEquals(0, backend.requestCount)
    }

    private companion object {
        const val PLAIN_TEXT = "text/plain"
        const val PHRASE = "делать из мухи слона"
        const val SHARE_PHRASE = "копаться в грязном белье"
        const val OTHER = "водить за нос"
        const val EDITED = "копаться в чистом белье"
        const val DRAFT = "закрутить гайки"

        /** The wording the compose semantics read reports for a process with no compose root. */
        const val NO_COMPOSE_HIERARCHIES = "No compose hierarchies found"
    }
}
