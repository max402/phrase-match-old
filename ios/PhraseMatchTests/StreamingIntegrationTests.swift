#if DEBUG
import Foundation
import Testing
@testable import PhraseMatch
@testable import PhraseMatchCore

// MARK: - The fixture-transport lease

/// The cooperation between the suites that share the Debug fixture transport's
/// process state (GH-73).
///
/// The installed fixture, both gates, the trace and the served bytes are one set
/// of process globals, and the test runner runs the suites' tests concurrently:
/// a test in one suite can reset the state another test is mid-way through —
/// an install between a release and the drain's next pass closes the gate again,
/// and a cancellation's `stop` line lands in the middle of another test's exact
/// trace. A test in this suite or the offline suite therefore takes this lease
/// for the length of its run; the fixture transport's own suite waits the lease
/// out before it installs, through `FixtureTransportLease.waitUntilFree()`.
///
/// The lease flips only on the main actor, and each side's "wait, then take" is
/// one synchronous step on that actor, so no test can install between another
/// suite's check and its take. Both waits are bounded: a run that never ends is
/// worse than one brief overlap.
@MainActor
enum FixtureTransportLease {
    private static var held = false

    /// Whether a GH-73 test is running on the transport right now.
    static var isHeld: Bool { held }

    /// Wait for the transport to be idle and the lease to be free, then take the
    /// lease. `FixtureURLProtocol.isInstalled` is the other suites' signal that
    /// one of their tests is mid-run; the lease is this suites' own signal.
    static func acquire() async {
        for _ in 0..<15_000 {
            if !held, !FixtureURLProtocol.isInstalled {
                held = true
                return
            }
            try? await Task.sleep(nanoseconds: 2_000_000)
        }
        // The budget ran out — another suite's test is wedged or still going.
        // Take the lease anyway rather than end the run without a result.
        held = true
    }

    /// Give the lease back.
    static func release() { held = false }

    /// Wait for the lease to be free — what the fixture transport's own suite
    /// does before it installs, so its run never starts under a GH-73 test.
    static func waitUntilFree() async {
        var rounds = 0
        while held, rounds < 15_000 {
            try? await Task.sleep(nanoseconds: 2_000_000)
            rounds += 1
        }
    }
}

// MARK: - Shared pieces

/// The card the `generated` fixture completes with: the only card the Debug
/// fixture transport answers for, and the card the revision-and-reopen run saves.
private let fixtureCardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!

/// A real client over the Debug fixture transport, on the durable job routes (ticket
/// #359): every lookup this suite drives submits `POST /api/v1/lookup-jobs` and then
/// attaches to the job's event stream. Internal, because the offline suite builds the
/// same composition.
@MainActor
func fixtureClient() throws -> PhraseMatchClient {
    let session = URLSession(configuration: BackendSession.fixtureSessionConfiguration())
    return try PhraseMatchClient(
        configuration: ClientConfiguration(baseURLString: "https://fixture.invalid",
                                           policy: .mobile,
                                           lookupDeadline: 30,
                                           requestDeadline: 10),
        session: session,
        lookupTransport: .jobs)
}

/// Thread-safe collection of what one lookup stream produced.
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

/// Consume `stream` in the background, so the test releases the stages in the
/// order it wants rather than the order the bytes happen to arrive in.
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

@MainActor
private func stop(_ task: Task<Void, Never>) async {
    task.cancel()
    await task.value
}

// MARK: - The suite

/// The injected fixture session and the real store, exercised together (GH-73):
/// controlled stream chunking and cancellation over the Debug fixture transport,
/// and revision and reopen behaviour over a real `SQLiteCardStore`. The four
/// shared conflict modes run in `ContractFixtureTests`.
///
/// The suite runs serialized: the installed fixture, its gates and its trace are
/// process state, for the reason `FixtureURLProtocolTests` states.
@MainActor
@Suite("StreamingIntegration", .serialized)
struct StreamingIntegrationTests: FixtureTestSupport {

    // MARK: Task 2 — controlled chunking through the injected fixture session

    /// The injected fixture session holds each stage until the test releases it,
    /// and a write pause holds a frame even after its gate is open: `accepted`
    /// arrives at once, the preview crosses the armed pause only when the pause
    /// is resumed, the terminal frame only after its own release — and once every
    /// frame has gone, the bytes the transport served are the fixture's own bytes,
    /// compared byte for byte against `FixtureLoader`'s copy.
    @Test("The fixture session chunks the stream at its gates and at an armed write pause")
    func controlledChunkingHoldsEveryStage() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated")
        defer { FixtureURLProtocol.reset() }
        let eventsPath = jobEventsPath(try fixtureJobID())

