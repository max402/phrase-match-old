import Foundation
import SQLite3
import Testing
@testable import PhraseMatch
import PhraseMatchCore

// MARK: - Controlled delivery

/// A `HistoryClient` whose pages and cards the test hands over call by call.
///
/// Each `fetchHistory`/`fetchCard` arrival records its arguments and parks its
/// response, so "exactly one history GET, with this exact cursor" is a count and a
/// string comparison rather than an inference, and the response a test wants in flight
/// — a page behind a scope change, a card behind a newer selection — is one the test has
/// not answered yet. A request whose consumer was cancelled is answered with
/// `PhraseMatchClientError.timeout`-shaped failure the way the typed client fails a
/// cancelled request, so a retired operation neither hangs the test nor pretends a
/// retired page was delivered.
private final class GatedHistoryClient: HistoryClient, @unchecked Sendable {
    private let lock = NSLock()
    private var historyArgs: [(limit: Int?, before: String?)] = []
    private var historyWaiters: [Int: CheckedContinuation<HistoryPage, any Error>] = [:]
    private var historyAnswers: [Int: Result<HistoryPage, any Error>] = [:]
    private var historyCancelled: Set<Int> = []
    private var cardIDs: [UUID] = []
    private var cardWaiters: [Int: CheckedContinuation<FetchedCard, any Error>] = [:]
    private var cardAnswers: [Int: Result<FetchedCard, any Error>] = [:]
    private var cardCancelled: Set<Int> = []

    /// The `(limit, before)` of every history request, in arrival order, exactly as
    /// `HistoryViewModel` passed them: the cursor is the string the client was told to
    /// send, never a number it could have rounded.
    var historyCalls: [(limit: Int?, before: String?)] {
        lock.lock(); defer { lock.unlock() }
        return historyArgs
    }

    /// The card ids every card request named, in arrival order.
    var cardRequests: [UUID] {
        lock.lock(); defer { lock.unlock() }
        return cardIDs
    }

    var historyCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return historyArgs.count
    }

    var cardCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return cardIDs.count
    }

    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        let call = beginHistory(limit: limit, before: before)
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation {
                (continuation: CheckedContinuation<HistoryPage, any Error>) in
                self.parkHistory(call, continuation)
            }
        } onCancel: { [weak self] in
            self?.cancelHistory(call)
        }
    }

    func fetchCard(id: UUID) async throws -> FetchedCard {
        let call = beginCard(id: id)
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation {
                (continuation: CheckedContinuation<FetchedCard, any Error>) in
                self.parkCard(call, continuation)
            }
        } onCancel: { [weak self] in
            self?.cancelCard(call)
        }
    }

    /// Answer request `call` with `page`, or record the answer if it has not parked yet.
    /// An already answered or already cancelled call is left alone: nothing resumes twice.
    func completeHistory(_ page: HistoryPage, call: Int = 0) {
        answerHistory(call, .success(page))
    }

    func failHistory(_ error: any Error, call: Int = 0) {
        answerHistory(call, .failure(error))
    }

    func completeCard(_ fetched: FetchedCard, call: Int = 0) {
        answerCard(call, .success(fetched))
    }

    func failCard(_ error: any Error, call: Int = 0) {
        answerCard(call, .failure(error))
    }

    // The locking sits in these synchronous helpers rather than in the two `fetch`
    // methods, because `NSLock` is unavailable in asynchronous contexts and a suspension
    // is exactly where a held lock would stop being harmless.

    private func beginHistory(limit: Int?, before: String?) -> Int {
        lock.lock(); defer { lock.unlock() }
        historyArgs.append((limit, before))
        return historyArgs.count - 1
    }

    private func parkHistory(_ call: Int,
                             _ continuation: CheckedContinuation<HistoryPage, any Error>) {
        lock.lock()
        if let answer = historyAnswers.removeValue(forKey: call) {
            lock.unlock()
            continuation.resume(with: answer)
            return
        }
        if historyCancelled.contains(call) {
            historyCancelled.remove(call)
            lock.unlock()
            continuation.resume(throwing: PhraseMatchClientError.timeout)
            return
        }
        historyWaiters[call] = continuation
        lock.unlock()
    }

    private func answerHistory(_ call: Int, _ answer: Result<HistoryPage, any Error>) {
        lock.lock()
        guard call >= 0, call < historyArgs.count, historyAnswers[call] == nil,
              !historyCancelled.contains(call)
        else {
            lock.unlock()
            return
        }
        guard let waiter = historyWaiters.removeValue(forKey: call) else {
            historyAnswers[call] = answer
            lock.unlock()
            return
        }
        lock.unlock()
        waiter.resume(with: answer)
    }

    private func cancelHistory(_ call: Int) {
        lock.lock()
        let waiter = historyWaiters.removeValue(forKey: call)
        if waiter == nil, historyAnswers[call] == nil { historyCancelled.insert(call) }
        lock.unlock()
        waiter?.resume(throwing: PhraseMatchClientError.timeout)
    }

    private func beginCard(id: UUID) -> Int {
        lock.lock(); defer { lock.unlock() }
        cardIDs.append(id)
        return cardIDs.count - 1
    }

    private func parkCard(_ call: Int,
                          _ continuation: CheckedContinuation<FetchedCard, any Error>) {
        lock.lock()
        if let answer = cardAnswers.removeValue(forKey: call) {
            lock.unlock()
            continuation.resume(with: answer)
            return
        }
        if cardCancelled.contains(call) {
            cardCancelled.remove(call)
            lock.unlock()
            continuation.resume(throwing: PhraseMatchClientError.timeout)
            return
        }
        cardWaiters[call] = continuation
        lock.unlock()
    }

    private func answerCard(_ call: Int, _ answer: Result<FetchedCard, any Error>) {
        lock.lock()
        guard call >= 0, call < cardIDs.count, cardAnswers[call] == nil,
              !cardCancelled.contains(call)
        else {
            lock.unlock()
            return
        }
        guard let waiter = cardWaiters.removeValue(forKey: call) else {
            cardAnswers[call] = answer
            lock.unlock()
            return
        }
        lock.unlock()
        waiter.resume(with: answer)
    }

    private func cancelCard(_ call: Int) {
        lock.lock()
        let waiter = cardWaiters.removeValue(forKey: call)
        if waiter == nil, cardAnswers[call] == nil { cardCancelled.insert(call) }
        lock.unlock()
        waiter?.resume(throwing: PhraseMatchClientError.timeout)
    }
}

/// A one-shot gate a test opens by hand.
///
/// The reads and writes a coordinator runs on the store have to be *still running* while
/// the test supersedes or clears the operation that started them, and only a gate that
/// suspends keeps one open. Opening is an explicit act, so the test says when a parked
/// call may finish instead of guessing how long it would take. A cancelled waiter is
/// released with `CancellationError` rather than left parked, so a read the coordinator
/// retired cannot hold the run open.
private final class Gate: @unchecked Sendable {
    private let lock = NSLock()
    private var reservations: [Int: CheckedContinuation<Void, any Error>] = [:]
    private var cancelled: Set<Int> = []
    private var nextToken = 0
    private var isOpen = false

    /// Suspend until `openNow()` runs, or fail with `CancellationError` if this task is
    /// cancelled first. An already-open gate does not suspend, so a test that needs no
    /// gate never has to touch one.
    func wait() async throws {
        guard let token = beginWait() else { return }
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation {
                (continuation: CheckedContinuation<Void, any Error>) in
                self.park(token, continuation)
            }
        } onCancel: { [weak self] in
            self?.cancelWait(token)
        }
    }

    func openNow() {
        lock.lock()
        isOpen = true
        let pending = Array(reservations.values)
        reservations.removeAll()
        lock.unlock()
        for continuation in pending { continuation.resume() }
    }

    /// Take a place behind the gate, or say there is no need for one.
    private func beginWait() -> Int? {
        lock.lock(); defer { lock.unlock() }
        if isOpen { return nil }
        let token = nextToken
        nextToken += 1
        return token
    }

    /// Park this place, or release it at once if the gate opened or the cancellation
    /// landed while the continuation was on its way here.
    private func park(_ token: Int, _ continuation: CheckedContinuation<Void, any Error>) {
        lock.lock()
        if isOpen {
            cancelled.remove(token)
            lock.unlock()
            continuation.resume()
            return
        }
        if cancelled.contains(token) {
            cancelled.remove(token)
            lock.unlock()
            continuation.resume(throwing: CancellationError())
            return
        }
        reservations[token] = continuation
        lock.unlock()
    }

    /// Retire this place because its task was cancelled, releasing it if it had already
    /// parked and remembering the cancellation if it had not.
    private func cancelWait(_ token: Int) {
        lock.lock()
        let waiter = reservations.removeValue(forKey: token)
        if waiter == nil { cancelled.insert(token) }
        lock.unlock()
        waiter?.resume(throwing: CancellationError())
    }
}

// MARK: - The store under test

/// Which store call a test can hold open, refuse, or count.
private enum StoreCall: Hashable {
    case cardByID
    case deviceRows
    case serverRows
    case mergePage
    case upsert
}

/// The device's real store, with the counters, gates and refusals a fake would give.
///
/// Every call goes to a `SQLiteCardStore` in a temporary file, so what these tests score
/// is the store the app runs on: the idempotent merge keyed on the ids the server sent,
/// the numeric ordering of decimal ids past a float's exact range, and the revision guard
/// that refuses to move a cached card backwards. The wrapper only decides when a call may
/// finish, which ones fail, and how many there were — it never answers a read itself.
private final class InstrumentedCardStore: CardStore, @unchecked Sendable {
    private let underlying: any CardStore
    private let lock = NSLock()
    private var gates: [StoreCall: Gate] = [:]
    private var resultHolds: [StoreCall: [Gate]] = [:]
    private var refusals: [StoreCall: any Error] = [:]
    private var counts: [StoreCall: Int] = [:]
    private var keptPages: [HistoryPage] = []
    private var keptSnapshots: [CardEnvelope] = []

    init(underlying: any CardStore) {
        self.underlying = underlying
    }

    /// Hold every later call of `call` open until the returned gate is opened.
    func arm(_ call: StoreCall) -> Gate {
        lock.lock(); defer { lock.unlock() }
        let gate = Gate()
        gates[call] = gate
        return gate
    }

    /// Hold the *answer* of the next call of `call` open until the returned gate is opened.
    ///
    /// `arm` stops a call from starting; this lets it start, run and be answered, and then
    /// holds the answer back — which is what a slow hop back onto the main actor looks like
    /// from the outside, and the only way to hand the coordinator a store snapshot taken
    /// *before* something else changed the store. Holds go to the calls in the order they
    /// arrive, so arming one hold pins the first call of that kind and lets every later one
    /// through.
    func holdResult(_ call: StoreCall) -> Gate {
        lock.lock(); defer { lock.unlock() }
        let gate = Gate()
        resultHolds[call, default: []].append(gate)
        return gate
    }

