import AppKit
import PhraseMatchCore
import os

/// Virtual key code for the Escape key (`kVK_Escape`).
private let escapeKeyCode: UInt16 = 53

/// An `NSPanel` that can always become key so the phrase field inside
/// accepts keyboard focus even while another application is frontmost.
final class LookupPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { true }
}

/// Owns the single reusable lookup `NSPanel`.
///
/// Both the global hot key and the menu-bar "Look up" item route through
/// `show()`; open/dismiss bookkeeping lives in `PanelVisibilityPolicy`
/// (`PhraseMatchCore`) so it is covered by `PanelVisibilityTests` without a
/// GUI. Showing activates the app and focuses the phrase field; Escape and
/// the panel's close button both route through `dismiss()`, which cancels
/// any in-flight lookup, hides the panel, and hands keyboard focus back to
/// the application that invoked the panel through AppKit's cooperative
/// activation API.
///
/// Lookups run through `LookupViewModel` (`PhraseMatchCore`), which is
/// covered by `LookupViewModelTests` without a GUI; the panel's views only
/// mirror its state.
///
/// See [Passing control from one app to another with cooperative
/// activation](https://developer.apple.com/documentation/appkit/passing-control-from-one-app-to-another-with-cooperative-activation).
@MainActor
final class PanelController: NSObject, NSWindowDelegate {
    private var policy = PanelVisibilityPolicy()
    private var panel: LookupPanel?
    private var rootView: RootView?
    private var escapeMonitor: Any?

    /// Drives the lookup behind the panel's result surface.
    private let viewModel: LookupViewModel

    /// Drives the history page (T-013); nil lets `RootView` build one
    /// from the environment. The offscreen navigation tests (review round
    /// 1 MUST_FIX 4) inject one backed by a fake history client.
    private let historyViewModel: HistoryViewModel?

    /// Owns this backend's session (GH-312): the lazy anonymous session
    /// and the Google exchange behind the panel's account controls. Nil
    /// when the backend client could not be constructed; a sign-in then
    /// fails with `account.error` like any other failure.
    private let accountSession: MacAccountSession?

    /// The Google web client id (owner decision "312 A"), read from
    /// `PHRASEMATCH_MACOS_GOOGLE_CLIENT_ID` when not injected. An empty
    /// value means the build is not configured for sign-in: the button
    /// is disabled and the panel says so.
    private let googleClientIdConfiguration: String

    /// The identity provider the minted nonce goes to (GH-312). The
    /// account tests inject a fake; the production default fails every
    /// attempt until the Google SDK wiring lands (GH-311 deferred it).
    private let idTokenProvider: @Sendable (String) async throws -> String

    /// The account rendering state (GH-312), mirrored by
    /// `renderAccountPanel`. `signedIn` comes only from the session
    /// owner's own state, so a stored anonymous credential never shows
    /// signed in.
    private var accountSignedIn = false
    private var accountInProgress = false
    private var accountFailed = false

    /// Create the controller with an explicit view model. The offscreen
    /// layout regression tests (T-012 review round 2) inject a view model
    /// backed by a fake client so a real card can be rendered without a
    /// server; the history navigation tests inject a history view model
    /// the same way (T-013 review round 1); the account tests (GH-312)
    /// inject a session over a fake identity client and store, a client
    /// id, and a fake ID token provider.
    init(viewModel: LookupViewModel,
         historyViewModel: HistoryViewModel? = nil,
         accountSession: MacAccountSession? = nil,
         googleClientId: String? = nil,
         idTokenProvider: (@Sendable (String) async throws -> String)? = nil) {
        self.viewModel = viewModel
        self.historyViewModel = historyViewModel
        self.accountSession = accountSession
        self.googleClientIdConfiguration = googleClientId
            ?? ProcessInfo.processInfo.environment[MacAccountSession.googleClientIDEnvironmentKey]
            ?? ""
        self.idTokenProvider = idTokenProvider ?? { _ in throw GoogleIdTokenUnavailable() }
        super.init()
    }

