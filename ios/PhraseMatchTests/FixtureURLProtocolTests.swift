import Foundation
import PhraseMatchCore
import SwiftUI
import Testing

@testable import PhraseMatch

// MARK: - Test support

/// The card the `generated` fixture completes with, which is also the only card id the fixture
/// transport answers for. `cardReadServesFixturesOwnBytes` checks it against the fixture rather
/// than trusting the literal.
private let fixtureCardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!

/// A host no resolver can answer for: `invalid` is reserved and never resolves. Every reply these
/// tests receive therefore proves the fixture transport answered, because a request that really
/// left the process could only have come back as `.unreachable` (AC3).
private let fixtureHost = "https://fixture.invalid"

/// The card path the client builds, and the transport records, for one id.
private func cardPath(_ id: UUID) -> String {
    "/api/v1/cards/\(id.uuidString.lowercased())"
}

/// The durable job's id: the `jobId` of `mvp/job-submit.json`, read from the shared fixture
/// rather than restated, the way `fixtureCard()` reads the published card. Internal, because
/// the other suites that run on the job routes (streaming, contract, share) trace the same
/// events path and share this one reader instead of restating the id.
func fixtureJobID() throws -> UUID {
    struct Submission: Decodable { let jobId: UUID }
    return try WireCoding.makeDecoder()
        .decode(Submission.self, from: FixtureLoader.data("mvp/job-submit.json")).jobId
}

/// The job events path the client builds, and the transport records, for one id and an optional
/// deployment prefix. Internal for the same reason as ``fixtureJobID()``.
func jobEventsPath(_ id: UUID, prefix: String = "") -> String {
    "\(prefix)/api/v1/lookup-jobs/\(id.uuidString.lowercased())/events"
}

/// The job submit's trace line, the route every lookup now opens with (ticket #359).
let jobSubmitTraceLine = "request POST /api/v1/lookup-jobs"

/// One test's fixture transport: the session configuration the app itself builds a fixture launch
/// on, plus a client aimed at a base URL no resolver can answer for.
///
/// Installing here is what a UI-test launch does at startup through `UITestConfiguration`; a test
/// installs directly because it wants the transport rather than a launched process. `baseURL` is the
/// whole setting a device gets, so a test can aim a fixture run at a backend behind a path prefix the
/// way the Settings override does.
///
/// The wait is the GH-73 cooperation with the suites that share this transport's process state:
/// the streaming and offline suites hold `FixtureTransportLease` while their tests run, and this
/// helper waits the lease out before it installs, so neither suite resets the other's fixture,
/// gates or trace mid-run.
@MainActor
private func fixtureTransport(fixture name: String = "generated",
                              offline: Bool = false,
                              baseURL: String = fixtureHost,
                              lookupTransport: LookupTransport = .jobs,
                              deviceToken: @escaping DeviceTokenProvider = DeviceToken.ephemeral)
    async throws -> FixtureTransport {
    await FixtureTransportLease.waitUntilFree()
    try FixtureURLProtocol.install(fixture: name, offline: offline)
    let session = URLSession(configuration: BackendSession.fixtureSessionConfiguration())
    let client = try PhraseMatchClient(
        configuration: ClientConfiguration(baseURLString: baseURL,
                                           policy: .mobile,
                                           lookupDeadline: 30,
                                           requestDeadline: 10),
        session: session,
        lookupTransport: lookupTransport,
        deviceToken: deviceToken)
    return FixtureTransport(session: session, client: client)
}

private struct FixtureTransport {
    let session: URLSession
    let client: PhraseMatchClient
}

/// Thread-safe collection of what one lookup stream produced: its events in order, its failure if
/// it had one, and whether it has stopped.
private final class EventCollector: @unchecked Sendable {
    private let lock = NSLock()
    private var events: [ServerEvent] = []
    private var failure: (any Error)?
    private var stopped = false

    func append(_ event: ServerEvent) {
        lock.lock(); events.append(event); lock.unlock()
    }

    func fail(_ error: any Error) {
        lock.lock(); failure = error; stopped = true; lock.unlock()
    }

    func finish() {
        lock.lock(); stopped = true; lock.unlock()
    }

    var all: [ServerEvent] {
        lock.lock(); defer { lock.unlock() }; return events
    }

    var lastFailure: (any Error)? {
        lock.lock(); defer { lock.unlock() }; return failure
    }

    var isStopped: Bool {
        lock.lock(); defer { lock.unlock() }; return stopped
    }
}

/// Consume `stream` in the background, so the test releases the stages in the order it wants
/// rather than the order the bytes happen to arrive in.
@MainActor
private func consume(_ stream: LookupStream) -> (Task<Void, Never>, EventCollector) {
    let events = EventCollector()
    let task = Task {
        do {
            for try await event in stream { events.append(event) }
        } catch {
            events.fail(error)
        }
        events.finish()
    }
    return (task, events)
}

/// Stop a consumer and let it finish, so no test leaves a lookup in flight. Cancelling first is
/// also what bounds every wait in this suite: a stream that never delivers ends quietly here
/// instead of leaving the test suspended.
@MainActor
private func stop(_ task: Task<Void, Never>) async {
    task.cancel()
    await task.value
}

