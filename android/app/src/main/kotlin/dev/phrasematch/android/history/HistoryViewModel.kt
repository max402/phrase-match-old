package dev.phrasematch.android.history

import android.util.Log
import androidx.lifecycle.ViewModel
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.lookup.FailureMapper
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.FetchedCard
import dev.phrasematch.android.persistence.DeviceHistoryEntry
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

/** The log tag every history transition is reported under. */
private const val HISTORY_LOG_TAG = "PhraseMatchHistory"

/** The page size every server request asks for: the contract's default. */
private const val HISTORY_PAGE_LIMIT = 20

/**
 * Drives the Android history surface (GH-83, part of #58): two separately
 * cached lists, revision-aware selections, and the one server the cached
 * server list is refreshed against.
 *
 * Room keeps device history and server history as independent flows, so this
 * type never assembles a list by hand: it observes both collections and merges
 * the pages a successful server request downloaded straight into the store, in
 * their raw form. [HistoryScreenState.deviceRows] and
 * [HistoryScreenState.serverRows] are therefore always what the store last
 * published for this scope, and a refresh that merges a page changes them
 * through that merge and nothing else.
 *
 * # What may reach the backend
 *
 * Opening [HistoryScope.DEVICE] reads the device's own store and sends nothing;
 * only opening [HistoryScope.SERVER] while the connectivity monitor reports a
 * network earns a request — a 20-item first page, with later pages paged by the
 * exact decimal `nextBefore` cursor. Offline, opening SERVER and selecting a
 * row both read the cache and send nothing; the cached list and the newest
 * cached snapshot are the whole answer. Nothing replays by itself: connectivity
 * coming back is a fact the monitor reports, not an event this type acts on,
 * and the user's next [refresh], [loadMore], [retry] or [select] is the only
 * thing that starts a request.
 *
 * # Two operation identities
 *
 * A list operation and a card operation are independent, so they are retired
 * independently: [listGeneration] is bumped by every refresh and later page and
 * guards every cursor, `hasMore`, merge and list failure, and [activeSelectionId]
 * is bumped by every selection and guards every shown card and card failure. A
 * value a retired operation is still carrying — a late page, a late card, a
 * cache read that finally answers — is checked against the identity it belongs
 * to before it lands, so a superseded refresh cannot repaint a newer list, and
 * a superseded selection cannot replace a newer one (AC3). A retired list
 * operation merges nothing either, so a page that lost its refresh never
 * reappears under the newer one.
 *
 * # Cursors and failures
 *
 * [nextCursor] is the cursor for the *next* page: the last successful page's
 * `nextBefore`, cleared when the server list is (re)opened so a stale retry can
 * never page from a position the current visit has abandoned. A failed page
 * merges nothing and leaves [nextCursor] and the cached rows untouched, so a
 * later page and its retry both carry the same exact cursor, and the store's
 * merge is idempotent per history id, so a retry whose page repeats an id adds
 * no row. A card fetch is revision-guarded like every other cache write: the
 * refreshed snapshot is upserted without touching device history, and the card
 * shown for a selection is the highest revision the cache has for it, so a
 * stale or older arrival — from a retired selection, from a slower fetch, or
 * from a re-delivered page — can never downgrade what is on screen.
 *
 * # Logging
 *
 * Transitions are logged by situation and failure token only — never a phrase,
 * a card body, a card id, a revision, a cursor value or a response body. A
 * server's own code string is response content, so it goes out as nothing but
 * the token of the situation it was reported in.
 *
 * @param session the backend session to read and page against. Its client, its
 *  store and its scope are the ones this type uses, and its scope is the parent
 *  of everything started here, so replacing a backend — which cancels that
 *  scope (issue #79) — retires every page, merge, selection and cache read in
 *  flight for it.
 * @param networkMonitor the device's connectivity, reflected live into
 *  [HistoryScreenState.offline] and read to decide whether an action may reach
 *  the backend. Once a request is in flight the transport's own failure is what
 *  decides, because a flag read at submit time cannot know what the network did
 *  afterwards.
 * @param emitLog receives every line this type logs: progress only — situations,
 *  failure tokens and outcomes — never private writing.
 */
