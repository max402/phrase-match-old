import AppKit
import PhraseMatchCore

/// The history surface: a page of completed submissions (newest first,
/// repeats included) that the writer can page through with **Load more**,
/// and a card page that reopens the selected item's *current* card through
/// the T-012 result view (T-013).
///
/// Built with AppKit rather than SwiftUI so the app target compiles with
/// Command Line Tools alone (CLT ships no SwiftUI macro plugin). The view
/// only mirrors `HistoryViewModel` state: row clicks call
/// `select(cardID:)`, **Load more** calls `loadMore()`, and the Retry
/// controls call `retry()`. Each row shows the submitted phrase — kept as
/// submitted (plan §3) — and the lookup time formatted in the local locale
/// and time zone.
///
/// Two pages share the surface: the list page, and the card page shown
/// while a selection is loading, loaded, or failed. The card page can step
/// back to the list; the header's **Back** control returns to the lookup
/// via `onReturnToLookup`, routed by `RootView`.
///
/// Each page stacks a scroll viewport with a *footer* below it (review
/// round 1 MUST_FIX 1): the page status, Retry, and Load more controls
/// live in `listFooter`/`cardFooter` beneath the viewport, never sharing
/// its top edge, and the footers close each page's height chain so the
/// panel's height calculation includes them — a long card error and its
/// Retry stay fully visible and usable. Only the visible controls are
/// arranged subviews of a footer, so hidden ones add nothing to the
/// height. The wrapped status labels carry their own width cap at the
/// panel's content width, because a trailing constraint pinned to the
/// original container is deactivated when `syncFooter` moves a label
/// into the footer stack (review round 2 MUST_FIX 1).
@MainActor
final class HistoryView: NSView {
    /// Called by the header's Back control: `RootView` switches the panel
    /// back to the lookup page. Assigned by `RootView` right after its own
    /// `super.init`, because a closure capturing `self` cannot be formed
    /// before that call.
    var onReturnToLookup: (@MainActor () -> Void)?

    /// Called after every render so `RootView` can re-fit the panel, the
    /// same contract as the lookup result surface.
    var onResize: (@MainActor () -> Void)?

    private let historyViewModel: HistoryViewModel

    /// The rows currently rendered, indexed by the row's view tag; a row
    /// click resolves the selection's card ID from here.
    private var renderedItems: [HistoryItem] = []

