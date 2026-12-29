import SwiftUI
import PhraseMatchCore

/// The history list screen (GH-121, GH-294): the rows the device has, and the
/// list half of the surface's state. The screen shows the device's own
/// submissions only — the iOS app has no sign-in, so the server's history
/// belongs to no one here.
///
/// The screen renders `HistoryCoordinator` and decides nothing: opening the
/// history is `refresh(scope: .device)` — the only scope this screen ever
/// asks for, while the coordinator keeps its server scope for a later
/// sign-in — a row tap is `select(cardID:)`, and Retry and Load more are
/// `retry()` and `loadMore()`, each of which the coordinator itself refuses
/// when the operation behind it does not permit it.
///
/// Rows carry the original phrase as the writer typed or the backend recorded
/// it, and the lookup time in the device's locale (AC2); the row's identity is
/// the history row's own — the store's entry id for a device submission, the
/// decimal id the server sent for a cached server row — while the selection a
/// row opens is always the *card's* UUID, so two spellings that point at one
/// card are two rows and one selection. The list's failure and the selection's
/// failure are separate elements with separate identities: a failed list says
/// nothing about the open card, and a failed card leaves the list's own state —
/// message, rows and Retry — exactly where it was (AC4).
///
/// The cached caption says the rows on screen are this device's own saved
/// copy — which is all the device scope ever holds. The coordinator keeps a
/// server scope for a later sign-in, and its caption rule for that scope
/// (the cache's copy beside a failed fetch) stays with it.
struct HistoryView: View {
    let coordinator: HistoryCoordinator
    let targets: TargetVisibility

    /// Whether the writer is signed in, read when the history first opens.
    let isSignedIn: @MainActor () -> Bool

    /// Where a completed card's editor action goes, carried for the route's
    /// edit action: the list itself never edits, and `HistoryCardView` — the
    /// route a selection opens — is the screen that offers the action.
    let onEdit: (UUID) -> Void

    /// Whether the list has been refreshed since this screen was built. Opening
    /// the history asks for the current collection once; coming back from a card
    /// is not opening the history, and refreshing again there would drop the
    /// paging cursor and retry a list failure the writer never asked to retry.
    @State private var hasOpened = false