    /// Make every later call of `call` throw `error`.
    func refuse(_ call: StoreCall, with error: any Error) {
        lock.lock(); defer { lock.unlock() }
        refusals[call] = error
    }

    /// Let every later call of `call` reach the store again after a `refuse`.
    func allow(_ call: StoreCall) {
        lock.lock(); defer { lock.unlock() }
        refusals[call] = nil
    }

    /// How many times the coordinator asked for `call`.
    func count(of call: StoreCall) -> Int {
        lock.lock(); defer { lock.unlock() }
        return counts[call] ?? 0
    }

    /// The pages the store accepted, in arrival order. A page whose merge threw is not
    /// here, so this is the list of pages the device actually kept.
    var acceptedPages: [HistoryPage] {
        lock.lock(); defer { lock.unlock() }
        return keptPages
    }

    /// The card snapshots the store was asked to cache.
    var acceptedSnapshots: [CardEnvelope] {
        lock.lock(); defer { lock.unlock() }
        return keptSnapshots
    }

    // MARK: Reading, counting and respecting the policy

    func card(id: UUID) async throws -> CardEnvelope? {
        let policy = begin(.cardByID)
        if let gate = policy.gate { try await gate.wait() }
        if let refusal = policy.refusal { throw refusal }
        let found = try await underlying.card(id: id)
        try await holdAnswer(.cardByID)
        return found
    }

    func deviceHistory() async throws -> [DeviceHistoryEntry] {
        let policy = begin(.deviceRows)
        if let gate = policy.gate { try await gate.wait() }
        if let refusal = policy.refusal { throw refusal }
        let entries = try await underlying.deviceHistory()
        try await holdAnswer(.deviceRows)
        return entries
    }

    func serverHistory() async throws -> [HistoryItem] {
        let policy = begin(.serverRows)
        if let gate = policy.gate { try await gate.wait() }
        if let refusal = policy.refusal { throw refusal }
        let items = try await underlying.serverHistory()
        try await holdAnswer(.serverRows)
        return items
    }

    func upsert(_ card: CardEnvelope) async throws {
        let policy = begin(.upsert)
        if let gate = policy.gate { try await gate.wait() }
        if let refusal = policy.refusal { throw refusal }
        try await underlying.upsert(card)
        try await holdAnswer(.upsert)
        remember(card)
    }

    func mergeServerHistory(_ page: HistoryPage) async throws {
        let policy = begin(.mergePage)
        if let gate = policy.gate { try await gate.wait() }
        if let refusal = policy.refusal { throw refusal }
        try await underlying.mergeServerHistory(page)
        try await holdAnswer(.mergePage)
        remember(page)
    }

    /// A completed lookup, which is the one transaction that writes a device row and its
    /// card. Not counted and not gated: no history operation writes one, so there is nothing
    /// for a history test to hold open here.
    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) async throws {
        try await seedCompletion(card: card, submittedPhrase: submittedPhrase,
                                 completedAt: completedAt)
    }

    func recordFailure(phrase: String, outcome: String, at: Date) async throws {
        try await underlying.recordFailure(phrase: phrase, outcome: outcome, at: at)
    }

    func clearServerHistory() async throws {
        try await underlying.clearServerHistory()
    }

    /// The cache lookup a history read never makes, present only because the protocol asks
    /// for it. Passed straight through, uncounted.
    func card(phrase: String) async throws -> CardEnvelope? {
        try await underlying.card(phrase: phrase)
    }

    // MARK: Reading and writing past the policy, for setup and for checking

    /// What the device has for `id`, without moving a counter.
    func peekCard(id: UUID) async throws -> CardEnvelope? {
        try await underlying.card(id: id)
    }

    /// What the device has cached of the backend's history, without moving a counter.
    func peekServerHistory() async throws -> [HistoryItem] {
        try await underlying.serverHistory()
    }

    /// What the device submitted, without moving a counter.
    func peekDeviceHistory() async throws -> [DeviceHistoryEntry] {
        try await underlying.deviceHistory()
    }

    /// Put a page's rows where fetching it would have put them.
    func seed(_ page: HistoryPage) async throws {
        try await underlying.mergeServerHistory(page)
    }

    /// Put a snapshot where fetching its card would have put it.
    func seed(_ card: CardEnvelope) async throws {
        try await underlying.upsert(card)
    }

    /// Record a completed lookup the way the lookup surface would have: one device row and
    /// the card it points at, in the store's own single transaction.
    func seedCompletion(card: CardEnvelope, submittedPhrase: String,
                        completedAt: Date) async throws {
        try await underlying.recordCompletion(card: card, submittedPhrase: submittedPhrase,
                                              completedAt: completedAt)
    }

    /// Take the gate or refusal `begin` handed this call, counting the call at the moment
    /// it arrived.
    private func begin(_ call: StoreCall) -> (gate: Gate?, refusal: (any Error)?) {
        lock.lock(); defer { lock.unlock() }
        counts[call, default: 0] += 1
        return (gates[call], refusals[call])
    }

    /// Hold this call's answer if `holdResult` armed a hold for it, and say nothing when it
    /// did not: the store call has already run by the time this is reached, so the value the
    /// caller returns is the store's own answer to *this* call, and only its publication is
    /// late. A call that threw never gets here, so arm a hold only for a call expected to
    /// reach the store.
    private func holdAnswer(_ call: StoreCall) async throws {
        guard let gate = takeResultHold(call) else { return }
        try await gate.wait()
    }

    /// The next armed answer-hold for `call`, in the order the holds were armed, or nil when
    /// none is waiting.
    private func takeResultHold(_ call: StoreCall) -> Gate? {
        lock.lock(); defer { lock.unlock() }
        guard var holds = resultHolds[call], !holds.isEmpty else { return nil }
        let gate = holds.removeFirst()
        resultHolds[call] = holds.isEmpty ? nil : holds
        return gate
    }

    private func remember(_ page: HistoryPage) {
        lock.lock(); defer { lock.unlock() }
        keptPages.append(page)
    }

    private func remember(_ card: CardEnvelope) {
        lock.lock(); defer { lock.unlock() }
        keptSnapshots.append(card)
    }
}

/// The connectivity the coordinator is told about, which the test flips.
private final class Connectivity: @unchecked Sendable {
    private let lock = NSLock()
    private var connected: Bool

    init(online: Bool) { self.connected = online }

    var isOnline: Bool {
        get {
            lock.lock(); defer { lock.unlock() }
            return connected
        }
        set {
            lock.lock(); defer { lock.unlock() }
            connected = newValue
        }
    }
}

/// A coordinator under test: one gated client, one real store with counters and gates, one
/// connectivity flag, and the backend scope both are keyed to.
@MainActor
private final class Harness {
    let databaseURL: URL
    let client: GatedHistoryClient
    let store: InstrumentedCardStore
    let connectivity: Connectivity

    /// The backend session the coordinator is registered to retire with, when the test asked
    /// for one.
    ///
    /// `cancel` on it is how a test ends the backend in the middle of an operation, which is
    /// what `AppModel` does when the writer changes backend. It carries this harness's store,
    /// because that is the pair the coordinator under test is built on; its own client is never
    /// asked, since the gated client is the one under test and the session is here for its
    /// retirement alone.
    let session: BackendSession?
    let coordinator: HistoryCoordinator

    /// Build a second harness over `databaseURL` to see what the first one left in the
    /// file, which is what a relaunch does.
    ///
    /// - Parameter retiringSession: build the coordinator the way the app does, retired with
    ///   a `BackendSession` the test can cancel. Without it the coordinator is the isolated
    ///   one, driven through scope changes and selections instead of a backend change.
    init(databaseURL: URL, offline: Bool = false, retiringSession: Bool = false) throws {
        let url = databaseURL
        let client = GatedHistoryClient()
        let store = InstrumentedCardStore(
            underlying: try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend))
        // A local rather than `self.connectivity`: the closure captures this value, not the
        // harness, so it can be handed over before the initializer is finished.
        let connectivity = Connectivity(online: !offline)
        let session: BackendSession? = retiringSession
            ? BackendSession(backendKey: pilotBackend, client: try Self.dormantClient(), store: store)
            : nil
        self.databaseURL = url
        self.client = client
        self.store = store
        self.connectivity = connectivity
        self.session = session
        if let session {
            self.coordinator = HistoryCoordinator(client: client, store: store,
                                                  isOnline: { connectivity.isOnline },
                                                  retiredBy: session)
        } else {
            self.coordinator = HistoryCoordinator(client: client, store: store,
                                                  isOnline: { connectivity.isOnline })
        }
    }

    /// A client for the half of a session no history test ever reaches: a validated endpoint's
    /// typed client, over a transport nothing is asked to run. `BackendSession` requires one,
    /// and the gated client is what the coordinator under test actually calls.
    private static func dormantClient() throws -> PhraseMatchClient {
        try PhraseMatchClient(configuration: BackendSession.productionConfiguration(pilotBackend))
    }

    /// Wait until the coordinator has actually asked the client for history page number
    /// `count`, so a response handed over afterwards lands on a live request.
    func awaitHistoryCall(_ count: Int) async throws {
        try await waitUntil("the client to be asked for \(count) history page(s)") {
            self.client.historyCallCount >= count
        }
    }

    /// The same for a card request.
    func awaitCardCall(_ count: Int) async throws {
        try await waitUntil("the client to be asked for \(count) card(s)") {
            self.client.cardCallCount >= count
        }
    }
}

// MARK: - Fixtures

private let pilotBackend = "https://pilot.example.org"
private let epoch = Date(timeIntervalSince1970: 1_770_000_000)

/// A card id the backend gave a card, and the source phrase that card carries.
///
/// One id keeps one phrase here because the store refuses to cache a card id under a
/// second source phrase: a fixture that gave a cached card a new phrase on its next
/// revision would fail on the re-keying rule rather than on the revision rule.
private let cardIDA = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
private let phraseA = "делать из мухи слона"
private let cardIDB = UUID(uuidString: "8c1e5f0a-9b73-4d6e-a2f4-1d5b6e7c8a90")!
private let phraseB = "закручивание гаек"

