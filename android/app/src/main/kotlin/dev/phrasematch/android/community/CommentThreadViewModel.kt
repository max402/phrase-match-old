package dev.phrasematch.android.community

import android.util.Log
import androidx.lifecycle.ViewModel
import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.AccountState
import dev.phrasematch.android.lookup.FailureMapper
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Everything one sense's comment thread shows at one moment, in one immutable
// value (#263, part of #4).
//
// A thread section has one source: the page CommunityClient.thread answers
// for the sense the section was opened on, newest first in the server's own
// order. [signedIn] mirrors the session owner's own state, so the input
// appears for an account and the account-required note stands in for it
// while the backend sees an anonymous session.
//
// - [loading] is the read's own in-progress fact: it says a thread is on its
//   way, and it is the only reason the screen shows no comments yet.
// - [failure] is what to tell the writer about a read that brought no thread,
//   in the form [MobileFailure] gives it. It appears only where there is no
//   thread to show, and only a *retryable* one comes with a Retry.
// - [draft] is the writer's kept comment text. It survives every failure —
//   the writer never retypes what the server refused — and is what the
//   terms flow sends once the acceptance lands.
// - [sending] is a comment post or terms acceptance in flight.
//   [sendFailure] is shown in the terms dialog or beside the kept draft.
// - [termsDialog] is the backend's missing-terms refusal (HTTP 403): the
//   dialog is up, and accepting it runs acceptTerms and then sends the kept
//   draft exactly once.
// - [reporting], [reportSent] and [reportFailure] are the report path (#265):
//   [report] files one chosen reason against one comment for a signed-in
//   writer — an anonymous tap sends nothing — and the two verdicts are what
//   the report dialog shows while it is up. Choosing a reason again after a
//   failure is the retry.

/** The whole state of one sense's comment thread section. */
data class CommentThreadState(
    /** Whether the thread read for this sense is still on its way. */
    val loading: Boolean = false,

    /** The thread page the read answered with, once it has arrived. */
    val thread: CommentThread? = null,

    /** What to tell the writer about a read that brought no thread. */
    val failure: MobileFailure? = null,

    /** Whether the backend sees the caller's account session: the input and
     *  the Send button belong to signed-in writers, the account-required note
     *  to everyone else. */
    val signedIn: Boolean = false,

    /** The writer's kept comment text. */
    val draft: String = "",

    /** Whether a comment post or terms acceptance is in flight. */
    val sending: Boolean = false,

    /** The failure from posting a comment or accepting the terms. */
    val sendFailure: MobileFailure? = null,

    /** Whether the terms dialog is up after a missing-terms refusal. */
    val termsDialog: Boolean = false,

    /** Whether a report is in flight. */
    val reporting: Boolean = false,

    /** Whether the caller's last report landed — the report dialog says so
     *  with `report.sent` while it is up, and a new attempt clears it. */
    val reportSent: Boolean = false,

    /** The failure from reporting, in the form [MobileFailure] gives it: the
     *  dialog says it with `report.error`, and choosing a reason again — the
     *  retry — clears it before it sends. */
    val reportFailure: MobileFailure? = null,
)

/** The log tag every comment-thread transition is reported under. */
private const val COMMENT_LOG_TAG = "PhraseMatchComments"

/**
 * Drives one sense's comment thread section (#263, part of #4): the thread
 * read the section is opened with, the explicit Retry that is the only thing
 * that repeats it, and the write path — the kept draft, the missing-terms
 * refusal, and the accept-terms-then-send-once flow behind it.
 *
 * # One request per opening
 *
 * [open] is the host's action for the section and it is deliberately
 * re-runnable, exactly like [dev.phrasematch.android.knowledge.SenseViewModel]:
 * while a read is in flight, and once the thread has an answer — a page or a
 * retryable verdict beside which the writer can press Retry — nothing is
 * re-sent. A failed read is retried by [retry] alone.
 *
 * # The write path
 *
 * [send] takes the writer's text, keeps it as [CommentThreadState.draft]
 * before the request leaves, and posts it once. The missing-terms refusal —
 * an HTTP 403 whose decoded envelope says `terms_required`, or a 403 that
 * carried no decoded envelope — raises [CommentThreadState.termsDialog] with
 * the draft kept. [acceptTerms] then runs `client.acceptTerms()` and posts
 * the kept draft exactly once. Every other failure is [FailureMapper]'s
 * verdict beside the kept draft: the writer never retypes what the server
 * refused.
 *
 * [signedIn] is derived from the session owner's own
 * [AccountSessionManager.state], collected from construction, so a sign-in
 * that lands while the screen is up turns the account-required note into the
 * input without this type deciding anything itself.
 *
 * @param senseId the sense whose thread is read and written, verbatim: the
 *  id the read asks for and the id the comment is filed on.
 * @param client the community client every call goes to: the #160 routes in
 *  the app, a recorded fake in a test.
 * @param account the session owner whose state decides who may write, and
 *  whose [AccountSessionManager.refresh] the opening runs so a stored account
 *  session is reflected without a detour through Settings.
 * @param emitLog receives every line this type logs: progress only —
 *  situations, failure tokens and counts — never the comment text.
 */
