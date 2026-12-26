package dev.phrasematch.android.knowledge

import android.util.Log
import androidx.lifecycle.ViewModel
import dev.phrasematch.android.community.CommunityClient
import dev.phrasematch.android.community.LikeState
import dev.phrasematch.android.lookup.FailureMapper
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Everything one opened sense shows at one moment, in one immutable value
// (#260, part of #4).
//
// A sense screen has one source: the stored projection the #151 route answered
// for the sense the route named. [targetLanguage] is the language of the input
// the writer came from — the argument the route carried, which is both what was
// asked for and what tapping a counterpart asks for next, because following a
// counterpart means exploring that counterpart's sense *back towards* the
// language that produced it. It is stated here rather than read back out of
// [projection] because the screen owes its next navigation to the value the
// writer navigated with, not to whatever a response happened to echo.
//
// - [loading] is the read's own in-progress fact: it says a projection is on
//   its way, and it is the only reason the screen shows no counterparts yet.
// - [projection] is the answer, in its served rank order — array position *is*
//   rank, and nothing here reorders it. An empty counterpart array is an
//   answer, not a failure: the stored walk ran and found nothing approved in
//   the requested language, which the screen says with `sense.empty`.
// - [failure] is what to tell the writer about a read that brought no
//   projection, in the form [MobileFailure] gives it. It appears only where
//   there is no projection to show, and only a *retryable* one comes with a
//   Retry.

/** The whole state of one opened sense screen. */
data class SenseScreenState(
    /** The language of the input that led here: what was requested, and what a
     *  further tap on a counterpart asks for. */
    val targetLanguage: String,

    /** Whether the projection for the opened sense is still on its way. */
    val loading: Boolean = false,

    /** The projection the route's sense answered with, once it has arrived. */
    val projection: SenseProjection? = null,

    /** What to tell the writer about a read that brought no projection. */
    val failure: MobileFailure? = null,

    /** The server-confirmed like state of each counterpart's directed
     *  variant (#262), keyed by the counterpart's `assertionId` — the like's
     *  subject, the #151 directed edge. A counterpart with no entry here is
     *  shown unliked: the projection itself carries no like state, and the
     *  only answer a like read gives is the one [SenseViewModel.toggleLike]
     *  just made. */
    val likeStates: Map<String, LikeState> = emptyMap(),

    /** The variant id whose like request is in flight, or null when no like
     *  request runs. The screen disables the toggle whose id this is, and
     *  [SenseViewModel.toggleLike] sends nothing while any request runs. */
    val likePendingId: String? = null,

    /** What to tell the writer about a like toggle whose request failed. The
     *  like state itself is never changed by a failure: the toggle keeps
     *  showing the state the last successful answer gave it. */
    val likeFailure: MobileFailure? = null,

    /** Set when an anonymous writer taps a like toggle: the screen says the
     *  account is required and offers the way to Settings. No client call is
     *  ever made for such a tap. */
    val accountRequired: Boolean = false,
)

/** The log tag every sense transition is reported under. */
private const val SENSE_LOG_TAG = "PhraseMatchSense"

/**
 * Reads one stored sense and drives the screen that shows it (#260, part of #4).
 *
 * Opening a sense is one read of [SenseClient.sense] for the exact sense id and
 * target language the route carried, and it is the only thing that can start
 * one: nothing here retries by itself, and nothing here asks for another sense.
 * The read belongs to the sense the route named, so its outcome — a projection
 * or [FailureMapper]'s verdict on a failure — lands on this screen alone, and a
 * read retired by [close] never lands at all.
 *
 * # One request per opening
 *
 * [open] is the host's action for the destination and it is deliberately
 * re-runnable: while a read is in flight, and once an answer — a projection or
 * a verdict — has landed, it sends nothing. That is what keeps the effect an
 * activity recreation re-runs from turning into a second request for a sense
 * this screen already has an answer for; a re-created destination finds the
 * retained ViewModel answering and stays answered. [retry] is the only other
 * way into the client, and it acts on an explicit press over a failure that
 * said a retry is a real option.
 *
 * # Likes
 *
 * A like is one write on the #160 community route over the same backend, and
 * [toggleLike] is its only sender: an anonymous tap is refused here, before
 * any client call, and a signed-in tap sends exactly one [CommunityClient.setLike]
 * whose answer — the server's own [LikeState] — is what the toggle then shows.
 * A failed request changes no like state: the toggle keeps the state the last
 * successful answer gave it, and the failure is reported beside it.
 *
 * # Logging
 *
 * Transitions are reported by situation and failure token only — never a
 * counterpart's text, a gloss, a sense id or a response body. A count is a
 * count, not content, so the arrival line may name how many counterparts came.
 *
 * @param senseClient the projection read to run: the #151 route over the
 *  session's backend in the app, a recorded fake in a test. Every call this type
 *  makes goes to it, and a failure it reports is the failure the screen says.
 * @param senseId the sense the opened route named, verbatim: the id the read
 *  asks for and the id whose counterparts are shown.
 * @param targetLanguage the language of the input that led here, verbatim: both
 *  the language the read filters to and the language [retry] keeps asking for.
 * @param communityClient the #160 community route the like write runs on, or
 *  null when this session has no account owner at all — which is anonymous for
 *  every like: no tap ever reaches the client without one.
 * @param isSignedIn whether the writer holds an account session on this
 *  backend right now. Read on every like tap; false sends nothing and puts the
 *  screen's account-required state up instead.
 * @param emitLog receives every line this type logs: progress only — situations,
 *  failure tokens and counts — never private writing.
 */
