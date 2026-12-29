import Foundation
import SQLite3
import Testing
@testable import PhraseMatch
@testable import PhraseMatchCore

// MARK: - Controlled delivery

/// A `LookupClient` whose stream the test drives frame by frame.
///
/// `LookupStream`'s initializer is internal to `PhraseMatchCore`, so this is the
/// accessible seam for deliveries a real network cannot be made to produce on
/// schedule: a terminal event queued behind a cancellation, a stream that ends at
/// EOF with no terminal event at all, a second request started while the first is
/// still open. Each `lookup(phrase:)` call registers its continuation and records
/// the phrase it was handed, so "exactly one lookup, for the text as typed" is a
/// count and a string comparison rather than an inference.
private final class GatedLookupClient: LookupClient, @unchecked Sendable {
    private let lock = NSLock()
    private var continuations: [AsyncThrowingStream<ServerEvent, any Error>.Continuation] = []
    private var phrases: [String] = []

    func lookup(phrase: String) -> LookupStream {
        LookupStream { continuation in
            self.lock.lock()
            self.phrases.append(phrase)
            self.continuations.append(continuation)
            self.lock.unlock()
        }
    }

    /// How many lookups the coordinator asked for: one POST per valid configured
    /// online submission, and none for a refused or known-offline one.
    var streamCount: Int {
        lock.lock(); defer { lock.unlock() }
        return continuations.count
    }

    /// The phrases handed to `lookup(phrase:)`, in call order, exactly as typed.
    var submittedPhrases: [String] {
        lock.lock(); defer { lock.unlock() }
        return phrases
    }

    func yield(_ event: ServerEvent, toStream index: Int = 0) {
        continuation(at: index)?.yield(event)
    }

    /// End a stream by throwing, which is how the typed client reports an offline
    /// device, an expired deadline, or a stream that broke before its result.
    func fail(_ error: PhraseMatchClientError, toStream index: Int = 0) {
        continuation(at: index)?.finish(throwing: error)
    }

    /// End a stream quietly, which is what an EOF with no terminal event looks like
    /// to a consumer that has already read the frames it did send.
    func finish(toStream index: Int = 0) {
        continuation(at: index)?.finish()
    }

    private func continuation(
        at index: Int
    ) -> AsyncThrowingStream<ServerEvent, any Error>.Continuation? {
        lock.lock(); defer { lock.unlock() }
        guard continuations.indices.contains(index) else { return nil }
        return continuations[index]
    }
}

/// A one-shot gate a test opens by hand.
///
/// The two asynchronous effects a coordinator runs on a store — the cache read and
/// the completion write — have to be *still running* while the test supersedes the
/// request that started them, and only a gate that suspends keeps one open. Opening
/// is an explicit act, so the test says when the suspended call may finish instead
/// of guessing how long it would take.
private final class Gate: @unchecked Sendable {
    private let lock = NSLock()
    private var waiters: [CheckedContinuation<Void, Never>] = []
    private var isOpen = false

    /// Suspend until `openNow()` runs. An already-open gate does not suspend, so a
    /// test that needs no gate never has to touch one.
    ///
    /// The locking sits in the two synchronous helpers rather than here: `NSLock` is
    /// marked unavailable in asynchronous contexts, and a suspension is exactly where
    /// a held lock would stop being harmless.
    func wait() async {
        if beginWait() { return }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            self.enqueue(continuation)
        }
    }

    /// Whether the gate is already open, so nothing has to suspend.
    private func beginWait() -> Bool {
        lock.lock(); defer { lock.unlock() }
        return isOpen
    }

    /// Park `continuation` behind the gate, or release it at once if the gate opened
    /// between `beginWait()` and here.
    private func enqueue(_ continuation: CheckedContinuation<Void, Never>) {
        lock.lock()
        if isOpen {
            lock.unlock()
            continuation.resume()
            return
        }
        waiters.append(continuation)
        lock.unlock()
    }

    func openNow() {
        lock.lock()
        isOpen = true
        let pending = waiters
        waiters = []
        lock.unlock()
        for continuation in pending { continuation.resume() }
    }
}

/// One completion the store was asked to record.
private struct Completion: Sendable {
    let phrase: String
    let card: CardEnvelope
}

/// The store half of the seam: seeded snapshots, counted reads and writes, failures
/// on demand, and gates the test opens.
///
/// It is a class rather than an actor so a whole scenario stays on the main actor
/// and a counted call cannot quietly run somewhere else, and its two counters are
/// the vectors' two counters: `recordCompletion` is the one local transaction that
/// writes both collections, so it counts one for each, and a read counts for
/// neither (ADR 0001, "Reading adds nothing").
private final class FakeCardStore: CardStore, @unchecked Sendable {
    private let lock = NSLock()
    private var snapshots: [String: CardEnvelope] = [:]
    private var recorded: [Completion] = []
    private var snapshotsUpserted: [CardEnvelope] = []
    private var entries: [DeviceHistoryEntry] = []
    private var readCount = 0
    private var attemptedCount = 0
    var readGate: Gate?
    var writeGate: Gate?
    var readFailure: (any Error)?
    var writeFailure: (any Error)?

    /// Put `card` where a lookup of `phrase` would find it, keyed the way the real
    /// store keys it.
    func seed(phrase: String, card: CardEnvelope) {
        lock.lock(); defer { lock.unlock() }
        snapshots[PhraseKey.normalize(phrase)] = card
    }

    var completions: [Completion] {
        lock.lock(); defer { lock.unlock() }
        return recorded
    }

    /// Completions the store was asked to record, whether or not they got that far.
    var writeAttempts: Int {
        lock.lock(); defer { lock.unlock() }
        return attemptedCount
    }

    var reads: Int {
        lock.lock(); defer { lock.unlock() }
        return readCount
    }

    /// ADR 0001's `cacheWrites`: a completion's snapshot write and a bare upsert.
    var cacheWrites: Int {
        lock.lock(); defer { lock.unlock() }
        return recorded.count + snapshotsUpserted.count
    }

    /// ADR 0001's `deviceHistoryWrites`: one row per recorded completion.
    var historyWrites: Int {
        lock.lock(); defer { lock.unlock() }
        return recorded.count
    }

    // The asynchronous methods keep their locking in synchronous helpers, because
    // `NSLock` is unavailable in asynchronous contexts: a lock held across a
    // suspension is the bug the annotation exists to catch.

    func card(id: UUID) async throws -> CardEnvelope? { snapshot(withID: id) }

    func card(phrase: String) async throws -> CardEnvelope? {
        let staged = beginRead()
        if let gate = staged.gate { await gate.wait() }
        if let failure = staged.failure { throw failure }
        return snapshot(forPhrase: phrase)
    }

    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) async throws {
        let staged = beginWrite()
        if let gate = staged.gate { await gate.wait() }
        if let failure = staged.failure { throw failure }
        commit(card: card, submittedPhrase: submittedPhrase, completedAt: completedAt)
    }

    func upsert(_ card: CardEnvelope) async throws {
        remember(card)
    }

    func deviceHistory() async throws -> [DeviceHistoryEntry] { readEntries() }

    private func remember(_ card: CardEnvelope) {
        lock.lock(); defer { lock.unlock() }
        snapshotsUpserted.append(card)
    }

    private func readEntries() -> [DeviceHistoryEntry] {
        lock.lock(); defer { lock.unlock() }
        return entries
    }

    /// Count this read and hand back what it must respect: a gate to suspend on and a
    /// failure to throw once the gate has opened.
    private func beginRead() -> (gate: Gate?, failure: (any Error)?) {
        lock.lock(); defer { lock.unlock() }
        readCount += 1
        return (readGate, readFailure)
    }

    /// Count this completion and hand back the same pair for the write half.
    private func beginWrite() -> (gate: Gate?, failure: (any Error)?) {
        lock.lock(); defer { lock.unlock() }
        attemptedCount += 1
        return (writeGate, writeFailure)
    }

    private func snapshot(forPhrase phrase: String) -> CardEnvelope? {
        lock.lock(); defer { lock.unlock() }
        return snapshots[PhraseKey.normalize(phrase)]
    }

    private func snapshot(withID id: UUID) -> CardEnvelope? {
        lock.lock(); defer { lock.unlock() }
        return recorded.first { $0.card.id == id }?.card
            ?? snapshots.values.first { $0.id == id }
    }

    /// The one transaction a completion is: a history row and the card it points at.
    private func commit(card: CardEnvelope, submittedPhrase: String, completedAt: Date) {
        lock.lock(); defer { lock.unlock() }
        recorded.append(Completion(phrase: submittedPhrase, card: card))
        entries.append(DeviceHistoryEntry(id: UUID(), cardID: card.id,
                                          phrase: submittedPhrase, completedAt: completedAt, outcome: "completed"))
    }

    func mergeServerHistory(_ page: HistoryPage) async throws {}

    func serverHistory() async throws -> [HistoryItem] { [] }

    func recordFailure(phrase: String, outcome: String, at: Date) async throws {
        recordFailureEntry(phrase: phrase, outcome: outcome, at: at)
    }

    func clearServerHistory() async throws {}

    private func recordFailureEntry(phrase: String, outcome: String, at: Date) {
        lock.lock(); defer { lock.unlock() }
        entries.append(DeviceHistoryEntry(id: UUID(), cardID: nil,
                                          phrase: phrase, completedAt: at, outcome: outcome))
    }
}

/// The lines the coordinator and the reused core view model logged, and the state
/// transitions read back out of them.
///
/// Taking the vectors' state sequences out of the log rather than out of a
/// test-only property is deliberate: the transitions the vectors compare are the
/// transitions the app reports, and AC13 has to inspect the very same lines.
private final class LogRecorder: @unchecked Sendable {
    private static let transitionPrefix = "lookup state -> "

    private let lock = NSLock()
    private var captured: [String] = []

    /// The sink to hand the coordinator, which is also the sink the core view model
    /// writes its one timing line to.
    var sink: @Sendable (String) -> Void {
        { [self] line in
            self.lock.lock()
            self.captured.append(line)
            self.lock.unlock()
        }
    }

    var lines: [String] {
        lock.lock(); defer { lock.unlock() }
        return captured
    }

    /// The state names the log says the lookup surface passed through, in order.
    var stateNames: [String] {
        lines.compactMap { line in
            guard line.hasPrefix(Self.transitionPrefix) else { return nil }
            let name = line.dropFirst(Self.transitionPrefix.count).prefix { $0 != " " }
            return name.isEmpty ? nil : String(name)
        }
    }
}

/// The connectivity the coordinator is told about, which the test flips.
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

/// A coordinator under test: one gated client, one counted store, one connectivity
/// flag, one log sink, and whatever snapshot the scope already holds.
@MainActor
private final class Harness {
    let client = GatedLookupClient()
    let store = FakeCardStore()
    let log = LogRecorder()
    let connectivity: Connectivity
    let coordinator: LookupCoordinator