/// Run the main actor until `condition` holds, by yielding rather than sleeping a fixed time, and
/// report whether it ever did within the bounded budget. The round count is generous because the
/// run's other main-actor suites share this thread: the bound is there to fail a wait whose thing
/// never arrives, not to measure one that is queued behind them — the pattern
/// `HistoryCoordinatorTests` states. A condition that lands between the last round and the report
/// is still a success, so the condition is checked once more before the timeout is recorded.
@MainActor
private func waitUntil(_ what: String, iterations: Int = 3000,
                       _ condition: @MainActor @escaping () async -> Bool) async -> Bool {
    for round in 0..<iterations {
        if await condition() { return true }
        await Task.yield()
        if round % 16 == 15 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
    if await condition() { return true }
    Issue.record("timed out waiting for \(what)")
    return false
}

/// Let everything already queued run, so a frame the transport handed over behind the current turn
/// has landed on the collector before the test reads how many arrived.
@MainActor
private func settle(rounds: Int = 24) async {
    for round in 0..<rounds {
        await Task.yield()
        if round % 4 == 3 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
}

/// How many events arrived once everything already queued has run, which is how "nothing more came"
/// is asserted: the deterministic half of the same check is the trace, which records a delivery the
/// moment the transport performs it.
@MainActor
private func settledCount(_ events: EventCollector) async -> Int {
    await settle()
    return events.all.count
}

/// The contract events of a stream fixture, decoded by the production parser: the same
/// `ServerEvent` values the transport's frames have to produce, read from the shared fixture rather
/// than restated in the test. Unknown events are dropped, as the client drops them.
private func fixtureEvents(_ name: String) throws -> [ServerEvent] {
    var parser = SSEParser()
    let frames = parser.feed(Array(try FixtureLoader.data("wire/\(name).sse")))
    parser.finish()
    var events: [ServerEvent] = []
    for frame in frames {
        let event = try ServerEvent(frame: frame)
        if case .unknown = event { continue }
        events.append(event)
    }
    return events
}

/// The card the generated fixture's `complete` frame carries.
private func fixtureCard() throws -> CardEnvelope {
    for event in try fixtureEvents("generated") {
        if case .complete(let complete) = event { return complete.card }
    }
    throw MissingEvent(fixture: "generated", name: "complete")
}

private struct MissingEvent: Error, CustomStringConvertible {
    let fixture: String
    let name: String
    var description: String { "wire/\(fixture).sse carries no \(name) event" }
}

/// Whether an event is the provisional preview.
private func isPreview(_ event: ServerEvent?) -> Bool {
    guard case .preview = event else { return false }
    return true
}

/// A defaults suite and container of its own, so nothing here reads or writes the app's own
/// settings or database.
private func testStorage(_ label: String) -> StorageLocations {
    StorageLocations(
        defaults: UserDefaults(
            suiteName: "dev.phrasematch.unittest.fixture.\(label).\(UUID().uuidString)")!,
        containerURL: FileManager.default.temporaryDirectory
            .appending(path: "phrasematch-fixture-tests-\(label)-\(UUID().uuidString)"),
        isSharedAcrossProcesses: true)
}

/// The reflected view tree, with reflection's own quote escapes resolved back to the characters the
/// view shows — the way `CardPresentationTests` reads a view's content.
@MainActor
private func rendered(_ view: some View) -> String {
    String(describing: view.body)
        .replacingOccurrences(of: "\\'", with: "'")
        .replacingOccurrences(of: "\\\"", with: "\"")
}

/// The typed HTTP failure a call reports, asserting that it is one.
private func httpFailure(_ error: any Error) -> (status: Int, code: String?) {
    guard case let .http(status, envelope) = error as? PhraseMatchClientError else {
        Issue.record("expected a typed HTTP failure, got \(String(describing: error))")
        return (0, nil)
    }
    return (status, envelope?.code)
}

/// One hand-built request through the fixture session, refused with a status and a contract code.
///
/// The requests are hand-built precisely because they are the ones `PhraseMatchClient` does not
/// send — a missing header, an unmodelled method — which is what shows the transport's header and
/// route checks bite rather than everything simply being accepted.
@MainActor
private func expectRefusal(_ session: URLSession, method: String, path: String,
                           status: Int, code: String, accept: String? = nil,
                           contentType: String? = nil, ifMatch: String? = nil,
                           authorization: String? = nil, idempotencyKey: String? = nil)
    async throws {
    var request = URLRequest(url: try #require(URL(string: "\(fixtureHost)\(path)")))
    request.httpMethod = method
    if let accept { request.setValue(accept, forHTTPHeaderField: "Accept") }
    if let contentType { request.setValue(contentType, forHTTPHeaderField: "Content-Type") }
    if let ifMatch { request.setValue(ifMatch, forHTTPHeaderField: "If-Match") }
    if let authorization { request.setValue(authorization, forHTTPHeaderField: "Authorization") }
    if let idempotencyKey { request.setValue(idempotencyKey, forHTTPHeaderField: "Idempotency-Key") }

    let (body, response) = try await session.data(for: request)
    let http = try #require(response as? HTTPURLResponse)
    #expect(http.statusCode == status,
            "\(method) \(path) must be refused with \(status), got \(http.statusCode)")
    let envelope = try? WireCoding.makeDecoder().decode(ErrorEnvelope.self, from: body)
    #expect(envelope?.code == code,
            "\(method) \(path) must carry the \(code) envelope, got \(String(describing: envelope?.code))")
}

// MARK: - The suite

/// The Debug fixture transport, checked through the production client and parser rather than against
/// a description of itself.
///
/// Each case installs one fixture, releases the stages the way a UI test will — one gate at a time —
/// and asserts against the transport's own trace, which records every request, every status and
/// every frame it handed over. That is what turns "only the expected routes were touched", "nothing
/// arrived after that cancel", and "the preview stayed behind its own gate" into statements a test
/// can check instead of infer.
///
/// The suite runs serialized: the installed fixture, the two gates and the trace are process state,
/// shared with the transport's own queue, because a launched app has exactly one of each.
///
/// Every client here points at `fixture.invalid`, a host no resolver can answer for, so a 200 or a
/// 404 proves the fixture transport answered where an accidental network fallback would have
/// reported `.unreachable` (AC3). A Release simulator build carries none of this seam — not the
/// launch hooks, not the fixture-reading code, and not the fixture bytes the project's Debug-only
/// copy phase installs — which is verified by building Release (AC4) rather than by a case running
/// in Debug.
@MainActor
@Suite("FixtureURLProtocol", .serialized)
struct FixtureURLProtocolTests {
    // MARK: AC1 and AC2: the gates, through the real client

    /// The stream opens as soon as the submit is accepted: `accepted` arrives with neither gate
    /// released, `preview` only after `releasePreview`, and the terminal frame only after
    /// `releaseTerminal` — and each reaches the test as a decoded contract event, which is the
    /// production `SSEParser` and `ServerEvent` doing the work rather than the transport describing
    /// its own frames (AC1). The lookup runs on the job routes (ticket #359): the trace opens with
    /// the submit and the events attach, and the job fixture's `progress` frames — unknown events
    /// the client drops — leave with the frames their position releases them with.
    @Test("Accepted arrives at once and each gated frame decodes after its own release")
    func gatedFramesDecodeThroughTheProductionClient() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())
        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }

        // Both conditions together: the trace's `progress` line is recorded on the transport's
        // own drain, which runs ahead of the client's decode — waiting on the event count alone
        // could read the trace before that line lands.
        #expect(await waitUntil("the accepted event and the frames before the preview") {
            events.all.count == 1 && FixtureURLProtocol.trace.count == 6
        })
        guard case .accepted = try #require(events.all.first) else {
            Issue.record("expected accepted first, got \(events.all)")
            return
        }
        // Nothing else could have been written: both gates are still closed.
        #expect(FixtureURLProtocol.trace
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress"],
                "the stream must stop after the frames before the preview until a gate is released")

        FixtureURLProtocol.releasePreview()
        #expect(await waitUntil("the preview frame") { events.all.count == 2 })
        guard case .preview(let preview) = try #require(events.all.dropFirst().first) else {
            Issue.record("expected a preview, got \(events.all)")
            return
        }
        #expect(preview.language == "de")
        #expect(preview.variant.phrase == "aus einer Mücke einen Elefanten machen")

        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the terminal event") { events.isStopped })
        #expect(events.lastFailure == nil,
                "a released stream must end without a failure, got \(String(describing: events.lastFailure))")
        let delivered = events.all
        #expect(delivered.count == 3)
        guard case .complete(let complete) = try #require(delivered.last) else {
            Issue.record("expected a complete event, got \(delivered)")
            return
        }
        #expect(complete.servedFrom == .generated)
        let published = try fixtureCard()
        #expect(complete.card == published)
        #expect(FixtureURLProtocol.trace
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver preview",
                    "deliver progress", "deliver progress", "deliver progress",
                    "deliver complete"])

        await stop(consumer)
    }

    /// AC2 in the direction that matters most: the two gates are two controls. Opening the terminal
    /// gate neither releases the preview nor lets the terminal frame overtake it — the client ends a
    /// lookup at its terminal event, so a `complete` that arrived first would silently discard the
    /// preview. Opening the preview gate afterwards lets both through, in the fixture's own order.
    @Test("Each gate releases only its own frame, and no frame overtakes the one before it")
    func gatesAreIndependentAndFramesStayInOrder() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())
        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }

        #expect(await waitUntil("the accepted event and the frames before the preview") {
            events.all.count == 1 && FixtureURLProtocol.trace.count == 6
        })

        FixtureURLProtocol.releaseTerminal()
        #expect(FixtureURLProtocol.trace
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress"],
                "releasing the terminal gate must not deliver the preview frame")
        #expect(await settledCount(events) == 1, "nothing may arrive before the preview gate opens")
        #expect(events.lastFailure == nil)

        FixtureURLProtocol.releasePreview()
        #expect(await waitUntil("both remaining frames") { events.isStopped })
        let delivered = events.all
        #expect(delivered.count == 3)
        #expect(isPreview(delivered.dropFirst().first),
                "the preview must still come before the terminal event, got \(delivered)")
        #expect(events.lastFailure == nil,
                "a stream released in both gates must end without a failure, got \(String(describing: events.lastFailure))")
        #expect(FixtureURLProtocol.trace
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver preview",
                    "deliver progress", "deliver progress", "deliver progress",
                    "deliver complete"])

        await stop(consumer)
    }

    /// AC2's race, made deterministic: the release that lands *during* a frame write.
    ///
    /// A one-shot write pause holds the drain after its headers are out and before its first
    /// `didLoad`, so `releasePreview` arrives while the writer is busy and has already chosen the
    /// frames it is about to write, and the `pause accepted` line it records proves the writer is
    /// parked there. The writer then has to notice the opened gate itself — or queue the drain that
    /// does — because this test releases the preview exactly once. A release consumed by a busy
    /// writer that never looked again is the lost release this case is written against.
    @Test("A preview released during a frame write is delivered by that one release")
    func previewReleasedDuringAWriteIsDelivered() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }
        let resumeWrite = FixtureURLProtocol.armWritePause()
        defer { resumeWrite() }

        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }

        // Headers first, then the parked write: the stream is open, the drain has chosen its frame,
        // and nothing has been handed over yet. The `pause accepted` line is the drain's own proof
        // that it reached the pause, so this test never has to infer it from a delay.
        let heldTrace = [jobSubmitTraceLine, "respond 201",
                         "request GET \(jobEventsPath(try fixtureJobID()))",
                         "respond 200", "pause accepted"]
        let writeIsHeld = await waitUntil("the stream headers with the accepted write held") {
            FixtureURLProtocol.trace == heldTrace
        }
        #expect(writeIsHeld,
                "the headers must be published, and the chosen frame's write held, before any frame goes out")
        #expect(events.all.isEmpty, "no frame may arrive while its write is held")

        FixtureURLProtocol.releasePreview()
        await settle()
        #expect(events.all.isEmpty, "the preview cannot overtake a write that is still held")
        #expect(FixtureURLProtocol.trace == heldTrace,
                "a release must not write a frame from its own thread, got \(FixtureURLProtocol.trace)")

        resumeWrite()
        #expect(await waitUntil("accepted then preview from the one release") { events.all.count == 2 })
        #expect(isPreview(events.all.last),
                "the preview must arrive from the single release, got \(events.all)")
        #expect(FixtureURLProtocol.trace
                == heldTrace + ["deliver accepted", "deliver progress", "deliver preview"],
                "the preview must follow the headers and the accepted frame, in fixture order")

        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the terminal event") { events.isStopped })
        #expect(events.lastFailure == nil,
                "a released stream must end without a failure, got \(String(describing: events.lastFailure))")
        #expect(events.all.count == 3)
        #expect(FixtureURLProtocol.trace.last == "deliver complete",
                "the terminal frame must go out once its own gate opens, got \(FixtureURLProtocol.trace)")

        await stop(consumer)
    }

    /// A stored hit has no preview to hold, so its terminal gate is the only control it needs: the
    /// gates come from the job fixture's own frames rather than from a table the transport keeps
    /// beside them. Releasing a gate with no frame behind it delivers nothing.
    @Test("A stored hit needs only the terminal release because its fixture has no preview")
    func storedHitNeedsOnlyTheTerminalGate() async throws {
        let transport = try await fixtureTransport(fixture: "stored")
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())
        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }

        #expect(await waitUntil("the frames before the terminal one") {
            events.all.count == 1 && FixtureURLProtocol.trace.count == 6
        })
        FixtureURLProtocol.releasePreview()
        #expect(await settledCount(events) == 1, "job-stored.sse has no preview frame to deliver")
        #expect(FixtureURLProtocol.trace
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress"])

        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the terminal event") { events.isStopped })
        let delivered = events.all
        #expect(delivered.count == 2)
        guard case .complete(let complete) = try #require(delivered.last) else {
            Issue.record("expected a complete event, got \(delivered)")
            return
        }
        #expect(complete.servedFrom == .stored)
        #expect(events.lastFailure == nil)
        let submitFixture = try FixtureLoader.data("mvp/job-submit.json")
        let storedFixture = try FixtureLoader.data("mvp/job-stored.sse")
        #expect(FixtureURLProtocol.servedBytes == submitFixture + storedFixture)

        await stop(consumer)
    }

    /// A terminal `lookup_error` is a terminal frame too: it waits behind the same gate and arrives
    /// typed, so a miss the fake provider cannot serve is as releasable as a success.
    @Test("A lookup_error is held by the terminal gate and arrives typed")
    func lookupErrorIsHeldByTheTerminalGate() async throws {
        let transport = try await fixtureTransport(fixture: "error")
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())
        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }

        #expect(await waitUntil("the accepted event and the frame before the terminal one") {
            events.all.count == 1 && FixtureURLProtocol.trace.count == 6
        })
        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the lookup_error event") { events.isStopped })
        #expect(events.all.count == 2)
        guard case .lookupError(let envelope) = try #require(events.all.last) else {
            Issue.record("expected a lookup_error event, got \(events.all)")
            return
        }
        #expect(envelope.code == "unsupported_phrase")
        #expect(!envelope.retryable)
        #expect(events.lastFailure == nil)
        #expect(FixtureURLProtocol.trace
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver lookup_error"])

        await stop(consumer)
    }

    // MARK: AC1 against the shared fixtures: the bytes are the contract's

    /// Everything the transport wrote for the stream is the shared fixtures, byte for byte — the
    /// submit document first, then the job's event stream with its header comments, key order,
    /// multibyte text and every frame's terminating blank line included. A transport that
    /// re-encoded frames, dropped the file's comments, or rebuilt the framing fails here instead
    /// of agreeing with itself.
    @Test("The lookup stream replays the shared fixture byte for byte")
    func lookupStreamReplaysFixtureBytes() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }
        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }

        #expect(await waitUntil("the accepted event") { events.all.count == 1 })
        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the whole stream") { events.isStopped })

        let submitFixture = try FixtureLoader.data("mvp/job-submit.json")
        let streamFixture = try FixtureLoader.data("mvp/job-generated.sse")
        #expect(FixtureURLProtocol.servedBytes == submitFixture + streamFixture,
                "the transport must write the fixture files, not a rendering of them")

        await stop(consumer)
    }

    /// The card routes serve the fixture's own card: the body is a literal byte slice of the fixture
    /// file, the card it decodes to is the one the `complete` frame carries, and the ETag is the
    /// strong validator for that revision — the value `If-Match` has to echo.
    @Test("The card read serves the fixture's own bytes, card and strong ETag")
    func cardReadServesFixturesOwnBytes() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }

        let fetched = try await transport.client.fetchCard(id: fixtureCardID)
        let generated = try FixtureLoader.data("wire/generated.sse")
        #expect(generated.range(of: FixtureURLProtocol.servedBytes) != nil,
                "the card body must be bytes taken from the fixture, not re-encoded ones")
        let published = try fixtureCard()
        #expect(fetched.card == published)
        #expect(fetched.card.id == fixtureCardID, "the fixture's own card id is the one it answers for")
        #expect(fetched.etag == "\"1\"", "a strong ETag carries the revision, quotes included")
        #expect(FixtureURLProtocol.trace == ["request GET \(cardPath(fixtureCardID))", "respond 200"])
    }

    /// History serves the shared page fixture unchanged, and records the paged route the client
    /// actually sent. The page names the same card the stream completes with, so a UI test walks from
    /// history to that card without a second fixture.
    @Test("History serves the shared page fixture unchanged and records its cursor route")
    func historyServesSharedPageFixture() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }

        let first = try await transport.client.fetchHistory()
        let pageFixture = try FixtureLoader.data("wire/history-page.json")
        #expect(FixtureURLProtocol.servedBytes == pageFixture)
        #expect(first.items.count == 2)
        #expect(first.items.map(\.cardId) == [fixtureCardID, fixtureCardID])
        #expect(first.nextBefore == "9007199254740993")

        let next = try await transport.client.fetchHistory(before: "9007199254740993")
        #expect(next == first, "one page fixture answers a cursor request with the page it has")
        #expect(FixtureURLProtocol.trace
                == ["request GET /api/v1/history?limit=20", "respond 200",
                    "request GET /api/v1/history?limit=20&before=9007199254740993", "respond 200"])
    }

    // MARK: Expected routes, header acceptance, and the conditional save

    /// All the device routes in one trace, on the headers the production client really sends: the
    /// lookup's job submit and events attach first (ticket #359), then the card, history and save
    /// routes. A save whose `If-Match` matches the current validator stores what was submitted at
    /// the next revision and becomes the card the next read returns; a save whose validator is
    /// stale is a `412` the client answers by re-reading the card. The trace is the whole exchange
    /// in order, including that the refused save stored nothing.
    @Test("Every modelled route answers the client's own request, and a stale save is refused")
    func expectedRoutesHeadersAndConditionalSave() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())

        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }
        #expect(await waitUntil("the accepted event") { events.all.count == 1 })
        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the whole stream") { events.isStopped })
        await stop(consumer)

        let current = try await transport.client.fetchCard(id: fixtureCardID)
        #expect(current.etag == "\"1\"")

        let page = try await transport.client.fetchHistory()
        #expect(page.items.count == 2)

        var edited = current.card.content
        edited.meaning = "Saved through the fixture transport, not through a network."
        let saved = try await transport.client.saveCard(id: fixtureCardID,
                                                        revision: current.card.revision,
                                                        content: edited)
        #expect(saved.card.revision == 2, "a save that matches the validator moves to the next revision")
        #expect(saved.card.content.meaning == edited.meaning,
                "the saved card carries the content that was submitted")
        #expect(saved.etag == "\"2\"")
        #expect(WireDate.format(saved.card.updatedAt).hasPrefix("2026-12-11T10:05:00"),
                "a fixture has no clock, so a save keeps the instant the fixture published")

        // The same revision again: the card moved, so this validator is stale and the client re-reads
        // the card it is now looking at (plan §5.5).
        do {
            _ = try await transport.client.saveCard(id: fixtureCardID,
                                                    revision: current.card.revision,
                                                    content: edited)
            Issue.record("a save with a superseded validator must conflict")
        } catch {
            guard case .conflict(let latest) = error as? PhraseMatchClientError else {
                Issue.record("expected a conflict, got \(String(describing: error))")
                return
            }
            #expect(latest?.revision == 2, "the conflict carries the card as the transport now stores it")
        }

        let card = cardPath(fixtureCardID)
        #expect(FixtureURLProtocol.trace
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver preview",
                    "deliver progress", "deliver progress", "deliver progress",
                    "deliver complete",
                    "request GET \(card)", "respond 200",
                    "request GET /api/v1/history?limit=20", "respond 200",
                    "request PUT \(card)", "respond 200",
                    "request PUT \(card)", "respond 412 stale_revision",
                    "request GET \(card)", "respond 200"],
                "the requests the transport accepted must be exactly the ones the client sent")
    }

    /// A backend behind a deployment prefix is the supported shape — `ClientConfiguration` appends
    /// the contract paths to the base URL's own path — so the fixture transport has to answer every
    /// route with the prefix still in front of them, the job submit and events attach included
    /// (ticket #359). Answering only the unprefixed ones is how a fixture launch gets a history
    /// list it cannot open: the client keeps `/pilot-a` on every route, and a card route that
    /// requires the path to *start* with the contract's own is a `404` beside a history page that
    /// loaded.
    @Test("A backend URL with a path prefix reaches every fixture route")
    func prefixedBackendReachesEveryFixtureRoute() async throws {
        defer { FixtureURLProtocol.reset() }
        let prefix = "/pilot-a"
        let prefixedHost = "\(fixtureHost)\(prefix)"
        let transport = try await fixtureTransport(baseURL: prefixedHost)
        let eventsPath = jobEventsPath(try fixtureJobID(), prefix: prefix)

        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }
        #expect(await waitUntil("the accepted event") { events.all.count == 1 })
        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the whole stream") { events.isStopped })
        await stop(consumer)

        let card = prefix + cardPath(fixtureCardID)
        let fetched = try await transport.client.fetchCard(id: fixtureCardID)
        #expect(fetched.etag == "\"1\"")

        let page = try await transport.client.fetchHistory()
        #expect(page.items.count == 2, "the same page fixture answers a prefixed history read")

        var edited = fetched.card.content
        edited.meaning = "Saved through a prefixed fixture backend."
        let saved = try await transport.client.saveCard(id: fixtureCardID,
                                                       revision: fetched.card.revision,
                                                       content: edited)
        #expect(saved.etag == "\"2\"", "a prefixed save is the same conditional save as any other")
        let reopened = try await transport.client.fetchCard(id: fixtureCardID)
        #expect(reopened.card.revision == 2)
        #expect(reopened.card.content.meaning == edited.meaning)

        #expect(FixtureURLProtocol.trace
                == ["request POST \(prefix)/api/v1/lookup-jobs", "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver preview",
                    "deliver progress", "deliver progress", "deliver progress",
                    "deliver complete",
                    "request GET \(card)", "respond 200",
                    "request GET /pilot-a/api/v1/history?limit=20", "respond 200",
                    "request PUT \(card)", "respond 200",
                    "request GET \(card)", "respond 200"],
                "the launch's own prefix must stay on every route the fixture answers")
    }

    // MARK: The durable job routes (GH-284)

    /// AC1: the job routes refuse bad requests in the process with the contract's own codes, and
    /// take only the well-formed ones. The hand-built requests are the shapes the production
    /// `.jobs` client does not send — a non-JSON content type, a missing or empty
    /// `Idempotency-Key`, a missing `Authorization` — which is what shows the checks bite rather
    /// than the routes accepting everything. The well-formed submit is the control: it is the one
    /// request that is served, with the shared `job-submit.json`, and its token is the owner the
    /// events route then enforces — which is what makes the 403 below a statement about the
    /// token, not about the route.
    @Test("The fixture transport refuses bad job requests with the contract's codes")
    func fixtureRefusesBadJobRequests() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }
        let jobID = try fixtureJobID()
        let submitPath = "/api/v1/lookup-jobs"
        let eventsPath = jobEventsPath(jobID)

        // The submit, in the contract's own refusal order: body, key, then token.
        try await expectRefusal(transport.session, method: "POST", path: submitPath,
                                status: 415, code: "unsupported_media_type",
                                accept: "application/json", contentType: "text/plain",
                                authorization: "Bearer device-token", idempotencyKey: "key-1")
        try await expectRefusal(transport.session, method: "POST", path: submitPath,
                                status: 400, code: "missing_idempotency_key",
                                accept: "application/json", contentType: "application/json",
                                authorization: "Bearer device-token")
        // An empty key is the missing key: the contract asks for a non-empty one.
        try await expectRefusal(transport.session, method: "POST", path: submitPath,
                                status: 400, code: "missing_idempotency_key",
                                accept: "application/json", contentType: "application/json",
                                authorization: "Bearer device-token", idempotencyKey: "")
        try await expectRefusal(transport.session, method: "POST", path: submitPath,
                                status: 401, code: "job_unauthorized",
                                accept: "application/json", contentType: "application/json",
                                idempotencyKey: "key-1")

        // The control: the well-formed submit is the one request that is served, with the shared
        // submit document, and it fixes `device-token` as this install's job owner.
        var submit = URLRequest(url: try #require(URL(string: "\(fixtureHost)\(submitPath)")))
        submit.httpMethod = "POST"
        submit.setValue("application/json", forHTTPHeaderField: "Content-Type")
        submit.setValue("application/json", forHTTPHeaderField: "Accept")
        submit.setValue("Bearer device-token", forHTTPHeaderField: "Authorization")
        submit.setValue("key-1", forHTTPHeaderField: "Idempotency-Key")
        let (body, response) = try await transport.session.data(for: submit)
        let http = try #require(response as? HTTPURLResponse)
        #expect(http.statusCode == 201,
                "a well-formed submit must be answered with 201, got \(http.statusCode)")
        let submitFixture = try FixtureLoader.data("mvp/job-submit.json")
        #expect(body == submitFixture,
                "the submit must serve the shared job-submit.json unchanged")

        // The events read: a missing token is the 401, and a token other than the submit's is
        // the 403 the contract's one-owner rule names.
        try await expectRefusal(transport.session, method: "GET", path: eventsPath,
                                status: 401, code: "job_unauthorized",
                                accept: "text/event-stream")
        try await expectRefusal(transport.session, method: "GET", path: eventsPath,
                                status: 403, code: "job_forbidden",
                                accept: "text/event-stream",
                                authorization: "Bearer some-other-token")

        #expect(FixtureURLProtocol.trace
                == ["request POST \(submitPath)", "respond 415 unsupported_media_type",
                    "request POST \(submitPath)", "respond 400 missing_idempotency_key",
                    "request POST \(submitPath)", "respond 400 missing_idempotency_key",
                    "request POST \(submitPath)", "respond 401 job_unauthorized",
                    "request POST \(submitPath)", "respond 201",
                    "request GET \(eventsPath)", "respond 401 job_unauthorized",
                    "request GET \(eventsPath)", "respond 403 job_forbidden"],
                "one request and one answer each: nothing was retried, forwarded, or sent out")
    }

    /// The `.jobs` transport end to end through the production client: one lookup submits,
    /// attaches to the job the submit named, and the job fixture's frames arrive under the
    /// ticket's gating — every frame before the `preview` at once, the `preview` after
    /// ``FixtureURLProtocol/releasePreview()``, and the rest, the job's later `progress` frames
    /// and its terminal frame, after ``FixtureURLProtocol/releaseTerminal()``. The client drops
    /// `progress` frames as unknown events, so what the consumer sees is `accepted`, then the
    /// provisional preview, then `complete` — the ticket's example "preview released, then
    /// terminal released → provisional, then complete".
    @Test("A .jobs lookup submits, attaches, and gates the job's frames by position")
    func jobLookupSubmitsAttachesAndGatesFrames() async throws {
        let transport = try await fixtureTransport(lookupTransport: .jobs,
                                                   deviceToken: { "unit-test-device-token" })
        defer { FixtureURLProtocol.reset() }
        let jobID = try fixtureJobID()
        let submitPath = "/api/v1/lookup-jobs"
        let eventsPath = jobEventsPath(jobID)

        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }

        #expect(await waitUntil("the submit, the attach, and the frames before the preview") {
            events.all.count == 1 && FixtureURLProtocol.trace.count == 6
        })
        guard case .accepted = try #require(events.all.first) else {
            Issue.record("expected accepted first, got \(events.all)")
            return
        }
        #expect(FixtureURLProtocol.trace
                == ["request POST \(submitPath)", "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress"],
                "the stream must stop after the frames before the preview until a gate is released")
        #expect(await settledCount(events) == 1,
                "nothing may arrive past the preview gate before it opens")

        FixtureURLProtocol.releasePreview()
        #expect(await waitUntil("the preview event") { events.all.count == 2 })
        guard case .preview(let preview) = try #require(events.all.dropFirst().first) else {
            Issue.record("expected a preview, got \(events.all)")
            return
        }
        #expect(preview.language == "de")
        #expect(preview.variant.phrase == "aus einer Mücke einen Elefanten machen")
        #expect(events.lastFailure == nil)

        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the terminal event") { events.isStopped })
        #expect(events.lastFailure == nil,
                "a released job stream must end without a failure, got \(String(describing: events.lastFailure))")
        let delivered = events.all
        #expect(delivered.count == 3)
        guard case .complete(let complete) = try #require(delivered.last) else {
            Issue.record("expected a complete event, got \(delivered)")
            return
        }
        #expect(complete.servedFrom == .generated)

        #expect(FixtureURLProtocol.trace
                == ["request POST \(submitPath)", "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver preview",
                    "deliver progress", "deliver progress", "deliver progress",
                    "deliver complete"],
                "the job's later progress frames must wait behind the terminal gate")

        // Everything the transport served is the shared fixtures themselves: the submit document
        // first, then the job's stream, byte for byte.
        let submitFixture = try FixtureLoader.data("mvp/job-submit.json")
        let jobFixture = try FixtureLoader.data("mvp/job-generated.sse")
        #expect(FixtureURLProtocol.servedBytes == submitFixture + jobFixture,
                "the transport must serve the fixture files, not a rendering of them")

        await stop(consumer)
    }

    /// A job stream with no `preview` — a stored hit — gates its terminal frame alone: every
    /// frame before `complete` goes at once, and `complete` waits for
    /// ``FixtureURLProtocol/releaseTerminal()``.
    @Test("A .jobs stored hit holds only its terminal frame behind a gate")
    func storedJobLookupNeedsOnlyTheTerminalGate() async throws {
        let transport = try await fixtureTransport(fixture: "stored", lookupTransport: .jobs)
        defer { FixtureURLProtocol.reset() }
        let jobID = try fixtureJobID()
        let submitPath = "/api/v1/lookup-jobs"
        let eventsPath = jobEventsPath(jobID)

        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }

        #expect(await waitUntil("the frames before the terminal one") {
            events.all.count == 1 && FixtureURLProtocol.trace.count == 6
        })
        #expect(await settledCount(events) == 1,
                "nothing may arrive past the terminal gate before it opens")
        #expect(FixtureURLProtocol.trace
                == ["request POST \(submitPath)", "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress"])

        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the terminal event") { events.isStopped })
        #expect(events.lastFailure == nil,
                "a released job stream must end without a failure, got \(String(describing: events.lastFailure))")
        let delivered = events.all
        #expect(delivered.count == 2)
        guard case .complete(let complete) = try #require(delivered.last) else {
            Issue.record("expected a complete event, got \(delivered)")
            return
        }
        #expect(complete.servedFrom == .stored)
        #expect(FixtureURLProtocol.trace.last == "deliver complete")

        await stop(consumer)
    }

    /// AC2: a pilot-prefixed base URL is the supported deployment shape — the client keeps the
    /// prefix on every route — so a `.jobs` client must reach both job routes with the prefix in
    /// front of them. The trace records the full percent-encoded path, so the prefixed lines are
    /// the proof that the client really went through both routes under the prefix rather than
    /// the fixture answering unprefixed paths on its behalf.
    @Test("A .jobs client behind a deployment prefix reaches both job routes")
    func prefixedBackendReachesTheJobRoutes() async throws {
        defer { FixtureURLProtocol.reset() }
        let prefix = "/pilot-a"
        let transport = try await fixtureTransport(baseURL: "\(fixtureHost)\(prefix)",
                                                   lookupTransport: .jobs,
                                                   deviceToken: { "prefixed-device-token" })
        let jobID = try fixtureJobID()
        let submitPath = "\(prefix)/api/v1/lookup-jobs"
        let eventsPath = jobEventsPath(jobID, prefix: prefix)

        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }
        #expect(await waitUntil("the accepted event") { events.all.count == 1 })

        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the whole stream") { events.isStopped })
        #expect(events.lastFailure == nil,
                "a prefixed job lookup must end without a failure, got \(String(describing: events.lastFailure))")
        let delivered = events.all
        #expect(delivered.count == 3)
        guard case .complete(let complete) = try #require(delivered.last) else {
            Issue.record("expected a complete event, got \(delivered)")
            return
        }
        #expect(complete.servedFrom == .generated)

        #expect(FixtureURLProtocol.trace
                == ["request POST \(submitPath)", "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver preview",
                    "deliver progress", "deliver progress", "deliver progress",
                    "deliver complete"],
                "the launch's own prefix must stay in front of both job routes")

        await stop(consumer)
    }

    // MARK: AC3: refusals stay inside the process

    /// An unmodelled method, a card id the fixture does not carry, and headers the routes need that a
    /// hand-built request omits are each refused in the process, in the contract's own error envelope,
    /// rather than handed to something that could reach the network. The base host is
    /// `fixture.invalid`, so a network answer was not available to any of these: it would have been
    /// `.unreachable` instead of a status. The last request is the first one's route with the header
    /// set and the fixture's own card id, which is what makes the refusals above a statement about
    /// the request rather than about the route.
    @Test("An unmodelled route or a missing header is refused in the process, never sent out")
    func unmodelledRoutesAndMissingHeadersAreRefused() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }

        let transports = transport.session.configuration.protocolClasses ?? []
        #expect(transports.count == 1 && transports.first === FixtureURLProtocol.self,
                "the fixture session must carry no transport that could reach the network")

        let unknown = UUID()
        do {
            _ = try await transport.client.fetchCard(id: unknown)
            Issue.record("a card id outside the fixture must not be served")
        } catch {
            let failure = httpFailure(error)
            #expect(failure.status == 404)
            #expect(failure.code == "not_found")
        }

        // Hand-built: the shapes the production client never produces, which is how the header and
        // route checks are shown to mean something. The old lookup route is refused whole — the
        // route check answers before any header check, so even a well-formed `POST
        // /api/v1/lookups` is the 404 below (ticket #359, pinned in
        // ``fixtureRefusesTheOldLookupRoute()``).
        try await expectRefusal(transport.session, method: "POST", path: "/api/v1/lookups",
                                status: 404, code: "not_found",
                                accept: "application/json", contentType: "application/json")
        try await expectRefusal(transport.session, method: "POST", path: "/api/v1/lookups",
                                status: 404, code: "not_found",
                                accept: "text/event-stream", contentType: "text/plain")
        try await expectRefusal(transport.session, method: "DELETE", path: "/api/v1/lookups",
                                status: 404, code: "not_found", accept: "application/json")
        try await expectRefusal(transport.session, method: "GET", path: "/api/v1/history",
                                status: 400, code: "invalid_request")
        try await expectRefusal(transport.session, method: "PUT", path: cardPath(fixtureCardID),
                                status: 428, code: "precondition_required",
                                accept: "application/json", contentType: "application/json")

        // Something after the id is a different resource, not this card with extra text: the UUID
        // has to be the whole remainder of the card path.
        try await expectRefusal(transport.session, method: "GET",
                                path: "\(cardPath(fixtureCardID))/notes",
                                status: 404, code: "not_found", accept: "application/json")

        // The control: the same route with the fixture's card id and the right headers is served.
        _ = try await transport.client.fetchCard(id: fixtureCardID)

        #expect(FixtureURLProtocol.trace
                == ["request GET \(cardPath(unknown))", "respond 404 not_found",
                    "request POST /api/v1/lookups", "respond 404 not_found",
                    "request POST /api/v1/lookups", "respond 404 not_found",
                    "request DELETE /api/v1/lookups", "respond 404 not_found",
                    "request GET /api/v1/history", "respond 400 invalid_request",
                    "request PUT \(cardPath(fixtureCardID))", "respond 428 precondition_required",
                    "request GET \(cardPath(fixtureCardID))/notes", "respond 404 not_found",
                    "request GET \(cardPath(fixtureCardID))", "respond 200"],
                "one request and one answer each: nothing was retried, forwarded, or sent out")
    }

    // MARK: AC2 (ticket #359): the old lookup route is refused

    /// The fixture transport refuses the old request-stream route from both sides: a well-formed
    /// hand-built `POST /api/v1/lookups` is the contract's `404 not_found` envelope, and a client
    /// still configured on `.requestStream` fails its lookup with exactly that typed failure —
    /// the app and the Share extension run on the durable job routes now, so nothing may stream
    /// on the old one.
    @Test("The fixture transport refuses the old lookup route")
    func fixtureRefusesTheOldLookupRoute() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }

        // The route is refused before any header check: even the shape the old route required —
        // a JSON body and `Accept: text/event-stream` — is a 404, not a stream.
        try await expectRefusal(transport.session, method: "POST", path: "/api/v1/lookups",
                                status: 404, code: "not_found",
                                accept: "text/event-stream", contentType: "application/json")

        // The same refusal as the app sees it: a client still on the request-stream transport
        // gets the typed 404 instead of a stream.
        let oldRoute = try PhraseMatchClient(
            configuration: ClientConfiguration(baseURLString: fixtureHost,
                                               policy: .mobile,
                                               lookupDeadline: 30,
                                               requestDeadline: 10),
            session: transport.session,
            lookupTransport: .requestStream)
        do {
            for try await _ in oldRoute.lookup(phrase: "делать из мухи слона") {}
            Issue.record("the old lookup route must not serve a stream")
        } catch {
            let failure = httpFailure(error)
            #expect(failure.status == 404)
            #expect(failure.code == "not_found")
        }

        #expect(FixtureURLProtocol.trace
                == ["request POST /api/v1/lookups", "respond 404 not_found",
                    "request POST /api/v1/lookups", "respond 404 not_found"],
                "one request and one answer each: nothing was retried, forwarded, or sent out")
    }

    // MARK: Cancellation

    /// Cancelling the consumer after it has taken its preview cancels the queued delivery with it: the
    /// terminal frame is never written, releasing its gate afterwards writes nothing, and the stream
    /// the abandoned caller leaves behind ends quietly instead of as an error.
    @Test("Cancelling after the preview cancels the queued terminal delivery")
    func cancellingAfterPreviewCancelsQueuedDelivery() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())
        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))

        #expect(await waitUntil("the accepted event") { events.all.count == 1 })
        FixtureURLProtocol.releasePreview()
        #expect(await waitUntil("the preview frame") { events.all.count == 2 })

        consumer.cancel()
        await consumer.value
        #expect(events.lastFailure == nil,
                "a cancelled lookup must end quietly, got \(String(describing: events.lastFailure))")
        #expect(events.all.count == 2, "the abandoned consumer must not have received the terminal frame")
        #expect(await waitUntil("the transport to notice the teardown") {
            FixtureURLProtocol.trace.contains("stop")
        })

        // The queued terminal delivery went with the response, not with the gate: opening the gate
        // afterwards writes nothing, and no terminal frame ever enters the trace.
        let beforeRelease = FixtureURLProtocol.servedBytes
        FixtureURLProtocol.releaseTerminal()
        await settle()
        #expect(FixtureURLProtocol.servedBytes == beforeRelease,
                "a released gate must not write to a transfer the caller abandoned")
        #expect(!FixtureURLProtocol.trace.contains("deliver complete"),
                "the terminal frame must never have been delivered, got \(FixtureURLProtocol.trace)")
        #expect(FixtureURLProtocol.trace.prefix(7)
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver preview"])
    }

    /// The ordering a queued drain can win: the gate is open, the drain has already *selected* the
    /// terminal frame, and the caller cancels before that frame reaches the client. Discarding only
    /// the deliveries still parked behind a gate leaves the selected frame to go out after the
    /// teardown, so the abandoned lookup would still end as a completed card.
    ///
    /// The write pause puts the drain exactly there — `pause progress` is its own proof that it
    /// reached the pause with the first terminal-gated frame chosen — and `stop` proves
    /// `stopLoading` ran. The pause is
    /// installed for the whole time in between, so the drain cannot have written the frame in that
    /// window either way: it was either already parked or goes and parks. Only then is the write
    /// resumed, which leaves every byte and trace line below a fact about the transport rather than
    /// about how the scheduler happened to run.
    @Test("Cancelling while a selected terminal frame is held before its write discards it")
    func cancellingWhileTheSelectedTerminalFrameIsHeldDiscardsIt() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())
        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }

        #expect(await waitUntil("the accepted event") { events.all.count == 1 })
        FixtureURLProtocol.releasePreview()
        #expect(await waitUntil("the preview frame") { events.all.count == 2 })
        let written = FixtureURLProtocol.servedBytes
        let writtenTrace = FixtureURLProtocol.trace
        #expect(writtenTrace
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver preview"],
                "the lookup must be open with its preview delivered")

        let resumeTerminalWrite = FixtureURLProtocol.armWritePause()
        defer { resumeTerminalWrite() }
        FixtureURLProtocol.releaseTerminal()

        // The job fixture gates its later `progress` frames behind the terminal release too, so
        // the first frame the release selects is that progress frame — its pause line is the
        // drain's own proof that it reached the pause with the frame chosen.
        #expect(await waitUntil("the selected terminal write to be held") {
            FixtureURLProtocol.trace.last == "pause progress"
        })
        #expect(FixtureURLProtocol.servedBytes == written,
                "a held write must not have served the frame it selected")

        consumer.cancel()
        #expect(await waitUntil("the transport to report the teardown") {
            FixtureURLProtocol.trace.last == "stop"
        })

        // Cancellation already owns the lock's decision when the drain tries to commit the frame.
        resumeTerminalWrite()
        await settle()
        #expect(!FixtureURLProtocol.trace.contains("deliver complete"),
                "a frame selected before the cancel must not be written after it, got \(FixtureURLProtocol.trace)")
        #expect(FixtureURLProtocol.servedBytes == written,
                "the woken drain must serve nothing after the teardown")
        #expect(FixtureURLProtocol.trace
                == writtenTrace + ["pause progress", "stop"],
                "the exchange must end at the teardown, got \(FixtureURLProtocol.trace)")
        #expect(events.all.count == 2,
                "the abandoned consumer must not have received a terminal event, got \(events.all)")

        await stop(consumer)
        #expect(events.lastFailure == nil,
                "a cancelled lookup must end quietly, got \(String(describing: events.lastFailure))")
    }

    @Test("Cancellation after the terminal commit traces stop after the committed handoff")
    func cancellingAfterTheTerminalCommitKeepsTheCommittedFrame() async throws {
        await FixtureTransportLease.waitUntilFree()
        // The stored job fixture: its `complete` frame is the first frame the terminal gate
        // holds, so the committed handoff this test pins is the terminal one itself.
        try FixtureURLProtocol.install(fixture: "stored")
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())

        var request = URLRequest(url: try #require(URL(string: "\(fixtureHost)\(eventsPath)")))
        request.httpMethod = "GET"
        request.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        request.setValue("Bearer device-token", forHTTPHeaderField: "Authorization")
        // Call stopLoading directly so cancellation has taken the lock before the test resumes
        // the drain. The adjacent cancellation cases cover URLSession and the production client.
        let response = FixtureURLProtocol(request: request, cachedResponse: nil, client: nil)
        response.startLoading()
        defer { response.stopLoading() }

        try #require(await waitUntil("the frames before the terminal one to commit") {
            FixtureURLProtocol.trace.last == "deliver progress"
        })

        let resumeTerminalWrite = FixtureURLProtocol.armWritePause(at: .afterCommit)
        defer { resumeTerminalWrite() }
        FixtureURLProtocol.releaseTerminal()
        try #require(await waitUntil("the committed terminal handoff to pause") {
            FixtureURLProtocol.trace.last == "pause after commit complete"
        })

        let streamFixture = try FixtureLoader.data("mvp/job-stored.sse")
        let committedTrace = ["request GET \(eventsPath)", "respond 200",
                              "deliver accepted", "deliver progress", "deliver complete",
                              "pause after commit complete"]
        response.stopLoading()
        #expect(FixtureURLProtocol.servedBytes == streamFixture)
        #expect(FixtureURLProtocol.trace == committedTrace,
                "stop must wait for the committed frame's handoff")

        resumeTerminalWrite()
        try #require(await waitUntil("the deferred stop trace") {
            FixtureURLProtocol.trace.last == "stop"
        })
        #expect(FixtureURLProtocol.trace == committedTrace + ["stop"])
        #expect(FixtureURLProtocol.servedBytes == streamFixture)
    }

    /// A gate release with no response waiting behind it is inert rather than fatal, and the next
    /// lookup in the same launch replays the whole fixture at once — the state a UI test reaches
    /// after releasing once and looking up again.
    @Test("A gate released with no response waiting is inert, and the next lookup runs through")
    func releasingWithoutAWaitingResponseIsInert() async throws {
        let transport = try await fixtureTransport()
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())

        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        #expect(FixtureURLProtocol.trace.isEmpty, "a release with no request waiting delivers nothing")

        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }
        #expect(await waitUntil("the whole stream") { events.isStopped })
        #expect(events.all.count == 3)
        #expect(events.lastFailure == nil)
        #expect(FixtureURLProtocol.trace
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200",
                    "deliver accepted", "deliver progress", "deliver preview",
                    "deliver progress", "deliver progress", "deliver progress",
                    "deliver complete"])

        await stop(consumer)
    }

    // MARK: The offline override

    /// `-PMOffline YES` is a scenario rather than a transport switch: every request this launch makes
    /// has to fail exactly as a device with no connection at all, which is the state the app's
    /// offline handling is written against.
    @Test("The offline override fails every request as an offline device")
    func offlineOverrideFailsRequestsAsOffline() async throws {
        let transport = try await fixtureTransport(offline: true)
        defer { FixtureURLProtocol.reset() }

        do {
            _ = try await transport.client.fetchCard(id: fixtureCardID)
            Issue.record("an offline launch must not serve a card")
        } catch {
            #expect(error as? PhraseMatchClientError == .offline,
                    "an offline launch must report offline, got \(String(describing: error))")
        }

        let (consumer, events) = consume(transport.client.lookup(phrase: "делать из мухи слона"))
        #expect(await waitUntil("the offline lookup to end") { events.isStopped })
        await stop(consumer)
        #expect(events.all.isEmpty)
        #expect(events.lastFailure as? PhraseMatchClientError == .offline,
                "an offline stream must fail as offline, got \(String(describing: events.lastFailure))")

        #expect(FixtureURLProtocol.trace
                == ["request GET \(cardPath(fixtureCardID))", "fail offline",
                    jobSubmitTraceLine, "fail offline"])
        #expect(FixtureURLProtocol.servedBytes.isEmpty, "an offline launch delivers no body")
    }

    // MARK: The composition a UI-test launch goes through

    /// The launch arguments a UI test passes install the fixture transport, move the app's storage
    /// under this launch's own namespace, and hand the resulting session to the app model — after
    /// which the session's client answers from the fixture exactly as it does in the launched app,
    /// against the loopback address the namespaced defaults give it.
    @Test("The launch arguments install the transport, namespace the storage, and compose the session")
    func launchArgumentsComposeAFixtureBackedApp() async throws {
        await FixtureTransportLease.waitUntilFree()
        defer { FixtureURLProtocol.reset() }
        let namespace = "composition-\(UUID().uuidString)"
        let arguments = [UITestConfiguration.testFlag, UITestConfiguration.affirmativeValue,
                         UITestConfiguration.fixtureFlag, "generated",
                         UITestConfiguration.storageNamespaceFlag, namespace]
        guard let configuration = UITestConfiguration.current(arguments: arguments) else {
            Issue.record("the documented launch arguments must describe a fixture run")
            return
        }
        #expect(configuration.fixtureName == "generated")
        #expect(configuration.storageNamespace == namespace)
        #expect(!configuration.offline)

        let base = DatabaseLocation.resolveStorage(
            containerURL: FileManager.default.temporaryDirectory
                .appending(path: "phrasematch-fixture-composition-\(UUID().uuidString)"))
        let storage = configuration.storage(over: base)
        #expect(storage.containerURL.lastPathComponent == "PMUITest-\(namespace)")
        #expect(storage.containerURL != base.containerURL, "a fixture launch gets a directory of its own")
        #expect(!storage.isSharedAcrossProcesses, "a namespaced container belongs to this launch alone")

        // A different namespace is a different place, which is the isolation a UI test suite needs
        // between cases that save.
        let other = UITestConfiguration(fixtureName: "generated",
                                        storageNamespace: "other-\(UUID().uuidString)",
                                        offline: false)
        #expect(other.storage(over: base).containerURL != storage.containerURL)

        // A fixture this build does not carry is the install error the launch has to stop on, not a
        // session: falling through to the ordinary transport is what made a broken setup look like a
        // fixture run.
        let misspelled = UITestConfiguration(fixtureName: "not-a-fixture",
                                             storageNamespace: namespace,
                                             offline: false)
        var installFailure: (any Error)?
        do {
            _ = try misspelled.installFixtureSession()
        } catch {
            installFailure = error
        }
        #expect(installFailure is FixtureTransportInstallError,
                "an unreadable fixture name must report the install error, got \(String(describing: installFailure))")
        #expect(!FixtureURLProtocol.isInstalled,
                "a failed install must not leave a fixture installed behind it")

        let session = try configuration.installFixtureSession()
        #expect(FixtureURLProtocol.isInstalled)

        // The composition a launched app performs, in the same order: storage, then transport, then
        // the session over both.
        let model = AppModel(storage: storage, transport: session)
        let backend = try #require(model.session)
        #expect(backend.backendKey == AppSettings.defaultSimulatorEndpoint,
                "namespaced defaults give a fixture launch the simulator's loopback backend")
        #expect(backend.store is SQLiteCardStore)

        // The composed app session runs its lookup as a durable job (ticket #359): the submit
        // and the events attach are the two requests, and the served bytes are the shared job
        // fixtures themselves.
        let (consumer, events) = consume(backend.client.lookup(phrase: "делать из мухи слона"))
        defer { consumer.cancel() }
        #expect(await waitUntil("the accepted event") { events.all.count == 1 })
        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        #expect(await waitUntil("the whole stream") { events.isStopped })
        #expect(events.all.count == 3)
        #expect(events.lastFailure == nil)
        let submitFixture = try FixtureLoader.data("mvp/job-submit.json")
        let streamFixture = try FixtureLoader.data("mvp/job-generated.sse")
        #expect(FixtureURLProtocol.servedBytes == submitFixture + streamFixture)

        await stop(consumer)
    }

    /// The seams are opt-in: only the arguments a UI test passes select them. A plain launch, a
    /// launch that says no, a launch that names a fixture but no namespace, and a flag spelled in
    /// another case all leave the app on its own transport and its own storage — which is what keeps
    /// an ordinary Debug launch, and this suite's own host process, untouched by the fixture seam.
    @Test("Arguments that do not ask for a fixture run install nothing and move no storage")
    func ordinaryLaunchesStayOnTheirOwnTransport() async throws {
        await FixtureTransportLease.waitUntilFree()
        FixtureURLProtocol.reset()
        #expect(!FixtureURLProtocol.isInstalled)

        let namespace = "unused-\(UUID().uuidString)"
        let askedFor = [UITestConfiguration.testFlag, UITestConfiguration.affirmativeValue,
                        UITestConfiguration.fixtureFlag, "generated",
                        UITestConfiguration.storageNamespaceFlag, namespace]
        let flag = UITestConfiguration.testFlag

        #expect(UITestConfiguration.current(arguments: []) == nil)
        #expect(UITestConfiguration.current(arguments: [flag, "NO",
                                                       UITestConfiguration.fixtureFlag, "generated",
                                                       UITestConfiguration.storageNamespaceFlag,
                                                       namespace]) == nil)
        #expect(UITestConfiguration.current(arguments: [flag, "YES",
                                                       UITestConfiguration.fixtureFlag, "generated"]) == nil,
                "a fixture without a storage namespace is a half-stated fixture run")
        #expect(UITestConfiguration.current(arguments: [flag, "YES",
                                                       UITestConfiguration.storageNamespaceFlag,
                                                       namespace]) == nil,
                "a namespace without a fixture is a half-stated fixture run")
        #expect(UITestConfiguration.current(arguments: ["-pmuitest", "YES",
                                                       UITestConfiguration.fixtureFlag, "generated",
                                                       UITestConfiguration.storageNamespaceFlag,
                                                       namespace]) == nil,
                "the flags are case-sensitive, as every other launch argument here is")
        #expect(UITestConfiguration.current(arguments: askedFor + [flag]) == nil,
                "a flag with no value after it names no value")

        let offline = UITestConfiguration.current(arguments: askedFor + [
            UITestConfiguration.offlineFlag, UITestConfiguration.affirmativeValue])
        #expect(offline?.offline == true)
        #expect(offline?.storageNamespace == namespace)

        // A repeated flag resolves to its last occurrence, the way `SettingsStore`'s launch override
        // does.
        let repeated = UITestConfiguration.current(arguments: askedFor + [
            UITestConfiguration.fixtureFlag, "stored"])
        #expect(repeated?.fixtureName == "stored")
        #expect(repeated?.offline == false)

        #expect(!FixtureURLProtocol.isInstalled, "parsing the arguments must not install anything")
    }

    // MARK: The bundle that carries the fixtures, and the controls a UI test taps

    /// A Debug build carries the shared fixtures in its own bundle, at the paths and with the bytes
    /// the test bundle carries too, which is what lets the launched app replay them with no
    /// repository and no network. A name the build does not carry is refused at install rather than
    /// answered later with somebody else's bytes.
    @Test("The transport reads the shared fixtures out of the bundle this build carries")
    func fixturesRideInTheBundlesThatReadThem() async throws {
        await FixtureTransportLease.waitUntilFree()
        defer { FixtureURLProtocol.reset() }

        let resources = try #require(Bundle.main.resourceURL)
        let inAppBundle = resources.appending(path: "fixtures/wire/generated.sse")
        #expect(FileManager.default.isReadableFile(atPath: inAppBundle.path),
                "a Debug build must carry the contract fixtures the fixture transport reads")
        let fromAppBundle = try Data(contentsOf: inAppBundle)
        let fromTestBundle = try FixtureLoader.data("wire/generated.sse")
        #expect(fromAppBundle == fromTestBundle,
                "both bundles must hold the same shared original, not two copies of it")

        try FixtureURLProtocol.install(fixture: "generated")
        #expect(FixtureURLProtocol.isInstalled)
        #expect(FixtureURLProtocol.trace.isEmpty, "installing a fixture delivers nothing by itself")

        #expect(throws: FixtureTransportInstallError.self) {
            try FixtureURLProtocol.install(fixture: "not-a-fixture")
        }
        #expect(throws: FixtureTransportInstallError.self) {
            try FixtureURLProtocol.install(fixture: "")
        }
    }

    /// The in-app controls a UI test taps are offered to a launch that installed a fixture and
    /// withheld from every other one, so a fixture run can release its stages from the screen while
    /// an ordinary Debug launch draws the screen it drew before.
    ///
    /// The check is on the controls' titles rather than their accessibility identifiers, because
    /// `String(describing:)` prints a view's identifiers as an empty attachment and never their
    /// values — a lesson `CardPresentationTests` already lives by, asserting on shown text for the
    /// same reason. The identifiers the UI test names (`fixture.releasePreview`,
    /// `fixture.releaseTerminal`) are set on the same buttons and are checked at the UI layer, which
    /// is what the suite's own host process cannot reach from inside.
    @Test("The stage controls are offered only to a launch that installed a fixture")
    func stageControlsAppearOnlyForAFixtureLaunch() async throws {
        await FixtureTransportLease.waitUntilFree()
        defer { FixtureURLProtocol.reset() }
        let model = AppModel(storage: testStorage("controls"))
        _ = try #require(model.session)

        let plain = rendered(RootView(model: model))
        #expect(plain.contains("SettingsView"), "an ordinary launch draws the ordinary screen")
        #expect(!plain.contains("Release preview") && !plain.contains("Release terminal"),
                "an ordinary launch has no fixture stage to release")

        try FixtureURLProtocol.install(fixture: "generated")
        let fixtureLaunch = rendered(RootView(model: model))
        #expect(fixtureLaunch.contains("Release preview"),
                "a fixture launch must offer the control that releases its preview")
        #expect(fixtureLaunch.contains("Release terminal"),
                "a fixture launch must offer the control that releases its terminal event")
        #expect(fixtureLaunch.contains("SettingsView"), "and it is offered on top of the usual screen")

        FixtureURLProtocol.reset()
        let reset = rendered(RootView(model: model))
        #expect(!reset.contains("Release preview") && !reset.contains("Release terminal"),
                "resetting the fixture must take its controls away with it")
    }
}