/// A card in the contract shape at one revision, with a timestamp that moves with it.
private func cardEnvelope(id: UUID, revision: Int, phrase: String,
                          meaning: String = "Раздувать мелочь в проблему.") -> CardEnvelope {
    CardEnvelope(
        id: id,
        revision: revision,
        updatedAt: epoch.addingTimeInterval(TimeInterval(revision)),
        provenance: CardProvenance(origin: .generated, provider: "flash",
                                   model: "Flash Next", promptVersion: "poc-1"),
        content: CardContent(
            source: CardSource(phrase: phrase, language: "ru"),
            meaning: meaning,
            targets: [
                CardTarget(language: "de",
                           variants: [CardVariant(phrase: "aus einer Mücke einen Elefanten machen",
                                                  register: "idiomatisch",
                                                  closenessNote: "am nächsten",
                                                  example: "Beispiel.")],
                           warnings: []),
                CardTarget(language: "en",
                           variants: [CardVariant(phrase: "make a mountain out of a molehill",
                                                  register: "idiomatic",
                                                  closenessNote: "standard equivalent",
                                                  example: "An example.")],
                           warnings: []),
            ],
            usageNotes: ["Used of a small problem made large."],
            origin: CardOrigin(status: "imagery", note: "From the image of a flea made large.")))
}

/// The card `GET /cards/{id}` would answer with: the envelope, and the strong ETag its
/// revision is quoted into.
private func delivered(_ card: CardEnvelope) -> FetchedCard {
    FetchedCard(card: card, etag: "\"\(card.revision)\"")
}

/// One `GET /history` item: `id` is the decimal string the server sent, never a number.
private func wireItem(id: String, cardID: UUID, phrase: String,
                      lookedUpAt: Date = epoch) -> HistoryItem {
    HistoryItem(id: id, cardId: cardID, phrase: phrase, sourceLanguage: "ru",
                lookedUpAt: lookedUpAt)
}

private func wirePage(_ items: [HistoryItem], nextBefore: String?) -> HistoryPage {
    HistoryPage(items: items, nextBefore: nextBefore)
}

/// The ids of a list of server rows, which is what a cursor and a duplicate check are
/// about.
private func rowIDs(_ items: [HistoryItem]) -> [String] {
    items.map(\.id)
}

/// The arguments the client recorded for request `index`, or nil when it was asked fewer
/// times. A test that then requires the value fails with its own message rather than
/// trapping on an out-of-range subscript.
private func recordedCall(_ calls: [(limit: Int?, before: String?)], at index: Int)
    -> (limit: Int?, before: String?)? {
    calls.indices.contains(index) ? calls[index] : nil
}

/// The failure the typed client reports for a request whose deadline elapsed, which is what
/// a page a test fails for no other reason looks like.
private let pageTimeout = PhraseMatchClientError.timeout

/// A failure the store itself reports, in the shape SQLite's refusals arrive in.
private let refusedRead = CardStoreFailure.sql(operation: "select device history",
                                               result: SQLITE_CONSTRAINT,
                                               message: "fixture refuses this read")

// MARK: - Helpers

/// A fresh container for one test's database.
private func newContainer() -> URL {
    FileManager.default.temporaryDirectory
        .appendingPathComponent("history-coordinator-\(UUID().uuidString)", isDirectory: true)
}

/// Runs `body` with a coordinator over a database in a container created for this test and
/// deleted afterwards, so no two tests share a file and no test leaves one.
@MainActor
private func withHarness(offline: Bool = false, retiringSession: Bool = false,
                         _ body: (Harness) async throws -> Void) async throws {
    let container = newContainer()
    defer { try? FileManager.default.removeItem(at: container) }
    try await body(try Harness(databaseURL: DatabaseLocation.databaseURL(containerURL: container),
                               offline: offline, retiringSession: retiringSession))
}

