import Foundation
@testable import PhraseMatchCore
import Testing

// MARK: - Fixtures

private let cardIDA = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
private let cardIDB = UUID(uuidString: "8d2e6f10-4b73-4a91-b5c8-02e4f6a7d913")!

/// A fresh, empty history file inside a per-test temporary directory.
private func temporaryFileURL() -> URL {
    FileManager.default.temporaryDirectory
        .appendingPathComponent("LocalHistoryStoreTests-\(UUID().uuidString)",
                                isDirectory: true)
        .appendingPathComponent("history.json")
}

/// A minimal completed card for the remote-card fixture.
private func makeCard(id: UUID) -> CardEnvelope {
    CardEnvelope(
        id: id,
        revision: 1,
        updatedAt: Date(timeIntervalSince1970: 1_765_446_300),
        provenance: CardProvenance(origin: .generated),
        content: CardContent(
            source: CardSource(phrase: "делать из мухи слона", language: "ru"),
            meaning: "To blow up a trivial matter into a big issue.",
            targets: [],
            usageNotes: [],
            origin: CardOrigin(status: "imagery", note: "Shared tall-tale imagery.")
        )
    )
}

// MARK: - Recording remote client

/// A `HistoryClient` that counts its calls: `fetchHistory` answers with a
/// marked page (it must never be reached through `LocalHistoryClient`),
/// `fetchCard` answers with the fixture card (it must be reached exactly
/// once, forwarded).
private final class RecordingHistoryClient: HistoryClient, @unchecked Sendable {
    private let lock = NSLock()
    private var recordedHistoryCalls: [(limit: Int?, before: String?)] = []
    private var recordedCardCalls: [UUID] = []

    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        recordHistoryCall(limit: limit, before: before)
        // Distinguishable from anything the local store produces.
        return HistoryPage(
            items: [HistoryItem(id: "999",
                                cardId: cardIDB,
                                phrase: "remote page",
                                sourceLanguage: "en",
                                lookedUpAt: Date())],
            nextBefore: "999"
        )
    }

    func fetchCard(id: UUID) async throws -> FetchedCard {
        recordCardCall(id)
        return FetchedCard(card: makeCard(id: id), etag: "\"1\"")
    }

    // The lock regions live in synchronous helpers: `NSLock` is
    // unavailable directly from asynchronous contexts.
    private func recordHistoryCall(limit: Int?, before: String?) {
        lock.lock()
        recordedHistoryCalls.append((limit, before))
        lock.unlock()
    }

    private func recordCardCall(_ id: UUID) {
        lock.lock()
        recordedCardCalls.append(id)
        lock.unlock()
    }

    var historyCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return recordedHistoryCalls.count
    }

    var cardCalls: [UUID] {
        lock.lock(); defer { lock.unlock() }
        return recordedCardCalls
    }
}

// MARK: - Tests

/// GH-293: the Mac lookup history is kept on the Mac.
@Suite
struct LocalHistoryStoreTests {

