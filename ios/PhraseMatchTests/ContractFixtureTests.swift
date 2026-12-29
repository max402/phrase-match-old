import Foundation
import Testing
@testable import PhraseMatch
@testable import PhraseMatchCore

// MARK: - The scenario ledger

/// The record of which shared scenario ids this test run has actually exercised,
/// and where it is kept: one process-wide set, filled by the tests that drive a
/// scenario and read by the completeness check that closes the suite (GH-73).
///
/// A fixture array that a test merely *loads* proves nothing — an empty loop over
/// it passes every assertion inside. The ledger makes the exercise itself the
/// assertion: each scenario id is recorded at the moment its own run scores the
/// vector's fields, and the last test in this file fails unless the recorded set
/// is exactly the union of the ids the three mobile arrays carry. All three
/// arrays are recorded by the tests of the serialized `ContractFixtures` suite.
enum SharedScenarioLedger {
    private static let lock = NSLock()
    // Every mutation goes through `record` under `lock`; the annotation only
    // tells the concurrency checker that the lock, not isolation, guards it.
    nonisolated(unsafe) private static var exercised: Set<String> = []

    /// Record that the scenario `id` has been driven to its vector's outcome.
    static func record(_ id: String) {
        lock.lock()
        exercised.insert(id)
        lock.unlock()
    }

    /// Every scenario id exercised so far, as it was at the moment of the call.
    static var all: Set<String> {
        lock.lock()
        defer { lock.unlock() }
        return exercised
    }
}

// MARK: - The shared vectors

/// One normalization case from `contract/fixtures/mobile/normalization.json`.
struct NormalizationVector: Decodable, Sendable {
    let id: String
    let input: String
    let normalized: String
    let valid: Bool
}

/// One delivery from `contract/fixtures/mobile/lookup-scenarios.json`.
struct LookupScenarioVector: Decodable, Sendable {
    let id: String
    let fixture: String?
    let stimulus: String
    let states: [String]
    let failureCode: String?
    let retryable: Bool?
    let cacheWrites: Int
    let deviceHistoryWrites: Int
}

/// One save outcome from `contract/fixtures/mobile/edit-scenarios.json`, with
/// the ADR 0001 field meanings the conflict run scores.
struct EditScenarioVector: Decodable, Sendable {
    let id: String
    let baseRevision: Int
    let putStatus: Int
    let currentRevision: Int?
    let structureMatches: Bool
    let draftRetained: Bool
    let canResubmit: Bool
}

/// The three shared mobile arrays, in the order the files list them.
func loadNormalizationVectors() throws -> [NormalizationVector] {
    try JSONDecoder().decode([NormalizationVector].self,
                             from: FixtureLoader.data("mobile/normalization.json"))
}

func loadLookupScenarioVectors() throws -> [LookupScenarioVector] {
    try JSONDecoder().decode([LookupScenarioVector].self,
                             from: FixtureLoader.data("mobile/lookup-scenarios.json"))
}

func loadEditScenarioVectors() throws -> [EditScenarioVector] {
    try JSONDecoder().decode([EditScenarioVector].self,
                             from: FixtureLoader.data("mobile/edit-scenarios.json"))
}

// MARK: - The scripted transport

/// One staged answer: a status, headers, the byte chunks to hand over, and
/// whether the stream keeps its tail held until the test releases it.
private struct StreamPlan {
    let status: Int
    let headers: [String: String]
    let chunks: [Data]
    let holdTail: Bool
}

/// The transport the shared lookup vectors run over: a real `URLSession` far end
/// that answers every request with the next staged ``StreamPlan`` and records
/// every request it was handed.
///
/// It exists so the vectors' stimuli — a stream with its preview dropped, one
/// whose terminal frame belongs to another fixture, an EOF with no terminal, a
/// substituted `provider_timeout`, a tail the consumer never lives to see — are
/// staged bytes rather than windows a test hopes to hit, while everything between
/// the test and those bytes stays real: `PhraseMatchClient` builds the request,
/// `URLSession` runs the transfer, and the production `SSEParser` and
/// `ServerEvent` decode what comes back.
private final class ScriptedBackend: URLProtocol {
    nonisolated(unsafe) static var requests: [URLRequest] = []
    nonisolated(unsafe) static var bodies: [Data] = []
    nonisolated(unsafe) static var plans: [StreamPlan] = []
    nonisolated(unsafe) static var live: [ScriptedBackend] = []

    static func reset(plans newPlans: [StreamPlan]) {
        requests = []
        bodies = []
        plans = newPlans
        live = []
    }

    /// Let the request `index`'s held stream finish, which is how a test hands
    /// over the frame a cancelled or superseded lookup would still have received.
    static func releaseHeldTail(ofRequest index: Int) {
        guard live.indices.contains(index) else { return }
        live[index].finishHeld()
    }

    override class func canInit(with request: URLRequest) -> Bool {
        let scheme = request.url?.scheme
        return scheme == "http" || scheme == "https"
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        Self.requests.append(request)
        Self.bodies.append(Self.bodyData(of: request))
        let plan = Self.plans.isEmpty
            ? StreamPlan(status: 204, headers: [:], chunks: [], holdTail: false)
            : Self.plans.removeFirst()
        Self.live.append(self)

        let url = request.url ?? URL(string: "https://fixture.invalid")!
        let response = HTTPURLResponse(url: url, statusCode: plan.status,
                                       httpVersion: "HTTP/1.1", headerFields: plan.headers)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        for chunk in plan.chunks {
            client?.urlProtocol(self, didLoad: chunk)
        }
        if !plan.holdTail {
            client?.urlProtocolDidFinishLoading(self)
        }
    }

