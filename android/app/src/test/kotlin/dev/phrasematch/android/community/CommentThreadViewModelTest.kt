package dev.phrasematch.android.community

import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.AccountState
import dev.phrasematch.android.account.CurrentSession
import dev.phrasematch.android.account.IdentityClient
import dev.phrasematch.android.account.IssuedNonce
import dev.phrasematch.android.account.IssuedSession
import dev.phrasematch.android.account.SessionCredentialStore
import dev.phrasematch.android.account.StoredSession
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// #263's comment thread view model: the one thread read the section is opened
// with, the explicit Retry that is the only thing that repeats it, and the
// write path — the kept draft, the missing-terms refusal, and the
// accept-terms-then-send-once flow behind it. The missing-terms refusal is
// the HTTP 403 whose decoded envelope says `terms_required` (GH-381) or that
// carried no decoded envelope; decodedTermsRefusalKeepsAndResendsCommentDraft
// proves the decoded case keeps the draft and resends it once.
//
// The client is a fake the test feeds and the session owner is the production
// AccountSessionManager over fakes, so every ordering is a step the test
// performs rather than a window it hopes to hit. Every call lands in one
// trace, and the trace is what proves the ACs: "posts the kept draft once"
// is the recorded sequence and nothing else, and "keeps the draft" is the
// state beside the recorded refusal.
//
// The signed-in fact comes from the real session owner: the harness seeds a
// stored account session, and the view model's own opening refreshes it into
// SignedIn — the same path the app takes when the writer already signed in
// through Settings.
//
// Acceptance criteria proved here:
// - AC2: after a terms refusal (HTTP 403), accepting calls acceptTerms and
//   posts the kept draft once, and the stored comment appears;
// - AC3: a failed send keeps the draft text;
// - AC4: after a failed thread load, Retry reloads it.
//
// The report path (GH-265) is covered by failedReportCanBeRetried — a failed
// report sets the report error and choosing a reason again sends again — by
// aDismissedReportsLateVerdictIsDroppedAndTheNextReportPublishesItsOwn, where
// a report that answers after its dialog was dismissed is dropped and the
// next attempt publishes its own result, and anonymousReportSendsNothing,
// where an anonymous tap makes no client call and the account-required
// prompt is the ask.
// The other cases prove the opening rule the read runs under — one request
// per opening, and an opening after a verdict sends nothing — the non-
// retryable verdict that offers no Retry, and the dismissed dialog that keeps
// the draft.

class CommentThreadViewModelTest {

    // ---- AC2: accepting the terms sends the kept draft once ------------------