    init(coordinator: HistoryCoordinator,
         targets: TargetVisibility,
         onEdit: @escaping (UUID) -> Void,
         isSignedIn: @escaping @MainActor () -> Bool = { false }) {
        self.coordinator = coordinator
        self.targets = targets
        self.onEdit = onEdit
        self.isSignedIn = isSignedIn
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            cachedIndicator
            // The rows are unbounded — the device keeps its history — so the
            // list scrolls and its failure, Retry and Load more stay reachable
            // past the screen height. The cached caption stays pinned above it.
            ScrollView {
                listContent
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("history.list")
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .padding()
        .navigationTitle(LocalizedStringResource("history.title").resolved)
        .onAppear {
            guard !hasOpened else { return }
            hasOpened = true
            coordinator.open(signedIn: isSignedIn())
        }
    }

    // MARK: - The cached / offline caption

    /// The caption saying the rows on screen are this device's saved copy, or
    /// nil when a fresh page is what the screen holds. Device scope always
    /// carries it — its rows are the device's own record, never a page — and
    /// server scope carries it whenever the list's last operation reported the
    /// device offline and the rows shown are the cache's.
    @ViewBuilder
    private var cachedIndicator: some View {
        if let label = cachedIndicatorLabel {
            Text(label)
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("history.cached")
        }
    }

    private var cachedIndicatorLabel: String? {
        if coordinator.scope == .device {
            return LocalizedStringResource("cached.savedOnDevice").resolved
        }
        if coordinator.listState.failure?.code == "offline" {
            return LocalizedStringResource("cached.serverUnreachable").resolved
        }
        return nil
    }

    // MARK: - The list

    /// The rows of the scope on screen, with the list half of the state around
    /// them: the loading indicator, the empty state, the list's failure with
    /// its Retry, and Load more while the coordinator says another page is
    /// coming.
    @ViewBuilder
    private var listContent: some View {
        let state = coordinator.listState
        let rowsAreEmpty = coordinator.scope == .device
            ? coordinator.deviceRows.isEmpty
            : state.items.isEmpty
        VStack(alignment: .leading, spacing: 8) {
            if state.isLoading {
                HStack(spacing: 8) {
                    // The visible text beside the indicator carries the wording
                    // (GH-72), so the spinner itself is hidden from VoiceOver:
                    // naming it the same string would announce it twice.
                    ProgressView()
                        .accessibilityHidden(true)
                    Text(LocalizedStringResource("common.loading").resolved)
                        .font(.callout)
                        .foregroundStyle(.secondary)
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("history.loading")
            }

            rows

            if rowsAreEmpty && !state.isLoading && state.failure == nil {
                Text(LocalizedStringResource("history.empty").resolved)
                    .font(.callout)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("history.empty")
            }

            listFailure(state)

            if coordinator.scope == .server, state.hasMore,
               !state.isLoading, !state.isLoadingMore {
                // The hit area is the frame *inside* the label (GH-72, AC4):
                // SwiftUI hit-tests a button's label, so a frame outside the
                // Button would leave the extra space untappable.
                Button(action: { coordinator.loadMore() }) {
                    Text(LocalizedStringResource("history.loadMore").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityIdentifier("history.loadMore")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    /// One list per scope, in the coordinator's own row types: the device's
    /// submissions newest first, or the cached server rows. The row's identity
    /// is the history row's own id; what a row *opens* is the card's UUID.
    @ViewBuilder
    private var rows: some View {
        if coordinator.scope == .device {
            ForEach(coordinator.deviceRows) { entry in
                if let cardID = entry.cardID, entry.outcome == "completed" {
                    historyRow(id: entry.id.uuidString,
                               phrase: entry.phrase,
                               lookedUpAt: entry.completedAt) {
                        coordinator.select(cardID: cardID)
                    }
                } else {
                    failedHistoryRow(id: entry.id.uuidString,
                                     phrase: entry.phrase,
                                     lookedUpAt: entry.completedAt,
                                     outcome: entry.outcome)
                }
            }
        } else {
            ForEach(coordinator.listState.items, id: \.id) { item in
                if let cardID = item.cardId {
                    historyRow(id: item.id,
                               phrase: item.phrase,
                               lookedUpAt: item.lookedUpAt) {
                        coordinator.select(cardID: cardID)
                    }
                } else {
                    failedHistoryRow(id: item.id,
                                     phrase: item.phrase,
                                     lookedUpAt: item.lookedUpAt,
                                     outcome: item.outcome)
                }
            }
        }
    }

    /// A failed row: the phrase, the lookup time, and the localized
    /// failure line. It is not tappable — there is no card to open.
    private func failedHistoryRow(id: String, phrase: String, lookedUpAt: Date,
                                 outcome: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(phrase)
                .font(.body)
                .accessibilityIdentifier("history.row.phrase.\(id)")
            Text(lookedUpAt.formatted(date: .abbreviated, time: .shortened))
                .font(.caption)
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("history.row.time.\(id)")
            Text(String(format: LocalizedStringResource("history.failed").resolved,
                        outcome))
                .font(.caption)
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("history.row.failed.\(id)")
        }
        .frame(minWidth: 44, maxWidth: .infinity, minHeight: 44, alignment: .leading)
        .contentShape(Rectangle())
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("history.row.\(id)")
    }

    /// One history row: the original phrase and the lookup time, and the tap
    /// that selects the entry's card. The container is the accessibility
    /// element carrying the row's identity, so a UI test can name the row
    /// itself while its phrase and time stay individually visible.
    private func historyRow(id: String, phrase: String, lookedUpAt: Date,
                            action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 2) {
                Text(phrase)
                    .font(.body)
                    .accessibilityIdentifier("history.row.phrase.\(id)")
                Text(lookedUpAt.formatted(date: .abbreviated, time: .shortened))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("history.row.time.\(id)")
            }
            .frame(minWidth: 44, maxWidth: .infinity, minHeight: 44, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .contain)
        // The row is a button whose accessible name is its visible content —
        // the phrase and the lookup time (GH-72, AC1).
        .accessibilityIdentifier("history.row.\(id)")
    }

    /// The list's failure: its own message element and, when the failure is
    /// retryable, its own Retry. This element exists and disappears with
    /// `listState.failure` alone — a selection's failure has its own state on
    /// the card's route and never touches it (AC4).
    @ViewBuilder
    private func listFailure(_ state: HistoryListState) -> some View {
        if let failure = state.failure {
            Text(LocalizedFailure.message(for: failure).resolved)
                .font(.callout)
                .foregroundStyle(.red)
                .accessibilityIdentifier("history.list.failure")
            if failure.retryable {
                // The hit area is the frame *inside* the label (GH-72, AC4):
                // SwiftUI hit-tests a button's label, so a frame outside the
                // Button would leave the extra space untappable.
                Button(action: { coordinator.retry() }) {
                    Text(LocalizedStringResource("common.retry").resolved)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityIdentifier("history.list.retry")
            }
        }
    }
}