    override convenience init() {
        // The client may fail to construct when `PHRASEMATCH_BASE_URL` is
        // not a valid loopback URL; the view model then fails every submit
        // with a configuration error instead of the panel crashing at
        // launch.
        //
        // Lookups run as durable jobs (GH-358, part of #3): the transport
        // posts the phrase to `POST /api/v1/lookup-jobs` and then attaches
        // to the job's events route. Each job call carries the
        // installation's one device token (GH-283): generated on first
        // use and kept in the Keychain, so the same installation keeps
        // ownership of its own jobs across launches.
        let tokens = DeviceTokenStore(storage: KeychainDeviceTokenStorage())
        // The account session (GH-312): the shared identity client of
        // the same backend, its session kept in the Keychain under the
        // backend's normalized endpoint string as the key. The client
        // may fail to construct for the same reason the lookup client
        // does; the account controls then fail a sign-in with
        // `account.error` instead of crashing at launch. Built before
        // the lookup client (ticket #398) so the job submits can present
        // its live account credential and report a 401 back to it.
        let identity = try? IdentityClient(deviceToken: { try tokens.token() })
        let accountSession = identity.map {
            MacAccountSession(client: $0,
                              store: KeychainSessionCredentialStore(),
                              backendKey: $0.baseURL.absoluteString)
        }
        let remote = try? PhraseMatchClient(lookupTransport: .jobs,
                                            deviceToken: { try tokens.token() },
                                            accountCredential: { await accountSession?.accountCredential() ?? nil },
                                            onAccountRejected: { await accountSession?.invalidate(credential: $0) })
        // The lookup history stays on this Mac (GH-293): completed
        // lookups are recorded into the local store, and the history
        // surface pages through it. Cards are still fetched from the
        // server by id — that route stays public — so the local client
        // keeps a reference to the remote client for `fetchCard`.
        let store = LocalHistoryStore(fileURL: LocalHistoryStore.defaultFileURL())
        let viewModel = LookupViewModel(client: remote, onCompleted: { phrase, card in
            // The record is fire-and-forget: a failed write must not fail
            // the lookup that already completed.
            Task {
                do {
                    try await store.record(cardID: card.id,
                                           phrase: phrase,
                                           sourceLanguage: card.content.source.language,
                                           lookedUpAt: Date())
                } catch {
                    Logger(subsystem: AppDefaults.bundleIdentifier, category: "history")
                        .error("Could not record lookup history: \(error.localizedDescription)")
                }
            }
        }, onFailed: { phrase, outcome in
            Task {
                do {
                    try await store.recordFailure(phrase: phrase,
                                                  outcome: outcome,
                                                  lookedUpAt: Date())
                } catch {
                    Logger(subsystem: AppDefaults.bundleIdentifier, category: "history")
                        .error("Could not record failed lookup history: \(error.localizedDescription)")
                }
            }
        })
        let historyViewModel = remote.map {
            HistoryViewModel(client: LocalHistoryClient(
                store: store,
                remote: $0,
                isSignedIn: { await accountSession?.accountCredential() != nil }))
        }
        self.init(viewModel: viewModel,
                  historyViewModel: historyViewModel,
                  accountSession: accountSession)
    }

    /// The application to restore keyboard focus to on dismiss. Refreshed on
    /// every show, so a repeat invocation coming from a *different* editor
    /// retargets the handoff; a repeat while PhraseMatch itself is frontmost
    /// keeps the recorded editor.
    private var previousApplication: NSRunningApplication?

    /// Whether the panel is currently visible (mirrors the policy).
    var isShowing: Bool { policy.isShowing }

    /// Test seam (T-011b review round 1): when set, `refitPanel` clamps to
    /// this rect instead of the visible frame of whatever display the
    /// process happens to be attached to, so the offscreen layout tests
    /// are deterministic and independent of the screen configuration.
    var visibleFrameOverride: NSRect?

    /// Show the panel, activate this app, and focus the phrase field.
    /// Showing an already-visible panel keeps its content (the typed phrase
    /// survives) and re-focuses the field instead of rebuilding the view.
    func show() {
        updateHandoffTarget()
        NSApp.activate()

        // The controller owns a single panel (see `ensurePanel`), so a fresh
        // open and a refocus of the already-visible panel take the same
        // path; only the visibility bookkeeping differs.
        _ = policy.show()
        let panel = ensurePanel()
        // Explicit panel invocation (T-013 review round 1 MUST_FIX 2):
        // every show resets to the lookup page and clears the history
        // selection. This is tied to the invocation itself, not to
        // `NSWindow.didBecomeKeyNotification`, because a hotkey press
        // while the panel is already key produces no window-key
        // notification.
        rootView?.showLookupPage()
        panel.makeKeyAndOrderFront(nil)
        // The panel may have been last sized on a different display;
        // re-fit and re-clamp it to this screen's visible frame.
        refitPanel()
        focusPhraseField()
        startEscapeMonitor()
        // Re-read the stored session on every invocation (GH-312), so a
        // sign-in completed elsewhere is reflected the next time the
        // writer opens the panel.
        refreshAccountState()
    }

