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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Everything one opened sense's proposal form shows at one moment, in one
// immutable value (#264, part of #4).
//
// The form proposes a correction to the shown sense for moderator review: it
// holds one input per editable field of the merged #161 request — the label
// and the optional note — prefilled from the shown sense. The sense id and
// the base revision are facts about the shown sense, not things the writer
// edits: the sense id belongs to the view model, and the base revision
// rides the form's state as a fact its opening set.
//
// - [signedIn] mirrors the session owner's own state, so the form belongs to
//   signed-in writers and the account-required note stands in for an
//   anonymous one.
// - [formOpen] is whether the writer opened the form with `proposal.open`.
// - [label] and [note] are the writer's kept drafts. They survive every
//   failure — the writer never retypes what the server refused.
// - [submitting] is a submit in flight.
// - [pending] is `proposal.pending`: a landed submit — 201, or the 200 a
//   repeat answers with the stored pending row — and nothing more. The
//   proposal never changes the shown content; it awaits a moderator.
// - [failure] is what to tell the writer about a submit that brought no
//   verdict, in the form [MobileFailure] gives it. The drafts stay beside it.
// - [termsDialog] is the backend's missing-terms refusal (HTTP 403): the
//   dialog is up, and accepting it accepts the terms and then sends the kept
//   drafts exactly once.
// - [accountRequired] is the account-required state an anonymous submit
//   lands in without any client call; a sign-in retires it.

/** The whole state of one sense's proposal form. */
data class ProposalState(
    /** Whether the backend sees the caller's account session: the form and
     *  its submit belong to signed-in writers, the account-required state to
     *  everyone else. */
    val signedIn: Boolean = false,

    /** Whether the writer opened the form with `proposal.open`. */
    val formOpen: Boolean = false,

    /** The sense's current revision the next submit is filed against — a
     *  fact of the shown sense the form's opening set, not an input the
     *  writer edits. */
    val baseRevision: Long = 0L,

    /** The writer's kept proposed-label draft. */
    val label: String = "",

    /** The writer's kept note draft. */
    val note: String = "",

    /** Whether a submit is in flight. */
    val submitting: Boolean = false,

    /** Whether a landed submit left the proposal pending a moderator's
     *  review (`proposal.pending`). */
    val pending: Boolean = false,

    /** What to tell the writer about a submit that brought no verdict, or
     *  about a terms acceptance that was refused. The drafts stay on screen
     *  beside it. */
    val failure: MobileFailure? = null,

    /** Whether the terms dialog is up after a missing-terms refusal (HTTP
     *  403): accepting it runs the terms acceptance and then sends the kept
     *  drafts exactly once. */
    val termsDialog: Boolean = false,

    /** Whether an anonymous submit met the account wall: the account-required
     *  note is the ask, and no request was sent. A sign-in retires it. */
    val accountRequired: Boolean = false,
)

/** The log tag every proposal transition is reported under. */
private const val PROPOSAL_LOG_TAG = "PhraseMatchProposals"

/**
 * Drives one sense's proposal form (#264, part of #4): the `proposal.open`
 * action that opens it prefilled from the shown sense, the kept drafts, and
 * the one submit that files the correction for moderator review — behind the
 * missing-terms refusal and the accept-terms-then-submit-once flow the
 * comment thread's write path already runs.
 *
 * # The account wall
 *
 * [submit] is only a request for a signed-in writer: an anonymous submit
 * makes no client call at all and lands in the account-required state,
 * because the account-only route would answer 401 for an anonymous session.
 * [signedIn] is derived from the session owner's own
 * [AccountSessionManager.state], collected from construction, so a sign-in
 * that lands while the screen is up turns the account-required note into a
 * working submit — and retires the note — without this type deciding
 * anything itself.
 *
 * # The write path
 *
 * The drafts survive every failure — the writer never retypes what the
 * server refused — and a failure lands beside them. A success is
 * [ProposalState.pending]: the proposal is filed and awaits a moderator;
 * the shown content does not change. An HTTP 403 without a decoded envelope
 * raises [ProposalState.termsDialog] with the drafts kept because the
 * Android envelopeError set omits `terms_required`. [acceptTerms] then runs
 * `client.acceptTerms()` and posts the kept drafts exactly once.
 *
 * @param senseId the sense the proposal is filed against, verbatim: the id
 *  the request names.
 * @param client the proposal client every call goes to: the #161 routes in
 *  the app, a recorded fake in a test.
 * @param community the community client the terms flow walks: its
 *  `acceptTerms` is the #161 route's own precondition, the same client the
 *  comment thread accepts the terms through.
 * @param account the session owner whose state decides who may submit, and
 *  whose [AccountSessionManager.refresh] the form's opening runs so a stored
 *  account session is reflected without a detour through Settings.
 * @param emitLog receives every line this type logs: progress only —
 *  situations and failure tokens — never the draft text.
 */