    init(snapshot: CardEnvelope? = nil, snapshotPhrase: String = submittedPhrase,
         offline: Bool = false) {
        if let snapshot { store.seed(phrase: snapshotPhrase, card: snapshot) }
        // A local rather than the property: the connectivity closure the coordinator
        // keeps captures this value, not `self`, so the coordinator can be built by an
        // initializer that has not finished with `self` yet.
        let connectivity = Connectivity(disconnected: offline)
        self.connectivity = connectivity
        coordinator = LookupCoordinator(client: client, store: store,
                                       isOffline: { connectivity.isOffline },
                                       emitLog: log.sink)
    }

    var state: LookupScreenState { coordinator.state }

    /// The delivery states this run reported, consecutive repeats collapsed the way
    /// the vectors collapse them.
    var states: [String] { collapse(log.stateNames) }

    /// Wait until the coordinator has actually asked the client for stream number
    /// `index`, so a frame handed over afterwards lands on a live continuation.
    ///
    /// The view model starts its stream on a task, not inside `submit`, so a test
    /// that yielded the moment `submit` returned would be pushing frames into a
    /// continuation that does not exist yet — and dropping them.
    func awaitStream(_ index: Int = 0) async throws {
        try await waitUntil("the client to be asked for stream \(index)") {
            self.client.streamCount > index
        }
    }
}

// MARK: - Shared vectors

/// One delivery from `contract/fixtures/mobile/lookup-scenarios.json`.
private struct LookupScenario: Decodable, Sendable {
    let id: String
    let fixture: String?
    let stimulus: String
    let states: [String]
    let failureCode: String?
    let retryable: Bool?
    let cacheWrites: Int
    let deviceHistoryWrites: Int
}

/// Resolves the bundle these tests were loaded from, so the fixture lookup never
/// falls back to the host app's bundle.
private final class FixtureToken: NSObject {}

// MARK: - Helpers

/// The phrase every scenario and every test submits: mixed case, a doubled space and
/// surrounding spaces, so a client that normalized, trimmed or re-cased what it
/// submitted instead of keeping the text as typed fails here.
private let submittedPhrase = "делать  из МУХИ слона "

/// A snapshot unmistakably not the card the wire fixtures deliver: another id,
/// another revision, its own wording in both targets, so "the snapshot is still on
/// screen" and "the snapshot was replaced by the persisted card" cannot be confused.
private func cachedSnapshot() -> CardEnvelope {
    CardEnvelope(
        id: UUID(uuidString: "11111111-2222-3333-4444-555555555555")!,
        revision: 4,
        updatedAt: Date(timeIntervalSince1970: 1_700_000_000),
        provenance: CardProvenance(origin: .seed),
        content: CardContent(
            source: CardSource(phrase: "делать из мухи слона", language: "ru"),
            meaning: "Снимок, который этот телефон уже сохранил.",
            targets: [
                CardTarget(language: "de",
                           variants: [CardVariant(phrase: "cached snapshot variant",
                                                  register: "neutral",
                                                  closenessNote: "cached closeness note",
                                                  example: "A cached example sentence.")],
                           warnings: []),
                CardTarget(language: "en",
                           variants: [CardVariant(phrase: "cached english variant",
                                                  register: "neutral",
                                                  closenessNote: "cached english note",
                                                  example: "Cached english example.")],
                           warnings: []),
            ],
            usageNotes: ["A cached usage note."],
            origin: CardOrigin(status: "imagery", note: "A cached origin note.")))
}

/// Drop consecutive repeats, which is how the shared vectors compare sequences.
private func collapse(_ names: [String]) -> [String] {
    var result: [String] = []
    for name in names where name != result.last { result.append(name) }
    return result
}

/// A URL inside the fixtures folder the test bundle carries.
private func fixtureFile(_ relativePath: String) throws -> URL {
    let resources = try #require(Bundle(for: FixtureToken.self).resourceURL,
                                 "the test bundle carries no resources")
    return resources.appending(path: relativePath)
}

/// The shared lookup vectors, in the order the file lists them.
private func loadLookupScenarios() throws -> [LookupScenario] {
    let data = try Data(contentsOf: fixtureFile("fixtures/mobile/lookup-scenarios.json"))
    return try JSONDecoder().decode([LookupScenario].self, from: data)
}

/// The semantic events one wire fixture carries, in frame order, decoded through the
/// same `SSEParser` and `ServerEvent` decoding the app uses.
private func events(fromFixture name: String) throws -> [ServerEvent] {
    let data = try Data(contentsOf: fixtureFile("fixtures/wire/\(name)"))
    var parser = SSEParser()
    let frames = parser.feed([UInt8](data))
    parser.finish()
    return try frames.map { try ServerEvent(frame: $0) }
}

/// The `complete` card a delivery carries, when it carries one.
private func completeCard(in events: [ServerEvent]) -> CardEnvelope? {
    for event in events {
        if case let .complete(complete) = event { return complete.card }
    }
    return nil
}

/// The screen's failure projected back onto the vectors' two fields: the server's
/// code and flag when one exists, `null` plus the client's own flag when none does.
private func projectFailure(_ failure: MobileFailure?) -> (code: String?, retryable: Bool?) {
    guard let failure else { return (nil, nil) }
    switch failure {
    case let .generation(code, retryable): return (code, retryable)
    case .offline, .unreachable, .timeout, .interrupted, .storage: return (nil, true)
    case .invalidInput, .notConfigured, .invalidResponse: return (nil, false)
    }
}

/// Run the main actor until `condition` holds, by yielding rather than sleeping a
/// fixed time, and fail the test when the bounded budget runs out.
///
/// Every asynchronous step here is main-actor work the test itself queued, so
/// yielding reaches it; the occasional two-millisecond pause is only a tie-breaker
/// for a continuation the scheduler parked behind other work, and the budget bounds
/// the whole thing, so a coordinator that never lands a state fails instead of
/// hanging.
@MainActor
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

