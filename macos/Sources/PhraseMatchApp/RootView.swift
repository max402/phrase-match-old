import AppKit
import PhraseMatchCore

/// The lookup panel's content: a focused phrase field with an explicit
/// submit (Return or the "Look up" button), a Cancel control while a
/// lookup is in flight, and the result surface below.
///
/// Submission is explicit only — the app never submits while typing (plan
/// §2). The result surface is driven by `LookupViewModel` state changes;
/// dismissal (Escape, the close button) and cancellation are routed by
/// `PanelController`.
///
/// Built with AppKit rather than SwiftUI so the app target compiles with
/// Command Line Tools alone (CLT ships no SwiftUI macro plugin). The field
/// is kept for the controller to focus on every show; its text survives
/// repeat invocations because the view is created once per panel.
/// What the panel's account controls show right now (GH-312): the same
/// four facts Android's `AccountUiState` carries, minus the restore
/// offer — the restore dialog is out of this ticket's scope.
///
/// `signedIn` is true only while the stored session is a live *account*
/// session; a stored anonymous credential never shows signed in.
/// `configured` is whether the build carries a Google client id at all:
/// with none, the sign-in button is disabled and the section says the
/// feature is not configured.
struct AccountPanelState: Equatable {
    var signedIn: Bool
    var inProgress: Bool
    var failed: Bool
    var configured: Bool
}

@MainActor
final class RootView: NSView {
    /// The panel's fixed content width in points. The panel is created at
    /// this width and `PanelController` keeps it (bounded by the screen's
    /// visible frame) so the result surface wraps at a known width.
    static let panelContentWidth: CGFloat = 360

    /// The width available between the panel's 16-point leading and
    /// trailing margins: 360 − 2 × 16. The phrase field is pinned to both
    /// margins; the same width floors the field so `fittingSize` cannot
    /// shrink the panel below its intended width, and the result surface
    /// is measured at it so the wrapped labels have a deterministic layout
    /// source instead of inflating to their single-line intrinsic widths
    /// (review round 2: a long meaning pushed the panel past 2,100 points).
    static let contentWidth: CGFloat = panelContentWidth - 32

    /// The phrase input. Focused by `PanelController` on each show.
    ///
    /// Submission is bound to an explicit Return (or the Look up button)
    /// only: ending editing must not fire the action (GH-189). Focusing
    /// the field on every panel show ends and restarts editing, and the
    /// cell's default `sendsActionOnEndEditing` behavior turned that
    /// focus change into an empty submit — greeting the writer with
    /// "Type a phrase to look up." before any input.
    let phraseField: NSTextField = {
        let field = NSTextField(string: "")
        field.placeholderString = "Phrase"
        field.bezelStyle = .roundedBezel
        field.cell?.sendsActionOnEndEditing = false
        field.translatesAutoresizingMaskIntoConstraints = false
        return field
    }()

