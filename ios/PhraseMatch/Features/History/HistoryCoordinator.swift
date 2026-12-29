import Foundation
import Observation
import PhraseMatchCore

/// Which collection the history surface is showing, and which one it opens on.
///
/// `device` is what this device submitted, read out of the local store: no request
/// is ever sent for it, so the writer's own history stays readable with the backend
/// unreachable, and that is why it is the default. `server` is the backend's history
/// for this device — reopened from the rows the device has already cached, and
/// extended by the pages it can still fetch. The two collections are kept apart the
/// whole way down (ADR 0001 item 10: the store caches server history *beside*, never
/// merged into, the device's own), so a server page can never rewrite what this
/// device remembers doing.
enum HistoryScope: String, Sendable {
    /// What this device submitted, as its own store has it.
    case device
    /// What the backend says this device looked up, as the device has it.
    case server
}

/// The client `HistoryViewModel` is built on: the session's client, with the device's
/// store hanging off it.
///
/// Each response the client accepted arrives here *whole* — a page with its ids and
/// cursor exactly as the server sent them, a card with its revision — before the view
/// model reduces it into a list or card state. Handing the original over at that point
/// is what makes the device's copy the backend's own data: the rows it caches carry the
/// decimal ids and the cursor the wire carried, and the list state that arrives
/// afterwards is a reduction of them rather than the thing they were built from.
///
/// Nothing here decides *whether* to ask. `HistoryCoordinator` sends every operation the
/// cache can answer straight to the store, and only builds a request through the view
/// model when a request is what the operation needs — so a device-scope read, and every
/// read on a device that cannot reach its backend, never reach this type at all.
///
/// Isolation: `HistoryClient`'s methods are non-isolated, so this type assumes nothing
/// about which executor it is running on. Each hand-off to the coordinator is an
/// `await` into main-actor code, which lands on the main actor whichever way the call
/// itself was scheduled.
private final class HistoryClientAdapter: HistoryClient, @unchecked Sendable {
    /// The two sinks below are mutable only because `HistoryCoordinator.init` cannot hand
    /// the adapter a reference to itself until its own stored properties are set, and the
    /// adapter is what the view model is built on. `init` installs both before it can start
    /// a request, nothing re-points them afterwards, and an adapter belongs to exactly one
    /// coordinator — which is the immutability `Sendable` would otherwise check for, and
    /// why the conformance is asserted rather than derived. Neither sink is `private`
    /// because the coordinator installs it, and the adapter itself is file-private, so
    /// nothing outside this source file can see either one.
    private let client: any HistoryClient
    var storePage: @MainActor @Sendable (HistoryPage) async -> Void = { _ in }
    var storeSnapshot: @MainActor @Sendable (FetchedCard) async -> CardEnvelope = { $0.card }

    init(client: any HistoryClient) {
        self.client = client
    }

    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        let page = try await client.fetchHistory(limit: limit, before: before)
        await storePage(page)
        return page
    }

    func fetchCard(id: UUID) async throws -> FetchedCard {
        let fetched = try await client.fetchCard(id: id)
        let shown = await storeSnapshot(fetched)
        // The ETag stays the one the backend sent for this id. Nothing in the history
        // surface saves from it: `HistoryCardState` carries a card and no ETag at all,
        // and the editor re-reads the card before it PUTs, so a save is always based on
        // the revision the editor actually read.
        return FetchedCard(card: shown, etag: fetched.etag)
    }
}

