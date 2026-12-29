import AppKit
import Foundation
@testable import PhraseMatchCore
import Testing
@testable import PhraseMatchApp

@MainActor
@Suite(.serialized)
struct PanelHistoryAccountTests {

    @Test func failedRowFetchesNoCard() async throws {
        let epoch = Date(timeIntervalSince1970: 1_765_446_300)
        let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let client = CountingHistoryClient(page: HistoryPage(items: [
            HistoryItem(id: "2", cardId: cardID, phrase: "новая",
                        sourceLanguage: "ru", lookedUpAt: epoch),
            HistoryItem(id: "1", cardId: nil, phrase: "сбой",
                        sourceLanguage: nil, lookedUpAt: epoch,
                        outcome: "invalid_request"),
        ], nextBefore: nil))
        let historyModel = HistoryViewModel(client: client)
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         historyViewModel: historyModel)
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)
        rootView.historyButton.performClick(nil)
        await historyModel.runningListTask?.value
        let historyView = rootView.historyView
        #expect(historyView.rowStack.arrangedSubviews.count == 2)
        let failedRow = try #require(historyView.rowStack.arrangedSubviews[1] as? NSButton)
        #expect((failedRow.accessibilityLabel() ?? "").contains("Failed: invalid_request"))
        failedRow.performClick(nil)
        try? await Task.sleep(nanoseconds: 50_000_000)
        #expect(client.cardCallCount == 0)
        #expect(historyModel.cardState == .idle)
    }

    @Test func accountChangeResetsTheList() async throws {
        let epoch = Date(timeIntervalSince1970: 1_765_446_300)
        let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
        let client = CountingHistoryClient(page: HistoryPage(items: [
            HistoryItem(id: "1", cardId: cardID, phrase: "старая",
                        sourceLanguage: "ru", lookedUpAt: epoch),
        ], nextBefore: nil))
        let historyModel = HistoryViewModel(client: client)
        historyModel.refresh()
        await historyModel.runningListTask?.value
        #expect(historyModel.listState.items.count == 1)

        let store = MemorySessionStore()
        let accountSession = MacAccountSession(client: FakeIdentity(),
                                               store: store,
                                               backendKey: "test-backend")
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         historyViewModel: historyModel,
                                         accountSession: accountSession,
                                         googleClientId: "test-client-id",
                                         idTokenProvider: { _ in "fake-id-token" })
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)
        let signIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        signIn.sendAction(signIn.action, to: signIn.target)
        try await Self.waitFor("the history list to reset on sign-in") {
            historyModel.listState.items.isEmpty && !historyModel.listState.isLoading
        }
    }

    @Test func accountChangeReloadsTheVisibleHistoryPage() async throws {
        let client = CountingHistoryClient(page: HistoryPage(items: [], nextBefore: nil))
        let historyModel = HistoryViewModel(client: client)
        let accountSession = MacAccountSession(client: FakeIdentity(),
                                               store: MemorySessionStore(),
                                               backendKey: "test-backend")
        let gate = SuspendedIdTokenGate()
        let controller = PanelController(viewModel: LookupViewModel(client: nil),
                                         historyViewModel: historyModel,
                                         accountSession: accountSession,
                                         googleClientId: "test-client-id",
                                         idTokenProvider: { _ in await gate.token() })
        controller.visibleFrameOverride = PanelOpenSubmitTests.fixedVisibleFrame
        let panel = controller.ensurePanel()
        let rootView = try #require(panel.contentView as? RootView)

        // The sign-in button is hidden on the History page, so start the
        // attempt first and let it land once that page is on screen.
        let signIn = try #require(Self.find(rootView, "account.signIn") as? NSButton)
        signIn.sendAction(signIn.action, to: signIn.target)
        rootView.historyButton.performClick(nil)
        await historyModel.runningListTask?.value
        #expect(client.historyCallCount == 1)

        gate.release()
        try await Self.waitFor("the visible history page to reload on sign-in") {
            client.historyCallCount == 2
        }
    }

    private static func find(_ root: NSView, _ tag: String) -> NSView? {
        if root.identifier?.rawValue == tag { return root }
        for subview in root.subviews {
            if let found = find(subview, tag) { return found }
        }
        return nil
    }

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

private struct WaitTimedOut: Error {}

private final class CountingHistoryClient: HistoryClient, @unchecked Sendable {
    private let lock = NSLock()
    private let page: HistoryPage
    private var cardCalls = 0
    var cardCallCount: Int { lock.lock(); defer { lock.unlock() }; return cardCalls }

    private var historyCalls = 0
    var historyCallCount: Int { lock.lock(); defer { lock.unlock() }; return historyCalls }

    init(page: HistoryPage) { self.page = page }

    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        recordHistoryCall()
        return page
    }

    private func recordHistoryCall() {
        lock.lock(); historyCalls += 1; lock.unlock()
    }

    func fetchCard(id: UUID) async throws -> FetchedCard {
        recordCardCall()
        throw PhraseMatchClientError.http(status: 500, error: nil)
    }

    private func recordCardCall() {
        lock.lock(); cardCalls += 1; lock.unlock()
    }
}

private final class FakeIdentity: MacIdentityClient, @unchecked Sendable {
    func createAnonymous() async throws -> IssuedSession {
        IssuedSession(principalId: "anon", credential: "anon-credential",
                      expiresAt: Date(timeIntervalSinceNow: 86_400))
    }
    func googleNonce(credential: String) async throws -> IssuedNonce {
        IssuedNonce(nonce: "nonce-1", expiresAt: Date(timeIntervalSinceNow: 86_400))
    }
    func exchangeGoogle(credential: String, idToken: String) async throws -> IssuedSession {
        IssuedSession(principalId: "account", credential: "account-credential",
                      expiresAt: Date(timeIntervalSinceNow: 86_400))
    }
}

private final class MemorySessionStore: MacSessionCredentialStore, @unchecked Sendable {
    private let lock = NSLock()
    private var sessions: [String: StoredSession] = [:]
    func read(backendKey: String) throws -> StoredSession? {
        lock.lock(); defer { lock.unlock() }; return sessions[backendKey]
    }
    func write(backendKey: String, session: StoredSession) throws {
        lock.lock(); sessions[backendKey] = session; lock.unlock()
    }
    func clear(backendKey: String) throws {
        lock.lock(); sessions.removeValue(forKey: backendKey); lock.unlock()
    }
}
