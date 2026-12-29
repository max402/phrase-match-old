import Foundation
import Testing
@testable import PhraseMatch
@testable import PhraseMatchCore

// MARK: - Controlled delivery

/// A `CardEditClient` whose responses are controlled call by call: each
/// `fetchCard`/`saveCard` call registers its continuation, and the test decides
/// which card — or which failure — each call receives, and when. This is the
/// gate that makes the open, save, conflict and reload paths deterministic,
/// and its call record is what "exactly one automatic re-read" and "no second
/// automatic PUT" are counted against.
private final class GatedCardEditClient: CardEditClient, @unchecked Sendable {
    private let lock = NSLock()
    private var fetchContinuations: [CheckedContinuation<FetchedCard, any Error>] = []
    private var saveContinuations: [CheckedContinuation<FetchedCard, any Error>] = []
    private var recordedFetchCalls: [UUID] = []
    private var recordedSaveCalls: [(id: UUID, revision: Int, content: CardContent)] = []

    /// The absolute call index stays stable: continuations are never removed,
    /// and a resumed index is skipped rather than resumed twice.
    private var resumedFetches: Set<Int> = []
    private var resumedSaves: Set<Int> = []

    func fetchCard(id: UUID) async throws -> FetchedCard {
        try await withCheckedThrowingContinuation { continuation in
            self.lock.lock()
            self.recordedFetchCalls.append(id)
            self.fetchContinuations.append(continuation)
            self.lock.unlock()
        }
    }

    func saveCard(id: UUID, revision: Int, content: CardContent) async throws -> FetchedCard {
        try await withCheckedThrowingContinuation { continuation in
            self.lock.lock()
            self.recordedSaveCalls.append((id: id, revision: revision, content: content))
            self.saveContinuations.append(continuation)
            self.lock.unlock()
        }
    }

    /// The card IDs every `fetchCard` call requested, in call order.
    var fetchCalls: [UUID] {
        lock.lock(); defer { lock.unlock() }
        return recordedFetchCalls
    }

    /// The `(id, revision, content)` arguments of every `saveCard` call, in
    /// call order — the PUTs the coordinator actually put on the wire, so a
    /// conflict that re-PUT by itself shows up here.
    var saveCalls: [(id: UUID, revision: Int, content: CardContent)] {
        lock.lock(); defer { lock.unlock() }
        return recordedSaveCalls
    }

    var fetchCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return recordedFetchCalls.count
    }

    var saveCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return recordedSaveCalls.count
    }

    /// Answer the fetch. Without an explicit index the *oldest still-suspended*
    /// call is answered: a test drives its fetches in order, and a resumed
    /// index would otherwise silently answer nothing and leave the next call
    /// parked until a timeout.
    func completeFetch(_ card: FetchedCard, call index: Int? = nil) {
        if let continuation = takeFetch(at: index) {
            continuation.resume(returning: card)
        }
    }

    func failFetch(_ error: any Error, call index: Int? = nil) {
        if let continuation = takeFetch(at: index) {
            continuation.resume(throwing: error)
        }
    }

    /// Answer the save, oldest still-suspended call first (see `completeFetch`).
    func completeSave(_ card: FetchedCard, call index: Int? = nil) {
        if let continuation = takeSave(at: index) {
            continuation.resume(returning: card)
        }
    }

    func failSave(_ error: any Error, call index: Int? = nil) {
        if let continuation = takeSave(at: index) {
            continuation.resume(throwing: error)
        }
    }

    private func takeFetch(
        at index: Int? = nil
    ) -> CheckedContinuation<FetchedCard, any Error>? {
        lock.lock(); defer { lock.unlock() }
        let candidate = index ?? nextPending(resumedFetches)
        guard fetchContinuations.indices.contains(candidate),
              !resumedFetches.contains(candidate)
        else { return nil }
        resumedFetches.insert(candidate)
        return fetchContinuations[candidate]
    }

    private func takeSave(
        at index: Int? = nil
    ) -> CheckedContinuation<FetchedCard, any Error>? {
        lock.lock(); defer { lock.unlock() }
        let candidate = index ?? nextPending(resumedSaves)
        guard saveContinuations.indices.contains(candidate),
              !resumedSaves.contains(candidate)
        else { return nil }
        resumedSaves.insert(candidate)
        return saveContinuations[candidate]
    }

    private func nextPending(_ resumed: Set<Int>) -> Int {
        var candidate = 0
        while resumed.contains(candidate) { candidate += 1 }
        return candidate
    }

    /// Resume every continuation that is still gated, with `card`: no fake
    /// request outlives its test, so a test that ends with a fetch or save
    /// still suspended cannot leak the coordinator's task into the next one.
    func drainRemainingGates(with card: FetchedCard) {
        lock.lock()
        let pendingFetches = enumeratedUnresumed(fetchContinuations, resumed: resumedFetches)
        let pendingSaves = enumeratedUnresumed(saveContinuations, resumed: resumedSaves)
        for index in fetchContinuations.indices { resumedFetches.insert(index) }
        for index in saveContinuations.indices { resumedSaves.insert(index) }
        lock.unlock()
        for continuation in pendingFetches { continuation.resume(returning: card) }
        for continuation in pendingSaves { continuation.resume(returning: card) }
    }

    private func enumeratedUnresumed<T>(
        _ continuations: [T], resumed: Set<Int>
    ) -> [T] {
        continuations.enumerated()
            .filter { !resumed.contains($0.offset) }
            .map(\.element)
    }
}

/// The store half of the seam: a counted snapshot upsert, a counted
/// `recordCompletion` — the one write a *lookup* earns and a correction must
/// never reach — and the device history both writes produce.
private final class FakeCardStore: CardStore, @unchecked Sendable {
    private let lock = NSLock()
    private var snapshots: [UUID: CardEnvelope] = [:]
    private var upsertedCards: [CardEnvelope] = []
    private var recordedCompletions: [CardEnvelope] = []
    private var entries: [DeviceHistoryEntry] = []

    var upserts: [CardEnvelope] {
        lock.lock(); defer { lock.unlock() }
        return upsertedCards
    }

    /// Completions the store was asked to record: a correction's zero is the
    /// point (GH-69: the correction stays independent of history insertion).
    var completions: [CardEnvelope] {
        lock.lock(); defer { lock.unlock() }
        return recordedCompletions
    }

    // The asynchronous methods keep their locking in synchronous helpers:
    // `NSLock` is unavailable in asynchronous contexts, so a lock taken
    // inside one of these would not compile — and a lock held across a
    // suspension would not be harmless either.

    func card(id: UUID) async throws -> CardEnvelope? { snapshot(withID: id) }

