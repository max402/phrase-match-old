import AppKit
import Foundation
@testable import PhraseMatchCore
import Testing

@testable import PhraseMatchApp

/// Offscreen checks for the lookup panel's account controls (GH-312,
/// owner decision "312 A"): the `account.signIn` / `account.signedIn`
/// controls, the not-configured rendering of an empty Google client id,
/// and the failure and cancellation reporting around one sign-in.
///
/// The tests drive the real `PanelController` offscreen — `ensurePanel()`
/// builds the panel's content exactly as `show()` does — and locate the
/// controls by their panel tags (`account.signIn`, `account.signedIn`,
/// `account.error`, `account.notConfigured`), the same tags Android's
/// account section carries. Serialized like `PanelOpenSubmitTests`: each
/// test owns the app's key panel and its first responder.
@MainActor
@Suite(.serialized)
struct PanelAccountTests {

    /// AC3: an empty Google client id means the build is not configured
    /// for sign-in: the `account.signIn` button is shown but disabled,
    /// and `account.notConfigured` says so. The rendering survives the
    /// store refresh that follows the panel's construction.
    @Test func emptyClientIdDisablesSignIn() async throws {
        let store = InMemoryAccountStore()
        let accountSession = MacAccountSession(client: FakeAccountIdentityClient(),
                                               store: store,
                                               backendKey: "test-backend")
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         accountSession: accountSession,
                                         googleClientId: "")
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        // Wait for the post-construction store refresh to land, so the
        // assertion covers the settled rendering, not just the first
        // synchronous one.
        try await Self.waitFor("the stored session refresh to run") { store.didRead }

