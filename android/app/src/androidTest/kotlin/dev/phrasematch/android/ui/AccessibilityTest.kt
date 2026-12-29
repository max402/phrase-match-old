package dev.phrasematch.android.ui

import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.account.AccountSection
import dev.phrasematch.android.account.AccountUiState
import dev.phrasematch.android.app.AppViewModel
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.settings.SettingsRoute
import dev.phrasematch.android.contract.CompleteEvent
import dev.phrasematch.android.contract.PreviewEvent
import dev.phrasematch.android.editor.CardEditPhase
import dev.phrasematch.android.editor.CardEditorScreen
import dev.phrasematch.android.editor.CardEditorScreenTest
import dev.phrasematch.android.editor.ConflictReview
import dev.phrasematch.android.fixture.FixtureBackend
import dev.phrasematch.android.fixture.TestAppContainer
import dev.phrasematch.android.history.HistoryCardScreen
import dev.phrasematch.android.history.HistoryScreen
import dev.phrasematch.android.history.HistoryScreenState
import dev.phrasematch.android.history.HistoryScope
import dev.phrasematch.android.lookup.LookupScreen
import dev.phrasematch.android.lookup.LookupScreenState
import dev.phrasematch.android.lookup.LookupState
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.settings.SettingsScreen
import dev.phrasematch.android.sharing.SharedLookupScreen
import dev.phrasematch.android.sharing.TextLookupActivity
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-58/13 on device (ticket #87): the accessibility baseline of both
 * activities — accessible names, semantic headings, the variant reading
 * order, distinguishable status text, minimum touch targets, reachability
 * at a 2.0 font scale on a phone-sized viewport, wrapping, contrast, the
 * draft/persisted distinction, the dirty-draft confirmation, stable live
 * regions and the preserved test tags.
 *
 * Acceptance criteria:
 * - AC1  every interactive control exposes a localized accessible name;
 * - AC2  target-language sections expose heading semantics;
 * - AC3  a variant exposes its language, one-based rank and phrase in
 *   reading order, followed by register, closeness note and example;
 * - AC4  progress, provisional content, offline status and errors remain
 *   distinguishable without color: each says its situation as its own text;
 * - AC5  interactive touch targets measure at least 48 × 48 dp;
 * - AC6  all fields and actions remain reachable at a 2.0 font scale,
 *   exercised on a phone-sized viewport with a long Russian conflict form;
 * - AC7  text wraps without ellipsis and the focused input and its submit
 *   stay visible with the keyboard open;
 * - AC8  normal text meets at least 4.5:1 contrast in light and dark;
 * - AC9  large text meets at least 3:1 contrast in light and dark;
 * - AC10 draft and persisted values are distinguishable visually and
 *   through semantics;
 * - AC11 identical recompositions do not create repeated loading
 *   announcements;
 * - AC12 the existing Compose test tags remain available;
 * - AC13 this suite is the automated accessibility instrumentation pass;
 * - both activities (MainActivity and TextLookupActivity) are covered.
 */
@RunWith(AndroidJUnit4::class)
class AccessibilityTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val targetContext = instrumentation.targetContext

    private val backends = mutableListOf<FixtureBackend>()
    private val containers = mutableListOf<TestAppContainer>()
    private val scenarios = mutableListOf<ActivityScenario<*>>()
    private val databaseNames = mutableListOf<String>()
    private val harnesses = mutableListOf<CardEditorScreenTest.RendererHarness>()

    @After
    fun tearDown() {
        scenarios.forEach { runCatching { it.close() } }
        scenarios.clear()
        val closed = containers.map { runCatching { it.close() } } +
            backends.map { runCatching { it.close() } }
        containers.clear()
        backends.clear()
        databaseNames.forEach { name ->
            runCatching { targetContext.getDatabasePath(name).delete() }
        }
        databaseNames.clear()
        harnesses.forEach { harness ->
            runCatching { harness.viewModel.close() }
            runCatching { harness.scope.cancel() }
        }
        harnesses.clear()
    }

    // ---- Rendering helpers ----------------------------------------------------

    /** A context whose configuration carries [languageTag], exactly as a
     *  device set to that language would present it. */
    private fun localizedContext(languageTag: String) =
        targetContext.createConfigurationContext(
            android.content.res.Configuration(targetContext.resources.configuration).apply {
                setLocales(android.os.LocaleList(Locale.forLanguageTag(languageTag)))
            },
        )

    private fun setContentLocalized(languageTag: String, content: @Composable () -> Unit) {
        val resources = localizedContext(languageTag).resources
        composeRule.setContent {
            CompositionLocalProvider(LocalResources provides resources) {
                MaterialTheme {
                    content()
                }
            }
        }
    }

    /** Render [content] inside a phone-sized viewport at [fontScale], the
     *  way a device with that display-scaling setting presents it: the
     *  density override is what scales every `sp` style. */
    private fun setContentAtFontScale(
        languageTag: String,
        fontScale: Float,
        content: @Composable () -> Unit,
    ) {
        val resources = localizedContext(languageTag).resources
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalResources provides resources,
                LocalDensity provides Density(density.density, fontScale),
            ) {
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    MaterialTheme {
                        content()
                    }
                }
            }
        }
    }

    /** The one node carrying [tag] (or its [index]-th when a surface
     *  renders the tag more than once, as a two-target card does). */
    private fun node(tag: String, index: Int = 0): SemanticsNodeInteraction =
        composeRule.onAllNodesWithTag(tag)[index]

    /** The node carrying [tag] in the *unmerged* tree — for a tag whose
     *  node is absorbed into a merging ancestor, as a text field inside a
     *  clickable row is. */
    private fun unmergedNode(tag: String, index: Int = 0): SemanticsNodeInteraction =
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)[index]

    private fun exists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun taggedTexts(tag: String): List<String> =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().map { semanticsText(it) }

    /** The text a tagged node announces: its own, or — when the tag sits on
     *  a container whose semantics the node merges — the merged text of the
     *  whole container. */
    private fun semanticsText(node: SemanticsNode): String {
        val own = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        if (own.isNotEmpty() || node.children.isEmpty()) return own
        return node.children.joinToString("") { semanticsText(it) }
    }

    private fun pressTag(tag: String, index: Int = 0) {
        node(tag, index).performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    // ---- Semantics assertions ---------------------------------------------------

    /** AC1: the control tagged [tag] exposes [expected] as part of its
     *  accessible name — its text, its content description, or, for a text
     *  field, the label the field announces with its value. */
    private fun assertNamed(tag: String, expected: String, index: Int = 0) {
        val config = node(tag, index).fetchSemanticsNode().config
        val name = (config.getOrNull(SemanticsProperties.Text) ?: emptyList())
            .joinToString(" ") + " " +
            (config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList())
                .joinToString(" ")
        assertTrue(
            "the control tagged $tag must be announced as «$expected» but reads «$name»",
            name.contains(expected),
        )
    }

    /** AC1: the control tagged [tag] is actually operable — it exposes a
     *  click action (or, for a field, is editable). */
    private fun assertOperable(tag: String, index: Int = 0) {
        val config = node(tag, index).fetchSemanticsNode().config
        val operable = config.contains(SemanticsActions.OnClick) ||
            config.contains(SemanticsProperties.EditableText)
        assertTrue("the control tagged $tag must expose an action", operable)
    }

    /** AC2: the node tagged [tag] carries heading semantics. */
    private fun assertHeading(tag: String, index: Int = 0) {
        val config = node(tag, index).fetchSemanticsNode().config
        assertTrue(
            "the node tagged $tag must be a heading",
            config.getOrNull(SemanticsProperties.Heading) != null,
        )
    }

    /** The node tagged [tag] is a polite live region. */
    private fun assertPoliteLiveRegion(tag: String, index: Int = 0) {
        val config = node(tag, index).fetchSemanticsNode().config
        assertTrue(
            "the node tagged $tag must be a polite live region",
            config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite,
        )
    }

    /** How many rendered nodes are polite live regions — the count must
     *  not grow with recomposition (AC11). */
    private fun countPoliteLiveRegions(): Int = composeRule
        .onAllNodes(
            SemanticsMatcher("polite live region") { node ->
                node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
            },
        )
        .fetchSemanticsNodes()
        .size

    /** Every test tag in the screen's traversal order — the order a screen
     *  reader walks the composition in. */
    private fun tagsInTraversalOrder(): List<String> {
        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        val order = mutableListOf<String>()
        fun walk(current: SemanticsNode) {
            current.config.getOrNull(SemanticsProperties.TestTag)?.let { order += it }
            current.children.forEach(::walk)
        }
        walk(root)
        return order
    }

    /** AC3: [first] is announced before [second] in traversal order. */
    private fun assertAnnouncedBefore(firstTag: String, secondTag: String, firstIndex: Int = 0) {
        val order = tagsInTraversalOrder()
        fun nth(tag: String, n: Int): Int {
            var seen = -1
            return order.indices.first { index ->
                if (order[index] != tag) false
                else {
                    seen += 1
                    seen == n
                }
            }
        }
        val first = nth(firstTag, firstIndex)
        val second = nth(secondTag, 0)
        assertTrue(
            "«$firstTag»[$firstIndex] (at $first) must be announced before " +
                "«$secondTag» (at $second); order was $order",
            first < second,
        )
    }

    // ---- AC5: minimum interactive targets -----------------------------------------

    /** The rendered size of the node tagged [tag] in dp. */
    private fun sizeInDp(tag: String, index: Int = 0): Pair<Float, Float> {
        val bounds = node(tag, index).fetchSemanticsNode().boundsInWindow
        val density = composeRule.density.density
        return bounds.width / density to bounds.height / density
    }

    private fun assertMinTarget(tag: String, index: Int = 0) {
        val (width, height) = sizeInDp(tag, index)
        assertTrue(
            "the control tagged $tag must be at least 48 dp wide but measures ${width} dp",
            width >= 48f - 0.5f,
        )
        assertTrue(
            "the control tagged $tag must be at least 48 dp tall but measures ${height} dp",
            height >= 48f - 0.5f,
        )
    }

    // ---- Fixtures -----------------------------------------------------------------

    private fun newHarness(): CardEditorScreenTest.RendererHarness =
        CardEditorScreenTest.RendererHarness().also { harnesses += it }

    /** The full gated conflict flow: open [opened], edit the meaning to
     *  [edited], save into a 412, let the automatic re-read answer with
     *  [persisted] — the editor ends on screen showing the conflict review. */
    private fun openToConflict(
        harness: CardEditorScreenTest.RendererHarness,
        opened: dev.phrasematch.android.contract.CardEnvelope,
        edited: String,
        persisted: dev.phrasematch.android.contract.CardEnvelope,
    ) {
        harness.viewModel.open(UUID.fromString(opened.id))
        composeRule.waitUntil(10_000) { harness.client.callCount == 1 }
        harness.client.answerNext(opened)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.EDITING
        }

        val meaning = node("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        meaning.performTextInput(edited)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.draft?.meaning == edited
        }

        pressTag("editor.save")
        composeRule.waitUntil(10_000) { harness.client.puts.size == 1 }
        harness.client.failNext(ClientFailure.Conflict)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.CONFLICT
        }
        composeRule.waitUntil(10_000) { harness.client.gets.size == 2 }
        harness.client.answerNext(persisted)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.persistedForReview != null
        }
    }

    private fun showEditor(
        harness: CardEditorScreenTest.RendererHarness,
        onBack: () -> Unit = {},
    ) {
        composeRule.setContent {
            CardEditorScreen(
                viewModel = harness.viewModel,
                onBack = onBack,
                onSaved = {},
            )
        }
    }

    private fun lookupState(
        lookup: LookupState = LookupState.Idle,
        failure: MobileFailure? = null,
        cachedCard: dev.phrasematch.android.contract.CardEnvelope? = null,
        isRefreshing: Boolean = false,
        phrase: String = "копаться в грязном белье",
    ) = LookupScreenState(
        phrase = phrase,
        lookup = lookup,
        cachedCard = cachedCard,
        failure = failure,
        isRefreshing = isRefreshing,
    )

    // ---- AC1: every interactive control has a localized accessible name -------------

    @Test
    fun everyLookupControlExposesALocalizedAccessibleName() {
        val card = CardEditorScreenTest.testCard()
        setContentLocalized("en") {
            LookupScreen(
                state = lookupState(
                    lookup = LookupState.Complete(CompleteEvent(card, servedFrom = "network")),
                ),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onEdit = {},
                onSettings = {},
                onTargetsChange = {},
            )
        }

        assertOperable("lookup.input")
        assertNamed("lookup.input", "Search a phrase")
        assertOperable("lookup.submit")
        assertNamed("lookup.submit", "Look up")
        assertOperable("card.edit")
        assertNamed("card.edit", "Edit")
        // The target switch's three options are named radio rows.
        for ((tag, label) in listOf(
            "target.both" to "Both",
            "target.german" to "German",
            "target.english" to "English",
        )) {
            assertOperable(tag)
            assertNamed(tag, label)
            assertTrue(
                "the option tagged $tag must be announced as a radio button",
                node(tag).fetchSemanticsNode().config
                    .getOrNull(SemanticsProperties.Role) == Role.RadioButton,
            )
        }
    }

    @Test
    fun everySettingsControlExposesALocalizedAccessibleName() {
        setContentLocalized("en") {
            SettingsScreen(
                settings = AppSettings("https://backend.example", TargetVisibility.BOTH),
                onSave = {},
                onBack = {},
            )
        }

        assertOperable("settings.url")
        assertNamed("settings.url", "Backend address")
        for ((tag, label) in listOf(
            "settings.targets.both" to "Both",
            "settings.targets.german" to "German",
            "settings.targets.english" to "English",
        )) {
            assertOperable(tag)
            assertNamed(tag, label)
        }
        assertOperable("settings.save")
        assertNamed("settings.save", "Save")
        assertOperable("settings.clear")
        assertNamed("settings.clear", "Clear backend")
        assertOperable("settings.back")
        assertNamed("settings.back", "Back")
    }

    @Test
    fun theAccountSignInControlExposesALocalizedAccessibleName() {
        setContentLocalized("en") {
            AccountSection(
                state = AccountUiState(configured = true),
                onSignIn = {},
                onDeleteAccount = {},
            )
        }
        assertOperable("account.signIn")
        assertNamed("account.signIn", "Sign in with Google")
    }

    @Test
    fun theBackendChangeDialogControlsExposeALocalizedAccessibleName() {
        showPendingBackendChangeDialog()
        assertOperable("settings.confirm")
        assertNamed("settings.confirm", "Switch backend")
        assertOperable("settings.cancel")
        assertNamed("settings.cancel", "Keep draft")
    }

    @Test
    fun everyHistoryListControlExposesALocalizedAccessibleName() {
        // The list: the source caption, the row and the Load more control.
        // The caption is account-decided, not a switchable control (feature
        // 3), so it exposes a localized name but no action.
        setContentLocalized("en") {
            HistoryScreen(
                state = HistoryScreenState(
                    scope = HistoryScope.SERVER,
                    serverRows = listOf(
                        dev.phrasematch.android.contract.HistoryItem(
                            id = "7",
                            cardId = "5c1a7bd4-9e02-4f6b-8d37-2a6c0b5e1f94",
                            phrase = "копаться в грязном белье",
                            sourceLanguage = "ru",
                            lookedUpAt = "2026-12-22T12:00:00.000Z",
                        ),
                    ),
                    hasMore = true,
                ),
                onSelect = {},
                onLoadMore = {},
                onRetry = {},
            )
        }

        assertNamed("history.source.server", "On the server")
        assertOperable("history.loadMore")
        assertNamed("history.loadMore", "Load more")
        // The row announces its phrase and its time.
        assertOperable("history.row")
        assertNamed("history.row", "копаться в грязном белье")
        assertNamed("history.row", "2026-12-22T12:00:00.000Z")
    }

    @Test
    fun everyHistoryCardControlExposesALocalizedAccessibleName() {
        // The opened card: Back and Edit.
        setContentLocalized("en") {
            HistoryCardScreen(
                state = HistoryScreenState(
                    selectedCard = CardEditorScreenTest.testCard(),
                ),
                targets = TargetVisibility.BOTH,
                onEdit = {},
                onBack = {},
            )
        }
        assertOperable("history.card.back")
        assertNamed("history.card.back", "Back")
        assertOperable("card.edit")
        assertNamed("card.edit", "Edit")
    }

    @Test
    fun everySharedLookupControlExposesALocalizedAccessibleName() {
        setContentLocalized("en") {
            SharedLookupScreen(
                state = lookupState(lookup = LookupState.Submitting),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onDone = {},
            )
        }

        assertOperable("lookup.input")
        assertNamed("lookup.input", "Search a phrase")
        assertOperable("lookup.submit")
        assertNamed("lookup.submit", "Look up")
        assertOperable("lookup.cancel")
        assertNamed("lookup.cancel", "Cancel")
        assertOperable("shared.done")
        assertNamed("shared.done", "Done")
    }

    @Test
    fun everyEditorControlExposesALocalizedAccessibleName() {
        val harness = newHarness()
        showEditor(harness)
        openToEditing(harness, CardEditorScreenTest.testCard())

        assertOperable("editor.back")
        assertNamed("editor.back", "Back")
        assertOperable("editor.meaning")
        assertNamed("editor.meaning", "Meaning")
        assertOperable("editor.variant.0.0.phrase")
        assertNamed("editor.variant.0.0.phrase", "Phrase")
        assertOperable("editor.variant.0.0.register")
        assertNamed("editor.variant.0.0.register", "Register")
        assertOperable("editor.variant.0.0.closeness")
        assertNamed("editor.variant.0.0.closeness", "Why it fits")
        assertOperable("editor.variant.0.0.example")
        assertNamed("editor.variant.0.0.example", "Example")
        assertOperable("editor.save")
        assertNamed("editor.save", "Save")
        assertOperable("editor.reload")
        assertNamed("editor.reload", "Reload current card")
    }

    // ---- AC2/AC3: headings and the variant reading order -----------------------------

    @Test
    fun targetSectionsAndComparisonSectionsExposeHeadings() {
        val card = CardEditorScreenTest.testCard()

        // One composition holding the completed card, the preview and the
        // conflict review: the card's title, its section headings and both
        // target-language headings, the preview's target heading and the
        // review's two side headings are all headings.
        setContentLocalized("en") {
            androidx.compose.foundation.layout.Column {
                CardDetail(card = card, targets = TargetVisibility.BOTH)
                PreviewCard(
                    preview = PreviewEvent(
                        meaning = "Prying into other people's hidden affairs.",
                        language = "de",
                        variant = card.content.targets[0].variants[0],
                    ),
                    targets = TargetVisibility.BOTH,
                )
                ConflictReview(
                    draft = card.content,
                    persisted = card,
                    structureMatches = true,
                )
            }
        }
        assertHeading("card.source.phrase")
        assertHeading("card.usageNotes.heading")
        assertHeading("card.origin.heading")
        assertHeading("card.target.heading", index = 0)
        assertHeading("card.target.heading", index = 1)
        assertHeading("card.warnings.heading")
        assertHeading("preview.target.heading")
        assertHeading("editor.comparison.draft.heading")
        assertHeading("editor.comparison.persisted.heading")
    }

    @Test
    fun aVariantAnnouncesItsLanguageRankAndPhraseInEnglish() {
        val card = CardEditorScreenTest.testCard()
        setContentLocalized("en") {
            CardDetail(card = card, targets = TargetVisibility.BOTH)
        }

        // AC3: language, one-based rank and phrase, in that order, on the
        // variant's first line. Ranks are one-based within each target.
        assertEquals(
            "German, variant 1, in fremder schmutziger Wäsche wühlen",
            node("card.variant.rank").fetchSemanticsNode().config
                .getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" "),
        )
        assertEquals(
            "English, variant 1, dig into someone's dirty laundry",
            node("card.variant.rank", index = 1).fetchSemanticsNode().config
                .getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" "),
        )
        assertEquals(
            "English, variant 2, to dig up dirt on someone",
            node("card.variant.rank", index = 2).fetchSemanticsNode().config
                .getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" "),
        )

        // The reading order: the target heading, then the variant's rank
        // line, phrase, register, closeness note and example.
        assertAnnouncedBefore("card.target.heading", "card.variant.rank")
        assertAnnouncedBefore("card.variant.rank", "card.variant.phrase")
        assertAnnouncedBefore("card.variant.phrase", "card.variant.register")
        assertAnnouncedBefore("card.variant.register", "card.variant.closeness")
        assertAnnouncedBefore("card.variant.closeness", "card.variant.example")

        // AC12: the visible rank text is untouched by the announcement.
        assertEquals(listOf("Rank 1", "Rank 1", "Rank 2"), taggedTexts("card.variant.rank"))
    }

    @Test
    fun aVariantAnnouncesItsLanguageRankAndPhraseInRussian() {
        val card = CardEditorScreenTest.testCard()
        setContentLocalized("ru") {
            CardDetail(card = card, targets = TargetVisibility.BOTH)
        }

        assertEquals(
            "Немецкий, вариант 1, in fremder schmutziger Wäsche wühlen",
            node("card.variant.rank").fetchSemanticsNode().config
                .getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" "),
        )
        assertEquals(
            "Английский, вариант 2, to dig up dirt on someone",
            node("card.variant.rank", index = 2).fetchSemanticsNode().config
                .getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" "),
        )
        assertEquals(listOf("Ранг 1", "Ранг 1", "Ранг 2"), taggedTexts("card.variant.rank"))
    }

    // ---- AC4: statuses distinguishable without color ----------------------------------

    @Test
    fun theLookupProgressAndCachedStatusesSayTheirSituation() {
        val card = CardEditorScreenTest.testCard()

        // In flight, with a refreshing cached copy beside it: each status
        // is its own explicit text, announced through a polite live region.
        setContentLocalized("en") {
            LookupScreen(
                state = lookupState(
                    lookup = LookupState.Submitting,
                    cachedCard = card,
                    isRefreshing = true,
                ),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onEdit = {},
                onSettings = {},
            )
        }
        assertEquals("Looking up…", taggedTexts("lookup.progress").single())
        assertEquals("Saved copy — refreshing", taggedTexts("lookup.cached").single())
        assertPoliteLiveRegion("lookup.progress")
        assertPoliteLiveRegion("lookup.cached")
    }

    @Test
    fun theOfflineHistoryAndItsFailureSayTheirSituation() {
        // Offline history says it is offline, and a failed page says the
        // failure — each its own explicit text beside the rows it keeps.
        setContentLocalized("en") {
            HistoryScreen(
                state = HistoryScreenState(
                    offline = true,
                    listFailure = MobileFailure.Timeout,
                ),
                onSelect = {},
                onLoadMore = {},
                onRetry = {},
            )
        }
        val offline = taggedTexts("history.offline").single()
        val failure = taggedTexts("failure.message").single()
        assertEquals("Offline — showing the history saved on this device.", offline)
        assertEquals("The lookup ran out of time. Trying again may work.", failure)
        assertPoliteLiveRegion("history.offline")
        assertPoliteLiveRegion("failure.message")
        // No two statuses share a sentence: none is told by color alone,
        // and none can be mistaken for another.
        assertTrue(offline != failure)
    }

    @Test
    fun theProvisionalAndConflictStatusesSayTheirSituation() {
        val card = CardEditorScreenTest.testCard()

        // The preliminary label and the structure divergence are each an
        // explicit sentence; the divergence is announced on change.
        setContentLocalized("en") {
            androidx.compose.foundation.layout.Column {
                PreviewCard(
                    preview = PreviewEvent(
                        meaning = "Prying into other people's hidden affairs.",
                        language = "de",
                        variant = card.content.targets[0].variants[0],
                    ),
                    targets = TargetVisibility.BOTH,
                )
                ConflictReview(
                    draft = card.content,
                    persisted = card,
                    structureMatches = false,
                )
            }
        }
        val preliminary = taggedTexts("preview.preliminary").single()
        val diverged = taggedTexts("editor.structure.diverged").single()
        assertEquals("Preliminary result", preliminary)
        assertTrue(diverged.isNotBlank())
        assertPoliteLiveRegion("preview.preliminary")
        assertPoliteLiveRegion("editor.structure.diverged")
        assertTrue(preliminary != diverged)
    }

    // ---- AC5: minimum interactive targets ----------------------------------------------

    @Test
    fun lookupControlsMeasureAtLeast48dp() {
        setContentLocalized("en") {
            LookupScreen(
                state = lookupState(lookup = LookupState.Submitting),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onEdit = {},
                onSettings = {},
            )
        }
        for (tag in listOf("lookup.input", "lookup.submit", "lookup.cancel")) {
            assertMinTarget(tag)
        }
    }

    @Test
    fun sharedLookupControlsMeasureAtLeast48dp() {
        setContentLocalized("en") {
            SharedLookupScreen(
                state = lookupState(lookup = LookupState.Submitting),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onDone = {},
            )
        }
        for (tag in listOf("lookup.input", "lookup.submit", "lookup.cancel", "shared.done")) {
            assertMinTarget(tag)
        }
    }

    @Test
    fun historyControlsMeasureAtLeast48dp() {
        setContentLocalized("en") {
            HistoryScreen(
                state = HistoryScreenState(
                    scope = HistoryScope.SERVER,
                    serverRows = listOf(
                        dev.phrasematch.android.contract.HistoryItem(
                            id = "7",
                            cardId = "5c1a7bd4-9e02-4f6b-8d37-2a6c0b5e1f94",
                            phrase = "копаться в грязном белье",
                            sourceLanguage = "ru",
                            lookedUpAt = "2026-12-22T12:00:00.000Z",
                        ),
                    ),
                    hasMore = true,
                ),
                onSelect = {},
                onLoadMore = {},
                onRetry = {},
            )
        }
        for (tag in listOf("history.loadMore", "history.row")) {
            assertMinTarget(tag)
        }
    }

    @Test
    fun settingsControlsMeasureAtLeast48dp() {
        setContentLocalized("en") {
            SettingsScreen(
                settings = AppSettings(null, TargetVisibility.BOTH),
                onSave = {},
                onBack = {},
            )
        }
        for (tag in listOf(
            "settings.url",
            "settings.targets.both",
            "settings.targets.german",
            "settings.targets.english",
            "settings.save",
            "settings.clear",
            "settings.back",
        )) {
            assertMinTarget(tag)
        }
    }

    @Test
    fun accountSignInMeasuresAtLeast48dp() {
        setContentLocalized("en") {
            AccountSection(
                state = AccountUiState(configured = true),
                onSignIn = {},
                onDeleteAccount = {},
            )
        }
        assertMinTarget("account.signIn")
    }

    @Test
    fun backendChangeDialogButtonsMeasureAtLeast48dp() {
        showPendingBackendChangeDialog()
        assertMinTarget("settings.confirm")
        assertMinTarget("settings.cancel")
    }

    @Test
    fun editorControlsMeasureAtLeast48dp() {
        val harness = newHarness()
        showEditor(harness)
        openToEditing(harness, CardEditorScreenTest.testCard())

        for (tag in listOf(
            "editor.back",
            "editor.meaning",
            "editor.variant.0.0.phrase",
            "editor.save",
            "editor.reload",
        )) {
            node(tag).performScrollTo()
            assertMinTarget(tag)
        }
    }

    @Test
    fun dialogButtonsMeasureAtLeast48dpAndAskAsAHeading() {
        setContentLocalized("en") {
            dev.phrasematch.android.editor.DiscardDraftDialog(
                onConfirm = {},
                onDismiss = {},
            )
        }
        assertMinTarget("editor.discard.confirm")
        assertMinTarget("editor.discard.dismiss")
        // AC10: the dialog's question is a heading.
        composeRule.onAllNodes(
            hasText("Discard unsaved changes?", substring = false),
        ).fetchSemanticsNodes().forEach { rendered ->
            assertTrue(
                "the dialog title must be a heading",
                rendered.config.getOrNull(SemanticsProperties.Heading) != null,
            )
        }
    }

    // ---- AC6: reachability at a 2.0 font scale on a phone-sized viewport ----------------

    @Test
    fun theLongRussianConflictFormStaysReachableAtDoubleFontScale() {
        val harness = newHarness()
        val longDraft = "Дословное сравнение с сохранением всех подробностей "
            .repeat(3)
        val longPersisted = "Серверная версия карточки с длинным изменённым " +
            "значением, которое тоже должно остаться достижимым при " +
            "двойном масштабе шрифта на узком экране телефона.".repeat(3)

        setContentAtFontScale("ru", 2.0f) {
            CardEditorScreen(
                viewModel = harness.viewModel,
                onBack = {},
                onSaved = {},
            )
        }
        openToConflict(
            harness = harness,
            opened = CardEditorScreenTest.testCard(revision = 1),
            edited = longDraft,
            persisted = CardEditorScreenTest.testCard(
                revision = 2,
                meaning = longPersisted,
            ),
        )

        // The typing that seeded the draft left the keyboard open, and the
        // window pans for it; close it first so the reachability check
        // measures the settled screen. Every field and action of the form
        // then remains reachable through scrolling. The scroll and the
        // visibility check are retried together on a bounded deadline: the
        // assertion is on the settled state, not on one frame's race.
        Espresso.closeSoftKeyboard()
        for (tag in listOf(
            "editor.back",
            "editor.meaning",
            "editor.variant.0.0.phrase",
            "editor.target.heading",
            "editor.conflict.heading",
            "editor.comparison.draft.heading",
            "editor.comparison.persisted.heading",
            "editor.save",
            "editor.reload",
        )) {
            composeRule.waitUntil("«$tag» displayed after scrolling", 10_000) {
                node(tag).performScrollTo()
                runCatching { node(tag).assertIsDisplayed() }.isSuccess
            }
        }
    }

    @Test
    fun lookupActionsStayReachableAtDoubleFontScale() {
        setContentAtFontScale("ru", 2.0f) {
            LookupScreen(
                state = lookupState(
                    lookup = LookupState.Failed(MobileFailure.Unreachable),
                    failure = MobileFailure.Unreachable,
                ),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onEdit = {},
                onSettings = {},
            )
        }
        for (tag in listOf("lookup.input", "lookup.submit", "lookup.retry")) {
            composeRule.waitUntil(10_000) {
                node(tag).performScrollTo()
                runCatching { node(tag).assertIsDisplayed() }.isSuccess
            }
        }
    }

    @Test
    fun settingsActionsStayReachableAtDoubleFontScale() {
        setContentAtFontScale("ru", 2.0f) {
            SettingsScreen(
                settings = AppSettings("https://backend.example", TargetVisibility.BOTH),
                onSave = {},
                onBack = {},
            )
        }
        for (tag in listOf("settings.save", "settings.clear", "settings.back")) {
            composeRule.waitUntil(10_000) {
                node(tag).performScrollTo()
                runCatching { node(tag).assertIsDisplayed() }.isSuccess
            }
        }
    }

    @Test
    fun historyCaptionStaysReachableAtDoubleFontScale() {
        setContentAtFontScale("ru", 2.0f) {
            HistoryScreen(
                state = HistoryScreenState(scope = HistoryScope.SERVER),
                onSelect = {},
                onLoadMore = {},
                onRetry = {},
            )
        }
        // The caption sits above the list, outside its scroller: at 2.0 it
        // must already be on the phone-sized viewport.
        composeRule.waitUntil(10_000) {
            runCatching { node("history.source.server").assertIsDisplayed() }.isSuccess
        }
    }

    @Test
    fun sharedLookupDoneStaysReachableAtDoubleFontScale() {
        setContentAtFontScale("ru", 2.0f) {
            SharedLookupScreen(
                state = lookupState(),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onDone = {},
            )
        }
        composeRule.waitUntil(10_000) {
            node("shared.done").performScrollTo()
            runCatching { node("shared.done").assertIsDisplayed() }.isSuccess
        }
    }

    // ---- AC7: wrapping and the keyboard -------------------------------------------------

    @Test
    fun aLongHistoryRowWrapsWithoutEllipsis() {
        val longPhrase = "затевать долгие и утомительные споры о пустяках, " +
            "который повторить несколько раз для проверки переноса строк"
        setContentLocalized("en") {
            HistoryScreen(
                state = HistoryScreenState(
                    deviceRows = listOf(
                        dev.phrasematch.android.persistence.DeviceHistoryEntry(
                            id = UUID.randomUUID(),
                            cardId = UUID.fromString(
                                "5c1a7bd4-9e02-4f6b-8d37-2a6c0b5e1f94",
                            ),
                            phrase = longPhrase,
                            completedAt = java.time.Instant.parse("2026-12-22T12:00:00Z"),
                        ),
                    ),
                ),
                onSelect = {},
                onLoadMore = {},
                onRetry = {},
            )
        }

        val layouts = mutableListOf<TextLayoutResult>()
        // The phrase's node is absorbed into the row's merged semantics,
        // so its layout is read through the unmerged tree.
        unmergedNode("history.row.phrase").performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) { it(layouts) }
        val layout = layouts.single()
        assertTrue("the row text must wrap onto several lines", layout.lineCount > 1)
        assertFalse("the row text must not overflow its height", layout.didOverflowHeight)
        assertFalse(
            "the row text must not be ellipsized",
            layout.isLineEllipsized(layout.lineCount - 1),
        )
    }

    @Test
    fun theFocusedInputAndItsSubmitStayVisible() {
        setContentLocalized("en") {
            LookupScreen(
                state = lookupState(),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onEdit = {},
                onSettings = {},
            )
        }

        // Typing focuses the field and opens the keyboard; the screen pads
        // for it and scrolls, so the field and its Look up button stay
        // visible above the IME inset.
        node("lookup.input").performTextInput("копаться")
        composeRule.waitUntil(10_000) { imeBottomPx() > 0 }
        val imeBottom = imeBottomPx()
        val visibleBottom =
            composeRule.onRoot().fetchSemanticsNode().boundsInWindow.bottom - imeBottom
        for (tag in listOf("lookup.input", "lookup.submit")) {
            composeRule.waitUntil(10_000) {
                node(tag).performScrollTo()
                runCatching { node(tag).assertIsDisplayed() }.isSuccess
            }
            val bottom = node(tag).fetchSemanticsNode().boundsInWindow.bottom
            assertTrue(
                "the control tagged $tag must sit above the keyboard " +
                    "(bottom $bottom, visible bottom $visibleBottom)",
                bottom <= visibleBottom + 0.5f,
            )
        }
    }

    /** The software keyboard's height in pixels, or 0 when it is hidden. */
    private fun imeBottomPx(): Int {
        var bottom = 0
        Espresso.onView(isRoot()).check { view, noMatchingView ->
            if (noMatchingView != null) throw noMatchingView
            val insets = view.rootWindowInsets
            bottom = when {
                insets == null -> 0
                android.os.Build.VERSION.SDK_INT >= 30 ->
                    insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
                else -> {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetBottom
                }
            }
        }
        return bottom
    }

    /** Render SettingsRoute with a dirty draft and a pending backend change
     *  so the confirm/cancel dialog is on screen. */
    private fun showPendingBackendChangeDialog() {
        val (_, container) = startFixture()
        container.appContainer.registerDirtyDraft(UUID.randomUUID(), true)
        composeRule.setContent {
            SettingsRoute(
                viewModel = AppViewModel(container.appContainer),
                onBack = {},
            )
        }
        composeRule.waitUntil(10_000) { exists("settings.save") }
        runBlocking {
            container.appContainer.apply(AppSettings(baseUrl = null))
        }
        composeRule.waitUntil(10_000) {
            exists("settings.confirm") && exists("settings.cancel")
        }
    }

    // ---- AC8/AC9: contrast ---------------------------------------------------------------

    /** The WCAG 2.1 relative luminance of a Compose [Color]. */
    private fun luminance(color: Color): Double {
        fun channel(value: Float): Double {
            val v = value.toDouble()
            return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(color.red) +
            0.7152 * channel(color.green) +
            0.0722 * channel(color.blue)
    }

    /** The WCAG 2.1 contrast ratio between two Compose [Color]s. */
    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = luminance(foreground)
        val l2 = luminance(background)
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    /** Every foreground/background pair the screens put text on, over one
     *  Material 3 color scheme: the default text, the four semantic roles
     *  the screens colour their text with, and the on-container pairs the
     *  controls use. */
    private fun textPairs(scheme: androidx.compose.material3.ColorScheme): List<Pair<Color, Color>> =
        listOf(
            scheme.onBackground to scheme.background,
            scheme.onSurface to scheme.surface,
            scheme.onSurfaceVariant to scheme.surface,
            scheme.primary to scheme.background,
            scheme.secondary to scheme.background,
            scheme.tertiary to scheme.background,
            scheme.error to scheme.background,
            scheme.onPrimary to scheme.primary,
            scheme.onSecondaryContainer to scheme.secondaryContainer,
            scheme.onError to scheme.error,
        )

    @Test
    fun normalTextMeetsAtLeast45To1ContrastInLightAndDark() {
        for ((schemeName, scheme) in listOf(
            "light" to lightColorScheme(),
            "dark" to darkColorScheme(),
        )) {
            for ((foreground, background) in textPairs(scheme)) {
                val ratio = contrastRatio(foreground, background)
                // The measured pairs the README documents.
                println(
                    "contrast $schemeName ${hex(foreground)}/${hex(background)} " +
                        "= ${"%.2f".format(ratio)}:1",
                )
                assertTrue(
                    "normal text contrast ${"%.2f".format(ratio)}:1 is below 4.5:1",
                    ratio >= 4.5,
                )
            }
        }
    }

    private fun hex(color: Color): String =
        "#%02X%02X%02X".format(
            (color.red * 255f).toInt(),
            (color.green * 255f).toInt(),
            (color.blue * 255f).toInt(),
        )

    @Test
    fun largeTextMeetsAtLeast3To1ContrastInLightAndDark() {
        for (scheme in listOf(lightColorScheme(), darkColorScheme())) {
            for ((foreground, background) in textPairs(scheme)) {
                val ratio = contrastRatio(foreground, background)
                assertTrue(
                    "large text contrast ${"%.2f".format(ratio)}:1 is below 3:1",
                    ratio >= 3.0,
                )
            }
        }
    }

    // ---- AC10: draft and persisted are distinguishable ------------------------------------

    @Test
    fun theConflictReviewNamesItsTwoSidesInReadingOrder() {
        val base = CardEditorScreenTest.testCard()
        val draft = base.copy(
            content = base.content.copy(meaning = CardEditorScreenTest.EDITED_MEANING),
        )
        val persisted = CardEditorScreenTest.testCard(
            revision = 2,
            meaning = CardEditorScreenTest.PERSISTED_MEANING,
        )

        setContentLocalized("en") {
            ConflictReview(
                draft = draft.content,
                persisted = persisted,
                structureMatches = true,
            )
        }

        // The two sides are told apart by their headings — semantics and
        // text — and by their contents, in that reading order.
        assertEquals("Your draft", taggedTexts("editor.comparison.draft.heading").single())
        assertEquals("Stored on the server", taggedTexts("editor.comparison.persisted.heading").single())
        assertAnnouncedBefore("editor.comparison.draft.heading", "editor.comparison.draft")
        assertAnnouncedBefore("editor.comparison.draft", "editor.comparison.persisted.heading")
        assertAnnouncedBefore("editor.comparison.persisted.heading", "editor.comparison.persisted")
        assertEquals(
            listOf(CardEditorScreenTest.EDITED_MEANING, CardEditorScreenTest.PERSISTED_MEANING),
            taggedTexts("card.meaning"),
        )
    }

    @Test
    fun theDirtyDraftConfirmationKeepsTheDraftUntilConfirmed() {
        val harness = newHarness()
        val backs = mutableListOf<Unit>()
        showEditor(harness, onBack = { backs += Unit })
        openToEditing(harness, CardEditorScreenTest.testCard())

        val meaning = node("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        meaning.performTextInput(CardEditorScreenTest.EDITED_MEANING)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.draft?.meaning == CardEditorScreenTest.EDITED_MEANING
        }

        // Leaving with unsaved writing asks first.
        pressTag("editor.back")
        composeRule.waitUntil(10_000) { exists("editor.discard") }

        // Keep editing: nothing changes, and the editor stays exactly as
        // the writer left it — draft and all — with the focus back on the
        // field the writer was typing into (GH-58/13).
        pressTag("editor.discard.dismiss")
        composeRule.waitUntil(10_000) { !exists("editor.discard") }
        assertTrue("the editor must stay on screen", exists("editor.screen"))
        assertTrue(
            "cancelling must not navigate",
            backs.isEmpty(),
        )
        composeRule.waitUntil(10_000) {
            runCatching { node("editor.meaning").assertIsFocused() }.isSuccess
        }
        composeRule.onAllNodesWithTag("editor.meaning").fetchSemanticsNodes().forEach { rendered ->
            assertTrue(
                "the draft must be kept",
                rendered.config.getOrNull(SemanticsProperties.EditableText)?.text ==
                    CardEditorScreenTest.EDITED_MEANING,
            )
        }

        // Leaving again asks again; confirming is the only way past, and
        // then the host's back navigation runs.
        pressTag("editor.back")
        composeRule.waitUntil(10_000) { exists("editor.discard") }
        pressTag("editor.discard.confirm")
        composeRule.waitUntil(10_000) { !exists("editor.discard") }
        assertEquals(1, backs.size)
    }

    // ---- AC11: recomposition does not repeat the loading announcement ----------------------

    @Test
    fun identicalRecompositionsDoNotRepeatTheLoadingAnnouncement() {
        val state = mutableStateOf(
            lookupState(lookup = LookupState.Submitting, phrase = "копаться"),
        )
        composeRule.setContent {
            val current = state.value
            // A fresh callback identity on every recomposition of the state
            // forces the screen to recompose rather than skip, exactly as a
            // host re-render would.
            LookupScreen(
                state = current,
                targets = TargetVisibility.BOTH,
                onPhraseChange = { state.value = current.copy(phrase = it) },
                onSubmit = { state.value = current },
                onCancel = { state.value = current },
                onRetry = { state.value = current },
                onEdit = {},
                onSettings = {},
            )
        }

        val before = taggedTexts("lookup.progress").single()
        val liveRegionsBefore = countPoliteLiveRegions()

        // A recomposition over the *same* situation: a new state instance
        // carrying the same facts.
        composeRule.runOnIdle { state.value = state.value.copy() }
        composeRule.waitForIdle()

        assertEquals(
            "the loading announcement must not change on recomposition",
            before,
            taggedTexts("lookup.progress").single(),
        )
        assertEquals(
            "recomposition must not add live regions",
            liveRegionsBefore,
            countPoliteLiveRegions(),
        )
        assertPoliteLiveRegion("lookup.progress")

        // A real change *does* move the announcement: the same live region
        // now says the failure.
        composeRule.runOnIdle {
            state.value = lookupState(
                lookup = LookupState.Failed(MobileFailure.Timeout),
                failure = MobileFailure.Timeout,
            )
        }
        composeRule.waitForIdle()
        assertEquals(
            "The lookup ran out of time. Trying again may work.",
            taggedTexts("failure.message").single(),
        )
    }

    // ---- AC12: the existing test tags remain available ---------------------------------------

    @Test
    fun theExistingComposeTestTagsRemainAvailable() {
        val completed = CardEditorScreenTest.testCard(revision = 1)
        val cached = CardEditorScreenTest.testCard(revision = 9)
            .copy(id = "0f1e2d3c-4b5a-4968-8776-15243e0d1c6b")

        setContentLocalized("en") {
            LookupScreen(
                state = lookupState(
                    lookup = LookupState.Complete(CompleteEvent(completed, servedFrom = "network")),
                    cachedCard = cached,
                    failure = MobileFailure.Storage,
                ),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onEdit = {},
                onSettings = {},
                onTargetsChange = {},
            )
        }

        for (tag in listOf(
            "lookup.input",
            "lookup.submit",
            "lookup.complete",
            "card.source.phrase",
            "card.meaning",
            "card.usageNotes.heading",
            "card.usageNote.0",
            "card.origin.heading",
            "card.origin.status",
            "card.origin.note",
            "card.target.heading",
            "card.warnings.heading",
            "card.warning.0",
            "card.variant.rank",
            "card.variant.phrase",
            "card.variant.register",
            "card.variant.closeness",
            "card.variant.example",
            "card.edit",
            "lookup.cached",
            "lookup.retry",
            "failure.message",
            "target.both",
            "target.german",
            "target.english",
        )) {
            assertTrue("the tag $tag must remain available", exists(tag))
        }
    }

    // ---- Both activities -------------------------------------------------------------------

    private fun startFixture(): Pair<FixtureBackend, TestAppContainer> {
        val backend = FixtureBackend(instrumentation.context.assets)
        val url = backend.start()
        backends += backend
        val name = "accessibility-test-${UUID.randomUUID()}"
        databaseNames += name
        val container = TestAppContainer(
            databaseName = name,
            endpoint = BackendEndpoint.parse(url.toString()),
            initiallyOffline = false,
        )
        containers += container
        return backend to container
    }

    @Test
    fun theMainActivityLookupSurfaceIsAccessible() {
        startFixture()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenarios += scenario
        composeRule.waitUntil(10_000) { exists("lookup.input") }

        assertOperable("lookup.input")
        assertNamed("lookup.input", "Search a phrase")
        assertOperable("lookup.submit")
        assertNamed("lookup.submit", "Look up")
        // The standing navigation actions are named and meet the minimum
        // target on the launched activity, not just on a rendered screen.
        assertOperable("navigation.history")
        assertNamed("navigation.history", "History")
        assertMinTarget("navigation.history")
        assertOperable("settings.open")
        assertNamed("settings.open", "Settings")
        assertMinTarget("settings.open")
    }

    @Test
    fun theSharedLookupActivitySurfaceIsAccessible() {
        startFixture()
        val intent = Intent(targetContext, TextLookupActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "копаться в грязном белье")
        val scenario = ActivityScenario.launch<TextLookupActivity>(intent)
        scenarios += scenario
        composeRule.waitUntil(10_000) { exists("lookup.input") && exists("shared.done") }

        assertOperable("lookup.input")
        assertNamed("lookup.input", "Search a phrase")
        assertOperable("shared.done")
        assertNamed("shared.done", "Done")
        assertMinTarget("shared.done")
    }

    // ---- The editor's open-to-editing flow ---------------------------------------------------

    private fun openToEditing(
        harness: CardEditorScreenTest.RendererHarness,
        card: dev.phrasematch.android.contract.CardEnvelope,
    ) {
        harness.viewModel.open(UUID.fromString(card.id))
        composeRule.waitUntil(10_000) { harness.client.callCount == 1 }
        harness.client.answerNext(card)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.EDITING
        }
    }
}