    func card(phrase: String) async throws -> CardEnvelope? {
        snapshot(forPhrase: phrase)
    }

    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) async throws {
        commit(card: card, submittedPhrase: submittedPhrase, completedAt: completedAt)
    }

    func upsert(_ card: CardEnvelope) async throws {
        remember(card)
    }

    func deviceHistory() async throws -> [DeviceHistoryEntry] { readEntries() }

    private func remember(_ card: CardEnvelope) {
        lock.lock(); defer { lock.unlock() }
        upsertedCards.append(card)
        snapshots[card.id] = card
    }

    private func snapshot(withID id: UUID) -> CardEnvelope? {
        lock.lock(); defer { lock.unlock() }
        return snapshots[id]
    }

    private func snapshot(forPhrase phrase: String) -> CardEnvelope? {
        lock.lock(); defer { lock.unlock() }
        return snapshots.values.first { $0.content.source.phrase == phrase }
    }

    private func commit(card: CardEnvelope, submittedPhrase: String, completedAt: Date) {
        lock.lock(); defer { lock.unlock() }
        recordedCompletions.append(card)
        entries.append(DeviceHistoryEntry(id: UUID(), cardID: card.id,
                                          phrase: submittedPhrase, completedAt: completedAt, outcome: "completed"))
        snapshots[card.id] = card
    }

    private func readEntries() -> [DeviceHistoryEntry] {
        lock.lock(); defer { lock.unlock() }
        return entries
    }

    func mergeServerHistory(_ page: HistoryPage) async throws {}

    func serverHistory() async throws -> [HistoryItem] { [] }
}

/// The store half of the delivery tests whose snapshot write must stay
/// observable mid-flight: every `upsert` parks on a continuation the test
/// releases, and the recorded upserts stay countable. The other members are
/// unused by delivery — they answer trivially so the protocol is complete.
private final class GatedUpsertCardStore: CardStore, @unchecked Sendable {
    private let lock = NSLock()
    private var upsertedCards: [CardEnvelope] = []
    private var pendingUpserts: [CheckedContinuation<Void, Never>] = []

    var upserts: [CardEnvelope] {
        lock.lock(); defer { lock.unlock() }
        return upsertedCards
    }

    var upsertCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return upsertedCards.count
    }

    func upsert(_ card: CardEnvelope) async throws {
        await withCheckedContinuation {
            (continuation: CheckedContinuation<Void, Never>) in
            self.lock.lock()
            self.upsertedCards.append(card)
            self.pendingUpserts.append(continuation)
            self.lock.unlock()
        }
    }

    /// Let every parked write finish.
    func releaseUpserts() {
        lock.lock()
        let parked = pendingUpserts
        pendingUpserts = []
        lock.unlock()
        for continuation in parked { continuation.resume() }
    }

    func card(id: UUID) async throws -> CardEnvelope? { nil }

    func card(phrase: String) async throws -> CardEnvelope? { nil }

    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) async throws {}

    func deviceHistory() async throws -> [DeviceHistoryEntry] { [] }

    func mergeServerHistory(_ page: HistoryPage) async throws {}

    func serverHistory() async throws -> [HistoryItem] { [] }
}

/// The connectivity flag a testable initializer reads: an open made while it
/// says offline sends no request at all.
private final class Connectivity: @unchecked Sendable {
    private let lock = NSLock()
    private var disconnected: Bool

    init(disconnected: Bool = false) { self.disconnected = disconnected }

    var isOffline: Bool {
        get {
            lock.lock(); defer { lock.unlock() }
            return disconnected
        }
        set {
            lock.lock(); defer { lock.unlock() }
            disconnected = newValue
        }
    }
}

/// The `onSaved` deliveries, counted and kept: "passes the saved card to the
/// active screen" is a recorded callback, not an inference.
private final class SavedCards: @unchecked Sendable {
    private let lock = NSLock()
    private var cards: [CardEnvelope] = []

    func append(_ card: CardEnvelope) {
        lock.lock(); cards.append(card); lock.unlock()
    }

    var all: [CardEnvelope] {
        lock.lock(); defer { lock.unlock() }
        return cards
    }
}

/// A coordinator under test: one gated client, one counted store, one
/// connectivity flag, one delivery sink.
@MainActor
private final class Harness {
    let client = GatedCardEditClient()
    let store = FakeCardStore()
    let connectivity: Connectivity
    let saved = SavedCards()
    let coordinator: CardEditorCoordinator

    init(offline: Bool = false) {
        // Locals rather than the properties: the closures the coordinator
        // keeps capture these values, not `self`, so the coordinator can be
        // built by an initializer that has not finished with `self` yet — and
        // neither closure keeps the harness alive through the coordinator.
        let connectivity = Connectivity(disconnected: offline)
        let savedBox = saved
        self.connectivity = connectivity
        coordinator = CardEditorCoordinator(
            client: client, store: store,
            isOffline: { connectivity.isOffline },
            onSaved: { card in savedBox.append(card) })
    }

    var state: CardEditState { coordinator.state }

    /// Open and drive the gated fetch to a successful initial open.
    func openToEditing(_ card: CardEnvelope) async throws {
        coordinator.open(cardID: card.id)
        try await awaitFetchCall(count: 1)
        client.completeFetch(FetchedCard(card: card, etag: "\"\(card.revision)\""))
        try await waitUntil("the editor to reach editing") {
            self.coordinator.state.phase == .editing
        }
        await settle()
    }

    func awaitFetchCall(count: Int) async throws {
        try await waitUntil("the client to be asked for fetch \(count)") {
            self.client.fetchCallCount >= count
        }
    }

    func awaitSaveCall(count: Int = 1) async throws {
        try await waitUntil("the client to be asked for save \(count)") {
            self.client.saveCallCount >= count
        }
    }
}

// MARK: - Shared vectors

/// One save outcome from `contract/fixtures/mobile/edit-scenarios.json`, with
/// the ADR 0001 field meanings: `currentRevision` is the revision the client
/// holds after the save (the PUT's returned card on a 200, the single
/// automatic re-read's card on a 412, nil when that re-read failed),
/// `draftRetained` says the user's draft survives, and `canResubmit` says the
/// conflict may be retried explicitly.
private struct EditScenario: Decodable, Sendable {
    let id: String
    let baseRevision: Int
    let putStatus: Int
    let currentRevision: Int?
    let structureMatches: Bool
    let draftRetained: Bool
    let canResubmit: Bool
}

/// Resolves the bundle these tests were loaded from, so the fixture lookup
/// never falls back to the host app's bundle.
private final class EditFixtureToken: NSObject {}

// MARK: - Helpers

/// The card every scenario and most tests open.
private let editorCardID = UUID(uuidString: "3E100000-0000-0000-0000-000000000001")!

/// A different card, for the supersession test.
private let otherCardID = UUID(uuidString: "3E100000-0000-0000-0000-000000000002")!

private func variant(prefix: String, index: Int) -> CardVariant {
    CardVariant(phrase: "\(prefix) variant \(index)",
                register: "neutral",
                closenessNote: "\(prefix) closeness \(index)",
                example: "\(prefix) example \(index).")
}

/// A valid, editable card: the structure the form can represent, every
/// required field populated, and a source the validator accepts verbatim.
private func card(id: UUID = editorCardID, revision: Int,
                  englishVariantCount: Int = 1,
                  meaning: String = "The stored meaning.") -> CardEnvelope {
    CardEnvelope(
        id: id,
        revision: revision,
        updatedAt: Date(timeIntervalSince1970: 1_700_000_000 + Double(revision)),
        provenance: CardProvenance(origin: .generated, provider: "fake",
                                   model: "fake-deterministic",
                                   promptVersion: "poc-1"),
        content: CardContent(
            source: CardSource(phrase: "делать из мухи слона", language: "ru"),
            meaning: meaning,
            targets: [
                CardTarget(language: "de",
                           variants: [variant(prefix: "German", index: 1)],
                           warnings: []),
                CardTarget(language: "en",
                           variants: (1...englishVariantCount).map {
                               variant(prefix: "English", index: $0)
                           },
                           warnings: []),
            ],
            usageNotes: [],
            origin: CardOrigin(status: "imagery", note: "An origin note.")))
}

