package dev.phrasematch.android.community

import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phrasematch.android.lookup.MobileFailure
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #263 on device: the comment thread section, its four read states, and the
 * two writer-facing halves — the input for signed-in writers and the
 * account-required note for everyone else, and the terms dialog behind the
 * backend's missing-terms refusal.
 *
 * Every case here is a state-renderer case: [CommentThreadSection] is
 * supplied an immutable [CommentThreadState] and callback counters, because
 * the section is a pure renderer — it sends nothing, and every fact on it
 * comes from the state. The read and the write behind these states — the
 * terms refusal that raises the dialog, the acceptance that posts the kept
 * draft once, the kept draft on any failure, and the Retry that reloads — are
 * pinned by `CommentThreadViewModelTest`.
 *
 * Acceptance criteria:
 * - AC1: an anonymous writer sees the comments and `account.required` instead
 *   of the input;
 * - AC5: the terms dialog shows the `terms_development_text` string and
 *   `terms.accept`.
 *
 * GH-381 extracted that dialog into the shared [DevelopmentTermsDialog];
 * sharedTermsDialogKeepsTheCommentCallbacks proves the section's binding to
 * it still invokes the supplied accept and dismiss callbacks.
 *
 * The report path (GH-265) is covered by reportDialogOffersThreeReasons —
 * tapping `comment.report.<id>` shows the spam, abuse and other choices —
 * with the two verdicts the dialog shows (`report.sent`, `report.error`), and
 * by the anonymous tap, which presents the `account.required` prompt inside
 * the dialog with its reasons disabled and fires no report callback.
 * The other cases prove the section's remaining read states — the read in
 * progress, the empty answer, the failure with its Retry — the served order
 * the list keeps, and the signed-in writer's row posting the draft it shows.
 */
@RunWith(AndroidJUnit4::class)
class CommentThreadSectionTest {

    @get:Rule
    val composeRule = createComposeRule()

    // ---- The state-renderer harness -------------------------------------------

    /** The callback counters the renderer cases assert against. */
    private class Callbacks {
        /** Every send the section asked for, as the text it named. */
        val sends = CopyOnWriteArrayList<String>()

        /** Every draft edit the section forwarded. */
        val drafts = CopyOnWriteArrayList<String>()
        val accepts = AtomicInteger()
        val dismissals = AtomicInteger()
        val retries = AtomicInteger()

        /** Every report the section asked for, as the comment id and the
         *  chosen reason. */
        val reports = CopyOnWriteArrayList<Pair<Long, ReportReason>>()
        val reportDismissals = AtomicInteger()
    }

    /** Render [CommentThreadSection] over an immutable state, counting every
     *  callback. */
    private fun showSection(initial: CommentThreadState, callbacks: Callbacks) {
        composeRule.setContent {
            CommentThreadSection(
                state = initial,
                onSend = { text -> callbacks.sends += text },
                onAcceptTerms = { callbacks.accepts.incrementAndGet() },
                onRetry = { callbacks.retries.incrementAndGet() },
                onDraftChange = { text -> callbacks.drafts += text },
                onDismissTerms = { callbacks.dismissals.incrementAndGet() },
                onReport = { commentId, reason -> callbacks.reports += commentId to reason },
                onDismissReport = { callbacks.reportDismissals.incrementAndGet() },
            )
        }
    }