    /// The explicit submit control. Its Return key equivalent makes
    /// pressing Return in the focused field submit as well. Internal so
    /// the offscreen open-path tests (GH-189) can press it.
    let submitButton: NSButton = {
        let button = NSButton(title: "Look up", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.keyEquivalent = "\r"
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// Visible only while a lookup is in flight; cancels it without
    /// dismissing the panel.
    private let cancelButton: NSButton = {
        let button = NSButton(title: "Cancel", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// "Looking up…" progress affordance for the submitting state.
    private let progressIndicator: NSProgressIndicator = {
        let indicator = NSProgressIndicator()
        indicator.style = .spinning
        indicator.isIndeterminate = true
        indicator.controlSize = .small
        indicator.translatesAutoresizingMaskIntoConstraints = false
        return indicator
    }()

    private let progressLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Looking up…")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The result surface: provisional preview, completed card, failures.
    /// Embedded as the document view of `resultScrollView`; laid out by
    /// constraints only.
    let resultCardView = ResultCardView()

    /// The result surface's scrollable viewport: a long card scrolls inside
    /// it instead of pushing the panel past the screen (the controller caps
    /// the panel at the visible frame on top of this).
    private let resultScrollView: NSScrollView = {
        let scroll = NSScrollView()
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.drawsBackground = false
        scroll.borderType = .noBorder
        scroll.translatesAutoresizingMaskIntoConstraints = false
        return scroll
    }()

    /// Caps the result viewport height. `render(with:)` keeps the viewport
    /// content-sized up to this cap; beyond it, the content scrolls.
    static let maximumResultViewportHeight: CGFloat = 480

    private var resultViewportHeight: NSLayoutConstraint!

    private let viewModel: LookupViewModel

    /// Drives the history page (T-013): paged submissions and reopened
    /// cards. The default has no client (GH-293): the history now lives
    /// in the local store wired by `PanelController`, and this default
    /// path must never ask the server for history. Tests and the
    /// controller inject one. Internal so the offscreen navigation tests
    /// (review round 1 MUST_FIX 4) can assert the selection and list
    /// state.
    let historyViewModel: HistoryViewModel

    /// The history page, swapped in for the lookup controls by the
    /// **History** entry and swapped back by its **Back** control.
    let historyView: HistoryView

    /// Drives the card-correction editor (T-014): opens the current card
    /// (card and ETag together), submits corrections at the current
    /// revision, and survives conflicts and failures without losing the
    /// draft. Created with the real client unless a test injects one.
    let cardEditViewModel: CardEditViewModel

    /// The app title. Hidden while the history page shows.
    private let titleLabel: NSTextField = {
        let label = NSTextField(labelWithString: AppDefaults.displayName)
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize, weight: .bold)
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The History entry (T-013): opens the history page in place of the
    /// lookup controls. Disabled while a lookup is in flight (review round
    /// 1 MUST_FIX 3). Internal so the offscreen navigation tests can
    /// activate it.
    let historyButton: NSButton = {
        let button = NSButton(title: "History", target: nil, action: nil)
        button.bezelStyle = .inline
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    // MARK: - Account controls (GH-312)

    /// The sign-in control (owner decision "312 A"): starts the Google
    /// exchange through `PanelController`. Tagged `account.signIn`, the
    /// same tag Android's account section uses. Gone — not disabled —
    /// while signed in; disabled while an attempt is in flight and
    /// outright when the build carries no Google client id.
    let accountSignInButton: NSButton = {
        let button = NSButton(title: "Sign in with Google", target: nil, action: nil)
        button.bezelStyle = .rounded
        button.identifier = NSUserInterfaceItemIdentifier("account.signIn")
        button.translatesAutoresizingMaskIntoConstraints = false
        return button
    }()

    /// The signed-in status text, shown only for a stored, live *account*
    /// session — a stored anonymous credential never shows it. Tagged
    /// `account.signedIn`.
    let accountSignedInLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Signed in with Google")
        label.identifier = NSUserInterfaceItemIdentifier("account.signedIn")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The not-configured text, shown next to the disabled button when
    /// the build carries no Google client id. Tagged
    /// `account.notConfigured`.
    let accountNotConfiguredLabel: NSTextField = {
        let label = NSTextField(labelWithString:
            "Google sign-in is not configured for this build.")
        label.identifier = NSUserInterfaceItemIdentifier("account.notConfigured")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .secondaryLabelColor
        label.isHidden = true
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// The generic failure text: any sign-in failure that is not a user
    /// cancellation shows it; a cancellation shows nothing. Tagged
    /// `account.error`.
    let accountErrorLabel: NSTextField = {
        let label = NSTextField(labelWithString: "Sign-in failed.")
        label.identifier = NSUserInterfaceItemIdentifier("account.error")
        label.font = NSFont.systemFont(ofSize: NSFont.systemFontSize)
        label.textColor = .systemRed
        label.isHidden = true
        label.lineBreakMode = .byWordWrapping
        label.translatesAutoresizingMaskIntoConstraints = false
        return label
    }()

    /// Called when the sign-in control is pressed while enabled.
    var onSignInTapped: (@MainActor () -> Void)?

    /// The account state the controls last rendered, so returning from
    /// the history page restores exactly what the lookup page showed.
    private var lastAccountPanelState = AccountPanelState(signedIn: false,
                                                          inProgress: false,
                                                          failed: false,
                                                          configured: false)

    /// Collapses the error label to zero height while it is hidden, so
    /// the result surface moves up when there is no failure to show.
    private var accountErrorHeightZero: NSLayoutConstraint!

    /// Called after every render so the controller can re-fit the panel.
    /// Invoked on the main actor from `render(with:)`.
    var onResize: (@MainActor () -> Void)?

    init(viewModel: LookupViewModel,
         historyViewModel: HistoryViewModel? = nil,
         cardEditViewModel: CardEditViewModel? = nil) {
        self.viewModel = viewModel
        let historyVM = historyViewModel
            ?? HistoryViewModel(client: nil)
        self.historyViewModel = historyVM
        self.historyView = HistoryView(historyViewModel: historyVM)
        let cardEditVM = cardEditViewModel
            ?? CardEditViewModel(client: try? PhraseMatchClient())
        self.cardEditViewModel = cardEditVM
        super.init(frame: NSRect(x: 0, y: 0, width: 360, height: 120))

        // The return path from the history page: a closure capturing
        // `self` can only be formed after `super.init`.
        historyView.onReturnToLookup = { [weak self] in
            self?.showLookupPage()
        }

        // The correction entry (T-014): completed cards carry an Edit
        // control that opens the editor; previews never do. Both result
        // surfaces show completed cards — the lookup result and the
        // history card page (T-013 reuses `ResultCardView`) — so both get
        // the control. The editor re-fetches the card and its ETag by ID
        // on open, so an entry corrected elsewhere opens at the newest
        // revision (T-013 architect note).
        resultCardView.editEnabled = true
        resultCardView.onEditTapped = { [weak self] card in
            self?.openCardEditor(for: card)
        }
        historyView.resultCardView.editEnabled = true
        historyView.resultCardView.onEditTapped = { [weak self] card in
            self?.openCardEditor(for: card)
        }

        addSubview(titleLabel)
        addSubview(historyButton)
        addSubview(phraseField)
        addSubview(submitButton)
        addSubview(cancelButton)
        addSubview(progressIndicator)
        addSubview(progressLabel)
        addSubview(accountSignInButton)
        addSubview(accountSignedInLabel)
        addSubview(accountNotConfiguredLabel)
        addSubview(accountErrorLabel)
        addSubview(resultScrollView)

        // The history page (T-013) starts hidden behind the History entry;
        // `showHistoryPage`/`showLookupPage` swap the two pages.
        historyView.isHidden = true
        addSubview(historyView)

        // The result surface is the scroll view's document view: pinned to
        // the content area's top and sides so its height stays content-
        // driven, with vertical overflow scrolling instead of growing.
        resultScrollView.documentView = resultCardView
        resultViewportHeight = resultScrollView.heightAnchor.constraint(equalToConstant: 0)
        resultViewportHeight.priority = .defaultHigh

        // The field no longer shrinks the panel below its intended width
        // through `fittingSize`, but the floor must yield on a panel that
        // is genuinely narrower than 360 points (a small screen), so it
        // is not a hard constraint.
        let phraseWidthFloor = phraseField.widthAnchor.constraint(
            greaterThanOrEqualToConstant: Self.contentWidth
        )
        phraseWidthFloor.priority = .defaultHigh

        // Measure the wrapped result content at the panel's content width:
        // without an explicit width source, the labels' single-line
        // intrinsic widths inflate both the measured height and the
        // panel's fitting width. Pinned below the viewport's own required
        // edge pins so a narrower panel still shrinks the surface.
        //
        // An *upper bound*, not an equality (T-011b review round 1): a
        // legacy 17-point scroller makes the clip view 17 points narrower
        // than `contentWidth` while a long card scrolls, and the equality
        // let the constraint engine widen the whole window to satisfy it
        // (360 → 377) on the next display cycle. Bounded, the surface
        // simply wraps at whatever width the clip view offers and the
        // window stays at the width the controller set.
        let resultWidth = resultCardView.widthAnchor.constraint(
            lessThanOrEqualToConstant: Self.contentWidth
        )
        resultWidth.priority = .defaultHigh

        submitButton.target = self
        submitButton.action = #selector(submitTapped)
        cancelButton.target = self
        cancelButton.action = #selector(cancelTapped)
        // Return in the focused field submits explicitly, like the button.
        phraseField.target = self
        phraseField.action = #selector(submitTapped)
        historyButton.target = self
        historyButton.action = #selector(historyTapped)
        accountSignInButton.target = self
        accountSignInButton.action = #selector(accountSignInTapped)

        // The error label collapses to zero height while hidden; the
        // visibility is flipped in `renderAccount(_:)`.
        accountErrorHeightZero = accountErrorLabel.heightAnchor.constraint(equalToConstant: 0)
        accountErrorHeightZero.isActive = true

        NSLayoutConstraint.activate([
            titleLabel.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            titleLabel.topAnchor.constraint(equalTo: topAnchor, constant: 16),
            // Pin the phrase field to *both* panel margins: with only a
            // leading pin and a minimum width, a panel narrower than the
            // field's floor clipped the field at the trailing edge (review
            // round 2, offscreen layout check).
            phraseField.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            phraseField.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            phraseField.topAnchor.constraint(equalTo: titleLabel.bottomAnchor, constant: 8),
            phraseWidthFloor,
            resultWidth,

            submitButton.leadingAnchor.constraint(equalTo: phraseField.leadingAnchor),
            submitButton.topAnchor.constraint(equalTo: phraseField.bottomAnchor, constant: 8),
            submitButton.widthAnchor.constraint(lessThanOrEqualToConstant: 120),

            cancelButton.leadingAnchor.constraint(
                equalTo: submitButton.trailingAnchor, constant: 8
            ),
            cancelButton.centerYAnchor.constraint(equalTo: submitButton.centerYAnchor),
            cancelButton.widthAnchor.constraint(lessThanOrEqualToConstant: 100),

            progressIndicator.leadingAnchor.constraint(
                equalTo: cancelButton.trailingAnchor, constant: 12
            ),
            progressIndicator.centerYAnchor.constraint(equalTo: submitButton.centerYAnchor),
            progressIndicator.widthAnchor.constraint(equalToConstant: 16),
            progressIndicator.heightAnchor.constraint(equalToConstant: 16),

            progressLabel.leadingAnchor.constraint(
                equalTo: progressIndicator.trailingAnchor, constant: 6
            ),
            progressLabel.centerYAnchor.constraint(equalTo: submitButton.centerYAnchor),
            progressLabel.trailingAnchor.constraint(
                lessThanOrEqualTo: trailingAnchor, constant: -16
            ),

            // The account row (GH-312) sits below the submit row: the
            // sign-in button — or, while signed in, the signed-in label
            // occupying its exact slot — with the not-configured text
            // beside it, and the failure text on its own wrapping line
            // below. The hidden labels keep their frames, so the row's
            // geometry never jumps between states.
            accountSignInButton.leadingAnchor.constraint(
                equalTo: leadingAnchor, constant: 16
            ),
            accountSignInButton.topAnchor.constraint(
                equalTo: submitButton.bottomAnchor, constant: 8
            ),
            accountSignedInLabel.leadingAnchor.constraint(
                equalTo: accountSignInButton.leadingAnchor
            ),
            accountSignedInLabel.centerYAnchor.constraint(
                equalTo: accountSignInButton.centerYAnchor
            ),
            accountNotConfiguredLabel.leadingAnchor.constraint(
                equalTo: accountSignInButton.trailingAnchor, constant: 8
            ),
            accountNotConfiguredLabel.centerYAnchor.constraint(
                equalTo: accountSignInButton.centerYAnchor
            ),
            accountNotConfiguredLabel.trailingAnchor.constraint(
                lessThanOrEqualTo: trailingAnchor, constant: -16
            ),
            accountErrorLabel.leadingAnchor.constraint(
                equalTo: leadingAnchor, constant: 16
            ),
            accountErrorLabel.trailingAnchor.constraint(
                equalTo: trailingAnchor, constant: -16
            ),
            accountErrorLabel.topAnchor.constraint(
                equalTo: accountSignInButton.bottomAnchor, constant: 4
            ),
            accountErrorHeightZero,

            resultCardView.topAnchor.constraint(equalTo: resultScrollView.contentView.topAnchor),
            resultCardView.leadingAnchor.constraint(equalTo: resultScrollView.contentView.leadingAnchor),
            resultCardView.trailingAnchor.constraint(equalTo: resultScrollView.contentView.trailingAnchor),

            resultScrollView.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            resultScrollView.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            resultScrollView.topAnchor.constraint(
                equalTo: accountErrorLabel.bottomAnchor, constant: 10
            ),
            resultScrollView.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -16),
            resultViewportHeight,

            // The History entry sits opposite the title on its row.
            historyButton.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            historyButton.centerYAnchor.constraint(equalTo: titleLabel.centerYAnchor),

            // The history page fills the panel's content area; it is
            // swapped against the lookup controls, which stay pinned in
            // place while hidden.
            historyView.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 16),
            historyView.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -16),
            historyView.topAnchor.constraint(equalTo: topAnchor, constant: 16),
            historyView.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -16),
        ])

        viewModel.onStateChange = { [weak self] state in
            // The view model calls this synchronously on the main actor.
            MainActor.assumeIsolated {
                self?.render(with: state)
            }
        }
        // The history page re-fits the panel through the same callback the
        // lookup result surface uses.
        historyView.onResize = { [weak self] in
            self?.onResize?()
        }
        // The reset to the lookup page on a panel invocation is tied to
        // explicit navigation (`showLookupPage` via the Back control) and
        // explicit invocation (`PanelController.show()`), not to
        // `NSWindow.didBecomeKeyNotification`: a hotkey press while the
        // panel is already key produces no window-key notification
        // (review round 1 MUST_FIX 2).
        render(with: viewModel.state)
        // The account controls start on the not-configured rendering of
        // the default state; `PanelController` re-renders them with the
        // build's real configuration as soon as the panel exists.
        renderAccount(lastAccountPanelState)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // MARK: - Actions

    @objc private func submitTapped() {
        viewModel.submit(phrase: phraseField.stringValue)
    }

    @objc private func cancelTapped() {
        viewModel.cancel()
    }

    @objc private func historyTapped() {
        // A disabled button does not fire its action, but the guard keeps
        // the invariant explicit for any other invocation path (review
        // round 1 MUST_FIX 3).
        guard historyButton.isEnabled else { return }
        showHistoryPage()
    }

    @objc private func accountSignInTapped() {
        // A disabled or hidden (signed-in) button does not fire its
        // action, but the guard keeps the invariant explicit for any
        // other invocation path.
        guard !accountSignInButton.isHidden, accountSignInButton.isEnabled else { return }
        onSignInTapped?()
    }

    // MARK: - Account rendering (GH-312)

    /// Mirror the account state onto the panel's account controls, the
    /// same visibility rules Android's account section applies:
    ///
    /// - a signed-in session shows only the `account.signedIn` text —
    ///   the sign-in button is gone, not disabled;
    /// - while signed out, the `account.signIn` button starts the
    ///   exchange; it is disabled while an attempt is in flight, and
    ///   disabled outright when the build carries no Google client id,
    ///   where the section also says the feature is not configured
    ///   (`account.notConfigured`);
    /// - a failed attempt shows the generic `account.error` text; a user
    ///   cancellation sets nothing, so it shows nothing here either.
    func renderAccount(_ state: AccountPanelState) {
        lastAccountPanelState = state
        // The saved state is all the history page needs: un-hiding the
        // account controls over the visible history page would paint them
        // on top of it. `showLookupPage` repaints the saved state on the
        // way back (GH-350).
        guard historyView.isHidden else { return }

        accountSignedInLabel.isHidden = !state.signedIn
        accountSignInButton.isHidden = state.signedIn
        accountSignInButton.isEnabled = state.configured && !state.inProgress
        accountNotConfiguredLabel.isHidden = state.signedIn || state.configured
        accountErrorLabel.isHidden = !state.failed
        accountErrorHeightZero.isActive = accountErrorLabel.isHidden

        layoutSubtreeIfNeeded()
        onResize?()
    }

    // MARK: - History page (T-013)

    /// Swap the lookup controls for the history page and refresh its first
    /// page: reopening the history always shows the newest submissions,
    /// including ones completed since the last visit.
    private func showHistoryPage() {
        titleLabel.isHidden = true
        historyButton.isHidden = true
        phraseField.isHidden = true
        submitButton.isHidden = true
        cancelButton.isHidden = true
        progressIndicator.isHidden = true
        progressLabel.isHidden = true
        accountSignInButton.isHidden = true
        accountSignedInLabel.isHidden = true
        accountNotConfiguredLabel.isHidden = true
        accountErrorLabel.isHidden = true
        accountErrorHeightZero.isActive = true
        resultScrollView.isHidden = true
        // The hidden result viewport must not dictate the panel height
        // while the history page shows: collapse it *and* demote it below
        // the history page's own height chain, so a lookup render cannot
        // resize the panel out from under the history page (review round
        // 1 MUST_FIX 3). `showLookupPage` restores it from the current
        // lookup state.
        resultViewportHeight.constant = 0
        resultViewportHeight.priority = .defaultLow
        historyView.isHidden = false
        historyViewModel.refresh()
        historyView.layoutSubtreeIfNeeded()
        onResize?()
    }

    /// Refresh the history page's first page if it is on screen; a hidden
    /// page is refreshed when it is next opened.
    func reloadVisibleHistory() {
        guard !historyView.isHidden else { return }
        historyViewModel.refresh()
    }

    /// Swap the history page back for the lookup controls — the return
    /// path from `HistoryView`'s Back control and the reset applied on
    /// every panel invocation — clear the history selection (review round
    /// 1 MUST_FIX 2: leaving History must not leave the previous card
    /// visible when History is reopened), and re-render the current
    /// lookup state, which restores the result viewport height and the
    /// Cancel/progress visibility.
    ///
    /// Internal so `PanelController.show()` can tie the reset to an
    /// explicit panel invocation: a hotkey press while the panel is
    /// already key produces no window-key notification to observe.
    func showLookupPage() {
        guard !historyView.isHidden else { return }
        historyView.isHidden = true
        titleLabel.isHidden = false
        historyButton.isHidden = false
        phraseField.isHidden = false
        submitButton.isHidden = false
        resultScrollView.isHidden = false
        historyViewModel.clearSelection()
        resultViewportHeight.priority = .defaultHigh
        render(with: viewModel.state)
        // The account controls were hidden for the history page; restore
        // exactly the state the lookup page showed before.
        renderAccount(lastAccountPanelState)
    }

    // MARK: - Card editor (T-014)

    private var cardEditorView: CardEditorView?
    private var cardEditorWindow: NSWindow?

    /// The window the editor is currently presented over as a sheet, so
    /// dismissal pairs `beginSheet` with `endSheet` and releases the
    /// parent (T-014 review round 1 MUST_FIX 2: an `orderOut` alone left
    /// the parent holding the sheet, and the editor could not reopen).
    /// Nil while the editor is shown as a standalone window.
    private var cardEditorSheetParent: NSWindow?

    private let cardEditorWindowDelegate = CardEditorWindowDelegate()

    /// Open the correction editor for a completed card (T-014). The
    /// editor fetches the card *and its ETag together* before editing
    /// (T-013 architect note), so an entry that has been open for a while
    /// still edits against the newest persisted revision — and a card
    /// corrected elsewhere shows the newly saved revision.
    ///
    /// Internal so the navigation tests can drive it offscreen.
    func openCardEditor(for card: CardEnvelope) {
        let view = ensureCardEditorView()
        guard let window = view.window else { return }
        cardEditViewModel.open(cardID: card.id)
        if let parent = self.window {
            // Modal sheet over the lookup panel while it is on screen.
            // The parent reference is kept so dismissal pairs with
            // `endSheet` and the editor can be reopened (MUST_FIX 2).
            parent.beginSheet(window)
            cardEditorSheetParent = parent
        } else {
            window.center()
            window.makeKeyAndOrderFront(nil)
            cardEditorSheetParent = nil
        }
    }

    /// Close the editor: cancel the view model (an in-flight save stops
    /// being awaited and its late result cannot repaint), pair `beginSheet`
    /// with `endSheet` so the parent window is released and the editor can
    /// reopen (T-014 review round 1 MUST_FIX 2), and hide the window. The
    /// persisted card is untouched unless a save already succeeded
    /// (T-014 acceptance: "Cancel leaves the persisted card alone").
    ///
    /// A PUT in flight owns the sheet (MUST_FIX 2): dismissal is blocked
    /// until it commits or fails, so Cancel can never race a commit the
    /// user believes they rejected — and typing during a save cannot lose
    /// later edits when the success rebuilds the form.
    func dismissCardEditor() {
        guard cardEditViewModel.state.phase != .saving else { return }
        cardEditViewModel.cancel()
        if let parent = cardEditorSheetParent, let window = cardEditorWindow {
            cardEditorSheetParent = nil
            parent.endSheet(window)
        }
        cardEditorWindow?.orderOut(nil)
    }

    /// Apply a successful correction after a save (T-014 acceptance: the
    /// current view shows the saved text; a later lookup of the same key
    /// shows it too, because the stored card now carries the correction).
    ///
    /// The save is applied to the *state* that holds the corrected card
    /// (T-014 review round 1 MUST_FIX 1), not blindly repainted over
    /// whatever the lookup surface shows:
    /// - the lookup result surface, when it currently shows that card —
    ///   its state is updated, so the view repaints and a return from
    ///   History restores the saved revision instead of the pre-save one;
    /// - the open history card page, when it shows that card.
    ///
    /// A surface holding a different card (or no completed card) is left
    /// alone: saving from History must not replace an unrelated lookup
    /// result.
    func applySavedCard(_ card: CardEnvelope) {
        viewModel.applyCorrection(card)
        historyViewModel.applyCorrection(card)
    }

    private func ensureCardEditorView() -> CardEditorView {
        if let view = cardEditorView { return view }
        let view = CardEditorView(viewModel: cardEditViewModel)
        view.onSaved = { [weak self] saved in
            self?.applySavedCard(saved.card)
        }
        view.onCancel = { [weak self] in
            self?.dismissCardEditor()
        }
        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 420, height: 560),
            styleMask: [.titled, .closable],
            backing: .buffered,
            defer: false
        )
        window.title = "Correct card — \(AppDefaults.displayName)"
        window.contentView = view
        window.isReleasedWhenClosed = false
        window.delegate = cardEditorWindowDelegate
        cardEditorWindowDelegate.onClose = { [weak self] in
            self?.dismissCardEditor()
        }
        cardEditorView = view
        cardEditorWindow = window
        return view
    }

    // MARK: - Rendering

    /// Mirror the current lookup state onto the panel: the submitting
    /// state shows progress and disables editing; a provisional preview
    /// keeps Cancel available while the stream is still open; the useful
    /// states render into the result surface; failure replaces any
    /// provisional display.
    private func render(with state: LookupState) {
        resultCardView.clear()
        let isSubmitting: Bool
        let showsProvisional: Bool
        switch state {
        case .idle:
            isSubmitting = false
            showsProvisional = false
        case .submitting:
            isSubmitting = true
            showsProvisional = false
        case .provisional(let preview):
            resultCardView.renderPreview(preview)
            isSubmitting = false
            showsProvisional = true
        case .complete(let complete):
            resultCardView.renderCard(complete.card)
            isSubmitting = false
            showsProvisional = false
        case .failed(let failure):
            resultCardView.renderFailure(failure)
            isSubmitting = false
            showsProvisional = false
        }

        // The History entry is disabled while a lookup is in flight
        // (submitting or a provisional display, review round 1 MUST_FIX
        // 3): History then cannot open mid-lookup, so stream events can
        // neither reveal lookup controls over the history page nor record
        // first-visible-result timing while the result is hidden.
        historyButton.isEnabled = !isSubmitting && !showsProvisional

        // While the History page shows, a stream event updates only the
        // hidden result surface: the lookup controls stay hidden and the
        // collapsed result viewport stays collapsed, so the lookup's
        // progress and layout cannot affect the History page. The current
        // state is kept, and `showLookupPage` re-renders it on the way
        // back.
        if !historyView.isHidden { return }

        // Size the result viewport to the rendered content: content-driven
        // up to the cap, beyond which the content scrolls. Done before the
        // resize callback so the controller re-fits once, to the final
        // geometry.
        resultCardView.layoutSubtreeIfNeeded()
        let contentHeight = resultCardView.fittingSize.height
        resultViewportHeight.constant = min(max(contentHeight, 0),
                                           Self.maximumResultViewportHeight)

        // Reset the viewport to the top for the new content: the scroll
        // view keeps its offset across renders, so a new preview or
        // completed card would otherwise open below its meaning and
        // top-ranked variant (review round 2). The card view is flipped,
        // so the top of the content is the document origin.
        resultScrollView.contentView.scroll(to: NSPoint(x: 0, y: 0))

        // Cancel stays available while the lookup can still be in flight:
        // during `submitting` and while a provisional preview is showing
        // (its stream may still deliver `complete` or `lookup_error`).
        let showCancel: Bool
        switch state {
        case .submitting, .provisional:
            showCancel = true
        case .idle, .complete, .failed:
            showCancel = false
        }

        cancelButton.isHidden = !showCancel
        progressIndicator.isHidden = !isSubmitting
        progressLabel.isHidden = !isSubmitting
        if isSubmitting {
            progressIndicator.startAnimation(nil)
        } else {
            progressIndicator.stopAnimation(nil)
        }
        phraseField.isEnabled = !isSubmitting
        submitButton.isEnabled = !isSubmitting

        onResize?()
    }
}

/// Routes the card editor window's close button through `RootView`'s
/// dismiss path (cancel the view model, end the sheet, order the window
/// out), the same contract `PanelController` applies to the lookup
/// panel: returning `false` keeps the window alive for reuse. While a PUT
/// is in flight the dismiss path declines (T-014 review round 1
/// MUST_FIX 2), so `false` here keeps the sheet attached.
@MainActor
private final class CardEditorWindowDelegate: NSObject, NSWindowDelegate {
    var onClose: (@MainActor () -> Void)?

    func windowShouldClose(_ sender: NSWindow) -> Bool {
        onClose?()
        return false
    }
}
