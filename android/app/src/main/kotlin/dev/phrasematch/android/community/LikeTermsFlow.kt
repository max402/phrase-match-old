package dev.phrasematch.android.community

import dev.phrasematch.android.lookup.FailureMapper
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

// The like's terms flow (#381, part of #4 and #58): one like PUT, the shared
// development-terms dialog when the backend refuses it for missing terms,
// and — only when the writer accepts — the terms acceptance and the same PUT
// replayed once, delivering the server's returned like state.
//
// The flow runs in the host view model's scope and holds one pending
// operation at a time. The directed variant id and the credential that
// started the operation are private to it: they never appear in the emitted
// [LikeTermsState], and every request — the first PUT, the acceptance, and
// the replay — travels on the credential that started the operation, checked
// against the live account with [isCurrentCredential] before each request
// and after every suspended call. A like whose account changed underneath is
// dropped, never replayed as someone else's.
//
// The state machine:
//
//  - **Idle** — no operation; a new [start] is earned.
//  - **Submitting** — the initial like PUT is in flight.
//  - **AwaitingTerms(variantId, failure)** — the backend answered HTTP 403
//    with the decoded `terms_required` envelope: the shared dialog is up.
//    [acceptTerms] accepts and replays; [dismissTerms] discards the
//    operation. A failed acceptance returns here with its mapped failure,
//    and confirming again is the retry.
//  - **Accepting** — the acceptance (and, on success, the replay) is in
//    flight; repeated confirms send nothing.
//  - **Failed(failure)** — an ordinary failure: a 403 for another decoded
//    code or with no decodable envelope, a non-terms failure of the PUT, or
//    a failed replay — including a second `terms_required`, which never
//    prompts twice.
//
// [clear] is the host's teardown for a sense or session replacement: it
// invalidates the pending operation before cancelling its job, so a late
// result or error from the retired operation is ignored. Coroutine
// cancellation is rethrown, never typed: a cancelled host is not a failure.

/** What one like's terms flow shows the UI. The credential and the operation
 *  identity stay private to [LikeTermsState]'s owner; only the refused
 *  variant's id and the mapped failures reach the screen. */
sealed interface LikeTermsState {

    /** No like operation is pending or in flight. */
    data object Idle : LikeTermsState

    /** The initial like PUT is in flight. */
    data object Submitting : LikeTermsState

    /** The backend refused the like for missing terms: the shared terms
     *  dialog is up for [variantId]. [failure] is a failed acceptance from
     *  an earlier confirmation, shown beside the terms; it is null while
     *  the dialog waits for its first answer. */
    data class AwaitingTerms(val variantId: String, val failure: MobileFailure?) : LikeTermsState

    /** The terms acceptance — and the replay it earns — are in flight. */
    data object Accepting : LikeTermsState

    /** The operation ended as an ordinary failure; the next [start] earns
     *  a new operation. */
    data class Failed(val failure: MobileFailure) : LikeTermsState
}

/**
 * Drives one like through the development-terms refusal (#381) over the
 * credential-bound [OkHttpCommunityClient] calls.
 *
 * All four methods are the host's UI-dispatcher actions, like every other
 * flow method in the app: [start] reserves its operation synchronously —
 * the state moves to [LikeTermsState.Submitting] and the pending operation
 * is held before the coroutine is launched in [scope] — so a repeated tap
 * cannot file the same like twice. While an operation is pending or in
 * flight, repeated [start] and [acceptTerms] calls are ignored.
 *
 * @param scope the host view model's scope every request runs in.
 * @param client the community client every call goes to, bound to the
 *  operation's own credential — never to the session as it stands at call
 *  time.
 * @param isCurrentCredential answers whether a credential is still the
 *  live account's; checked before every request and after every suspended
 *  call, so an account change drops the retired operation's results.
 * @param onResult receives the delivered like: the directed variant's id
 *  and the server's returned state, once the like has landed.
 */