        let client = try fixtureClient()
        let (task, events) = consume(client.lookup(phrase: "делать из мухи слона"))
        defer { task.cancel() }

        // Both conditions together: the trace's `progress` line is recorded on the
        // transport's own drain, which runs ahead of the client's decode.
        try await waitUntil("the accepted event and the frames before the preview") {
            events.all.count == 1 && FixtureURLProtocol.trace.count == 6
        }
        #expect(FixtureURLProtocol.trace == [jobSubmitTraceLine, "respond 201",
                                             "request GET \(eventsPath)", "respond 200",
                                             "deliver accepted", "deliver progress"],
                "the stream must stop after the frames before the preview until a gate is released")

        // The preview's gate opens, but an armed write pause holds the frame even
        // so: the drain parks on the pause and nothing crosses it.
        let resume = FixtureURLProtocol.armWritePause(at: .beforeCommit)
        FixtureURLProtocol.releasePreview()
        try await waitUntil("the drain to park on the armed pause") {
            FixtureURLProtocol.trace.contains("pause preview")
        }
        await settle()
        #expect(events.all.count == 1, "the preview crossed the armed pause")
        #expect(!FixtureURLProtocol.trace.contains("deliver preview"),
                "the preview was delivered before the pause was resumed")

        resume()
        try await waitUntil("the preview after the pause is resumed") { events.all.count == 2 }
        guard events.all.count > 1 else { return }
        guard case .preview = events.all[1] else {
            Issue.record("expected the preview second, got \(events.all)")
            return
        }

        FixtureURLProtocol.releaseTerminal()
        try await waitUntil("the terminal event") { events.isStopped }
        #expect(events.lastFailure == nil,
                "a released stream must end without a failure, got \(String(describing: events.lastFailure))")
        #expect(events.all.count == 3, "the released stream carried \(events.all.count) events")
        guard events.all.count > 2 else { return }
        guard case .complete = events.all[2] else {
            Issue.record("expected complete last, got \(events.all)")
            return
        }

        // Byte for byte: every byte the transport served since the install is the
        // shared job fixtures' own bytes — the submit document first, then the job's
        // stream — in the fixtures' order.
        let submitFixture = try FixtureLoader.data("mvp/job-submit.json")
        let streamFixture = try FixtureLoader.data("mvp/job-generated.sse")
        #expect(FixtureURLProtocol.servedBytes == submitFixture + streamFixture,
                "the served bytes differ from the fixtures the contract tests read")

        await stop(task)
    }

    // MARK: Task 2 — cancellation through the injected fixture session

    /// Cancelling a lookup whose terminal frame is still gated stops the stream at
    /// the transport, ends the screen at `idle` with no failure, and writes
    /// nothing to the real store — and the next install starts with both gates
    /// closed again, which the completed follow-up run proves.
    @Test("Cancelling a held stream stops the transport and the store keeps nothing")
    func cancellationStopsTheHeldStreamAndWritesNothing() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated")
        defer { FixtureURLProtocol.reset() }

        let container = newScenarioContainer("cancel")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let store = try SQLiteCardStore(databaseURL: databaseURL,
                                        backendKey: "https://fixture.invalid")

        let client = try fixtureClient()
        let coordinator = LookupCoordinator(client: client, store: store,
                                            isOffline: { false }, emitLog: { _ in })
        coordinator.submit(phrase: "делать из мухи слона")
        try await waitUntil("the accepted frame") {
            FixtureURLProtocol.trace.contains("deliver accepted")
        }
        // Open one gate before the cancellation, so the follow-up run proves the
        // install reset it: the cancelled stream delivered its preview and never
        // its terminal frame.
        FixtureURLProtocol.releasePreview()
        try await waitUntil("the preview of the cancelled run") {
            FixtureURLProtocol.trace.contains("deliver preview")
        }

        coordinator.cancel()
        try await waitUntil("the transport's stop") {
            FixtureURLProtocol.trace.contains("stop")
        }
        await settle()

        #expect(coordinator.state.lookup == .idle,
                "a cancelled lookup did not end at idle: \(coordinator.state.lookup)")
        #expect(coordinator.state.failure == nil, "a cancellation reported a failure")
        #expect(try await store.deviceHistory().isEmpty, "a cancelled lookup wrote history")
        #expect(try await store.card(phrase: "делать из мухи слона") == nil,
                "a cancelled lookup wrote a cache snapshot")
        #expect(!FixtureURLProtocol.trace.contains("deliver complete"),
                "a cancelled lookup delivered its terminal frame")

        // The follow-up run: a fresh install of the same fixture starts with both
        // gates closed — the preview gate the cancelled run opened does not carry
        // over — and a released lookup completes and writes exactly once.
        try FixtureURLProtocol.install(fixture: "generated")
        let eventsPath = jobEventsPath(try fixtureJobID())
        let followUp = LookupCoordinator(client: try fixtureClient(), store: store,
                                         isOffline: { false }, emitLog: { _ in })
        followUp.submit(phrase: "делать из мухи слона")
        try await waitUntil("the second run's accepted frame") {
            FixtureURLProtocol.trace.count == 6
        }
        #expect(FixtureURLProtocol.trace == [jobSubmitTraceLine, "respond 201",
                                             "request GET \(eventsPath)", "respond 200",
                                             "deliver accepted", "deliver progress"],
                "a fresh install must start with both gates closed, got \(FixtureURLProtocol.trace)")
        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        try await waitUntil("the completion to land in the database") {
            (try await store.deviceHistory()).count == 1
        }
        await settle()
        let published = try generatedFixtureCard()
        #expect(try await store.card(phrase: "делать из мухи слона") == published,
                "the completed lookup did not cache the fixture's card")
        followUp.cancel()
    }

    // MARK: Task 2 — revision and reopen through the real SQLite store

    /// One completed lookup over the fixture session writes revision one and one
    /// history row into a real `SQLiteCardStore`; a second store instance over the
    /// same file reads both back. An editor save over the same session moves the
    /// served card to revision two, the save upserts the corrected snapshot, a
    /// reopened store reads revision two back, and the correction adds no history
    /// row — the revision rule and the reopen rule of ADR 0001 items 9–11, over
    /// the real transport, the real client and the real database.
    @Test("A completion writes revision one, a save moves it to two, and a reopened store reads both back")
    func revisionAndReopenThroughTheRealStore() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated")
        defer { FixtureURLProtocol.reset() }

        let container = newScenarioContainer("reopen")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let backendKey = "https://fixture.invalid"
        let store = try SQLiteCardStore(databaseURL: databaseURL, backendKey: backendKey)

        // The completed lookup.
        let published = try generatedFixtureCard()
        let client = try fixtureClient()
        let coordinator = LookupCoordinator(client: client, store: store,
                                            isOffline: { false }, emitLog: { _ in })
        coordinator.submit(phrase: "делать из мухи слона")
        try await waitUntil("the accepted frame") {
            FixtureURLProtocol.trace.contains("deliver accepted")
        }
        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        try await waitUntil("the completion to land in the database") {
            (try await store.deviceHistory()).count == 1
        }
        await settle()
        coordinator.cancel()

        // The reopen: a second store over the same file reads the snapshot and the
        // history row back, unchanged.
        let reopened = try SQLiteCardStore(databaseURL: databaseURL, backendKey: backendKey)
        #expect(try await reopened.card(id: fixtureCardID) == published,
                "a reopened store did not read the completed card back")
        let history = try await reopened.deviceHistory()
        #expect(history.count == 1, "a reopened store holds \(history.count) history rows")
        #expect(history.first?.cardID == fixtureCardID,
                "the history row does not point at the completed card")
        #expect(history.first?.phrase == "делать из мухи слона",
                "the history row does not show the phrase as submitted")

        // The editor save over the same fixture session: the card the transport
        // serves is revision one, the save comes back at revision two, and the
        // corrected snapshot replaces it in the store.
        let editor = CardEditorCoordinator(
            client: try fixtureClient(), store: store,
            onSaved: { _ in })
        editor.open(cardID: fixtureCardID)
        try await waitUntil("the editor to open the served card") {
            editor.state.phase == .editing
        }
        var edited = editor.draft ?? published.content
        edited.meaning = "My correction."
        editor.draft = edited
        editor.save()
        try await waitUntil("the save to succeed at the next revision") {
            editor.state.phase == .saved
        }
        #expect(editor.state.saved?.card.revision == 2,
                "the fixture transport did not advance the revision: \(String(describing: editor.state.saved?.card.revision))")
        #expect(editor.state.saved?.card.content.meaning == "My correction.",
                "the saved card does not carry the edit")

        try await waitUntil("the corrected snapshot to replace the stored one") {
            (try await store.card(id: fixtureCardID))?.revision == 2
        }
        editor.cancel()

        // The reopen after the save reads revision two back, and the correction
        // wrote no history row of its own.
        let reopenedAfterSave = try SQLiteCardStore(databaseURL: databaseURL,
                                                    backendKey: backendKey)
        let corrected = try await reopenedAfterSave.card(id: fixtureCardID)
        #expect(corrected?.revision == 2, "a reopened store did not read the corrected revision")
        #expect(corrected?.content.meaning == "My correction.",
                "a reopened store did not read the corrected content")
        #expect((try await reopenedAfterSave.deviceHistory()).count == 1,
                "the correction wrote a history row")
    }
}
#endif