package dev.phrasematch.android.lookup

import android.util.Log
import androidx.lifecycle.ViewModel
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CompleteEvent
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.PhraseKey
import dev.phrasematch.android.network.ClientFailure
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException

/** The log tag every lookup transition is reported under. */
private const val LOOKUP_LOG_TAG = "PhraseMatchLookup"

/** The `servedFrom` a card the device replaced with its own saved copy came from:
 *  the correction was PUT, so what is on screen is now what the backend stores. */
private const val SERVED_FROM_STORED = "stored"

/**
 * Drives the Android lookup surface: the phrase's cached snapshot, the one live
 * refresh a submission earns, and the one local transaction a completion earns.
 *
 * One explicit [submit] produces at most one request and at most one completion
 * write, and everything that could arrive late is checked against the request it
 * belongs to before it lands:
 *
 * - [activeRequestId] is the identity of the submission whose work may still
 *   reach the screen. It is bumped on every submission and cleared on every
 *   retirement, so a superseded or cancelled request — including its failure path
 *   and its storage warning — lands nowhere. A second identity is needed beside
 *   the client's own because the client's guard covers only its *stream*: it says
 *   nothing about a cache read that resumes after the user submitted something
 *   else, or about a save whose backend answer arrives after the screen moved on.
 * - [answeredRequestId] marks the request that already put an answer on screen —
 *   its `complete`, or an offline verdict. A snapshot that arrives after that is
 *   overtaken by an answer and is dropped, while a snapshot arriving beside a
 *   *failure* still lands, because a failed refresh produced no answer to overtake
 *   it and the snapshot is the content a failed refresh keeps (item 11).
 * - [claimedRequestId] makes the completion write a once-per-request act, claimed
 *   synchronously when the terminal event lands, so neither a duplicate callback
 *   nor a later correction can start a second one.
 * - the captured [BackendSession] must still be live: replacing a backend cancels
 *   that session's scope (issue #79), and this view model's work hangs off that
 *   same job, so a session swap cancels it and any callback that raced the cancel
 *   fails the liveness check on its way in.
 *
 * # What a submission does
 *
 * The order is part of the contract, not an implementation detail:
 *
 * 1. The previous request is retired *first*, before anything is validated, so a
 *    blank or over-long replacement silences the lookup it replaced — that
 *    lookup's late `complete` can neither repaint the validation error nor write
 *    history for it.
 * 2. Text the shared admission rule refuses, or a device with no configured
 *    backend, ends there: nothing is sent and nothing is read (there is no phrase
 *    to key a snapshot on, and no store to read it from).
 * 3. A submission that is valid and configured starts its cache read immediately,
 *    and a submission the connectivity monitor has not confirmed as disconnected
 *    then starts its one lookup without waiting for that read — the network is
 *    never behind the disk, and a stored card becomes readable before the
 *    response has anything to say.
 * 4. A submission the monitor *has* confirmed as disconnected never reaches a
 *    network at all: the lookup itself fails, retryably, with the scope's snapshot
 *    beside it if it has one (item 11).
 *
 * Nothing here replays anything. A failed, cancelled or retired lookup is resent
 * only by an explicit [retry], and connectivity coming back is not an event this
 * type acts on: it is read once per submission, and the user's next action is the
 * only thing that starts a request.
 *
 * # Write counts
 *
 * Nothing is written for a failed, cancelled, superseded or offline lookup, and
 * nothing is written for a lookup whose `complete` was never seen. What a request
 * did see it keeps: [recordCompletion] is the one transaction that writes the
 * snapshot and the device-history row, it is claimed only by a completion this
 * request actually saw, and a claimed write runs to the store even if a newer
 * submission retires the request before the save returns — that row belongs to the
 * lookup, not to whichever request is on screen. What retirement takes away is the
 * write's right to *report*: its outcome is checked against [activeRequestId]
 * again after the store call, so a retired request's save never speaks into a
 * screen that is no longer its own. If the save fails, the delivered card stays
 * readable and [MobileFailure.Storage] is reported beside it, because the lookup
 * succeeded even though the device could not keep its copy.
 *
 * # Logging
 *
 * Transitions are logged by state name and failure token — never the submitted
 * phrase, a card body, or a response body. A backend's own `code` string is
 * response content too, so it goes out as nothing but the token of the situation
 * it was reported in.
 *
 * @param session the backend session to look up against, or null when this
 *  installation has none: every submission then reports
 *  [MobileFailure.NotConfigured] without sending anything. The session's client,
 *  its card store and its scope are the ones this view model uses, and its scope
 *  is the parent of everything started here.
 * @param networkMonitor the device's connectivity, read once per submission. Once
 *  a request is in flight the transport's own failure is what decides, because a
 *  flag polled at submit time cannot know what the network did afterwards.
 * @param clock the time a completion is recorded at, so a test can pin the
 *  timestamp a device-history row carries.
 * @param emitLog receives every line this view model logs. Progress only — state
 *  names, failure tokens and outcomes — never private writing.
 */
