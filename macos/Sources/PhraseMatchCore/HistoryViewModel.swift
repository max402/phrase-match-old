import Foundation

/// The slice of the typed client (T-011) the history view model consumes:
/// the history page and the card-fetch calls.
///
/// `PhraseMatchClient` conforms; tests supply a gated fake so page delivery,
/// selection supersession, and failure paths are controlled call by call.
public protocol HistoryClient: Sendable {
    /// One page of lookup history. `before` is the exclusive decimal-string
    /// cursor from the previous page's `nextBefore` (plan §4); nil requests
    /// the newest page.
    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage
    /// The card a history item links to, with its strong ETag.
    func fetchCard(id: UUID) async throws -> FetchedCard
}

extension PhraseMatchClient: HistoryClient {}

/// The list half of the history surface's state.
///
/// A value type so the view layer can diff and the tests can assert whole
/// states. `items` keeps the server's order — newest first, repeats
/// included (plan §3: every successful submission creates one entry) — and
/// `hasMore` mirrors the contract's `nextBefore != null`. A failed *later*
/// page keeps the loaded rows and records the failure in `failure`, so the
/// view can offer a retry that re-requests the same cursor without
/// duplicating rows.
public struct HistoryListState: Equatable, Sendable {
    /// The first-page refresh is in flight (reopening the history).
    public var isLoading: Bool = false
    /// The loaded rows, newest first, in server order.
    public var items: [HistoryItem] = []
    /// Whether `nextBefore` still offers another page.
    public var hasMore: Bool = false
    /// A later-page fetch is in flight (Load more).
    public var isLoadingMore: Bool = false
    /// The most recent failure: a first-page refresh failure (with the rows
    /// it failed to replace, possibly empty) or a Load more failure (rows
    /// retained). nil when the last operation succeeded.
    public var failure: LookupFailure? = nil

    public init() {}
}

/// The selection half of the history surface's state: the card of the
/// currently selected history item, fetched by ID so it always shows the
/// *current* revision (T-013 acceptance). A stale selection — one whose
/// fetch is still in flight when a newer selection arrives — cannot
/// repaint these states: the view model guards every update with the
/// selection identity, mirroring `LookupViewModel`'s lookup identity.
public enum HistoryCardState: Equatable, Sendable {
    /// No item selected.
    case idle
    /// The card for `cardID` is being fetched.
    case loading(UUID)
    /// The current card of the selected item arrived.
    case loaded(cardID: UUID, card: CardEnvelope)
    /// The card fetch failed for the selected item.
    case failed(cardID: UUID, failure: LookupFailure)
}

/// Drives the Mac lookup-history surface (T-013): pages through completed
/// submissions and reopens their current cards.
///
/// Semantics required by the task and plan §3–§4:
/// - `refresh()` reloads the first page; the view calls it whenever the
///   history is reopened, so the list is never stale. A refresh replaces
///   the rows on success and keeps the old rows plus a typed failure on
///   error.
/// - `loadMore()` pages with the decimal-string `nextBefore` cursor
///   (architect notes, T-011 review: server order preserved, bigint
///   precision kept) and stops when the server returns `nextBefore: null`.
///   A failed page appends nothing, so retrying re-requests the same
///   cursor without duplicating rows.
/// - `select(cardID:)` fetches the card by ID and shows its current
///   revision; a superseded selection's success *and* failure are ignored.
@MainActor
public final class HistoryViewModel {
    /// The list state, mirrored by `onListStateChange` for the view layer.
    public private(set) var listState = HistoryListState()

    /// Called synchronously on the main actor after every list-state change.
    public var onListStateChange: ((HistoryListState) -> Void)?

    /// The selection state, mirrored by `onCardStateChange`.
    public private(set) var cardState: HistoryCardState = .idle

    /// Called synchronously on the main actor after every card-state change.
    public var onCardStateChange: ((HistoryCardState) -> Void)?

    private let client: (any HistoryClient)?

    private var listTask: Task<Void, Never>?
    /// Bumped by every list operation; a task whose generation no longer
    /// matches (superseded by a newer refresh or load-more) cannot repaint.
    private var listGeneration = 0
    /// The exclusive `before` cursor for the next page, from the last
    /// successful page's `nextBefore`; nil at the first page and at the end
    /// of history.
    private var nextBeforeCursor: String?

    private var cardTask: Task<Void, Never>?
    /// The identity of the selection whose result may still repaint state.
    private var activeSelectionID: Int?
    private var nextSelectionID = 0

    /// Test seam: the in-flight list task, so tests can await its exit
    /// instead of guessing when a refresh or load-more has finished.
    var runningListTask: Task<Void, Never>? { listTask }

    /// Test seam: the in-flight card task, so tests can await the
    /// selection's exit and assert that a stale result cannot repaint.
    var runningCardTask: Task<Void, Never>? { cardTask }

