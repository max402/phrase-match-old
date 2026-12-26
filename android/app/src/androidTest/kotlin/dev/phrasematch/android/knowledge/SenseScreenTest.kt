package dev.phrasematch.android.knowledge

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phrasematch.android.app.AppRoutes
import dev.phrasematch.android.community.LikeState
import dev.phrasematch.android.lookup.MobileFailure
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #260 on device: the opened-sense screen, its clickable counterparts, and the
 * four states a stored projection read can leave the screen in.
 *
 * Every case here is a state-renderer case: [SenseScreen] is supplied an
 * immutable [SenseScreenState] and callback counters, because the screen is a
 * pure renderer — it sends nothing, and every fact on it comes from the state.
 * That is also why no case launches the app: this route is opened from a
 * counterpart's target sense id, and a looked-up card carries those ids only
 * once the app moves to the v2 lookup result (#170, #158), so no in-app tap can
 * land on it today. The route itself is pinned by
 * [theSenseRouteNamesItsSenseAndTheLanguageToReadItTowards], and the read behind
 * these states — one request per opening, and a Retry that reads the same sense
 * again — by `SenseViewModelTest.openingLoadsOnce` and
 * `SenseViewModelTest.retryReloadsTheSameSense`.
 *
 * The projection is the #151 contract fixture's, with its pinned ids and its two
 * approved German candidates. Its array arrives ordered *last-first* by every id
 * and text in it, so a screen that re-sorted its counterparts by content would
 * show them the other way round. [SenseScreenState.targetLanguage] is `ru`
 * throughout: the language of the input the writer came from, which is the
 * direction a tap asks the next screen to read towards. The projection's own
 * language is the store's answer, and this contract serves that in German or
 * English only — which is why a screen reached from a Russian input is holding
 * German counterparts here.
 *
 * Acceptance criteria:
 * - AC1: tapping a German counterpart of a Russian input calls the host's open
 *   action with that counterpart's target sense id and `ru`;
 * - AC3: an empty projection shows `sense.empty`.
 * The other cases prove the screen's remaining states — the read in progress, the
 * failure with its Retry, and the way back — and the served order the rows keep.
 *
 * #262 adds the like toggle's renderer cases: each row carries its toggle
 * tagged `like.<variantId>` and a tap is the host's action naming the variant,
 * the server's like state renders as its label and count, a running request
 * disables every toggle — the view model holds one write slot — while the
 * counterpart's navigation stays available, a failed like says its error
 * beside the unchanged state, and the `account.required` prompt offers the way
 * to Settings.
 */
@RunWith(AndroidJUnit4::class)
class SenseScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    // ---- The state-renderer harness -------------------------------------------

    /** The callback counters the renderer cases assert against. */
    private class Callbacks {
        /** Every open the screen asked for, as the `(senseId, targetLanguage)` pair
         *  it named. */
        val opens = CopyOnWriteArrayList<Pair<String, String>>()

        /** Every like toggle the screen passed on, as the variant id it named. */
        val likes = CopyOnWriteArrayList<String>()
        val retries = AtomicInteger()
        val backs = AtomicInteger()
        val settings = AtomicInteger()
    }

    /** Render [SenseScreen] over an immutable state, counting every callback. */
    private fun showSenseScreen(initial: SenseScreenState, callbacks: Callbacks) {
        composeRule.setContent {
            SenseScreen(
                state = initial,
                onOpen = { senseId, targetLanguage -> callbacks.opens += senseId to targetLanguage },
                onRetry = { callbacks.retries.incrementAndGet() },
                onBack = { callbacks.backs.incrementAndGet() },
                onToggleLike = { variantId -> callbacks.likes += variantId },
                onOpenSettings = { callbacks.settings.incrementAndGet() },
            )
        }
    }

    /** The semantics of the node carrying [tag], taken from the *unmerged* tree
     *  when [unmerged] asks for it — the tree a tag inside a clickable row has to
     *  be read from, because the row merges its children. */
    private fun configOf(tag: String, index: Int = 0, unmerged: Boolean = false): SemanticsConfiguration {
        val nodes = if (unmerged) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)
        } else {
            composeRule.onAllNodesWithTag(tag)
        }
        return nodes[index].fetchSemanticsNode().config
    }

    /** The text the node carrying [tag] announces, read from the unmerged tree. */
    private fun textOf(tag: String, index: Int = 0): String =
        configOf(tag, index, unmerged = true).getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""

    /** How many counterpart rows are on screen — one per projected counterpart,
     *  counted on the rows' own rank lines. */
    private fun counterpartCount(): Int =
        composeRule.onAllNodesWithTag(TAG_RANK, useUnmergedTree = true).fetchSemanticsNodes().size

    // ---- AC1: a counterpart opens its own sense, towards the input language ----

    @Test
    fun tappingACounterpartOpensItsSenseTowardsTheInputLanguage() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(targetLanguage = INPUT_LANGUAGE, projection = projection()),
            callbacks,
        )

        // Each counterpart is one named control, tagged with the stable edge it
        // was projected through, and it really is a button: the row merges its
        // text and offers the click.
        val config = configOf("counterpart.open.$EDGE_TO_DE_B")
        assertTrue(
            "the counterpart row must expose a click action",
            config.contains(SemanticsActions.OnClick),
        )
        assertEquals(Role.Button, config.getOrNull(SemanticsProperties.Role))
        composeRule.onNodeWithTag("counterpart.open.$EDGE_TO_DE_B").performClick()
        composeRule.onNodeWithTag("counterpart.open.$EDGE_TO_DE_A").performClick()

        // Each tap named *its own* counterpart's target sense, in the language of
        // the input that led here — the way back towards Russian.
        assertEquals(
            listOf(DE_B_SENSE to INPUT_LANGUAGE, DE_A_SENSE to INPUT_LANGUAGE),
            callbacks.opens,
        )
    }

    // ---- The projection on screen, in the order the store served it -------------

    @Test
    fun aStoredProjectionShowsItsCounterpartsInServedOrder() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(targetLanguage = INPUT_LANGUAGE, projection = projection()),
            callbacks,
        )

        assertEquals(2, counterpartCount())
        assertEquals(0, callbacks.opens.size)

        // Rank is the array position plus one and the rows keep the array's own
        // order: the fixture serves the candidate every id and text sorts last
        // first, so a screen that sorted by content would show these two the
        // other way round. Each field is shown as the store wrote it.
        assertEquals("Rank 1", textOf(TAG_RANK, 0))
        assertEquals(TEXT_B, textOf(TAG_TEXT, 0))
        assertEquals(GLOSS_B, textOf(TAG_GLOSS, 0))
        assertEquals("Rank 2", textOf(TAG_RANK, 1))
        assertEquals(TEXT_A, textOf(TAG_TEXT, 1))
        assertEquals(GLOSS_A, textOf(TAG_GLOSS, 1))
    }

    // ---- AC3: an empty projection is said as the answer it is -------------------

    @Test
    fun emptyProjectionSaysNothingStored() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(targetLanguage = INPUT_LANGUAGE, projection = emptyProjection()),
            callbacks,
        )

        composeRule.onNodeWithTag("sense.empty").assertIsDisplayed()
        composeRule.onNodeWithText(NOTHING_STORED).assertIsDisplayed()

        // Nothing was stored for this expression: no counterpart rows, and no
        // failure verdict with a Retry to press beside it.
        assertEquals(0, counterpartCount())
        composeRule.onNodeWithText(TEXT_A).assertDoesNotExist()
        composeRule.onNodeWithTag("failure.message").assertDoesNotExist()
        composeRule.onNodeWithTag("lookup.retry").assertDoesNotExist()
        assertEquals(0, callbacks.retries.get())
    }

    // ---- The read in progress ---------------------------------------------------

    @Test
    fun aReadInProgressShowsProgressAndNoVerdictYet() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(targetLanguage = INPUT_LANGUAGE, loading = true),
            callbacks,
        )

        composeRule.onNodeWithTag("sense.loading").assertIsDisplayed()
        composeRule.onNodeWithText("Loading counterparts…").assertIsDisplayed()

        // A read that has not answered claims nothing yet: no counterparts, no
        // empty verdict, and no failure with a Retry.
        assertEquals(0, counterpartCount())
        composeRule.onNodeWithTag("sense.empty").assertDoesNotExist()
        composeRule.onNodeWithText(NOTHING_STORED).assertDoesNotExist()
        composeRule.onNodeWithTag("failure.message").assertDoesNotExist()
    }

    // ---- A failed read, and the Retry it offers ---------------------------------

    @Test
    fun aFailedReadOffersRetryThatAsksForTheSenseAgain() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(targetLanguage = INPUT_LANGUAGE, failure = MobileFailure.Unreachable),
            callbacks,
        )

        composeRule.onNodeWithTag("failure.message").assertIsDisplayed()

        // The failure said a retry is a real option, so Retry is there, and
        // pressing it is the host's action: the read that follows names the same
        // sense and the same language again, which
        // `SenseViewModelTest.retryReloadsTheSameSense` proves.
        composeRule.onNodeWithTag("lookup.retry").assertIsDisplayed().performClick()
        assertEquals(1, callbacks.retries.get())
        assertEquals(0, callbacks.opens.size)
        composeRule.onNodeWithTag("sense.empty").assertDoesNotExist()
    }

    @Test
    fun aFailureThatSaidRetryWouldNotHelpOffersNoRetry() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(targetLanguage = INPUT_LANGUAGE, failure = MobileFailure.InvalidResponse),
            callbacks,
        )

        composeRule.onNodeWithTag("failure.message").assertIsDisplayed()
        composeRule.onNodeWithTag("lookup.retry").assertDoesNotExist()
        assertEquals(0, callbacks.retries.get())
    }

    // ---- #262: the like toggle on each counterpart ------------------------------

    @Test
    fun everyCounterpartCarriesItsLikeToggleAndTapsAreTheHostsAction() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(targetLanguage = INPUT_LANGUAGE, projection = projection()),
            callbacks,
        )

        // Each counterpart row carries its own like toggle, tagged with the
        // directed variant's id — the like's subject, the #151 edge — and a
        // tap names that id and nothing else: the like's subject is the edge,
        // not the sense the edge points at.
        composeRule.onNodeWithTag("like.$EDGE_TO_DE_B").assertIsDisplayed()
        composeRule.onNodeWithTag("like.$EDGE_TO_DE_A").assertIsDisplayed()
        composeRule.onNodeWithTag("like.$EDGE_TO_DE_B").performClick()
        composeRule.onNodeWithTag("like.$EDGE_TO_DE_A").performClick()

        assertEquals(listOf(EDGE_TO_DE_B, EDGE_TO_DE_A), callbacks.likes)
        assertEquals(0, callbacks.opens.size)

        // No server answer has arrived for either variant: both toggles show
        // unliked, and no total is claimed.
        assertEquals(2, composeRule.onAllNodesWithText(LIKE_LABEL).fetchSemanticsNodes().size)
        composeRule.onNodeWithTag("like.count.$EDGE_TO_DE_A", useUnmergedTree = true)
            .assertDoesNotExist()
    }

    @Test
    fun theServersLikeStateRendersTheToggleLikedWithItsCount() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(
                targetLanguage = INPUT_LANGUAGE,
                projection = projection(),
                likeStates = mapOf(EDGE_TO_DE_B to LikeState(liked = true, count = 3)),
            ),
            callbacks,
        )

        // The variant the server answered for shows the server's own state and
        // its total; the other counterpart keeps the unliked label.
        composeRule.onNodeWithText(LIKE_LIKED_LABEL).assertIsDisplayed()
        composeRule.onNodeWithText(COUNT_B).assertIsDisplayed()
        assertEquals(1, composeRule.onAllNodesWithText(LIKE_LABEL).fetchSemanticsNodes().size)
        assertEquals(0, callbacks.likes.size)
    }

    @Test
    fun aRunningLikeRequestDisablesItsToggle() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(
                targetLanguage = INPUT_LANGUAGE,
                projection = projection(),
                likePendingId = EDGE_TO_DE_A,
            ),
            callbacks,
        )

        // One write slot: while a like request runs, *both* toggles are
        // disabled, because a tap on the other row would be discarded by the
        // view model anyway — and no tap is passed on while they are dark.
        composeRule.onNodeWithTag("like.$EDGE_TO_DE_A").assertIsNotEnabled()
        composeRule.onNodeWithTag("like.$EDGE_TO_DE_B").assertIsNotEnabled()
        assertEquals(0, callbacks.likes.size)

        // The counterpart's navigation is a different action and stays
        // available while the write runs: pressing the row is still the host's
        // action to open that counterpart's sense.
        composeRule.onNodeWithTag("counterpart.open.$EDGE_TO_DE_B").performClick()
        assertEquals(listOf(DE_B_SENSE to INPUT_LANGUAGE), callbacks.opens)
    }

    @Test
    fun aFailedLikeSaysItsErrorAndTheRowKeepsTheServersState() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(
                targetLanguage = INPUT_LANGUAGE,
                projection = projection(),
                likeStates = mapOf(EDGE_TO_DE_B to LikeState(liked = true, count = 1)),
                likeFailure = MobileFailure.Unreachable,
            ),
            callbacks,
        )

        // The failure says itself, and the row it failed on keeps the state
        // the last successful answer gave it — the failure changes no state.
        composeRule.onNodeWithTag("like.failure").assertIsDisplayed()
        composeRule.onNodeWithText(LIKE_LIKED_LABEL).assertIsDisplayed()
        assertEquals(0, callbacks.likes.size)
    }

    @Test
    fun accountRequiredAsksToSignInWithoutSendingAnything() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(
                targetLanguage = INPUT_LANGUAGE,
                projection = projection(),
                accountRequired = true,
            ),
            callbacks,
        )

        // The prompt is on screen with its way to Settings, and the button is
        // the host's navigation action.
        composeRule.onNodeWithTag("account.required").assertIsDisplayed()
        composeRule.onNodeWithText(ACCOUNT_REQUIRED).assertIsDisplayed()
        composeRule.onNodeWithTag("account.required.settings").assertIsDisplayed()
            .performClick()
        assertEquals(1, callbacks.settings.get())

        // The prompt sends nothing on its own: no like tap has been passed
        // on, and the counterparts remain for the signed-in writer.
        assertEquals(0, callbacks.likes.size)
        assertEquals(2, counterpartCount())
    }

    // ---- The way back -----------------------------------------------------------

    @Test
    fun backGoesBackToTheCardTheCounterpartWasTappedOn() {
        val callbacks = Callbacks()
        showSenseScreen(
            SenseScreenState(targetLanguage = INPUT_LANGUAGE, projection = projection()),
            callbacks,
        )

        composeRule.onNodeWithTag("sense.back").assertIsDisplayed().performClick()

        assertEquals(1, callbacks.backs.get())
        assertEquals(0, callbacks.opens.size)
        assertEquals(0, callbacks.retries.get())
    }

    // ---- The route the destination registers ------------------------------------

    @Test
    fun theSenseRouteNamesItsSenseAndTheLanguageToReadItTowards() {
        // The pattern the host registers and the route one counterpart tap builds
        // are the same two slots, filled in the same order — the sense first, then
        // the language to read it towards.
        assertEquals("sense/{senseId}/{targetLanguage}", AppRoutes.SENSE)
        assertEquals("sense/$DE_B_SENSE/$INPUT_LANGUAGE", AppRoutes.sense(DE_B_SENSE, INPUT_LANGUAGE))
        assertEquals(
            listOf("{${AppRoutes.SENSE_ID}}", "{${AppRoutes.TARGET_LANGUAGE}}"),
            AppRoutes.SENSE.split('/').filter { segment -> segment.startsWith("{") },
        )
        // And the destination is given one argument for each of those placeholders.
        assertEquals(
            AppRoutes.SENSE.count { character -> character == '{' },
            AppRoutes.senseArguments.size,
        )
    }

    private companion object {
        /** The language of the input the writer came from, as the route carries it:
         *  a Russian lookup. */
        const val INPUT_LANGUAGE = "ru"

        /** The #151 fixture's pinned ids: its two approved German candidates and the
         *  directed edges that project them. */
        const val DE_A_SENSE = "22222222-2222-4222-8222-222222222222"
        const val DE_B_SENSE = "33333333-3333-4333-8333-333333333333"
        const val EDGE_TO_DE_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1"
        const val EDGE_TO_DE_B = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2"

        const val TEXT_A = "Die Kette entlanggehen"
        const val GLOSS_A = "jm entlang der Kette führen"
        const val TEXT_B = "Den Pfad weisen"
        const val GLOSS_B = "den Weg anzeigen"

        /** The tags one counterpart row puts on its own three lines. */
        const val TAG_RANK = "counterpart.rank"
        const val TAG_TEXT = "counterpart.text"
        const val TAG_GLOSS = "counterpart.gloss"

        /** The empty verdict the screen owes a projection with no counterparts. */
        const val NOTHING_STORED = "Nothing stored for this expression yet"

        /** The like toggle's two labels and the account-required prompt's
         *  wording, as `strings.xml` spells them. */
        const val LIKE_LABEL = "Like"
        const val LIKE_LIKED_LABEL = "Liked"
        const val COUNT_B = "3 likes"
        const val ACCOUNT_REQUIRED = "Sign in to like a counterpart."

        /** The projection the #151 fixture serves for its source sense, in the
         *  served order. */
        fun projection(): SenseProjection = SenseProjection(
            schemaVersion = SenseProjectionJson.SCHEMA_VERSION,
            senseId = "11111111-1111-4111-8111-111111111111",
            targetLanguage = "de",
            counterparts = listOf(
                Counterpart(
                    assertionId = EDGE_TO_DE_B,
                    targetSenseId = DE_B_SENSE,
                    language = "de",
                    displayText = TEXT_B,
                    gloss = GLOSS_B,
                ),
                Counterpart(
                    assertionId = EDGE_TO_DE_A,
                    targetSenseId = DE_A_SENSE,
                    language = "de",
                    displayText = TEXT_A,
                    gloss = GLOSS_A,
                ),
            ),
        )

        /** The same sense with nothing approved in the requested language. */
        fun emptyProjection(): SenseProjection = projection().copy(counterparts = emptyList())
    }
}