    /// Hide the panel and give keyboard focus back to the application that
    /// invoked the panel. The single dismissal path shared by the Escape
    /// key and the panel's close button: it also cancels any in-flight
    /// lookup, so a dismissed lookup stops delivering and cannot consume a
    /// backend slot (plan §4). No-op when the panel is hidden.
    func dismiss() {
        guard policy.dismiss() else { return }
        stopEscapeMonitor()
        viewModel.cancel()

        let previous = previousApplication
        previousApplication = nil
        panel?.orderOut(nil)

        // Cooperative activation: hand control back to the invoking editor
        // so it regains keyboard focus without stealing it unconditionally.
        // Per Apple's cooperative-activation contract, when PhraseMatch is
        // still the active app it must first explicitly yield activation to
        // the editor; only then does the editor's activation request get
        // granted by the system.
        if let previous, !previous.isTerminated {
            if NSWorkspace.shared.frontmostApplication?.processIdentifier == ProcessInfo.processInfo.processIdentifier {
                NSApp.yieldActivation(to: previous)
            }
            previous.activate(from: .current)
        }
    }

    /// The panel's close button routes through `dismiss()` like Escape, so
    /// the visibility policy, Escape monitor, and handoff reference are all
    /// cleaned up on the same path. Returning `false` keeps the window alive
    /// for reuse; `dismiss()` orders it out.
    func windowShouldClose(_ sender: NSWindow) -> Bool {
        dismiss()
        return false
    }

    // MARK: - Panel management

    /// Create the panel and its content view on first use. Later shows reuse
    /// both, so the typed phrase survives a repeat invocation.
    ///
    /// Internal (not private) so the offscreen layout regression tests
    /// (T-012 review round 2) can build and size the panel without showing
    /// it on screen.
    func ensurePanel() -> LookupPanel {
        if let panel { return panel }

        let rootView = RootView(viewModel: viewModel,
                                historyViewModel: historyViewModel)
        // The account controls (GH-312): the sign-in press routes through
        // `startSignIn`, and the panel renders the build's real account
        // state as soon as it exists.
        rootView.onSignInTapped = { [weak self] in
            self?.startSignIn()
        }
        let panel = LookupPanel(
            contentRect: NSRect(x: 0, y: 0,
                                width: RootView.panelContentWidth, height: 120),
            styleMask: [.titled, .closable],
            backing: .buffered,
            defer: false
        )
        panel.isFloatingPanel = true
        panel.level = .floating
        panel.hidesOnDeactivate = false
        panel.isReleasedWhenClosed = false
        panel.title = AppDefaults.displayName
        panel.contentView = rootView
        panel.delegate = self
        self.rootView = rootView
        self.panel = panel

        // The result surface grows with the card content: re-fit the panel
        // to the view's current fitting size after every render, capped at
        // the current screen's visible frame (the result viewport scrolls
        // whatever overflow remains).
        rootView.onResize = { [weak self] in
            self?.refitPanel()
        }
        // Center first, then re-fit: `refitPanel` sizes and clamps the
        // origin last, so the initial geometry — and with a
        // `visibleFrameOverride`, the test geometry — does not depend on
        // which display `center()` picked.
        panel.center()
        refitPanel()
        renderAccountPanel()
        refreshAccountState()
        return panel
    }

    // MARK: - Account (GH-312)

    /// Mirror the account rendering state onto the panel's account
    /// controls. `signedIn` comes only from the session owner's state, so
    /// only a stored, live account session ever shows signed in.
    private func renderAccountPanel() {
        rootView?.renderAccount(AccountPanelState(signedIn: accountSignedIn,
                                                  inProgress: accountInProgress,
                                                  failed: accountFailed,
                                                  configured: !googleClientIdConfiguration.isEmpty))
    }

    /// Re-read the stored session and repaint the account controls with
    /// whatever the session owner says: a stored account session shows
    /// signed in, a stored anonymous credential does not. Makes no
    /// request beyond the store read.
    private func refreshAccountState() {
        guard let accountSession else {
            updateAccountSignedIn(false)
            return
        }
        Task {
            await accountSession.refresh()
            updateAccountSignedIn(await accountSession.state == .signedIn)
        }
    }

    /// Publish a new signed-in value, resetting the history list when the
    /// value actually changes so the next load comes from the other source.
    /// A history page already on screen loads from that source at once.
    private func updateAccountSignedIn(_ value: Bool) {
        if value != accountSignedIn {
            accountSignedIn = value
            historyViewModel?.reset()
            rootView?.reloadVisibleHistory()
        }
        renderAccountPanel()
    }