    /// Localized date-and-time formatting for the row timestamps (plan §3:
    /// the stored UTC instant is displayed in the writer's locale).
    private let dateFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.dateStyle = .medium
        formatter.timeStyle = .short
        return formatter
    }()

    // MARK: - Header

    /// Returns to the lookup page (the task's "return path to lookup").
    /// Internal so the offscreen navigation tests (review round 1
    /// MUST_FIX 4) can activate it.
    let backButton: NSButton = {
        let button = NSButton(title: "← Back", target: nil, action: nil)
        button.bezelStyle = .inline
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    private let titleLabel: NSTextField = {
        let label = NSTextField(labelWithString: "History")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .bold)
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    // MARK: - List page

    /// The list page's container. Internal so the offscreen layout tests
    /// (review round 1 MUST_FIX 4) can assert which page is visible.
    let listContainer: NSView = {
        let view = NSView()
        view.translatesAutoresizingMaskIntoConstraints = false
        return view
    }()

    /// The list page's footer (review round 1 MUST_FIX 1): the page
    /// status, Retry, and Load more controls stacked *below* the scroll
    /// viewport. Its bottom edge closes the page's height chain, so the
    /// panel's height calculation includes the controls and they stay
    /// reachable instead of overlapping the rows. Only the visible
    /// controls are arranged subviews (`syncFooter`).
    private let listFooter: NSStackView = {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 6
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    /// The list's scrollable viewport; the row stack is its document view,
    /// laid out by constraints and capped like the result viewport.
    /// Internal for the offscreen layout tests (MUST_FIX 4).
    let listScrollView: NSScrollView = {
        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.drawsBackground = false
        scroll.borderType = .noBorder
        scroll.translatesAutoresizingMaskIntoConstraints = false
        return scroll
    }()

    /// The rows' stack, the viewport's document view. Internal for the
    /// offscreen layout tests (review round 1 MUST_FIX 4).
    let rowStack: NSStackView = {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 8
        stack.edgeInsets = NSEdgeInsets(top: 4, left: 0, bottom: 4, right: 0)
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    private var listViewportHeight: NSLayoutConstraint!

    /// Shown when the refreshed history contains no submissions.
    private let emptyLabel: NSTextField = {
        let label = NSTextField(labelWithString: "No lookups yet.")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.isHidden = true
        // The label's own width cap (installed in `init`) yields to the
        // footer width instead of the label's intrinsic width, so it can
        // never inflate the footer past the panel.
        label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// Shown while the first page is being (re)loaded.
    private let loadingLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Loading…")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The failure message for a failed page or an empty failed refresh.
    /// Internal for the offscreen layout tests (review round 1 MUST_FIX 4).
    let errorLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .systemRed
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.isHidden = true
        // Low compression resistance lets the label's own width cap (in
        // `init`) win over its single-line intrinsic width, so a long
        // failure wraps inside the footer instead of inflating the panel.
        label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// Retries the failed operation (first page or next page). Shown only
    /// when the failure is marked retryable (review round 1,
    /// nice-to-have). Internal for the offscreen layout tests.
    let retryButton: NSButton = {
        let button = NSButton(title: "Retry", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.isHidden = true
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// Pages past the loaded rows with the `nextBefore` cursor; hidden at
    /// the end of history and while a page is in flight. Internal for the
    /// offscreen layout tests (review round 1 MUST_FIX 4).
    let loadMoreButton: NSButton = {
        let button = NSButton(title: "Load more", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.isHidden = true
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    // MARK: - Card page

    /// The card page's container. Internal so the offscreen navigation
    /// tests (review round 1 MUST_FIX 4) can assert which page is
    /// visible.
    let cardContainer: NSView = {
        let view = NSView()
        view.isHidden = true
        view.translatesAutoresizingMaskIntoConstraints = false
        return view
    }()

    /// The card page's footer (review round 1 MUST_FIX 1): the loading
    /// label, the card-fetch error, and Retry, stacked *below* the card
    /// viewport. The footer closes the card page's height chain, so the
    /// error and its Retry are included in the panel's height
    /// calculation and a long error stays fully visible and usable. Only
    /// the visible controls are arranged subviews (`syncFooter`).
    private let cardFooter: NSStackView = {
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 6
        stack.translatesAutoresizingMaskIntoConstraints = false
        return stack
    }()

    /// Steps back from the card to the list without leaving the history.
    private let cardBackButton: NSButton = {
        let button = NSButton(title: "← History list", target: nil, action: nil)
        button.bezelStyle = .inline
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// The selected item's submitted phrase and lookup time, above the
    /// reopened card.
    private let cardHeaderLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .semibold)
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    private let cardLoadingLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Loading…")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The card-fetch failure message (the list stays behind the card page).
    /// Internal for the offscreen layout tests.
    let cardErrorLabel: NSTextField = {
        let label = NSTextField(wrappingLabelWithString: "")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .systemRed
        label.maximumNumberOfLines = 0
        label.lineBreakMode = .byWordWrapping
        label.isHidden = true
        // Low compression resistance lets the label's own width cap (in
        // `init`) win over its single-line intrinsic width, so a long
        // card failure wraps inside the footer instead of inflating the
        // panel (review round 2 MUST_FIX 1).
        label.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// Re-fetches the selected item's card. Shown only when the failure
    /// is marked retryable (review round 1, nice-to-have). Internal for
    /// the offscreen layout tests (review round 2 MUST_FIX 2).
    let cardRetryButton: NSButton = {
        let button = NSButton(title: "Retry", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.isHidden = true
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// The reopened card, rendered by the T-012 result view.
    let resultCardView = ResultCardView()

    /// The card viewport. Internal for the offscreen layout tests
    /// (review round 2 MUST_FIX 2), like `listScrollView`.
    let cardScrollView: NSScrollView = {
        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.drawsBackground = false
        scroll.borderType = .noBorder
        scroll.translatesAutoresizingMaskIntoConstraints = false
        return scroll
    }()

    private var cardViewportHeight: NSLayoutConstraint!

    /// The card ID the card page currently displays (or is loading), so
    /// the card page's Retry re-selects the same item.
    private var displayedCardID: UUID?

    // MARK: - Init

    init(historyViewModel: HistoryViewModel) {
        self.historyViewModel = historyViewModel
        super.init(frame: NSRect(x: 0, y: 0, width: 328, height: 200))
        translatesAutoresizingMaskIntoConstraints = false

        backButton.target = self
        backButton.action = #selector(backTapped)
        retryButton.target = self
        retryButton.action = #selector(retryTapped)
        loadMoreButton.target = self
        loadMoreButton.action = #selector(loadMoreTapped)
        cardBackButton.target = self
        cardBackButton.action = #selector(cardBackTapped)
        cardRetryButton.target = self
        cardRetryButton.action = #selector(cardRetryTapped)

        cardScrollView.documentView = resultCardView
        listScrollView.documentView = rowStack
        listViewportHeight = listScrollView.heightAnchor.constraint(equalToConstant: 0)
        listViewportHeight.priority = .defaultHigh
        cardViewportHeight = cardScrollView.heightAnchor.constraint(equalToConstant: 0)
        // The list page is the one visible at start, so its viewport
        // height is the one the panel must honor exactly; the hidden
        // card page's is demoted (see `showListPage`/`showCardPage`).
        cardViewportHeight.priority = .defaultLow

        addSubview(backButton)
        addSubview(titleLabel)
        addSubview(listContainer)
        listContainer.addSubview(listScrollView)
        listContainer.addSubview(listFooter)
        // The footer controls live in `listContainer` until the first
        // render moves the visible ones into `listFooter` (`syncFooter`);
        // the container is their common ancestor, so the wrap constraints
        // below stay valid across the moves.
        listContainer.addSubview(emptyLabel)
        listContainer.addSubview(loadingLabel)
        listContainer.addSubview(errorLabel)
        listContainer.addSubview(retryButton)
        listContainer.addSubview(loadMoreButton)
        addSubview(cardContainer)
        cardContainer.addSubview(cardBackButton)
        cardContainer.addSubview(cardHeaderLabel)
        cardContainer.addSubview(cardFooter)
        cardContainer.addSubview(cardLoadingLabel)
        cardContainer.addSubview(cardErrorLabel)
        cardContainer.addSubview(cardRetryButton)
        cardContainer.addSubview(cardScrollView)

        // Bound the wrapped labels at the panel's content width, like the
        // lookup result surface, so long phrases and card text wrap instead
        // of inflating the panel past its fixed width.
        let listWidth = rowStack.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        listWidth.priority = .defaultHigh
        let cardWidth = resultCardView.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        cardWidth.priority = .defaultHigh
        let headerWidth = cardHeaderLabel.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        headerWidth.priority = .defaultHigh

        // The footer status labels (review round 2 MUST_FIX 1) carry the
        // wrapping bound on *themselves*, not as a trailing constraint
        // pinned to their container: `syncFooter` moves the visible
        // controls between the page container and the footer stack, and
        // `addArrangedSubview` deactivates a trailing constraint that was
        // installed on the original container (verified with a read-only
        // AppKit probe). A width cap installed on the label survives
        // every move and does not depend on the footer's own constraint
        // chain, so the message stays wrapped at the footer width across
        // loading, failure, and retry.
        let emptyWidth = emptyLabel.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        emptyWidth.priority = .defaultHigh
        let errorWidth = errorLabel.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        errorWidth.priority = .defaultHigh
        let cardErrorWidth = cardErrorLabel.widthAnchor.constraint(
            lessThanOrEqualToConstant: RootView.contentWidth
        )
        cardErrorWidth.priority = .defaultHigh

        NSLayoutConstraint.activate([
            backButton.leadingAnchor.constraint(equalTo: leadingAnchor),
            backButton.topAnchor.constraint(equalTo: topAnchor),
            titleLabel.leadingAnchor.constraint(equalTo: backButton.trailingAnchor, constant: 8),
            titleLabel.centerYAnchor.constraint(equalTo: backButton.centerYAnchor),

            listContainer.leadingAnchor.constraint(equalTo: leadingAnchor),
            listContainer.trailingAnchor.constraint(equalTo: trailingAnchor),
            listContainer.topAnchor.constraint(equalTo: backButton.bottomAnchor, constant: 8),
            listContainer.bottomAnchor.constraint(equalTo: bottomAnchor),

            // The viewport is pinned to the page's top edge and sized by
            // its (priority-gated) height constraint; the footer's bottom
            // edge closes the page's height chain below it, so the panel's
            // height calculation includes the status, Retry, and Load more
            // controls (review round 1 MUST_FIX 1).
            listScrollView.leadingAnchor.constraint(equalTo: listContainer.leadingAnchor),
            listScrollView.trailingAnchor.constraint(equalTo: listContainer.trailingAnchor),
            listScrollView.topAnchor.constraint(equalTo: listContainer.topAnchor),
            listViewportHeight,
            rowStack.leadingAnchor.constraint(equalTo: listScrollView.contentView.leadingAnchor),
            rowStack.trailingAnchor.constraint(equalTo: listScrollView.contentView.trailingAnchor),
            rowStack.topAnchor.constraint(equalTo: listScrollView.contentView.topAnchor),
            listWidth,

            listFooter.leadingAnchor.constraint(equalTo: listContainer.leadingAnchor),
            listFooter.trailingAnchor.constraint(lessThanOrEqualTo: listContainer.trailingAnchor),
            listFooter.topAnchor.constraint(equalTo: listScrollView.bottomAnchor, constant: 4),
            listFooter.bottomAnchor.constraint(equalTo: listContainer.bottomAnchor),

            // The status labels wrap at the panel's content width via
            // caps installed on the labels themselves, which survive the
            // footer moves (see the comment above their creation).
            emptyWidth,
            errorWidth,

            cardContainer.leadingAnchor.constraint(equalTo: leadingAnchor),
            cardContainer.trailingAnchor.constraint(equalTo: trailingAnchor),
            cardContainer.topAnchor.constraint(equalTo: backButton.bottomAnchor, constant: 8),
            cardContainer.bottomAnchor.constraint(equalTo: bottomAnchor),

            cardBackButton.leadingAnchor.constraint(equalTo: cardContainer.leadingAnchor),
            cardBackButton.topAnchor.constraint(equalTo: cardContainer.topAnchor),

            cardHeaderLabel.leadingAnchor.constraint(equalTo: cardContainer.leadingAnchor),
            cardHeaderLabel.topAnchor.constraint(equalTo: cardBackButton.bottomAnchor, constant: 8),
            cardHeaderLabel.trailingAnchor.constraint(
                lessThanOrEqualTo: cardContainer.trailingAnchor
            ),
            headerWidth,

            resultCardView.topAnchor.constraint(equalTo: cardScrollView.contentView.topAnchor),
            resultCardView.leadingAnchor.constraint(equalTo: cardScrollView.contentView.leadingAnchor),
            resultCardView.trailingAnchor.constraint(equalTo: cardScrollView.contentView.trailingAnchor),

            cardScrollView.leadingAnchor.constraint(equalTo: cardContainer.leadingAnchor),
            cardScrollView.trailingAnchor.constraint(equalTo: cardContainer.trailingAnchor),
            cardScrollView.topAnchor.constraint(
                equalTo: cardHeaderLabel.bottomAnchor, constant: 8
            ),
            cardViewportHeight,

            // The card page's error and Retry controls sit below the card
            // viewport and close the page's height chain, so they are
            // included in the card page's height calculation (review round
            // 1 MUST_FIX 1) and a long error stays usable.
            cardFooter.leadingAnchor.constraint(equalTo: cardContainer.leadingAnchor),
            cardFooter.trailingAnchor.constraint(lessThanOrEqualTo: cardContainer.trailingAnchor),
            cardFooter.topAnchor.constraint(equalTo: cardScrollView.bottomAnchor, constant: 4),
            cardFooter.bottomAnchor.constraint(equalTo: cardContainer.bottomAnchor),

            // The card-fetch error wraps at the panel's content width via
            // a cap installed on the label itself (review round 2
            // MUST_FIX 1): a trailing constraint pinned to the container
            // is deactivated when `syncFooter` moves the label into the
            // footer stack, and the cap must not depend on the footer's
            // own constraint chain to stay effective.
            cardErrorWidth,
        ])

        historyViewModel.onListStateChange = { [weak self] state in
            MainActor.assumeIsolated {
                self?.renderList(state)
            }
        }
        historyViewModel.onCardStateChange = { [weak self] state in
            MainActor.assumeIsolated {
                self?.renderCard(state)
            }
        }
        renderList(historyViewModel.listState)
        renderCard(historyViewModel.cardState)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // MARK: - Actions

    @objc private func backTapped() {
        onReturnToLookup?()
    }

    @objc private func cardBackTapped() {
        historyViewModel.clearSelection()
        showListPage()
    }

    @objc private func retryTapped() {
        historyViewModel.retry()
    }

    @objc private func loadMoreTapped() {
        historyViewModel.loadMore()
    }

    @objc private func cardRetryTapped() {
        if let displayedCardID {
            historyViewModel.select(cardID: displayedCardID)
        }
    }

    /// Activate a row (mouse click, keyboard Space/Return with Full
    /// Keyboard Access, or VoiceOver activation — rows are borderless
    /// buttons, review round 1 nice-to-have). Rows are arranged in
    /// `renderedItems` order, so the sender's index in the stack resolves
    /// the activated item.
    @objc private func rowActivated(_ sender: NSButton) {
        guard let index = rowStack.arrangedSubviews.firstIndex(of: sender),
              renderedItems.indices.contains(index)
        else { return }
        let item = renderedItems[index]
        guard let cardID = item.cardId else { return }
        displayedCardID = cardID
        // The card page header names the reopened submission: the phrase as
        // submitted (plan §3) and its local display time.
        cardHeaderLabel.stringValue =
            "\(item.phrase) — \(dateFormatter.string(from: item.lookedUpAt))"
        historyViewModel.select(cardID: cardID)
    }

    // MARK: - Rendering

    /// Rebuild the list page from the current list state: rows in server
    /// order, the empty state, the failure plus Retry, and the Load more
    /// control gated on `hasMore`.
    private func renderList(_ state: HistoryListState) {
        let previousIDs = renderedItems.map(\.id)
        // The reader's position, saved before the rebuild below: AppKit
        // resets a scroll viewport's origin to the document origin when
        // the document's height changes mid-layout (verified by probe —
        // a grown document bounces the clip view to y=0), so a transition
        // that keeps or extends the rows has to restore it explicitly.
        let savedOrigin = listScrollView.contentView.bounds.origin
        renderedItems = state.items
        for subview in rowStack.arrangedSubviews {
            rowStack.removeArrangedSubview(subview)
            subview.removeFromSuperview()
        }
        for item in state.items {
            let row = makeRow(item: item)
            rowStack.addArrangedSubview(row)
            // Pin the row button's width to the stack (a common ancestor
            // exists only once it is arranged): the button's intrinsic
            // size comes from its empty title, so this is what makes the
            // phrase wrap at the panel's content width and the whole row
            // the click/keyboard/VoiceOver target.
            row.widthAnchor.constraint(equalTo: rowStack.widthAnchor).isActive = true
        }

        let showEmpty = state.items.isEmpty && !state.isLoading && state.failure == nil
        emptyLabel.isHidden = !showEmpty
        loadingLabel.isHidden = !state.isLoading
        errorLabel.isHidden = state.failure == nil
        if let failure = state.failure {
            errorLabel.stringValue = failure.message
        }
        // Retry is offered only when the failure is marked retryable
        // (review round 1, nice-to-have): a non-retryable failure — a
        // configuration error or a permanent rejection — shows its message
        // without an action that cannot succeed.
        retryButton.isHidden = state.failure == nil || state.failure?.retryable != true

        // Load more is available only at a known page boundary with nothing
        // in flight and no failure pending (a failure offers its own Retry);
        // while a page loads the control is disabled and labelled so a
        // second tap cannot race the first.
        let canLoadMore = state.hasMore
            && !state.isLoading && !state.isLoadingMore && state.failure == nil
        loadMoreButton.isHidden = !canLoadMore && !state.isLoadingMore
        loadMoreButton.isEnabled = canLoadMore
        loadMoreButton.title = state.isLoadingMore ? "Loading…" : "Load more"

        // The footer below the viewport holds exactly the visible controls,
        // so hidden ones contribute nothing to the page's height.
        syncFooter(listFooter, with: [emptyLabel, loadingLabel, errorLabel,
                                      retryButton, loadMoreButton]
            .filter { !$0.isHidden })

        sizeViewport(listScrollView, document: rowStack,
                     heightConstraint: listViewportHeight)
        // A fresh or *replaced* list opens at its top; a transition that
        // keeps the loaded rows — a Load more or Retry in flight, a
        // failure that retained them — or appends a page keeps the
        // reader's position (review round 2, nice-to-have: resetting on
        // an unchanged row count bounced the viewport to the top mid
        // Load more / Retry). The row IDs decide: the new list is a
        // replacement only when the previous rows are not its prefix.
        let itemIDs = state.items.map(\.id)
        let listReplaced = previousIDs.isEmpty || !itemIDs.starts(with: previousIDs)
        if listReplaced {
            listScrollView.contentView.scroll(to: NSPoint(x: 0, y: 0))
        } else if savedOrigin.y > 0 {
            // Restore the saved position, clamped to the rebuilt
            // document's scroll range (the document only grows or stays
            // the same across these transitions, so the clamp is
            // defensive).
            let clipHeight = listScrollView.contentView.bounds.height
            let maxOriginY = max(0, rowStack.frame.height - clipHeight)
            listScrollView.contentView.scroll(
                to: NSPoint(x: savedOrigin.x, y: min(savedOrigin.y, maxOriginY)))
        }

        onResize?()
    }

    /// Mirror the selection state onto the card page: the reopened current
    /// card through the T-012 result view, or the loading/failure states.
    private func renderCard(_ state: HistoryCardState) {
        switch state {
        case .idle:
            showListPage()
            syncFooter(cardFooter, with: [])
        case .loading(let cardID):
            displayedCardID = cardID
            showCardPage()
            // The header keeps the phrase and time set by the row click.
            cardLoadingLabel.isHidden = false
            cardErrorLabel.isHidden = true
            cardRetryButton.isHidden = true
            syncFooter(cardFooter, with: [cardLoadingLabel])
            resultCardView.clear()
            sizeViewport(cardScrollView, document: resultCardView,
                         heightConstraint: cardViewportHeight)
        case .loaded(let cardID, let card):
            displayedCardID = cardID
            showCardPage()
            cardLoadingLabel.isHidden = true
            cardErrorLabel.isHidden = true
            cardRetryButton.isHidden = true
            syncFooter(cardFooter, with: [])
            resultCardView.renderCard(card)
            sizeViewport(cardScrollView, document: resultCardView,
                         heightConstraint: cardViewportHeight)
            // Open the card at its top: the view is flipped, so the
            // document origin is the top of the content.
            cardScrollView.contentView.scroll(to: NSPoint(x: 0, y: 0))
        case .failed(let cardID, let failure):
            displayedCardID = cardID
            showCardPage()
            cardLoadingLabel.isHidden = true
            cardErrorLabel.isHidden = false
            cardErrorLabel.stringValue = failure.message
            // Retry is offered only when the failure is marked retryable
            // (review round 1, nice-to-have).
            cardRetryButton.isHidden = !failure.retryable
            syncFooter(cardFooter,
                       with: failure.retryable
                           ? [cardErrorLabel, cardRetryButton]
                           : [cardErrorLabel])
            resultCardView.clear()
            sizeViewport(cardScrollView, document: resultCardView,
                         heightConstraint: cardViewportHeight)
        }
        onResize?()
    }

    private func showListPage() {
        cardContainer.isHidden = true
        listContainer.isHidden = false
        // Both pages' chains close the panel's height, but only the
        // visible page's viewport height must be honored exactly; the
        // hidden page's is demoted so the two cannot compete for the
        // panel's height (review round 1 MUST_FIX 1).
        listViewportHeight.priority = .defaultHigh
        cardViewportHeight.priority = .defaultLow
    }

    private func showCardPage() {
        cardContainer.isHidden = false
        listContainer.isHidden = true
        listViewportHeight.priority = .defaultLow
        cardViewportHeight.priority = .defaultHigh
    }

    /// Sync a footer stack's arranged subviews to the currently visible
    /// controls, in order. Controls that leave the stack contribute
    /// nothing to the footer's — and therefore the page's and the
    /// panel's — height (review round 1 MUST_FIX 1).
    private func syncFooter(_ stack: NSStackView, with items: [NSView]) {
        let current = stack.arrangedSubviews
        for sub in current where !items.contains(where: { $0 === sub }) {
            stack.removeArrangedSubview(sub)
            sub.removeFromSuperview()
        }
        for item in items where !current.contains(where: { $0 === item }) {
            stack.addArrangedSubview(item)
        }
    }

    /// Size a scroll viewport to its document's content height, capped like
    /// the lookup result viewport; beyond the cap the content scrolls.
    private func sizeViewport(_ scroll: NSScrollView,
                              document: NSView,
                              heightConstraint: NSLayoutConstraint) {
        document.layoutSubtreeIfNeeded()
        let contentHeight = document.fittingSize.height
        heightConstraint.constant = min(max(contentHeight, 0),
                                        RootView.maximumResultViewportHeight)
    }

    /// One history row: the submitted phrase (kept as submitted, plan §3)
    /// and the local display time. The row is a borderless `NSButton` so
    /// it has standard keyboard (Full Keyboard Access focus plus
    /// Space/Return) and VoiceOver activation (review round 1,
    /// nice-to-have) instead of a bare click gesture; the labels pass
    /// clicks through to it so the whole row activates.
    private func makeRow(item: HistoryItem) -> NSView {
        let row = NSButton(title: "", target: self, action: #selector(rowActivated(_:)))
        row.isBordered = false
        row.focusRingType = .default
        row.translatesAutoresizingMaskIntoConstraints = false

        let phrase = PassthroughLabel(wrappingLabelWithString: item.phrase)
        phrase.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .medium)
        phrase.maximumNumberOfLines = 0
        phrase.lineBreakMode = .byWordWrapping
        phrase.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        phrase.translatesAutoresizingMaskIntoConstraints = false

        let timeText = dateFormatter.string(from: item.lookedUpAt)
        let displayTime = item.cardId == nil
            ? "\(timeText) · Failed: \(item.outcome)"
            : timeText
        let time = PassthroughLabel(labelWithString: displayTime)
        time.font = NSFont.systemFont(ofSize: 10)
        time.textColor = .secondaryLabelColor
        time.translatesAutoresizingMaskIntoConstraints = false

        row.addSubview(phrase)
        row.addSubview(time)
        NSLayoutConstraint.activate([
            // The row's width is pinned to the row stack by `renderList`
            // (after the row is arranged, where a common ancestor exists):
            // the button's intrinsic size comes from its (empty) title,
            // not its subviews, so without that pin the phrase would not
            // wrap at the panel's content width.
            phrase.leadingAnchor.constraint(equalTo: row.leadingAnchor, constant: 4),
            phrase.trailingAnchor.constraint(
                lessThanOrEqualTo: row.trailingAnchor, constant: -4
            ),
            phrase.topAnchor.constraint(equalTo: row.topAnchor, constant: 4),
            time.leadingAnchor.constraint(equalTo: phrase.leadingAnchor),
            time.topAnchor.constraint(equalTo: phrase.bottomAnchor, constant: 2),
            time.bottomAnchor.constraint(equalTo: row.bottomAnchor, constant: -4),
        ])

        // VoiceOver reads the row as one button naming the submission;
        // the button's (empty) title would announce nothing. A failed row
        // announces the failed text as well.
        row.setAccessibilityLabel(item.cardId == nil
            ? "\(item.phrase) — looked up \(displayTime)"
            : "\(item.phrase) — looked up \(timeText)")
        return row
    }
}

/// A non-interactive label that passes mouse hits through to its
/// superview — the row button beneath it — so the whole row is the
/// activation target.
@MainActor
private final class PassthroughLabel: NSTextField {
    override func hitTest(_ point: NSPoint) -> NSView? {
        superview
    }
}