    /** The text the node carrying [tag] announces, read from the unmerged
     *  tree. */
    private fun textOf(tag: String, index: Int = 0): String {
        val config: SemanticsConfiguration =
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)[index]
                .fetchSemanticsNode().config
        return config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
    }

    /** How many comment rows are on screen — one per stored comment, counted
     *  on the rows' own body lines. */
    private fun commentCount(): Int =
        composeRule.onAllNodesWithTag(TAG_BODY, useUnmergedTree = true).fetchSemanticsNodes().size

    // ---- AC1: an anonymous writer reads, but cannot write ----------------------

    @Test
    fun anonymousReadsButCannotWrite() {
        val callbacks = Callbacks()
        showSection(
            CommentThreadState(
                thread = CommentThread(items = listOf(OLDER_COMMENT), nextBefore = null),
                signedIn = false,
            ),
            callbacks,
        )

        // The discussion is there to read: the thread's own comments, in the
        // server's order.
        assertEquals(1, commentCount())
        assertEquals(OLDER_BODY, textOf(TAG_BODY, 0))

        // And the account-required note stands in for the input: no text
        // field, no Send — an anonymous writer may read, writing needs an
        // account (CommentThreadViewModelTest pins the refusal behind it).
        composeRule.onNodeWithTag("account.required").assertIsDisplayed()
        composeRule.onNodeWithTag("comment.input").assertDoesNotExist()
        composeRule.onNodeWithTag("comment.send").assertDoesNotExist()
        assertEquals(0, callbacks.sends.size)
    }

    // ---- AC5: the terms dialog shows the development terms --------------------

    @Test
    fun termsDialogShowsTheDevelopmentTerms() {
        val callbacks = Callbacks()
        showSection(
            CommentThreadState(thread = EMPTY_THREAD, signedIn = true, draft = DRAFT, termsDialog = true),
            callbacks,
        )

        // The dialog shows the owner's development-terms placeholder — the
        // exact string resource, verbatim — beside the accept control.
        composeRule.onNodeWithTag("terms.dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("terms.text").assertIsDisplayed()
        assertEquals(DEVELOPMENT_TERMS_TEXT, textOf("terms.text", 0))
        composeRule.onNodeWithText(DEVELOPMENT_TERMS_TEXT).assertIsDisplayed()

        // The accept button is the section's one answer: pressing it is the
        // host's action — acceptTerms, then the kept draft once, which
        // CommentThreadViewModelTest.acceptingTermsSendsTheDraftOnce proves.
        composeRule.onNodeWithTag("terms.accept").assertIsDisplayed().performClick()
        assertEquals(1, callbacks.accepts.get())
        assertEquals(0, callbacks.dismissals.get())
        assertEquals(0, callbacks.retries.get())
    }

    // ---- GH-381: the extracted dialog keeps the comment callbacks -----------

    @Test
    fun sharedTermsDialogKeepsTheCommentCallbacks() {
        val callbacks = Callbacks()
        showSection(
            CommentThreadState(thread = EMPTY_THREAD, signedIn = true, draft = DRAFT, termsDialog = true),
            callbacks,
        )

        // The section's terms UI is now the extracted, stateless
        // [DevelopmentTermsDialog]: it shows the same copy and its controls
        // are wired to the section's supplied callbacks — the accept button
        // runs onAcceptTerms, and the cancel control runs onDismissTerms.
        composeRule.onNodeWithTag("terms.dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("terms.text").assertIsDisplayed()
        assertEquals(DEVELOPMENT_TERMS_TEXT, textOf("terms.text", 0))

        composeRule.onNodeWithTag("terms.accept").assertIsDisplayed().performClick()
        assertEquals(1, callbacks.accepts.get())
        assertEquals(0, callbacks.dismissals.get())

        composeRule.onNodeWithTag("terms.cancel").assertIsDisplayed().performClick()
        assertEquals(1, callbacks.accepts.get())
        assertEquals(1, callbacks.dismissals.get())
    }

    @Test
    fun termsAcceptanceFailureAppearsInsideTheDialog() {
        showSection(
            CommentThreadState(
                thread = EMPTY_THREAD,
                signedIn = true,
                draft = DRAFT,
                termsDialog = true,
                sendFailure = MobileFailure.Unreachable,
            ),
            Callbacks(),
        )

        composeRule.onNode(
            hasTestTag("failure.message") and hasAnyAncestor(isDialog()),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        composeRule.onNodeWithTag("terms.accept").assertIsEnabled()
    }

    // ---- The read in progress ---------------------------------------------------

    @Test
    fun aReadInProgressShowsProgressAndNoCommentsYet() {
        val callbacks = Callbacks()
        showSection(CommentThreadState(loading = true, signedIn = true, draft = DRAFT), callbacks)

        composeRule.onNodeWithTag("comment.loading").assertIsDisplayed()
        composeRule.onNodeWithText("Loading comments…").assertIsDisplayed()

        // A read that has not answered claims nothing yet: no comments, no
        // empty verdict, and no failure with a Retry.
        assertEquals(0, commentCount())
        composeRule.onNodeWithTag("comment.empty").assertDoesNotExist()
        composeRule.onNodeWithTag("failure.message").assertDoesNotExist()
        composeRule.onNodeWithTag("comment.input").assertIsEnabled()
        composeRule.onNodeWithTag("comment.send").assertIsNotEnabled()
    }

    // ---- The empty answer --------------------------------------------------------

    @Test
    fun anEmptyThreadSaysNoCommentsYet() {
        val callbacks = Callbacks()
        showSection(
            CommentThreadState(thread = EMPTY_THREAD),
            callbacks,
        )

        // The server answered with an empty page: that is the answer it is,
        // not a failure and not a hang.
        composeRule.onNodeWithTag("comment.empty").assertIsDisplayed()
        composeRule.onNodeWithText("No comments yet").assertIsDisplayed()
        assertEquals(0, commentCount())
        composeRule.onNodeWithTag("failure.message").assertDoesNotExist()
        composeRule.onNodeWithTag("lookup.retry").assertDoesNotExist()
    }

    // ---- A failed read, and the Retry it offers ---------------------------------

    @Test
    fun aFailedReadOffersRetryThatAsksForTheThreadAgain() {
        val callbacks = Callbacks()
        showSection(
            CommentThreadState(failure = MobileFailure.Unreachable, signedIn = true, draft = DRAFT),
            callbacks,
        )

        composeRule.onNodeWithTag("failure.message").assertIsDisplayed()
        composeRule.onNodeWithTag("comment.input").assertIsEnabled()
        composeRule.onNodeWithTag("comment.send").assertIsNotEnabled()

        // The failure said a retry is a real option, so Retry is there, and
        // pressing it is the host's action: the read that follows names the
        // same sense again, which CommentThreadViewModelTest.retryReloadsThread
        // proves.
        composeRule.onNodeWithTag("lookup.retry").assertIsDisplayed().performClick()
        assertEquals(1, callbacks.retries.get())
    }

    @Test
    fun aFailureThatSaidRetryWouldNotHelpOffersNoRetry() {
        val callbacks = Callbacks()
        showSection(CommentThreadState(failure = MobileFailure.InvalidResponse), callbacks)

        composeRule.onNodeWithTag("failure.message").assertIsDisplayed()
        composeRule.onNodeWithTag("lookup.retry").assertDoesNotExist()
        assertEquals(0, callbacks.retries.get())
    }

    // ---- The served order the list keeps -----------------------------------------

    @Test
    fun theThreadKeepsTheServedOrder() {
        val callbacks = Callbacks()
        showSection(
            CommentThreadState(
                thread = CommentThread(items = listOf(NEWER_COMMENT, OLDER_COMMENT), nextBefore = null),
            ),
            callbacks,
        )

        // The server serves newest first, and the list keeps that order: a
        // screen that sorted by content would show these two the other way
        // round.
        assertEquals(2, commentCount())
        assertEquals(NEWER_BODY, textOf(TAG_BODY, 0))
        assertEquals(OLDER_BODY, textOf(TAG_BODY, 1))
    }

    // ---- The signed-in writer's row ----------------------------------------------

    @Test
    fun aSignedInWriterSeesTheInputWithTheKeptDraftAndSendsIt() {
        val callbacks = Callbacks()
        showSection(
            CommentThreadState(
                thread = EMPTY_THREAD,
                signedIn = true,
                draft = DRAFT,
                sendFailure = MobileFailure.Unreachable,
            ),
            callbacks,
        )

        // The input belongs to the signed-in writer and shows the kept draft
        // the state holds; Send posts exactly what the field holds.
        composeRule.onNodeWithTag("comment.input").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithTag("failure.message").assertIsDisplayed()
        composeRule.onNodeWithTag("terms.dialog").assertDoesNotExist()
        composeRule.onNodeWithTag("account.required").assertDoesNotExist()
        composeRule.onNodeWithTag("comment.send").assertIsDisplayed()
        composeRule.onNodeWithTag("comment.send").performClick()

        assertEquals(listOf(DRAFT), callbacks.sends)
    }

    @Test
    fun aBlankDraftCannotBeSent() {
        val callbacks = Callbacks()
        showSection(CommentThreadState(thread = EMPTY_THREAD, signedIn = true, draft = "   "), callbacks)

        // The server's bound is 1 to 2000 code points, so a blank draft is
        // refused before it ever leaves: Send is there and disabled.
        composeRule.onNodeWithTag("comment.send").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithTag("comment.send").performClick()
        assertEquals(0, callbacks.sends.size)
    }

    // ---- AC5 (#265): the report dialog offers the three reasons ----------

    @Test
    fun reportDialogOffersThreeReasons() {
        val callbacks = Callbacks()
        showSection(
            CommentThreadState(
                thread = CommentThread(items = listOf(OLDER_COMMENT), nextBefore = null),
                signedIn = true,
            ),
            callbacks,
        )

        // Every comment carries its own report control; tapping it is the
        // section's one act and it opens the dialog.
        composeRule.onNodeWithTag("comment.report.${OLDER_COMMENT.id}").assertIsDisplayed()
        composeRule.onNodeWithTag("report.dialog").assertDoesNotExist()
        composeRule.onNodeWithTag("comment.report.${OLDER_COMMENT.id}").performClick()

        // The dialog shows the three reasons the report route reads, each by
        // its exact string, and nothing else's verdict — no attempt has been
        // made, so no `report.sent` and no `report.error`.
        composeRule.onNodeWithTag("report.dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("report.reason.spam").assertIsDisplayed()
        composeRule.onNodeWithTag("report.reason.abuse").assertIsDisplayed()
        composeRule.onNodeWithTag("report.reason.other").assertIsDisplayed()
        composeRule.onNodeWithText("Spam").assertIsDisplayed()
        composeRule.onNodeWithText("Abuse").assertIsDisplayed()
        composeRule.onNodeWithText("Other").assertIsDisplayed()
        composeRule.onNodeWithTag("report.sent").assertDoesNotExist()
        composeRule.onNodeWithTag("report.error").assertDoesNotExist()
        assertEquals(0, callbacks.reports.size)

        // Choosing a reason is the host's action for this comment — the
        // request behind it (and the retry after a failure) is pinned by
        // CommentThreadViewModelTest.failedReportCanBeRetried.
        composeRule.onNodeWithTag("report.reason.abuse").performClick()
        assertEquals(listOf(OLDER_COMMENT.id to ReportReason.ABUSE), callbacks.reports)
    }

    @Test
    fun reportVerdictsComeFromTheState() {
        val sentCallbacks = Callbacks()
        showSection(
            CommentThreadState(
                thread = CommentThread(items = listOf(OLDER_COMMENT), nextBefore = null),
                signedIn = true,
                reportSent = true,
            ),
            sentCallbacks,
        )
        composeRule.onNodeWithTag("comment.report.${OLDER_COMMENT.id}").performClick()

        // A landed report — a 201 new answer or a 200 repeat alike — is said
        // in the dialog with the `report.sent` string.
        composeRule.onNodeWithTag("report.sent").assertIsDisplayed()
        composeRule.onNodeWithText("Report sent. Thank you.").assertIsDisplayed()
        composeRule.onNodeWithTag("report.error").assertDoesNotExist()
    }

    @Test
    fun aFailedReportShowsTheErrorBesideTheReasons() {
        val failedCallbacks = Callbacks()
        showSection(
            CommentThreadState(
                thread = CommentThread(items = listOf(OLDER_COMMENT), nextBefore = null),
                signedIn = true,
                reportFailure = MobileFailure.Unreachable,
            ),
            failedCallbacks,
        )
        composeRule.onNodeWithTag("comment.report.${OLDER_COMMENT.id}").performClick()

        // The failure's verdict is the `report.error` string beside the
        // three reasons: choosing one again is the retry, and the reasons
        // stay pressable.
        composeRule.onNodeWithTag("report.error").assertIsDisplayed()
        composeRule.onNodeWithText("The report could not be sent. Choose a reason again to retry.")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("report.reason.spam").assertIsDisplayed()
        composeRule.onNodeWithTag("report.reason.spam").performClick()
        assertEquals(listOf(OLDER_COMMENT.id to ReportReason.SPAM), failedCallbacks.reports)
    }

    @Test
    fun aReportFailureWhileSignedOutOmitsTheRetryInstruction() {
        showSection(
            CommentThreadState(
                thread = CommentThread(items = listOf(OLDER_COMMENT), nextBefore = null),
                signedIn = false,
                reportFailure = MobileFailure.Unreachable,
            ),
            Callbacks(),
        )
        composeRule.onNodeWithTag("comment.report.${OLDER_COMMENT.id}").performClick()

        composeRule.onNodeWithTag("account.required").assertIsDisplayed()
        composeRule.onNodeWithTag("report.error").assertIsDisplayed()
        assertEquals("The report could not be sent.", textOf("report.error"))
        composeRule.onNodeWithTag("report.reason.spam").assertIsNotEnabled()
        composeRule.onNodeWithTag("report.reason.abuse").assertIsNotEnabled()
        composeRule.onNodeWithTag("report.reason.other").assertIsNotEnabled()
    }

    @Test
    fun anAnonymousTapOnReportLeavesTheAccountRequiredNote() {
        val callbacks = Callbacks()
        showSection(
            CommentThreadState(
                thread = CommentThread(items = listOf(OLDER_COMMENT), nextBefore = null),
                signedIn = false,
            ),
            callbacks,
        )

        // The account-required note stands in for the input before the tap.
        composeRule.onNodeWithTag("account.required").assertIsDisplayed()
        composeRule.onNodeWithTag("comment.report.${OLDER_COMMENT.id}").performClick()

        // The modal covers the underlying note, so the ask lives in the
        // active UI: the report dialog itself carries the account-required
        // prompt, tagged `account.required`, and it is the only node with
        // that tag while the dialog is up.
        composeRule
            .onNode(hasTestTag("account.required") and hasAnyAncestor(isDialog()), useUnmergedTree = true)
            .assertIsDisplayed()

        // The three reasons are shown but disabled: an anonymous selection
        // submits nothing, so pressing one invokes no callback — the section
        // sends nothing itself, and the view model's own guard keeps the
        // client call out too (CommentThreadViewModelTest.anonymousReportSendsNothing).
        composeRule.onNodeWithTag("report.reason.spam").assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithTag("report.reason.abuse").assertIsNotEnabled()
        composeRule.onNodeWithTag("report.reason.other").assertIsNotEnabled()
        composeRule.onNodeWithTag("report.reason.spam").performClick()

        // The callback trace is empty of any report: the disabled selection
        // invokes nothing. The one dismissal callback is the tap itself —
        // opening a fresh dialog spends any verdict the state still carries,
        // so a dialog recreated without an explicit dismissal starts clean.
        assertEquals(0, callbacks.reports.size)
        assertEquals(0, callbacks.sends.size)
        assertEquals(1, callbacks.reportDismissals.get())
    }

    private companion object {
        const val TAG_BODY = "comment.body"

        const val DRAFT = "A note on the Kette sense"

        val EMPTY_THREAD = CommentThread(items = emptyList(), nextBefore = null)

        const val NEWER_BODY = "Use it for the chain, not the path."
        const val OLDER_BODY = "The older note on this sense."

        /** The `terms_development_text` resource's exact value: the
         *  owner-approved placeholder, verbatim, as the ticket pins it. */
        const val DEVELOPMENT_TERMS_TEXT =
            "Development terms (placeholder): post only content you have the " +
                "right to share. These terms will be replaced before any release."

        val OLDER_COMMENT = Comment(
            id = 7,
            senseId = SENSE_ID,
            authorPrincipalId = AUTHOR_PRINCIPAL,
            body = OLDER_BODY,
            createdAt = "2026-12-20T10:00:00Z",
        )

        val NEWER_COMMENT = Comment(
            id = 8,
            senseId = SENSE_ID,
            authorPrincipalId = AUTHOR_PRINCIPAL,
            body = NEWER_BODY,
            createdAt = "2026-12-21T10:00:00Z",
        )

        const val SENSE_ID = "11111111-1111-4111-8111-111111111111"
        const val AUTHOR_PRINCIPAL = "33333333-3333-3333-3333-333333333333"
    }
}