/// Poll `condition` on the main actor until it holds or the rounds run out.
///
/// The coordinator's tasks, the reused view model's tasks and the store actor's work are
/// all hops the test cannot await from the outside, so a wait is bounded by rounds of
/// yielding — and a wait that expires records which thing never arrived rather than letting
/// the test hang. The round count is generous because the run's other main-actor suites
/// share this thread: the bound is there to fail a coordinator that never lands a state,
/// not to measure one that is queued behind them.
@MainActor
private func waitUntil(_ what: String, iterations: Int = 3000,
                       _ condition: @MainActor @escaping () async throws -> Bool) async throws {
    for round in 0..<iterations {
        if try await condition() { return }
        await Task.yield()
        if round % 16 == 15 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
    if try await condition() { return }
    Issue.record("timed out waiting for \(what) after \(iterations) rounds")
}

/// Let everything already queued on the main actor run, so a callback the run queued behind
/// the current turn has landed before the test reads what it changed.
@MainActor
private func settle(rounds: Int = 32) async {
    for round in 0..<rounds {
        await Task.yield()
        if round % 4 == 3 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
}

/// Wait for a server page to be *reported*, not merely cached.
///
/// The adapter hands the store each page before the reused view model reduces it, so the
/// rows on screen move ahead of `listState` — by a few hops across the store actor, the
/// client and the main actor, which under a loaded simulator is measurably later. Waiting on
/// the rows alone would let an assertion about the request's own flags, or a `loadMore()`
/// that refuses while a list operation is in flight, run while the request is still open.
@MainActor
private func waitUntilPageLands(_ coordinator: HistoryCoordinator, rows: Int) async throws {
    try await waitUntil("\(rows) row(s) to be cached and reported by the request") {
        coordinator.serverRows.count == rows
            && coordinator.listState.items.count == rows
            && !coordinator.listState.isLoading
            && !coordinator.listState.isLoadingMore
    }
}

/// The same for the device's own list, which no request answers: the read that owns the
/// flags is what clears them, so this is the read having finished.
@MainActor
private func waitUntilDeviceRowsLand(_ coordinator: HistoryCoordinator,
                                     rows: Int) async throws {
    try await waitUntil("\(rows) device row(s) to be reported") {
        coordinator.deviceRows.count == rows && !coordinator.listState.isLoading
    }
}

/// The card a selection ended on, or a recorded failure when it did not end on one.
@MainActor
private func loadedCard(_ coordinator: HistoryCoordinator, _ file: String = #function) -> CardEnvelope {
    guard case let .loaded(cardID: _, card: card) = coordinator.cardState else {
        Issue.record("\(file): expected a loaded selection, got \(coordinator.cardState)")
        return CardEnvelope(id: cardIDA, revision: -1, updatedAt: epoch,
                            provenance: CardProvenance(origin: .generated, provider: "fixture",
                                                       model: "fixture", promptVersion: "fixture"),
                            content: CardContent(source: CardSource(phrase: phraseA, language: "ru"),
                                                 meaning: "no card", targets: [], usageNotes: [],
                                                 origin: CardOrigin(status: "none", note: "none")))
    }
    return card
}

// MARK: - Tests

/// The history surface's own two collections, its cursor, and its selection: tested through
/// a gated client that answers call by call and the real SQLite store, so a cached row is
/// a row the file has and a page still in flight is a page the fake has not answered.
@MainActor
@Suite("HistoryCoordinator", .serialized)
struct HistoryCoordinatorTests {

    // MARK: - AC1: device history needs no backend

    /// The history opens on the writer's own submissions, and the device's own list is
    /// answered entirely by the store: no history GET, no card GET, and the rows newest
    /// first with each submission's own spelling.
    @Test func signedOutOpenReadsDeviceHistoryOnly() async throws {
        try await withHarness { harness in
            try await harness.store.seed(wirePage([
                wireItem(id: "42", cardID: cardIDA, phrase: phraseA),
            ], nextBefore: nil))
            #expect(try await harness.store.peekServerHistory().count == 1)
            harness.coordinator.open(signedIn: false)
            await settle()
            try await waitUntil("the clear to land") {
                try await harness.store.peekServerHistory().isEmpty
            }
            #expect(harness.coordinator.scope == .device)
            #expect(harness.coordinator.serverRows.isEmpty)
            #expect(harness.client.historyCallCount == 0)
        }
    }

    @Test func signedInOpenRequestsServerHistory() async throws {
        try await withHarness { harness in
            harness.coordinator.open(signedIn: true)
            try await waitUntil("one server request") {
                harness.client.historyCallCount == 1
            }
            #expect(harness.coordinator.scope == .server)
            harness.client.completeHistory(wirePage([
                wireItem(id: "42", cardID: cardIDA, phrase: phraseA),
            ], nextBefore: nil))
            try await waitUntilPageLands(harness.coordinator, rows: 1)
        }
    }

    @Test func rejectedCredentialFallsBackToDeviceHistory() async throws {
        try await withHarness { harness in
            harness.coordinator.open(signedIn: true)
            try await waitUntil("one server request") {
                harness.client.historyCallCount == 1
            }
            harness.client.failHistory(PhraseMatchClientError.http(
                status: 401,
                error: ErrorEnvelope(code: "unauthorized", message: "no", retryable: false)))
            try await waitUntil("the fallback to device scope") {
                harness.coordinator.scope == .device
                    && !harness.coordinator.listState.isLoading
            }
            #expect(harness.coordinator.serverRows.isEmpty)
            #expect(harness.client.historyCallCount == 1)
        }
    }

    @Test("AC1 Device scope is the default and answers the device's own rows with no request")
    func deviceScopeIsDefaultAndSendsNoRequests() async throws {
        try await withHarness { harness in
            let first = cardEnvelope(id: cardIDA, revision: 3, phrase: phraseA)
            let second = cardEnvelope(id: cardIDB, revision: 4, phrase: phraseB)
            try await harness.store.seedCompletion(card: first, submittedPhrase: "делать  из МУХИ слона",
                                                   completedAt: epoch.addingTimeInterval(1))
            try await harness.store.seedCompletion(card: second, submittedPhrase: "закручивание гаек",
                                                   completedAt: epoch.addingTimeInterval(2))

            #expect(harness.coordinator.scope == .device,
                    "the history must open on the device's own submissions")

            harness.coordinator.refresh(scope: .device)
            try await waitUntilDeviceRowsLand(harness.coordinator, rows: 2)

            // AC1: the device's own history is read, not fetched.
            #expect(harness.client.historyCallCount == 0,
                    "device history sent \(harness.client.historyCallCount) history GET(s)")
            #expect(harness.client.cardCallCount == 0, "opening the list fetched a card")
            #expect(harness.store.count(of: .mergePage) == 0,
                    "a device read wrote server rows it never asked for")

            // Newest submission first, which is the end of the list the writer expects, and
            // each row keeps its own submitted spelling — the second row is the phrase as
            // typed, spaces and case included, not the key the cache is addressed by.
            #expect(harness.coordinator.deviceRows.map(\.cardID) == [cardIDB, cardIDA])
            #expect(harness.coordinator.deviceRows.map(\.phrase) ==
                    ["закручивание гаек", "делать  из МУХИ слона"])

            // A device list has one page and no failure, and its rows are the device's own
            // row type rather than `HistoryItem`s, so the server-row slot stays empty.
            #expect(!harness.coordinator.listState.isLoading)
            #expect(!harness.coordinator.listState.hasMore)
            #expect(harness.coordinator.listState.failure == nil)
            #expect(harness.coordinator.listState.items.isEmpty)
            #expect(harness.coordinator.serverRows.isEmpty)
        }
    }

    /// A first page is asked for only in server scope: switching to the backend's history
    /// sends exactly one page-one request with no cursor and the contract's default limit,
    /// and switching back sends nothing further.
    @Test("AC1 A server page is asked for only after the writer switches to server scope")
    func serverPageIsAskedForOnlyInServerScope() async throws {
        try await withHarness { harness in
            harness.coordinator.refresh(scope: .device)
            try await waitUntilDeviceRowsLand(harness.coordinator, rows: 0)
            #expect(harness.client.historyCallCount == 0,
                    "the device's own list asked for a page")

            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            let firstCall = try #require(harness.client.historyCalls.first)
            #expect(firstCall.before == nil, "the first page must carry no cursor")
            #expect(firstCall.limit == nil, "the limit stays at the contract default")
            #expect(harness.client.historyCallCount == 1)

            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: "41"))
            try await waitUntilPageLands(harness.coordinator, rows: 1)
            #expect(harness.coordinator.scope == .server)
            #expect(rowIDs(harness.coordinator.serverRows) == ["42"])

            // Back to the device's own list: no new request, and the backend's rows are not
            // shown in this scope — they stay cached, and a device list has no next page.
            harness.coordinator.refresh(scope: .device)
            try await waitUntilDeviceRowsLand(harness.coordinator, rows: 0)
            #expect(harness.client.historyCallCount == 1, "device scope asked for another page")
            #expect(harness.coordinator.listState.items.isEmpty)
            #expect(!harness.coordinator.listState.hasMore)
            #expect(harness.coordinator.serverRows.count == 1,
                    "switching scope threw away the rows the device had cached")
        }
    }

    /// A refresh offline sends no request at all: the writer sees the rows the device has,
    /// and the state says plainly that no newer page could be reached.
    @Test("AC1 An offline refresh shows the cached rows and says the device is offline")
    func offlineRefreshShowsCachedRowsWithNoRequest() async throws {
        try await withHarness(offline: true) { harness in
            try await harness.store.seed(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                            phrase: "делать из мухи слона")],
                                                  nextBefore: "41"))

            harness.coordinator.refresh(scope: .server)
            try await waitUntilPageLands(harness.coordinator, rows: 1)

            #expect(harness.client.historyCallCount == 0, "an offline device asked for a page")
            #expect(harness.coordinator.serverRows.count == 1)
            #expect(harness.coordinator.listState.items == harness.coordinator.serverRows,
                    "the state must describe the rows the writer is looking at")
            #expect(harness.coordinator.listState.failure?.code == "offline")
            #expect(harness.coordinator.listState.failure?.retryable == true)
            #expect(!harness.coordinator.listState.isLoading)

            // Retrying while offline re-reads the store rather than knocking on a door that
            // cannot answer, which is the right answer when the device has no connection.
            harness.coordinator.retry()
            try await waitUntil("the retry to re-read the cached rows") {
                harness.store.count(of: .serverRows) == 2
            }
            #expect(harness.client.historyCallCount == 0, "a retry offline sent a request")
            #expect(harness.store.count(of: .mergePage) == 0,
                    "an offline retry merged a page it never fetched")
        }
    }

    // MARK: - AC2: the cursor and the accumulated rows

    /// The cursor is the server's own decimal string, kept across a failed page and sent
    /// again on the retry: `9007199254740993` is past the first integer a `Double` can
    /// hold exactly, so a client or a store that moved it through a number would ask for the
    /// wrong page and would order the rows wrongly.
    @Test("AC2 The exact decimal cursor survives a failed page and its retry")
    func exactDecimalCursorSurvivesFailureAndRetry() async throws {
        try await withHarness { harness in
            let newest = wireItem(id: "9007199254740994", cardID: cardIDA,
                                  phrase: "делать из мухи слона")
            let oldest = wireItem(id: "9007199254740993", cardID: cardIDB,
                                  phrase: "закручивание гаек")
            let cursor = "9007199254740993"

            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([newest, oldest], nextBefore: cursor))
            try await waitUntilPageLands(harness.coordinator, rows: 2)
            #expect(rowIDs(harness.coordinator.serverRows) ==
                    ["9007199254740994", "9007199254740993"],
                    "the ids must be the exact decimal strings the server sent")
            #expect(harness.coordinator.listState.hasMore)

            // Load more: the cursor travels as it arrived.
            harness.coordinator.loadMore()
            try await harness.awaitHistoryCall(2)
            let secondCall = try #require(recordedCall(harness.client.historyCalls, at: 1))
            #expect(secondCall.before == cursor,
                    "load more must ask with the cursor exactly, got \(secondCall.before ?? "nil")")

            // It fails: the rows on screen stay, the failure is the state's, and the cursor
            // is untouched — which is what makes the retry the same request rather than a
            // new position in the list.
            harness.client.failHistory(pageTimeout, call: 1)
            try await waitUntil("the failed page to be reported") {
                harness.coordinator.listState.failure != nil
            }
            #expect(rowIDs(harness.coordinator.serverRows) ==
                    ["9007199254740994", "9007199254740993"],
                    "a failed page must keep the rows already accumulated")
            #expect(harness.coordinator.listState.items == harness.coordinator.serverRows)
            #expect(!harness.coordinator.listState.isLoadingMore)
            #expect(harness.coordinator.listState.failure?.retryable == true)
            // AC2's other half: a failed page is a page the store never got.
            #expect(harness.store.acceptedPages.count == 1,
                    "a failed page was merged into the store")

            // The retry re-requests that same cursor.
            harness.coordinator.retry()
            try await harness.awaitHistoryCall(3)
            let thirdCall = try #require(recordedCall(harness.client.historyCalls, at: 2))
            #expect(thirdCall.before == cursor,
                    "a retry must re-request the page that failed, got \(thirdCall.before ?? "nil")")

            let older = wireItem(id: "9007199254740992", cardID: cardIDA,
                                 phrase: "делать из мухи слона",
                                 lookedUpAt: epoch.addingTimeInterval(-100))
            harness.client.completeHistory(wirePage([older], nextBefore: "9007199254740991"),
                                           call: 2)
            try await waitUntilPageLands(harness.coordinator, rows: 3)
            #expect(rowIDs(harness.coordinator.serverRows) ==
                    ["9007199254740994", "9007199254740993", "9007199254740992"])
            #expect(Set(rowIDs(harness.coordinator.serverRows)).count == 3,
                    "a retry must not show one row twice")
            #expect(harness.coordinator.listState.failure == nil)
            #expect(harness.store.acceptedPages.count == 2,
                    "one merge per accepted page")
            // The device kept the same exact ids the wire carried.
            let cachedRows = try await harness.store.peekServerHistory()
            #expect(rowIDs(cachedRows) ==
                    ["9007199254740994", "9007199254740993", "9007199254740992"])
        }
    }

    /// A writer who loses the connection while a later page is on its way, and taps Retry
    /// before it comes back, is still asking for that same page — so the offline retry may
    /// re-read the store to put rows back on screen, but it must not turn the pending request
    /// into a fresh reopen. Paging from page one here would show the writer a newest page they
    /// already have and skip the older rows they were waiting for.
    @Test("AC2 An offline retry keeps the failed page's cursor")
    func offlineRetryKeepsFailedPageCursor() async throws {
        try await withHarness { harness in
            let cursor = "9007199254740993"
            let newest = wireItem(id: "9007199254740994", cardID: cardIDA, phrase: phraseA)
            let oldest = wireItem(id: cursor, cardID: cardIDB, phrase: phraseB)

            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([newest, oldest], nextBefore: cursor))
            try await waitUntilPageLands(harness.coordinator, rows: 2)
            #expect(rowIDs(harness.coordinator.serverRows) ==
                    ["9007199254740994", "9007199254740993"])

            // Load more is in flight when the connection goes, and the page fails.
            harness.coordinator.loadMore()
            try await harness.awaitHistoryCall(2)
            harness.connectivity.isOnline = false
            harness.client.failHistory(pageTimeout, call: 1)
            try await waitUntil("the failed page to be reported") {
                harness.coordinator.listState.failure != nil
            }

            // Retry while still offline: the rows are re-read from the store, and nothing
            // goes on the wire — and the failed request's cursor stays where it is.
            harness.coordinator.retry()
            try await waitUntil("the offline retry to re-read the cached rows") {
                harness.coordinator.listState.failure?.code == "offline"
                    && !harness.coordinator.listState.isLoading
            }
            #expect(harness.client.historyCallCount == 2,
                    "an offline retry sent a request")
            #expect(harness.store.count(of: .serverRows) == 3,
                    "an offline retry must re-read the rows the device has")
            #expect(rowIDs(harness.coordinator.serverRows) ==
                    ["9007199254740994", "9007199254740993"],
                    "an offline retry must keep the rows already accumulated")
            #expect(harness.coordinator.listState.items == harness.coordinator.serverRows)
            #expect(!harness.coordinator.listState.isLoadingMore)

            // Reconnect and tap Retry again: that is still the page that failed.
            harness.connectivity.isOnline = true
            harness.coordinator.retry()
            try await harness.awaitHistoryCall(3)
            let thirdCall = try #require(recordedCall(harness.client.historyCalls, at: 2))
            let retryBefore = thirdCall.before ?? "nil"
            #expect(thirdCall.before == cursor,
                    "the retry after reconnecting must re-request the failed page, got \(retryBefore)")

            let older = wireItem(id: "9007199254740992", cardID: cardIDA,
                                 phrase: phraseA,
                                 lookedUpAt: epoch.addingTimeInterval(-100))
            harness.client.completeHistory(wirePage([older], nextBefore: "9007199254740991"),
                                           call: 2)
            try await waitUntilPageLands(harness.coordinator, rows: 3)
            #expect(rowIDs(harness.coordinator.serverRows) ==
                    ["9007199254740994", "9007199254740993", "9007199254740992"])
            #expect(harness.coordinator.listState.failure == nil)
            #expect(harness.store.acceptedPages.count == 2,
                    "one merge per accepted page")
        }
    }

    /// A first page that fails is retried as a first page: with no cursor left, the retry
    /// cannot be a page-two request, because the list on screen is not page one of anything.
    @Test("AC2 A failed first page is retried as the first page")
    func failedFirstPageRetriesAsFirstPage() async throws {
        try await withHarness { harness in
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.failHistory(pageTimeout)
            try await waitUntil("the failed first page to be reported") {
                harness.coordinator.listState.failure != nil
            }
            #expect(harness.coordinator.serverRows.isEmpty)
            #expect(!harness.coordinator.listState.hasMore)

            harness.coordinator.retry()
            try await harness.awaitHistoryCall(2)
            let retryCall = try #require(recordedCall(harness.client.historyCalls, at: 1))
            #expect(retryCall.before == nil, "with no cursor the retry is the first page")
            #expect(harness.client.historyCallCount == 2)

            harness.client.completeHistory(wirePage([wireItem(id: "7", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: nil),
                                           call: 1)
            try await waitUntilPageLands(harness.coordinator, rows: 1)
            #expect(harness.coordinator.listState.failure == nil)
            #expect(!harness.coordinator.listState.hasMore, "nextBefore was null")
        }
    }

    /// A refresh the cache answered never reached the reused view model, so the cursor that
    /// model holds is the one an earlier online session left behind — and a retry that pages
    /// from it asks for a page the writer is not waiting for, or, when that cursor was the end
    /// of history, asks for nothing at all. The writer who reopens the backend's history
    /// offline and then reconnects is asking for that reopen to finish: page one.
    @Test("AC2 A retry after an offline server refresh asks for the first page")
    func retryAfterOfflineServerRefreshAsksForFirstPage() async throws {
        try await withHarness { harness in
            // An online session that paged: page one leaves a cursor behind.
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: "41"))
            try await waitUntilPageLands(harness.coordinator, rows: 1)
            #expect(harness.coordinator.listState.hasMore, "page one carried a nextBefore")

            // The connection goes, the writer reopens the list, and the store answers it.
            // Nothing reached the reused view model, so its cursor is still "41".
            harness.connectivity.isOnline = false
            harness.coordinator.refresh(scope: .server)
            try await waitUntil("the offline refresh to report the cached rows") {
                harness.coordinator.listState.failure?.code == "offline"
                    && !harness.coordinator.listState.isLoading
            }
            #expect(harness.client.historyCallCount == 1, "an offline refresh sent a request")
            #expect(rowIDs(harness.coordinator.serverRows) == ["42"],
                    "an offline refresh must still show the rows the device has")

            // Reconnect and ask again: the page to fetch is the one that refresh was reaching
            // for, not the page after a cursor from before the writer lost the connection.
            harness.connectivity.isOnline = true
            harness.coordinator.retry()
            try await harness.awaitHistoryCall(2)
            let retryCall = try #require(recordedCall(harness.client.historyCalls, at: 1))
            #expect(retryCall.before == nil,
                    "a retry of an offline refresh must ask for the first page again")

            // And the page it brings back lands on the list the writer is looking at.
            harness.client.completeHistory(wirePage([
                wireItem(id: "42", cardID: cardIDA, phrase: "делать из мухи слона"),
                wireItem(id: "41", cardID: cardIDB, phrase: "закручивание гаек"),
            ], nextBefore: "40"), call: 1)
            try await waitUntilPageLands(harness.coordinator, rows: 2)
            #expect(rowIDs(harness.coordinator.serverRows) == ["42", "41"])
            #expect(harness.coordinator.listState.failure == nil)
            #expect(harness.store.acceptedPages.count == 2, "one merge per accepted page")
        }
    }

    /// A refresh does not blank the surface: the rows the device has are on screen while
    /// page one is in flight, the card the writer left open stays open through it, and
    /// reopening the app — a fresh coordinator over the same file — finds both.
    @Test("AC2 A refresh keeps the cached rows and the open card, across a relaunch")
    func refreshKeepsCachedRowsAndOpenSelection() async throws {
        try await withHarness { harness in
            let page = wirePage([wireItem(id: "42", cardID: cardIDA, phrase: "делать из мухи слона")],
                                nextBefore: "41")
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(page)
            try await waitUntilPageLands(harness.coordinator, rows: 1)
            harness.coordinator.select(cardID: cardIDA)
            try await harness.awaitCardCall(1)
            harness.client.completeCard(delivered(cardEnvelope(id: cardIDA, revision: 3,
                                                               phrase: phraseA)))
            try await waitUntil("the opened card to be shown") {
                harness.coordinator.selectedCard?.revision == 3
            }

            // A relaunch: the rows and the snapshot are the file's, not this object's.
            let relaunched = try Harness(databaseURL: harness.databaseURL)
            relaunched.coordinator.refresh(scope: .server)
            // The cache read and the page request run side by side, and the cached rows are
            // on screen before the request has left: wait for the call itself — a value the
            // relaunch did not have before — so the count assertion below cannot race it.
            try await relaunched.awaitHistoryCall(1)
            try await waitUntil("the cached rows to reach the reopened screen") {
                relaunched.coordinator.serverRows.count == 1
            }
            // The page it asked for is still parked, so this is the refresh in flight.
            #expect(relaunched.coordinator.listState.isLoading)
            #expect(relaunched.client.historyCallCount == 1)
            #expect(relaunched.coordinator.listState.items == relaunched.coordinator.serverRows)
            #expect(rowIDs(relaunched.coordinator.serverRows) == ["42"],
                    "a refresh must not blank the rows the device has")

            // Open the entry the cached row names, and hold the fetch open: reopening the
            // list must not close the card, and a card the writer left open keeps its card.
            relaunched.coordinator.select(cardID: cardIDA)
            try await relaunched.awaitCardCall(1)
            #expect(relaunched.coordinator.cardState == .loading(cardIDA))
            relaunched.client.completeCard(delivered(cardEnvelope(id: cardIDA, revision: 3,
                                                                  phrase: phraseA)))
            try await waitUntil("the cached revision to be opened") {
                relaunched.coordinator.selectedCard?.revision == 3
            }

            relaunched.coordinator.refresh(scope: .server)
            try await relaunched.awaitHistoryCall(2)
            #expect(relaunched.coordinator.selectedCard?.revision == 3,
                    "reopening the list must keep the open card on screen")
            #expect(relaunched.coordinator.cardState == .loaded(cardID: cardIDA, card: deliveredCard(3)))
            #expect(relaunched.coordinator.serverRows.count == 1)
            #expect(relaunched.coordinator.listState.isLoading)

            relaunched.client.completeHistory(page, call: 1)
            try await waitUntil("the reopened list to finish loading") {
                !relaunched.coordinator.listState.isLoading
            }
            #expect(relaunched.coordinator.selectedCard?.revision == 3)
            #expect(relaunched.coordinator.serverRows.count == 1)
        }
    }

    /// The cached-row read a refresh starts beside page one must not undo that page.
    ///
    /// The read is submitted first, but the store answers on its own executor and the rows
    /// are published from a later hop back onto the main actor, so a page can be merged,
    /// published and reported while the priming read is still on its way. What that read
    /// holds is the store's rows from *before* the merge, so publishing it would leave the
    /// writer looking at the pre-page list after a page they successfully fetched. The gate
    /// here holds the read's *answer*, not its start: the store really did answer it, with
    /// the rows it had before the page arrived.
    @Test("A refresh's priming read cannot replace the rows its own page published")
    func primingReadCannotReplaceRowsItsPagePublished() async throws {
        try await withHarness { harness in
            try await harness.store.seed(wirePage([wireItem(id: "10", cardID: cardIDA,
                                                            phrase: "делать из мухи слона")],
                                                  nextBefore: "9"))
            let priming = harness.store.holdResult(.serverRows)

            harness.coordinator.refresh(scope: .server)
            try await waitUntil("the priming cached-row read to arrive") {
                harness.store.count(of: .serverRows) == 1
            }
            // Let that read reach the store and take its answer, so the page below really is
            // merged after it rather than instead of it.
            await settle()
            try await harness.awaitHistoryCall(1)

            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: "41"))
            try await waitUntilPageLands(harness.coordinator, rows: 2)
            #expect(rowIDs(harness.coordinator.serverRows) == ["42", "10"],
                    "a merged page must publish the rows the store holds")
            // The merge's own re-read is the second call and it finished; the priming read is
            // the one still parked, holding the rows from before the page.
            #expect(harness.store.count(of: .serverRows) == 2)

            priming.openNow()
            await settle()

            #expect(rowIDs(harness.coordinator.serverRows) == ["42", "10"],
                    "a priming read must not replace the rows a successful page published")
            #expect(harness.coordinator.listState.items == harness.coordinator.serverRows)
            #expect(!harness.coordinator.listState.isLoading)
            #expect(!harness.coordinator.listState.isLoadingMore)
            #expect(harness.coordinator.listState.hasMore, "the page carried a nextBefore")
            #expect(harness.coordinator.listState.failure == nil)
        }
    }

    // MARK: - AC3: a retired selection cannot move the open card

    /// The card a writer has already left cannot paint the card they chose next. The
    /// superseded fetch's response is released *before* the newer selection retires it, so
    /// the answer really was accepted and it is the identity guard that keeps it off the
    /// screen — and the card it delivered is still cached, because it is this backend's card
    /// for this device whatever the writer is looking at now.
    @Test("AC3 A selection the writer left cannot replace the active selection")
    func retiredSelectionCannotReplaceActiveSelection() async throws {
        try await withHarness { harness in
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([
                wireItem(id: "42", cardID: cardIDA, phrase: "делать из мухи слона"),
                wireItem(id: "41", cardID: cardIDB, phrase: "закручивание гаек"),
            ], nextBefore: "40"))
            try await waitUntilPageLands(harness.coordinator, rows: 2)

            harness.coordinator.select(cardID: cardIDA)
            try await harness.awaitCardCall(1)

            // The writer taps the other row before the first card arrives, and the first
            // card's answer is handed over in the same turn: it was accepted, so it belongs
            // in the cache, but the selection it belonged to is already gone.
            let superseded = cardEnvelope(id: cardIDA, revision: 9, phrase: phraseA,
                                          meaning: "The revision the writer never saw.")
            harness.client.completeCard(delivered(superseded))
            harness.coordinator.select(cardID: cardIDB)
            try await harness.awaitCardCall(2)

            #expect(harness.coordinator.cardState == .loading(cardIDB))
            #expect(harness.coordinator.selectedCard == nil,
                    "a different card being opened must clear the card on screen")

            harness.client.completeCard(delivered(cardEnvelope(id: cardIDB, revision: 5,
                                                               phrase: phraseB)),
                                        call: 1)
            try await waitUntil("the chosen card to be shown") {
                harness.coordinator.selectedCard?.id == cardIDB
            }

            let chosen = cardEnvelope(id: cardIDB, revision: 5, phrase: phraseB)
            #expect(harness.coordinator.cardState == .loaded(cardID: cardIDB, card: chosen))
            #expect(harness.coordinator.selectedCard == chosen)
            #expect(loadedCard(harness.coordinator) != superseded,
                    "the late answer for the retired selection must not repaint")

            // The accepted card was still worth caching, and the chosen one is cached too.
            let cachedSuperseded = try await harness.store.peekCard(id: cardIDA)
            let cachedChosen = try await harness.store.peekCard(id: cardIDB)
            #expect(cachedSuperseded == superseded)
            #expect(cachedChosen == chosen)
            #expect(harness.client.cardCallCount == 2, "one fetch per selection")
            #expect(harness.client.historyCallCount == 1, "a selection asked for a history page")
        }
    }

    /// Stepping away from an entry retires the fetch it started: the answer that was on its
    /// way lands nowhere, and the card the fetch was about to cache is never written.
    @Test("AC3 Clearing a selection retires the fetch it started")
    func clearingSelectionRetiresItsFetch() async throws {
        try await withHarness { harness in
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: nil))
            try await waitUntilPageLands(harness.coordinator, rows: 1)

            harness.coordinator.select(cardID: cardIDA)
            try await harness.awaitCardCall(1)

            harness.coordinator.clearSelection()
            #expect(harness.coordinator.cardState == .idle)
            #expect(harness.coordinator.selectedCard == nil)

            // Whatever the retired fetch was still doing — its failure on the way out
            // included — cannot put the card back or say it failed.
            await settle()
            #expect(harness.coordinator.cardState == .idle)
            #expect(harness.coordinator.selectedCard == nil)
            let cachedAfterClearing = try await harness.store.peekCard(id: cardIDA)
            #expect(cachedAfterClearing == nil, "a retired selection's card was cached anyway")
            #expect(harness.coordinator.serverRows.count == 1,
                    "closing a card must leave the list alone")
        }
    }

    /// A list operation and a selection retire independently: the page that arrives while a
    /// card is open neither closes the card nor fails it, and the card that arrives while a
    /// page is being fetched lands. Paging keeps the open card exactly where it was.
    @Test("A list operation and a selection have separate identities")
    func listAndSelectionIdentitiesAreSeparate() async throws {
        try await withHarness { harness in
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.coordinator.select(cardID: cardIDA)
            try await harness.awaitCardCall(1)

            // The page arrives while the card fetch is still open.
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: "41"))
            try await waitUntilPageLands(harness.coordinator, rows: 1)
            #expect(harness.coordinator.cardState == .loading(cardIDA),
                    "a list operation must not retire the open selection")
            #expect(harness.store.acceptedPages.count == 1)

            let card = cardEnvelope(id: cardIDA, revision: 3, phrase: phraseA)
            harness.client.completeCard(delivered(card))
            try await waitUntil("the open card to be shown") {
                harness.coordinator.selectedCard == card
            }

            // And the next page arrives with the card still open.
            harness.coordinator.loadMore()
            try await harness.awaitHistoryCall(2)
            #expect(harness.coordinator.cardState == .loaded(cardID: cardIDA, card: card))
            harness.client.completeHistory(wirePage([wireItem(id: "41", cardID: cardIDB,
                                                              phrase: "закручивание гаек")],
                                                    nextBefore: nil),
                                           call: 1)
            try await waitUntilPageLands(harness.coordinator, rows: 2)
            #expect(harness.coordinator.cardState == .loaded(cardID: cardIDA, card: card),
                    "paging must not disturb the open card")
            #expect(harness.coordinator.selectedCard == card)
            #expect(harness.client.historyCallCount == 2)
            #expect(harness.client.cardCallCount == 1)
        }
    }

    // MARK: - AC4: a cached card is what an offline writer opens

    /// The writer's own history opens the snapshot their own lookup saved, with the backend
    /// unreachable and nothing on the wire.
    @Test("AC4 A device-scope selection opens the snapshot its own lookup saved")
    func deviceSelectionOpensItsOwnSnapshot() async throws {
        try await withHarness(offline: true) { harness in
            let saved = cardEnvelope(id: cardIDA, revision: 7, phrase: phraseA,
                                     meaning: "То, что устройство сохранило.")
            try await harness.store.seedCompletion(card: saved, submittedPhrase: "делать из мухи слона",
                                                   completedAt: epoch)
            harness.coordinator.refresh(scope: .device)
            try await waitUntilDeviceRowsLand(harness.coordinator, rows: 1)
            let row = try #require(harness.coordinator.deviceRows.first)

            harness.coordinator.select(cardID: try #require(row.cardID))
            try await waitUntil("the cached card to open") {
                harness.coordinator.selectedCard == saved
            }

            #expect(harness.coordinator.cardState == .loaded(cardID: cardIDA, card: saved))
            #expect(harness.coordinator.selectedCard == saved)
            // AC4: the answer came from the device.
            #expect(harness.client.cardCallCount == 0, "an offline selection fetched a card")
            #expect(harness.client.historyCallCount == 0, "an offline selection fetched a page")
            #expect(harness.store.count(of: .upsert) == 0,
                    "reading a cached card wrote a snapshot")
        }
    }

    /// The backend's history works offline too: the rows the device cached are the list, and
    /// each row opens the newest revision the device has. And a row whose card the device has
    /// never fetched says so, rather than showing nothing.
    @Test("AC4 An offline server row opens the newest cached revision, or says the card is absent")
    func offlineServerSelectionShowsCachedCardOrSaysItIsAbsent() async throws {
        try await withHarness(offline: true) { harness in
            try await harness.store.seed(wirePage([
                wireItem(id: "42", cardID: cardIDA, phrase: "делать из мухи слона"),
                wireItem(id: "41", cardID: cardIDB, phrase: "закручивание гаек"),
            ], nextBefore: "40"))
            try await harness.store.seed(cardEnvelope(id: cardIDA, revision: 6, phrase: phraseA,
                                                      meaning: "Самая свежая из сохранённых."))

            harness.coordinator.refresh(scope: .server)
            try await waitUntilPageLands(harness.coordinator, rows: 2)

            // AC4: the row whose card is cached opens it, with nothing on the wire.
            harness.coordinator.select(cardID: cardIDA)
            try await waitUntil("the cached card to open") {
                harness.coordinator.selectedCard?.id == cardIDA
            }
            let cached = cardEnvelope(id: cardIDA, revision: 6, phrase: phraseA,
                                      meaning: "Самая свежая из сохранённых.")
            #expect(harness.coordinator.cardState == .loaded(cardID: cardIDA, card: cached))
            #expect(loadedCard(harness.coordinator) == cached)

            // The row whose card this device never fetched has nothing to open, and says
            // which of the two it is: reconnecting is the fix, not retrying the read.
            harness.coordinator.select(cardID: cardIDB)
            try await waitUntil("the missing card to be reported") {
                harness.coordinator.cardState == .failed(cardID: cardIDB, failure: missingCardFailure)
            }
            #expect(harness.coordinator.selectedCard == nil)
            #expect(harness.client.cardCallCount == 0, "an offline selection fetched a card")
            #expect(harness.client.historyCallCount == 0, "an offline read asked for a page")
        }
    }

    // MARK: - Two rows, one card, and the revision the device shows

    /// Two history rows that name one card are two rows — every submission is its own entry
    /// — and opening the card from either end returns the newest revision the device has,
    /// because the card is opened by the id the backend gave it and the store keeps one
    /// guarded snapshot per id.
    @Test("Two rows naming one card show two rows and open the newest cached revision")
    func duplicateCardIDsShowTwoRowsAndOpenTheNewestRevision() async throws {
        try await withHarness { harness in
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([
                wireItem(id: "42", cardID: cardIDA, phrase: "делать из мухи слона"),
                wireItem(id: "41", cardID: cardIDA, phrase: "делать  из МУХИ слона"),
            ], nextBefore: "40"))
            try await waitUntilPageLands(harness.coordinator, rows: 2)
            // Distinct row ids, one card: the repeat lookup keeps its own row and its own
            // submitted spelling.
            #expect(rowIDs(harness.coordinator.serverRows) == ["42", "41"])
            #expect(harness.coordinator.serverRows.map(\.cardId) == [cardIDA, cardIDA])
            #expect(harness.coordinator.serverRows.map(\.phrase) ==
                    ["делать из мухи слона", "делать  из МУХИ слона"])
            let storedServerRows = try await harness.store.peekServerHistory()
            #expect(rowIDs(storedServerRows) == ["42", "41"],
                    "the store must keep both rows, keyed by the ids the server gave")

            // Open the newer row's card.
            harness.coordinator.select(cardID: cardIDA)
            try await harness.awaitCardCall(1)
            harness.client.completeCard(delivered(cardEnvelope(id: cardIDA, revision: 5,
                                                               phrase: phraseA)))
            try await waitUntil("revision 5 to be the open card") {
                harness.coordinator.selectedCard?.revision == 5
            }

            // Clear and open the other row: the same card id, and the fetch now answers with
            // the newer revision, which is what the device shows and keeps.
            harness.coordinator.clearSelection()
            harness.coordinator.select(cardID: cardIDA)
            try await harness.awaitCardCall(2)
            harness.client.completeCard(delivered(cardEnvelope(id: cardIDA, revision: 6,
                                                               phrase: phraseA)),
                                        call: 1)
            try await waitUntil("revision 6 to be the open card") {
                harness.coordinator.selectedCard?.revision == 6
            }
            #expect(harness.coordinator.serverRows.count == 2,
                    "opening a card must not collapse the two rows into one")
            let newestCachedAfterBothOpenings = try await harness.store.peekCard(id: cardIDA)
            #expect(newestCachedAfterBothOpenings?.revision == 6)
            #expect(harness.client.historyCallCount == 1, "two rows asked for two pages")
            #expect(harness.client.cardCallCount == 2, "one fetch per opening")
        }
    }

    /// A revision older than the one the device has cannot move the open card backwards.
    /// The store refuses the write, and the display follows the storage rule, so the writer
    /// keeps reading the newest revision the device has and the cache agrees with them.
    @Test("A fetched revision older than the cached one keeps the newer revision visible")
    func olderFetchedRevisionKeepsNewerCachedOneVisible() async throws {
        try await withHarness { harness in
            let newest = cardEnvelope(id: cardIDA, revision: 6, phrase: phraseA,
                                      meaning: "Самая свежая из сохранённых.")
            try await harness.store.seed(newest)
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: nil))
            try await waitUntilPageLands(harness.coordinator, rows: 1)

            harness.coordinator.select(cardID: cardIDA)
            try await harness.awaitCardCall(1)
            let stale = cardEnvelope(id: cardIDA, revision: 4, phrase: phraseA,
                                     meaning: "Ответ, который опоздал.")
            harness.client.completeCard(delivered(stale))
            try await waitUntil("the selection to settle") {
                harness.coordinator.selectedCard?.revision == 6
            }

            // The device's newer revision is what the surface shows, and the store still has
            // it: the arrival was offered to the cache and the guard refused to move back.
            #expect(harness.coordinator.selectedCard == newest)
            #expect(harness.coordinator.cardState == .loaded(cardID: cardIDA, card: newest))
            let cachedAfterLateArrival = try await harness.store.peekCard(id: cardIDA)
            #expect(cachedAfterLateArrival?.revision == 6)
            #expect(harness.store.acceptedSnapshots.contains(stale),
                    "the arriving revision must still be offered to the store")
            #expect(harness.client.cardCallCount == 1)
        }
    }

    /// A page the store refused is not shown, and the writer is told why: the device displays
    /// what its store last reported, a response it could not keep does not become a row, and
    /// the storage refusal is reported even though the request itself succeeded — a list that
    /// quietly stopped growing looks the same as the end of history.
    @Test("A page the store refused is not shown as a row and is reported as a storage failure")
    func refusedMergeIsNotShownAsARow() async throws {
        try await withHarness { harness in
            // A row the device already has, so "what the store last reported" is a row rather
            // than nothing.
            try await harness.store.seed(wirePage([wireItem(id: "10", cardID: cardIDA,
                                                            phrase: "делать из мухи слона")],
                                                  nextBefore: "9"))
            harness.store.refuse(.mergePage, with: refusedRead)
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: "41"))
            try await waitUntilPageLands(harness.coordinator, rows: 1)

            #expect(harness.client.historyCallCount == 1)
            #expect(harness.store.count(of: .mergePage) == 1,
                    "the accepted page must still be offered to the store, once")
            #expect(harness.store.acceptedPages.isEmpty, "a refused page was kept anyway")
            #expect(rowIDs(harness.coordinator.serverRows) == ["10"],
                    "a page the device could not store must not be displayed as a row")
            #expect(harness.coordinator.listState.items == harness.coordinator.serverRows,
                    "the state must describe the rows the writer is looking at")
            // The request succeeded on the wire, so nothing else says why the rows did not
            // change: the refused merge is the failure, and it is retryable.
            #expect(harness.coordinator.listState.failure == refusedStoreFailure)
            #expect(harness.coordinator.listState.failure?.retryable == true)
            let storedRowsAfterRefusal = try await harness.store.peekServerHistory()
            #expect(rowIDs(storedRowsAfterRefusal) == ["10"])

            // The core already treated the refused page as success and advanced its
            // cursor, so paging on would skip the page the store never kept. Load more
            // waits until Retry has reopened from page one and the store has kept it.
            harness.store.allow(.mergePage)
            harness.coordinator.loadMore()
            await settle()
            #expect(harness.client.historyCallCount == 1,
                    "load more must not page past a refused merge")
            #expect(rowIDs(harness.coordinator.serverRows) == ["10"])
            #expect(harness.coordinator.listState.failure == refusedStoreFailure)
        }
    }

    /// A refused merge leaves the core's cursor past a page the store never kept, so
    /// Retry cannot page from that cursor: it reopens from page one, and the row the
    /// store refused is asked for again and shown once the merge is allowed.
    @Test("A retry after a refused merge asks for the first page and shows the recovered row")
    func retryAfterRefusedMergeAsksForFirstPage() async throws {
        try await withHarness { harness in
            try await harness.store.seed(wirePage([wireItem(id: "10", cardID: cardIDA,
                                                            phrase: "делать из мухи слона")],
                                                  nextBefore: "9"))
            harness.store.refuse(.mergePage, with: refusedRead)
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: "41"))
            try await waitUntilPageLands(harness.coordinator, rows: 1)
            #expect(rowIDs(harness.coordinator.serverRows) == ["10"])
            #expect(harness.coordinator.listState.failure == refusedStoreFailure)
            #expect(harness.coordinator.listState.hasMore,
                    "the core treated the refused page as success and kept its nextBefore")

            harness.store.allow(.mergePage)
            harness.coordinator.retry()
            try await harness.awaitHistoryCall(2)
            let retryCall = try #require(recordedCall(harness.client.historyCalls, at: 1))
            #expect(retryCall.before == nil,
                    "a retry after a refused merge must ask for the first page, got \(retryCall.before ?? "nil")")

            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: "41"),
                                           call: 1)
            try await waitUntilPageLands(harness.coordinator, rows: 2)
            #expect(rowIDs(harness.coordinator.serverRows) == ["42", "10"],
                    "the refused row must appear once the store keeps the recovered page")
            #expect(harness.coordinator.listState.failure == nil)
            #expect(harness.store.acceptedPages.count == 1)
        }
    }

    /// A page the store *kept* but could not read back is the device's own news, not none: the
    /// merge succeeded, so the request that brought the page has no failure of its own to
    /// report, while the rows the surface can name are still the ones the last read reported.
    /// Reporting nothing would read as the end of a history the device had merely failed to
    /// re-read, so the same storage failure is what the writer sees, the kept row stays in the
    /// file, and Retry — the one path that does not page past a storage failure — reads it out
    /// again from page one.
    @Test("A merged page the store could not read back is reported, and retry reads it out")
    func mergedPageWithRefusedReadBackIsReportedAndRetried() async throws {
        try await withHarness { harness in
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: phraseA)],
                                                    nextBefore: "41"))
            try await waitUntilPageLands(harness.coordinator, rows: 1)

            // The second page is merged, and the read-back that publishes it is refused.
            harness.store.refuse(.serverRows, with: refusedRead)
            harness.coordinator.loadMore()
            try await harness.awaitHistoryCall(2)
            let secondCall = try #require(recordedCall(harness.client.historyCalls, at: 1))
            #expect(secondCall.before == "41", "load more pages with the exact cursor")
            harness.client.completeHistory(wirePage([wireItem(id: "41", cardID: cardIDA,
                                                              phrase: phraseA)],
                                                    nextBefore: "40"),
                                           call: 1)
            try await waitUntil("the refused read-back to be reported") {
                harness.coordinator.listState.failure?.code == "storage"
                    && !harness.coordinator.listState.isLoading
                    && !harness.coordinator.listState.isLoadingMore
            }

            // The row is the device's, and the surface says it cannot read what it has rather
            // than showing the older list as though that were all there was.
            let storedRows = try await harness.store.peekServerHistory()
            #expect(harness.store.acceptedPages.count == 2,
                    "a merged page must reach the store even when the read-back fails")
            #expect(rowIDs(storedRows) == ["42", "41"])
            #expect(rowIDs(harness.coordinator.serverRows) == ["42"],
                    "a read the store refused must not publish rows it could not read")
            #expect(harness.coordinator.listState.items == harness.coordinator.serverRows)
            #expect(harness.coordinator.listState.failure == refusedStoreFailure)
            #expect(harness.coordinator.listState.failure?.retryable == true)
            #expect(harness.coordinator.listState.hasMore,
                    "the wire did offer a next page, so the list has not ended")

            // Paging on would ask for the page *after* the one the device cannot re-read, so
            // Load more waits, and Retry reopens from page one where the kept row is read out.
            harness.coordinator.loadMore()
            await settle()
            #expect(harness.client.historyCallCount == 2,
                    "load more must not page past a refused read-back")

            harness.store.allow(.serverRows)
            harness.coordinator.retry()
            try await harness.awaitHistoryCall(3)
            let retryCall = try #require(recordedCall(harness.client.historyCalls, at: 2))
            let askedBefore = retryCall.before ?? "no cursor"
            #expect(retryCall.before == nil,
                    "a retry after a refused read-back must reopen page one, before=\(askedBefore)")
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: phraseA)],
                                                    nextBefore: "41"),
                                           call: 2)
            try await waitUntilPageLands(harness.coordinator, rows: 2)
            #expect(rowIDs(harness.coordinator.serverRows) == ["42", "41"],
                    "the row the store kept must appear once the read-back works again")
            #expect(harness.coordinator.listState.failure == nil)
        }
    }

    /// An offline server refresh never reaches the reused view model, so its leftover
    /// cursor and `hasMore` stay in place. After the writer reconnects, load more must
    /// not page from that cursor: the reopen the refresh started is page one, and Retry
    /// is what asks for it.
    @Test("A load more after an offline server refresh does not page from the leftover cursor")
    func loadMoreAfterOfflineServerRefreshSendsNoRequest() async throws {
        try await withHarness { harness in
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: "делать из мухи слона")],
                                                    nextBefore: "41"))
            try await waitUntilPageLands(harness.coordinator, rows: 1)
            #expect(harness.coordinator.listState.hasMore, "page one carried a nextBefore")

            harness.connectivity.isOnline = false
            harness.coordinator.refresh(scope: .server)
            try await waitUntil("the offline refresh to report the cached rows") {
                harness.coordinator.listState.failure?.code == "offline"
                    && !harness.coordinator.listState.isLoading
            }
            #expect(harness.client.historyCallCount == 1, "an offline refresh sent a request")
            #expect(harness.coordinator.listState.hasMore,
                    "an offline refresh must leave the previous hasMore in place")

            harness.connectivity.isOnline = true
            harness.coordinator.loadMore()
            await settle()
            #expect(harness.client.historyCallCount == 1,
                    "load more must not page from a cursor the cache-only refresh never replaced")
            #expect(rowIDs(harness.coordinator.serverRows) == ["42"])
        }
    }

    // MARK: - A store that cannot answer

    /// A read the store refused is reported as itself and keeps the rows already on screen:
    /// a database the device cannot read is worth telling the writer about, and their
    /// history is still in front of them while they decide what to do.
    @Test("A read the store refused says so and keeps the rows on screen")
    func refusedReadReportsItselfAndKeepsRows() async throws {
        try await withHarness { harness in
            try await harness.store.seedCompletion(card: cardEnvelope(id: cardIDA, revision: 3,
                                                                      phrase: phraseA),
                                                   submittedPhrase: "делать из мухи слона",
                                                   completedAt: epoch)
            harness.coordinator.refresh(scope: .device)
            try await waitUntilDeviceRowsLand(harness.coordinator, rows: 1)

            harness.store.refuse(.deviceRows, with: refusedRead)
            harness.coordinator.retry()
            try await waitUntil("the refused device read to be reported") {
                harness.coordinator.listState.failure?.code == "storage"
            }
            #expect(harness.coordinator.listState.failure?.retryable == true)
            #expect(!harness.coordinator.listState.isLoading,
                    "a finished read must not leave the list loading")
            #expect(harness.coordinator.deviceRows.count == 1,
                    "a refused read must not blank the rows on screen")
            #expect(harness.client.historyCallCount == 0, "a device retry sent a request")

            // The same for a card: the selection says it failed, and does not pretend a card
            // arrived.
            harness.store.refuse(.cardByID, with: refusedRead)
            harness.coordinator.select(cardID: cardIDA)
            try await waitUntil("the refused card read to be reported") {
                harness.coordinator.cardState == .failed(cardID: cardIDA,
                                                         failure: refusedStoreFailure)
            }
            #expect(harness.coordinator.selectedCard == nil)
            #expect(harness.client.cardCallCount == 0, "a device-scope selection fetched a card")
        }
    }

    // MARK: - A saved correction

    /// A saved correction replaces the open card and nothing else: another card's save, a
    /// card older than what is on screen, and no selection at all all leave the surface
    /// alone, and the correction is a second look at the card rather than a write.
    @Test("A correction replaces only the open card it corrects")
    func correctionReplacesOnlyTheOpenCard() async throws {
        try await withHarness(offline: true) { harness in
            let shown = cardEnvelope(id: cardIDA, revision: 3, phrase: phraseA,
                                     meaning: "До правки.")
            try await harness.store.seedCompletion(card: shown, submittedPhrase: "делать из мухи слона",
                                                   completedAt: epoch)
            harness.coordinator.refresh(scope: .device)
            try await waitUntilDeviceRowsLand(harness.coordinator, rows: 1)
            harness.coordinator.select(cardID: cardIDA)
            try await waitUntil("the saved card to open") {
                harness.coordinator.selectedCard == shown
            }

            // The save came back newer: the open card follows it.
            let corrected = cardEnvelope(id: cardIDA, revision: 4, phrase: phraseA,
                                         meaning: "После правки.")
            harness.coordinator.applyCorrection(corrected)
            #expect(harness.coordinator.cardState == .loaded(cardID: cardIDA, card: corrected))
            #expect(harness.coordinator.selectedCard == corrected)

            // An older arrival, and another card's save, are both left alone.
            harness.coordinator.applyCorrection(cardEnvelope(id: cardIDA, revision: 2,
                                                             phrase: phraseA,
                                                             meaning: "Опоздалая."))
            harness.coordinator.applyCorrection(cardEnvelope(id: cardIDB, revision: 9,
                                                             phrase: phraseB))
            #expect(harness.coordinator.cardState == .loaded(cardID: cardIDA, card: corrected))
            #expect(harness.coordinator.selectedCard == corrected)

            // Nothing is written here: the save made the change, this only keeps the open
            // card from going stale.
            let storedCardAfterCorrection = try await harness.store.peekCard(id: cardIDA)
            #expect(storedCardAfterCorrection?.revision == 3)
            #expect(harness.store.acceptedSnapshots.isEmpty)

            // No selection, nothing to correct.
            harness.coordinator.clearSelection()
            harness.coordinator.applyCorrection(cardEnvelope(id: cardIDA, revision: 11,
                                                             phrase: phraseA))
            #expect(harness.coordinator.cardState == .idle)
            #expect(harness.coordinator.selectedCard == nil)
        }
    }

    // MARK: - A backend session that ends

    /// The writer points the app at another backend while a page is in flight. `AppModel`
    /// cancels the session the writer left, and a coordinator built on that session registered
    /// its retirement with it — which is the only thing that can stop the one request this
    /// surface cannot cancel, since the reused view model offers no cancellation for a list
    /// operation. So the page does arrive, and is dropped where it lands: not merged into the
    /// retired backend's store, not shown, and nothing further is asked of that backend.
    @Test("A page that arrives after its session is retired is neither cached nor shown")
    func latePageAfterSessionRetirementIsDiscarded() async throws {
        try await withHarness(retiringSession: true) { harness in
            let session = try #require(harness.session)
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            let stateAtRetirement = harness.coordinator.listState

            session.cancel()
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: phraseA)],
                                                    nextBefore: "41"))
            await settle()

            #expect(session.isRetired)
            #expect(harness.coordinator.isRetired,
                    "cancelling the session must retire the coordinator built on it")
            #expect(harness.store.count(of: .mergePage) == 0,
                    "a retired backend's page must not be written to a store")
            #expect(harness.store.acceptedPages.isEmpty)
            #expect(harness.coordinator.serverRows.isEmpty,
                    "a retired backend's page became a row on the new backend's screen")
            #expect(harness.coordinator.listState == stateAtRetirement,
                    "a retired backend repainted the list")

            // A retired backend asks for nothing more: not a page, not a retry, not a card.
            harness.coordinator.loadMore()
            harness.coordinator.retry()
            harness.coordinator.select(cardID: cardIDA)
            await settle()
            #expect(harness.client.historyCallCount == 1,
                    "a retired backend asked for another page")
            #expect(harness.client.cardCallCount == 0, "a retired backend opened a card")
            #expect(harness.coordinator.listState == stateAtRetirement,
                    "a later act of the writer moved a retired backend's list")
        }
    }

    /// A card fetch that lands after its session was retired. Retirement stops the fetch through
    /// the reused view model, and the adapter's cache callback — the only place a fetched card is
    /// written — refuses it as well, so the retired backend's revision is neither cached nor
    /// shown and the selection the writer was watching stays exactly as they left it.
    @Test("A card that arrives after its session is retired is neither cached nor shown")
    func lateCardAfterSessionRetirementIsDiscarded() async throws {
        try await withHarness(retiringSession: true) { harness in
            let session = try #require(harness.session)
            harness.coordinator.refresh(scope: .server)
            try await harness.awaitHistoryCall(1)
            harness.client.completeHistory(wirePage([wireItem(id: "42", cardID: cardIDA,
                                                              phrase: phraseA)],
                                                    nextBefore: "41"))
            try await waitUntilPageLands(harness.coordinator, rows: 1)

            // The revision the entry was opened on, so "the retired backend wrote nothing" is a
            // check against a cached card rather than against an absent one.
            try await harness.store.seed(cardEnvelope(id: cardIDA, revision: 3, phrase: phraseA))
            harness.coordinator.select(cardID: cardIDA)
            try await harness.awaitCardCall(1)
            // The answer is on its way in when the writer changes backend: nothing runs on this
            // task's turn between the two calls, so the card reaches the coordinator after the
            // retirement rather than before it.
            harness.client.completeCard(delivered(deliveredCard(5)))
            session.cancel()
            await settle()

            #expect(harness.coordinator.isRetired,
                    "cancelling the session must retire the coordinator built on it")
            #expect(harness.store.count(of: .upsert) == 0,
                    "a retired backend's card must not be written to a store")
            #expect(harness.store.acceptedSnapshots.isEmpty)
            let cachedCard = try await harness.store.peekCard(id: cardIDA)
            let storedCard = try #require(cachedCard)
            #expect(storedCard.revision == 3,
                    "the revision a retired backend delivered must not replace the cached one")
            #expect(harness.coordinator.cardState == .loading(cardIDA),
                    "a retired backend painted the selection")
            #expect(harness.coordinator.selectedCard == nil)
            #expect(rowIDs(harness.coordinator.serverRows) == ["42"],
                    "rows cached before the retirement must stay on screen")
            #expect(harness.coordinator.listState.failure == nil)

            // Nothing a retired backend is asked to do reaches its surface either: a saved
            // correction, stepping back from the open entry, and opening another one.
            harness.coordinator.applyCorrection(cardEnvelope(id: cardIDA, revision: 9,
                                                             phrase: phraseA))
            harness.coordinator.clearSelection()
            harness.coordinator.select(cardID: cardIDB)
            await settle()
            #expect(harness.coordinator.cardState == .loading(cardIDA),
                    "a retired backend's selection was repainted or cleared")
            #expect(harness.client.cardCallCount == 1, "a retired backend opened another card")
        }
    }

    /// The seam the history views build on takes the session itself, so the client, the store and
    /// the retirement all come from one backend. The device is offline here on purpose: nothing
    /// this test does can reach a network, and the writer's own rows are answered by the
    /// session's store — and end with it.
    @Test("A coordinator built from a session reads that session's store and ends with it")
    func sessionBuiltCoordinatorUsesThatStoreAndEndsWithTheSession() async throws {
        let container = newContainer()
        defer { try? FileManager.default.removeItem(at: container) }
        let session = try BackendSession.make(
            rawEndpoint: pilotBackend,
            databaseURL: DatabaseLocation.databaseURL(containerURL: container))
        let coordinator = HistoryCoordinator(session: session, isOnline: { false })

        let shown = cardEnvelope(id: cardIDA, revision: 3, phrase: phraseA)
        try await session.store.recordCompletion(card: shown, submittedPhrase: "делать из мухи слона",
                                                 completedAt: epoch)
        coordinator.refresh(scope: .device)
        try await waitUntilDeviceRowsLand(coordinator, rows: 1)
        #expect(coordinator.deviceRows.map(\.cardID) == [cardIDA],
                "the coordinator must read the store of the session it was built on")
        #expect(coordinator.listState.failure == nil)
        #expect(coordinator.cardState == .idle)

        session.cancel()
        #expect(coordinator.isRetired, "cancelling the session must retire its coordinator")
        coordinator.refresh(scope: .server)
        coordinator.select(cardID: cardIDB)
        await settle()
        #expect(coordinator.scope == .device, "a retired coordinator reopened a scope")
        #expect(coordinator.deviceRows.map(\.cardID) == [cardIDA],
                "a retired coordinator dropped the rows it had")
        #expect(coordinator.cardState == .idle, "a retired coordinator opened a card")
    }
}

/// The card a selection is opened on, for comparing a state against the fixture it came from.
@MainActor
private func deliveredCard(_ revision: Int) -> CardEnvelope {
    cardEnvelope(id: cardIDA, revision: revision, phrase: phraseA)
}

/// The failure a selection ends on when the card is not on this device, matched by its code
/// so a test names the situation rather than a message.
private let missingCardFailure = LookupFailure(
    code: "not_cached",
    message: "This card is not saved on this device. Reconnect, then try again.",
    retryable: true
)

/// The failure a store operation the device refused ends on — a list read, a
/// selection read, or a merge the store would not keep.
private let refusedStoreFailure = LookupFailure(
    code: "storage",
    message: "This device's saved history could not be read or saved. Try again.",
    retryable: true
)