        let signIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        let notConfigured = try #require(Self.find(rootView, "account.notConfigured") as? NSTextField)
        #expect(!signIn.isHidden, "the sign-in button is gone while signed out")
        #expect(!signIn.isEnabled, "an empty client id must disable the sign-in button")
        #expect(!notConfigured.isHidden, "account.notConfigured is not visible")
        let signedIn = Self.find(rootView, "account.signedIn") as? NSTextField
        #expect(signedIn?.isHidden ?? true, "a stored anonymous state shows signed in")
    }

    /// The client id comes from `PHRASEMATCH_MACOS_GOOGLE_CLIENT_ID` on
    /// the default construction path. The process environment is not
    /// mutated: other suites construct `PanelController` without
    /// injecting a client id and would race a `setenv`.
    @Test func clientIdComesFromTheEnvironment() async throws {
        let environmentId = ProcessInfo.processInfo.environment[
            MacAccountSession.googleClientIDEnvironmentKey] ?? ""
        let controller = PanelController(viewModel: LookupViewModel(client: nil))
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        let signIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        let notConfigured = Self.find(rootView, "account.notConfigured") as? NSTextField
        if environmentId.isEmpty {
            #expect(!signIn.isEnabled,
                    "an empty environment client id must disable the button")
            #expect(!(notConfigured?.isHidden ?? true),
                    "an empty environment client id must show account.notConfigured")
        } else {
            #expect(signIn.isEnabled, "an environment client id must enable the button")
            #expect(notConfigured?.isHidden ?? true,
                    "the not-configured text shows despite an environment client id")
        }
    }

    /// The ticket's success example: a successful fake exchange shows
    /// `account.signedIn` and the sign-in button is gone — not disabled.
    /// The stored credential is the exchange's account session.
    @Test func successfulFakeExchangeShowsSignedInAndRemovesTheButton() async throws {
        let store = InMemoryAccountStore()
        let accountSession = MacAccountSession(client: FakeAccountIdentityClient(),
                                               store: store,
                                               backendKey: "test-backend")
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         accountSession: accountSession,
                                         googleClientId: "test-client-id",
                                         idTokenProvider: { _ in "fake-id-token" })
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        let signIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        #expect(signIn.isEnabled, "a configured build must enable the sign-in button")
        let notConfigured = Self.find(rootView, "account.notConfigured") as? NSTextField
        #expect(notConfigured?.isHidden ?? true,
                "a configured build says sign-in is not configured")

        // Press the control the way AppKit drives it.
        signIn.sendAction(signIn.action, to: signIn.target)

        try await Self.waitFor("the sign-in to land") {
            let signedInLabel = Self.find(rootView, "account.signedIn") as? NSTextField
            let currentSignIn = Self.find(rootView, "account.signIn") as? NSButton
            return signedInLabel?.isHidden == false && currentSignIn?.isHidden == true
        }

        let error = Self.find(rootView, "account.error") as? NSTextField
        #expect(error?.isHidden ?? true, "a successful sign-in shows an error")
        // The stored credential is the exchange's account session.
        let stored = try #require(try store.read(backendKey: "test-backend"))
        #expect(stored.isAccount)
        #expect(stored.credential == "account-credential")
    }

    /// A stored session can be either anonymous or an account session:
    /// only an account one shows `account.signedIn`. A stored anonymous
    /// credential leaves the sign-in button offered and enabled.
    @Test func storedAnonymousCredentialDoesNotShowSignedIn() async throws {
        let store = InMemoryAccountStore()
        store.seed(StoredSession(principalId: "anon-principal",
                                 credential: "anon-credential",
                                 expiresAt: Date(timeIntervalSinceNow: 86_400),
                                 isAccount: false))
        let accountSession = MacAccountSession(client: FakeAccountIdentityClient(),
                                               store: store,
                                               backendKey: "test-backend")
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         accountSession: accountSession,
                                         googleClientId: "test-client-id")
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        try await Self.waitFor("the stored session refresh to run") { store.didRead }

        let signedInLabel = Self.find(rootView, "account.signedIn") as? NSTextField
        let signIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        #expect(signedInLabel?.isHidden ?? true,
                "a stored anonymous credential shows signed in")
        #expect(!signIn.isHidden && signIn.isEnabled,
                "a stored anonymous credential must still offer sign-in")
    }

    /// A stored account session shows `account.signedIn` once the panel
    /// has read the store — the signed-in half of the same rule.
    @Test func storedAccountSessionShowsSignedIn() async throws {
        let store = InMemoryAccountStore()
        store.seed(StoredSession(principalId: "account-principal",
                                 credential: "account-credential",
                                 expiresAt: Date(timeIntervalSinceNow: 86_400),
                                 isAccount: true))
        let accountSession = MacAccountSession(client: FakeAccountIdentityClient(),
                                               store: store,
                                               backendKey: "test-backend")
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         accountSession: accountSession,
                                         googleClientId: "test-client-id")
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        // Wait for the refresh's rendering to flip the controls, not
        // just for the store read to happen.
        try await Self.waitFor("the refresh to render the account session") {
            let signedInLabel = Self.find(rootView, "account.signedIn") as? NSTextField
            return signedInLabel?.isHidden == false
        }

        let signedInLabel = try #require(Self.find(rootView, "account.signedIn") as? NSTextField)
        let signIn = Self.find(rootView, "account.signIn") as? NSButton
        #expect(!signedInLabel.isHidden, "a stored account session does not show signed in")
        #expect(signIn?.isHidden == true, "the sign-in button survives a signed-in session")
    }

    /// A failed exchange shows the generic `account.error`; the failure
    /// is not a cancellation, so it is not silent.
    @Test func failedExchangeShowsAccountError() async throws {
        let store = InMemoryAccountStore()
        let client = FakeAccountIdentityClient()
        client.exchangeFailure = IdentityClientError.unauthorized
        let accountSession = MacAccountSession(client: client,
                                               store: store,
                                               backendKey: "test-backend")
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         accountSession: accountSession,
                                         googleClientId: "test-client-id",
                                         idTokenProvider: { _ in "fake-id-token" })
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        let signIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        signIn.sendAction(signIn.action, to: signIn.target)

        try await Self.waitFor("the failure to render") {
            let error = Self.find(rootView, "account.error") as? NSTextField
            return error?.isHidden == false
        }

        let signedInLabel = Self.find(rootView, "account.signedIn") as? NSTextField
        #expect(signedInLabel?.isHidden ?? true, "a failed sign-in shows signed in")
        // The attempt is over: the button is offered again.
        let currentSignIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        #expect(!currentSignIn.isHidden && currentSignIn.isEnabled,
                "a failed sign-in leaves the button unusable")
    }

    /// User cancellation shows nothing: no `account.error`, no
    /// `account.signedIn`, and the button is offered again. The quiet
    /// window after the attempt's completion checkpoint proves no later
    /// event lights the error up.
    @Test func userCancellationShowsNothing() async throws {
        let store = InMemoryAccountStore()
        let accountSession = MacAccountSession(client: FakeAccountIdentityClient(),
                                               store: store,
                                               backendKey: "test-backend")
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         accountSession: accountSession,
                                         googleClientId: "test-client-id",
                                         idTokenProvider: { _ in throw GoogleSignInCancelled() })
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        let signIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        signIn.sendAction(signIn.action, to: signIn.target)
        // The attempt is in flight: the button is disabled while it runs.
        #expect(!signIn.isEnabled, "the sign-in button stays enabled mid-attempt")

        // The completion checkpoint: the attempt ended and the button is
        // offered again.
        try await Self.waitFor("the cancelled attempt to end") { signIn.isEnabled }

        // A bounded quiet window: nothing later may light the controls up.
        try? await Task.sleep(nanoseconds: 300_000_000)

        let error = Self.find(rootView, "account.error") as? NSTextField
        let signedInLabel = Self.find(rootView, "account.signedIn") as? NSTextField
        #expect(error?.isHidden ?? true, "a user cancellation shows an error")
        #expect(signedInLabel?.isHidden ?? true, "a user cancellation shows signed in")
    }

    /// AC1 (GH-350): a sign-in that finishes while the History page is
    /// visible keeps the lookup page's account controls hidden over it —
    /// none of `account.signIn`, `account.signedIn`, `account.notConfigured`
    /// and `account.error` may un-hide over the history page — and the
    /// return to lookup repaints the saved signed-in state.
    @Test func lateSignInKeepsHistoryPageFreeOfAccountControls() async throws {
        let store = InMemoryAccountStore()
        let accountSession = MacAccountSession(client: FakeAccountIdentityClient(),
                                               store: store,
                                               backendKey: "test-backend")
        // The ID token provider suspends until released, so the sign-in
        // attempt is still in flight when the History page opens.
        let gate = SuspendedIdTokenGate()
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         accountSession: accountSession,
                                         googleClientId: "test-client-id",
                                         idTokenProvider: { _ in await gate.token() })
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        // Start the sign-in, then open the History page mid-attempt.
        let signIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        signIn.sendAction(signIn.action, to: signIn.target)
        rootView.historyButton.performClick(nil)
        #expect(!rootView.historyView.isHidden, "the history page did not open")

        // Release the provider: the exchange lands while History shows.
        gate.release()

        try await Self.waitFor("the late sign-in to store the account session") {
            (try? store.read(backendKey: "test-backend"))?.isAccount == true
        }

        // The bounded quiet window `userCancellationShowsNothing` uses:
        // no later event may un-hide a control over the history page.
        try? await Task.sleep(nanoseconds: 300_000_000)

        for tag in ["account.signIn",
                    "account.signedIn",
                    "account.notConfigured",
                    "account.error"] {
            let view = Self.find(rootView, tag)
            #expect(view?.isHidden ?? true, "\(tag) is visible over the history page")
        }

        // The return path repaints the saved state: the signed-in label
        // is visible on the lookup page.
        rootView.showLookupPage()

        let signedInLabel = try #require(
            Self.find(rootView, "account.signedIn") as? NSTextField)
        #expect(!signedInLabel.isHidden,
                "returning from history does not show the signed-in label")
    }

    // MARK: - Helpers

    /// Find the control carrying a panel tag, searching the whole view
    /// tree the way the tags address it.
    private static func find(_ root: NSView, _ tag: String) -> NSView? {
        if root.identifier?.rawValue == tag { return root }
        for subview in root.subviews {
            if let found = find(subview, tag) { return found }
        }
        return nil
    }

    /// Poll a condition on the main actor until it holds or the timeout
    /// elapses; the controller's account tasks run on the main actor, so
    /// suspending here lets them advance.
    ///
    /// The budget is generous on purpose: the whole Swift suite runs in
    /// parallel, and when every suite starts at once the shared main actor
    /// is congested enough that the controller's post-construction refresh
    /// task has been observed taking well over 5 seconds on a hosted
    /// runner before later tests clear the congestion. The condition is
    /// still asserted; only the ceiling grew.
    private static func waitFor(_ description: String,
                                timeout: TimeInterval = 30,
                                until condition: @MainActor () -> Bool) async throws {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if condition() { return }
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
        Issue.record("timed out waiting for \(description)")
        throw WaitTimedOut()
    }
}