    /// Create the view model.
    ///
    /// - Parameter client: the history/card client; nil (an invalid
    ///   `PHRASEMATCH_BASE_URL` override) makes every operation fail with a
    ///   configuration error instead of the surface crashing.
    public init(client: (any HistoryClient)? = nil) {
        self.client = client
    }

    // MARK: - List operations

    /// Reload the first page: called whenever the history surface is
    /// reopened. Any in-flight list operation is superseded — its result,
    /// success or failure, can no longer repaint. Rows already loaded are
    /// kept until the fresh page arrives, and cleared of the stale cursor
    /// so a concurrent retry cannot page from the old position.
    public func refresh() {
        listGeneration += 1
        let generation = listGeneration
        listTask?.cancel()
        nextBeforeCursor = nil
        var next = listState
        next.isLoading = true
        next.isLoadingMore = false
        next.failure = nil
        setListState(next)
        listTask = Task { [weak self] in
            await self?.runRefresh(generation: generation)
        }
    }

    /// Fetch the page after the current one with the `nextBefore` cursor.
    /// A no-op while a list operation is in flight, at the end of history,
    /// or when no cursor is known. Retrying after a failed page re-requests
    /// the same cursor: the failed page appended nothing, so the rows are
    /// not duplicated.
    public func loadMore() {
        guard !listState.isLoading,
              !listState.isLoadingMore,
              listState.hasMore,
              let cursor = nextBeforeCursor
        else { return }
        listGeneration += 1
        let generation = listGeneration
        listTask?.cancel()
        var next = listState
        next.isLoadingMore = true
        next.failure = nil
        setListState(next)
        listTask = Task { [weak self] in
            await self?.runLoadMore(generation: generation, cursor: cursor)
        }
    }

    /// Drop everything the list is showing — for example when the account
    /// changes and the source of history switches: cancel the in-flight
    /// list task, bump the generation so its result cannot repaint, drop
    /// the cursor, publish an empty list state, and clear the selection.
    public func reset() {
        listGeneration += 1
        listTask?.cancel()
        nextBeforeCursor = nil
        setListState(HistoryListState())
        clearSelection()
    }

    /// Retry the most recent failed operation: the first page when no
    /// cursor is known (a refresh failed, or its rows are empty), the next
    /// page otherwise. Exposed so the view's Retry control and the tests
    /// share one decision.
    public func retry() {
        if nextBeforeCursor == nil {
            refresh()
        } else {
            loadMore()
        }
    }

    private func runRefresh(generation: Int) async {
        guard let client else {
            applyListFailure(generation: generation, notConfigured: true)
            return
        }
        do {
            let page = try await client.fetchHistory(limit: nil, before: nil)
            guard listGeneration == generation, !Task.isCancelled else { return }
            nextBeforeCursor = page.nextBefore
            var next = HistoryListState()
            next.items = page.items
            next.hasMore = page.nextBefore != nil
            setListState(next)
        } catch {
            guard listGeneration == generation, !Task.isCancelled else { return }
            applyListFailure(generation: generation, notConfigured: false, error: error)
        }
    }

    private func runLoadMore(generation: Int, cursor: String) async {
        guard let client else {
            applyListFailure(generation: generation, notConfigured: true)
            return
        }
        do {
            let page = try await client.fetchHistory(limit: nil, before: cursor)
            guard listGeneration == generation, !Task.isCancelled else { return }
            var next = listState
            // Defensive dedupe by ID: the exclusive cursor already prevents
            // overlap, and a retry must never show the same row twice.
            var knownIDs = Set(next.items.map(\.id))
            for item in page.items where !knownIDs.contains(item.id) {
                knownIDs.insert(item.id)
                next.items.append(item)
            }
            nextBeforeCursor = page.nextBefore
            next.hasMore = page.nextBefore != nil
            next.isLoadingMore = false
            next.failure = nil
            setListState(next)
        } catch {
            guard listGeneration == generation, !Task.isCancelled else { return }
            // Rows are retained: the failure is shown over the existing
            // list, and a retry re-requests `cursor` (unchanged) exactly
            // once.
            applyListFailure(generation: generation, notConfigured: false, error: error)
        }
    }

    private func applyListFailure(generation: Int,
                                  notConfigured: Bool,
                                  error: (any Error)? = nil) {
        guard listGeneration == generation, !Task.isCancelled else { return }
        var next = listState
        next.isLoading = false
        next.isLoadingMore = false
        next.failure = notConfigured
            ? Self.notConfiguredFailure()
            : Self.failure(from: error!)
        setListState(next)
    }

    // MARK: - Selection