class ProposalViewModel(
    private val senseId: String,
    private val client: ProposalClient,
    private val community: CommunityClient,
    private val account: AccountSessionManager,
    private val emitLog: (String) -> Unit = { line -> Log.d(PROPOSAL_LOG_TAG, line) },
) : ViewModel(), AutoCloseable {

    private val _state = MutableStateFlow(ProposalState())

    /** Everything the proposal form shows, current and every later change.
     *  Read-only: the only way into it is a user action on this type. */
    val state: StateFlow<ProposalState> = _state.asStateFlow()

    /** Everything asynchronous this type starts. [close] cancels it, so no
     *  submit outlives the view model it was started for.
     *
     *  It dispatches on [Dispatchers.Main], which is what makes the in-flight
     *  flag single-writer state: the public methods run on the UI thread and
     *  every continuation that could touch it is posted back to it. */
    private val workScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    init {
        // The signed-in fact mirrors the session owner, collected from
        // construction: a sign-in that lands while the screen is up is
        // reflected here without this type deciding anything itself.
        workScope.launch {
            account.state.collect { accountState ->
                val signedIn = accountState == AccountState.SignedIn
                publish {
                    it.copy(
                        signedIn = signedIn,
                        // The account-required note is an anonymous
                        // writer's ask: a sign-in that lands while the
                        // screen is up retires the note along with the
                        // wall, so the working submit stands alone.
                        accountRequired = if (signedIn) false else it.accountRequired,
                    )
                }
            }
        }
    }

    /** Open the form, prefilled from the shown sense: [prefillLabel] fills
     *  the label draft when the writer has not typed one, and [baseRevision]
     *  is the sense's current revision the proposal is filed against.
     *
     *  Idempotent: an already-open form keeps what the writer typed — a
     *  reopened form after a failed submit shows the drafts, not a fresh
     *  prefill — and the opening also republishes who the session owner
     *  sees, the way the comment thread's opening does. */
    fun openForm(prefillLabel: String, baseRevision: Long) {
        val current = _state.value
        publish {
            it.copy(
                formOpen = true,
                label = if (it.label.isEmpty()) prefillLabel else it.label,
                baseRevision = baseRevision,
            )
        }
        emitLog("proposal form -> open")
        workScope.launch {
            account.refresh()
        }
    }

    /** Record the writer's edits to the proposed-label draft. A verdict on a
     *  submit that did not land belongs to the text it was about, so an edit
     *  drops it. */
    fun labelChanged(text: String) {
        publish { it.copy(label = text, failure = null) }
    }

    /** Record the writer's edits to the note draft. As [labelChanged]: an
     *  edit drops the previous verdict. */
    fun noteChanged(text: String) {
        publish { it.copy(note = text, failure = null) }
    }

    /** File the drafts as a correction proposal for moderator review.
     *
     *  An anonymous writer's submit makes no client call at all and lands in
     *  the account-required state — the account wall is this type's own, not
     *  a 401 the backend has to answer. While a submit is in flight a second
     *  press sends nothing. Every attempt starts clean: the previous verdict,
     *  pending or failed, is cleared before the request leaves. A success is
     *  the pending state; every failure keeps the drafts unchanged and lands
     *  beside them — and an HTTP 403 without a decoded envelope raises the
     *  terms dialog instead, because the Android envelopeError set omits
     *  `terms_required`. */
    fun submit() {
        val current = _state.value
        if (!current.formOpen || current.submitting) return
        if (!current.signedIn) {
            // The account-required state is the ask; nothing is sent to the
            // backend, which would only answer 401 for an anonymous session.
            publish { it.copy(accountRequired = true, pending = false) }
            emitLog("proposal submit -> account required")
            return
        }
        publish { it.copy(accountRequired = false, submitting = true, pending = false, failure = null) }
        workScope.launch { runSubmit(current.label, current.note, current.baseRevision) }
    }

    /** Carry out the writer's acceptance of the terms (the dialog's answer to
     *  a missing-terms refusal): `community.acceptTerms()` first, and — only
     *  when the acceptance landed — the kept drafts filed exactly once.
     *
     *  A refused acceptance keeps the dialog up and the drafts on screen with
     *  the failure beside them; the writer decides again. While a submit or
     *  an acceptance is in flight this sends nothing, so a double press
     *  cannot file the drafts twice. */
    fun acceptTerms() {
        val current = _state.value
        if (!current.termsDialog || current.submitting) return
        val label = current.label
        val note = current.note
        val baseRevision = current.baseRevision
        publish { it.copy(submitting = true, failure = null) }
        workScope.launch {
            try {
                community.acceptTerms()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: ClientFailure) {
                val mapped = FailureMapper.from(failure)
                publish { it.copy(submitting = false, failure = mapped) }
                emitLog("terms accept -> failed retryable=${mapped.retryable}")
                return@launch
            }
            publish { it.copy(termsDialog = false) }
            emitLog("terms accept -> ok")
            runSubmit(label, note, baseRevision)
        }
    }

    /** Close the terms dialog without answering it: the drafts stay, and so
     *  does the fact that the terms are still unaccepted — the next submit
     *  meets the same refusal and the same dialog. */
    fun dismissTerms() {
        publish { it.copy(termsDialog = false) }
    }

    /** Cancel any submit in flight and stop this type starting another. This
     *  is the teardown [onCleared] runs, exposed so a caller that owns the
     *  lifetime by hand — a JVM test — can end the work it started. */
    override fun close() {
        workScope.cancel()
    }

    override fun onCleared() {
        close()
    }

    // ---- the shared paths ----------------------------------------------------

    /** File [label] and [note] against [baseRevision] and report what came
     *  back. The drafts are already on the state — every outcome here leaves
     *  them: a success is the pending state, a refusal raises the terms
     *  dialog, and any other failure lands beside them for the writer to fix
     *  and resubmit.
     *
     *  A blank note is no note at all — the same reading the backend's own
     *  optional field takes, so the request omits it instead of carrying
     *  whitespace. */
    private suspend fun runSubmit(label: String, note: String, baseRevision: Long) {
        val proposal = try {
            client.submit(
                senseId,
                baseRevision,
                ProposalChange(label = label, note = note.trim().ifEmpty { null }),
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            if (failure is ClientFailure.Http && failure.status == HTTP_FORBIDDEN && failure.error == null) {
                publish { it.copy(submitting = false, termsDialog = true) }
                emitLog("proposal submit -> refused terms required")
                return
            }
            val mapped = FailureMapper.from(failure)
            publish { it.copy(submitting = false, failure = mapped) }
            emitLog("proposal submit -> failed retryable=${mapped.retryable}")
            return
        }
        // The proposal is filed and pending — 201 and the 200 a repeat
        // answers with the stored pending row are both the pending state,
        // because the client already treats both as success.
        publish { it.copy(submitting = false, pending = true, failure = null) }
        emitLog("proposal submit -> pending")
    }

    /** Publish one whole form state. Every mutation of [_state] runs here, on
     *  the main dispatcher, which is what makes the submit guards above
     *  single-writer checks rather than races. */
    private inline fun publish(transform: (ProposalState) -> ProposalState) {
        _state.update(transform)
    }

    private companion object {
        /** The status of the merged route's missing-terms refusal — the
         *  403 `terms_required` the ticket states, classified by status
         *  because the code is not in the Android envelopeError set. */
        const val HTTP_FORBIDDEN = 403
    }
}