/// Stops a panel test after `waitFor` records a timeout, so later
/// assertions do not run against a stale UI.
private struct WaitTimedOut: Error {}

// MARK: - Fakes

// The core test target's identity fakes are private to that module's
// test file, so this target carries its own minimal copies.

/// The fake identity client behind the panel's account session: the
/// exchange answers with an account session unless configured to fail.
private final class FakeAccountIdentityClient: MacIdentityClient, @unchecked Sendable {
    var expiresAt = Date(timeIntervalSinceNow: 30 * 86_400)
    var exchangeFailure: (any Error)?

    func createAnonymous() async throws -> IssuedSession {
        IssuedSession(principalId: "anon-principal",
                      credential: "anon-credential",
                      expiresAt: expiresAt)
    }

    func googleNonce(credential: String) async throws -> IssuedNonce {
        IssuedNonce(nonce: "nonce-1", expiresAt: expiresAt)
    }

    func exchangeGoogle(credential: String, idToken: String) async throws -> IssuedSession {
        if let exchangeFailure { throw exchangeFailure }
        return IssuedSession(principalId: "account-principal",
                             credential: "account-credential",
                             expiresAt: expiresAt)
    }
}

/// An ID token provider that suspends until the test releases it, so a
/// sign-in attempt stays in flight across a page navigation (GH-350).
/// The continuation is registered under the same lock as the release, so
/// a release that races the suspension parks neither waiter nor token.
private final class SuspendedIdTokenGate: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<String, Never>?
    private var released = false

    func token() async -> String {
        await withCheckedContinuation { continuation in
            lock.lock()
            if released {
                lock.unlock()
                continuation.resume(returning: "fake-id-token")
            } else {
                self.continuation = continuation
                lock.unlock()
            }
        }
    }

    func release() {
        lock.lock()
        released = true
        let parked = continuation
        continuation = nil
        lock.unlock()
        parked?.resume(returning: "fake-id-token")
    }
}

/// The in-memory credential store: one session per backend key, and a
/// flag the tests wait on to know the panel read the store.
private final class InMemoryAccountStore: MacSessionCredentialStore, @unchecked Sendable {
    private let lock = NSLock()
    private var sessions: [String: StoredSession] = [:]

    /// True once the panel's refresh has read the store.
    private(set) var didRead = false

    func seed(_ session: StoredSession, backendKey: String = "test-backend") {
        lock.lock()
        sessions[backendKey] = session
        lock.unlock()
    }

    func read(backendKey: String) throws -> StoredSession? {
        lock.lock()
        didRead = true
        defer { lock.unlock() }
        return sessions[backendKey]
    }

    func write(backendKey: String, session: StoredSession) throws {
        lock.lock()
        sessions[backendKey] = session
        lock.unlock()
    }

    func clear(backendKey: String) throws {
        lock.lock()
        sessions.removeValue(forKey: backendKey)
        lock.unlock()
    }
}