    /// Fetch and show the current card of the history item with `cardID`.
    /// A newer selection supersedes this one: the superseded fetch's
    /// success *and* failure are ignored (identity guard), so a slow card
    /// cannot overwrite a faster, more recent selection.
    public func select(cardID: UUID) {
        nextSelectionID += 1
        let id = nextSelectionID
        activeSelectionID = id
        cardTask?.cancel()
        setCardState(.loading(cardID))
        cardTask = Task { [weak self] in
            await self?.runSelect(selectionID: id, cardID: cardID)
        }
    }

    /// Step away from the current selection (the card page's back control):
    /// cancel the in-flight fetch and reset the selection to `idle`. The
    /// cancelled fetch's result — success or failure — can no longer
    /// repaint, because its identity is retired with the cancel.
    public func clearSelection() {
        cardTask?.cancel()
        activeSelectionID = nil
        setCardState(.idle)
    }

    /// Apply a saved correction to the open history card (T-014 review
    /// round 1 MUST_FIX 1): when the card page currently shows the
    /// corrected card, replace it with the saved revision, so the open
    /// history card is not left stale and reopening the entry later shows
    /// the corrected text. Another selection — or no selection — is left
    /// untouched.
    public func applyCorrection(_ card: CardEnvelope) {
        guard case .loaded(let cardID, _) = cardState, cardID == card.id
        else { return }
        setCardState(.loaded(cardID: cardID, card: card))
    }

    private func runSelect(selectionID: Int, cardID: UUID) async {
        guard let client else {
            applySelectFailure(selectionID, notConfigured: true, cardID: cardID)
            return
        }
        do {
            let fetched = try await client.fetchCard(id: cardID)
            guard activeSelectionID == selectionID, !Task.isCancelled else { return }
            setCardState(.loaded(cardID: cardID, card: fetched.card))
        } catch {
            guard activeSelectionID == selectionID, !Task.isCancelled else { return }
            applySelectFailure(selectionID, notConfigured: false,
                               cardID: cardID, error: error)
        }
    }

    private func applySelectFailure(_ selectionID: Int,
                                    notConfigured: Bool,
                                    cardID: UUID,
                                    error: (any Error)? = nil) {
        guard activeSelectionID == selectionID, !Task.isCancelled else { return }
        setCardState(.failed(
            cardID: cardID,
            failure: notConfigured
                ? Self.notConfiguredFailure()
                : Self.failure(from: error!)
        ))
    }

    // MARK: - State plumbing

    private func setListState(_ newState: HistoryListState) {
        listState = newState
        onListStateChange?(newState)
    }

    private func setCardState(_ newState: HistoryCardState) {
        cardState = newState
        onCardStateChange?(newState)
    }

    // MARK: - Failure mapping

    /// Map a thrown error onto a user-presentable failure, mirroring
    /// `LookupViewModel.failure(from:)` with history- and card-aware
    /// wording. Contract envelopes keep their `{code, message,
    /// retryable}`; transport-level failures get an understandable,
    /// retryable description (plan §4).
    static func failure(from error: any Error) -> LookupFailure {
        guard let clientError = error as? PhraseMatchClientError else {
            return LookupFailure(
                code: "history_failed",
                message: "The history could not be loaded. Try again.",
                retryable: true
            )
        }
        switch clientError {
        case .http(_, .some(let envelope)):
            return LookupFailure(
                code: envelope.code, message: envelope.message, retryable: envelope.retryable
            )
        case .timeout:
            return LookupFailure(
                code: "timeout",
                message: "The request took too long. Try again.",
                retryable: true
            )
        case .offline:
            // No connection on this device at all: the advice is about the
            // device, and retrying once the connection is back is the fix.
            return LookupFailure(
                code: "offline",
                message: "You appear to be offline. Reconnect, then try again.",
                retryable: true
            )
        case .unreachable:
            return LookupFailure(
                code: "unreachable",
                message: "Could not find the PhraseMatch backend at its address. "
                    + "Check the address, then try again.",
                retryable: true
            )
        case .transport:
            return LookupFailure(
                code: "transport",
                message: "Could not reach the PhraseMatch backend. "
                    + "Check that it is running, then try again.",
                retryable: true
            )
        case .invalidResponse:
            return LookupFailure(
                code: "invalid_response",
                message: "The backend sent an unreadable response.",
                retryable: false
            )
        case .http:
            return LookupFailure(
                code: "http_error",
                message: "The backend rejected the request.",
                retryable: true
            )
        default:
            return LookupFailure(
                code: "history_failed",
                message: "The history could not be loaded. Try again.",
                retryable: true
            )
        }
    }

    private static func notConfiguredFailure() -> LookupFailure {
        LookupFailure(
            code: "not_configured",
            message: "The PhraseMatch backend URL is not a valid loopback URL. "
                + "Check PHRASEMATCH_BASE_URL.",
            retryable: false
        )
    }
}