/// Drives the iOS history surface: two collections kept apart, a cursor that survives a
/// failed page, and a selection a late answer cannot move.
///
/// # What is reused, and what this type adds
///
/// `HistoryViewModel` (T-013, linked from `PhraseMatchCore` by ADR 0001) already owns the
/// online half of this surface: it pages with the exclusive decimal-string `before`
/// cursor, keeps the cursor and the loaded rows when a page fails so a retry re-requests
/// the page that failed, and guards every list and card update behind its own generation
/// and selection identities so a superseded refresh or selection cannot repaint. Wrapping
/// it is not re-doing pagination or supersession — those already hold — it is the three
/// things the view model has no idea about, because they are not wire behaviour:
///
/// - the device's own submissions, which are a *second* list with their own row type, and
///   which the writer opens by default without a backend being reachable at all;
/// - the rows and snapshots the device keeps: every page and every card the backend
///   accepted is merged into the store, so the next offline read has something to open; and
/// - the cache read that comes first: reopening the history shows the rows the device
///   already has, in the scope the writer is in, before and whether or not a page arrives.
///
/// # Who owns which state
///
/// `listState` and `cardState` use the shared types verbatim, so the history views and
/// the macOS history view are reading the same vocabulary. Inside them, the *flags* come
/// from whoever owns the operation — `isLoading`, `isLoadingMore`, `hasMore` and
/// `failure` for a request are the reused view model's own, and for a read the cache can
/// answer they are this coordinator's — while `items` and `selectedCard` are always the
/// rows and the card the surface is showing. A row is only ever published from the store,
/// so the screen and the cache it reads agree at every turn rather than only at the end.
///
/// # Separate identities
///
/// The list and the selection are retired and superseded independently, because the
/// writer does that too: reopening the list while a card is open must not close the card,
/// and opening another card must not throw away a page that is on its way. The reused view
/// model keeps those two identities apart for the operations it owns, and this type keeps
/// the same split for the reads it owns — a local read is checked against the list
/// generation or the selection generation it started under, before and after every
/// `await` it takes.
///
/// # One session's data, and that session's end
///
/// Everything this type merges or displays belongs to the `(client, store)` pair it was
/// built with, which is one backend's pair: `CardStore` partitions both of its collections
/// by the normalized backend key, and `AppModel` builds a fresh session — and with it the
/// resources that read it — when the writer changes backend. A response this coordinator
/// never asked for cannot arrive here at all, and a response that arrives after the session
/// it was built on was retired is refused here as well as silenced by the app's own
/// `deliverIfCurrent`: `init(client:store:isOnline:retiredBy:)` registers this type's
/// retirement with `BackendSession.registerCancellation`, so retiring the backend invalidates
/// both operation identities, closes both mirrors and sets `isRetired`. Nothing after that
/// point is cached, sent or published (ADR 0001 item 8) — which matters most for the one
/// request this type cannot cancel, the page the reused view model is still waiting on, whose
/// `HistoryViewModel` offers no cancellation for a list operation.
@MainActor
@Observable
final class HistoryCoordinator {
    // MARK: - What the surface renders

    /// The collection the history surface is showing: this device's own submissions
    /// until the writer asks for the backend's history.
    private(set) var scope: HistoryScope = .device

    /// This device's own submissions, newest submission first.
    ///
    /// The store returns them oldest first — the order the submissions happened in —
    /// and this reverses them for display, which is what its own documentation says a
    /// display list does. Newest first is also the direction `serverRows` is already
    /// in, and the two lists sit in the same screen slot, so switching scope does not
    /// flip which end the writer's latest lookup is at.
    private(set) var deviceRows: [DeviceHistoryEntry] = []

    /// This backend's history as this device has it, newest row first, which is every
    /// row the device has cached rather than only the last page it fetched.
    ///
    /// A refresh never empties this list: the rows on screen are the store's own
    /// content, read before the request is made and read again after each page is
    /// merged, so the writer keeps reading their history while a page is in flight and
    /// keeps it when that page fails. The ids are the exact decimal strings the server
    /// sent, and the store's own numeric ordering decides the sequence, so an id past a
    /// float's exact range lands in the right place.
    private(set) var serverRows: [HistoryItem] = []

    /// The card the open history entry is showing: the newest revision this device has,
    /// which for a fetched card is the snapshot the fetch just cached.
    ///
    /// nil while nothing is selected, while a different card is being opened, and when
    /// the open card could not be read. Reopening the list does not touch it.
    private(set) var selectedCard: CardEnvelope?

    /// The list half of the state, in the shared `HistoryListState` shape: the loading,
    /// paging and failure flags of whichever operation owns the list right now, with
    /// `items` set to the rows the surface is showing.
    ///
    /// In device scope the rows are `deviceRows` and `items` is empty, because
    /// `HistoryItem` is the server's row type and inventing one per submission would put
    /// a fabricated id in front of the view for no answer it needs.
    private(set) var listState = HistoryListState()

    /// The selection half of the state, in the shared `HistoryCardState` shape, for
    /// whichever entry the writer opened: `.loading` while the card is being read or
    /// fetched, `.loaded` with the card on screen, `.failed` with why there is none.
    private(set) var cardState: HistoryCardState = .idle

    // MARK: - Collaborators

    private let store: any CardStore
    private let isOnline: @MainActor () -> Bool
    private let adapter: HistoryClientAdapter
    private let viewModel: HistoryViewModel

    /// Whether the backend session this coordinator was built on has been retired.
    ///
    /// Set once, by `retire()`, and never cleared. From that point this type is finished:
    /// every operation the writer could still start is refused, and every callback the
    /// retired backend may still deliver is dropped before it reaches the store or the
    /// screen, so the state the surface last read is the state it keeps.
    private(set) var isRetired = false

    /// The in-flight store-only list read: the device's own submissions, or the cached
    /// rows that are on screen before a page is asked for. Cancelled when the list
    /// operation it belongs to is retired.
    private var rowsTask: Task<Void, Never>?

    /// Bumped by every list operation this coordinator starts. A local read whose
    /// generation no longer matches was superseded and cannot repaint.
    private var listGeneration = 0