    override func stopLoading() {}

    private func finishHeld() {
        client?.urlProtocolDidFinishLoading(self)
    }

    /// The request body, whether the transport handed it over whole or as a stream.
    private static func bodyData(of request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 8192)
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: buffer.count)
            guard count > 0 else { break }
            data.append(contentsOf: buffer[0..<count])
        }
        return data
    }
}

// MARK: - SSE frame staging

/// Split one stream fixture into its frames, each blank-line terminated and kept
/// byte for byte — the same split the Debug fixture transport makes, so a staged
/// chunk is exactly a frame of the file.
private func sseFrameChunks(_ data: Data) -> [Data] {
    let bytes = [UInt8](data)
    var chunks: [Data] = []
    var start = 0
    var position = 0
    while position + 1 < bytes.count {
        if bytes[position] == UInt8(ascii: "\n"), bytes[position + 1] == UInt8(ascii: "\n") {
            chunks.append(Data(bytes[start..<(position + 2)]))
            start = position + 2
            position = start
        } else {
            position += 1
        }
    }
    if start < bytes.count { chunks.append(Data(bytes[start...])) }
    return chunks
}

/// A frame's `event:` name, or nil for a frame of comments only.
private func sseEventName(in chunk: Data) -> String? {
    for line in String(decoding: chunk, as: UTF8.self).split(separator: "\n",
                                                             omittingEmptySubsequences: false) {
        guard line.hasPrefix("event:") else { continue }
        let name = line.dropFirst("event:".count).trimmingCharacters(in: .whitespaces)
        if !name.isEmpty { return String(name) }
    }
    return nil
}

/// The frames up to and including the preview: everything before a terminal frame.
private func framesBeforeTerminal(_ chunks: [Data]) -> [Data] {
    Array(chunks.prefix { name in
        !(sseEventName(in: name) == "complete" || sseEventName(in: name) == "lookup_error")
    })
}

/// A `lookup_error` frame built from an envelope, in the contract's frame shape.
private func lookupErrorChunk(_ envelope: ErrorEnvelope) throws -> Data {
    Data("event: lookup_error\ndata: ".utf8)
        + (try WireCoding.makeEncoder().encode(envelope))
        + Data("\n\n".utf8)
}

// MARK: - Helpers

/// A host no resolver can answer for, so anything a run observes came from the
/// staged transport or from nowhere at all.
private let sharedFixtureHost = "https://fixture.invalid"

/// The card the edit vectors open, distinct from every other card in the suite.
private let editVectorCardID = UUID(uuidString: "0B1E0000-0000-4000-8000-000000000074")!

/// The phrase every lookup scenario submits: mixed case, a doubled space and
/// surrounding spaces, so a client that normalized what it submitted instead of
/// keeping the text as typed fails.
private let sharedSubmittedPhrase = "делать  из МУХИ слона "

/// The screen's failure projected back onto the vectors' two fields: the server's
/// code and flag when one exists, `null` plus the client's own flag when none does.
private func projectedFailure(_ failure: MobileFailure?) -> (code: String?, retryable: Bool?) {
    guard let failure else { return (nil, nil) }
    switch failure {
    case let .generation(code, retryable): return (code, retryable)
    case .offline, .unreachable, .timeout, .interrupted, .storage: return (nil, true)
    case .invalidInput, .notConfigured, .invalidResponse: return (nil, false)
    }
}

// MARK: - Support shared by the GH-73 suites

/// The helpers the fixture, streaming and offline suites share. They are protocol
/// members rather than top-level functions, so they cannot collide with the
/// file-private helpers of the same names in the older test files.
protocol FixtureTestSupport {}

extension FixtureTestSupport {
    /// A snapshot unmistakably not the card the wire fixtures deliver: another
    /// id, another revision, its own wording in both targets.
    func cachedSnapshot() -> CardEnvelope {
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

    /// The semantic events one wire fixture carries, decoded through the
    /// production parser — the same `SSEParser` and `ServerEvent` the client runs.
    func decodeWireEvents(_ relativePath: String) throws -> [ServerEvent] {
        var parser = SSEParser()
        let frames = parser.feed(Array(try FixtureLoader.data(relativePath)))
        parser.finish()
        return try frames.map { try ServerEvent(frame: $0) }
    }

    /// The `complete` card a delivery carries, when it carries one.
    func completeCard(in events: [ServerEvent]) -> CardEnvelope? {
        for event in events {
            if case let .complete(complete) = event { return complete.card }
        }
        return nil
    }

    /// The generated fixture's card, decoded out of the fixture itself.
    func generatedFixtureCard() throws -> CardEnvelope {
        try #require(completeCard(in: decodeWireEvents("wire/generated.sse")),
                     "wire/generated.sse carries no complete frame")
    }

    /// A private container for one test's database, removed when the test
    /// finishes.
    func newScenarioContainer(_ label: String) -> URL {
        let container = FileManager.default.temporaryDirectory
            .appendingPathComponent("fixture-integration-\(label)-\(UUID().uuidString)",
                                    isDirectory: true)
        try? FileManager.default.createDirectory(at: container, withIntermediateDirectories: true)
        return container
    }