class HistoryViewModel(
    private val session: BackendSession,
    private val networkMonitor: NetworkMonitor,
    private val emitLog: (String) -> Unit = { line -> Log.d(HISTORY_LOG_TAG, line) },
) : ViewModel(), AutoCloseable {

    private val _state = MutableStateFlow(HistoryScreenState())

    /** Everything the history screen shows, current and every later change.
     *  Read-only: the only way into it is a user action on this type or a
     *  change in the store or connectivity it observes. */
    val state: StateFlow<HistoryScreenState> = _state.asStateFlow()

    /** The job of the session this view model was built for. Cancelling it —
     *  which is what replacing a backend does — cancels every request, merge,
     *  selection and cache read started here. */
    private val sessionJob: Job? = session.scope.coroutineContext.get(Job)

    /** Everything asynchronous this type starts. Its job is a child of
     *  [sessionJob], so session cancellation reaches it without a poll, and
     *  [close] cancels it, so nothing outlives the view model it belongs to.
     *
     *  It dispatches on [Dispatchers.Main], which is what makes the identity
     *  counters below single-writer state: the public methods run on the UI
     *  thread and every continuation that could touch them is posted back to it. */
    private val workScope: CoroutineScope = CoroutineScope(SupervisorJob(sessionJob) + Dispatchers.Main)

    /** Bumped once per list operation, so no two ever share a generation. The
     *  generation whose merge, cursor, `hasMore` and failure may still land. */
    private var listGeneration = 0

    /** The cursor for the next server page: the last successful page's
     *  `nextBefore`. Cleared when the server list is opened so a retry cannot
     *  page from a stale position, and left untouched by a failed page so that
     *  page and its retry carry the same exact cursor. */
    private var nextCursor: String? = null

    /** The job of the list operation in flight, if any. */
    private var listJob: Job? = null

    /** Bumped once per selection; the id whose shown card and card failure may
     *  still land. Null once the selection is cleared or reset. */
    private var nextSelectionId = 0
    private var activeSelectionId: Int? = null

    /** The job watching the selected card for a newer cached revision, and the
     *  job fetching its current card online. Held so a new selection can cancel
     *  both. */
    private var observeJob: Job? = null
    private var cardJob: Job? = null

    init {
        _state.update { current -> current.copy(offline = !networkMonitor.connected.value) }
        workScope.launch {
            session.store.deviceHistory()
                .catch { emitLog("history observation refused -> storage") }
                .collect { rows -> publishDeviceRows(rows) }
        }
        workScope.launch {
            session.store.serverHistory()
                .catch { emitLog("history observation refused -> storage") }
                .collect { rows -> publishServerRows(rows) }
        }
        workScope.launch {
            networkMonitor.connected.collect { connected ->
                publish { current -> if (current.offline == !connected) current else current.copy(offline = !connected) }
            }
        }
    }

    /** Open the history surface, account-decided (feature 3): a live account
     *  credential selects the server list; no credential clears the cached
     *  server rows and selects the device list. */
    fun open() {
        workScope.launch {
            val credential = readAccountCredential()
            if (credential == null) {
                clearServerHistoryGuarded()
                refresh(HistoryScope.DEVICE)
            } else {
                refresh(HistoryScope.SERVER)
            }
        }
    }

    /** Read the account credential, or null when there is no live account
     *  session. A store failure reads as signed out. */
    private suspend fun readAccountCredential(): String? =
        try {
            session.account?.accountCredential()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            emitLog("history credential read refused -> storage")
            null
        }

    /** Delete the cached server history, guarded like the other store calls. */
    private suspend fun clearServerHistoryGuarded() {
        try {
            session.store.clearServerHistory()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            emitLog("history cache clear refused -> storage")
        }
    }

    private fun publishDeviceScope() {
        publish { current ->
            current.copy(
                scope = HistoryScope.DEVICE,
                loading = false,
                loadingMore = false,
                listFailure = null,
                hasMore = false,
            )
        }
        emitLog("history scope -> device")
    }

    /** Open [scope]: retire any list work still running, reset the selection if
     *  the scope changed, and — for [HistoryScope.SERVER] on a connected device
     *  with a live account credential only — start a 20-item first page.
     *
     *  Opening [HistoryScope.DEVICE] sends nothing: its rows already come
     *  from the store's own flow. Opening [HistoryScope.SERVER] without a
     *  live credential clears the cached server rows and falls back to the
     *  device list. A refresh of the same scope reloads its first page and
     *  keeps the current selection; a scope change retires the selection,
     *  because the card being shown belonged to the list the user left. */
    fun refresh(scope: HistoryScope) {
        val scopeChanged = scope != _state.value.scope
        retireListWork()
        if (scopeChanged) retireSelection()
        if (scope == HistoryScope.DEVICE) {
            publishDeviceScope()
            return
        }
        // (Re)opening the server list abandons the cursor a previous visit left,
        // so a stale retry can never page from a position this visit abandoned.
        nextCursor = null
        if (_state.value.offline) {
            publish { current ->
                current.copy(
                    scope = HistoryScope.SERVER,
                    loading = false,
                    loadingMore = false,
                    listFailure = null,
                    hasMore = false,
                )
            }
            emitLog("history scope -> server")
            return
        }
        val generation = listGeneration
        publish { current ->
            current.copy(
                scope = HistoryScope.SERVER,
                loading = true,
                loadingMore = false,
                listFailure = null,
                hasMore = false,
            )
        }
        emitLog("history scope -> server")
        listJob = workScope.launch { loadFirstPage(generation) }
    }

    /** Decide the server list's first page from a fresh credential read: no
     *  credential clears the cached server rows and selects the device list.
     *  The loading state was published synchronously by [refresh]. */
    private suspend fun loadFirstPage(generation: Int) {
        val credential = readAccountCredential()
        if (credential == null) {
            clearServerHistoryGuarded()
            if (listLive(generation)) publishDeviceScope()
            return
        }
        if (!listLive(generation)) return
        runServerPage(generation, before = null)
    }

    /** Request the page after the current one with the exact `nextBefore`
     *  cursor the last page returned.
     *
     *  A no-op while a list operation is already running, once the server has
     *  returned a null cursor, when no cursor is known, or when the device is
     *  offline — so a double tap cannot race two requests and paging stops
     *  where the server says the history ends. */
    fun loadMore() {
        val current = _state.value
        if (current.offline || current.loading || current.loadingMore || !current.hasMore) return
        val cursor = nextCursor ?: return

        retireListWork()
        publish { state -> state.copy(loadingMore = true, listFailure = null) }
        listJob = workScope.launch { runServerPage(listGeneration, before = cursor) }
    }

    /** Ask for the last failed operation again, on explicit action only.
     *
     *  A card failure is retried by re-fetching the selected card; a list
     *  failure is retried by re-issuing the page that failed — the first page
     *  when the failed page left no cursor, the next page with the cursor that
     *  page preserved — so a retry of a failed later page carries the same exact
     *  decimal cursor and, because the failed page merged nothing and the merge
     *  is idempotent, adds no duplicate row. Offline it sends nothing: the
     *  missing network is the whole reason, and re-issuring into it reaches
     *  nobody. */
    fun retry() {
        val current = _state.value
        if (current.offline) return

        val card = current.cardFailure
        if (card != null && card.retryable) {
            val selectedId = current.selectedId ?: return
            val selectionId = activeSelectionId ?: return
            cardJob?.cancel()
            cardJob = null
            publish { state -> state.copy(cardFailure = null, loadingCard = true) }
            cardJob = workScope.launch { runCardFetch(selectionId, selectedId) }
            return
        }

        val list = current.listFailure
        if (list != null && list.retryable) {
            retireListWork()
            val cursor = nextCursor
            val isMorePage = cursor != null
            publish { state -> state.copy(loading = !isMorePage, loadingMore = isMorePage, listFailure = null) }
            listJob = workScope.launch { runServerPage(listGeneration, before = cursor) }
        }
    }

    /** Select the card [cardId]: show its newest cached snapshot at once, and —
     *  only when the device is online — fetch and cache its current revision.
     *
     *  The snapshot is observed, not read once, so a revision saved elsewhere
     *  while the selection is open replaces what is shown, and a selection reset
     *  or superseded by another selection retires this watch (AC3). Offline the
     *  cached snapshot is the whole answer and no card is fetched (AC4); online
     *  the fetched card is upserted without touching device history (AC5), and
     *  the store's own revision guard plus the newest-wins display rule keep the
     *  shown card at the highest revision this scope has for it, so an older
     *  current revision from the backend cannot downgrade a newer cached one. */
    fun select(cardId: UUID) {
        val selectionId = ++nextSelectionId
        activeSelectionId = selectionId
        observeJob?.cancel()
        cardJob?.cancel()
        observeJob = null
        cardJob = null

        val offline = _state.value.offline
        publish { current ->
            current.copy(
                selectedId = cardId,
                selectedCard = null,
                cardFailure = null,
                loadingCard = !offline,
            )
        }

        observeSelectedCard(cardId, selectionId, offline)
        if (!offline) cardJob = workScope.launch { runCardFetch(selectionId, cardId) }
    }

    /** Step away from the current selection: retire its watch and its fetch and
     *  clear it. A result either was already carrying — success or failure — can
     *  no longer repaint, because its identity went with the retirement. */
    fun clearSelection() {
        retireSelection()
    }

    /** Show a saved correction in place of the selected card it corrected.
     *
     *  The editor already saved the new revision; what the open history card
     *  still shows is the pre-save one. A matching card of the same or a newer
     *  revision replaces the shown card, and an older one is refused, because a
     *  late correction may not downgrade a newer card (item 9). Another
     *  selection — or none — is left untouched, and nothing is written for
     *  either collection. */
    fun applyCorrection(card: CardEnvelope) {
        val selectionId = activeSelectionId ?: return
        if (_state.value.selectedId?.toString() != card.id) return
        publish { current ->
            if (activeSelectionId != selectionId || current.selectedId?.toString() != card.id) {
                current
            } else {
                val shown = current.selectedCard
                if (shown != null && shown.id == card.id && shown.revision > card.revision) {
                    current
                } else {
                    current.copy(selectedCard = card)
                }
            }
        }
    }

    /** Cancel everything this type started and stop it starting anything else.
     *  This is the teardown [onCleared] runs, exposed so a caller that owns the
     *  lifetime by hand — a JVM test — can end the work it started. */
    override fun close() {
        listJob = null
        observeJob = null
        cardJob = null
        activeSelectionId = null
        workScope.cancel()
    }

    override fun onCleared() {
        close()
    }

    // ---- list operations ----------------------------------------------------

    /** Bump the list generation and cancel the operation it retires, so a
     *  superseded page can neither merge nor repaint. */
    private fun retireListWork() {
        listGeneration += 1
        listJob?.cancel()
        listJob = null
    }

    /** Whether page [generation] is still the list operation this type reports
     *  for, on a session that is still live. */
    private fun listLive(generation: Int): Boolean =
        listGeneration == generation && session.scope.isActive

    /** Fetch one server page and, if it still belongs to a live operation, merge
     *  it into the cache and advance the cursor and `hasMore` from its
     *  `nextBefore`.
     *
     *  A page that lost its refresh merges nothing, so a superseded load-more
     *  never reappears under a newer refresh. A page that failed merges nothing
     *  either and leaves the cursor and the cached rows untouched, so the failure
     *  reads over the rows that survived and a retry re-requests the same cursor.
     *  Cancellation is rethrown, never typed: a caller that went away is not a
     *  failure a user should be told about. */
    private suspend fun runServerPage(generation: Int, before: String?) {
        // Each server page reads the credential again; a missing one behaves
        // like signed out: clear the cache and select the device list.
        val credential = readAccountCredential()
        if (credential == null) {
            clearServerHistoryGuarded()
            if (listLive(generation)) publishDeviceScope()
            return
        }
        val page: HistoryPage = try {
            session.client.history(credential, limit = HISTORY_PAGE_LIMIT, before = before)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure.Http) {
            if (failure.status == 401 && listLive(generation)) {
                // The credential that was sent is no longer known: invalidate
                // it through the session owner and fall back to the device list.
                try {
                    session.account?.invalidate(credential)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (ignored: Exception) {
                    emitLog("history credential invalidate refused")
                }
                clearServerHistoryGuarded()
                if (listLive(generation)) publishDeviceScope()
            } else if (listLive(generation)) {
                val mapped = FailureMapper.from(failure)
                publish { current -> current.copy(loading = false, loadingMore = false, listFailure = mapped) }
                emitLog("server page -> failed retryable=${mapped.retryable}")
            }
            return
        } catch (failure: ClientFailure) {
            if (listLive(generation)) {
                val mapped = FailureMapper.from(failure)
                publish { current -> current.copy(loading = false, loadingMore = false, listFailure = mapped) }
                emitLog("server page -> failed retryable=${mapped.retryable}")
            }
            return
        }

        if (!listLive(generation)) {
            emitLog("server page ignored -> late")
            return
        }

        try {
            session.store.mergeServerHistory(page)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            // The cursor stays where it was, so a retry asks for this page again.
            if (listLive(generation)) {
                publish { current ->
                    current.copy(loading = false, loadingMore = false, listFailure = MobileFailure.Storage)
                }
                emitLog("server page -> failed storage")
            }
            return
        }
        nextCursor = page.nextBefore
        publish { current ->
            current.copy(
                loading = false,
                loadingMore = false,
                hasMore = page.nextBefore != null,
                listFailure = null,
            )
        }
        emitLog("server page -> ok")
    }

    // ---- selection ------------------------------------------------------------

    /** Retire the selection: its watch and its fetch are cancelled, its identity
     *  is cleared, and the shown card and its failure go with it. */
    private fun retireSelection() {
        activeSelectionId = null
        observeJob?.cancel()
        observeJob = null
        cardJob?.cancel()
        cardJob = null
        publish { current ->
            current.copy(selectedId = null, selectedCard = null, cardFailure = null, loadingCard = false)
        }
    }

    /** Watch [cardId] for as long as [selectionId] is the active selection, so a
     *  newer cached revision of the selected card — saved from the editor, from
     *  history, or by this selection's own fetch — replaces what is shown, and an
     *  older one never downgrades it. A retired selection's emission lands nowhere.
     *  Offline, a card the cache does not have is reported as
     *  [MobileFailure.Offline], because no fetch will bring it. */
    private fun observeSelectedCard(cardId: UUID, selectionId: Int, offline: Boolean) {
        observeJob = workScope.launch {
            session.store
                .observeCard(cardId)
                .catch { emitLog("card observation refused -> storage") }
                .collect { stored ->
                    if (stored == null) {
                        if (offline) {
                            publish { current ->
                                if (activeSelectionId != selectionId || current.selectedCard != null) {
                                    current
                                } else {
                                    current.copy(cardFailure = MobileFailure.Offline)
                                }
                            }
                        }
                        return@collect
                    }
                    val landed = publish { current ->
                        if (activeSelectionId != selectionId || current.selectedId?.toString() != stored.id) {
                            current
                        } else {
                            val shown = current.selectedCard
                            if (shown != null && shown.id == stored.id && stored.revision < shown.revision) {
                                current
                            } else {
                                // A card that arrived answers "offline and not cached".
                                val answered = shown == null && current.cardFailure == MobileFailure.Offline
                                current.copy(
                                    selectedCard = stored,
                                    cardFailure = if (answered) null else current.cardFailure,
                                )
                            }
                        }
                    }
                    if (landed) emitLog("selection -> cached")
                }
        }
    }

    /** Fetch the selected card's current revision and upsert it as this scope's
     *  snapshot, claimed only for a selection that is still active.
     *
     *  The snapshot is upserted through the store's own revision guard (AC5: a
     *  cache write on its own never appends device history), and the shown card
     *  moves to the higher of the cached and fetched revisions, so an older
     *  current revision from the backend cannot downgrade a newer cached one. A
     *  failure leaves the newest cached snapshot in place and reports itself
     *  beside it. A result for a retired selection lands nowhere (AC3). */
    private suspend fun runCardFetch(selectionId: Int, cardId: UUID) {
        val fetched: FetchedCard = try {
            session.client.fetchCard(cardId)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: ClientFailure) {
            if (cardLive(selectionId)) {
                val mapped = FailureMapper.from(failure)
                publish { current -> current.copy(cardFailure = mapped, loadingCard = false) }
                emitLog("selection -> failed retryable=${mapped.retryable}")
            }
            return
        }

        if (!cardLive(selectionId)) {
            emitLog("selection ignored -> late")
            return
        }

        val card = fetched.card
        // A card that could not be cached is still shown, with the failure beside it.
        val storageFailure: MobileFailure? = try {
            session.store.upsert(card)
            null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            emitLog("selection -> failed storage")
            MobileFailure.Storage
        }
        publish { current ->
            if (activeSelectionId != selectionId || current.selectedId?.toString() != card.id) {
                current
            } else {
                val shown = current.selectedCard
                val best = if (shown != null && shown.id == card.id && shown.revision > card.revision) shown else card
                current.copy(selectedCard = best, cardFailure = storageFailure, loadingCard = false)
            }
        }
        emitLog("selection -> fetched")
    }

    /** Whether [selectionId] is still the active selection, on a live session. */
    private fun cardLive(selectionId: Int): Boolean =
        activeSelectionId == selectionId && session.scope.isActive

    // ---- state plumbing -------------------------------------------------------

    /** Publish one whole screen state and report whether it actually changed, so
     *  a caller can log a landing instead of claiming one nobody saw.
     *
     *  Every mutation of [_state] runs here, on the main dispatcher, which is what
     *  makes the identity guards above single-writer rather than a race. */
    private inline fun publish(transform: (HistoryScreenState) -> HistoryScreenState): Boolean {
        val before = _state.value
        _state.update(transform)
        return _state.value != before
    }

    private fun publishDeviceRows(rows: List<DeviceHistoryEntry>) {
        publish { current -> if (current.deviceRows == rows) current else current.copy(deviceRows = rows) }
    }

    private fun publishServerRows(rows: List<HistoryItem>) {
        publish { current -> if (current.serverRows == rows) current else current.copy(serverRows = rows) }
    }
}