    /// Whether the list states the reused view model reports may still repaint the
    /// screen: open for the requests this coordinator started, closed as soon as a read
    /// the cache answers takes the list over.
    private var isListMirrored = false

    /// Whether the list operation the writer is on was started through the reused view
    /// model, rather than answered from the store.
    ///
    /// The view model remembers the cursor of the last page *it* fetched, and `retry()`
    /// pages from it — a decision that is right for a request and wrong for a read the
    /// cache answered, because a cache-only refresh never reached the view model and left
    /// its previous session's cursor in place. `retry()` and `loadMore()` both read this:
    /// a cache-only refresh must not page from that leftover cursor, and a retry of it
    /// asks for page one.
    private var listOperationWentToViewModel = false

    /// A monotonic count of the store snapshots this type has published as server rows.
    ///
    /// `cache(page:)` bumps it with every set of rows it publishes after a merge, and
    /// `readCachedRows` captures it before its read: a refresh's priming read is submitted
    /// before the page but answered on the store's executor and published back on the main
    /// actor, so it can come back holding the rows from *before* the page it started beside.
    /// A changed epoch says this read's answer has already been superseded by the merge.
    private var serverRowsEpoch = 0

    /// A merge the store refused, held until the request whose page it was reports its own
    /// state.
    ///
    /// The page arrives here *before* the view model reduces it, so the failure has to wait
    /// for that report rather than be published first and overwritten by it — see
    /// `takeMergeFailure`.
    private var pendingMergeFailure: LookupFailure?

    /// The in-flight store-only card read, cancelled when its selection is retired.
    private var cardReadTask: Task<Void, Never>?

    /// Bumped by every selection this coordinator starts, local or fetched.
    private var cardGeneration = 0

    /// Whether the card states the reused view model reports may still repaint.
    private var isCardMirrored = false

    /// Build the coordinator over one backend's client and that backend's store, optionally
    /// tied to the session both came from.
    ///
    /// - Parameters:
    ///   - client: the session's typed client. Never nil here: a device with no backend
    ///     configured has no session, and the surface that says so is Settings.
    ///   - store: this backend's cache, device history and cached server history.
    ///   - isOnline: whether the device can reach its backend right now, read once per
    ///     operation. It decides only whether an operation *asks* — a request that goes
    ///     out while the connection dies is answered by the client's own typed failure,
    ///     which the reused view model maps to a retryable message. The app injects its
    ///     reachability monitor; the default is a device with a connection, so every
    ///     valid request a configured session makes goes to the network.
    ///   - retiredBy: the backend session this coordinator belongs to, whose retirement
    ///     retires this one. Passing it is what ties this type to one session's life: the
    ///     registration below runs `retire()` when `AppModel` cancels the session the writer
    ///     left, so a page or card that arrives afterwards is neither cached nor shown. nil
    ///     is a coordinator nobody retires — the seam the isolated tests use, which drives
    ///     supersession through scope changes and selections instead. `init(session:isOnline:)`
    ///     is how the app passes a session, since it holds both the client and the store.
    init(client: any HistoryClient, store: any CardStore,
         isOnline: @escaping @MainActor () -> Bool,
         retiredBy session: BackendSession?) {
        self.store = store
        self.isOnline = isOnline
        let adapter = HistoryClientAdapter(client: client)
        self.adapter = adapter
        self.viewModel = HistoryViewModel(client: adapter)
        // Every response the client accepted is cached *before* the view model reduces
        // it, so the store is filled from the wire's own values. Both closures run on the
        // main actor, and both are installed before this initializer can start a request.
        adapter.storePage = { [weak self] page in
            guard let self else { return }
            await self.cache(page: page)
        }
        adapter.storeSnapshot = { [weak self] fetched in
            guard let self else { return fetched.card }
            return await self.cache(snapshot: fetched)
        }
        // The reused view model reports synchronously on the main actor, from the task
        // that just reduced the response. Taking those states here — rather than reading
        // them back after the fact — is what makes "retire, then start" and "a retired
        // operation painted nothing" hold without a hop through a task queue.
        viewModel.onListStateChange = { [weak self] state in
            MainActor.assumeIsolated { self?.absorbListState(state) }
        }
        viewModel.onCardStateChange = { [weak self] state in
            MainActor.assumeIsolated { self?.absorbCardState(state) }
        }
        // The session outliving this coordinator is the one case a response can arrive for a
        // surface that no longer belongs to it, so the retirement is registered here rather
        // than left to the caller: `AppModel` cancels the session the writer replaced, this
        // type's identities go with it, and the registration runs at once if the session is
        // already retired. The reference is weak — a session must not keep a retired
        // coordinator's screen alive.
        session?.registerCancellation { [weak self] in
            self?.retire()
        }
    }