    /// AC1: entries recorded through one store are returned newest first
    /// (highest id first) by a second store opened on the same file, with
    /// decimal ids continuing from the highest stored id.
    @Test func entriesSurviveReopeningNewestFirst() async throws {
        let fileURL = temporaryFileURL()
        let first = LocalHistoryStore(fileURL: fileURL)
        try await first.record(cardID: cardIDA,
                               phrase: "Один",
                               sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 100))
        try await first.record(cardID: cardIDB,
                               phrase: "Два",
                               sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 200))

        let second = LocalHistoryStore(fileURL: fileURL)
        let page = await second.page(limit: nil, before: nil)
        #expect(page.items.map(\.id) == ["2", "1"])
        #expect(page.items.map(\.phrase) == ["Два", "Один"])
        #expect(page.items.map(\.cardId) == [cardIDB, cardIDA])
        #expect(page.items.map(\.sourceLanguage) == ["ru", "ru"])
        #expect(page.nextBefore == nil)
    }

    /// AC2: paging two entries with limit 1 returns id "2" with
    /// `nextBefore` "2", then id "1" with `nextBefore` nil — the exclusive
    /// cursor mirrors the server contract the view model already pages by.
    @Test func pagesWithAnExclusiveCursor() async throws {
        let store = LocalHistoryStore(fileURL: temporaryFileURL())
        try await store.record(cardID: cardIDA,
                               phrase: "Один",
                               sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 100))
        try await store.record(cardID: cardIDB,
                               phrase: "Два",
                               sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 200))

        let firstPage = await store.page(limit: 1, before: nil)
        #expect(firstPage.items.map(\.id) == ["2"])
        #expect(firstPage.items.map(\.phrase) == ["Два"])
        #expect(firstPage.nextBefore == "2")

        let secondPage = await store.page(limit: 1, before: "2")
        #expect(secondPage.items.map(\.id) == ["1"])
        #expect(secondPage.items.map(\.phrase) == ["Один"])
        #expect(secondPage.nextBefore == nil)
    }

    /// AC3: a missing file and a file containing `not json` both read as
    /// an empty page with `nextBefore` nil.
    @Test func missingOrUnreadableFileIsEmpty() async throws {
        let fileURL = temporaryFileURL()

        let missing = await LocalHistoryStore(fileURL: fileURL)
            .page(limit: nil, before: nil)
        #expect(missing.items.isEmpty)
        #expect(missing.nextBefore == nil)

        try FileManager.default.createDirectory(
            at: fileURL.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try Data("not json".utf8).write(to: fileURL)

        let undecodable = await LocalHistoryStore(fileURL: fileURL)
            .page(limit: nil, before: nil)
        #expect(undecodable.items.isEmpty)
        #expect(undecodable.nextBefore == nil)

        // Recording over the corrupted file starts fresh from "1".
        try await LocalHistoryStore(fileURL: fileURL)
            .record(cardID: cardIDA,
                    phrase: "Один",
                    sourceLanguage: "ru",
                    lookedUpAt: Date())
        let afterRecovery = await LocalHistoryStore(fileURL: fileURL)
            .page(limit: nil, before: nil)
        #expect(afterRecovery.items.map(\.id) == ["1"])
        #expect(afterRecovery.items.map(\.phrase) == ["Один"])
    }

    /// AC4: `LocalHistoryClient.fetchHistory` pages from the local store
    /// and makes no call on the remote client; `fetchCard` is forwarded to
    /// the remote client exactly once.
    @Test func historyIsLocalAndCardsAreRemote() async throws {
        let store = LocalHistoryStore(fileURL: temporaryFileURL())
        try await store.record(cardID: cardIDA,
                               phrase: "Один",
                               sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 100))

        let remote = RecordingHistoryClient()
        let client = LocalHistoryClient(store: store, remote: remote)

        let page = try await client.fetchHistory(limit: nil, before: nil)
        #expect(page.items.map(\.id) == ["1"])
        #expect(page.items.map(\.phrase) == ["Один"])
        #expect(page.nextBefore == nil)
        #expect(remote.historyCallCount == 0)

        let fetched = try await client.fetchCard(id: cardIDB)
        #expect(fetched.card == makeCard(id: cardIDB))
        #expect(fetched.etag == "\"1\"")
        #expect(remote.cardCalls == [cardIDB])
    }

    @Test func recordsAFailedLookupWithOutcome() async throws {
        let store = LocalHistoryStore(fileURL: temporaryFileURL())
        try await store.recordFailure(phrase: "закручивание гаек",
                                      outcome: "provider_timeout",
                                      lookedUpAt: Date(timeIntervalSince1970: 100))
        let page = await store.page(limit: nil, before: nil)
        #expect(page.items.count == 1)
        #expect(page.items[0].cardId == nil)
        #expect(page.items[0].sourceLanguage == nil)
        #expect(page.items[0].outcome == "provider_timeout")
        // Blank and over-long phrases write nothing.
        try await store.recordFailure(phrase: "  ", outcome: "busy",
                                      lookedUpAt: Date(timeIntervalSince1970: 101))
        try await store.recordFailure(phrase: String(repeating: "а", count: 161),
                                      outcome: "busy",
                                      lookedUpAt: Date(timeIntervalSince1970: 102))
        #expect((await store.page(limit: nil, before: nil)).items.count == 1)
        #expect(HistoryOutcome.local("interrupted") == "no_response")
        #expect(HistoryOutcome.local("provider_timeout") == "provider_timeout")
    }

    @Test func itemWithoutOutcomeReadsAsCompleted() async throws {
        let fileURL = temporaryFileURL()
        let directory = fileURL.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        // A legacy entry written by the plain encoder: numeric date, no outcome.
        let json = #"[{"id":"1","cardId":"\#(cardIDA.uuidString)","phrase":"Один","sourceLanguage":"ru","lookedUpAt":100.0}]"#
        try Data(json.utf8).write(to: fileURL)
        let page = await LocalHistoryStore(fileURL: fileURL).page(limit: nil, before: nil)
        #expect(page.items.count == 1)
        #expect(page.items[0].outcome == "completed")
    }

    @Test func signedOutHistoryMakesNoRemoteCall() async throws {
        let store = LocalHistoryStore(fileURL: temporaryFileURL())
        try await store.record(cardID: cardIDA, phrase: "Один", sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 100))
        let remote = RecordingHistoryClient()
        let client = LocalHistoryClient(store: store, remote: remote,
                                        isSignedIn: { false })
        let page = try await client.fetchHistory(limit: nil, before: nil)
        #expect(page.items.map(\.phrase) == ["Один"])
        #expect(remote.historyCallCount == 0)
    }

    @Test func signedInHistoryComesFromTheServer() async throws {
        let store = LocalHistoryStore(fileURL: temporaryFileURL())
        try await store.record(cardID: cardIDA, phrase: "local", sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 100))
        let remote = RecordingHistoryClient()
        let client = LocalHistoryClient(store: store, remote: remote,
                                        isSignedIn: { true })
        let page = try await client.fetchHistory(limit: nil, before: nil)
        #expect(page.items.map(\.phrase) == ["remote page"])
        #expect(remote.historyCallCount == 1)
    }

    @Test func rejectedServerHistoryFallsBackToLocal() async throws {
        let store = LocalHistoryStore(fileURL: temporaryFileURL())
        try await store.record(cardID: cardIDA, phrase: "local", sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 100))
        let remote = RejectingHistoryClient()
        let client = LocalHistoryClient(store: store, remote: remote,
                                        isSignedIn: { true })
        let page = try await client.fetchHistory(limit: nil, before: nil)
        #expect(page.items.map(\.phrase) == ["local"])
        #expect(remote.historyCallCount == 1)
    }

    @Test func rejectedLaterPageFallsBackToLocalFirstPage() async throws {
        let store = LocalHistoryStore(fileURL: temporaryFileURL())
        try await store.record(cardID: cardIDA, phrase: "Один", sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 100))
        try await store.record(cardID: cardIDB, phrase: "Два", sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 200))
        let remote = FirstPageThenRejectingHistoryClient()
        let client = LocalHistoryClient(store: store, remote: remote,
                                        isSignedIn: { true })

        let firstPage = try await client.fetchHistory(limit: 1, before: nil)
        #expect(firstPage.items.map(\.phrase) == ["remote page"])
        #expect(firstPage.nextBefore == "999")
        #expect(remote.historyCallCount == 1)

        // Page two is answered 401: the list restarts from the local
        // first page, not the server page plus local rows.
        let secondPage = try await client.fetchHistory(limit: 1, before: "999")
        #expect(secondPage.items.map(\.phrase) == ["Два"])
        #expect(secondPage.nextBefore == "2")
        #expect(remote.historyCallCount == 2)

        // The source stays local: the next page comes from the store
        // without another remote call.
        let thirdPage = try await client.fetchHistory(limit: 1, before: "2")
        #expect(thirdPage.items.map(\.phrase) == ["Один"])
        #expect(remote.historyCallCount == 2)
    }

    @Test func signedOutLaterPageFallsBackToLocalFirstPage() async throws {
        let store = LocalHistoryStore(fileURL: temporaryFileURL())
        try await store.record(cardID: cardIDA, phrase: "local", sourceLanguage: "ru",
                               lookedUpAt: Date(timeIntervalSince1970: 100))
        let remote = RecordingHistoryClient()
        let signedIn = SignInFlag(true)
        let client = LocalHistoryClient(store: store, remote: remote,
                                        isSignedIn: { signedIn.get() })

        let firstPage = try await client.fetchHistory(limit: nil, before: nil)
        #expect(firstPage.items.map(\.phrase) == ["remote page"])

        signedIn.set(false)
        let secondPage = try await client.fetchHistory(limit: nil, before: "999")
        #expect(secondPage.items.map(\.phrase) == ["local"])
        #expect(remote.historyCallCount == 1)
    }
}