class CommentThreadViewModel(
    private val senseId: String,
    private val client: CommunityClient,
    private val account: AccountSessionManager,
    private val emitLog: (String) -> Unit = { line -> Log.d(COMMENT_LOG_TAG, line) },
) : ViewModel(), AutoCloseable {

    private val _state = MutableStateFlow(CommentThreadState())

    /** Everything the thread section shows, current and every later change.
     *  Read-only: the only way into it is a user action on this type. */
    val state: StateFlow<CommentThreadState> = _state.asStateFlow()

    /** Everything asynchronous this type starts. [close] cancels it, so no
     *  read or post outlives the view model it was started for.
     *
     *  It dispatches on [Dispatchers.Main], which is what makes the in-flight
     *  flags single-writer state: the public methods run on the UI thread and
     *  every continuation that could touch them is posted back to it. */
    private val workScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** The job of the thread read in flight, if any. */
    private var loadJob: Job? = null

    /** The report dialog's generation (#265). [report] captures the current
     *  generation with the attempt it starts, and [dismissReport] spends it;
     *  [runReport] publishes a verdict only while the generation still
     *  matches, so a response that lands after its dialog was dismissed is
     *  dropped instead of appearing under a later comment's dialog. */
    private var reportGeneration = 0L

    init {
        // The signed-in fact mirrors the session owner, collected from
        // construction: a sign-in that lands while the screen is up is
        // reflected here without this type deciding anything itself.
        workScope.launch {
            account.state.collect { accountState ->
                publish { it.copy(signedIn = accountState == AccountState.SignedIn) }
            }
        }
    }

    /** Ask for this sense's thread: the one read the section is opened with.
     *
     *  Idempotent on purpose, exactly like the sense screen's open: while a
     *  read is in flight nothing is added, and once this sense has an answer
     *  — a page, or a verdict beside which the writer can press Retry —
     *  nothing is re-sent. A failed read is retried by [retry] alone. */
    fun open() {
        val current = _state.value
        if (current.loading) return
        if (current.thread != null || current.failure != null) return
        startLoad()
    }

    /** Ask for this same thread again, on explicit action only.
     *
     *  The retry carries exactly what the opening carried — this sense id —
     *  because the only thing that changed is that the writer asked. A screen
     *  with no failure sends nothing, and so does a failure that said a retry
     *  would land on the same wall: the server's own flag decides, as
     *  [MobileFailure.retryable] carries it. */
    fun retry() {
        val failure = _state.value.failure ?: return
        if (!failure.retryable) return
        startLoad()
    }

    /** Record the writer's edits to the kept draft. A verdict on a post that
     *  did not land belongs to the text it was about, so an edit drops it. */
    fun draftChanged(text: String) {
        publish { it.copy(draft = text, sendFailure = null) }
    }

    /** Post [text] as the caller's comment, keeping it as the draft from the
     *  first moment: every failure — the missing-terms refusal included —
     *  leaves it on screen, and the writer never retypes what the server
     *  refused. Sending requires a loaded page to display the new comment.
     *  While a post is in flight a second press sends nothing. */
    fun send(text: String) {
        val current = _state.value
        if (current.thread == null || current.sending) return
        publish { it.copy(draft = text, sendFailure = null, sending = true) }
        workScope.launch { runSend(text) }
    }

    /** Carry out the writer's acceptance of the terms (the dialog's answer to
     *  a missing-terms refusal): `client.acceptTerms()` first, and — only when
     *  the acceptance landed — the kept draft posted exactly once.
     *
     *  A refused acceptance keeps the dialog up and the draft on screen with
     *  the failure beside them; the writer decides again. While a post or an
     *  acceptance is in flight this sends nothing, so a double press cannot
     *  file the draft twice. */
    fun acceptTerms() {
        val current = _state.value
        if (!current.termsDialog || current.sending) return
        val draft = current.draft
        publish { it.copy(sending = true, sendFailure = null) }
        workScope.launch {
            try {
                client.acceptTerms()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: ClientFailure) {
                val mapped = FailureMapper.from(failure)
                publish { it.copy(sending = false, sendFailure = mapped) }
                emitLog("terms accept -> failed${mapped.logTokenSuffix()}")
                return@launch
            }
            publish { it.copy(termsDialog = false) }
            emitLog("terms accept -> ok")
            runSend(draft)
        }
    }

    /** Close the terms dialog without answering it: the draft stays, and so
     *  does the fact that the terms are still unaccepted — the next post meets
     *  the same refusal and the same dialog. */
    fun dismissTerms() {
        publish { it.copy(termsDialog = false) }
    }

    /** File [reason] against the comment with id [commentId] (#265, the #162
     *  report route).
     *
     *  An anonymous tap sends nothing at all: the account-required prompt the
     *  section's dialog shows is the ask, and no client call leaves. While a
     *  report is in flight a second tap sends nothing. Every attempt starts
     *  clean — the previous verdict, sent or failed, is cleared before the
     *  request leaves — and a failure lands as [reportFailure]: choosing a
     *  reason again is the retry, and it sends again. The attempt carries the
     *  report dialog's generation: a response that lands after the dialog was
     *  dismissed is dropped, and the next dialog opens clean. */
    fun report(commentId: Long, reason: ReportReason) {
        val current = _state.value
        if (!current.signedIn) {
            // The account-required prompt is the ask; nothing is sent to the
            // backend, which would only answer 401 for an anonymous session.
            emitLog("report -> account required")
            return
        }
        if (current.reporting) return
        val generation = reportGeneration
        publish { it.copy(reporting = true, reportSent = false, reportFailure = null) }
        workScope.launch { runReport(commentId, reason, generation) }
    }

    /** Close the report dialog: the verdict it showed — a landed report or a
     *  failure — is spent, the next dialog opens clean, and a report still in
     *  flight for this dialog can no longer publish its verdict here. */
    fun dismissReport() {
        reportGeneration += 1
        publish { it.copy(reportSent = false, reportFailure = null) }
    }

    /** Cancel the read in flight and stop this type starting another. This is
     *  the teardown [onCleared] runs, exposed so a caller that owns the
     *  lifetime by hand — a JVM test — can end the work it started. */
    override fun close() {
        loadJob = null
        workScope.cancel()
    }

    override fun onCleared() {
        close()
    }

    // ---- the shared paths ----------------------------------------------------

    /** Retire any read still running, say that a thread is on its way, and
     *  start the one request this opening earns. The previous answer goes with
     *  the retirement: a screen under Retry is a screen with no thread, and a
     *  retry's fresh read replaces whatever a first read left. */
    private fun startLoad() {
        loadJob?.cancel()
        publish { it.copy(loading = true, thread = null, failure = null) }
        loadJob = workScope.launch {
            // The opening also republishes who the session owner sees: a
            // stored account session makes the input appear without a detour
            // through Settings. It makes no request of its own.
            account.refresh()
            runLoad()
        }
    }

    /** Read this sense's thread and report what came back.
     *
     *  Cancellation is rethrown, never typed: a writer who left is not a
     *  failure the writer still on screen should be told about. Everything
     *  else the client can end with is [FailureMapper]'s to categorise, which
     *  keeps this section's verdicts — and whether Retry appears — the same
     *  ones the rest of the app gives for the same way an exchange ended. */
    private suspend fun runLoad() {
        val thread = try {
            client.thread(senseId)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            val mapped = FailureMapper.from(failure)
            publish { it.copy(loading = false, failure = mapped) }
            emitLog("thread read -> failed${mapped.logTokenSuffix()}")
            return
        }
        publish { it.copy(loading = false, thread = thread, failure = null) }
        emitLog("thread read -> ok comments=${thread.items.size}")
    }

    /** Post [text] and report what came back. The draft is already on the
     *  state — [send] kept it before this ran — and every outcome here leaves
     *  it: a success clears it once the comment is on the thread, a refusal
     *  raises the terms dialog, and any other failure lands beside it.
     *
     *  The terms refusal is the HTTP 403 whose decoded envelope says
     *  `terms_required` — or the 403 that carried no decoded envelope at all,
     *  which stays the missing-terms fallback: an unreadable refusal body
     *  leaves the status as the only verdict. Any other decoded code
     *  (`forbidden_origin`, …) is an ordinary failure beside the kept draft. */
    private suspend fun runSend(text: String) {
        val comment = try {
            client.addComment(senseId, text)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            if (isTermsRefusal(failure)) {
                publish { it.copy(sending = false, termsDialog = true) }
                emitLog("comment send -> refused terms required")
                return
            }
            val mapped = FailureMapper.from(failure)
            publish { it.copy(sending = false, sendFailure = mapped) }
            emitLog("comment send -> failed${mapped.logTokenSuffix()}")
            return
        }
        // The stored comment goes to the head of the page: the thread is
        // newest-first and this comment carries the thread's largest id.
        publish { current ->
            current.copy(
                sending = false,
                termsDialog = false,
                draft = "",
                sendFailure = null,
                thread = current.thread?.let { it.copy(items = listOf(comment) + it.items) },
            )
        }
        emitLog("comment send -> ok")
    }

    /** File the report and report what came back. A success is [reportSent] —
     *  a 200 repeat is the same success as a 201 new report, because the
     *  client already treats both as success — and any failure lands beside
     *  the dialog as [reportFailure], where choosing a reason again retries.
     *
     *  The verdict belongs to the dialog the attempt started from: when
     *  [dismissReport] spent its generation while the request was in flight,
     *  the response is dropped — only the in-flight flag is released, so no
     *  later dialog can say "report sent" for an attempt it did not make. */
    private suspend fun runReport(commentId: Long, reason: ReportReason, generation: Long) {
        try {
            client.report(ReportTarget(ReportTargetType.COMMENT, commentId.toString()), reason)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            val mapped = FailureMapper.from(failure)
            publish { current ->
                current.copy(
                    reporting = false,
                    reportSent = false,
                    reportFailure = if (generation == reportGeneration) mapped else null,
                )
            }
            emitLog("report -> failed${mapped.logTokenSuffix()}")
            return
        }
        publish { current ->
            current.copy(
                reporting = false,
                reportSent = generation == reportGeneration,
                reportFailure = null,
            )
        }
        emitLog("report -> ok comment=$commentId")
    }

    /** Publish one whole section state. Every mutation of [_state] runs here,
     *  on the main dispatcher, which is what makes the open and send guards
     *  single-writer checks rather than races. */
    private inline fun publish(transform: (CommentThreadState) -> CommentThreadState) {
        _state.update(transform)
    }

    /** The merged route's missing-terms refusal: HTTP 403 whose decoded
     *  envelope says `terms_required` (GH-381), or the 403 that carried no
     *  decoded envelope — the status alone as the fallback verdict. Every
     *  other decoded code on a 403 is an ordinary failure. */
    private fun isTermsRefusal(failure: ClientFailure): Boolean =
        failure is ClientFailure.Http &&
            failure.status == HTTP_FORBIDDEN &&
            (failure.error == null || failure.error.code == TERMS_REQUIRED_CODE)

    private companion object {
        /** The status of the merged route's missing-terms refusal. */
        const val HTTP_FORBIDDEN = 403

        /** The envelope code the backend files the missing-terms refusal
         *  under; in the Android envelopeError set since GH-381. */
        const val TERMS_REQUIRED_CODE = "terms_required"
    }
}

/** The failure part of a transition log line: the same situation token the
 *  rest of the app logs, never the server's code string. */
private fun MobileFailure.logTokenSuffix(): String = " retryable=$retryable"