    /// The coordinator over one session's client and store, on a device whose reachability
    /// the app's own monitor reports, retired with that session.
    ///
    /// This is the seam the history views build on: one session's client, one session's
    /// store, and `BackendSession.cancel` as the single act that stops everything this
    /// coordinator has in flight on that backend.
    convenience init(session: BackendSession,
                      isOnline: @escaping @MainActor () -> Bool) {
        self.init(client: session.client, store: session.store,
                  isOnline: isOnline, retiredBy: session)
    }

    /// The coordinator over one backend's client and store with an injected connectivity
    /// answer, and no session to retire it: the seam the isolated tests use.
    convenience init(client: any HistoryClient, store: any CardStore,
                     isOnline: @escaping @MainActor () -> Bool) {
        self.init(client: client, store: store, isOnline: isOnline, retiredBy: nil)
    }

    /// The coordinator over one backend's client and store, on a device whose connection
    /// nothing has said anything about: every request a configured session makes goes out.
    convenience init(client: any HistoryClient, store: any CardStore) {
        self.init(client: client, store: store, isOnline: Self.alwaysOnline, retiredBy: nil)
    }

    /// The connectivity the app's own monitor has not contradicted yet.
    private static let alwaysOnline: @MainActor () -> Bool = { true }

    // MARK: - List operations

    /// Open the history for the signed-in state: signed in shows the
    /// server history; signed out clears the cached server rows and shows
    /// only the device's own list, sending no history request.
    func open(signedIn: Bool) {
        if signedIn {
            refresh(scope: .server)
        } else {
            serverRows = []
            serverRowsEpoch += 1
            Task { try? await store.clearServerHistory() }
            refresh(scope: .device)
        }
    }

    /// Reopen the history on `newScope`.
    ///
    /// The order is the contract, not an implementation detail:
    ///
    /// 1. The list operation in flight is retired first, so a page on its way can no
    ///    longer paint the scope the writer has switched to. A page the client had
    ///    already accepted still gets cached — it is this backend's history for this
    ///    device, and a row the device has is a row the next offline read can show.
    /// 2. The rows the device already has for `newScope` are read immediately, so the
    ///    writer is reading their history while the page is on its way rather than
    ///    looking at a blank list.
    /// 3. A first page is asked for only in server scope and only when the device can
    ///    reach its backend, and it is asked for without waiting for step 2 to answer, so
    ///    the network is never behind the disk. Device scope sends no request at all.
    ///
    /// A refresh replaces the cursor, not the rows on screen: the reused view model drops
    /// the `before` value it held (so a retry from here starts at the newest page) and
    /// keeps its loaded rows until the new page arrives, and the rows the writer is
    /// looking at come from the store either way. An *offline* refresh is the one refresh
    /// the view model does not take part in, and so the one that leaves its cursor where an
    /// earlier online session left it — which is why `retry()` checks
    /// `listOperationWentToViewModel` before asking the view model to page from it.
    func refresh(scope newScope: HistoryScope) {
        guard !isRetired else { return }
        scope = newScope
        retireListWork()
        let generation = listGeneration
        let wantsPage = newScope == .server && isOnline()
        listOperationWentToViewModel = wantsPage

        publishListFlags(isLoading: true, isLoadingMore: false,
                         hasMore: newScope == .device ? false : listState.hasMore,
                         failure: nil)
        rowsTask = Task { @MainActor [weak self] in
            await self?.readCachedRows(generation: generation, ownsFlags: !wantsPage)
        }
        if wantsPage {
            isListMirrored = true
            viewModel.refresh()
        }
    }

    /// Ask for the page after the newest row on screen.
    ///
    /// Only a device that can reach its backend, and is looking at the backend's
    /// history, has a next page to ask for: the device's own list is one read long, and
    /// offline the rows on screen are the rows the device has. The request itself is the
    /// reused view model's, with the cursor it kept — which is why a failed page and its
    /// retry are the same request, and why a page that arrives after a retry appends to
    /// the rows on screen instead of starting the list over.
    ///
    /// Two further guards keep that cursor honest. A cache-only refresh never reached
    /// the view model, so its leftover cursor is not the page after the list the writer
    /// is looking at — paging from it would skip the page-one reopen that refresh
    /// started, and reconnecting uses Retry, which asks for that first page. A storage
    /// failure after a list request means the core already treated the page as success
    /// and advanced past a page the store never kept, so paging on would skip the
    /// refused page; Retry reopens from page one until that failure is cleared.
    ///
    /// A retired backend has no next page to ask for either, so this sends nothing once
    /// `isRetired` is set.
    ///
    func loadMore() {
        guard !isRetired, scope == .server, isOnline(),
              listOperationWentToViewModel,
              listState.failure?.code != "storage",
              listState.hasMore, !listState.isLoading, !listState.isLoadingMore
        else { return }
        isListMirrored = true
        listOperationWentToViewModel = true
        viewModel.loadMore()
    }