/// Let everything already queued on the main actor run, so a callback the harness
/// queued behind the current turn has landed before the test reads what it changed.
@MainActor
private func settle(rounds: Int = 24) async {
    for round in 0..<rounds {
        await Task.yield()
        if round % 4 == 3 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
}

/// A revision-newer copy of a card, as an editor's save would return it.
private func corrected(_ card: CardEnvelope, meaning: String) -> CardEnvelope {
    var edited = card
    edited.revision = card.revision + 1
    edited.updatedAt = card.updatedAt.addingTimeInterval(60)
    edited.content.meaning = meaning
    return edited
}

/// The non-terminal frames of a delivery: everything up to and including its preview.
private func framesBeforeTerminal(_ events: [ServerEvent]) -> [ServerEvent] {
    Array(events.prefix { !$0.isTerminal })
}

// MARK: - The suite

/// The lookup surface's coordinator: the shared vectors it must satisfy, and the
/// cache, completion-write, cancellation, supersession, offline and correction
/// behaviours around them.
///
/// Delivery is gated frame by frame rather than raced against a network, so every
/// ordering the vectors name — a terminal event queued behind a cancellation, a
/// snapshot arriving after its own request already completed — is a step the test
/// performs rather than a window it hopes to hit. One test runs the same coordinator
/// over a real `PhraseMatchClient` on a controlled transport and a real SQLite store,
/// so the seam these tests drive is checked against the shapes the contract actually
/// uses.
@MainActor
@Suite("LookupCoordinator")
struct LookupCoordinatorTests {
    // MARK: - AC1: the shared lookup vectors

    /// AC1, with AC2 to AC7 read out of the same eleven runs: each vector's stimulus
    /// is delivered frame by frame, and the run is scored on the fields the vector
    /// names — the states it passed through, the failure code and flag, the two write
    /// counters — plus the stream count, which says the request was made exactly as
    /// often as the vector implies and no more.
    @Test("Every shared lookup scenario drives the coordinator to the vector's states, failure and writes")
    func sharedLookupScenariosHold() async throws {
        let scenarios = try loadLookupScenarios()
        // A run that read no vectors would pass every assertion below.
        #expect(scenarios.count == 11, "expected eleven shared scenarios, read \(scenarios.count)")
        #expect(Set(scenarios.map(\.id)).count == scenarios.count, "scenario ids must be distinct")

        for scenario in scenarios {
            let snapshot = cachedSnapshot()
            let offlineRun = scenario.stimulus.hasPrefix("offline-")
            // `offline-miss` describes a device whose cache holds nothing for the
            // phrase, so that one run gets an empty store.
            let seeded = scenario.stimulus == "offline-empty" ? nil : snapshot
            let harness = Harness(snapshot: seeded, offline: offlineRun)
            var wireEvents: [ServerEvent] = []
            if let name = scenario.fixture { wireEvents = try events(fromFixture: name) }
            let delivery = try self.delivery(for: scenario, wireEvents: wireEvents)
            let persistedCard = completeCard(in: delivery.events)

            harness.coordinator.submit(phrase: submittedPhrase)
            if !offlineRun { try await harness.awaitStream() }
            // ADR 0001 item 11 puts the cache read first and the refresh behind it,
            // so let the read answer before the first frame is handed over: nothing
            // is yielded until the snapshot is up, which is what makes the order the
            // run scores on reproducible rather than a race. The run therefore
            // scores snapshot retention on the cache-first ordering only — the
            // reverse order, a refusal that lands while the read is still parked, is
            // `snapshotArrivingAfterAFailedRefreshIsPublished`.
            if let seeded {
                try await waitUntil("the snapshot to reach the screen, \(scenario.id)") {
                    harness.state.cachedCard == seeded
                }
            }

            switch scenario.stimulus {
            case "cancel-after-preview":
                for event in delivery.events { harness.client.yield(event) }
                try await waitUntil("provisional content before the cancellation, \(scenario.id)") {
                    harness.states.last == "provisional"
                }
                harness.coordinator.cancel()
                try await waitUntil("idle after the cancellation, \(scenario.id)") {
                    harness.state.lookup == .idle
                }
                // The frame a connected stream would still have sent, queued behind
                // the cancellation: it may change nothing.
                if let late = delivery.lateComplete { harness.client.yield(late) }
                harness.client.finish()

            case "supersede-after-preview":
                for event in delivery.events { harness.client.yield(event) }
                try await waitUntil("provisional content before the replacement, \(scenario.id)") {
                    harness.states.last == "provisional"
                }
                harness.coordinator.submit(phrase: "второй  раз")
                try await harness.awaitStream(1)
                if let late = delivery.lateComplete { harness.client.yield(late, toStream: 0) }
                harness.client.finish(toStream: 0)

            default:
                for event in delivery.events { harness.client.yield(event) }
                harness.client.finish()
                let wanted = scenario.states.last ?? ""
                try await waitUntil("scenario \(scenario.id) to reach \(wanted)") {
                    collapse(harness.log.stateNames).last == wanted
                }
            }
            // Every one of these submissions is valid, so every one of them read the
            // phrase's snapshot: wait for those reads to answer before scoring the
            // screen, so a snapshot is never scored against a read still in flight.
            // `supersede-after-preview` submits twice, so it reads twice.
            let wantedReads = scenario.stimulus == "supersede-after-preview" ? 2 : 1
            try await waitUntil("the cache read to answer, \(scenario.id)") {
                harness.store.reads == wantedReads
            }
            await settle()

            let observed = harness.states
            if scenario.stimulus == "supersede-after-preview" {
                // The retired request stopped being observed at provisional; the only
                // transition after it belongs to the request that replaced it.
                let wanted = scenario.states + ["submitting"]
                #expect(observed == wanted,
                        "scenario \(scenario.id) reported \(observed), wanted \(wanted): the retired request's states, then one submitting for its replacement")
                #expect(harness.state.lookup == .submitting,
                        "scenario \(scenario.id): the retired request's late complete repainted its replacement")
                #expect(harness.state.cachedCard == nil,
                        "scenario \(scenario.id): the retired request's late complete replaced the snapshot its replacement was reading")
            } else {
                #expect(observed == scenario.states,
                        "scenario \(scenario.id) reported \(observed), wanted \(scenario.states)")
            }

            let failure = projectFailure(harness.state.failure)
            #expect(failure.code == scenario.failureCode,
                    "scenario \(scenario.id) reported failure code \(failure.code ?? "none"), wanted \(scenario.failureCode ?? "none")")
            #expect(failure.retryable == scenario.retryable,
                    "scenario \(scenario.id) reported retryable \(String(describing: failure.retryable)), wanted \(String(describing: scenario.retryable))")

            // The terminal state is published before the claimed write's async
            // task lands it, so wait for that write before scoring the counters.
            if let save = harness.coordinator.pendingCompletionSave { await save.value }
            #expect(harness.store.cacheWrites == scenario.cacheWrites,
                    "scenario \(scenario.id) wrote \(harness.store.cacheWrites) cache snapshots, wanted \(scenario.cacheWrites)")
            #expect(harness.store.historyWrites == scenario.deviceHistoryWrites,
                    "scenario \(scenario.id) appended \(harness.store.historyWrites) history entries, wanted \(scenario.deviceHistoryWrites)")

            // Exactly the requests the vector describes: none when the device was
            // already known offline, one per submission otherwise — and the
            // replacement in `supersede-after-preview` is a second submission.
            let wantedStreams = offlineRun ? 0
                : (scenario.stimulus == "supersede-after-preview" ? 2 : 1)
            #expect(harness.client.streamCount == wantedStreams,
                    "scenario \(scenario.id) started \(harness.client.streamCount) lookups, wanted \(wantedStreams)")

            // A snapshot survives a failed refresh and a cancellation; a persisted
            // card replaces it. `isRefreshing` is the label that separates "this is
            // the answer" from "this is what the device already had".
            let replacedOrAbsent = scenario.stimulus == "offline-empty"
                || scenario.stimulus == "supersede-after-preview"
            let wantedSnapshot: CardEnvelope? = scenario.states.last == "complete"
                ? persistedCard : (replacedOrAbsent ? nil : snapshot)
            #expect(harness.state.cachedCard == wantedSnapshot,
                    "scenario \(scenario.id) showed snapshot \(String(describing: harness.state.cachedCard?.id)), wanted \(String(describing: wantedSnapshot?.id))")
            let refreshingWanted = harness.states.last == "submitting"
            #expect(harness.state.isRefreshing == refreshingWanted,
                    "scenario \(scenario.id) said isRefreshing \(harness.state.isRefreshing) for a \(harness.states.last ?? "") screen")
        }
    }

    /// The frames one scenario delivers, the frame it queues behind its own action,
    /// and whether the stream is closed at EOF rather than by a terminal event.
    private func delivery(for scenario: LookupScenario,
                          wireEvents: [ServerEvent]) throws -> (
        events: [ServerEvent], lateComplete: ServerEvent?, endsQuietly: Bool
    ) {
        let queuedComplete: ServerEvent? = wireEvents.first {
            if case .complete = $0 { return true } else { return false }
        }

        switch scenario.stimulus {
        case "normal":
            return (wireEvents, nil, false)

        case "omit-preview":
            let dropped = wireEvents.filter {
                if case .preview = $0 { return false } else { return true }
            }
            #expect(dropped.count < wireEvents.count,
                    "scenario \(scenario.id): \(scenario.fixture ?? "no fixture") carries no preview frame to drop")
            return (dropped, nil, false)

        case "error-after-preview":
            // generated.sse up to its preview, then error.sse's terminal frame.
            let errorFrames = try events(fromFixture: "error.sse")
            let terminal = errorFrames.filter { $0.isTerminal }
            #expect(terminal.count == 1, "error.sse must carry exactly one terminal frame")
            return (framesBeforeTerminal(wireEvents) + terminal, nil, false)

        case "eof-after-preview":
            return (framesBeforeTerminal(wireEvents), nil, true)

        case "provider-timeout":
            let substituted = ErrorEnvelope(code: "provider_timeout",
                                            message: "Provider timed out.", retryable: true)
            let kept = wireEvents.filter {
                if case .lookupError = $0 { return false } else { return true }
            }
            return (kept + [.lookupError(substituted)], nil, false)

        case "cancel-after-preview", "supersede-after-preview":
            return (framesBeforeTerminal(wireEvents), queuedComplete, false)

        case "offline-cached", "offline-empty":
            return ([], nil, false)

        default:
            Issue.record("scenario \(scenario.id): unknown stimulus \(scenario.stimulus)")
            return ([], nil, false)
        }
    }

    // MARK: - AC2 and AC3: how often a submission reaches the network

    /// AC2: input the shared admission rule refuses sends nothing, and reads nothing
    /// either — there is no phrase to key a snapshot on. The screen says what was
    /// refused instead of pretending to look.
    @Test("A refused submission makes no request and no cache read")
    func refusedSubmissionMakesNoRequestOrCacheRead() async throws {
        let tooLong = String(repeating: "а", count: 161)
        let cases = [("", "nothing typed at all"), ("   \n ", "whitespace only"),
                     ("а\u{0001}б", "a control character inside"), (tooLong, "161 code points")]
        for (phrase, why) in cases {
            let harness = Harness(snapshot: cachedSnapshot())
            harness.coordinator.submit(phrase: phrase)
            await settle()

            #expect(harness.client.streamCount == 0, "\(why): a request was started")
            #expect(harness.store.reads == 0, "\(why): a cache read was started")
            #expect(harness.state.failure == .invalidInput,
                    "\(why): reported \(String(describing: harness.state.failure))")
            #expect(harness.state.isRefreshing == false, "\(why): claimed to be refreshing")
            #expect(harness.state.cachedCard == nil, "\(why): showed a snapshot for refused input")
            #expect(harness.states == ["failed"], "\(why): reported \(harness.states)")
            if case let .failed(lookupFailure) = harness.state.lookup {
                #expect(lookupFailure.code == "invalid_request",
                        "\(why): the delivery state carried code \(lookupFailure.code)")
                #expect(lookupFailure.retryable == false, "\(why): the refusal claimed to be retryable")
            } else {
                Issue.record("\(why): the delivery state was not a failure")
            }
        }
    }

    /// AC2 and AC9: a replacement the admission rule refuses retires the lookup it
    /// replaced *before* the refusal is even computed, so that lookup's own
    /// `complete` — the frame that arrives a moment later — can neither paint over the
    /// refusal nor write history for a lookup nobody is watching.
    @Test("An invalid replacement retires the lookup it replaces and silences its late completion")
    func invalidReplacementSilencesTheRetiredRequest() async throws {
        let harness = Harness(snapshot: cachedSnapshot())
        let generated = try events(fromFixture: "generated.sse")
        let persisted = try #require(completeCard(in: generated))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in framesBeforeTerminal(generated) { harness.client.yield(event) }
        try await waitUntil("the snapshot and the preview of the first lookup") {
            harness.state.cachedCard != nil && harness.states.last == "provisional"
        }
        let readsAfterFirstLookup = harness.store.reads

        harness.coordinator.submit(phrase: "\u{00a0}\u{00a0}")
        await settle()
        #expect(harness.state.failure == .invalidInput, "the replacement did not report refused input")
        #expect(harness.store.reads == readsAfterFirstLookup, "the refused replacement read a snapshot")

        // The retired stream carries on and ends the way a connected one would.
        harness.client.yield(.complete(CompleteEvent(card: persisted, servedFrom: .generated)))
        harness.client.finish()
        await settle()

        #expect(harness.state.failure == .invalidInput, "a retired lookup overwrote the refusal")
        #expect(harness.state.lookup == .failed(LookupFailure(code: "invalid_request",
                                                             message: "Type a phrase to look up.",
                                                             retryable: false)),
                "the refusal is not what the delivery state shows")
        #expect(harness.client.streamCount == 1, "the refused replacement started a lookup of its own")
        #expect(harness.store.completions.isEmpty, "a retired lookup wrote device history")
        #expect(harness.store.cacheWrites == 0, "a retired lookup wrote a cache snapshot")
        #expect(harness.states == ["submitting", "provisional", "failed"],
                "reported \(harness.states)")
    }

    /// AC3: two valid submissions in a row are two lookups, one request each, and each
    /// carries the text the user typed rather than a normalized copy of it.
    @Test("Each valid online submission starts exactly one lookup, with the text as typed")
    func eachOnlineSubmissionStartsExactlyOneLookup() async throws {
        let harness = Harness()
        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        #expect(harness.client.streamCount == 1, "the first submission did not start exactly one lookup")

        harness.client.yield(.accepted(AcceptedEvent(requestId: UUID())))
        harness.client.finish()
        await settle()

        harness.coordinator.submit(phrase: "ЁЖ")
        try await harness.awaitStream(1)
        #expect(harness.client.streamCount == 2, "the second submission did not start exactly one lookup")
        harness.client.finish(toStream: 1)
        await settle()

        #expect(harness.client.submittedPhrases == [submittedPhrase, "ЁЖ"],
                "lookups carried \(harness.client.submittedPhrases)")
    }

    // MARK: - AC4 and AC5: the snapshot first, then the refresh

    /// AC4: the scope's snapshot is on screen while the request that will replace it is
    /// still open, and it stays labelled as the device's own copy until the persisted
    /// card arrives.
    @Test("The cached snapshot appears while the refresh is still running")
    func cachedSnapshotAppearsWhileRefreshing() async throws {
        let snapshot = cachedSnapshot()
        let harness = Harness(snapshot: snapshot)
        let generated = try events(fromFixture: "generated.sse")
        let persisted = try #require(completeCard(in: generated))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        try await waitUntil("the cached snapshot on screen") { harness.state.cachedCard != nil }

        #expect(harness.state.cachedCard == snapshot, "the screen showed the wrong snapshot")
        #expect(harness.state.lookup == .submitting,
                "the snapshot arrived with the delivery already past submitting")
        #expect(harness.state.isRefreshing, "a snapshot shown during a refresh was not labelled as refreshing")
        #expect(harness.state.failure == nil, "a running refresh reported a failure")
        #expect(harness.client.streamCount == 1, "the disk read put the request off")

        // `accepted` is progress, not content: the snapshot stays and the delivery
        // stays in submitting (AC5).
        harness.client.yield(.accepted(AcceptedEvent(requestId: UUID())))
        await settle()
        #expect(harness.state.lookup == .submitting, "accepted moved the delivery off submitting")
        #expect(harness.state.cachedCard == snapshot, "accepted took the snapshot away")
        #expect(harness.states == ["submitting"], "accepted reported \(harness.states)")

        for event in framesBeforeTerminal(generated) { harness.client.yield(event) }
        try await waitUntil("provisional content") { harness.state.lookup != .submitting }
        #expect(harness.state.cachedCard == snapshot, "provisional content displaced the snapshot")
        #expect(harness.state.isRefreshing, "provisional content stopped claiming a refresh")

        for event in generated where event.isTerminal { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the persisted card") { harness.state.cachedCard == persisted }
        #expect(harness.state.isRefreshing == false, "the refresh still claimed to run after complete")
    }

    /// AC5: `accepted` is not useful content. The screen stays where submitting put it,
    /// and only a real terminal event moves it.
    @Test("An accepted event leaves the state submitting")
    func acceptedLeavesTheStateSubmitting() async throws {
        let harness = Harness()
        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        harness.client.yield(.accepted(AcceptedEvent(requestId: UUID())))
        await settle()

        #expect(harness.state.lookup == .submitting, "accepted reported \(harness.state.lookup)")
        #expect(harness.state.isRefreshing, "an open lookup stopped claiming a refresh")
        #expect(harness.state.failure == nil, "accepted reported a failure")
        #expect(harness.states == ["submitting"], "accepted reported \(harness.states)")

        // An EOF with no terminal event is what really ends it, and it ends retryably
        // (the vector's `interrupted`).
        harness.client.fail(.interruptedStream)
        try await waitUntil("the interrupted failure") { harness.state.failure == .interrupted }
        #expect(harness.states == ["submitting", "failed"], "reported \(harness.states)")
    }

    // MARK: - AC6 and AC7: what a delivery is allowed to write

    /// AC6 and AC7: provisional content is never stored, and the one terminal
    /// completion of an active request writes the card and the submission exactly once
    /// — including when the stream hands the same `complete` twice more.
    @Test("Provisional content is never stored and one completion writes once")
    func previewIsNotStoredAndCompletionWritesOnce() async throws {
        let harness = Harness()
        let generated = try events(fromFixture: "generated.sse")
        let persisted = try #require(completeCard(in: generated))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        harness.client.yield(.accepted(AcceptedEvent(requestId: UUID())))
        for event in generated where event.isPreviewFrame { harness.client.yield(event) }
        try await waitUntil("provisional content") { harness.states.last == "provisional" }
        await settle()

        #expect(harness.store.writeAttempts == 0, "a preview reached storage")
        #expect(harness.store.cacheWrites == 0, "a preview wrote a cache snapshot")
        #expect(harness.store.historyWrites == 0, "a preview wrote device history")

        for event in generated where event.isTerminal { harness.client.yield(event) }
        try await waitUntil("the completion to be recorded") { harness.store.writeAttempts == 1 }

        // Duplicate callbacks on the same delivery: the effect was claimed the first
        // time, so nothing else may be written.
        harness.client.yield(.complete(CompleteEvent(card: persisted, servedFrom: .generated)))
        harness.client.yield(.complete(CompleteEvent(card: persisted, servedFrom: .generated)))
        harness.client.finish()
        await settle()

        #expect(harness.store.writeAttempts == 1, "more than one completion write was started")
        #expect(harness.store.completions.count == 1, "more than one completion landed")
        #expect(harness.store.completions.first?.card == persisted, "the wrong card was recorded")
        #expect(harness.store.completions.first?.phrase == submittedPhrase,
                "the history row did not keep the text as submitted")
        #expect(harness.store.cacheWrites == 1, "the completion did not cache the card it recorded")
        #expect(harness.store.historyWrites == 1, "the completion did not append one history entry")
        let wanted = CompleteEvent(card: persisted, servedFrom: .generated)
        #expect(harness.state.lookup == .complete(wanted), "the completed card is not what the screen shows")
        #expect(harness.state.cachedCard == persisted, "the completed card did not become the snapshot")
        #expect(harness.states == ["submitting", "provisional", "complete"],
                "reported \(harness.states)")
    }

    /// A stored hit completes without ever offering provisional content, and it earns
    /// the same single write.
    @Test("A stored completion writes once without provisional content")
    func storedCompletionWritesOnce() async throws {
        let harness = Harness()
        let stored = try events(fromFixture: "stored.sse")
        let persisted = try #require(completeCard(in: stored))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in stored { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the completion to be recorded") { harness.store.writeAttempts == 1 }
        await settle()

        #expect(harness.states == ["submitting", "complete"], "reported \(harness.states)")
        #expect(harness.store.cacheWrites == 1, "the stored hit wrote \(harness.store.cacheWrites) snapshots")
        #expect(harness.store.historyWrites == 1, "the stored hit wrote \(harness.store.historyWrites) rows")
        #expect(harness.state.failure == nil, "a completed stored hit reported a failure")
        let wanted = CompleteEvent(card: persisted, servedFrom: .stored)
        #expect(harness.state.lookup == .complete(wanted), "the stored card is not what the screen shows")
    }

    // MARK: - AC8: a save that fails

    /// AC8: the lookup succeeded, so the card stays readable, and what the screen adds
    /// is that this scope could not keep its copy. A save that later comes off clears
    /// the complaint without touching the card.
    @Test("A failed cache write leaves the completed card readable and says storage")
    func failedSaveKeepsCardReadable() async throws {
        let harness = Harness()
        harness.store.writeFailure = CardStoreFailure.sql(operation: "INSERT INTO device_history",
                                                         result: SQLITE_CONSTRAINT,
                                                         message: "this card is already mapped elsewhere")
        let stored = try events(fromFixture: "stored.sse")
        let persisted = try #require(completeCard(in: stored))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in stored { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the storage failure") { harness.state.failure == .storage }

        let wanted = CompleteEvent(card: persisted, servedFrom: .stored)
        #expect(harness.state.lookup == .complete(wanted), "a failed save took the delivered card away")
        #expect(harness.state.cachedCard == persisted, "a failed save hid the delivered card")
        #expect(harness.state.isRefreshing == false, "a terminal lookup still claimed a refresh")
        #expect(harness.store.writeAttempts == 1, "one completion was saved more than once")
        #expect(harness.states == ["submitting", "complete"], "reported \(harness.states)")

        // Retrying is explicit, and it re-sends the same text. This attempt fails to
        // save as well, so the screen keeps saying storage.
        harness.coordinator.retry()
        try await harness.awaitStream(1)
        #expect(harness.client.streamCount == 2, "retry did not start a lookup")
        let resent = harness.client.submittedPhrases.last ?? ""
        #expect(resent == submittedPhrase, "retry sent \(resent)")
        for event in stored { harness.client.yield(event, toStream: 1) }
        harness.client.finish(toStream: 1)
        // A retry clears the complaint as it starts, so the gate waits for this
        // attempt's own write to be made and refused.
        try await waitUntil("the second save to be refused") {
            harness.store.writeAttempts == 2 && harness.state.failure == .storage
        }
        #expect(harness.state.failure == .storage, "a second failed save stopped reporting storage")

        // And when the save does come off, the card on screen is still the same card.
        harness.store.writeFailure = nil
        harness.coordinator.retry()
        try await harness.awaitStream(2)
        for event in stored { harness.client.yield(event, toStream: 2) }
        harness.client.finish(toStream: 2)
        try await waitUntil("the third save to land") {
            harness.store.writeAttempts == 3
                && harness.log.lines.contains { $0.hasPrefix("completion saved ->") }
        }
        #expect(harness.state.lookup == .complete(wanted), "a save that came off changed the card on screen")
        #expect(harness.client.submittedPhrases
                == [submittedPhrase, submittedPhrase, submittedPhrase],
                "retry did not reuse the submitted text")
    }

    // MARK: - AC9: a retired request lands nowhere

    /// AC9: cancelling a lookup whose `complete` is already on its way stops the write
    /// before it is initiated. The frame is delivered, the screen goes to `idle`, and
    /// neither store is touched.
    @Test("Cancelling while a complete is queued starts no write and repaints nothing")
    func cancelBeforeTheWriteStarts() async throws {
        let snapshot = cachedSnapshot()
        let harness = Harness(snapshot: snapshot)
        let generated = try events(fromFixture: "generated.sse")
        let persisted = try #require(completeCard(in: generated))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in framesBeforeTerminal(generated) { harness.client.yield(event) }
        // Both halves of what the screen is showing when the user taps Cancel: the
        // snapshot the submission read, and the provisional content it is replacing.
        try await waitUntil("the snapshot and the preview to be on screen") {
            harness.state.cachedCard != nil && harness.states.last == "provisional"
        }
        // Retire in the same turn the terminal frame is queued: the consumer has not
        // read it yet, and a retired request must not begin its save.
        harness.client.yield(.complete(CompleteEvent(card: persisted, servedFrom: .generated)))
        harness.coordinator.cancel()
        harness.client.finish()
        await settle()

        #expect(harness.state.lookup == .idle, "a cancelled lookup is not idle")
        #expect(harness.store.writeAttempts == 0, "a cancelled lookup started a completion write")
        #expect(harness.store.cacheWrites == 0, "a cancelled lookup wrote a cache snapshot")
        #expect(harness.store.historyWrites == 0, "a cancelled lookup wrote device history")
        #expect(harness.state.cachedCard == snapshot, "cancellation discarded the snapshot")
    }

    /// AC9: a write that was already under way when its request was superseded commits
    /// as itself, and it may not be charged to the newer request either — the row that
    /// lands is the retired request's, and the newer one still owes its own single row.
    @Test("A superseded request's save commits as itself and writes nothing for the newer request")
    func supersededSaveCommitsAsItself() async throws {
        let harness = Harness()
        let replacement = "второй  раз"
        harness.store.writeGate = Gate()
        let stored = try events(fromFixture: "stored.sse")

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in stored { harness.client.yield(event) }
        try await waitUntil("the first save to be under way") { harness.store.writeAttempts == 1 }

        harness.coordinator.submit(phrase: replacement)
        try await harness.awaitStream(1)
        harness.store.writeGate?.openNow()
        await settle()

        #expect(harness.state.lookup == .submitting, "the retired request's save repainted the screen")
        #expect(harness.state.failure == nil, "the retired request's save reached the new screen")
        #expect(harness.store.completions.filter { $0.phrase == submittedPhrase }.count == 1,
                "the superseded save did not commit as itself")
        #expect(harness.store.completions.filter { $0.phrase == replacement }.isEmpty,
                "the superseded save wrote a row for the newer request")

        // The newer request's own completion then writes its own single row.
        harness.store.writeGate = nil
        for event in stored { harness.client.yield(event, toStream: 1) }
        harness.client.finish(toStream: 1)
        try await waitUntil("the second row to land") {
            harness.store.completions.filter { $0.phrase == replacement }.count == 1
        }
        #expect(harness.store.completions.count == 2, "two completed lookups wrote \(harness.store.completions.count) rows")
        #expect(harness.client.streamCount == 2, "lookups were not started one per submission")
    }

    /// AC7 and AC9: the row a completion earned outlives the request that saw it.
    /// A replacement lands while that request's claimed save is still on its way to
    /// the store, and it takes the save's right to repaint — not its row: the write
    /// reaches the store, records the lookup that completed, and says nothing on the
    /// screen that has taken its place.
    @Test("A claimed save survives its request being retired before the store is reached")
    func claimedWriteSurvivesRetirementBeforeTheStoreIsReached() async throws {
        let harness = Harness()
        let replacement = "второй  раз"
        let stored = try events(fromFixture: "stored.sse")
        let persisted = try #require(completeCard(in: stored))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in stored { harness.client.yield(event) }
        try await waitUntil("the first lookup to complete on screen") {
            harness.state.lookup != .submitting
        }
        // Retire the request that just completed: its save was claimed, and this
        // submission is what it races.
        harness.coordinator.submit(phrase: replacement)
        try await harness.awaitStream(1)
        harness.client.finish(toStream: 0)

        try await waitUntil("the claimed save to reach the store") {
            harness.store.writeAttempts == 1
        }
        await settle()

        #expect(harness.store.completions.count == 1,
                "the claimed save landed \(harness.store.completions.count) times")
        let row = try #require(harness.store.completions.first)
        #expect(row.phrase == submittedPhrase, "the claimed save recorded \(row.phrase)")
        #expect(row.card == persisted, "the claimed save recorded another lookup's card")
        #expect(harness.store.cacheWrites == 1, "the claimed save wrote \(harness.store.cacheWrites) snapshots")
        #expect(harness.store.historyWrites == 1, "the claimed save appended \(harness.store.historyWrites) rows")

        // What retirement does take away is the save's right to report.
        #expect(harness.state.lookup == .submitting, "the retired request's save repainted the newer screen")
        #expect(harness.state.cachedCard == nil, "the retired request's save put a card on the newer screen")
        #expect(harness.state.failure == nil, "the retired request's save reported a failure on the newer screen")
        #expect(harness.client.submittedPhrases == [submittedPhrase, replacement],
                "the replacement sent \(harness.client.submittedPhrases)")
    }

    /// The write a completion claims stays visible to its own owner until it lands, because an owner
    /// with a short life has to be able to wait for it: a Share extension's process can be suspended
    /// the moment its host is told the run ended, which would cut off a save the lookup had already
    /// earned. Nil before the claim, the task while the write runs, and nil again once it has
    /// committed — the slot never names a save that already landed, so a wait is never wasted and a
    /// nil answer really means there is nothing left to wait for.
    @Test("pendingCompletionSave names the claimed save until it lands")
    func pendingCompletionSaveTracksTheClaimedSave() async throws {
        let harness = Harness()
        let stored = try events(fromFixture: "stored.sse")
        harness.store.writeGate = Gate()

        #expect(harness.coordinator.pendingCompletionSave == nil,
                "a coordinator with nothing running offered a save")

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in stored { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the completion write to be under way") { harness.store.writeAttempts == 1 }

        let save = try #require(harness.coordinator.pendingCompletionSave,
                                "a claimed save was invisible to its owner")
        #expect(harness.store.completions.isEmpty, "the gated save committed before its gate opened")

        harness.store.writeGate?.openNow()
        _ = await save.value
        #expect(harness.coordinator.pendingCompletionSave == nil,
                "a save that had landed was still offered as pending")
        #expect(harness.store.completions.count == 1,
                "the awaited save wrote \(harness.store.completions.count) rows")
    }

    /// The slot belongs to the newest claim. A superseded save keeps its own row to commit, and when
    /// it lands it may not empty the slot a newer save is standing in: an owner asking afterwards
    /// would then be told nothing is running while a write is on its way to the store, which is the
    /// same loss this seam exists to prevent.
    @Test("A save that lands after a newer claim leaves the newer save visible")
    func aSaveLandingAfterANewerClaimLeavesTheNewerSaveVisible() async throws {
        let harness = Harness()
        let replacement = "второй  раз"
        let stored = try events(fromFixture: "stored.sse")
        let firstGate = Gate()
        harness.store.writeGate = firstGate

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in stored { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the first save to be under way") { harness.store.writeAttempts == 1 }
        let firstSave = try #require(harness.coordinator.pendingCompletionSave,
                                     "the first save was never offered to its owner")

        // Supersede it, then complete the newer request behind a gate of its own, so both writes are
        // in flight at once and neither can finish between two checks.
        let secondGate = Gate()
        harness.store.writeGate = secondGate
        harness.coordinator.submit(phrase: replacement)
        #expect(harness.coordinator.pendingCompletionSave == nil,
                "retiring a request left its in-flight save offered as pending")
        try await harness.awaitStream(1)
        for event in stored { harness.client.yield(event, toStream: 1) }
        harness.client.finish(toStream: 1)
        try await waitUntil("the second save to be under way") { harness.store.writeAttempts == 2 }
        let secondSave = try #require(harness.coordinator.pendingCompletionSave,
                                      "the newer claim did not take the slot")

        // The older write lands first: it keeps its own row, and it hands back nothing's slot. The
        // newer save is still behind its gate, so anything offered as pending now is that newer one.
        firstGate.openNow()
        _ = await firstSave.value
        #expect(harness.coordinator.pendingCompletionSave != nil,
                "the older save emptied the slot a newer save was standing in")
        #expect(harness.store.completions.filter { $0.phrase == submittedPhrase }.count == 1,
                "the superseded save did not commit as itself")
        #expect(harness.store.completions.filter { $0.phrase == replacement }.isEmpty,
                "the superseded save wrote the newer request's row")

        secondGate.openNow()
        _ = await secondSave.value
        #expect(harness.coordinator.pendingCompletionSave == nil,
                "two finished saves still left something offered as pending")
        #expect(harness.store.completions.count == 2,
                "two completed lookups wrote \(harness.store.completions.count) rows")
    }

    /// AC9: a snapshot that arrives after its own request already completed — or after
    /// its card was corrected — cannot put the older card back on screen. A lookup
    /// that only *failed* is the other half of the rule, and it is the test below this
    /// one: there the late read is the content the screen keeps.
    @Test("Cache data arriving after a completion or a correction is ignored")
    func lateCacheDataIsIgnored() async throws {
        let snapshot = cachedSnapshot()
        let harness = Harness(snapshot: snapshot)
        harness.store.readGate = Gate()
        let generated = try events(fromFixture: "generated.sse")
        let stored = try events(fromFixture: "stored.sse")
        let persisted = try #require(completeCard(in: generated))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in generated { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the persisted card") { harness.state.cachedCard == persisted }
        #expect(harness.store.reads == 1, "the snapshot read did not start")

        // The read now answers with the snapshot the screen has already moved past.
        harness.store.readGate?.openNow()
        await settle()
        let wanted = CompleteEvent(card: persisted, servedFrom: .generated)
        #expect(harness.state.cachedCard == persisted, "a late snapshot displaced the persisted card")
        #expect(harness.state.lookup == .complete(wanted), "a late snapshot changed the delivery state")

        // The same guard behind a correction: the corrected card is the newer content.
        let correctedCard = corrected(persisted, meaning: "Правка, которая сохранена.")
        harness.coordinator.applyCorrection(correctedCard)
        #expect(harness.state.cachedCard == correctedCard, "the correction did not update the snapshot")

        // A later submission whose read is gated past its own completion shows the rule
        // again with nothing from the previous request left to confuse it.
        harness.store.readGate = Gate()
        harness.coordinator.submit(phrase: "ЁЖ")
        try await harness.awaitStream(1)
        for event in stored { harness.client.yield(event, toStream: 1) }
        harness.client.finish(toStream: 1)
        try await waitUntil("the second completion to be recorded") {
            harness.store.writeAttempts == 2
        }
        harness.store.readGate?.openNow()
        await settle()
        let secondWanted = CompleteEvent(card: persisted, servedFrom: .stored)
        #expect(harness.state.lookup == .complete(secondWanted),
                "a late read after the second completion repainted the screen")
        #expect(harness.state.cachedCard == persisted, "a late read replaced the second completion's card")
    }

    /// AC1 and item 11: a read that is still running when the refresh breaks is not
    /// a late arrival. The failure cleared the preview and left the screen with
    /// nothing of its own, and the snapshot is exactly the content a failed lookup
    /// keeps — so a read that answers after the refusal goes up beside that refusal
    /// and changes nothing else about it.
    @Test("A snapshot that arrives after a failed refresh is shown beside the failure")
    func snapshotArrivingAfterAFailedRefreshIsPublished() async throws {
        let snapshot = cachedSnapshot()
        let harness = Harness(snapshot: snapshot)
        harness.store.readGate = Gate()
        let errors = try events(fromFixture: "error.sse")

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        #expect(harness.state.cachedCard == nil, "the gated read published a snapshot early")

        // The refusal arrives first, while the read is still parked on the gate:
        // this is the ordering the scenario run scores on cache-first cannot reach.
        for event in errors { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the unsupported_phrase refusal") { harness.state.failure != nil }
        await settle()

        let refusal = MobileFailure.generation(code: "unsupported_phrase", retryable: false)
        #expect(harness.state.failure == refusal, "reported \(String(describing: harness.state.failure))")
        #expect(harness.state.cachedCard == nil, "the snapshot landed before its read was opened")
        #expect(harness.store.reads == 1, "the snapshot read did not start")

        harness.store.readGate?.openNow()
        await settle()

        #expect(harness.state.cachedCard == snapshot,
                "a snapshot that arrived after a failed refresh was dropped")
        #expect(harness.state.failure == refusal, "the late snapshot changed the failure")
        #expect(harness.state.isRefreshing == false, "a lookup the stream ended claims a refresh")
        if case let .failed(lookupFailure) = harness.state.lookup {
            #expect(lookupFailure.code == "unsupported_phrase" && lookupFailure.retryable == false,
                    "the delivery state moved with the late snapshot: \(lookupFailure.code)")
        } else {
            Issue.record("the late snapshot moved the delivery state off the refusal")
        }
        #expect(harness.states == ["submitting", "failed"], "reported \(harness.states)")
        #expect(harness.store.cacheWrites == 0, "a failed lookup wrote a cache snapshot")
        #expect(harness.store.historyWrites == 0, "a failed lookup wrote device history")
        #expect(harness.client.streamCount == 1, "the late snapshot started another lookup")

        // The refusal still decides what a tap does: an unsupported phrase is not
        // worth resending, snapshot or not.
        harness.coordinator.retry()
        await settle()
        #expect(harness.client.streamCount == 1, "a non-retryable failure with a snapshot was resent")
    }

    // MARK: - A cache read that cannot answer

    /// AC1 and AC3: a scope whose cache cannot answer is still a scope worth looking
    /// up. The refused read is not the lookup's failure: the one request still goes
    /// out, no snapshot is invented for the gap, and the delivered card completes
    /// and becomes the snapshot the way a completion's card always does.
    @Test("A cache read that fails online still sends its one request and completes")
    func onlineCacheReadFailureStillCompletes() async throws {
        let harness = Harness(snapshot: cachedSnapshot())
        harness.store.readFailure = CardStoreFailure.sql(
            operation: "SELECT card_json FROM card WHERE phrase_key = ?1",
            result: SQLITE_READONLY, message: "the read-only database refused the lookup")
        let stored = try events(fromFixture: "stored.sse")
        let persisted = try #require(completeCard(in: stored))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        try await waitUntil("the refused cache read to answer") { harness.store.reads == 1 }
        await settle()

        #expect(harness.client.streamCount == 1, "a refused cache read held the request back or sent another")
        #expect(harness.state.cachedCard == nil, "a refused cache read invented a snapshot")
        #expect(harness.state.lookup == .submitting, "a refused cache read ended the lookup early")
        #expect(harness.state.failure == nil, "a refused cache read was reported as the lookup's failure")
        #expect(harness.state.isRefreshing, "a refused cache read stopped claiming a refresh")

        for event in stored { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the completion to be recorded") { harness.store.writeAttempts == 1 }
        await settle()

        let wanted = CompleteEvent(card: persisted, servedFrom: .stored)
        #expect(harness.state.lookup == .complete(wanted), "the delivered card is not what the screen shows")
        #expect(harness.state.cachedCard == persisted, "the completed card did not become the snapshot")
        #expect(harness.state.failure == nil, "a completed lookup reported a failure")
        #expect(harness.state.isRefreshing == false, "a completed lookup still claims a refresh")
        #expect(harness.store.cacheWrites == 1, "the completion wrote \(harness.store.cacheWrites) snapshots")
        #expect(harness.store.historyWrites == 1, "the completion wrote \(harness.store.historyWrites) rows")
        #expect(harness.states == ["submitting", "complete"], "reported \(harness.states)")
    }

    /// The same refusal where the snapshot was the only possible answer: a device
    /// known offline whose cache also cannot answer has nothing to show, so it says
    /// offline beside no snapshot, sends nothing, and still waits for an explicit
    /// tap once the connection is back.
    @Test("A known-offline submission whose cache read fails says offline with no snapshot")
    func offlineCacheReadFailureSaysOfflineWithNoSnapshot() async throws {
        let harness = Harness(snapshot: cachedSnapshot(), offline: true)
        harness.store.readFailure = CardStoreFailure.sql(
            operation: "SELECT card_json FROM card WHERE phrase_key = ?1",
            result: SQLITE_READONLY, message: "the read-only database refused the lookup")

        harness.coordinator.submit(phrase: submittedPhrase)
        try await waitUntil("the offline failure") { harness.state.failure == .offline }
        await settle()

        #expect(harness.store.reads == 1, "an offline submission did not read the cache")
        #expect(harness.client.streamCount == 0, "a known-offline submission sent a request")
        #expect(harness.state.cachedCard == nil, "a refused cache read invented a snapshot for an offline lookup")
        #expect(harness.state.failure == .offline, "reported \(String(describing: harness.state.failure))")
        #expect(harness.state.failure?.isRetryable == true, "the offline verdict is not retryable")
        #expect(harness.state.lookup != .submitting, "the offline lookup never ended")
        #expect(harness.state.isRefreshing == false, "an offline lookup claims a refresh")
        #expect(harness.store.cacheWrites == 0, "an offline read wrote a cache snapshot")
        #expect(harness.store.historyWrites == 0, "an offline read wrote device history")
        #expect(harness.states == ["submitting", "failed"], "reported \(harness.states)")

        // Recovery is still not a submission, and the tap that follows one re-sends
        // the text as typed.
        harness.connectivity.isOffline = false
        harness.store.readFailure = nil
        await settle()
        #expect(harness.client.streamCount == 0, "connectivity recovery replayed the lookup")
        harness.coordinator.retry()
        try await harness.awaitStream(0)
        #expect(harness.client.submittedPhrases == [submittedPhrase],
                "retry sent \(harness.client.submittedPhrases)")
        harness.client.finish()
        await settle()
    }

    // MARK: - Cancellation and the surface coming and going

    /// Cancellation ends an in-flight lookup at `idle` and writes nothing, whatever the
    /// stream goes on to send; a completed card or a failure survives until the next
    /// submission, and neither a disappearance nor a reappearance submits anything.
    @Test("Cancellation ends an in-flight lookup idle and leaves finished results alone")
    func cancellationFollowsWhatWasOnScreen() async throws {
        let snapshot = cachedSnapshot()

        // In flight: back to idle, snapshot kept, nothing written, late frames ignored.
        let inflight = Harness(snapshot: snapshot)
        let generated = try events(fromFixture: "generated.sse")
        let persisted = try #require(completeCard(in: generated))
        inflight.coordinator.submit(phrase: submittedPhrase)
        try await inflight.awaitStream(0)
        for event in framesBeforeTerminal(generated) { inflight.client.yield(event) }
        // Cancel with both halves of the screen already up: the snapshot the
        // submission read, and the provisional content on top of it.
        try await waitUntil("the snapshot and the preview to be on screen") {
            inflight.state.cachedCard != nil && inflight.states.last == "provisional"
        }
        inflight.coordinator.cancel()
        await settle()
        #expect(inflight.state.lookup == .idle, "a cancelled in-flight lookup is not idle")
        #expect(inflight.state.cachedCard == snapshot, "cancellation discarded the snapshot")
        #expect(inflight.state.failure == nil, "a cancellation reported a failure")
        #expect(inflight.state.isRefreshing == false, "a cancelled lookup still claims a refresh")
        inflight.client.yield(.complete(CompleteEvent(card: persisted, servedFrom: .generated)))
        inflight.client.finish()
        await settle()
        #expect(inflight.states == ["submitting", "provisional", "idle"], "reported \(inflight.states)")
        #expect(inflight.store.cacheWrites == 0, "a cancelled lookup wrote a cache snapshot")
        #expect(inflight.store.historyWrites == 0, "a cancelled lookup wrote device history")

        // Completed: the surface going away and coming back shows the same card and
        // starts nothing new.
        let completed = Harness()
        let stored = try events(fromFixture: "stored.sse")
        completed.coordinator.submit(phrase: submittedPhrase)
        try await completed.awaitStream(0)
        for event in stored { completed.client.yield(event) }
        completed.client.finish()
        try await waitUntil("the completed card") { completed.state.lookup != .submitting }
        let screenAfterCompletion = completed.state
        completed.coordinator.cancel()
        await settle()
        #expect(completed.state == screenAfterCompletion,
                "dismissing a completed lookup changed the screen")
        #expect(completed.states == ["submitting", "complete"], "reported \(completed.states)")
        #expect(completed.client.streamCount == 1, "dismissing a completed lookup started another lookup")

        // Failed: the reason stays on screen, and reappearing does not resubmit it.
        let failed = Harness()
        let errors = try events(fromFixture: "error.sse")
        failed.coordinator.submit(phrase: submittedPhrase)
        try await failed.awaitStream(0)
        for event in errors { failed.client.yield(event) }
        failed.client.finish()
        try await waitUntil("the failure") { failed.state.failure != nil }
        let screenAfterFailure = failed.state
        failed.coordinator.cancel()
        await settle()
        #expect(failed.state == screenAfterFailure, "dismissing a failed lookup changed the screen")
        #expect(failed.client.streamCount == 1, "cancelling a failed lookup started another lookup")
    }

    // MARK: - AC12: corrections

    /// AC12: a saved correction replaces the visible card and the snapshot beside it,
    /// and it is not a lookup: no request, no history entry, and no cache write of its
    /// own — the editor's save already put the corrected snapshot into the scope, and
    /// this callback only says the surface is showing a newer revision of a card this
    /// device already completed a lookup for.
    @Test("Applying a correction replaces the card without another history entry")
    func correctionReplacesVisibleContentWithoutHistory() async throws {
        let harness = Harness(snapshot: cachedSnapshot())
        let generated = try events(fromFixture: "generated.sse")
        let persisted = try #require(completeCard(in: generated))

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in generated { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the first completion to be recorded") { harness.store.writeAttempts == 1 }
        await settle()

        let edited = corrected(persisted, meaning: "Правка сохранена в карточке.")
        harness.coordinator.applyCorrection(edited)
        await settle()

        let wanted = CompleteEvent(card: edited, servedFrom: .stored)
        #expect(harness.state.lookup == .complete(wanted), "the corrected card is not what the screen shows")
        #expect(harness.state.cachedCard == edited, "the snapshot beside it was not updated")
        #expect(harness.state.failure == nil, "a correction reported a failure")
        #expect(harness.store.completions.count == 1, "a correction recorded another completion")
        #expect(harness.store.historyWrites == 1, "a correction appended device history")
        #expect(harness.store.cacheWrites == 1,
                "a correction wrote a cache snapshot of its own, on top of the completion's")
        #expect(harness.client.streamCount == 1, "a correction started a lookup")
        #expect(harness.states == ["submitting", "provisional", "complete"],
                "a correction moved the delivery state: \(harness.states)")

        // A correction to another card, and an older revision of this one, change
        // nothing: saving from History must not replace an unrelated result, and a late
        // arrival may not overwrite a newer snapshot (ADR 0001 item 9).
        harness.coordinator.applyCorrection(cachedSnapshot())
        harness.coordinator.applyCorrection(persisted)
        await settle()
        #expect(harness.state.lookup == .complete(wanted),
                "an unrelated or older correction replaced the corrected card")
        #expect(harness.state.cachedCard == edited, "an unrelated or older correction moved the snapshot")
        #expect(harness.store.completions.count == 1, "a rejected correction wrote device history")

        // A correction while nothing is completed cannot invent a result either.
        let idle = Harness()
        idle.coordinator.applyCorrection(edited)
        #expect(idle.state.lookup == .idle, "a correction invented a result for an idle screen")
    }

    /// AC7 and ADR 0001 item 9: a completion can re-deliver a card this scope already
    /// holds a newer revision of — the snapshot the submission read is a corrected copy
    /// of the card the lookup then resolves to. The store settles that clash by keeping
    /// the higher revision, so the screen keeps it too rather than falling back to the
    /// revision the cache has moved past, and the clash changes nothing about the write:
    /// the lookup still completed once, on the text as typed.
    @Test("A completion older than the snapshot shown keeps the newer card and still writes once")
    func olderCompletionKeepsTheNewerSnapshotAndWritesHistoryOnce() async throws {
        let generated = try events(fromFixture: "generated.sse")
        let delivered = try #require(completeCard(in: generated))
        // The same card, one revision on: what an editor's save left in this scope.
        let newer = corrected(delivered, meaning: "Более новая правка этой карточки.")
        let harness = Harness(snapshot: newer)
        harness.store.readGate = Gate()

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)

        // The read answers first, while the refresh is still mid-delivery, so the newer
        // revision is what the screen holds when the older completion lands.
        harness.store.readGate?.openNow()
        try await waitUntil("the newer snapshot to reach the screen") {
            harness.state.cachedCard == newer
        }
        #expect(harness.state.lookup == .submitting, "the gated read moved the delivery state")

        for event in generated { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the completion to be recorded") { harness.store.writeAttempts == 1 }
        await settle()

        // The newer revision stays in view, in both halves of the screen, so the surface
        // and the scope it reads agree.
        let wanted = CompleteEvent(card: newer, servedFrom: .generated)
        #expect(harness.state.lookup == .complete(wanted),
                "an older completion displayed its own revision instead of the newer one shown before it")
        #expect(harness.state.cachedCard == newer,
                "an older completion replaced the newer snapshot beside it")
        #expect(harness.state.failure == nil, "a completion that only updated nothing reported a failure")
        #expect(harness.state.isRefreshing == false, "a completed lookup claims a refresh")

        // One history row, for the text as typed, recording the card the backend sent.
        #expect(harness.store.completions.count == 1, "an older completion wrote device history twice")
        #expect(harness.store.historyWrites == 1, "an older completion appended device history twice")
        #expect(harness.store.cacheWrites == 1, "an older completion wrote two cache snapshots")
        let recorded = try #require(harness.store.completions.first)
        #expect(recorded.card == delivered,
                "the completion write recorded \(recorded.card.revision) instead of the delivered card")
        #expect(recorded.phrase == submittedPhrase, "the completion recorded \(recorded.phrase)")

        #expect(harness.states == ["submitting", "provisional", "complete"],
                "reported \(harness.states)")
        #expect(harness.client.streamCount == 1, "an older completion started another lookup")
        #expect(harness.store.reads == 1, "an older completion read the cache twice")

        // The newer revision is now what a later callback has to beat: the revision the
        // backend just re-delivered is older than the screen, so it changes nothing.
        harness.coordinator.applyCorrection(delivered)
        await settle()
        #expect(harness.state.lookup == .complete(wanted),
                "a correction older than the shown revision replaced it")
        #expect(harness.store.completions.count == 1, "a rejected correction wrote device history")

        // The next revision does beat it, and still without a history entry.
        let newest = corrected(newer, meaning: "Самая новая правка этой карточки.")
        harness.coordinator.applyCorrection(newest)
        await settle()
        #expect(harness.state.lookup == .complete(CompleteEvent(card: newest, servedFrom: .stored)),
                "a newer correction did not replace the revision it corrected")
        #expect(harness.state.cachedCard == newest, "a newer correction did not update the snapshot")
        #expect(harness.store.completions.count == 1, "a correction wrote device history")
    }

    // MARK: - AC10 and AC11: offline, retry, and recovery

    /// AC2, AC10 and AC11 together: a known-offline submission sends nothing and shows
    /// the scope's snapshot beside a retryable failure; the connection coming back
    /// starts nothing by itself; and an explicit retry re-sends the text as typed and
    /// completes normally.
    @Test("A known-offline submission fails retryably beside its snapshot and never replays itself")
    func offlineSubmissionFailsWithoutARequestAndRecoveryNeedsAnExplicitRetry() async throws {
        let snapshot = cachedSnapshot()
        let harness = Harness(snapshot: snapshot, offline: true)

        harness.coordinator.submit(phrase: submittedPhrase)
        try await waitUntil("the offline failure") { harness.state.failure == .offline }

        #expect(harness.client.streamCount == 0, "a known-offline submission sent a request")
        #expect(harness.state.lookup != .submitting, "the lookup never ended")
        #expect(harness.state.cachedCard == snapshot, "an offline hit showed no snapshot")
        #expect(harness.state.failure?.isRetryable == true, "the offline failure is not retryable")
        #expect(harness.state.isRefreshing == false, "an offline lookup claims a refresh")
        #expect(harness.store.cacheWrites == 0, "an offline read wrote a cache snapshot")
        #expect(harness.store.historyWrites == 0, "an offline read wrote device history")
        #expect(harness.states == ["submitting", "failed"], "reported \(harness.states)")

        // The connection returns. Nothing replays: only the user asks again.
        harness.connectivity.isOffline = false
        await settle()
        await settle()
        #expect(harness.client.streamCount == 0, "connectivity recovery replayed the lookup")
        #expect(harness.state.failure == .offline, "recovery silently changed a failed lookup")

        harness.coordinator.retry()
        try await harness.awaitStream(0)
        #expect(harness.client.streamCount == 1, "retry did not send exactly one lookup")
        #expect(harness.client.submittedPhrases == [submittedPhrase],
                "retry sent \(harness.client.submittedPhrases)")
        let stored = try events(fromFixture: "stored.sse")
        for event in stored { harness.client.yield(event) }
        harness.client.finish()
        let persisted = try #require(completeCard(in: stored))
        try await waitUntil("the retry to report complete") {
            collapse(harness.log.stateNames).last == "complete"
        }
        #expect(harness.state.lookup == .complete(CompleteEvent(card: persisted, servedFrom: .stored)),
                "the retry did not complete")

        // An offline miss has no snapshot to show and is otherwise the same failure.
        let miss = Harness(offline: true)
        miss.coordinator.submit(phrase: submittedPhrase)
        try await waitUntil("the offline failure") { miss.state.failure == .offline }
        #expect(miss.state.cachedCard == nil, "an offline miss invented a snapshot")
        #expect(miss.client.streamCount == 0, "an offline miss sent a request")
        #expect(miss.states == ["submitting", "failed"], "reported \(miss.states)")
    }

    /// AC11 and the transport's authority: connectivity said the device was reachable
    /// when the submission went out, and the connection then dropped. The typed offline
    /// error is what decides — the stale flag does not keep the lookup refreshing — the
    /// snapshot stays, and recovery waits for a tap.
    @Test("An offline error from the transport decides, and recovery never replays it")
    func transportOfflineErrorIsAuthoritative() async throws {
        let snapshot = cachedSnapshot()
        let harness = Harness(snapshot: snapshot)
        harness.connectivity.isOffline = false

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        try await waitUntil("the cached snapshot") { harness.state.cachedCard != nil }
        #expect(harness.client.streamCount == 1, "the submission did not send its one request")

        harness.client.fail(.offline)
        try await waitUntil("the offline failure") { harness.state.failure == .offline }
        #expect(harness.state.cachedCard == snapshot, "the transport's offline error dropped the snapshot")
        #expect(harness.state.isRefreshing == false, "a lookup the transport ended still claims a refresh")
        #expect(harness.state.failure?.isRetryable == true, "the transport's offline error is not retryable")
        #expect(harness.store.cacheWrites == 0, "a lookup that never completed wrote a cache snapshot")
        #expect(harness.store.historyWrites == 0, "a lookup that never completed wrote device history")

        await settle()
        await settle()
        #expect(harness.client.streamCount == 1, "an offline failure replayed itself")
        #expect(harness.states == ["submitting", "failed"], "reported \(harness.states)")

        harness.coordinator.retry()
        try await harness.awaitStream(1)
        #expect(harness.client.streamCount == 2, "the explicit retry did not send a lookup")
    }

    /// AC10: retry reuses the submitted text after a retryable failure and does nothing
    /// at all after one that is not — a second `unsupported_phrase` is the same refusal,
    /// bought with a request nobody asked for.
    @Test("Retry resends the saved phrase only after a retryable failure")
    func retryActsOnlyOnRetryableFailures() async throws {
        // Not retryable: the server says this phrase is not in its data.
        let refused = Harness()
        let errors = try events(fromFixture: "error.sse")
        refused.coordinator.submit(phrase: "нет такой фразы")
        try await refused.awaitStream(0)
        for event in errors { refused.client.yield(event) }
        refused.client.finish()
        try await waitUntil("the unsupported_phrase failure") {
            refused.state.failure == .generation(code: "unsupported_phrase", retryable: false)
        }
        refused.coordinator.retry()
        await settle()
        #expect(refused.client.streamCount == 1, "a non-retryable failure was resent")

        // Retryable: the stream broke. The retry carries the same text.
        let broken = Harness()
        broken.coordinator.submit(phrase: submittedPhrase)
        try await broken.awaitStream(0)
        broken.client.fail(.interruptedStream)
        try await waitUntil("the interrupted failure") { broken.state.failure == .interrupted }
        broken.coordinator.retry()
        try await broken.awaitStream(1)
        #expect(broken.client.streamCount == 2, "an interrupted lookup was not retried")
        #expect(broken.client.submittedPhrases == [submittedPhrase, submittedPhrase],
                "the retry sent \(broken.client.submittedPhrases)")

        // A screen with nothing to retry asks for nothing.
        let done = Harness()
        let stored = try events(fromFixture: "stored.sse")
        done.coordinator.submit(phrase: submittedPhrase)
        try await done.awaitStream(0)
        for event in stored { done.client.yield(event) }
        done.client.finish()
        try await waitUntil("the completion") { done.state.lookup != .submitting }
        done.coordinator.retry()
        await settle()
        #expect(done.client.streamCount == 1, "a completed lookup was resent by a retry")

        // A timeout is retryable, and its retry re-sends the phrase too.
        let slow = Harness()
        slow.coordinator.submit(phrase: submittedPhrase)
        try await slow.awaitStream(0)
        slow.client.fail(.timeout)
        try await waitUntil("the timeout failure") { slow.state.failure == .timeout }
        slow.coordinator.retry()
        try await slow.awaitStream(1)
        #expect(slow.client.streamCount == 2, "a timeout was not retried")
        #expect(slow.client.submittedPhrases == [submittedPhrase, submittedPhrase],
                "the timeout retry sent \(slow.client.submittedPhrases)")
    }

    // MARK: - AC13: what the log may contain

    /// AC13: everything this surface logs is progress — state names, failure tokens,
    /// counts. The submitted phrase, the card bodies the run carried, the server's
    /// message text and any raw response shape are all checked absent, from the same
    /// lines AC1 reads the state sequences out of.
    @Test("Log lines carry progress only, never phrase text or card bodies")
    func logsCarryNoUserContent() async throws {
        let snapshot = cachedSnapshot()
        let harness = Harness(snapshot: snapshot)
        let generated = try events(fromFixture: "generated.sse")
        let errors = try events(fromFixture: "error.sse")

        // A generated lookup: preview, snapshot, and complete.
        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        for event in generated { harness.client.yield(event) }
        harness.client.finish()
        try await waitUntil("the completion to be recorded") { harness.store.writeAttempts == 1 }
        await settle()

        // Then a refusal, so a failure token and a server message are in scope too.
        harness.coordinator.submit(phrase: "нет такой фразы")
        try await harness.awaitStream(1)
        for event in errors { harness.client.yield(event, toStream: 1) }
        harness.client.finish(toStream: 1)
        try await waitUntil("the refusal") { harness.state.failure != nil }
        await settle()

        let lines = harness.log.lines
        #expect(!lines.isEmpty, "the run logged nothing, so the absence checks prove nothing")

        var forbidden: [String] = [submittedPhrase, PhraseKey.normalize(submittedPhrase),
                                   "нет такой фразы", snapshot.content.meaning,
                                   snapshot.content.origin.note, "cached snapshot variant",
                                   "A cached example sentence.", "cached english variant"]
        for note in snapshot.content.usageNotes { forbidden.append(note) }
        for event in generated {
            switch event {
            case let .preview(preview):
                forbidden += [preview.meaning, preview.variant.phrase, preview.variant.example,
                              preview.variant.closenessNote]
            case let .complete(complete):
                forbidden += [complete.card.content.meaning, complete.card.content.origin.note]
                forbidden += complete.card.content.usageNotes
                for target in complete.card.content.targets {
                    forbidden += target.variants.map(\.phrase)
                    forbidden += target.variants.map(\.example)
                    forbidden += target.variants.map(\.closenessNote)
                    forbidden += target.warnings.map(\.phrase)
                    forbidden += target.warnings.map(\.note)
                }
            default:
                break
            }
        }
        for event in errors {
            if case let .lookupError(envelope) = event {
                forbidden += [envelope.message, envelope.code]
            }
        }
        // Raw response and request shapes: nothing on this surface quotes JSON, and
        // nothing echoes a string out of a body — including the server's own code.
        forbidden += ["{", "}", "requestId", "card_json", "\"code\"", "servedFrom\":"]
        forbidden = forbidden.filter { !$0.isEmpty }

        for line in lines {
            let lowered = line.lowercased()
            for fragment in forbidden {
                #expect(!lowered.contains(fragment.lowercased()),
                        "log line \(line) carries user content \(fragment)")
            }
            #expect(line.count < 160, "log line \(line) is longer than a progress line should be")
        }

        // The lines that are there say what happened in the terms the vectors use.
        #expect(lines.contains { $0.contains("lookup state -> provisional") },
                "no transition to provisional was logged")
        #expect(lines.contains { $0.contains("lookup state -> complete") },
                "no transition to complete was logged")
        #expect(lines.contains { $0.contains("lookup state -> failed failure=generation retryable=false") },
                "the refusal logged no generation token with the server's flag")
    }

    /// AC13: a server code is a string off the wire, not a fixed vocabulary. The screen
    /// keeps whatever arrived — that is the only way an unknown code can still be told
    /// apart from a known one — but the log gets the situation and the flag, never the
    /// code itself, because a malformed envelope can put the submitted phrase in the
    /// code field and the coordinator cannot tell that case from any other.
    @Test("An unknown server code stays on the screen and never reaches the log")
    func unknownServerCodeIsKeptOnScreenAndNotLogged() async throws {
        let marker = "чувствительная-метка-9f2c1a"
        let envelope = ErrorEnvelope(code: "неизвестная_ошибка_\(marker)",
                                     message: "Неизвестный код \(marker).", retryable: true)
        let harness = Harness()

        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        harness.client.yield(.lookupError(envelope))
        harness.client.finish()
        try await waitUntil("the unknown-code failure") { harness.state.failure != nil }
        await settle()

        // The screen still has the code verbatim, with the server's own flag: it is the
        // only copy left, and a screen decision may depend on it.
        let wanted = MobileFailure.generation(code: envelope.code, retryable: true)
        #expect(harness.state.failure == wanted,
                "the screen lost or rewrote the server's code: \(String(describing: harness.state.failure))")
        #expect(harness.state.failure?.isRetryable == true,
                "a server-flagged retryable refusal was not offered for retry")

        let lines = harness.log.lines
        #expect(!lines.isEmpty, "the refusal logged nothing, so the absence check proves nothing")
        for line in lines {
            let lowered = line.lowercased()
            #expect(!lowered.contains(marker.lowercased()),
                    "log line \(line) carries the code field's text")
            #expect(!lowered.contains(envelope.code.lowercased()),
                    "log line \(line) echoes the server's code")
        }
        #expect(lines.contains { $0.contains("lookup state -> failed failure=generation retryable=true") },
                "the unknown failure logged no generation token with the server's flag")

        // The refusal still decides what a tap does, code or no code.
        harness.coordinator.retry()
        try await harness.awaitStream(1)
        #expect(harness.client.submittedPhrases == [submittedPhrase, submittedPhrase],
                "retrying the unknown code resent \(harness.client.submittedPhrases)")
    }

    @Test func failedLookupRecordsItsOutcome() async throws {
        let harness = Harness()
        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        harness.client.yield(.lookupError(ErrorEnvelope(
            code: "provider_timeout", message: "slow", retryable: true)))
        harness.client.finish()
        try await waitUntil("the failure to record") {
            !(try await harness.store.deviceHistory()).isEmpty
        }
        await settle()
        let entries = try await harness.store.deviceHistory()
        #expect(entries.count == 1)
        #expect(entries[0].cardID == nil)
        #expect(entries[0].outcome == "provider_timeout")
        #expect(entries[0].phrase == submittedPhrase)
    }

    @Test func cancelledLookupRecordsNothing() async throws {
        let harness = Harness()
        harness.coordinator.submit(phrase: submittedPhrase)
        try await harness.awaitStream(0)
        harness.coordinator.cancel()
        harness.client.yield(.lookupError(ErrorEnvelope(
            code: "provider_timeout", message: "slow", retryable: true)))
        harness.client.finish()
        await settle()
        #expect(try await harness.store.deviceHistory().isEmpty)
    }

    // MARK: - The seam against the real client and the real store

    /// The same coordinator over a real `PhraseMatchClient` on a controlled transport
    /// and a real SQLite store: the request the contract describes, exactly one of them,
    /// and exactly one device-history row for the text as typed — read back out of the
    /// database rather than counted in a fake.
    @Test("One submission over the real client sends the contract POST and one history row")
    func realClientAndRealStoreRecordOneSubmission() async throws {
        StreamingProtocol.reset()
        let fixtureData = try Data(contentsOf: fixtureFile("fixtures/wire/generated.sse"))
        StreamingProtocol.response = (200, ["Content-Type": "text/event-stream"], fixtureData)

        let container = newContainer()
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)

        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StreamingProtocol.self]
        let session = URLSession(configuration: configuration)
        let client = try PhraseMatchClient(baseURLString: "http://127.0.0.1:8080", session: session)
        let store = try SQLiteCardStore(databaseURL: databaseURL, backendKey: "http://127.0.0.1:8080")
        let log = LogRecorder()
        let coordinator = LookupCoordinator(client: client, store: store,
                                           isOffline: { false }, emitLog: log.sink)

        let submitted = " Делать  из МУХИ слона "
        coordinator.submit(phrase: submitted)
        try await waitUntil("the completion to land in the database") {
            let rows = try await store.deviceHistory()
            return rows.count == 1
        }
        await settle()

        let requests = StreamingProtocol.requests
        #expect(requests.count == 1, "the submission sent \(requests.count) requests")
        let request = try #require(requests.first)
        let method = request.httpMethod ?? "none"
        #expect(method == "POST", "the lookup used \(method)")
        let path = request.url?.path ?? "none"
        #expect(path == "/api/v1/lookups", "the lookup went to \(path)")
        let accept = request.value(forHTTPHeaderField: "Accept") ?? "none"
        #expect(accept == "text/event-stream", "the lookup asked for \(accept)")

        struct Body: Decodable {
            let phrase: String
            let sourceLanguage: String
            let targetLanguages: [String]
        }
        let bodyData = try #require(requestBody(of: request), "the lookup carried no body")
        let body = try JSONDecoder().decode(Body.self, from: bodyData)
        #expect(body.phrase == submitted, "the request carried \(body.phrase)")
        #expect(body.sourceLanguage == "ru", "the request carried source \(body.sourceLanguage)")
        #expect(body.targetLanguages == ["de", "en"], "the request carried \(body.targetLanguages)")

        let persisted = try #require(completeCard(in: events(fromFixture: "generated.sse")))
        let wanted = CompleteEvent(card: persisted, servedFrom: .generated)
        #expect(coordinator.state.lookup == .complete(wanted),
                "the screen did not show the card the stream delivered")
        #expect(coordinator.state.cachedCard == persisted, "the persisted card did not become the snapshot")
        #expect(coordinator.state.failure == nil, "a completed lookup reported a failure")
        #expect(coordinator.state.isRefreshing == false, "a completed lookup still claims a refresh")

        let history = try await store.deviceHistory()
        #expect(history.count == 1, "the completion wrote \(history.count) device-history rows")
        let row = try #require(history.first)
        #expect(row.phrase == submitted, "the row shows \(row.phrase)")
        #expect(row.cardID == persisted.id, "the row does not point at the delivered card")
        // The card the row points at is readable by the phrase, offline.
        let cached = try await store.card(phrase: submitted)
        #expect(cached == persisted, "the completed card is not cached for its phrase")
        #expect(!log.lines.isEmpty, "the run logged nothing")
    }
}