/// A mutable signed-in flag for `isSignedIn` closures.
private final class SignInFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Bool
    init(_ value: Bool) { self.value = value }
    func get() -> Bool { lock.lock(); defer { lock.unlock() }; return value }
    func set(_ newValue: Bool) { lock.lock(); value = newValue; lock.unlock() }
}

/// A remote history client answering the first page, then 401 on every
/// later page.
private final class FirstPageThenRejectingHistoryClient: HistoryClient, @unchecked Sendable {
    private let lock = NSLock()
    private var calls = 0
    var historyCallCount: Int { lock.lock(); defer { lock.unlock() }; return calls }
    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        guard nextCallNumber() == 1 else {
            throw PhraseMatchClientError.http(status: 401, error: nil)
        }
        return HistoryPage(
            items: [HistoryItem(id: "999",
                                cardId: cardIDB,
                                phrase: "remote page",
                                sourceLanguage: "en",
                                lookedUpAt: Date())],
            nextBefore: "999"
        )
    }
    func fetchCard(id: UUID) async throws -> FetchedCard {
        throw PhraseMatchClientError.http(status: 401, error: nil)
    }

    private func nextCallNumber() -> Int {
        lock.lock()
        defer { lock.unlock() }
        calls += 1
        return calls
    }
}

/// A remote history client whose every page is a 401.
private final class RejectingHistoryClient: HistoryClient, @unchecked Sendable {
    private let lock = NSLock()
    private var calls = 0
    var historyCallCount: Int { lock.lock(); defer { lock.unlock() }; return calls }
    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        recordCall()
        throw PhraseMatchClientError.http(status: 401, error: nil)
    }

    private func recordCall() {
        lock.lock(); calls += 1; lock.unlock()
    }
    func fetchCard(id: UUID) async throws -> FetchedCard {
        throw PhraseMatchClientError.http(status: 401, error: nil)
    }
}