    /// Ask again for what the last list operation failed to deliver.
    ///
    /// Online in server scope this is the reused view model's own decision, with one
    /// correction: the view model's `retry()` pages from the cursor the last page *it*
    /// fetched, which is only the page the writer is waiting for when the operation they are
    /// on really went through the view model. A refresh the cache answered never did, so the
    /// cursor still in the view model is the one an earlier online session left behind — and
    /// asking it to page from there would skip the page the writer is asking for. So a retry
    /// of a cache-only refresh is a `refresh()`: page one, with no cursor, which is what that
    /// refresh was reaching for before the device lost its connection. The same `refresh()`
    /// is the retry of a storage failure after a list request: the core treated the refused
    /// page as success and advanced its cursor, so `retry()` would page from that new
    /// cursor and never ask for the page the store refused. In device scope, and
    /// offline, there is no request to repeat, so a retry re-reads the store and puts nothing
    /// on the wire — which is the right answer when what failed was a disk read, and the
    /// wrong thing to do to a device that cannot reach its backend.
    ///
    /// An offline retry of a *request* that failed re-reads the cached rows and leaves that
    /// request's cursor where the view model kept it, so the first retry after the device
    /// reconnects asks again for the page that failed rather than starting the list over.
    ///
    /// Nothing here retries by itself: a failed page, an offline refresh and a refused
    /// read all wait for the writer to ask again.
    func retry() {
        guard !isRetired else { return }
        if scope == .server, !isOnline(), listOperationWentToViewModel,
           let failure = listState.failure, failure.code != "storage" {
            // A failed request is still pending: re-read the cache and keep its cursor.
            retireListWork()
            let generation = listGeneration
            publishListFlags(isLoading: true, isLoadingMore: false,
                             hasMore: listState.hasMore, failure: failure)
            rowsTask = Task { @MainActor [weak self] in
                await self?.readCachedRows(generation: generation, ownsFlags: true)
            }
            return
        }
        if scope == .server, isOnline() {
            isListMirrored = true
            if listOperationWentToViewModel, listState.failure?.code != "storage" {
                viewModel.retry()
            } else {
                listOperationWentToViewModel = true
                viewModel.refresh()
            }
            return
        }
        refresh(scope: scope)
    }

    // MARK: - Selection

    /// Open the history entry for `cardID` on its card.
    ///
    /// A card is fetched only in server scope on a device that can reach its backend —
    /// the fetch is what shows the *current* revision of the entry the writer tapped, and
    /// its snapshot is cached on the way in. Everywhere else the card is read from the
    /// store: the device's own history opens the snapshot its lookup saved, and an
    /// offline writer keeps opening the newest revision they have.
    ///
    /// The selection being open is retired first, in both halves, so its result — success
    /// or failure — can no longer repaint. The reused view model guards its own fetch the
    /// same way, so a slow answer for a card the writer has already left cannot overwrite
    /// a faster answer for the card they chose next, and a card read from the store is
    /// checked against this type's own selection identity for the same reason.
    func select(cardID: UUID) {
        guard !isRetired else { return }
        retireSelection()
        let generation = cardGeneration
        publishCardState(.loading(cardID))
        if scope == .server, isOnline() {
            isCardMirrored = true
            viewModel.select(cardID: cardID)
            return
        }
        cardReadTask = Task { @MainActor [weak self] in
            await self?.readCachedCard(generation: generation, cardID: cardID)
        }
    }

    /// Step away from the open entry: the selection is retired, so the read or fetch it
    /// started can land nowhere, and the card state ends at `idle`.
    ///
    /// The rows are untouched — closing a card is a change of what the writer is looking
    /// at, not a deletion of what the device knows.
    func clearSelection() {
        guard !isRetired else { return }
        retireSelection()
        publishCardState(.idle)
    }

    /// Show a saved correction in place of the card it corrected.
    ///
    /// The editor's save has already PUT the full content and already written the
    /// snapshot; what the history surface still shows is the revision the entry was
    /// opened on. A matching *newer* card therefore replaces the visible one, and a card
    /// for another id — or one older than what is on screen — is left alone, because a
    /// late arrival may not move a card backwards (ADR 0001 item 9). Nothing is written
    /// here: the save made the change, and this only stops the open card from going stale.
    ///
    /// It works for a card read from the store as well as a fetched one, because the rule
    /// is read off the surface's own state rather than off the view model's.
    func applyCorrection(_ card: CardEnvelope) {
        guard !isRetired,
              case let .loaded(selectedID, shown) = cardState,
              selectedID == card.id,
              card.revision >= shown.revision
        else { return }
        publishCardState(.loaded(cardID: card.id, card: card))
    }