// MARK: - File-scope plumbing for the real-client test

/// A fresh private container for one test's database, removed when the test finishes.
private func newContainer() -> URL {
    let container = FileManager.default.temporaryDirectory
        .appendingPathComponent("coordinator-\(UUID().uuidString)", isDirectory: true)
    try? FileManager.default.createDirectory(at: container, withIntermediateDirectories: true)
    return container
}

/// A transport that remembers every request it was handed and answers with whatever the
/// test staged, so the request the contract describes is the request on record.
private final class StreamingProtocol: URLProtocol {
    nonisolated(unsafe) static var requests: [URLRequest] = []
    nonisolated(unsafe) static var response: (status: Int, headers: [String: String], body: Data)?

    static func reset() {
        requests = []
        response = nil
    }

    override class func canInit(with request: URLRequest) -> Bool {
        let scheme = request.url?.scheme
        return scheme == "http" || scheme == "https"
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        StreamingProtocol.requests.append(request)
        let staged = StreamingProtocol.response
            ?? (204, ["Content-Type": "text/plain"], Data())
        let url = request.url ?? URL(string: "http://127.0.0.1:8080")!
        let response = HTTPURLResponse(url: url, statusCode: staged.status,
                                       httpVersion: "HTTP/1.1", headerFields: staged.headers)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: staged.body)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

/// The request body, whether the transport handed it over whole or as a stream.
private func requestBody(of request: URLRequest) -> Data? {
    if let body = request.httpBody { return body }
    guard let stream = request.httpBodyStream else { return nil }
    var data = Data()
    stream.open()
    defer { stream.close() }
    let capacity = 4096
    var buffer = [UInt8](repeating: 0, count: capacity)
    while stream.hasBytesAvailable {
        let read = stream.read(&buffer, maxLength: capacity)
        guard read > 0 else { break }
        data.append(contentsOf: buffer[0..<read])
    }
    return data
}

private extension ServerEvent {
    /// The `preview` frame of a delivery: provisional content, which storage never sees.
    var isPreviewFrame: Bool {
        if case .preview = self { return true }
        return false
    }
}