class LookupViewModel(
    private val session: BackendSession?,
    private val networkMonitor: NetworkMonitor,
    private val clock: Clock,
    private val emitLog: (String) -> Unit = { line -> Log.d(LOOKUP_LOG_TAG, line) },
) : ViewModel(), AutoCloseable {

    private val _state = MutableStateFlow(LookupScreenState())

    /** Everything the lookup screen shows, current and every later change.
     *  Read-only: the only way into it is a user action on this type. */
    val state: StateFlow<LookupScreenState> = _state.asStateFlow()

    /** The job of the session this view model was built for, or null when there is
     *  no session. Cancelling it — which is what replacing a backend does — cancels
     *  every request, cache read and save started here. */
    private val sessionJob: Job? = session?.scope?.coroutineContext?.get(Job)

    /** Everything asynchronous this type starts. Its job is a child of
     *  [sessionJob], so session cancellation reaches it without a poll, and
     *  [close] cancels it, so nothing outlives the view model it belongs to.
     *
     *  It dispatches on [Dispatchers.Main], which is what makes the identity and
     *  terminal flags below single-writer state: the public methods run on the UI
     *  thread and every continuation that could touch them is posted back to it. */
    private val workScope: CoroutineScope = CoroutineScope(SupervisorJob(sessionJob) + Dispatchers.Main)

    /** The text of the submission the screen is showing, exactly as typed: what
     *  an explicit retry re-sends, and what a completion records. Kept apart from
     *  [LookupScreenState.phrase], which is the editable field and moves while the
     *  user types. */
    private var submittedPhrase: String? = null

    /** Bumped once per submission, so no two submissions ever share an identity. */
    private var nextRequestId = 0

    /** The identity of the submission whose work may still reach the screen, or
     *  null once it has been retired or cancelled. */
    private var activeRequestId: Int? = null

    /** The request that already put an answer on its own screen. */
    private var answeredRequestId: Int? = null

    /** The request whose completion write has been claimed. */
    private var claimedRequestId: Int? = null

    /** The request whose failure has already been recorded (feature 3), so a
     *  failure landing twice records one row. */
    private var failureRecordedRequestId: Int? = null

    private var cacheJob: Job? = null
    private var lookupJob: Job? = null

    /** The job watching the card currently on screen for a newer saved revision.
     *
     *  A correction saved from the editor or from history is written to the store
     *  while a lookup that resolves to the same card is still running, and a
     *  completion that beats this scope's own cache read is older than what the
     *  store already holds. Both cases are invisible to a screen that compares only
     *  against what it is showing, so the displayed card's id is observed for as long
     *  as it is displayed: a submission replaces the observation, and [close] ends
     *  it. Retirement and [cancel] deliberately leave it running, because the card
     *  stays on screen through both. */
    private var observeJob: Job? = null

    /** The in-flight completion write.
     *
     *  Deliberately not cancelled when the request is retired: the write was
     *  claimed by a completion this request actually saw, so the row it writes
     *  belongs to that lookup whether or not the user is still watching it, and
     *  cancelling here could drop a claimed write before the store was even
     *  reached. Dropping the reference is enough to stop caring about its outcome. */
    private var completionJob: Job? = null

    /** Put [phrase] in the input field. Nothing else changes: typing neither
     *  starts a lookup nor discards what the last one produced. */
    fun setPhrase(phrase: String) {
        publish { current -> current.copy(phrase = phrase) }
    }

    /** Submit [phrase]: retire any in-flight lookup, then refuse the text or start
     *  the one submission it earns.
     *
     *  The text travels verbatim from here to the end: the client posts it as
     *  typed, device history keeps it as typed, and the cache read keys on it with
     *  the shared normalization rule — normalizing what the user typed is the
     *  backend's business, not this type's.
     *
     *  The previous request is retired before validation, so an invalid or
     *  unconfigured replacement also silences the lookup it replaced. The card
     *  observation goes with it: the card it was watching is no longer the one this
     *  submission puts on screen. */
    fun submit(phrase: String) {
        observeJob?.cancel()
        observeJob = null
        retireActiveRequest()
        submittedPhrase = phrase
        val id = beginRequest()

        if (!PhraseKey.isValid(phrase)) {
            // Refused input sends nothing and reads nothing: there is no phrase to
            // look up, and no key to read a snapshot under. A non-blank refusal
            // of at most 160 code points with a session still earns one failed
            // device-history row (feature 3, rule 3); NotConfigured never does.
            publishRefused(MobileFailure.InvalidInput)
            val refusedSession = session
            if (refusedSession != null && phrase.isNotBlank() &&
                phrase.codePointCount(0, phrase.length) <= 160
            ) {
                workScope.launch { recordFailureGuarded(id, refusedSession, phrase, localOutcome(MobileFailure.InvalidInput)) }
            }
            return
        }

        val captured = session ?: run {
            publishRefused(MobileFailure.NotConfigured)
            return
        }

        // Confirmed-disconnected outranks anything the transport might have said:
        // this submission never leaves the device, so it is the lookup itself that
        // fails and the local read that answers it.
        val offline = !networkMonitor.connected.value

        publish { current ->
            current.copy(
                lookup = LookupState.Submitting,
                cachedCard = null,
                failure = null,
                // Nothing is being refreshed when no request will ever run.
                isRefreshing = !offline,
            )
        }

        // The two jobs are held, not merely started: retiring a submission is what
        // cancels them, and cancelling the stream's collection is what closes the
        // exchange underneath it, so a superseded or cancelled lookup stops consuming
        // a provider slot instead of running on to a result nobody will read.
        cacheJob = workScope.launch { readCache(id, captured, offline, phrase) }
        if (!offline) lookupJob = workScope.launch { runLookup(id, captured, phrase) }
    }

    /** Stop watching the running lookup, and stop it.
     *
     *  An in-flight or provisional display ends at [LookupState.Idle] (item 5), and
     *  the snapshot the submission read stays on screen: cancellation is a change of
     *  what the user is watching, not a deletion of what the device knows. A
     *  completed card or a failure survives until the next submission, and the
     *  frames the cancelled stream still sends land nowhere — the retired identity
     *  took them away when it went, and cancelling the collection cancels the
     *  transport underneath it.
     *
     *  A lookup that already completed is not in flight: its only outstanding work is
     *  the save its completion claimed, and retiring the request here would silence
     *  that save's own warning while the card it belongs to is still on screen. */
    fun cancel() {
        if (_state.value.lookup is LookupState.Complete) return
        retireActiveRequest()
        publish { current ->
            when (current.lookup) {
                is LookupState.Submitting, is LookupState.Provisional ->
                    current.copy(lookup = LookupState.Idle, failure = null, isRefreshing = false)

                is LookupState.Idle, is LookupState.Complete, is LookupState.Failed -> current
            }
        }
    }

    /** Ask for the last submission again, on explicit action only.
     *
     *  [submittedPhrase] is re-sent exactly as typed — the original spelling, not
     *  whatever is in the field now — so a retry and the lookup it replaces differ
     *  in nothing but the request. A screen with no failure, or a failure that is
     *  not retryable, sends nothing: `unsupported_phrase` twice is the same refusal
     *  twice, and a refused text stays refused until it changes. */
    fun retry() {
        val failure = _state.value.failure ?: return
        if (!failure.retryable) return
        val phrase = submittedPhrase ?: return
        submit(phrase)
    }

    /** Show a saved correction in place of the card it corrected.
     *
     *  The editor already PUT the full content and already wrote the snapshot; what
     *  the lookup surface still shows is the pre-save revision. A matching card of
     *  the same or a newer revision therefore replaces the visible card *and* the
     *  snapshot beside it — and it does that without a device-history entry, because
     *  this device saw one lookup complete for this phrase and correcting the card it
     *  resolved to is a second look at that lookup, not a second lookup (item 10).
     *
     *  The card it replaces is the card the user is looking at, which is not always
     *  a completed result: a cached snapshot stays on screen beside a submitting,
     *  provisional, failed or idle lookup, and a failed refresh is exactly the case
     *  where the user reaches for the editor on the card the device already has. In
     *  that case only the snapshot half of the screen moves, because the delivery half
     *  is the verdict the lookup actually reached.
     *
     *  A card for another id is left alone: saving from history must not replace an
     *  unrelated lookup's result. An older revision is left alone, because a late
     *  arrival may not overwrite a newer one (item 9). */
    fun applyCorrection(card: CardEnvelope) {
        publish { current ->
            val complete = current.lookup as? LookupState.Complete
            val shown = complete?.result?.card ?: current.cachedCard
            if (shown == null || shown.id != card.id || card.revision < shown.revision) {
                return@publish current
            }
            if (complete == null) return@publish current.copy(cachedCard = card)
            val replacement = preferredCard(card, current.cachedCard)
            current.copy(
                lookup = LookupState.Complete(CompleteEvent(replacement, SERVED_FROM_STORED)),
                cachedCard = replacement,
                failure = null,
                isRefreshing = false,
            )
        }
    }

    /** Cancel everything this view model started and stop it starting anything
     *  else.
     *
     *  This is the teardown [onCleared] runs, exposed so a caller that owns the
     *  view model's lifetime by hand — a JVM test, for instance — can end the work
     *  it started instead of leaving it parked. It also cancels an in-flight
     *  completion write, which retirement deliberately does not: a view model that
     *  is going away has no screen left to report a save into. */
    override fun close() {
        activeRequestId = null
        cacheJob = null
        lookupJob = null
        completionJob = null
        observeJob?.cancel()
        observeJob = null
        workScope.cancel()
    }

    override fun onCleared() {
        close()
    }

    // ---- request identity ----------------------------------------------------

    /** Start a submission and return its identity, clearing the flags the previous
     *  submission's effects were checked against. */
    private fun beginRequest(): Int {
        nextRequestId += 1
        activeRequestId = nextRequestId
        answeredRequestId = null
        claimedRequestId = null
        failureRecordedRequestId = null
        return nextRequestId
    }

    /** Retire the current submission: its identity goes, its cache read and its
     *  stream are cancelled, and the in-flight completion write — if it has one —
     *  is left to finish as its own lookup's business.
     *
     *  Cancelling the collection is what cancels the transport: the client's stream
     *  closes its exchange when its collector goes away, so a superseded or
     *  cancelled lookup stops consuming a provider slot instead of running on to a
     *  result nobody will see. */
    private fun retireActiveRequest() {
        activeRequestId = null
        cacheJob?.cancel()
        cacheJob = null
        lookupJob?.cancel()
        lookupJob = null
        completionJob = null
    }

    /** Whether [id] is still the submission this view model reports for, on a
     *  session that is still live. */
    private fun isLive(id: Int, captured: BackendSession): Boolean =
        activeRequestId == id && captured.scope.isActive

    // ---- the live refresh ----------------------------------------------------

    /** Collect the one lookup stream this submission earns and report what it
     *  delivers, guarded by [id] on every landing.
     *
     *  `accepted` is progress and nothing more: it confirms the backend has the
     *  request, which is not content, so the screen keeps saying submitting. Only
     *  a `preview` establishes provisional content and only a `complete`
     *  establishes a result.
     *
     *  A stream that ends without a terminal event is an interrupted lookup even
     *  when it closed cleanly: content that will never complete is worse than a
     *  retryable failure, and the typed client reports the same EOF as
     *  [ClientFailure.Interrupted] — both readings end identically.
     *
     *  Cancellation is rethrown, never typed: a caller that went away is not a
     *  failure a user should be told about, and it outranks anything the transport
     *  reported at the same moment. */
    private suspend fun runLookup(id: Int, captured: BackendSession, phrase: String) {
        try {
            captured.client.lookup(phrase).collect { event ->
                when (event) {
                    is LookupEvent.Accepted -> Unit

                    is LookupEvent.Preview -> land(id, captured, false, "preview ignored -> late") { current ->
                        current.copy(lookup = LookupState.Provisional(event.preview))
                    }

                    is LookupEvent.Complete -> onComplete(id, captured, event.result)

                    is LookupEvent.LookupError ->
                        onFailure(id, captured, phrase, FailureMapper.fromLookupError(event.error))
                }
            }
            val left = _state.value.lookup
            if (left is LookupState.Submitting || left is LookupState.Provisional) {
                onFailure(id, captured, phrase, MobileFailure.Interrupted)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            onFailure(id, captured, phrase, FailureMapper.from(failure))
        } catch (refusal: SerializationException) {
            // The only contract error the client raises before its first byte: the
            // text this submission handed it was refused on its way out, which is a
            // verdict on the input, not on the backend.
            onFailure(id, captured, phrase, MobileFailure.InvalidInput)
        }
    }

    /** Put the persisted card on screen and claim this request's one completion
     *  write.
     *
     *  The card that lands may be older than the snapshot this scope already shows
     *  for the same card — a correction saved elsewhere can outrank a lookup that
     *  was already running — and the screen then keeps the newer one, because the
     *  store keeps the higher revision of that card too and a screen showing the
     *  older one would disagree with the cache it reads. A *different* card is not a
     *  clash: this phrase's lookup resolved to it, so it is what the screen shows and
     *  it becomes this phrase's snapshot.
     *
     *  The delivered card, not the displayed one, is what goes to the store: the
     *  store's own revision guard (item 9) decides whether the snapshot moves, and
     *  the history row is appended either way. */
    private fun onComplete(id: Int, captured: BackendSession, result: CompleteEvent) {
        val landed = land(id, captured, false, "complete ignored -> late") { current ->
            val shown = preferredCard(result.card, current.cachedCard)
            current.copy(
                lookup = LookupState.Complete(CompleteEvent(shown, result.servedFrom)),
                cachedCard = shown,
                failure = null,
                isRefreshing = false,
            )
        }
        if (!landed) return
        answeredRequestId = id
        observeShownCard(captured, result.card.id)
        claimCompletion(id, captured, result.card)
    }

    /** Report a terminal failure: provisional content is cleared because the
     *  failure replaces the delivery state, and the snapshot stays because item 11
     *  keeps it beside a failed refresh.
     *
     *  Not marked as an answer: a cache read that is still in flight when the stream
     *  breaks may still finish and put the snapshot up beside this failure. */
    private suspend fun onFailure(id: Int, captured: BackendSession, phrase: String, failure: MobileFailure) {
        val landed = land(id, captured, false, "lookup failure ignored -> late") { current ->
            current.copy(
                lookup = LookupState.Failed(failure),
                failure = failure,
                isRefreshing = false,
            )
        }
        // Only a failure that actually landed on its own screen is recorded;
        // a superseded or cancelled request's failure lands nowhere (AC15).
        if (landed) recordFailureGuarded(id, captured, phrase, localOutcome(failure))
    }

    /** Append one failed device-history row for request [id], once. Store
     *  failures are ignored (the failure verdict already landed); cancellation
     *  is rethrown. */
    private suspend fun recordFailureGuarded(id: Int, captured: BackendSession, phrase: String, outcome: String) {
        if (failureRecordedRequestId == id) return
        failureRecordedRequestId = id
        try {
            captured.store.recordFailure(phrase, outcome, clock.instant())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (storageFailure: Exception) {
            emitLog("failure record refused -> storage")
        }
    }

    // ---- the cache read and the offline verdict ------------------------------

    /** Read the phrase's snapshot in this scope, then land it — or land the offline
     *  verdict for which that snapshot is the whole answer.
     *
     *  The read is a `card(phrase:)`: it sends no request and writes nothing, and
     *  every equivalent spelling finds the same snapshot because the store keys on
     *  the shared normalization rule. Both guards below are the point of this type's
     *  own identity: one stops a retired request's read landing on a newer screen,
     *  the other stops a read that arrives after its own request already answered
     *  from putting the snapshot back over an answer. A *failed* lookup is not in
     *  that second group — it produced no answer to overtake.
     *
     *  A refused read is logged, not shown: the phrase is still worth a lookup, so
     *  a cache that cannot answer is not a reason to stop one. Offline it is the
     *  whole story, because the snapshot was the only thing that submission could
     *  answer with. */
    private suspend fun readCache(
        id: Int,
        captured: BackendSession,
        offline: Boolean,
        phrase: String,
    ) {
        val snapshot: CardEnvelope? = try {
            captured.store.card(phrase)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (refusal: Exception) {
            if (offline) landOffline(id, captured, phrase, null) else emitLog("cache read refused -> storage")
            return
        }

        if (offline) {
            landOffline(id, captured, phrase, snapshot)
            return
        }

        val lateToken = if (snapshot == null) "" else "cache snapshot ignored -> late"
        if (land(id, captured, true, lateToken) { current -> current.copy(cachedCard = snapshot) }) {
            emitLog(if (snapshot == null) "cache read -> miss" else "cache read -> hit")
            if (snapshot != null) observeShownCard(captured, snapshot.id)
        }
    }

    /** End a known-offline submission: the lookup itself failed, retryably, and the
     *  scope's snapshot — if it has one — is what the screen shows beside it.
     *
     *  The shared vectors read this ending as `failureCode: null` with
     *  `retryable: true`, which is what [MobileFailure.Offline] is: no envelope
     *  exists behind it, and resubmitting is the fix once the device can reach a
     *  backend again. */
    private suspend fun landOffline(id: Int, captured: BackendSession, phrase: String, snapshot: CardEnvelope?) {
        val landed = land(id, captured, true, "offline verdict ignored -> late") { current ->
            current.copy(
                lookup = LookupState.Failed(MobileFailure.Offline),
                cachedCard = snapshot,
                failure = MobileFailure.Offline,
                isRefreshing = false,
            )
        }
        if (!landed) return
        recordFailureGuarded(id, captured, phrase, localOutcome(MobileFailure.Offline))
        answeredRequestId = id
        emitLog(if (snapshot == null) "lookup offline -> no snapshot" else "lookup offline -> snapshot")
        if (snapshot != null) observeShownCard(captured, snapshot.id)
    }

    // ---- the card observation ---------------------------------------------------

    /** Watch [cardId] in this scope for a revision newer than the one on screen.
     *
     *  The store keeps the newest revision of a card it has seen (item 9), and a
     *  correction saved from the editor or from history lands there while a lookup is
     *  still running — a local-model lookup takes tens of seconds. A completion that
     *  beats this scope's own cache read is therefore older than what the store holds,
     *  and a save made after that read is newer than anything this screen was ever
     *  told about; neither is visible to a comparison against the card in hand, which
     *  is why the displayed card is observed for as long as it is displayed and handed
     *  to [applyCorrection], the one place a saved card may replace a shown one.
     *
     *  Strictly newer only: an equal revision says nothing new, and re-applying it
     *  would rewrite `servedFrom` and clear a [MobileFailure.Storage] warning beside a
     *  card that has not moved. A submission replaces the watch, because the card it
     *  starts watching is a different card; [cancel] keeps it, because cancelling ends
     *  the delivery and not the snapshot. A watch the store cannot answer is a lost
     *  watch and not a verdict: the screen keeps showing what it already had. */
    private fun observeShownCard(captured: BackendSession, cardId: String) {
        observeJob?.cancel()
        observeJob = workScope.launch {
            captured.store
                .observeCard(UUID.fromString(cardId))
                .catch { emitLog("card observation refused -> storage") }
                .collect { stored ->
                    if (stored == null) return@collect
                    val current = _state.value
                    val shown = (current.lookup as? LookupState.Complete)?.result?.card ?: current.cachedCard
                    if (shown != null && shown.id == stored.id && stored.revision > shown.revision) {
                        applyCorrection(stored)
                    }
                }
        }
    }

    // ---- the completion write -------------------------------------------------

    /** Record the completed lookup: its card and the submission as typed, once, in
     *  the one transaction the store keeps them in.
     *
     *  The claim happens here, synchronously, so neither a duplicate callback nor a
     *  correction can start a second write. The clock is read here rather than in
     *  the write: the row records when *this lookup* completed, not when a queued
     *  save happened to run. There is deliberately no liveness guard *before* the
     *  store call — reaching this point at all means the request saw its own
     *  completion, and the row that completion earns is the lookup's, not the
     *  screen's. The guards after it are what keep a retired request's outcome off a
     *  screen that is no longer its own. */
    private fun claimCompletion(id: Int, captured: BackendSession, card: CardEnvelope) {
        if (claimedRequestId == id) return
        claimedRequestId = id
        val phrase = submittedPhrase ?: return
        val completedAt: Instant = clock.instant()

        completionJob = workScope.launch {
            var refusal: Throwable? = null
            try {
                captured.store.recordCompletion(card, phrase, completedAt)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (storageFailure: Exception) {
                refusal = storageFailure
            }

            val saveFailed = refusal != null
            val landed = land(id, captured, false, "completion save ignored -> late") { current ->
                if (saveFailed) current.copy(failure = MobileFailure.Storage) else current
            }
            when {
                !landed -> Unit

                saveFailed -> {
                    // The lookup succeeded: the card the backend delivered stays
                    // readable and the device says its own copy did not land.
                    emitLog("completion save failed -> storage")
                }

                else -> emitLog("completion saved")
            }
        }
    }

    // ---- state plumbing -------------------------------------------------------

    /** Apply a change on behalf of request [id], dropping it when that request has
     *  been retired or cancelled, when its session is gone, or — when
     *  [onlyWhileUnanswered] — when that request has already answered.
     *
     *  The guard is re-checked inside the state update, so a retirement that lands
     *  while this change is being computed is seen by the same compare-and-set that
     *  writes it: a retired request either changes the screen or changes nothing,
     *  and never writes over a newer request's state. Returns whether the change
     *  landed, so the caller can log a miss instead of claiming an outcome nobody
     *  saw. */
    private fun land(
        id: Int,
        captured: BackendSession,
        onlyWhileUnanswered: Boolean,
        lateToken: String,
        transform: (LookupScreenState) -> LookupScreenState,
    ): Boolean {
        var landed = false
        publish { current ->
            if (!isLive(id, captured) || (onlyWhileUnanswered && answeredRequestId == id)) {
                current
            } else {
                landed = true
                transform(current)
            }
        }
        if (!landed && lateToken.isNotEmpty()) emitLog(lateToken)
        return landed
    }

    /** Publish one whole screen state, logging the transition when the delivery
     *  state changed name.
     *
     *  Every mutation of [_state] runs here, on the main dispatcher, which is what
     *  makes the previous-name comparison above meaningful rather than a race. */
    private inline fun publish(transform: (LookupScreenState) -> LookupScreenState) {
        val before = _state.value.lookup.scenarioName
        _state.update(transform)
        val next = _state.value
        val after = next.lookup.scenarioName
        if (after != before) emitLog("lookup state -> $after${next.failure?.logToken.orEmpty()}")
    }

    /** Say that this submission was refused before it could become a request: no
     *  snapshot is shown beside it, because the phrase it names is not a phrase. */
    private fun publishRefused(failure: MobileFailure) {
        publish { current ->
            current.copy(
                lookup = LookupState.Failed(failure),
                cachedCard = null,
                failure = failure,
                isRefreshing = false,
            )
        }
    }

    /** The card to show for a delivered one: the delivered card, unless this scope
     *  already shows a newer revision of that very card, in which case the newer one
     *  stays in view (item 9). */
    private fun preferredCard(delivered: CardEnvelope, held: CardEnvelope?): CardEnvelope =
        if (held != null && held.id == delivered.id && held.revision > delivered.revision) held else delivered
}