    // MARK: - Retirement

    /// Retire this coordinator along with the backend session it was built on.
    ///
    /// The writer has moved to another backend, so this surface is gone and everything still
    /// in flight on the old one is somebody else's news. Both operation identities go, exactly
    /// as a scope change retires one: the local reads are cancelled, both mirrors close, and
    /// the reused view model's card fetch is stopped with the selection. `isRetired` then
    /// refuses every operation the writer could still start, and the two cache callbacks
    /// refuse it before the store is touched. That last check is what the identities cannot
    /// do: `HistoryViewModel` offers no cancellation for a list operation, so the page it is
    /// still waiting on does arrive, lands in `cache(page:)`, and is dropped there rather than
    /// merged into the retired backend's store and republished over the new session's screen.
    ///
    /// Nothing here publishes, so the state the surface last read is the state it keeps —
    /// including a list still marked loading. The writer is looking at the new session's
    /// coordinator by the time this runs, and an old backend's last act has no business
    /// repainting it.
    ///
    private func retire() {
        guard !isRetired else { return }
        isRetired = true
        retireListWork()
        retireSelection()
    }

    /// Retire the current list operation: cancel the local read, take its identity away,
    /// and close the mirror on the reused view model's list states.
    ///
    /// The mirror closes as part of retirement rather than around it, which is what makes
    /// "a retired operation cannot repaint" true for the state it reports on its way out
    /// too. The request itself is left running: `HistoryViewModel` has no separate cancel
    /// for a list operation, and a page the backend already accepted is worth caching
    /// whatever the writer has opened in the meantime — as long as the session it belongs to
    /// is still live, which is the case `retire()` ends and the check inside `cache(page:)`
    /// then enforces.
    ///
    /// A merge complaint recorded for that retired request goes with it: the writer has moved
    /// on to a new operation, and a page the new one never asked for is not its news.
    private func retireListWork() {
        isListMirrored = false
        rowsTask?.cancel()
        rowsTask = nil
        listGeneration += 1
        pendingMergeFailure = nil
    }

    /// Retire the open selection in both halves: the local read is cancelled and its
    /// identity taken away, the mirror on the view model's card states is closed, and the
    /// view model is told to stop its own fetch so a superseded answer can neither land on
    /// the screen nor be mistaken for the new selection's.
    private func retireSelection() {
        isCardMirrored = false
        cardGeneration += 1
        cardReadTask?.cancel()
        cardReadTask = nil
        viewModel.clearSelection()
    }

    // MARK: - Store reads

    /// Read the rows this scope shows, and land them if this read is still the read the
    /// current operation is waiting for.
    ///
    /// The generation guard is checked again after the `await`: a read that comes back
    /// after the writer switched scope, retried or paged lands nowhere, so it can neither
    /// replace a newer list nor clear a loading flag a newer operation set.
    ///
    /// - Parameter ownsFlags: whether this read is the whole operation, which is true
    ///   exactly when no request was asked for. A read that only primes the screen for a
    ///   request leaves its loading flag to whoever started the request; it still publishes
    ///   the rows it found, and it still reports a read the store refused, because a disk
    ///   the device cannot read is worth telling the writer about whether or not a page is
    ///   on its way.
    ///
    /// A server read carries the store epoch it started under as well as the generation. The
    /// read is submitted before the page a live refresh asks for, but the store answers on its
    /// own executor and the rows are published from a later hop back onto the main actor, so
    /// the page can be merged and published first. What this read holds is then the store's
    /// rows from *before* that merge, so it lands only while nothing has published a newer
    /// snapshot — otherwise a successful page would be shown as the list it replaced.
    private func readCachedRows(generation: Int, ownsFlags: Bool) async {
        let epoch = serverRowsEpoch
        do {
            if scope == .device {
                // Newest first for display; the store's order is the order the
                // submissions happened in.
                let entries = try await store.deviceHistory()
                guard listGeneration == generation, !Task.isCancelled else { return }
                deviceRows = Array(entries.reversed())
            } else {
                let items = try await store.serverHistory()
                guard listGeneration == generation, !Task.isCancelled else { return }
                // Only the rows are guarded by the epoch, never the flags: a read that
                // primed a request still owns nothing, and a read that owns the operation
                // still has to end it, whichever rows are on screen.
                if epoch == serverRowsEpoch { serverRows = items }
            }
        } catch {
            guard listGeneration == generation, !Task.isCancelled else { return }
            listState = stateWithFlags(failure: Self.storageFailure)
            if ownsFlags { finishLocalRead(offlineVerdict: false) }
            return
        }
        guard listGeneration == generation, !Task.isCancelled else { return }
        if ownsFlags {
            // Server scope and no request means the writer asked to reopen the backend's
            // history and the device could not put the request on the wire: the cached
            // rows are on screen, and the failure says why there is no newer page.
            finishLocalRead(offlineVerdict: scope == .server)
        } else {
            republishList()
        }
    }