class SenseViewModel(
    private val senseClient: SenseClient,
    private val senseId: String,
    private val targetLanguage: String,
    private val communityClient: CommunityClient?,
    private val isSignedIn: () -> Boolean,
    private val emitLog: (String) -> Unit = { line -> Log.d(SENSE_LOG_TAG, line) },
) : ViewModel(), AutoCloseable {

    private val _state = MutableStateFlow(SenseScreenState(targetLanguage = targetLanguage))

    /** Everything the sense screen shows, current and every later change.
     *  Read-only: the only way into it is a user action on this type. */
    val state: StateFlow<SenseScreenState> = _state.asStateFlow()

    /** Everything asynchronous this type starts. [close] cancels it, so no read
     *  outlives the view model it was started for.
     *
     *  It dispatches on [Dispatchers.Main], which is what makes the in-flight
     *  flags below single-writer state: the public methods run on the UI thread
     *  and every continuation that could touch them is posted back to it. */
    private val workScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** The job of the read in flight, if any. */
    private var loadJob: Job? = null

    /** The job of the like request in flight, if any. */
    private var likeJob: Job? = null

    /** Ask for this sense's projection: the one read opening a sense earns.
     *
     *  Idempotent on purpose, because a destination's open effect runs again on
     *  every re-creation of the destination and the view model survives that:
     *  while a read is in flight nothing is added, and once this sense has an
     *  answer — a projection, or a verdict beside which the writer can press
     *  Retry — nothing is re-sent. A failed read is retried by [retry] alone. */
    fun open() {
        val current = _state.value
        if (current.loading) return
        if (current.projection != null || current.failure != null) return
        startLoad()
    }

    /** Ask for this same sense again, on explicit action only.
     *
     *  The retry carries exactly what the opening carried — this sense id and
     *  this target language — because the only thing that changed is that the
     *  writer asked. A screen with no failure sends nothing, and so does a
     *  failure that said a retry would land on the same wall: the server's own
     *  flag decides, as [MobileFailure.retryable] carries it. */
    fun retry() {
        val failure = _state.value.failure ?: return
        if (!failure.retryable) return
        startLoad()
    }

    /** Toggle the writer's like on the directed variant [variantId] (#262).
     *
     *  [variantId] is the counterpart's `assertionId` — the #151 directed
     *  edge, the like's subject on the #160 route. An anonymous tap, or a tap
     *  on a session with no community route at all, sends nothing: the state
     *  says the account is required and the screen offers Settings. A tap
     *  while another like request is still in flight sends nothing either —
     *  one like is one request.
     *
     *  A signed-in tap sends exactly one [CommunityClient.setLike] for the
     *  opposite of the state the toggle shows now, and the server's own
     *  [LikeState] answer is the only thing that changes what the toggle
     *  shows. A failure changes no like state — the toggle keeps the state
     *  the last successful answer gave it — and is reported as [FailureMapper]
     *  categorises it, the same verdicts the read path gives. */
    fun toggleLike(variantId: String) {
        val current = _state.value
        if (current.likePendingId != null) return
        val client = communityClient
        if (client == null || !isSignedIn()) {
            publish { it.copy(accountRequired = true) }
            emitLog("like -> account required")
            return
        }
        val liked = current.likeStates[variantId]?.liked == true
        publish {
            it.copy(
                likePendingId = variantId,
                accountRequired = false,
                likeFailure = null,
            )
        }
        likeJob = workScope.launch {
            val state = try {
                client.setLike(variantId, liked = !liked)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: ClientFailure) {
                val mapped = FailureMapper.from(failure)
                publish { it.copy(likePendingId = null, likeFailure = mapped) }
                emitLog("like -> failed retryable=${mapped.retryable}")
                return@launch
            }
            publish {
                it.copy(
                    likePendingId = null,
                    likeStates = it.likeStates + (variantId to state),
                )
            }
            emitLog("like -> ok liked=${state.liked}")
        }
    }

    /** Cancel the read and the like request in flight, and stop this type
     *  starting another. This is the teardown [onCleared] runs, exposed so a
     *  caller that owns the lifetime by hand — a JVM test — can end the work it
     *  started. */
    override fun close() {
        loadJob = null
        likeJob = null
        workScope.cancel()
    }

    override fun onCleared() {
        close()
    }

    /** Retire any read still running, say that a projection is on its way, and
     *  start the one request this opening earns.
     *
     *  The previous answer goes with the retirement: a screen under Retry is a
     *  screen with no projection, and a retry's fresh read replaces whatever a
     *  first read left, so the screen never shows the answer to a read this
     *  type has stopped caring about. */
    private fun startLoad() {
        loadJob?.cancel()
        publish { current -> current.copy(loading = true, projection = null, failure = null) }
        loadJob = workScope.launch { runLoad() }
    }

    /** Read this sense's projection and report what came back.
     *
     *  Cancellation is rethrown, never typed: a writer who left is not a failure
     *  the writer still on screen should be told about. Everything else the
     *  client can end with is [FailureMapper]'s to categorise, which keeps this
     *  screen's verdicts — and whether Retry appears — the same ones the lookup
     *  surface already gives for the same way an exchange ended. */
    private suspend fun runLoad() {
        val projection = try {
            senseClient.sense(senseId, targetLanguage)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            val mapped = FailureMapper.from(failure)
            publish { current -> current.copy(loading = false, failure = mapped) }
            emitLog("sense read -> failed retryable=${mapped.retryable}")
            return
        }
        publish { current ->
            current.copy(loading = false, projection = projection, failure = null)
        }
        emitLog("sense read -> ok counterparts=${projection.counterparts.size}")
    }

    /** Publish one whole screen state. Every mutation of [_state] runs here, on
     *  the main dispatcher, which is what makes the open guard above a
     *  single-writer check rather than a race. */
    private inline fun publish(transform: (SenseScreenState) -> SenseScreenState) {
        _state.update(transform)
    }
}