    /// Run the main actor until `condition` holds, by yielding rather than
    /// sleeping a fixed time, and fail the test when the bounded budget runs out.
    @MainActor
    func waitUntil(_ what: String, iterations: Int = 2000,
                   _ condition: @MainActor () async throws -> Bool) async throws {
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
    func settle(rounds: Int = 24) async {
        for round in 0..<rounds {
            await Task.yield()
            if round % 4 == 3 { try? await Task.sleep(nanoseconds: 2_000_000) }
        }
    }
}

/// The coordinator's logged delivery-state sequence, in order.
final class DeliveryStateLog: @unchecked Sendable {
    private let lock = NSLock()
    private var recorded: [String] = []

    func append(_ line: String) {
        lock.lock()
        recorded.append(line)
        lock.unlock()
    }

    var stateNames: [String] {
        lock.lock()
        defer { lock.unlock() }
        return recorded.compactMap { line in
            guard line.hasPrefix("lookup state -> ") else { return nil }
            let rest = line.dropFirst("lookup state -> ".count)
            let name = rest.split(separator: " ").first ?? ""
            return name.isEmpty ? nil : String(name)
        }
    }
}

/// A real client over a session whose only transport is `ScriptedBackend`, on the
/// durable job routes (ticket #359): every lookup this suite drives submits
/// `POST /api/v1/lookup-jobs` and then attaches to the job's event stream, so a
/// lookup's plans are the submit's answer followed by the stream's.
@MainActor
private func scriptedClient(plans: [StreamPlan]) throws -> PhraseMatchClient {
    ScriptedBackend.reset(plans: plans)
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [ScriptedBackend.self]
    let session = URLSession(configuration: configuration)
    return try PhraseMatchClient(
        configuration: ClientConfiguration(baseURLString: sharedFixtureHost,
                                           policy: .mobile,
                                           lookupDeadline: 30,
                                           requestDeadline: 10),
        session: session,
        lookupTransport: .jobs)
}

/// The job submit's staged answer: `201` with the shared `mvp/job-submit.json`
/// document, whose `jobId` is the id the client then attaches to. Stage one of
/// these in front of every lookup's stream plan.
@MainActor
private func jobSubmitPlan() throws -> StreamPlan {
    StreamPlan(status: 201,
               headers: ["Content-Type": "application/json"],
               chunks: [try FixtureLoader.data("mvp/job-submit.json")],
               holdTail: false)
}

// MARK: - The suite

/// The repository's own contract fixtures, exercised end to end (GH-73): every
/// wire, seed, fake and shared mobile scenario fixture is consumed by a real
/// client or by the platform's own state and store code, and the ledger closes
/// the run by proving every shared scenario id was driven, not merely loaded.
///
/// The suite runs serialized: `ScriptedBackend`'s staged plans and request record
/// are process state shared across its tests, the same reason
/// `FixtureURLProtocolTests` carries the trait.
@MainActor
@Suite("ContractFixtures", .serialized)
struct ContractFixtureTests: FixtureTestSupport {

    // MARK: AC1 — the normalization array through the shared key