    /// Read the snapshot of `cardID` this scope has, and land it — or the reason there is
    /// nothing to show — unless the writer has moved on.
    private func readCachedCard(generation: Int, cardID: UUID) async {
        let snapshot: CardEnvelope?
        do {
            snapshot = try await store.card(id: cardID)
        } catch {
            guard cardGeneration == generation, !Task.isCancelled else { return }
            publishCardState(.failed(cardID: cardID, failure: Self.storageFailure))
            return
        }
        guard cardGeneration == generation, !Task.isCancelled else { return }
        if let snapshot {
            publishCardState(.loaded(cardID: cardID, card: snapshot))
        } else {
            // The row is here and its card is not: this device has never cached it, and
            // reaching the backend again is the only way to get it.
            publishCardState(.failed(cardID: cardID, failure: Self.notCachedFailure))
        }
    }

    // MARK: - What the client accepted

    /// Cache one page the backend accepted, then put this backend's cached rows on screen.
    ///
    /// The page is merged as it arrived — every field, including the decimal id and the
    /// cursor the next page is asked for — and the rows the surface shows are read back out
    /// of the store afterwards rather than reconstructed from the page, so the list is the
    /// device's own content: idempotent by the ids the server gave, ordered numerically,
    /// and holding every row the device has ever cached for this backend rather than only
    /// the last page.
    ///
    /// A merge the store refused leaves the display showing what the store last reported:
    /// the page was not stored, so it is not shown, and nothing here invents a row from a
    /// response the device could not keep. The refusal is still reported — as the storage
    /// failure it is, once the request that brought the page reports (see
    /// `takeMergeFailure`) — because a page the device could not keep is a page it will be
    /// asked for again, and silence would leave the writer with a list that quietly stopped
    /// growing.
    ///
    /// The read-back that follows the merge is held to the same rule, and it is the read that
    /// fails more often in practice: when it does, the page *is* stored, so the request that
    /// brought it has no failure of its own to report while the rows the surface can name are
    /// the ones the store last reported. Recording the same storage failure here is what keeps
    /// the two honest — the writer is told the list did not move, `loadMore()` refuses to page
    /// past that failure, and `retry()` reopens from page one, where the rows the store kept
    /// are read back out. Silencing it would leave the writer at what looks like the end of a
    /// history the device had merely failed to re-read.
    ///
    /// A page from a retired backend is dropped before any of it: `retire()` has said this
    /// surface no longer keeps or shows that session's data, and the store it would write is
    /// that session's store.
    ///
    private func cache(page: HistoryPage) async {
        guard !isRetired else { return }
        do {
            try await store.mergeServerHistory(page)
            pendingMergeFailure = nil
        } catch {
            pendingMergeFailure = Self.storageFailure
        }
        guard !isRetired else { return }
        do {
            let items = try await store.serverHistory()
            guard !isRetired else { return }
            // These are the store's rows as of now, published as a snapshot with its own
            // epoch: a priming read that started before this merge carries an older answer,
            // and the epoch is what keeps it from landing on top of it.
            serverRowsEpoch += 1
            serverRows = items
        } catch {
            pendingMergeFailure = Self.storageFailure
            return
        }
        republishList()
    }

    /// Cache the card the backend just delivered, and answer with the revision the surface
    /// should show: the store's newest for this id, which is the same answer a cached
    /// entry opens on.
    ///
    /// `CardStore` guards the write, so an arriving revision that loses to a cached one is
    /// a write that changes nothing. Following the store's answer on the way out is what
    /// keeps the open card and the snapshot beside it from disagreeing — the display rule
    /// is the storage rule — and it is what makes two history rows that name one card
    /// return the same newest revision whichever one the writer opens.
    ///
    /// A card from a retired backend is answered with what the wire brought and written
    /// nowhere: `retire()` has said this surface no longer keeps that session's data, and the
    /// state the fetch would have painted into is closed with it.
    ///
    private func cache(snapshot fetched: FetchedCard) async -> CardEnvelope {
        guard !isRetired else { return fetched.card }
        do {
            try await store.upsert(fetched.card)
        } catch {
            // The store kept what it keeps: an older revision losing to a newer one, or a
            // card this scope already caches under another source phrase. The read below
            // answers for both.
        }
        guard !isRetired else { return fetched.card }
        do {
            if let cached = try await store.card(id: fetched.card.id) { return cached }
        } catch {
            // A cache that cannot be read is no reason to hide the card that just arrived.
        }
        return fetched.card
    }