    @Test
    fun acceptingTermsSendsTheDraftOnce() = commentTest { harness ->
        harness.store.seed(accountSession())
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()

        // The opening read the thread and the stored account session made the
        // writer signed in — the same trace the app's opening produces.
        assertEquals(
            listOf("store read $BACKEND_KEY", "client thread $SENSE_ID"),
            harness.trace,
        )
        assertEquals(AccountState.SignedIn, harness.manager.state.value)
        assertTrue(harness.state.signedIn)
        assertFalse(harness.state.loading)
        assertEquals(listOf(OLDER_COMMENT), harness.state.thread!!.items)

        // The first post meets the backend's missing-terms refusal: HTTP 403,
        // the status the merged route answers terms_required with. The dialog
        // is up and the draft is kept, not sent anywhere.
        harness.client.enqueueComment(CommentAnswer.Err(ClientFailure.Http(403, null)))
        harness.viewModel.send(DRAFT)
        advanceUntilIdle()

        assertTrue(harness.state.termsDialog)
        assertEquals(DRAFT, harness.state.draft)
        assertFalse(harness.state.sending)
        assertNull(harness.state.sendFailure)
        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client thread $SENSE_ID",
                "client addComment $SENSE_ID $DRAFT",
            ),
            harness.trace,
        )

        // Accepting runs the acceptance, and only then the kept draft — once.
        harness.client.enqueueComment(CommentAnswer.Of(NEW_COMMENT))
        harness.viewModel.acceptTerms()
        advanceUntilIdle()

        assertEquals(
            "the acceptance, then one post of the kept draft — and nothing more",
            listOf(
                "store read $BACKEND_KEY",
                "client thread $SENSE_ID",
                "client addComment $SENSE_ID $DRAFT",
                "client acceptTerms",
                "client addComment $SENSE_ID $DRAFT",
            ),
            harness.trace,
        )
        assertEquals(1, harness.client.acceptTermsCalls)
        assertEquals(listOf(DRAFT, DRAFT), harness.client.addCommentTexts)

        // The stored comment appears at the head of the newest-first thread,
        // the draft is spent, and the dialog is answered.
        assertFalse(harness.state.termsDialog)
        assertEquals("", harness.state.draft)
        assertFalse(harness.state.sending)
        assertNull(harness.state.sendFailure)
        assertEquals(listOf(NEW_COMMENT, OLDER_COMMENT), harness.state.thread!!.items)
    }

    // ---- GH-381: the decoded terms_required refusal keeps and resends ------

    @Test
    fun decodedTermsRefusalKeepsAndResendsCommentDraft() = commentTest { harness ->
        harness.store.seed(accountSession())
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()
        assertTrue(harness.state.signedIn)

        // The post meets the backend's decoded missing-terms refusal: HTTP 403
        // with the `terms_required` envelope the contract now decodes. The
        // dialog is up and the draft is kept, not sent anywhere — the same
        // answer the undecodable 403 gives.
        harness.client.enqueueComment(
            CommentAnswer.Err(
                ClientFailure.Http(
                    403,
                    ApiError("terms_required", "contributing to the community requires accepting the terms first", false),
                )
            )
        )
        harness.viewModel.send(DRAFT)
        advanceUntilIdle()

        assertTrue(harness.state.termsDialog)
        assertEquals(DRAFT, harness.state.draft)
        assertFalse(harness.state.sending)
        assertNull(harness.state.sendFailure)
        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client thread $SENSE_ID",
                "client addComment $SENSE_ID $DRAFT",
            ),
            harness.trace,
        )

        // Accepting runs the acceptance, and only then the kept draft — once.
        harness.client.enqueueComment(CommentAnswer.Of(NEW_COMMENT))
        harness.viewModel.acceptTerms()
        advanceUntilIdle()

        assertEquals(
            "the acceptance, then one post of the kept draft — and nothing more",
            listOf(
                "store read $BACKEND_KEY",
                "client thread $SENSE_ID",
                "client addComment $SENSE_ID $DRAFT",
                "client acceptTerms",
                "client addComment $SENSE_ID $DRAFT",
            ),
            harness.trace,
        )
        assertEquals(1, harness.client.acceptTermsCalls)
        assertEquals(listOf(DRAFT, DRAFT), harness.client.addCommentTexts)

        assertFalse(harness.state.termsDialog)
        assertEquals("", harness.state.draft)
        assertFalse(harness.state.sending)
        assertNull(harness.state.sendFailure)
        assertEquals(listOf(NEW_COMMENT, OLDER_COMMENT), harness.state.thread!!.items)
    }

    // ---- AC3: a failed send keeps the draft ----------------------------------

    @Test
    fun failedSendKeepsDraft() = commentTest { harness ->
        harness.store.seed(accountSession())
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()
        assertTrue(harness.state.signedIn)

        // The post never left: the device saw no answer. The verdict stands
        // beside the kept draft — the writer never retypes what the server
        // refused — and the thread is untouched.
        harness.client.enqueueComment(CommentAnswer.Err(ClientFailure.Unreachable))
        harness.viewModel.send(DRAFT)
        advanceUntilIdle()

        assertEquals(listOf("store read $BACKEND_KEY", "client thread $SENSE_ID", "client addComment $SENSE_ID $DRAFT"), harness.trace)
        assertEquals(MobileFailure.Unreachable, harness.state.sendFailure)
        assertEquals(DRAFT, harness.state.draft)
        assertFalse(harness.state.sending)
        assertFalse(harness.state.termsDialog)
        assertEquals(listOf(OLDER_COMMENT), harness.state.thread!!.items)
    }

    @Test
    fun forbiddenOriginKeepsDraftWithoutOfferingTerms() = commentTest { harness ->
        harness.store.seed(accountSession())
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()

        val error = ApiError("forbidden_origin", "Origin forbidden", retryable = false)
        harness.client.enqueueComment(CommentAnswer.Err(ClientFailure.Http(403, error)))
        harness.viewModel.send(DRAFT)
        advanceUntilIdle()

        assertEquals(listOf(DRAFT), harness.client.addCommentTexts)
        assertEquals(DRAFT, harness.state.draft)
        assertEquals(MobileFailure.Http("forbidden_origin", retryable = false), harness.state.sendFailure)
        assertFalse(harness.state.sending)
        assertFalse(harness.state.termsDialog)
    }

    @Test
    fun failedTermsAcceptanceKeepsDialogAndDraftWithoutPostingAgain() = commentTest { harness ->
        harness.store.seed(accountSession())
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()
        harness.client.enqueueComment(CommentAnswer.Err(ClientFailure.Http(403, null)))
        harness.viewModel.send(DRAFT)
        advanceUntilIdle()

        harness.client.acceptTermsFailure = ClientFailure.Unreachable
        harness.viewModel.acceptTerms()
        advanceUntilIdle()

        assertEquals(1, harness.client.acceptTermsCalls)
        assertEquals(listOf(DRAFT), harness.client.addCommentTexts)
        assertTrue(harness.state.termsDialog)
        assertFalse(harness.state.sending)
        assertEquals(DRAFT, harness.state.draft)
        assertEquals(MobileFailure.Unreachable, harness.state.sendFailure)
    }

    @Test
    fun successfulAcceptanceClosesDialogBeforePostingAndFailedPostLeavesDraftEditable() = commentTest { harness ->
        harness.store.seed(accountSession())
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()
        harness.client.enqueueComment(CommentAnswer.Err(ClientFailure.Http(403, null)))
        harness.viewModel.send(DRAFT)
        advanceUntilIdle()
        assertTrue(harness.state.termsDialog)

        val postGate = CompletableDeferred<Unit>()
        harness.client.commentGate = postGate
        harness.client.enqueueComment(CommentAnswer.Err(ClientFailure.Unreachable))
        harness.viewModel.acceptTerms()
        advanceUntilIdle()

        assertTrue(harness.state.sending)
        assertFalse(harness.state.termsDialog)
        assertEquals(listOf(DRAFT, DRAFT), harness.client.addCommentTexts)

        postGate.complete(Unit)
        advanceUntilIdle()

        assertFalse(harness.state.termsDialog)
        assertFalse(harness.state.sending)
        assertEquals(DRAFT, harness.state.draft)
        assertEquals(MobileFailure.Unreachable, harness.state.sendFailure)

        harness.viewModel.acceptTerms()
        advanceUntilIdle()
        assertEquals(1, harness.client.acceptTermsCalls)
        assertEquals(listOf(DRAFT, DRAFT), harness.client.addCommentTexts)

        harness.viewModel.draftChanged("$DRAFT, edited")
        assertEquals("$DRAFT, edited", harness.state.draft)
        assertNull(harness.state.sendFailure)
    }

    // ---- AC4: Retry reloads the thread ---------------------------------------

    @Test
    fun retryReloadsThread() = commentTest { harness ->
        harness.store.seed(accountSession())
        val readGate = CompletableDeferred<Unit>()
        harness.client.threadGate = readGate
        harness.client.enqueueThread(ThreadAnswer.Err(ClientFailure.Unreachable))
        harness.viewModel.open()
        advanceUntilIdle()

        assertTrue(harness.state.loading)
        assertTrue(harness.state.signedIn)
        harness.viewModel.draftChanged(DRAFT)
        harness.viewModel.send(DRAFT)
        advanceUntilIdle()
        assertTrue(harness.client.addCommentTexts.isEmpty())

        readGate.complete(Unit)
        advanceUntilIdle()

        // The verdict is the one the rest of the app gives for the same way
        // an exchange ended, and it is retryable — which is why the screen
        // puts a Retry beside it (CommentThreadSectionTest proves the
        // control itself).
        assertEquals(MobileFailure.Unreachable, harness.state.failure)
        assertTrue(requireNotNull(harness.state.failure).retryable)
        assertFalse(harness.state.loading)
        assertNull(harness.state.thread)
        harness.viewModel.send(DRAFT)
        advanceUntilIdle()
        assertTrue(harness.client.addCommentTexts.isEmpty())
        assertEquals(DRAFT, harness.state.draft)

        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.retry()
        advanceUntilIdle()

        // The retry asks for exactly what the opening asked for: this sense's
        // thread, and nothing else — the account state is re-read on the way.
        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client thread $SENSE_ID",
                "store read $BACKEND_KEY",
                "client thread $SENSE_ID",
            ),
            harness.trace,
        )
        assertEquals(thread(), harness.state.thread)
        assertNull(harness.state.failure)
        assertFalse(harness.state.loading)

        harness.client.enqueueComment(CommentAnswer.Of(NEW_COMMENT))
        harness.viewModel.send(harness.state.draft)
        advanceUntilIdle()
        assertEquals(listOf(DRAFT), harness.client.addCommentTexts)
        assertEquals(listOf(NEW_COMMENT, OLDER_COMMENT), harness.state.thread!!.items)
    }

    // ---- the opening rule the read runs under ---------------------------------

    @Test
    fun openingLoadsTheThreadOnceAndStaysAnswered() = commentTest { harness ->
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()

        // A destination re-created while the read is running, and an opening
        // after the answer landed, both earn nothing: the thread is here.
        harness.viewModel.open()
        advanceUntilIdle()

        assertEquals(listOf(SENSE_ID), harness.client.calls)
        assertEquals(thread(), harness.state.thread)
    }

    @Test
    fun openingAfterAFailedLoadSendsNothing() = commentTest { harness ->
        harness.client.enqueueThread(ThreadAnswer.Err(ClientFailure.Unreachable))
        harness.viewModel.open()
        advanceUntilIdle()

        // The verdict stands until the writer acts on it: opening the thread
        // again is Retry's job, not the destination's.
        harness.viewModel.open()
        advanceUntilIdle()

        assertEquals(listOf(SENSE_ID), harness.client.calls)
        assertEquals(MobileFailure.Unreachable, harness.state.failure)
    }

    @Test
    fun aFailureThatSaidRetryWouldNotHelpSendsNothing() = commentTest { harness ->
        harness.client.enqueueThread(ThreadAnswer.Err(ClientFailure.InvalidResponse))
        harness.viewModel.open()
        advanceUntilIdle()

        val failure = requireNotNull(harness.state.failure)
        assertFalse(failure.retryable)

        harness.viewModel.retry()
        advanceUntilIdle()

        assertEquals(listOf(SENSE_ID), harness.client.calls)
        assertEquals(MobileFailure.InvalidResponse, harness.state.failure)
    }

    // ---- the dismissed dialog -------------------------------------------------

    @Test
    fun dismissingTheTermsDialogKeepsTheDraft() = commentTest { harness ->
        harness.store.seed(accountSession())
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()

        harness.client.enqueueComment(CommentAnswer.Err(ClientFailure.Http(403, null)))
        harness.viewModel.send(DRAFT)
        advanceUntilIdle()
        assertTrue(harness.state.termsDialog)

        // Cancelling the dialog answers nothing: no acceptance, no post, and
        // the draft stays for the next attempt.
        harness.viewModel.dismissTerms()
        advanceUntilIdle()

        assertFalse(harness.state.termsDialog)
        assertEquals(DRAFT, harness.state.draft)
        assertEquals(
            listOf("store read $BACKEND_KEY", "client thread $SENSE_ID", "client addComment $SENSE_ID $DRAFT"),
            harness.trace,
        )
    }

    // ---- the report path (#265) --------------------------------------------------

    @Test
    fun failedReportCanBeRetried() = commentTest { harness ->
        harness.store.seed(accountSession())
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()
        assertTrue(harness.state.signedIn)

        // The first report never landed: the failure is the report dialog's
        // verdict — `report.error` beside the reasons — and nothing is sent.
        harness.client.enqueueReport(ReportAnswer.Err(ClientFailure.Unreachable))
        harness.viewModel.report(OLDER_COMMENT.id, ReportReason.SPAM)
        advanceUntilIdle()

        assertEquals(MobileFailure.Unreachable, harness.state.reportFailure)
        assertFalse(harness.state.reportSent)
        assertFalse(harness.state.reporting)

        // Choosing a reason again is the retry: the second attempt sends
        // again — the same comment, a different reason — and its success
        // replaces the failure verdict with `report.sent`.
        harness.client.enqueueReport(ReportAnswer.Landed)
        harness.viewModel.report(OLDER_COMMENT.id, ReportReason.OTHER)
        advanceUntilIdle()

        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client thread $SENSE_ID",
                "client report comment:${OLDER_COMMENT.id}:spam",
                "client report comment:${OLDER_COMMENT.id}:other",
            ),
            harness.trace,
        )
        assertEquals(
            listOf("comment:${OLDER_COMMENT.id}:spam", "comment:${OLDER_COMMENT.id}:other"),
            harness.client.reports,
        )
        assertTrue(harness.state.reportSent)
        assertNull(harness.state.reportFailure)
        assertFalse(harness.state.reporting)
    }

    @Test
    fun aDismissedReportsLateVerdictIsDroppedAndTheNextReportPublishesItsOwn() = commentTest { harness ->
        harness.store.seed(accountSession())
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()
        assertTrue(harness.state.signedIn)

        // The first report's answer is held: the request is in flight while
        // the reader dismisses its dialog.
        val reportGate = CompletableDeferred<Unit>()
        harness.client.reportGate = reportGate
        harness.client.enqueueReport(ReportAnswer.Err(ClientFailure.Unreachable))
        harness.viewModel.report(OLDER_COMMENT.id, ReportReason.SPAM)
        advanceUntilIdle()
        assertTrue(harness.state.reporting)

        // The dismissal spends the verdict the dialog showed; the request in
        // flight still holds the in-flight flag until it answers.
        harness.viewModel.dismissReport()
        assertFalse(harness.state.reportSent)
        assertNull(harness.state.reportFailure)
        assertTrue(harness.state.reporting)

        // The late failure lands after the dismissal: it is dropped — no
        // `report.error` appears for a dialog that is no longer up — and the
        // in-flight flag is still released when the request finishes.
        reportGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(harness.state.reporting)
        assertFalse(harness.state.reportSent)
        assertNull(harness.state.reportFailure)

        // A subsequent report records its own result: it sends again and its
        // success — `report.sent` — is the verdict published.
        harness.client.enqueueReport(ReportAnswer.Landed)
        harness.viewModel.report(OLDER_COMMENT.id, ReportReason.ABUSE)
        advanceUntilIdle()

        assertEquals(
            listOf(
                "store read $BACKEND_KEY",
                "client thread $SENSE_ID",
                "client report comment:${OLDER_COMMENT.id}:spam",
                "client report comment:${OLDER_COMMENT.id}:abuse",
            ),
            harness.trace,
        )
        assertEquals(
            listOf("comment:${OLDER_COMMENT.id}:spam", "comment:${OLDER_COMMENT.id}:abuse"),
            harness.client.reports,
        )
        assertTrue(harness.state.reportSent)
        assertNull(harness.state.reportFailure)
        assertFalse(harness.state.reporting)
    }

    @Test
    fun anonymousReportSendsNothing() = commentTest { harness ->
        // No session is seeded: the session owner sees an anonymous session.
        harness.client.enqueueThread(ThreadAnswer.Of(thread()))
        harness.viewModel.open()
        advanceUntilIdle()
        assertFalse(harness.state.signedIn)

        harness.viewModel.report(OLDER_COMMENT.id, ReportReason.SPAM)
        advanceUntilIdle()

        // No client call of any kind: the account-required note the section
        // already shows for anonymous writers is the ask, and there is no
        // verdict for the dialog to show.
        assertTrue(harness.trace.none { it.startsWith("client report") })
        assertTrue(harness.client.reports.isEmpty())
        assertFalse(harness.state.reportSent)
        assertNull(harness.state.reportFailure)
        assertFalse(harness.state.reporting)
    }

    // ---- harness ---------------------------------------------------------------

    /** Run [body] against a [Harness] whose main dispatcher is the test
     *  dispatcher, so the view model's work runs where the test can drive it
     *  and has settled by the time the test looks at it. */
    private fun commentTest(
        body: suspend TestScope.(Harness) -> Unit,
    ) {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val harness = Harness()
                try {
                    body(harness)
                } finally {
                    harness.viewModel.close()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** One comment thread section under test: a client the test feeds, the
     *  production session owner over fakes, and a log sink — every
     *  collaborator recording into one [trace]. */
    private class Harness {
        val trace = mutableListOf<String>()
        val client = FakeCommunityClient(trace)
        val store = FakeSessionStore(trace)
        val identity = FakeIdentityClient()
        val manager = AccountSessionManager(BACKEND_KEY, identity, store, pinnedClock())
        val logs = mutableListOf<String>()
        val viewModel = CommentThreadViewModel(SENSE_ID, client, manager, logs::add)

        /** The state on screen right now, as the flow itself holds it. */
        val state: CommentThreadState get() = viewModel.state.value
    }

    /** One reply the fake client can give to a thread read. */
    private sealed interface ThreadAnswer {
        data class Of(val thread: CommentThread) : ThreadAnswer
        data class Err(val failure: ClientFailure) : ThreadAnswer
    }

    /** One reply the fake client can give to a comment post. */
    private sealed interface CommentAnswer {
        data class Of(val comment: Comment) : CommentAnswer
        data class Err(val failure: ClientFailure) : CommentAnswer
    }

    /** One reply the fake client can give to a report: it landed, or it
     *  failed with the queued failure. */
    private sealed interface ReportAnswer {
        data object Landed : ReportAnswer
        data class Err(val failure: ClientFailure) : ReportAnswer
    }

    /** The [CommunityClient] the tests drive: it records every call into the
     *  shared trace and answers with what the test queued. */
    private class FakeCommunityClient(private val trace: MutableList<String>) : CommunityClient {

        /** Every `thread` call's sense id, in order. */
        val calls = mutableListOf<String>()

        /** Every `addComment` call's text, in order. */
        val addCommentTexts = mutableListOf<String>()

        /** How many times the acceptance route ran. */
        var acceptTermsCalls = 0
            private set

        var acceptTermsFailure: ClientFailure? = null
        var threadGate: CompletableDeferred<Unit>? = null
        var commentGate: CompletableDeferred<Unit>? = null
        var reportGate: CompletableDeferred<Unit>? = null

        /** Every `report` call as `targetType:targetId:reason`, in order. */
        val reports = mutableListOf<String>()

        private val threadReplies = ArrayDeque<ThreadAnswer>()
        private val commentReplies = ArrayDeque<CommentAnswer>()
        private val reportReplies = ArrayDeque<ReportAnswer>()

        fun enqueueThread(answer: ThreadAnswer) {
            threadReplies.addLast(answer)
        }

        fun enqueueComment(answer: CommentAnswer) {
            commentReplies.addLast(answer)
        }

        fun enqueueReport(answer: ReportAnswer) {
            reportReplies.addLast(answer)
        }

        override suspend fun acceptTerms() {
            trace += "client acceptTerms"
            acceptTermsCalls += 1
            acceptTermsFailure?.let { throw it }
        }

        override suspend fun setLike(variantId: String, liked: Boolean): LikeState =
            throw UnsupportedOperationException("the comment thread sets no like")

        override suspend fun thread(senseId: String): CommentThread {
            trace += "client thread $senseId"
            calls += senseId
            threadGate?.await()
            return when (val answer = threadReplies.removeFirstOrNull()) {
                is ThreadAnswer.Of -> answer.thread
                is ThreadAnswer.Err -> throw answer.failure
                null -> throw AssertionError("the test queued no answer for thread $senseId")
            }
        }

        override suspend fun addComment(senseId: String, text: String): Comment {
            trace += "client addComment $senseId $text"
            addCommentTexts += text
            commentGate?.await()
            return when (val answer = commentReplies.removeFirstOrNull()) {
                is CommentAnswer.Of -> answer.comment
                is CommentAnswer.Err -> throw answer.failure
                null -> throw AssertionError("the test queued no answer for the comment on $senseId")
            }
        }

        override suspend fun report(target: ReportTarget, reason: ReportReason) {
            val call = "${target.type.wire}:${target.id}:${reason.wire}"
            trace += "client report $call"
            reports += call
            reportGate?.await()
            when (val answer = reportReplies.removeFirstOrNull()) {
                is ReportAnswer.Landed -> Unit
                is ReportAnswer.Err -> throw answer.failure
                null -> throw AssertionError("the test queued no answer for report $call")
            }
        }
    }

    /** The identity routes the comment thread never walks, so every method
     *  says so rather than guessing an answer. */
    private class FakeIdentityClient : IdentityClient {
        override suspend fun createAnonymous(): IssuedSession =
            throw UnsupportedOperationException("the seeded session is never replaced")

        override suspend fun current(credential: String): CurrentSession =
            throw UnsupportedOperationException("the thread walks no identity route")

        override suspend fun googleNonce(credential: String): IssuedNonce =
            throw UnsupportedOperationException("the thread walks no identity route")

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession =
            throw UnsupportedOperationException("the thread walks no identity route")

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession =
            throw UnsupportedOperationException("the thread walks no identity route")

        override suspend fun deleteAccount(credential: String) {
            throw UnsupportedOperationException("the thread deletes no account")
        }
    }

    /** The session store under test is told about, recording into [trace]. */
    private class FakeSessionStore(private val trace: MutableList<String>) : SessionCredentialStore {

        private var stored: StoredSession? = null

        fun seed(session: StoredSession) {
            stored = session
        }

        override suspend fun read(backendKey: String): StoredSession? {
            require(backendKey == BACKEND_KEY) { "the view model asked another backend: $backendKey" }
            trace += "store read $backendKey"
            return stored
        }

        override suspend fun write(backendKey: String, session: StoredSession) {
            require(backendKey == BACKEND_KEY) { "the view model wrote another backend: $backendKey" }
            trace += "store write $backendKey ${session.credential}"
            stored = session
        }

        override suspend fun clear(backendKey: String) {
            require(backendKey == BACKEND_KEY) { "the view model cleared another backend: $backendKey" }
            trace += "store clear $backendKey"
            stored = null
        }
    }

    private companion object {
        /** The clock every expiry comparison runs against. */
        fun pinnedClock(): Clock = Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC)

        const val BACKEND_KEY = "https://pilot.example.org/pm"
        const val NOW = "2026-01-01T00:00:00Z"
        const val LATER = "2026-01-31T00:00:00Z"

        const val ACCOUNT_PRINCIPAL = "22222222-2222-2222-2222-222222222222"
        const val AUTHOR_PRINCIPAL = "33333333-3333-3333-3333-333333333333"

        const val SENSE_ID = "11111111-1111-4111-8111-111111111111"
        const val DRAFT = "A note on the Kette sense"

        /** The stored account session the seeded store carries. */
        fun accountSession(): StoredSession =
            StoredSession(ACCOUNT_PRINCIPAL, "acct-1", LATER, isAccount = true)

        /** The thread page the fake serves: one stored comment, newest first. */
        fun thread(): CommentThread =
            CommentThread(items = listOf(OLDER_COMMENT), nextBefore = null)

        val OLDER_COMMENT = Comment(
            id = 7,
            senseId = SENSE_ID,
            authorPrincipalId = AUTHOR_PRINCIPAL,
            body = "Use it for the chain, not the path.",
            createdAt = "2026-12-20T10:00:00Z",
        )

        val NEW_COMMENT = Comment(
            id = 8,
            senseId = SENSE_ID,
            authorPrincipalId = ACCOUNT_PRINCIPAL,
            body = DRAFT,
            createdAt = "2026-12-26T09:30:00Z",
        )
    }
}