    /// Every row of `mobile/normalization.json` through `PhraseKey`, the platform
    /// state the iOS cache key and admission check are built on: the shared
    /// normalization rule and the request-validation answer, per case, with the
    /// case's id recorded in the ledger.
    @Test("Every normalization vector drives the shared phrase key to its pinned answer")
    func normalizationVectorsDriveTheSharedKey() throws {
        let vectors = try loadNormalizationVectors()
        #expect(vectors.count == 11, "expected eleven normalization vectors, read \(vectors.count)")
        #expect(Set(vectors.map(\.id)).count == vectors.count, "vector ids must be distinct")

        for vector in vectors {
            #expect(PhraseKey.normalize(vector.input) == vector.normalized,
                    "case \(vector.id): the shared key normalized \(vector.input) differently")
            #expect(PhraseKey.isValid(vector.input) == vector.valid,
                    "case \(vector.id): the admission answer for \(vector.input) is wrong")
            SharedScenarioLedger.record(vector.id)
        }
    }

    // MARK: AC1 — the lookup array through the real client and the real store

    /// All eleven rows of `mobile/lookup-scenarios.json`: each vector's stimulus
    /// is staged as the bytes the real client will read, the run is scored on the
    /// vector's own fields — the states it passed through, the failure code and
    /// flag — and the two write counters are read back out of a real
    /// `SQLiteCardStore` rather than counted in a fake.
    @Test("Every lookup scenario drives the real client and the real store to its vector")
    func lookupScenariosDriveTheRealClientAndStore() async throws {
        let scenarios = try loadLookupScenarioVectors()
        #expect(scenarios.count == 11, "expected eleven lookup scenarios, read \(scenarios.count)")
        #expect(Set(scenarios.map(\.id)).count == scenarios.count, "scenario ids must be distinct")

        for scenario in scenarios {
            try await driveLookupScenario(scenario)
        }
    }

    /// One scenario, end to end: stage its stimulus, submit through the real
    /// coordinator, and score the vector's fields plus what the store kept.
    @MainActor
    private func driveLookupScenario(_ scenario: LookupScenarioVector) async throws {
        let offlineRun = scenario.stimulus.hasPrefix("offline-")
        let superseded = scenario.stimulus == "supersede-after-preview"
        let seeded = scenario.stimulus != "offline-empty"

        let container = newScenarioContainer(scenario.id)
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let store = try SQLiteCardStore(databaseURL: databaseURL, backendKey: sharedFixtureHost)
        let snapshot = seeded ? cachedSnapshot() : nil
        if let snapshot { try await store.upsert(snapshot) }

        // On the job routes (ticket #359) every lookup is two requests — the submit's
        // answer, then the event stream — so each lookup's plans lead with the submit.
        // The offline run stages nothing: the coordinator refuses before a request.
        var plans: [StreamPlan]
        if offlineRun {
            plans = []
        } else if superseded {
            plans = [try jobSubmitPlan(), try streamPlan(for: scenario),
                     try jobSubmitPlan(),
                     StreamPlan(status: 200, headers: eventStreamHeaders, chunks: [],
                                holdTail: true)]
        } else {
            plans = [try jobSubmitPlan(), try streamPlan(for: scenario)]
        }

        let client = try scriptedClient(plans: plans)
        let log = DeliveryStateLog()
        let coordinator = LookupCoordinator(client: client, store: store,
                                            isOffline: { offlineRun }, emitLog: log.append)
        defer { coordinator.cancel() }

        coordinator.submit(phrase: sharedSubmittedPhrase)

        switch scenario.stimulus {
        case "cancel-after-preview":
            try await waitUntil("provisional content before the cancellation, \(scenario.id)") {
                log.stateNames.last == "provisional"
            }
            coordinator.cancel()
            try await waitUntil("idle after the cancellation, \(scenario.id)") {
                log.stateNames.last == "idle"
            }
            // The frame a connected stream would still have sent, queued behind
            // the cancellation: it may change nothing. The held tail is the
            // lookup's events request — the second of its two job requests.
            ScriptedBackend.releaseHeldTail(ofRequest: 1)
            await settle()

        case "supersede-after-preview":
            try await waitUntil("provisional content before the replacement, \(scenario.id)") {
                log.stateNames.last == "provisional"
            }
            coordinator.submit(phrase: "второй  раз")
            try await waitUntil("the replacement's submit, \(scenario.id)") {
                ScriptedBackend.requests.count == 3
            }
            ScriptedBackend.releaseHeldTail(ofRequest: 1)
            await settle()

        default:
            let wanted = scenario.states.last ?? ""
            try await waitUntil("scenario \(scenario.id) to reach \(wanted)") {
                log.stateNames.last == wanted
            }
            await settle()
        }

        // The vector's state sequence, exactly.
        let observed = log.stateNames
        let wantedStates = superseded ? scenario.states + ["submitting"] : scenario.states
        #expect(observed == wantedStates,
                "scenario \(scenario.id) reported \(observed), wanted \(wantedStates)")

        // The vector's failure, projected the way the vectors read it.
        let failure = projectedFailure(coordinator.state.failure)
        #expect(failure.code == scenario.failureCode,
                "scenario \(scenario.id) reported failure code \(failure.code ?? "none"), wanted \(scenario.failureCode ?? "none")")
        #expect(failure.retryable == scenario.retryable,
                "scenario \(scenario.id) reported retryable \(String(describing: failure.retryable)), wanted \(String(describing: scenario.retryable))")

        // Exactly the requests the vector describes: the coordinator's one lookup per
        // press, carried on the job routes as a submit and an events attach each.
        let wantedRequests = offlineRun ? 0 : (superseded ? 4 : 2)
        #expect(ScriptedBackend.requests.count == wantedRequests,
                "scenario \(scenario.id) sent \(ScriptedBackend.requests.count) requests, wanted \(wantedRequests)")

        // The two write counters, read back out of the real database: the
        // history rows, and which card the phrase's key points at.
        let history = try await store.deviceHistory()
        #expect(history.count == scenario.deviceHistoryWrites,
                "scenario \(scenario.id) wrote \(history.count) device-history rows, wanted \(scenario.deviceHistoryWrites)")
        if scenario.deviceHistoryWrites == 1, let row = history.first {
            #expect(row.phrase == sharedSubmittedPhrase,
                    "scenario \(scenario.id): the history row shows \(row.phrase)")
        }

        let persisted: CardEnvelope?
        if let fixture = scenario.fixture {
            persisted = try completeCard(in: decodeWireEvents("wire/\(fixture)"))
        } else {
            persisted = nil
        }
        if scenario.states.last == "complete" {
            #expect(persisted != nil,
                    "scenario \(scenario.id): its fixture carries no readable complete card")
        }
        // What the store holds after the run: the delivered card for a completed
        // lookup — the completion re-points the phrase's key at it — and
        // otherwise whatever was seeded, because reads and failed, cancelled and
        // offline runs write nothing. An offline miss seeds nothing.
        let wantedSnapshot: CardEnvelope? = scenario.states.last == "complete" ? persisted : snapshot
        let cached = try await store.card(phrase: sharedSubmittedPhrase)
        #expect(cached == wantedSnapshot,
                "scenario \(scenario.id) cached \(String(describing: cached?.id)), wanted \(String(describing: wantedSnapshot?.id))")
        #expect((cached != snapshot) == (scenario.cacheWrites == 1),
                "scenario \(scenario.id): the cache-write count is not the vector's \(scenario.cacheWrites)")

        // And the screen agrees with the store about what it shows: a superseded
        // request's replacement reads a phrase nothing is cached for, so the
        // older snapshot leaves the screen even though the store keeps it.
        if superseded {
            #expect(coordinator.state.cachedCard == nil,
                    "scenario \(scenario.id): the retired request's snapshot stayed on the replacement's screen")
        }

        // A completed lookup shows the card the fixture delivered, from the
        // `servedFrom` the fixture itself states.
        if scenario.states.last == "complete", let persisted {
            let wantedServed: ServedFrom = scenario.fixture == "stored.sse" ? .stored : .generated
            if case let .complete(complete) = coordinator.state.lookup {
                #expect(complete.card == persisted,
                        "scenario \(scenario.id): the screen did not show the fixture's card")
                #expect(complete.servedFrom == wantedServed,
                        "scenario \(scenario.id): the delivered servedFrom is wrong")
            } else {
                Issue.record("scenario \(scenario.id): the final state is not a completion")
            }
        }

        SharedScenarioLedger.record(scenario.id)
    }

    private var eventStreamHeaders: [String: String] {
        ["Content-Type": "text/event-stream"]
    }

    /// The byte chunks one scenario's stimulus stages, built from the repository's
    /// own wire fixtures rather than restated here.
    private func streamPlan(for scenario: LookupScenarioVector) throws -> StreamPlan {
        let eventStream = ["Content-Type": "text/event-stream"]
        let fixtureName = try #require(scenario.fixture,
                                       "scenario \(scenario.id) names no wire fixture")
        let generated = sseFrameChunks(try FixtureLoader.data("wire/generated.sse"))
        let error = sseFrameChunks(try FixtureLoader.data("wire/error.sse"))

        switch scenario.stimulus {
        case "normal":
            return StreamPlan(status: 200, headers: eventStream,
                              chunks: sseFrameChunks(try FixtureLoader.data("wire/\(fixtureName)")),
                              holdTail: false)

        case "omit-preview":
            let kept = generated.filter { sseEventName(in: $0) != "preview" }
            #expect(kept.count < generated.count,
                    "scenario \(scenario.id): generated.sse carries no preview frame to drop")
            return StreamPlan(status: 200, headers: eventStream, chunks: kept, holdTail: false)

        case "error-after-preview":
            let terminal = error.filter { chunk in
                let name = sseEventName(in: chunk)
                return name == "complete" || name == "lookup_error"
            }
            #expect(terminal.count == 1, "error.sse must carry exactly one terminal frame")
            return StreamPlan(status: 200, headers: eventStream,
                              chunks: framesBeforeTerminal(generated) + terminal,
                              holdTail: false)

        case "eof-after-preview":
            return StreamPlan(status: 200, headers: eventStream,
                              chunks: framesBeforeTerminal(generated), holdTail: false)

        case "provider-timeout":
            let kept = error.filter { sseEventName(in: $0) != "lookup_error" }
            let substituted = try lookupErrorChunk(
                ErrorEnvelope(code: "provider_timeout", message: "Provider timed out.",
                              retryable: true))
            return StreamPlan(status: 200, headers: eventStream,
                              chunks: kept + [substituted], holdTail: false)

        case "cancel-after-preview", "supersede-after-preview":
            return StreamPlan(status: 200, headers: eventStream,
                              chunks: framesBeforeTerminal(generated), holdTail: true)

        default:
            Issue.record("scenario \(scenario.id): unknown stimulus \(scenario.stimulus)")
            return StreamPlan(status: 200, headers: eventStream, chunks: [], holdTail: false)
        }
    }

    // MARK: Task 1 — the wire array through the real client

    /// Every wire fixture through the real client: the contract's own request
    /// body is what a submission of the fixture's phrase puts on the wire, the
    /// error envelope comes back as the client's typed HTTP failure, the history
    /// page comes back as the decoded page and merges into the real store
    /// idempotently, and the three stream fixtures decode — through the production
    /// parser — into exactly the events their own comments describe.
    @Test("Every wire fixture feeds the real client and the real store")
    func wireFixturesFeedTheRealClient() async throws {
        // lookup-request.json: the request a submission of the fixture's own
        // phrase carries is the fixture's body, field for field.
        struct RequestFixture: Decodable {
            let phrase: String
            let sourceLanguage: String
            let targetLanguages: [String]
        }
        let requestFixture = try JSONDecoder().decode(
            RequestFixture.self, from: FixtureLoader.data("wire/lookup-request.json"))
        let client = try scriptedClient(plans: [
            try jobSubmitPlan(),
            StreamPlan(status: 200, headers: ["Content-Type": "text/event-stream"],
                       chunks: sseFrameChunks(try FixtureLoader.data("wire/stored.sse")),
                       holdTail: false),
        ])
        for try await _ in client.lookup(phrase: requestFixture.phrase) {}
        let request = try #require(ScriptedBackend.requests.first, "the lookup sent no request")
        #expect(request.httpMethod == "POST", "the lookup used \(request.httpMethod ?? "none")")
        // Ticket #359: the lookup runs on the durable job routes — the submit first,
        // carrying the contract's request body, then the job's events attach.
        #expect(request.url?.path == "/api/v1/lookup-jobs",
                "the lookup went to \(request.url?.path ?? "none")")
        let eventsRequest = try #require(ScriptedBackend.requests.dropFirst().first,
                                         "the submit was not followed by an events attach")
        #expect(eventsRequest.httpMethod == "GET")
        #expect(eventsRequest.url?.path == jobEventsPath(try fixtureJobID()),
                "the events attach went to \(eventsRequest.url?.path ?? "none")")
        let body = try JSONDecoder().decode(
            RequestFixture.self, from: try #require(ScriptedBackend.bodies.first))
        #expect(body.phrase == requestFixture.phrase, "the request carried \(body.phrase)")
        #expect(body.sourceLanguage == requestFixture.sourceLanguage,
                "the request carried source \(body.sourceLanguage)")
        #expect(body.targetLanguages == requestFixture.targetLanguages,
                "the request carried \(body.targetLanguages)")

        // error.json: the same envelope comes back through the client's typed
        // HTTP failure, code and flag intact.
        let errorBytes = try FixtureLoader.data("wire/error.json")
        let errorClient = try scriptedClient(plans: [
            StreamPlan(status: 400, headers: ["Content-Type": "application/json"],
                       chunks: [errorBytes], holdTail: false),
        ])
        do {
            _ = try await errorClient.fetchCard(id: UUID())
            Issue.record("the 400 envelope did not fail the card read")
        } catch let error as PhraseMatchClientError {
            guard case let .http(status, envelope) = error else {
                Issue.record("expected a typed HTTP failure, got \(error)")
                return
            }
            #expect(status == 400, "the failure carried status \(status)")
            #expect(envelope?.code == "invalid_request",
                    "the failure lost the fixture's code: \(String(describing: envelope))")
            #expect(envelope?.retryable == false,
                    "the fixture's envelope is not retryable and the failure says otherwise")
        }

        // history-page.json: the real client decodes the page, and the real store
        // keeps it — newest first, ids as the exact decimal strings, merged once
        // and twice alike.
        let historyBytes = try FixtureLoader.data("wire/history-page.json")
        let historyClient = try scriptedClient(plans: [
            StreamPlan(status: 200, headers: ["Content-Type": "application/json"],
                       chunks: [historyBytes], holdTail: false),
        ])
        let page = try await historyClient.fetchHistory()
        let expectedPage = try WireCoding.makeDecoder().decode(HistoryPage.self, from: historyBytes)
        #expect(page == expectedPage, "the client did not decode the fixture's page")
        #expect(page.items.map(\.id) == ["9007199254740997", "9007199254740993"],
                "the page's ids are not the fixture's, in the fixture's order")
        #expect(page.nextBefore == "9007199254740993", "the page lost its cursor")

        let container = newScenarioContainer("history")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let store = try SQLiteCardStore(databaseURL: databaseURL, backendKey: sharedFixtureHost)
        try await store.mergeServerHistory(page)
        try await store.mergeServerHistory(page)
        let serverRows = try await store.serverHistory()
        #expect(serverRows.map(\.id) == ["9007199254740997", "9007199254740993"],
                "the merged server history is not the fixture's page, newest first")
        #expect(serverRows.map(\.cardId).allSatisfy { $0 == expectedPage.items[0].cardId },
                "a merged row lost the card it names")

        // The three stream fixtures: the events their own comments pin, decoded
        // through the production parser.
        let generated = try decodeWireEvents("wire/generated.sse")
        #expect(generated.count == 3, "generated.sse decoded to \(generated.count) events")
        guard generated.count == 3 else { return }
        guard case .accepted = generated[0] else {
            Issue.record("generated.sse does not open with accepted")
            return
        }
        guard case let .preview(preview) = generated[1] else {
            Issue.record("generated.sse's second event is not a preview")
            return
        }
        #expect(preview.language == "de", "the preview is not the German variant")
        #expect(preview.variant.phrase == "aus einer Mücke einen Elefanten machen",
                "the preview does not mirror the fake fixture's first German variant")
        guard case let .complete(complete) = generated[2] else {
            Issue.record("generated.sse does not complete")
            return
        }
        #expect(complete.servedFrom == .generated, "generated.sse says \(complete.servedFrom)")

        let stored = try decodeWireEvents("wire/stored.sse")
        #expect(stored.count == 2, "stored.sse decoded to \(stored.count) events")
        guard case let .complete(storedComplete) = try #require(stored.last) else {
            Issue.record("stored.sse does not complete")
            return
        }
        #expect(storedComplete.servedFrom == .stored, "stored.sse says \(storedComplete.servedFrom)")
        #expect(storedComplete.card == complete.card,
                "stored.sse's card is not the byte-for-byte copy generated.sse pins")

        let errored = try decodeWireEvents("wire/error.sse")
        #expect(errored.count == 2, "error.sse decoded to \(errored.count) events")
        guard case let .lookupError(envelope) = try #require(errored.last) else {
            Issue.record("error.sse does not end in lookup_error")
            return
        }
        #expect(envelope.code == "unsupported_phrase", "error.sse's code is \(envelope.code)")
        #expect(envelope.retryable == false, "error.sse's envelope claims a retry")
    }

    // MARK: Task 1 — the seed and fake arrays through the real store

    /// The fake fixture is the card the wire fixtures pin, and both seed fixtures
    /// decode as complete card content and survive a store reopen: the fake's
    /// content equals the `complete` card of `generated.sse` and `stored.sse`,
    /// and each seed fixture upserts into a real `SQLiteCardStore` and reads back
    /// — by id and by phrase — from a second store instance over the same file,
    /// with no device-history row an upsert does not earn.
    @Test("The seed and fake fixtures feed the real store across a reopen")
    func seedAndFakeFixturesFeedTheRealStore() async throws {
        let fake = try WireCoding.makeDecoder().decode(
            CardContent.self, from: FixtureLoader.data("fake/make-mountain.json"))
        #expect(fake.source.phrase == "делать из мухи слона",
                "the fake fixture is not the ticket's example card")
        #expect(fake.targets.count == 2, "the fake fixture lost a target language")

        let generatedCard = try #require(completeCard(in: decodeWireEvents("wire/generated.sse")))
        let storedCard = try #require(completeCard(in: decodeWireEvents("wire/stored.sse")))
        #expect(generatedCard.content == fake,
                "generated.sse's card does not equal the fake fixture it documents")
        #expect(storedCard.content == fake,
                "stored.sse's card does not equal the fake fixture it documents")
        #expect(generatedCard.id == storedCard.id,
                "the two fixtures do not pin one card")

        let seeds: [(path: String, id: String)] = [
            ("seed/dirty-laundry.json", "AAAAAAAA-0000-4000-8000-000000000001"),
            ("seed/tighten-screws.json", "AAAAAAAA-0000-4000-8000-000000000002"),
        ]
        for seed in seeds {
            let content = try WireCoding.makeDecoder().decode(
                CardContent.self, from: FixtureLoader.data(seed.path))
            let envelope = CardEnvelope(
                id: UUID(uuidString: seed.id)!,
                revision: 1,
                updatedAt: Date(timeIntervalSince1970: 1_700_000_000),
                provenance: CardProvenance(origin: .seed),
                content: content)

            let container = newScenarioContainer(seed.path)
            defer { try? FileManager.default.removeItem(at: container) }
            let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
            let store = try SQLiteCardStore(databaseURL: databaseURL,
                                            backendKey: sharedFixtureHost)
            try await store.upsert(envelope)

            // The reopen: a second store over the same file reads the snapshot
            // back by id and by the phrase its own content carries.
            let reopened = try SQLiteCardStore(databaseURL: databaseURL,
                                               backendKey: sharedFixtureHost)
            #expect(try await reopened.card(id: envelope.id) == envelope,
                    "\(seed.path): the reopened store lost the seed snapshot")
            #expect(try await reopened.card(phrase: content.source.phrase) == envelope,
                    "\(seed.path): the reopened store cannot find the snapshot by phrase")
            #expect((try await reopened.deviceHistory()).isEmpty,
                    "\(seed.path): an upsert wrote a device-history row")
        }
    }

    // MARK: AC1 — the edit array through the editor's seam

    /// The card the edit vectors open, in the shape the editor's own tests use:
    /// valid, editable, one German and a countable number of English variants.
    private func editVectorCard(revision: Int, englishVariantCount: Int = 1,
                                meaning: String = "The stored meaning.") -> CardEnvelope {
        CardEnvelope(
            id: editVectorCardID,
            revision: revision,
            updatedAt: Date(timeIntervalSince1970: 1_700_000_000 + Double(revision)),
            provenance: CardProvenance(origin: .generated, provider: "fake",
                                       model: "fake-deterministic", promptVersion: "poc-1"),
            content: CardContent(
                source: CardSource(phrase: "делать из мухи слона", language: "ru"),
                meaning: meaning,
                targets: [
                    CardTarget(language: "de",
                               variants: [CardVariant(phrase: "German variant 1",
                                                      register: "neutral",
                                                      closenessNote: "German closeness 1",
                                                      example: "German example 1.")],
                               warnings: []),
                    CardTarget(language: "en",
                               variants: (1...englishVariantCount).map {
                                   CardVariant(phrase: "English variant \($0)",
                                               register: "neutral",
                                               closenessNote: "English closeness \($0)",
                                               example: "English example \($0).")
                               },
                               warnings: []),
                ],
                usageNotes: [],
                origin: CardOrigin(status: "imagery", note: "An origin note.")))
    }

    /// All four rows of `mobile/edit-scenarios.json` through the real client's
    /// own 412 re-read and the real `CardEditorCoordinator`: the successful save
    /// adopts the returned revision, the stale saves conflict with the draft
    /// retained, the re-read's verdict decides what is on review and whether the
    /// conflict may be resubmitted, and the wire carries exactly the requests the
    /// contract describes.
    @Test("Every edit scenario drives the editor seam to its vector")
    func editScenariosDriveTheEditorSeam() async throws {
        let scenarios = try loadEditScenarioVectors()
        #expect(scenarios.map(\.id) == [
            "successful-save",
            "stale-save-reread-succeeded",
            "stale-save-reread-failed",
            "stale-save-structure-changed",
        ], "the edit vectors are not the four rows the contract pins")

        for scenario in scenarios {
            let original = editVectorCard(revision: scenario.baseRevision)
            var edited = original.content
            edited.meaning = "My correction."

            var replies: [(status: Int, headers: [String: String], body: Data)] = [
                (200, ["Content-Type": "application/json",
                       "ETag": "\"\(scenario.baseRevision)\""],
                 try WireCoding.makeEncoder().encode(original)),
            ]
            switch (scenario.putStatus, scenario.currentRevision) {
            case (200, let advanced?):
                // Content distinct from the submitted edit, so "the draft adopts
                // the returned content" cannot pass by the editor never re-seeding.
                let saved = editVectorCard(revision: advanced,
                                           meaning: "Saved elsewhere: \(edited.meaning)")
                replies.append((200, ["Content-Type": "application/json",
                                      "ETag": "\"\(advanced)\""],
                                try WireCoding.makeEncoder().encode(saved)))
            case (412, let current?):
                let reRead = editVectorCard(revision: current,
                                            englishVariantCount: scenario.structureMatches ? 1 : 2,
                                            meaning: "Someone else rewrote it.")
                replies.append((412, ["Content-Type": "application/json"],
                                Data(#"{"code":"stale_revision","message":"stale","retryable":true}"#.utf8)))
                replies.append((200, ["Content-Type": "application/json",
                                      "ETag": "\"\(current)\""],
                                try WireCoding.makeEncoder().encode(reRead)))
            case (412, nil):
                replies.append((412, ["Content-Type": "application/json"],
                                Data(#"{"code":"stale_revision","message":"stale","retryable":true}"#.utf8)))
                replies.append((500, ["Content-Type": "application/json"],
                                Data(#"{"code":"storage_failure","message":"gone","retryable":true}"#.utf8)))
            default:
                Issue.record("scenario \(scenario.id): unhandled putStatus \(scenario.putStatus)")
                continue
            }

            let client = try scriptedClient(plans: replies.map {
                StreamPlan(status: $0.status, headers: $0.headers,
                           chunks: [$0.body], holdTail: false)
            })

            let container = newScenarioContainer("edit-\(scenario.id)")
            defer { try? FileManager.default.removeItem(at: container) }
            let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
            let store = try SQLiteCardStore(databaseURL: databaseURL,
                                            backendKey: sharedFixtureHost)
            let editor = CardEditorCoordinator(client: client, store: store,
                                               onSaved: { _ in })
            defer { editor.cancel() }

            editor.open(cardID: editVectorCardID)
            try await waitUntil("scenario \(scenario.id) to reach editing") {
                editor.state.phase == .editing
            }
            editor.draft = edited
            editor.save()

            switch scenario.putStatus {
            case 200:
                try await waitUntil("scenario \(scenario.id) to save") {
                    editor.state.phase == .saved
                }
                await settle()
                #expect(editor.draft?.meaning == "Saved elsewhere: \(edited.meaning)",
                        "scenario \(scenario.id): the saved card did not re-seed the draft")
                #expect(editor.state.submitRevision == scenario.currentRevision,
                        "scenario \(scenario.id): the revision did not advance")
                #expect(editor.state.persistedForReview == nil,
                        "scenario \(scenario.id): a save left a card on review")
                #expect(try await store.card(id: editVectorCardID)?.revision == scenario.currentRevision,
                        "scenario \(scenario.id): the corrected snapshot did not reach the store")
                #expect((try await store.deviceHistory()).isEmpty,
                        "scenario \(scenario.id): the correction wrote history")
            case 412:
                try await waitUntil("scenario \(scenario.id) to conflict") {
                    editor.state.phase == .conflict
                }
                await settle()
                #expect(editor.draft == edited,
                        "scenario \(scenario.id): the conflict did not keep the draft")
                #expect(editor.structureMatchesPersisted == scenario.structureMatches,
                        "scenario \(scenario.id): the structure verdict is wrong")
                if let current = scenario.currentRevision {
                    #expect(editor.state.persistedForReview?.revision == current,
                            "scenario \(scenario.id): the re-read card is not on review")
                    #expect(editor.state.submitRevision == current,
                            "scenario \(scenario.id): the submission revision did not follow the re-read")
                } else {
                    #expect(editor.state.persistedForReview == nil,
                            "scenario \(scenario.id): a failed re-read put a card on review")
                    #expect(editor.state.submitRevision == scenario.baseRevision,
                            "scenario \(scenario.id): the submission revision moved without a re-read")
                    #expect(editor.canReload,
                            "scenario \(scenario.id): a failed re-read offered no reload")
                }
                #expect(editor.canSubmit == scenario.canResubmit,
                        "scenario \(scenario.id): canSubmit is \(editor.canSubmit), the vector says \(scenario.canResubmit)")
            default:
                break
            }

            // The vector's draft-retention verdict, and the exchange on the wire:
            // one open GET and one PUT, plus the client's one re-read GET on a
            // 412, and nothing else.
            #expect((editor.draft == edited) == scenario.draftRetained,
                    "scenario \(scenario.id): the draft-retention verdict is wrong")
            let methods = ScriptedBackend.requests.map { $0.httpMethod ?? "none" }
            let wantedMethods = scenario.putStatus == 200 ? ["GET", "PUT"] : ["GET", "PUT", "GET"]
            #expect(methods == wantedMethods,
                    "scenario \(scenario.id): the exchange sent \(methods)")
            if let putIndex = methods.firstIndex(of: "PUT") {
                #expect(ScriptedBackend.requests[putIndex].value(forHTTPHeaderField: "If-Match")
                            == "\"\(scenario.baseRevision)\"",
                        "scenario \(scenario.id): the PUT did not carry the base revision")
                let sent = try WireCoding.makeDecoder()
                    .decode(CardContent.self, from: ScriptedBackend.bodies[putIndex])
                #expect(sent == edited, "scenario \(scenario.id): the PUT did not carry the draft")
            }

            SharedScenarioLedger.record(scenario.id)
        }
    }

    // MARK: AC1 — the ledger closes the run

    /// AC1's coverage claim as an assertion: the union of the three mobile
    /// arrays' ids is exactly the set the run exercised. The earlier tests of
    /// this serialized suite record every expected id; the bounded wait only
    /// covers a run in which one of them has not finished yet.
    @Test("Every shared scenario id is exercised by the run")
    func everySharedScenarioIDIsExercised() async throws {
        let normalization = try loadNormalizationVectors()
        let lookup = try loadLookupScenarioVectors()
        let edit = try loadEditScenarioVectors()
        let expected = Set(normalization.map(\.id) + lookup.map(\.id) + edit.map(\.id))
        #expect(expected.count == normalization.count + lookup.count + edit.count,
                "the three arrays do not carry distinct ids")

        try await waitUntil("the ledger to hold every shared scenario id",
                            iterations: 20_000) {
            expected.isSubset(of: SharedScenarioLedger.all)
        }
        let exercised = SharedScenarioLedger.all
        #expect(expected.isSubset(of: exercised),
                "these shared scenario ids were never exercised: \(expected.subtracting(exercised).sorted())")
        #expect(exercised.isSubset(of: expected),
                "the ledger holds ids no fixture array carries: \(exercised.subtracting(expected).sorted())")
    }
}