    // MARK: - State plumbing

    /// Project one list state the reused view model reported onto the screen.
    ///
    /// Only reached while the mirror is open, which is only ever while a request this
    /// coordinator started may still land, so a state arriving here always belongs to the
    /// operation the writer is waiting for — the view model retires its own generation
    /// first, exactly as this type retires its own.
    ///
    /// A report says nothing about the cache, so a merge this coordinator refused while the
    /// request was still open is added here: the request that page came in on *succeeded*, so
    /// its own state has no failure to explain why the rows did not change.
    private func absorbListState(_ state: HistoryListState) {
        guard isListMirrored else { return }
        var next = state
        next.items = displayedRows
        let mergeFailure = takeMergeFailure()
        next.failure = state.failure ?? mergeFailure
        listState = next
        if scope == .server, next.failure?.code == "unauthorized" {
            Task { @MainActor [weak self] in
                self?.open(signedIn: false)
            }
        }
    }

    /// Take the merge failure recorded since the last list report, if there is one.
    ///
    /// It is taken rather than kept because the report it waited for has now arrived: the
    /// page is either stored or it is not, and saying it twice would keep a finished
    /// complaint on screen after a later page had been cached. A request that failed for its
    /// own reason keeps that reason — the wire's failure is the one the writer needs.
    private func takeMergeFailure() -> LookupFailure? {
        defer { pendingMergeFailure = nil }
        return pendingMergeFailure
    }

    /// Project one card state the reused view model reported onto the screen.
    private func absorbCardState(_ state: HistoryCardState) {
        guard isCardMirrored else { return }
        publishCardState(state)
    }

    /// Publish one card state, and the card it puts on screen beside it.
    ///
    /// `selectedCard` is the card of the selection the surface is on: the loaded card, or
    /// nothing as soon as the state names a different card than the one being shown. So a
    /// new selection clears the previous card rather than leaving it up under a spinner
    /// for something else, and reopening the list — which never touches the selection —
    /// leaves the open card on screen.
    private func publishCardState(_ state: HistoryCardState) {
        cardState = state
        switch state {
        case .idle:
            selectedCard = nil
        case .loading(let cardID), .failed(let cardID, _):
            selectedCard = selectedCard?.id == cardID ? selectedCard : nil
        case .loaded(_, let card):
            selectedCard = card
        }
    }

    /// Republish the current list state with the rows the surface is showing.
    private func republishList() {
        listState = stateWithFlags(failure: listState.failure)
    }

    /// The current list state with new flags, and the rows on screen filled in.
    private func publishListFlags(isLoading: Bool, isLoadingMore: Bool,
                                  hasMore: Bool, failure: LookupFailure?) {
        var next = listState
        next.isLoading = isLoading
        next.isLoadingMore = isLoadingMore
        next.hasMore = hasMore
        next.failure = failure
        next.items = displayedRows
        listState = next
    }

    /// A list state with the loading flags cleared, the rows on screen filled in, and the
    /// failure left as it is unless this read is what ended the operation.
    private func finishLocalRead(offlineVerdict: Bool) {
        var next = listState
        next.isLoading = false
        next.isLoadingMore = false
        next.items = displayedRows
        if offlineVerdict { next.failure = Self.offlineFailure }
        listState = next
    }

    /// The current flags with the rows on screen — the one place that decides what
    /// `items` means, which is the rows the writer is looking at in the scope they are in.
    private func stateWithFlags(failure: LookupFailure?) -> HistoryListState {
        var next = listState
        next.items = displayedRows
        if let failure { next.failure = failure }
        return next
    }

    /// The rows the surface shows for the scope it is showing.
    private var displayedRows: [HistoryItem] {
        scope == .server ? serverRows : []
    }

    // MARK: - Failures this type classifies

    /// The failure of a server-scope refresh the device could not put a request on the
    /// wire for. The cached rows are on screen beside it, and reconnecting is what makes
    /// the next page reachable — the same words the shared client uses for the same
    /// situation.
    private static let offlineFailure = LookupFailure(
        code: "offline",
        message: "You appear to be offline. Reconnect, then try again.",
        retryable: true
    )

    /// The failure of a store operation this device refused — a read the process
    /// cannot complete, or a merge or snapshot the store would not keep. Retrying is
    /// a real option; the writer's history is still on screen while they do.
    private static let storageFailure = LookupFailure(
        code: "storage",
        message: "This device's saved history could not be read or saved. Try again.",
        retryable: true
    )

    /// The failure of an entry whose card this device has never cached. The row is here
    /// and its card is not, and reaching the backend again is what would fetch it.
    private static let notCachedFailure = LookupFailure(
        code: "not_cached",
        message: "This card is not saved on this device. Reconnect, then try again.",
        retryable: true
    )
}