internal class LikeTermsFlow(
    private val scope: CoroutineScope,
    private val client: OkHttpCommunityClient,
    private val isCurrentCredential: suspend (String) -> Boolean,
    private val onResult: (variantId: String, state: LikeState) -> Unit,
) {

    private val _state = MutableStateFlow<LikeTermsState>(LikeTermsState.Idle)

    /** Everything the like UI shows about this flow, current and every later
     *  change. Read-only: the only way into it is a user action on this type. */
    val state: StateFlow<LikeTermsState> = _state.asStateFlow()

    /** The one pending operation, held by identity: every continuation
     *  carries its operation and publishes only while it is still the
     *  pending one. Null once the operation is answered, failed, dismissed
     *  or cleared. */
    private var pending: PendingLike? = null

    /** The job of the request sequence in flight, if any. */
    private var job: Job? = null

    /** Start the like for [variantId] as [credential]: the operation is
     *  reserved synchronously and the PUT launches in [scope]. A start
     *  while an operation is pending or in flight sends nothing. */
    fun start(variantId: String, credential: String) {
        if (pending != null) return
        val operation = PendingLike(variantId, credential)
        pending = operation
        _state.value = LikeTermsState.Submitting
        job = scope.launch { runLike(operation) }
    }

    /** Answer the terms dialog with an acceptance: the acceptance over the
     *  pending operation's credential, and — only when it lands and the
     *  operation and account are still the caller's — the same like PUT
     *  replayed once. Ignored unless the dialog is waiting, so a repeated
     *  confirm during [LikeTermsState.Accepting] sends nothing. */
    fun acceptTerms() {
        val operation = pending ?: return
        if (_state.value !is LikeTermsState.AwaitingTerms) return
        _state.value = LikeTermsState.Accepting
        job = scope.launch { runAcceptance(operation) }
    }

    /** Dismiss the terms dialog without answering it: the pending operation
     *  is discarded, so neither an acceptance nor a replay can follow, and
     *  the flow is [LikeTermsState.Idle] for the next like. */
    fun dismissTerms() {
        if (pending == null) return
        pending = null
        _state.value = LikeTermsState.Idle
    }

    /** The host's teardown for a sense or session replacement: the pending
     *  operation is invalidated *before* its job is cancelled, so a result
     *  or an error that lands late for the retired operation finds no
     *  pending operation to publish into and is ignored. */
    fun clear() {
        pending = null
        job?.cancel()
        job = null
        _state.value = LikeTermsState.Idle
    }

    // ---- the request sequences ------------------------------------------------

    /** The initial like PUT. A terms refusal holds the operation for the
     *  dialog; every other verdict ends it. */
    private suspend fun runLike(operation: PendingLike) {
        val like = try {
            if (!isCurrentCredential(operation.credential)) {
                retire(operation)
                return
            }
            client.setLike(operation.credential, operation.variantId, liked = true)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            refusalFailed(operation, failure)
            return
        }
        // The account may have changed while the request was in flight: the
        // result belongs to the retired operation's credential and is
        // dropped, never delivered for a like nobody holds any more.
        if (pending !== operation) return
        if (!isCurrentCredential(operation.credential)) {
            retire(operation)
            return
        }
        pending = null
        _state.value = LikeTermsState.Idle
        onResult(operation.variantId, like)
    }

    /** The accepted operation's request sequence: the acceptance over the
     *  operation's credential, then — only when the operation and the
     *  account are still the caller's — the same like PUT replayed once.
     *
     *  A failed acceptance is not the operation's end: unless the credential
     *  was invalidated, the flow returns to [LikeTermsState.AwaitingTerms]
     *  with the mapped failure and an explicit new confirmation is the
     *  retry. A failed replay is an ordinary failure, including a second
     *  `terms_required` — the dialog never prompts twice. */
    private suspend fun runAcceptance(operation: PendingLike) {
        val like = try {
            if (!isCurrentCredential(operation.credential)) {
                retire(operation)
                return
            }
            try {
                client.acceptTerms(operation.credential)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: ClientFailure) {
                acceptanceFailed(operation, failure)
                return
            }
            // Recheck operation and account ownership before the replay: a
            // dismissal or an account change during the acceptance retires
            // the operation, and the replay is not owed.
            if (pending !== operation) return
            if (!isCurrentCredential(operation.credential)) {
                retire(operation)
                return
            }
            client.setLike(operation.credential, operation.variantId, liked = true)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            replayFailed(operation, failure)
            return
        }
        if (pending !== operation) return
        if (!isCurrentCredential(operation.credential)) {
            retire(operation)
            return
        }
        pending = null
        _state.value = LikeTermsState.Idle
        onResult(operation.variantId, like)
    }

    // ---- the verdict handlers --------------------------------------------------

    /** The initial PUT's refusal. Only the HTTP 403 whose decoded envelope
     *  says `terms_required` holds the operation for the dialog; a 403 for
     *  another decoded code, a 403 with no decodable envelope, and every
     *  other failure are ordinary ones that end the operation. */
    private suspend fun refusalFailed(operation: PendingLike, failure: ClientFailure) {
        if (pending !== operation) return
        if (!isCurrentCredential(operation.credential)) {
            retire(operation)
            return
        }
        if (isTermsRefusal(failure)) {
            _state.value = LikeTermsState.AwaitingTerms(operation.variantId, failure = null)
            return
        }
        pending = null
        _state.value = LikeTermsState.Failed(FailureMapper.from(failure))
    }

    /** The acceptance's failure. A failure that invalidated the credential
     *  (the client's 401 rule) ends the operation — there is no credential
     *  left to accept with — while every other failure returns the flow to
     *  the dialog with its mapped failure, where an explicit new
     *  confirmation is the retry. */
    private suspend fun acceptanceFailed(operation: PendingLike, failure: ClientFailure) {
        if (pending !== operation) return
        if (!isCurrentCredential(operation.credential)) {
            retire(operation)
            return
        }
        val mapped = FailureMapper.from(failure)
        if (failure is ClientFailure.Http && failure.status == HTTP_UNAUTHORIZED) {
            pending = null
            _state.value = LikeTermsState.Failed(mapped)
            return
        }
        _state.value = LikeTermsState.AwaitingTerms(operation.variantId, mapped)
    }

    /** The replay's failure: always an ordinary one. A second
     *  `terms_required` on the replay does not prompt again — the writer
     *  has already accepted once and the server still refuses, which is a
     *  failure to show, not a dialog to raise. */
    private suspend fun replayFailed(operation: PendingLike, failure: ClientFailure) {
        if (pending !== operation) return
        if (!isCurrentCredential(operation.credential)) {
            retire(operation)
            return
        }
        pending = null
        _state.value = LikeTermsState.Failed(FailureMapper.from(failure))
    }

    /** Retire the operation without a verdict: its credential is no longer
     *  the live account's, so nothing about it reaches the screen. */
    private fun retire(operation: PendingLike) {
        if (pending !== operation) return
        pending = null
        _state.value = LikeTermsState.Idle
    }

    /** The missing-terms refusal: the HTTP 403 whose decoded envelope says
     *  `terms_required` (GH-381). Unlike the comment thread's fallback, an
     *  undecodable 403 does not prompt — an unreadable refusal body leaves
     *  the status as the only verdict, which is an ordinary failure. */
    private fun isTermsRefusal(failure: ClientFailure): Boolean =
        failure is ClientFailure.Http &&
            failure.status == HTTP_FORBIDDEN &&
            failure.error?.code == TERMS_REQUIRED_CODE

    /** One reserved like: the directed variant and the credential that
     *  started it. Private to the flow — held by identity, never published. */
    private class PendingLike(val variantId: String, val credential: String)

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val HTTP_UNAUTHORIZED = 401
        const val TERMS_REQUIRED_CODE = "terms_required"
    }
}