/// The user's edit: a text change within the fixed structure, the only kind
/// the form can make.
private func editedDraft(of card: CardEnvelope,
                         meaning: String = "My correction.") -> CardContent {
    var content = card.content
    content.meaning = meaning
    return content
}

/// A URL inside the fixtures folder the test bundle carries.
private func fixtureFile(_ relativePath: String) throws -> URL {
    let resources = try #require(Bundle(for: EditFixtureToken.self).resourceURL,
                                 "the test bundle carries no resources")
    return resources.appending(path: relativePath)
}

/// The shared edit vectors, in the order the file lists them.
private func loadEditScenarios() throws -> [EditScenario] {
    let data = try Data(contentsOf: fixtureFile("fixtures/mobile/edit-scenarios.json"))
    return try JSONDecoder().decode([EditScenario].self, from: data)
}

private func waitUntil(_ what: String, iterations: Int = 400,
                       _ condition: @MainActor @escaping () async throws -> Bool) async throws {
    for round in 0..<iterations {
        if try await condition() { return }
        await Task.yield()
        if round % 16 == 15 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
    if try await condition() { return }
    Issue.record("timed out waiting for \(what)")
}

/// Let everything already queued on the main actor run, so a callback the
/// harness queued behind the current turn has landed before the test reads
/// what it changed.
@MainActor
private func settle(rounds: Int = 24) async {
    for round in 0..<rounds {
        await Task.yield()
        if round % 4 == 3 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
}

/// A fresh private container for one test's database, removed when the test
/// finishes.
private func newContainer() -> URL {
    let container = FileManager.default.temporaryDirectory
        .appendingPathComponent("card-editor-\(UUID().uuidString)", isDirectory: true)
    try? FileManager.default.createDirectory(at: container, withIntermediateDirectories: true)
    return container
}

/// A transport that answers each request with the next staged response and
/// remembers every request and body it was handed, so the exchange the
/// contract describes — one PUT, one automatic re-read, one explicit retry —
/// is a count and a header comparison rather than an inference.
private final class ScriptedProtocol: URLProtocol {
    nonisolated(unsafe) static var requests: [URLRequest] = []
    nonisolated(unsafe) static var bodies: [Data] = []
    nonisolated(unsafe) static var responses:
        [(status: Int, headers: [String: String], body: Data)] = []

    static func reset(responses: [(status: Int, headers: [String: String], body: Data)]) {
        requests = []
        bodies = []
        ScriptedProtocol.responses = responses
    }

    override class func canInit(with request: URLRequest) -> Bool {
        let scheme = request.url?.scheme
        return scheme == "http" || scheme == "https"
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        ScriptedProtocol.requests.append(request)
        ScriptedProtocol.bodies.append(Self.body(of: request))
        let staged = ScriptedProtocol.responses.isEmpty
            ? (status: 500, headers: ["Content-Type": "application/json"], body: Data())
            : ScriptedProtocol.responses.removeFirst()
        let url = request.url ?? URL(string: "http://127.0.0.1:8080")!
        let response = HTTPURLResponse(url: url, statusCode: staged.status,
                                       httpVersion: "HTTP/1.1",
                                       headerFields: staged.headers)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: staged.body)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}

    /// The request body, whether the transport handed it over whole or as a
    /// stream.
    private static func body(of request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        var data = Data()
        let capacity = 4096
        var buffer = [UInt8](repeating: 0, count: capacity)
        while stream.hasBytesAvailable {
            let read = stream.read(&buffer, maxLength: capacity)
            guard read > 0 else { break }
            data.append(contentsOf: buffer[0..<read])
        }
        return data
    }
}

private func json(_ card: CardEnvelope) throws -> Data {
    try WireCoding.makeEncoder().encode(card)
}

// MARK: - The suite

/// The iOS correction-state adapter: the shared edit vectors it must satisfy,
/// and the draft seeding, offline open, retirement and snapshot-delivery
/// behaviours around them.
///
/// Delivery is gated call by call rather than raced against a network, so
/// every ordering the vectors name — a conflict whose re-read is the client's
/// alone, a save result queued behind a cancellation, a delivery landing after
/// the editor was retired — is a step the test performs rather than a window
/// it hopes to hit. One test runs the same coordinator over a real
/// `PhraseMatchClient` on a scripted transport and a real SQLite store, so the
/// automatic re-read the contract describes is checked against the requests
/// the wire actually saw.
@MainActor
@Suite("CardEditorCoordinator")
struct CardEditorCoordinatorTests {

    // MARK: The shared edit vectors

    /// All four #60 edit scenarios (GH-69): every row of
    /// `edit-scenarios.json`, driven through the coordinator and read back as
    /// the coordinator's own observables.
    ///
    /// The mapping the rows assert:
    /// - `draftRetained` — the coordinator's `draft` is the user's edit after
    ///   the outcome (a 412 keeps it; a 200 consumes it into the saved card's
    ///   content);
    /// - `currentRevision` — the revision the coordinator holds afterwards:
    ///   `state.submitRevision`, and the re-read card in
    ///   `state.persistedForReview` when the client's single automatic
    ///   re-read found one;
    /// - `structureMatches` — `structureMatchesPersisted`;
    /// - `canResubmit` — an explicit `save()` after the outcome puts exactly
    ///   one more PUT on the wire, and only for the one 412 row that holds a
    ///   newer revision and a matching structure;
    /// - and for every row: the automatic path is one PUT and no coordinator
    ///   GET of its own — the single re-read belongs to the client's `PUT`
    ///   (counted in the real-client test below), so the coordinator's fetch
    ///   record still shows only the initial open.
    @Test("The four edit scenarios from the shared vectors hold")
    func allEditScenariosHold() async throws {
        let scenarios = try loadEditScenarios()
        #expect(scenarios.map(\.id) == [
            "successful-save",
            "stale-save-reread-succeeded",
            "stale-save-reread-failed",
            "stale-save-structure-changed",
        ])

        for scenario in scenarios {
            let harness = Harness()
            defer {
                // No gated request outlives its scenario: whatever is still
                // suspended ends with the opened card, and the coordinator's
                // tasks finish on the main actor.
                harness.client.drainRemainingGates(
                    with: FetchedCard(card: card(revision: scenario.baseRevision),
                                      etag: "\"\(scenario.baseRevision)\""))
            }
            let original = card(revision: scenario.baseRevision)
            try await harness.openToEditing(original)
            let edit = editedDraft(of: original)
            harness.coordinator.draft = edit

            harness.coordinator.save()
            try await harness.awaitSaveCall()
            // The draft was built from `baseRevision`, so that is the exact
            // strong precondition the PUT carries (ADR 0001, `baseRevision`).
            #expect(harness.client.saveCalls.last?.revision == scenario.baseRevision,
                    "scenario \(scenario.id): the PUT did not carry the base revision")

            switch (scenario.putStatus, scenario.currentRevision) {
            case (200, let advanced?):
                // The PUT succeeded and returned the card at the next
                // revision; the coordinator adopts it. The returned content
                // is distinct from the submitted edit, so "the draft adopts
                // the returned content" cannot pass by the coordinator never
                // re-seeding at all.
                let saved = card(revision: advanced,
                                 meaning: "Saved elsewhere: \(edit.meaning)")
                harness.client.completeSave(
                    FetchedCard(card: saved, etag: "\"\(advanced)\""))
                try await waitUntil("scenario \(scenario.id) to save") {
                    harness.coordinator.state.phase == .saved
                }
                try await waitUntil("scenario \(scenario.id) to reach the screen") {
                    !harness.saved.all.isEmpty
                }
                await settle()
                #expect(harness.coordinator.draft == saved.content,
                        "scenario \(scenario.id): the saved card did not re-seed the draft")
                #expect(harness.state.submitRevision == advanced,
                        "scenario \(scenario.id): the revision did not advance")
                #expect(harness.state.persistedForReview == nil,
                        "scenario \(scenario.id): a save left a card on review")
                #expect(harness.saved.all == [saved],
                        "scenario \(scenario.id): the save did not reach the screen")
                #expect(harness.store.upserts == [saved],
                        "scenario \(scenario.id): the save did not upsert the snapshot")
                #expect(harness.store.completions.isEmpty,
                        "scenario \(scenario.id): the correction wrote history")
            case (412, let currentRevision?):
                // The client's single automatic re-read found a newer card.
                // A diverged structure is only knowable from that card, so
                // this is the row that carries the second variant.
                let diverged = scenario.structureMatches == false
                let reRead = card(revision: currentRevision,
                                  englishVariantCount: diverged ? 2 : 1,
                                  meaning: "Someone else rewrote it.")
                harness.client.failSave(
                    PhraseMatchClientError.conflict(current: reRead))
                try await waitUntil("scenario \(scenario.id) to conflict") {
                    harness.coordinator.state.phase == .conflict
                }
                await settle()
                #expect(harness.coordinator.draft == edit,
                        "scenario \(scenario.id): the conflict did not keep the draft")
                #expect(harness.state.persistedForReview == reRead,
                        "scenario \(scenario.id): the re-read card is not on review")
                #expect(harness.state.submitRevision == currentRevision,
                        "scenario \(scenario.id): the submission revision did not follow the re-read")
                #expect(harness.coordinator.structureMatchesPersisted == scenario.structureMatches,
                        "scenario \(scenario.id): the structure verdict is wrong")
                #expect(harness.saved.all.isEmpty,
                        "scenario \(scenario.id): a conflict delivered a card")
            case (412, nil):
                // The conflict is real but the re-read failed: no fresh
                // revision is held, submission is blocked until a reload, and
                // the draft is kept.
                harness.client.failSave(
                    PhraseMatchClientError.conflict(current: nil))
                try await waitUntil("scenario \(scenario.id) to conflict") {
                    harness.coordinator.state.phase == .conflict
                }
                await settle()
                #expect(harness.coordinator.draft == edit,
                        "scenario \(scenario.id): the conflict did not keep the draft")
                #expect(harness.state.persistedForReview == nil,
                        "scenario \(scenario.id): a failed re-read put a card on review")
                #expect(harness.state.submitRevision == scenario.baseRevision,
                        "scenario \(scenario.id): the submission revision moved without a re-read")
                #expect(harness.coordinator.structureMatchesPersisted == scenario.structureMatches,
                        "scenario \(scenario.id): the structure verdict is wrong")
                #expect(harness.coordinator.canReload,
                        "scenario \(scenario.id): a failed re-read offered no reload")
            default:
                Issue.record("scenario \(scenario.id): unhandled putStatus \(scenario.putStatus)")
            }

            // The vector's draft-retention verdict, read off the live
            // draft: it is the user's exact edit on every row that says the
            // draft is retained, and on the successful-save row the returned
            // content has replaced it (the returned content is distinct
            // from the edit, and the adoption is checked in the 200 branch).
            #expect((harness.coordinator.draft == edit) == scenario.draftRetained,
                    "scenario \(scenario.id): the draft-retention verdict is wrong")

            // The automatic path is exactly one PUT: whatever the outcome,
            // nothing re-submits by itself.
            #expect(harness.client.saveCallCount == 1,
                    "scenario \(scenario.id): the automatic path sent \(harness.client.saveCallCount) PUTs")
            // And the coordinator issues no GET of its own after the conflict:
            // the one automatic re-read happened inside the client's `PUT`.
            #expect(harness.client.fetchCallCount == 1,
                    "scenario \(scenario.id): the coordinator added \(harness.client.fetchCallCount - 1) re-read GET(s)")

            // `canResubmit`: eligibility to retry the conflict explicitly —
            // exactly the one 412 row with a newer revision held and a
            // structure that still matches, never on a 200 (nothing to
            // retry), never after a failed re-read, never on a diverged
            // structure.
            let conflictShown = harness.state.phase == .conflict
            #expect(harness.coordinator.canSubmit == scenario.canResubmit || !conflictShown,
                    "scenario \(scenario.id): canSubmit is \(harness.coordinator.canSubmit), the vector says \(scenario.canResubmit)")
            if scenario.canResubmit {
                // The retry is a new explicit PUT against the fresh revision,
                // carrying the retained draft.
                harness.coordinator.save()
                try await harness.awaitSaveCall(count: 2)
                #expect(harness.client.saveCalls.last?.revision == scenario.currentRevision,
                        "scenario \(scenario.id): the retry did not carry the fresh revision")
                #expect(harness.client.saveCalls.last?.content == edit,
                        "scenario \(scenario.id): the retry did not carry the retained draft")
            } else if conflictShown {
                // Blocked: an explicit save puts nothing on the wire.
                harness.coordinator.save()
                await settle()
                #expect(harness.client.saveCallCount == 1,
                        "scenario \(scenario.id): a blocked resubmission still PUT")
            }
        }
    }

    // MARK: AC1 — exactly one automatic re-read on a stale PUT

    /// A stale PUT surfaces as a conflict that carries the client's one
    /// re-read; the coordinator adds no GET and no second PUT of its own, and
    /// an explicit reload is the one further fetch the user can ask for.
    @Test("A stale PUT costs one client re-read, zero coordinator GETs, and one explicit reload fetch")
    func stalePutTriggersNoCoordinatorRefetch() async throws {
        let harness = Harness()
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(revision: 3), etag: "\"3\""))
        }
        let original = card(revision: 3)
        try await harness.openToEditing(original)
        let edit = editedDraft(of: original)
        harness.coordinator.draft = edit

        harness.coordinator.save()
        try await harness.awaitSaveCall()
        let reRead = card(revision: 4, meaning: "Someone else rewrote it.")
        harness.client.failSave(PhraseMatchClientError.conflict(current: reRead))
        try await waitUntil("the conflict to land") {
            harness.coordinator.state.phase == .conflict
        }
        await settle()
        #expect(harness.client.fetchCallCount == 1,
                "the coordinator re-read the card on its own")
        #expect(harness.client.saveCallCount == 1,
                "a 412 triggered a second automatic PUT")
        #expect(harness.state.persistedForReview == reRead)
        #expect(harness.coordinator.draft == edit)

        // The explicit reload is a separate path: exactly one further GET,
        // and the draft is untouched by it.
        harness.coordinator.reloadCurrent()
        try await harness.awaitFetchCall(count: 2)
        harness.client.completeFetch(
            FetchedCard(card: reRead, etag: "\"4\""))
        try await waitUntil("the reload to land") {
            harness.coordinator.state.phase == .reloaded
        }
        await settle()
        #expect(harness.client.fetchCallCount == 2,
                "the reload fetched more than once")
        #expect(harness.coordinator.draft == edit,
                "the reload did not keep the draft")
    }

    /// The same rule end to end over the real client and a real store: a stale
    /// PUT costs the client's one automatic re-read GET and nothing else, the
    /// retry is the user's explicit second PUT against the fresh revision, and
    /// the whole exchange is four requests in contract order.
    @Test("The real client re-reads a stale PUT exactly once and the correction leaves no history")
    func realClientStalePutExchange() async throws {
        let original = card(revision: 3)
        let reRead = card(revision: 4, meaning: "Someone else rewrote it.")
        let edit = editedDraft(of: original)
        // The returned content is distinct from the submitted edit, so the
        // re-seed check at the end cannot pass by the coordinator never
        // adopting the response.
        let saved = card(revision: 5, meaning: "Saved elsewhere: \(edit.meaning)")

        let conflictBody = Data(
            #"{"code":"precondition_failed","message":"stale revision","retryable":true}"#.utf8)
        ScriptedProtocol.reset(responses: [
            (200, ["Content-Type": "application/json", "ETag": "\"3\""], try json(original)),
            (412, ["Content-Type": "application/json"], conflictBody),
            (200, ["Content-Type": "application/json", "ETag": "\"4\""], try json(reRead)),
            (200, ["Content-Type": "application/json", "ETag": "\"5\""], try json(saved)),
        ])

        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ScriptedProtocol.self]
        let session = URLSession(configuration: configuration)
        let client = try PhraseMatchClient(baseURLString: "http://127.0.0.1:8080",
                                           session: session)

        let container = newContainer()
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let store = try SQLiteCardStore(databaseURL: databaseURL,
                                        backendKey: "http://127.0.0.1:8080")

        let savedCards = SavedCards()
        let coordinator = CardEditorCoordinator(client: client, store: store,
                                                onSaved: { card in savedCards.append(card) })

        coordinator.open(cardID: editorCardID)
        try await waitUntil("the open to reach editing") {
            coordinator.state.phase == .editing
        }
        coordinator.draft = edit
        coordinator.save()
        try await waitUntil("the stale PUT to surface the conflict") {
            coordinator.state.phase == .conflict
        }
        await settle()

        let staleExchange = ScriptedProtocol.requests
        let staleMethods = staleExchange.map { $0.httpMethod ?? "none" }
        #expect(staleMethods == ["GET", "PUT", "GET"],
                "the stale save sent \(staleMethods)")
        #expect(staleExchange[1].value(forHTTPHeaderField: "If-Match") == "\"3\"",
                "the first PUT did not carry the base revision")
        // Both card reads bypass the local cache: the re-read the conflict
        // review shows must be the stored card, not a cached revision.
        #expect(staleExchange[2].cachePolicy == PhraseMatchClient.currentCardCachePolicy,
                "the automatic re-read reused a cached response")
        #expect(coordinator.state.persistedForReview == reRead,
                "the conflict does not hold the re-read card")
        #expect(coordinator.draft == edit, "the conflict did not keep the draft")
        #expect(coordinator.canSubmit, "a matching-structure conflict offered no retry")
        #expect(savedCards.all.isEmpty, "the conflict delivered a card")

        // The retry is the user's explicit PUT, against the fresh revision,
        // carrying the retained draft.
        coordinator.save()
        try await waitUntil("the correction to save") {
            coordinator.state.phase == .saved
        }
        await settle()

        let exchange = ScriptedProtocol.requests
        let methods = exchange.map { $0.httpMethod ?? "none" }
        #expect(methods == ["GET", "PUT", "GET", "PUT"],
                "the whole exchange sent \(methods)")
        #expect(exchange[3].value(forHTTPHeaderField: "If-Match") == "\"4\"",
                "the retry did not carry the re-read revision")
        let sentContent = try WireCoding.makeDecoder()
            .decode(CardContent.self, from: ScriptedProtocol.bodies[3])
        #expect(sentContent == edit, "the retry did not carry the retained draft")

        try await waitUntil("the saved snapshot to land in the store") {
            (try await store.card(id: editorCardID)) == saved
        }
        let history = try await store.deviceHistory()
        #expect(history.isEmpty, "the correction wrote \(history.count) device-history rows")
        try await waitUntil("the saved card to reach the screen") {
            !savedCards.all.isEmpty
        }
        #expect(savedCards.all == [saved], "the screen did not receive the saved card")
        #expect(coordinator.draft == saved.content,
                "the saved card did not re-seed the draft")
    }

    // MARK: AC2 — a changed structure blocks direct resubmission

    /// A conflict whose re-read diverged keeps the draft, blocks the blind
    /// resubmission at every door — the flag, the structure verdict, and an
    /// explicit `save()` — and the way back is re-opening onto the current
    /// card and re-applying the correction to it.
    @Test("A changed structure prevents direct resubmission until the draft is re-applied")
    func changedStructureBlocksDirectResubmission() async throws {
        let harness = Harness()
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(revision: 3), etag: "\"3\""))
        }
        let original = card(revision: 3)
        try await harness.openToEditing(original)
        let edit = editedDraft(of: original)
        harness.coordinator.draft = edit

        harness.coordinator.save()
        try await harness.awaitSaveCall()
        let diverged = card(revision: 4, englishVariantCount: 2,
                            meaning: "Someone else rewrote it.")
        harness.client.failSave(PhraseMatchClientError.conflict(current: diverged))
        try await waitUntil("the conflict to land") {
            harness.coordinator.state.phase == .conflict
        }
        await settle()

        #expect(harness.coordinator.draft == edit,
                "the conflict did not keep the draft for manual recovery")
        #expect(!harness.coordinator.structureMatchesPersisted,
                "the diverged structure passed the guard")
        #expect(!harness.coordinator.canSubmit,
                "a diverged structure offered direct resubmission")
        harness.coordinator.save()
        await settle()
        #expect(harness.client.saveCallCount == 1,
                "the blocked resubmission still PUT")

        // A reload keeps the draft and the divergence: reviewing the fresh
        // card does not silently make a structurally different draft eligible.
        harness.coordinator.reloadCurrent()
        try await harness.awaitFetchCall(count: 2)
        harness.client.completeFetch(FetchedCard(card: diverged, etag: "\"4\""))
        try await waitUntil("the reload to land") {
            harness.coordinator.state.phase == .reloaded
        }
        await settle()
        #expect(harness.coordinator.draft == edit, "the reload did not keep the draft")
        #expect(!harness.coordinator.canSubmit,
                "a reload made a diverged draft eligible")

        // The way back: re-open onto the current card, which seeds the draft
        // from it, then re-apply the correction and submit against revision 4.
        harness.coordinator.open(cardID: editorCardID)
        try await harness.awaitFetchCall(count: 3)
        harness.client.completeFetch(FetchedCard(card: diverged, etag: "\"4\""))
        try await waitUntil("the re-open to reach editing") {
            harness.coordinator.state.phase == .editing
                && harness.coordinator.state.submitRevision == 4
        }
        await settle()
        #expect(harness.coordinator.draft == diverged.content,
                "the re-open did not seed the draft from the current card")
        #expect(harness.coordinator.canSubmit,
                "the re-opened draft is not eligible")

        var reapplied = diverged.content
        reapplied.meaning = "My correction, re-applied."
        harness.coordinator.draft = reapplied
        harness.coordinator.save()
        try await harness.awaitSaveCall(count: 2)
        #expect(harness.client.saveCalls.last?.revision == 4,
                "the re-applied correction did not carry the fresh revision")
        #expect(harness.client.saveCalls.last?.content == reapplied)
        harness.client.completeSave(
            FetchedCard(card: card(revision: 5, meaning: reapplied.meaning),
                        etag: "\"5\""))
        try await waitUntil("the re-applied correction to save") {
            harness.coordinator.state.phase == .saved
        }
        await settle()
    }

    // MARK: AC3 — the saved correction upserts a snapshot, adds no history

    /// A successful save upserts the saved card's snapshot into the store and
    /// hands it to the screen exactly once — and never touches device history:
    /// the correction is a second look at the same lookup, not a second
    /// lookup.
    @Test("A saved correction upserts the snapshot with zero new history entries")
    func successfulSaveUpsertsSnapshotWithoutHistory() async throws {
        let harness = Harness()
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(revision: 3), etag: "\"3\""))
        }
        let original = card(revision: 3)
        try await harness.openToEditing(original)
        let edit = editedDraft(of: original)
        harness.coordinator.draft = edit

        harness.coordinator.save()
        try await harness.awaitSaveCall()
        #expect(harness.client.saveCalls.last?.revision == 3,
                "the PUT did not carry the opened revision")
        #expect(harness.client.saveCalls.last?.content == edit,
                "the PUT did not carry the latest local edits")

        let saved = card(revision: 4, meaning: edit.meaning)
        harness.client.completeSave(FetchedCard(card: saved, etag: "\"4\""))
        try await waitUntil("the save to land") {
            harness.coordinator.state.phase == .saved
        }
        try await waitUntil("the saved card to reach the screen") {
            !harness.saved.all.isEmpty
        }
        await settle()

        #expect(harness.saved.all == [saved],
                "the screen received \(harness.saved.all.count) cards")
        #expect(harness.store.upserts == [saved],
                "the snapshot upsert is \(harness.store.upserts.count), expected one")
        #expect(harness.store.completions.isEmpty,
                "the correction wrote a completion")
        let history = try await harness.store.deviceHistory()
        #expect(history.isEmpty,
                "the correction wrote \(history.count) device-history rows")
        #expect(harness.coordinator.draft == saved.content,
                "the successful save did not re-seed the draft")
        #expect(harness.state.submitRevision == 4,
                "the saved revision was not adopted")
    }

    // MARK: AC4 — retired callbacks cannot update the active editor

    /// Cancel retires the editor: the in-flight save's late success neither
    /// repaints the state nor delivers the snapshot or the `onSaved` callback.
    @Test("A cancelled editor drops the late save, its snapshot and its callback")
    func cancelDiscardsLateSaveCallbacks() async throws {
        let harness = Harness()
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(revision: 3), etag: "\"3\""))
        }
        let original = card(revision: 3)
        try await harness.openToEditing(original)
        harness.coordinator.draft = editedDraft(of: original)

        harness.coordinator.save()
        try await harness.awaitSaveCall()
        harness.coordinator.cancel()
        await settle()
        #expect(harness.state.phase == .idle, "cancel did not reset the state")
        #expect(harness.coordinator.draft == nil, "cancel did not clear the draft")
        #expect(!harness.coordinator.canSubmit)

        // The late success arrives after the retirement: it lands nowhere.
        let saved = card(revision: 4)
        harness.client.completeSave(FetchedCard(card: saved, etag: "\"4\""))
        await settle()
        #expect(harness.state.phase == .idle,
                "a retired editor was repainted by a late save")
        #expect(harness.coordinator.draft == nil,
                "a retired editor grew a draft back")
        #expect(harness.saved.all.isEmpty,
                "a retired editor delivered \(harness.saved.all.count) cards")
        #expect(harness.store.upserts.isEmpty,
                "a retired editor upserted a snapshot")
    }

    /// Opening another card supersedes the running save: the old card's late
    /// success reaches neither the new screen nor the store nor the callback.
    @Test("A superseded open drops the old card's late save")
    func supersededOpenDropsTheLateSave() async throws {
        let harness = Harness()
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(revision: 3), etag: "\"3\""))
        }
        let cardA = card(id: editorCardID, revision: 3)
        let cardB = card(id: otherCardID, revision: 7)
        try await harness.openToEditing(cardA)
        harness.coordinator.draft = editedDraft(of: cardA)

        harness.coordinator.save()
        try await harness.awaitSaveCall()
        #expect(harness.client.saveCalls.last?.id == editorCardID)

        // The user moves to another card while the first save is in flight.
        harness.coordinator.open(cardID: otherCardID)
        try await harness.awaitFetchCall(count: 2)
        harness.client.completeFetch(FetchedCard(card: cardB, etag: "\"7\""))
        try await waitUntil("the second card to open") {
            harness.coordinator.state.cardID == otherCardID
                && harness.coordinator.state.phase == .editing
        }
        await settle()
        #expect(harness.coordinator.draft == cardB.content)

        // The first card's late success: it belongs to a retired editor.
        let lateSaved = card(id: editorCardID, revision: 4)
        harness.client.completeSave(FetchedCard(card: lateSaved, etag: "\"4\""))
        await settle()
        #expect(harness.state.cardID == otherCardID,
                "the superseded save repainted the screen")
        #expect(harness.coordinator.draft == cardB.content,
                "the superseded save re-seeded the draft")
        #expect(harness.saved.all.isEmpty,
                "the superseded save delivered a card")
        #expect(harness.store.upserts.isEmpty,
                "the superseded save upserted a snapshot")
    }

    /// An offline replacement open retires the previous card's in-flight
    /// save too: connectivity drops before the switch, so B's open is
    /// blocked, and A's late success — arriving after B is already blocked —
    /// repaints neither the blocked state nor the store nor the callback.
    @Test("An offline replacement open retires the prior card's in-flight save")
    func offlineReplacementOpenRetiresThePriorSave() async throws {
        let harness = Harness()
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(id: editorCardID, revision: 3),
                                  etag: "\"3\""))
        }
        let cardA = card(id: editorCardID, revision: 3)
        try await harness.openToEditing(cardA)
        harness.coordinator.draft = editedDraft(of: cardA)

        harness.coordinator.save()
        try await harness.awaitSaveCall()
        #expect(harness.client.saveCalls.last?.id == editorCardID)

        // Connectivity drops, then the writer switches to another card: the
        // open is blocked offline while A's PUT is still suspended.
        harness.connectivity.isOffline = true
        harness.coordinator.open(cardID: otherCardID)
        await settle()
        #expect(harness.state.phase == .loadingFailed,
                "the blocked offline open did not publish the failure")
        #expect(harness.state.cardID == otherCardID)
        #expect(harness.state.failure?.code == "offline",
                "the blocked open did not say offline")
        #expect(harness.coordinator.draft == nil,
                "the blocked open did not clear the replaced card's draft")
        #expect(harness.client.fetchCallCount == 1,
                "the blocked offline open still reached the client")

        // A's late success arrives after B is blocked: it belongs to a
        // retired operation and lands nowhere.
        let lateSaved = card(id: editorCardID, revision: 4)
        harness.client.completeSave(FetchedCard(card: lateSaved, etag: "\"4\""))
        await settle()
        #expect(harness.state.phase == .loadingFailed,
                "A's late save repainted B's blocked offline open")
        #expect(harness.state.cardID == otherCardID,
                "A's late save repainted the screen with A")
        #expect(harness.coordinator.draft == nil,
                "A's late save re-seeded B's draft")
        #expect(harness.saved.all.isEmpty,
                "A's late save delivered a card")
        #expect(harness.store.upserts.isEmpty,
                "A's late save upserted a snapshot")
    }

    /// A replacement online open retires a delivery suspended mid-upsert:
    /// A's snapshot write is released only after B is open, and the retired
    /// delivery reaches neither the screen nor a second upsert.
    @Test("A replacement open retires a delivery suspended mid-upsert")
    func replacementOpenRetiresDeliverySuspendedMidUpsert() async throws {
        let client = GatedCardEditClient()
        let store = GatedUpsertCardStore()
        let savedCards = SavedCards()
        let cardA = card(id: editorCardID, revision: 3)
        let cardB = card(id: otherCardID, revision: 7)

        let coordinator = CardEditorCoordinator(
            client: client, store: store, isOffline: { false },
            onSaved: { card in savedCards.append(card) })
        coordinator.open(cardID: editorCardID)
        try await waitUntil("the client to be asked for the open fetch") {
            client.fetchCallCount >= 1
        }
        client.completeFetch(FetchedCard(card: cardA, etag: "\"3\""))
        try await waitUntil("the editor to reach editing") {
            coordinator.state.phase == .editing
        }
        coordinator.draft = editedDraft(of: cardA)
        coordinator.save()
        try await waitUntil("the client to be asked for the save") {
            client.saveCallCount >= 1
        }
        let saved = card(id: editorCardID, revision: 4)
        client.completeSave(FetchedCard(card: saved, etag: "\"4\""))
        try await waitUntil("the save to land") {
            coordinator.state.phase == .saved
        }
        // The snapshot write has started and is suspended.
        try await waitUntil("the snapshot write to suspend") {
            store.upsertCallCount >= 1
        }

        // The writer moves to another card while A's write is suspended.
        coordinator.open(cardID: otherCardID)
        try await waitUntil("the client to be asked for the second open") {
            client.fetchCallCount >= 2
        }
        client.completeFetch(FetchedCard(card: cardB, etag: "\"7\""))
        try await waitUntil("the second card to open") {
            coordinator.state.cardID == otherCardID
                && coordinator.state.phase == .editing
        }

        // A's suspended write returns: its delivery was cancelled by the
        // replacement open, so no callback arrives.
        store.releaseUpserts()
        await settle()
        #expect(savedCards.all.isEmpty,
                "the replaced delivery reached the screen")
        #expect(store.upserts == [saved],
                "the delivery upserted more than the one snapshot")
        client.drainRemainingGates(with: FetchedCard(card: cardB, etag: "\"7\""))
    }

    /// A coordinator the session dropped delivers nothing: with no live
    /// editor, a late save success has nobody to repaint, and the delivery
    /// dies with the coordinator that owns it.
    @Test("A released coordinator delivers no late save")
    func releasedCoordinatorDeliversNothing() async throws {
        let client = GatedCardEditClient()
        let store = FakeCardStore()
        let saved = SavedCards()
        weak var weakCoordinator: CardEditorCoordinator?
        let cardID = editorCardID
        let original = card(revision: 3)

        do {
            let coordinator = CardEditorCoordinator(
                client: client, store: store, isOffline: { false },
                onSaved: { card in saved.append(card) })
            weakCoordinator = coordinator
            coordinator.open(cardID: cardID)
            try await waitUntil("the client to be asked for the open fetch") {
                client.fetchCallCount >= 1
            }
            client.completeFetch(FetchedCard(card: original, etag: "\"3\""))
            try await waitUntil("the editor to reach editing") {
                coordinator.state.phase == .editing
            }
            coordinator.draft = editedDraft(of: original)
            coordinator.save()
            try await waitUntil("the client to be asked for the save") {
                client.saveCallCount >= 1
            }
        } // The coordinator's last strong reference ends here.

        try await waitUntil("the coordinator to be released") {
            weakCoordinator == nil
        }
        // The late success arrives with no editor left to update.
        let lateSaved = card(revision: 4)
        client.completeSave(FetchedCard(card: lateSaved, etag: "\"4\""))
        await settle()
        #expect(weakCoordinator == nil)
        #expect(saved.all.isEmpty,
                "a released coordinator delivered \(saved.all.count) cards")
        #expect(store.upserts.isEmpty,
                "a released coordinator upserted a snapshot")
    }

    /// The delivery task does not keep a released coordinator alive across
    /// the snapshot write: with the write still suspended, the last external
    /// reference ends, the weak reference clears, and the write's return
    /// finds no coordinator to deliver to.
    @Test("A coordinator released during the snapshot write delivers nothing")
    func releasedDuringSnapshotWriteDeliversNothing() async throws {
        let client = GatedCardEditClient()
        let store = GatedUpsertCardStore()
        let savedCards = SavedCards()
        weak var weakCoordinator: CardEditorCoordinator?
        let original = card(revision: 3)

        do {
            let coordinator = CardEditorCoordinator(
                client: client, store: store, isOffline: { false },
                onSaved: { card in savedCards.append(card) })
            weakCoordinator = coordinator
            coordinator.open(cardID: editorCardID)
            try await waitUntil("the client to be asked for the open fetch") {
                client.fetchCallCount >= 1
            }
            client.completeFetch(FetchedCard(card: original, etag: "\"3\""))
            try await waitUntil("the editor to reach editing") {
                coordinator.state.phase == .editing
            }
            coordinator.draft = editedDraft(of: original)
            coordinator.save()
            try await waitUntil("the client to be asked for the save") {
                client.saveCallCount >= 1
            }
            let saved = card(revision: 4)
            client.completeSave(FetchedCard(card: saved, etag: "\"4\""))
            try await waitUntil("the snapshot write to suspend") {
                store.upsertCallCount >= 1
            }
        } // The coordinator's last strong reference ends here, with the
          // snapshot write still suspended.

        try await waitUntil("the coordinator to be released") {
            weakCoordinator == nil
        }
        // The write returns with no coordinator left to deliver to.
        store.releaseUpserts()
        await settle()
        #expect(weakCoordinator == nil,
                "the delivery task kept the released coordinator alive")
        #expect(savedCards.all.isEmpty,
                "a released coordinator delivered \(savedCards.all.count) cards")
        #expect(store.upserts.count == 1,
                "the released delivery wrote \(store.upserts.count) snapshots")
        client.drainRemainingGates(
            with: FetchedCard(card: original, etag: "\"3\""))
    }

    // MARK: Offline open and the two retry paths

    /// An open made while the device is known offline sends no request at all
    /// and ends in a retryable offline failure; `retryOpen()` re-runs the
    /// check, and once the device is back the retry opens through the open
    /// path and seeds the draft.
    @Test("An offline open is blocked and its retry reopens once the device is back")
    func offlineOpenIsBlockedUntilRetryWhenOnline() async throws {
        let harness = Harness(offline: true)
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(revision: 3), etag: "\"3\""))
        }
        harness.coordinator.open(cardID: editorCardID)
        await settle()
        #expect(harness.client.fetchCallCount == 0,
                "an offline open still reached the client")
        #expect(harness.state.phase == .loadingFailed)
        #expect(harness.state.cardID == editorCardID)
        #expect(harness.state.failure?.code == "offline",
                "the blocked open did not say offline")
        #expect(harness.state.failure?.retryable == true,
                "the blocked offline open is not retryable")
        #expect(harness.coordinator.draft == nil)
        #expect(!harness.coordinator.canSubmit)
        #expect(!harness.coordinator.canReload)

        // Still offline: the retry is blocked the same way, with no request.
        harness.coordinator.retryOpen()
        await settle()
        #expect(harness.client.fetchCallCount == 0,
                "an offline retry still reached the client")
        #expect(harness.state.phase == .loadingFailed)

        // Back online: the retry opens through the open path.
        harness.connectivity.isOffline = false
        harness.coordinator.retryOpen()
        try await harness.awaitFetchCall(count: 1)
        let current = card(revision: 3)
        harness.client.completeFetch(FetchedCard(card: current, etag: "\"3\""))
        try await waitUntil("the retry to reach editing") {
            harness.coordinator.state.phase == .editing
        }
        await settle()
        #expect(harness.coordinator.draft == current.content,
                "the retried open did not seed the draft")
        #expect(harness.coordinator.canSubmit)
    }

    /// `retryOpen()` re-issues the failed *initial open* through the open
    /// path — a fresh fetch that re-seeds the draft and lands in editing —
    /// not through the reload path, which would need a draft and a card on
    /// review that a failed open never had. The offline gate is re-read on
    /// the retry too: a device that has gone offline since the failure sends
    /// no request and reports the retryable offline failure, and the retry
    /// succeeds once the device is back.
    @Test("retryOpen reissues the failed initial fetch through the open path")
    func retryOpenUsesTheOpenPath() async throws {
        let harness = Harness()
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(revision: 3), etag: "\"3\""))
        }
        harness.coordinator.open(cardID: editorCardID)
        try await harness.awaitFetchCall(count: 1)
        harness.client.failFetch(PhraseMatchClientError.transport("down"))
        try await waitUntil("the open to fail") {
            harness.coordinator.state.phase == .loadingFailed
        }
        await settle()
        #expect(harness.state.failure?.code == "transport")

        // The device goes offline before the retry: no further fetch, and
        // the retryable offline failure replaces the transport one.
        harness.connectivity.isOffline = true
        harness.coordinator.retryOpen()
        await settle()
        #expect(harness.client.fetchCallCount == 1,
                "an offline retry after a core failure still reached the client")
        #expect(harness.state.phase == .loadingFailed)
        #expect(harness.state.failure?.code == "offline",
                "the offline retry did not report the offline gate")
        #expect(harness.state.failure?.retryable == true,
                "the offline retry is not retryable")

        // Back online: the retry re-issues the open and re-seeds the draft.
        harness.connectivity.isOffline = false
        harness.coordinator.retryOpen()
        try await harness.awaitFetchCall(count: 2)
        let current = card(revision: 3)
        harness.client.completeFetch(FetchedCard(card: current, etag: "\"3\""))
        try await waitUntil("the retry to reach editing") {
            harness.coordinator.state.phase == .editing
        }
        await settle()
        #expect(harness.client.saveCallCount == 0, "the retry put anything on the wire")
        #expect(harness.coordinator.draft == current.content,
                "the retried open did not seed the draft")
        #expect(harness.state.submitRevision == 3)
        #expect(harness.state.persistedForReview == nil,
                "the open path put a card on review")
        #expect(harness.coordinator.canSubmit)
    }

    /// `reloadCurrent()` is the *other* core path: it retains the latest
    /// local draft, puts the reloaded card on review, and makes an explicit
    /// resubmission carry the fresh revision and the retained draft.
    @Test("reloadCurrent retains the draft and resubmits against the fresh revision")
    func reloadCurrentRetainsTheDraftAndResubmits() async throws {
        let harness = Harness()
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(revision: 3), etag: "\"3\""))
        }
        let original = card(revision: 3)
        try await harness.openToEditing(original)
        let edit = editedDraft(of: original)
        harness.coordinator.draft = edit

        harness.coordinator.reloadCurrent()
        try await harness.awaitFetchCall(count: 2)
        let fresh = card(revision: 4, meaning: "Someone else rewrote it.")
        harness.client.completeFetch(FetchedCard(card: fresh, etag: "\"4\""))
        try await waitUntil("the reload to land") {
            harness.coordinator.state.phase == .reloaded
        }
        await settle()
        #expect(harness.coordinator.draft == edit,
                "the reload did not keep the latest local draft")
        #expect(harness.state.persistedForReview == fresh,
                "the reloaded card is not on review")
        #expect(harness.state.submitRevision == 4,
                "the reload did not move the submission revision")
        #expect(harness.coordinator.canSubmit)
        #expect(harness.saved.all.isEmpty, "a reload delivered a card")

        harness.coordinator.save()
        try await harness.awaitSaveCall()
        #expect(harness.client.saveCalls.last?.revision == 4,
                "the resubmission did not carry the reloaded revision")
        #expect(harness.client.saveCalls.last?.content == edit,
                "the resubmission did not carry the retained draft")
        let saved = card(revision: 5, meaning: edit.meaning)
        harness.client.completeSave(FetchedCard(card: saved, etag: "\"5\""))
        try await waitUntil("the resubmission to save") {
            harness.coordinator.state.phase == .saved
        }
        await settle()
        #expect(harness.saved.all == [saved])
        #expect(harness.store.upserts == [saved])
        #expect(harness.store.completions.isEmpty)
    }

    // MARK: Draft seeding

    /// The draft is seeded from the fetched card on a successful initial
    /// open, and the latest local edits survive a failed save untouched —
    /// the failure changes the phase, never the draft.
    @Test("The draft is seeded on open and survives a failed save")
    func draftSeedsOnOpenAndSurvivesFailures() async throws {
        let harness = Harness()
        defer {
            harness.client.drainRemainingGates(
                with: FetchedCard(card: card(revision: 3), etag: "\"3\""))
        }
        let original = card(revision: 3)
        try await harness.openToEditing(original)
        #expect(harness.coordinator.draft == original.content,
                "the successful open did not seed the draft")

        let edit = editedDraft(of: original)
        harness.coordinator.draft = edit
        harness.coordinator.save()
        try await harness.awaitSaveCall()
        harness.client.failSave(PhraseMatchClientError.transport("down"))
        try await waitUntil("the save to fail") {
            harness.coordinator.state.phase == .failed
        }
        await settle()
        #expect(harness.coordinator.draft == edit,
                "the failed save did not keep the latest local edits")
        #expect(harness.coordinator.canSubmit,
                "the failed save blocked resubmission against the same revision")

        // An explicit reload after a failure keeps the draft too.
        harness.coordinator.reloadCurrent()
        try await harness.awaitFetchCall(count: 2)
        harness.client.failFetch(PhraseMatchClientError.transport("still down"))
        try await waitUntil("the reload to fail") {
            harness.coordinator.state.phase == .reloadFailed
        }
        await settle()
        #expect(harness.coordinator.draft == edit,
                "the failed reload did not keep the latest local edits")
    }

}