    /// Run one sign-in against the account session: the session owner
    /// mints the nonce and walks the exchange, and `idTokenProvider`
    /// supplies the ID token for the nonce it is handed (the account
    /// tests inject a fake; the production default fails until the Google
    /// SDK wiring lands).
    ///
    /// Publishes the attempt first, then the outcome: a cancellation of
    /// the Google prompt leaves nothing on screen, any other failure sets
    /// `account.error`, and a success needs no write here — the session
    /// owner's own state is what turns the controls signed in. A failure
    /// is never retried.
    private func startSignIn() {
        guard !accountInProgress else { return }
        accountInProgress = true
        accountFailed = false
        renderAccountPanel()

        guard let accountSession else {
            accountInProgress = false
            accountFailed = true
            renderAccountPanel()
            return
        }

        let provider = idTokenProvider
        // The task inherits this controller's main-actor context, so the
        // rendering state it writes is the same the AppKit path reads.
        Task {
            do {
                _ = try await accountSession.signIn(idToken: provider)
            } catch is GoogleSignInCancelled {
                // The user dismissed the prompt: not a failure, nothing
                // to show.
            } catch {
                accountFailed = true
            }
            accountInProgress = false
            updateAccountSignedIn(await accountSession.state == .signedIn)
        }
    }

    /// Re-fit the panel to its content size, capped at the current
    /// screen's visible frame so a tall card cannot push the panel off
    /// screen, then clamp the origin so the resized panel stays fully
    /// within that frame.
    ///
    /// Internal (not private) so the offscreen layout regression tests
    /// (T-012 review round 2) can exercise the sizing without showing the
    /// panel on screen.
    func refitPanel() {
        guard let panel, let rootView else { return }

        let visibleFrame = visibleFrameOverride
            ?? panel.screen?.visibleFrame
            ?? NSScreen.main?.visibleFrame
            ?? panel.frame
        // Window chrome (titlebar and border) above the content area.
        let chromeHeight = panel
            .frameRect(forContentRect: NSRect(x: 0, y: 0, width: 360, height: 0))
            .height
        let maxContentHeight = max(120, visibleFrame.height - chromeHeight)
        // Bound the panel *width* before measuring: the wrapped result
        // labels' intrinsic widths (single lines of long text) would
        // otherwise inflate the fitting width past the screen — observed
        // beyond 2,100 points for a long meaning — and clamping the window
        // origin cannot recover content hanging off both sides. Bounding
        // the width first also makes the labels wrap at the panel width,
        // so the height measured below reflects the wrapped layout.
        let maxContentWidth = min(RootView.panelContentWidth, visibleFrame.width)
        let intermediateHeight = min(max(rootView.frame.height, 120), maxContentHeight)
        panel.setContentSize(NSSize(width: maxContentWidth, height: intermediateHeight))
        rootView.layoutSubtreeIfNeeded()

        var size = rootView.fittingSize
        size.width = min(size.width, maxContentWidth)
        size.height = min(size.height, maxContentHeight)
        panel.setContentSize(size)

        // Keep the panel fully visible after the resize: `setContentSize`
        // anchors the bottom-left, so a growing panel could otherwise
        // extend past the top of the screen or off a smaller display.
        let frame = panel.frame
        let originX = min(max(frame.origin.x, visibleFrame.minX),
                          max(visibleFrame.minX, visibleFrame.maxX - frame.width))
        let originY = min(max(frame.origin.y, visibleFrame.minY),
                          max(visibleFrame.minY, visibleFrame.maxY - frame.height))
        panel.setFrameOrigin(NSPoint(x: originX, y: originY))
    }

    /// Focus the phrase field so a phrase can be typed immediately. Repeat
    /// invocations keep the existing text and select it, so the user can
    /// replace or continue it.
    private func focusPhraseField() {
        guard let panel, let field = rootView?.phraseField else { return }
        panel.makeFirstResponder(field)
        field.currentEditor()?.selectAll(nil)
    }

    /// Remember the application to restore focus to on dismiss. Called on
    /// every show: while another editor is frontmost it becomes (or stays)
    /// the handoff target, so invoking the hotkey from a second editor
    /// retargets the return path. While PhraseMatch itself is frontmost the
    /// recorded editor is kept, so repeated presses cannot overwrite it with
    /// PhraseMatch itself.
    private func updateHandoffTarget() {
        guard
            let frontmost = NSWorkspace.shared.frontmostApplication,
            frontmost.processIdentifier != ProcessInfo.processInfo.processIdentifier
        else { return }
        previousApplication = frontmost
    }

    // MARK: - Escape handling

    /// Watch for Escape, scoped to this panel: keys delivered while some
    /// other window or application is active are left untouched.
    private func startEscapeMonitor() {
        guard escapeMonitor == nil, let panel else { return }
        escapeMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            guard event.keyCode == escapeKeyCode, event.window === panel else { return event }
            MainActor.assumeIsolated {
                self?.dismiss()
            }
            return nil
        }
    }

    private func stopEscapeMonitor() {
        if let escapeMonitor {
            NSEvent.removeMonitor(escapeMonitor)
            self.escapeMonitor = nil
        }
    }
}