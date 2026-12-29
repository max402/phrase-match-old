import Foundation
import PhraseMatchCore
import SwiftUI
import Testing
import UniformTypeIdentifiers
import UIKit

@testable import PhraseMatch

// The Share extension's own tests, run in the app-hosted unit test process: `PhraseMatchShare/`
// is a member of both the extension target and the app target, so `@testable import PhraseMatch`
// reaches `SharedTextLoader`, `ShareLookupView` and `ShareViewController` with no conditional
// import. A run is driven through `ShareFixtureProtocol` below — the contract's own stream fixtures,
// replayed for a host of the test's own, so a lookup is deterministic and no other suite can move
// its gates.
//
// MARK: - The run's own fixture transport

/// What one host answers when the extension's session asks it for a lookup.
private enum ShareFixtureMode {
    /// `contract/fixtures/wire/generated.sse`: `accepted`, then a `preview` and a `complete` behind
    /// the two gates — a generated lookup whose frames a test releases when it wants them.
    case generated
    /// `contract/fixtures/wire/error.sse`: `accepted`, then a non-retryable `lookup_error`.
    case lookupError
    /// A device with no connection at all: every request fails as offline.
    case offline
}

/// The contract's stream fixtures, replayed for one host each — on the durable job routes
/// (ticket #359): `POST /api/v1/lookup-jobs` is answered `201` with the shared
/// `mvp/job-submit.json` document, and the job's `GET /api/v1/lookup-jobs/<id>/events`
/// attach is answered with the host's stream fixture, gated the way it always was.
///
/// `FixtureURLProtocol`'s fixture, gates and trace are per install and process-wide, which is what a
/// launched UI-test process needs — and what a second test in the same process must not share,
/// because a concurrent suite would reset the fixture under a run in flight. This transport keys
/// everything by host and gives every test a host of its own, so its gates and its trace belong to
/// that test alone. The frames are the repository's own `contract/fixtures/wire/` bytes, split the
/// way the app's fixture transport splits them, so a delayed generation here is the contract's own
/// delayed generation rather than a test's invention.
private final class ShareFixtureProtocol: URLProtocol, @unchecked Sendable {
    /// The frame a release has to open, or nil for a frame that goes out at once.
    private enum Stage: Hashable {
        case preview
        case terminal
    }

    /// One host's fixture: its frames, its gates, its trace, and the response attached to it.
    private final class Run: @unchecked Sendable {
        /// The frames to hand over, in order, leading comments attached to the first of them.
        let frames: [Data]
        /// Whether this host answers as a device with no connection.
        let isOffline: Bool
        /// What `POST /api/v1/lookup-jobs` answers with: the shared submit document, unchanged.
        let jobSubmit: Data
        /// The job the submit names, which is the id the events route's path carries.
        let jobID: UUID

        private let lock = NSLock()
        private var released: Set<Stage> = []
        private var response: ShareFixtureProtocol?
        private var lines: [String] = []

        init(frames: [Data], isOffline: Bool, jobSubmit: Data, jobID: UUID) {
            self.frames = frames
            self.isOffline = isOffline
            self.jobSubmit = jobSubmit
            self.jobID = jobID
        }

        var trace: [String] {
            lock.lock(); defer { lock.unlock() }
            return lines
        }

        func log(_ line: String) {
            lock.lock(); lines.append(line); lock.unlock()
        }

        func isReleased(_ stage: Stage) -> Bool {
            lock.lock(); defer { lock.unlock() }
            return released.contains(stage)
        }

        /// Attach `response` as this host's answer and let it deliver what its gates allow.
        func attach(_ response: ShareFixtureProtocol) {
            lock.lock(); self.response = response; lock.unlock()
            response.scheduleDrain()
        }

        /// Open one gate for the rest of this run and drain whatever it unlocks.
        func release(_ stage: Stage) {
            lock.lock()
            released.insert(stage)
            let attached = response
            lock.unlock()
            attached?.scheduleDrain()
        }

        /// The response is finished or abandoned, so a later release reaches nothing.
        func detach(_ response: ShareFixtureProtocol) {
            lock.lock()
            if self.response === response { self.response = nil }
            lock.unlock()
        }
    }

    /// The registered runs, by host.
    private static let registry = Registry()

    private final class Registry: @unchecked Sendable {
        private let lock = NSLock()
        private var runs: [String: Run] = [:]

        func install(_ run: Run, for host: String) {
            lock.lock(); runs[host] = run; lock.unlock()
        }

        func run(for host: String) -> Run? {
            lock.lock(); defer { lock.unlock() }
            return runs[host]
        }
    }

    // MARK: The seams a test uses

    /// Register a fixture for a fresh host no resolver can answer for, and name that host.
    static func install(mode: ShareFixtureMode) throws -> String {
        let host = "\(UUID().uuidString.lowercased()).invalid"
        let offline = mode == .offline
        let frames: [Data] = switch mode {
        case .offline: []
        case .generated: try frames(fromFixture: "generated")
        case .lookupError: try frames(fromFixture: "error")
        }
        let jobSubmit = try Data(contentsOf: Self.fixtureFile("mvp/job-submit.json"))
        struct Submission: Decodable { let jobId: UUID }
        let jobID = try JSONDecoder().decode(Submission.self, from: jobSubmit).jobId
        registry.install(Run(frames: frames, isOffline: offline,
                             jobSubmit: jobSubmit, jobID: jobID), for: host)
        return host
    }

    /// The installed job's id for one host, which is the id the events route names.
    static func jobID(for host: String) throws -> UUID {
        guard let run = registry.run(for: host) else {
            throw FixtureTransportInstallError(reason: "no share fixture is installed for \(host)")
        }
        return run.jobID
    }

    /// One fixture's bytes out of this build's bundle.
    private static func fixtureFile(_ relativePath: String) throws -> URL {
        guard let resources = Bundle.main.resourceURL else {
            throw FixtureTransportInstallError(reason: "this bundle has no resource directory")
        }
        let file = resources.appending(path: "fixtures/\(relativePath)")
        guard FileManager.default.isReadableFile(atPath: file.path) else {
            throw FixtureTransportInstallError(reason: "\(relativePath) is not in this build's bundle")
        }
        return file
    }

    /// Everything this host's transport has answered, oldest first.
    static func trace(for host: String) -> [String] {
        registry.run(for: host)?.trace ?? []
    }

    static func releasePreview(for host: String) {
        registry.run(for: host)?.release(.preview)
    }

    static func releaseTerminal(for host: String) {
        registry.run(for: host)?.release(.terminal)
    }

    /// A session whose only transport is this fixture: an unregistered host is refused here rather
    /// than handed to a network.
    static func session(for host: String) -> URLSession {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ShareFixtureProtocol.self]
        return URLSession(configuration: configuration)
    }

    // MARK: URLProtocol

    override class func canInit(with request: URLRequest) -> Bool {
        guard let host = request.url?.host else { return false }
        return registry.run(for: host) != nil
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url, let host = url.host, let run = Self.registry.run(for: host) else {
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
            return
        }
        self.run = run
        run.log("request \(request.httpMethod ?? "GET") \(Self.path(of: request))")
        guard !run.isOffline else {
            run.log("fail offline")
            stateLock.lock()
            settled = true
            stateLock.unlock()
            client?.urlProtocol(self, didFailWithError: URLError(.notConnectedToInternet))
            return
        }
        // The durable job's submit (ticket #359): answered `201` with the shared submit
        // document, unchanged, and finished — the events attach is the next request.
        if request.httpMethod == "POST",
           Self.path(of: request).hasSuffix("/api/v1/lookup-jobs") {
            stateLock.lock()
            let claimsFinish = !settled
            if claimsFinish { settled = true }
            stateLock.unlock()
            guard claimsFinish else { return }
            let response = HTTPURLResponse(url: url, statusCode: 201, httpVersion: "HTTP/1.1",
                                           headerFields: ["Content-Type": "application/json"])!
            run.log("respond 201")
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: run.jobSubmit)
            client?.urlProtocolDidFinishLoading(self)
            return
        }
        run.attach(self)
    }

    override func stopLoading() {
        stateLock.lock()
        stopped = true
        let claimsCancellation = !settled
        if claimsCancellation { settled = true }
        stateLock.unlock()
        guard let run else { return }
        if claimsCancellation { run.log("stop") }
        run.detach(self)
        guard claimsCancellation else { return }
        drainQueue.async { [self] in
            client?.urlProtocol(self, didFailWithError: URLError(.cancelled))
        }
    }

    // MARK: One response's delivery

    /// The run this response belongs to, set in `startLoading`.
    private var run: Run?
    /// How many frames this response has chosen.
    private var nextFrame = 0
    /// Whether a drain is already queued, so releases coalesce into one.
    private var drainScheduled = false
    /// Whether the event-stream headers have gone out.
    private var headersSent = false
    /// The caller has abandoned this response, so a queued drain writes nothing.
    private var stopped = false
    /// This response's terminal callback has been delivered, or claimed by whoever delivers it.
    private var settled = false
    private let stateLock = NSLock()
    /// This response's one execution context, so headers, frames and the finish go out in order.
    private let drainQueue = DispatchQueue(label: "dev.phrasematch.sharefixture.response")

    private func scheduleDrain() {
        stateLock.lock()
        guard !drainScheduled else {
            stateLock.unlock()
            return
        }
        drainScheduled = true
        stateLock.unlock()
        drainQueue.async { [self] in drain() }
    }

    /// Publish the headers if nobody has, write the longest run of frames whose gates are open, and
    /// finish the stream once the last one has gone.
    private func drain() {
        while true {
            stateLock.lock()
            if stopped || settled {
                drainScheduled = false
                stateLock.unlock()
                return
            }
            drainScheduled = false
            let frames = run?.frames ?? []
            var pending: [Data] = []
            while nextFrame < frames.count {
                let frame = frames[nextFrame]
                if let stage = Self.stage(of: frame), !(run?.isReleased(stage) ?? false) { break }
                pending.append(frame)
                nextFrame += 1
            }
            let completedStream = nextFrame == frames.count
            let publishHeaders = !headersSent
            if publishHeaders { headersSent = true }
            stateLock.unlock()

            if publishHeaders, let url = request.url {
                let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: "HTTP/1.1",
                                               headerFields: ["Content-Type": "text/event-stream",
                                                              "Cache-Control": "no-cache"])!
                run?.log("respond 200")
                client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            }
            for frame in pending {
                run?.log("deliver \(Self.label(of: frame))")
                client?.urlProtocol(self, didLoad: frame)
            }

            if completedStream {
                stateLock.lock()
                let claimsFinish = !settled
                if claimsFinish { settled = true }
                stateLock.unlock()
                guard claimsFinish else { return }
                run?.detach(self)
                client?.urlProtocolDidFinishLoading(self)
                return
            }
            if pending.isEmpty && !publishHeaders { return }
        }
    }

    // MARK: Fixtures split into frames

    /// One fixture's bytes out of this build's bundle, split on its blank lines.
    ///
    /// The project copies `contract/fixtures` into the app bundle for Debug builds only, so these
    /// are the contract's own bytes rather than a copy made for the test.
    private static func frames(fromFixture name: String) throws -> [Data] {
        guard let resources = Bundle.main.resourceURL else {
            throw FixtureTransportInstallError(reason: "this bundle has no resource directory")
        }
        let file = resources.appending(path: "fixtures/wire/\(name).sse")
        guard FileManager.default.isReadableFile(atPath: file.path) else {
            throw FixtureTransportInstallError(reason: "\(name).sse is not in this build's bundle")
        }
        let bytes = [UInt8](try Data(contentsOf: file))
        let newline = UInt8(ascii: "\n")
        var frames: [Data] = []
        var start = 0
        var position = 0
        while position < bytes.count {
            let closesFrame = position + 1 < bytes.count
                && bytes[position] == newline && bytes[position + 1] == newline
            guard closesFrame else { position += 1; continue }
            frames.append(Data(bytes[start..<(position + 2)]))
            start = position + 2
            position = start
        }
        guard !frames.isEmpty else {
            throw FixtureTransportInstallError(reason: "wire/\(name).sse holds no frame")
        }
        return frames
    }

    /// The gate a frame waits behind, read from its `event:` line: `preview` for the provisional
    /// frame, `terminal` for whichever terminal frame the fixture carries, and nothing for a frame of
    /// comments and `accepted`.
    private static func stage(of frame: Data) -> Stage? {
        switch eventName(of: frame) {
        case "preview": return .preview
        case "complete", "lookup_error": return .terminal
        default: return nil
        }
    }

    /// The label the trace records a frame under: its event name, or `comment` for one with none.
    private static func label(of frame: Data) -> String {
        eventName(of: frame) ?? "comment"
    }

    private static func eventName(of frame: Data) -> String? {
        let text = String(decoding: frame, as: UTF8.self)
        for line in text.split(separator: "\n", omittingEmptySubsequences: false) {
            guard line.hasPrefix("event:") else { continue }
            let name = line.dropFirst("event:".count).trimmingCharacters(in: .whitespaces)
            if !name.isEmpty { return String(name) }
        }
        return nil
    }

    private static func path(of request: URLRequest) -> String {
        guard let url = request.url,
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return "<no url>"
        }
        return components.percentEncodedPath
    }
}

/// One test's fixture run: the host its run is aimed at, with that host's gates and trace.
private struct ShareFixture {
    /// The address to store in the shared settings so the run aims at this fixture. A host under the
    /// reserved `invalid` TLD, which no resolver can answer for, so every reply the extension gets
    /// came from this fixture.
    let baseURL: String
    /// The host the fixture is registered under, which is what the transport keys its state by.
    private let host: String

    fileprivate init(baseURL: String, host: String) {
        self.baseURL = baseURL
        self.host = host
    }

    /// Everything this run's transport has answered, oldest first.
    var trace: [String] { ShareFixtureProtocol.trace(for: host) }

    /// The requests this run sent, which is what "nothing was asked of the backend" is measured by.
    var requests: [String] { trace.filter { $0.hasPrefix("request ") } }

    /// The events route's trace line for this run's job (ticket #359), in the exact shape the
    /// fixture transport records it. Every `ShareFixture` is made from an installed run, so
    /// the id is always there to read.
    var jobEventsTraceLine: String {
        let id = try! ShareFixtureProtocol.jobID(for: host)
        return "request GET /api/v1/lookup-jobs/\(id.uuidString.lowercased())/events"
    }

    /// How many of this run's streams the transport reported as stopped.
    var stoppedStreams: Int { trace.filter { $0 == "stop" }.count }

    func releasePreview() { ShareFixtureProtocol.releasePreview(for: host) }

    func releaseTerminal() { ShareFixtureProtocol.releaseTerminal(for: host) }

    func transport() -> URLSession { ShareFixtureProtocol.session(for: host) }
}

/// Register a fixture for a test of its own: the host is fresh, so its gates and its trace belong
/// to that test and to nothing else running in this process.
@MainActor
private func installFixture(_ mode: ShareFixtureMode = .generated) throws -> ShareFixture {
    let host = try ShareFixtureProtocol.install(mode: mode)
    return ShareFixture(baseURL: "https://\(host)", host: host)
}

/// A host no resolver can answer for, for the tests that build a session without ever asking it for
/// a request: the endpoint only has to be one the mobile policy accepts on this simulator.
private let fixtureHost = "https://fixture.invalid"

/// The route a submission opens with (ticket #359): the durable job's submit, in the exact
/// shape the fixture transport traces it. The events attach that follows names the shared
/// job's id, which ``ShareFixture/jobEventsTraceLine`` reads.
private let lookupTraceLine = "request POST /api/v1/lookup-jobs"

/// The settings and container one test's run shares, as a pair.
///
/// The container is injected and `isSharedAcrossProcesses` is set by hand, which is exactly how
/// `BackendSessionTests` proves cross-process sharing: an App Group entitlement needs a registered
/// group and a team, and passing one directory to two stores needs neither. `settings` is written
/// through `SettingsStore`, so the extension reads a value the app's own writer produced.
@MainActor
private func makeSharedStorage(_ settings: AppSettings? = AppSettings(baseURL: fixtureHost),
                               tag: String = UUID().uuidString) throws -> StorageLocations {
    let suite = "SharedTextLoaderTests.\(tag)"
    let defaults = UserDefaults(suiteName: suite)!
    defaults.removePersistentDomain(forName: suite)
    let container = FileManager.default.temporaryDirectory
        .appending(path: "SharedTextLoaderTests-\(tag)", directoryHint: .isDirectory)
    if let settings {
        try SettingsStore(defaults: defaults).save(settings)
    }
    return StorageLocations(defaults: defaults, containerURL: container,
                            isSharedAcrossProcesses: true)
}

/// The store a second Phrase Match process opens over the run's own container and backend scope:
/// reading through this type is what "the app can see it" means here.
@MainActor
private func makeAppStore(storage: StorageLocations, backendKey: String) throws -> SQLiteCardStore {
    try SQLiteCardStore(databaseURL: DatabaseLocation.databaseURL(containerURL: storage.containerURL),
                        backendKey: backendKey)
}

// MARK: - Shared text the host can hand over

/// An item provider holding `bytes` under `type` — the shape a host hands an attachment over in.
///
/// `NSData` rather than `Data`: `NSItemProvider`'s item initialiser takes an `NSSecureCoding`, which
/// `NSData` is and Swift's `Data` is not, and the provider hands these bytes back verbatim.
private func provider(_ bytes: Data, _ type: UTType) -> NSItemProvider {
    NSItemProvider(item: bytes as NSData, typeIdentifier: type.identifier)
}

/// A shared item carrying one plain-text attachment, the ordinary share of a selection.
private func plainTextItem(_ text: String) -> NSExtensionItem {
    let item = NSExtensionItem()
    item.attachments = [provider(Data(text.utf8), .plainText)]
    return item
}

/// A shared item that attaches nothing and states the selection in its own attributed text — the
/// shape a Notes share of a selection arrives in.
private func attributedItem(_ text: String, asTitle: Bool = false) -> NSExtensionItem {
    let item = NSExtensionItem()
    if asTitle {
        item.attributedTitle = NSAttributedString(string: text)
    } else {
        item.attributedContentText = NSAttributedString(string: text)
    }
    return item
}

/// A shared item whose one attachment is not text: the bytes are handed over under `type`.
private func attachmentItem(_ bytes: Data, type: UTType) -> NSExtensionItem {
    let item = NSExtensionItem()
    item.attachments = [provider(bytes, type)]
    return item
}

/// An item that both attaches the text and states it — the two representations of one selection.
private func duplicatedItem(_ text: String) -> NSExtensionItem {
    let item = attributedItem(text)
    item.attachments = [provider(Data(text.utf8), .plainText)]
    return item
}

/// An attachment that says it is plain text and then refuses to produce it.
private func failingProvider() -> NSItemProvider {
    let provider = NSItemProvider()
    provider.registerDataRepresentation(forTypeIdentifier: UTType.plainText.identifier,
                                        visibility: .all) { completion in
        completion(nil, NSError(domain: NSItemProvider.errorDomain, code: -1, userInfo: nil))
        return nil
    }
    return provider
}

// MARK: - Recording the run's ending

/// The `ShareRequests` seam's recorder: what the host was told, and with what error.
@MainActor
private final class RecordingRequests: ShareRequests {
    private(set) var completions = 0
    private(set) var cancellations: [any Error] = []

    func complete() { completions += 1 }

    func cancel(with error: any Error) { cancellations.append(error) }
}

/// Counts how often the closures a screen was built with ran.
private final class EndingRecorder {
    var done = 0
    var cancel = 0
}

/// A host context that records the acts performed on it, including the one act an extension
/// reaching for its containing app would use.
private final class RecordingExtensionContext: NSExtensionContext {
    private(set) var acts: [String] = []
    private(set) var cancelError: (any Error)?

    override func completeRequest(returningItems items: [Any]?,
                                  completionHandler: ((Bool) -> Void)?) {
        acts.append("complete")
        completionHandler?(false)
    }

    override func cancelRequest(withError error: any Error) {
        acts.append("cancel")
        cancelError = error
    }

    override func open(_ URL: URL, completionHandler: ((Bool) -> Void)?) {
        acts.append("open")
        completionHandler?(false)
    }
}

/// The run's own store behind a one-shot gate: reads pass straight through to the store behind it,
/// and a completion write parks inside this type until the test opens the gate.
///
/// Holding the write open is what makes the extension's two exits testable at the moment that
/// matters. An extension does not outlive its request — the host may end the process the moment it is
/// told the run finished — so an exit taken while the row is still on its way to storage has to wait
/// for it. Ungated, the row lands whenever the disk decides it should, and "the host was told after
/// the write" would be a guess about timing rather than something a test can put a button press in the
/// middle of.
private final class GatedWriteStore: CardStore, @unchecked Sendable {
    private let inner: any CardStore
    private let lock = NSLock()
    private var waiters: [CheckedContinuation<Void, Never>] = []
    private var isOpen = false
    private var attempts = 0

    init(wrapping inner: any CardStore) { self.inner = inner }

    /// How many completion writes have reached this store, which is how a test tells that the run's
    /// own write is the one being held.
    var writeAttempts: Int {
        lock.lock(); defer { lock.unlock() }
        return attempts
    }

    /// Let the held write finish, committing through to the store behind this one.
    func openWrite() {
        lock.lock()
        isOpen = true
        let pending = waiters
        waiters = []
        lock.unlock()
        for continuation in pending { continuation.resume() }
    }

    // The asynchronous methods need no locking of their own; the gate's sits in the two synchronous
    // helpers below, because `NSLock` is unavailable in asynchronous contexts.

    func card(id: UUID) async throws -> CardEnvelope? { try await inner.card(id: id) }

    func card(phrase: String) async throws -> CardEnvelope? { try await inner.card(phrase: phrase) }

    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) async throws {
        if !beginWrite() {
            await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                self.enqueue(continuation)
            }
        }
        try await inner.recordCompletion(card: card, submittedPhrase: submittedPhrase,
                                         completedAt: completedAt)
    }

    func upsert(_ card: CardEnvelope) async throws { try await inner.upsert(card) }

    func deviceHistory() async throws -> [DeviceHistoryEntry] { try await inner.deviceHistory() }

    func mergeServerHistory(_ page: HistoryPage) async throws {
        try await inner.mergeServerHistory(page)
    }

    func serverHistory() async throws -> [HistoryItem] { try await inner.serverHistory() }

    /// Count this write and report whether the gate is already open, so nothing has to suspend.
    private func beginWrite() -> Bool {
        lock.lock(); defer { lock.unlock() }
        attempts += 1
        return isOpen
    }

    /// Park `continuation` behind the gate, or release it at once if the gate opened between
    /// `beginWrite()` and here.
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
}

/// A controller for one run: the fixture transport as its session's transport, the shared text as
/// what the host shared, and a recorder in place of the host's context. `store` hands the run a store
/// of the test's own, which is how a completion write can be held open.
@MainActor
private func makeRun(storage: StorageLocations,
                     items: [NSExtensionItem],
                     fixture: ShareFixture,
                     store: (any CardStore)? = nil) -> (ShareViewController, RecordingRequests) {
    let requests = RecordingRequests()
    let controller = ShareViewController(storage: storage, transport: fixture.transport(), store: store)
    controller.sharedItems = items
    controller.requests = requests
    return (controller, requests)
}

/// A run taken to the moment its card is on screen and its completion write is parked inside the
/// extension's own store: the shared text read, the job submit and its events attach sent, both
/// fixture gates released, the write claimed and held, and nothing after it.
///
/// The store handed back is the gate: opening it is what lets a test see which side of the write the
/// host's act lands on.
@MainActor
private func runWithCompletionWriteHeld(_ fixture: ShareFixture, storage: StorageLocations) async throws
    -> (ShareViewController, RecordingRequests, GatedWriteStore, ShareFlow) {
    let backendKey = try #require(try BackendSession.backendKey(for: fixture.baseURL))
    let heldWrite = GatedWriteStore(wrapping: try makeAppStore(storage: storage, backendKey: backendKey))
    let (controller, requests) = makeRun(storage: storage,
                                         items: [plainTextItem(sharedPhrase)],
                                         fixture: fixture,
                                         store: heldWrite)
    controller.loadViewIfNeeded()
    try await waitUntil("the shared text to be read") { controller.sharedText == sharedPhrase }
    let screen = try #require(installedScreen(controller))
    let submit = try #require(submitAction(of: screen))
    let flow = try #require(controller.flow)

    submit()
    try await waitUntil("the extension's POST") { fixture.trace.contains(lookupTraceLine) }
    fixture.releasePreview()
    fixture.releaseTerminal()
    try await waitUntil("the lookup to complete") {
        if case .complete = flow.coordinator.state.lookup { return true }
        return false
    }
    try await waitUntil("the completion write to be under way") { heldWrite.writeAttempts == 1 }
    return (controller, requests, heldWrite, flow)
}

// MARK: - Reflection helpers

/// Every `String` reachable at any depth through a reflected value, walking stored properties and
/// opaque existentials alike (`LookupViewTests` walks `body` the same way; here the roots include
/// an `AnyView`, whose payload Mirror unwraps).
private func collectedStrings(in root: Any) -> Set<String> {
    var result = Set<String>()
    var budget = 500_000
    func walk(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200 else { return }
        budget -= 1
        if let string = value as? String {
            result.insert(string)
            return
        }
        for child in Mirror(reflecting: value).children {
            walk(child.value, depth: depth + 1)
        }
    }
    walk(root, depth: 0)
    return result
}

/// Every value of type `T` reachable at any depth through reflection.
private func nodes<T>(_ type: T.Type, in root: Any) -> [T] {
    var result: [T] = []
    var budget = 500_000
    func walk(_ value: Any, depth: Int) {
        guard budget > 0, depth < 200, result.count < 64 else { return }
        budget -= 1
        if let match = value as? T {
            result.append(match)
        }
        for child in Mirror(reflecting: value).children {
            walk(child.value, depth: depth + 1)
        }
    }
    walk(root, depth: 0)
    return result
}

/// The value stored under `label` anywhere in a reflected tree — how the tests reach the closures
/// a screen was built with, and the `@State`/`@Binding` storage behind its field.
private func stored<T>(_ label: String, _ type: T.Type, in root: Any) -> T? {
    var budget = 500_000
    func walk(_ value: Any, depth: Int) -> T? {
        guard budget > 0, depth < 200 else { return nil }
        budget -= 1
        for child in Mirror(reflecting: value).children {
            if child.label == label, let match = child.value as? T { return match }
            if let found = walk(child.value, depth: depth + 1) { return found }
        }
        return nil
    }
    return walk(root, depth: 0)
}

/// The lookup screen the run installed, read out of its hosting controller.
@MainActor
private func installedScreen(_ controller: ShareViewController) -> ShareLookupView? {
    guard let root = controller.hosted?.rootView else { return nil }
    return nodes(ShareLookupView.self, in: root).first
}

/// The problem screen the run installed, read out of its hosting controller.
@MainActor
private func installedProblem(_ controller: ShareViewController) -> ShareProblemView? {
    guard let root = controller.hosted?.rootView else { return nil }
    return nodes(ShareProblemView.self, in: root).first
}

/// The closure the installed screen's `PhraseInputView` submits with — the one door both the
/// keyboard's search key and the Look up button go through.
private func submitAction(of screen: ShareLookupView) -> (() -> Void)? {
    guard let input = nodes(PhraseInputView.self, in: screen.body).first else { return nil }
    return stored("onSubmit", (() -> Void).self, in: input)
}

/// Whether any collected string holds `fragment`.
private func hasText(_ strings: Set<String>, _ fragment: String) -> Bool {
    strings.contains { $0.contains(fragment) }
}

// MARK: - Async helpers

/// Run the main actor until `condition` holds, by yielding rather than sleeping a fixed time. The
/// bound is there to fail a run that never lands a state, not to measure one queued behind the other
/// suites sharing this process, so it is the same generous budget the app's own suites use.
@MainActor
private func waitUntil(_ what: String, iterations: Int = 3000,
                       _ condition: @MainActor @escaping () async throws -> Bool) async throws {
    for round in 0..<iterations {
        if try await condition() { return }
        await Task.yield()
        if round % 16 == 15 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
    if try await condition() { return }
    Issue.record("timed out waiting for \(what)")
}

/// Let everything already queued on the main actor run, so a "has not happened yet" check reads
/// over a quiet window rather than a single turn.
@MainActor
private func settle(rounds: Int = 30) async {
    for round in 0..<rounds {
        await Task.yield()
        if round % 4 == 3 { try? await Task.sleep(nanoseconds: 2_000_000) }
    }
}

/// The hook UIKit runs when the host takes the sheet away, called directly: this extension has one
/// screen and no navigation, and a test in the app-hosted process cannot ask a real host to dismiss
/// a sheet it is not showing.
@MainActor
private func hostTookTheSheetAway(_ controller: ShareViewController) {
    controller.viewDidDisappear(false)
}

// MARK: - Fixtures the loader and the screens are written against

/// The phrase from the ticket's worked example: a Notes selection shared into the extension.
private let sharedPhrase = "копаться в грязном белье"

/// A card the app's own store can put in the shared container ahead of an extension run.
private func seedCard() -> CardEnvelope {
    CardEnvelope(id: UUID(),
                 revision: 1,
                 updatedAt: Date(timeIntervalSince1970: 1_700_000_000),
                 provenance: CardProvenance(origin: .seed, provider: "fake",
                                            model: "fake-deterministic", promptVersion: "poc-1"),
                 content: CardContent(source: CardSource(phrase: sharedPhrase, language: "ru"),
                                      meaning: "To go through unpleasant private matters at length.",
                                      targets: [CardTarget(language: "de",
                                                          variants: [CardVariant(phrase: "Langsames Waschen",
                                                                                 register: "neutral",
                                                                                 closenessNote: "Nahe.",
                                                                                 example: "Ein Satz.")],
                                                          warnings: []),
                                                CardTarget(language: "en",
                                                          variants: [CardVariant(phrase: "to wash slowly",
                                                                                 register: "neutral",
                                                                                 closenessNote: "Near.",
                                                                                 example: "A sentence.")],
                                                          warnings: [])],
                                      usageNotes: [],
                                      origin: CardOrigin(status: "imagery", note: "Herkunft.")))
}

/// Text one code point past the admission limit `PhraseKey.maximumCodePoints` allows.
private let oversizedPhrase = String(repeating: "а", count: PhraseKey.maximumCodePoints + 1)

private func isIdle(_ state: LookupScreenState) -> Bool {
    if case .idle = state.lookup { return true }
    return false
}

private func isProvisional(_ state: LookupScreenState) -> Bool {
    if case .provisional = state.lookup { return true }
    return false
}

/// Whether the screen is showing a completed card, which is what a retired run keeps: retirement ends
/// an in-flight or provisional display at idle and leaves a finished result until the next submit.
private func isComplete(_ state: LookupScreenState) -> Bool {
    if case .complete = state.lookup { return true }
    return false
}

// MARK: - The shared text

/// The rule `SharedTextLoader` is written to: exactly one logical text item, taken from whichever
/// representation carries it, with a typed reason for every way a share falls short.
@MainActor
@Suite("SharedTextLoader")
struct SharedTextLoaderTests {

    /// AC2's first half: the one plain-text attachment comes back as the text it carries, byte for
    /// byte and as shared — the selection is what the field should show, and the app's own admission
    /// rule is what decides whether it may be submitted.
    @Test("AC2 One plain-text attachment loads as the shared text")
    func plainTextAttachmentLoadsAsTheSharedText() async throws {
        let text = try await SharedTextLoader.load(from: [plainTextItem(sharedPhrase)])
        #expect(text == sharedPhrase)

        // Shared with its trailing newline, not trimmed by the loader.
        let withNewline = try await SharedTextLoader.load(from: [plainTextItem("ёж\t\n")])
        #expect(withNewline == "ёж\t\n",
                "the loader returns the selection as shared; the field shows it and the admission rule judges it")
    }

    /// AC3: a host that attaches nothing and states the selection in the item's own attributed
    /// content text is a text share too.
    @Test("AC3 An item's own attributed text loads when nothing is attached")
    func attributedContentTextLoadsWhenNothingIsAttached() async throws {
        let text = try await SharedTextLoader.load(from: [attributedItem(sharedPhrase)])
        #expect(text == sharedPhrase)

        // Returned as shared, like the attachment's bytes: whitespace only decides that the item
        // carries something, it does not rewrite the selection the field then shows.
        let withNewline = try await SharedTextLoader.load(from: [attributedItem("ёж\t\n")])
        #expect(withNewline == "ёж\t\n",
                "the loader must not trim the attributed selection while leaving an attachment's alone")
    }

    /// The same attributed-text rule for the other attributed field an item carries: a title is a
    /// label on the body, so the content text wins where both are present and the title answers
    /// alone where there is no body.
    @Test("An attributed title loads when the item has no content text")
    func attributedTitleLoadsWhenThereIsNoContentText() async throws {
        let titleOnly = try await SharedTextLoader.load(from: [attributedItem("делать из мухи слона",
                                                                             asTitle: true)])
        #expect(titleOnly == "делать из мухи слона")

        let item = attributedItem(sharedPhrase)
        item.attributedTitle = NSAttributedString(string: "Phrase Match")
        let both = try await SharedTextLoader.load(from: [item])
        #expect(both == sharedPhrase, "the content text is the body and outranks the label")
    }

    /// The "do not count alternate representations twice" rule: one selection attached *and* stated
    /// in the item is one logical text item, not two, so the ordinary share is not refused.
    @Test("An attachment and the item's own text are one item, not two")
    func attachmentAndItemTextAreOneItem() async throws {
        let text = try await SharedTextLoader.load(from: [duplicatedItem(sharedPhrase)])
        #expect(text == sharedPhrase)
    }

    /// AC4 and the ticket's second example: two independent pieces of text are refused rather than
    /// concatenated or guessed at. A second entry in one item's `attachments` is a second thing, and
    /// so is a second item.
    @Test("AC4 Two independent pieces of shared text are refused")
    func twoIndependentTextItemsAreRefused() async throws {
        let twoAttachments = twoTextItem()
        #expect(try await refused { try await SharedTextLoader.load(from: [twoAttachments]) }
                == .multipleItems)

        let twoItems = [plainTextItem(sharedPhrase), plainTextItem("делать из мухи слона")]
        #expect(try await refused { try await SharedTextLoader.load(from: twoItems) } == .multipleItems)

        let twoAttributed = [attributedItem(sharedPhrase), attributedItem("делать из мухи слона")]
        #expect(try await refused { try await SharedTextLoader.load(from: twoAttributed) } == .multipleItems)
    }

    /// AC5's typed answer for an attachment that is not plain text — including RTF, which is text to
    /// a reader and is still outside the one type the extension accepts.
    @Test("AC5 A non-text attachment is refused")
    func nonTextAttachmentIsRefused() async throws {
        let png = Data([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])
        #expect(try await refused { try await SharedTextLoader.load(from: [attachmentItem(png, type: .png)]) }
                == .unsupportedAttachment)
        let rtf = "{\\rtf1\\ansi An attachment that is text to a reader.}".data(using: .utf8)!
        #expect(try await refused {
            try await SharedTextLoader.load(from: [attachmentItem(rtf, type: .rtf)])
        } == .unsupportedAttachment)
    }

    /// The share carried nothing to look up: no items at all, an item with neither attachment nor
    /// text, and a selection that is only whitespace.
    @Test("A share with no text says it carried none")
    func nothingSharedIsMissingText() async throws {
        #expect(try await refused { try await SharedTextLoader.load(from: []) } == .missingText)
        #expect(try await refused { try await SharedTextLoader.load(from: [NSExtensionItem()]) }
                == .missingText)
        #expect(try await refused { try await SharedTextLoader.load(from: [attributedItem("  \n\t ")]) }
                == .missingText)
        #expect(try await refused {
            try await SharedTextLoader.load(from: [attachmentItem(Data(), type: .plainText)])
        } == .missingText)
    }

    /// Text that arrives as bytes no encoding can read, and an attachment that refuses to produce
    /// its own plain text: both are the selection not coming through, which is `unreadableText`.
    @Test("Unreadable shared text is named as unreadable")
    func unreadableSharedTextIsNamed() async throws {
        let notUTF8 = Data([0xff, 0xfe, 0x41])
        #expect(try await refused {
            try await SharedTextLoader.load(from: [attachmentItem(notUTF8, type: .plainText)])
        } == .unreadableText)

        let item = NSExtensionItem()
        item.attachments = [failingProvider()]
        #expect(try await refused { try await SharedTextLoader.load(from: [item]) } == .unreadableText)
    }

    /// The oversized and control-character cases are not the loader's decisions: it hands the
    /// selection over as shared and `PhraseKey.isValid` — the app's own admission rule the submission
    /// goes through — is what refuses it. `ShareViewControllerTests` pins the refusal on screen.
    @Test("Oversized and awkward selections are returned as shared for the app's rule to judge")
    func oversizedAndAwkwardTextIsReturnedAsShared() async throws {
        let oversized = try await SharedTextLoader.load(from: [plainTextItem(oversizedPhrase)])
        #expect(oversized == oversizedPhrase)
        #expect(!PhraseKey.isValid(oversized), "161 code points is outside the app's own admission rule")

        let controls = try await SharedTextLoader.load(from: [plainTextItem("е\u{0007}ж")])
        #expect(controls == "е\u{0007}ж")
        #expect(!PhraseKey.isValid(controls), "a control character is outside it too")
    }
}

// MARK: - The run's composition

/// The extension's own session: the shared settings value read through `SettingsStore`, the
/// database resolved through `DatabaseLocation` for the same container, and the endpoint validated
/// by `BackendSession.make` — with nothing to look up against, and nothing shared to look up in,
/// answered before a lookup starts.
@MainActor
@Suite("ShareFlowFactory")
struct ShareFlowFactoryTests {

    /// The settings and the container the app wrote are what the extension runs on: the backend it
    /// looks up against, the target visibility the writer chose, and the database file inside the
    /// container the app opens too.
    @Test("The shared settings and container the app wrote build the extension's session")
    func sharedSettingsAndContainerBuildTheSession() async throws {
        let storage = try makeSharedStorage(AppSettings(baseURL: "https://PILOT.example.org/Tunnel/A",
                                                        targets: .german))
        let flow = try #require(try ShareFlowFactory.make(storage: storage))
        defer { flow.session.cancel() }

        let scopedKey = try BackendSession.backendKey(for: "https://PILOT.example.org/Tunnel/A")
        #expect(flow.targets == .german, "the visibility is the one stored beside the backend")
        #expect(flow.session.backendKey == scopedKey,
                "the session is scoped by the key `BackendSession` produces, not by the typed spelling")
        #expect(flow.session.backendKey.hasPrefix("https://pilot.example.org"),
                "the scope key is the normalized address")

        let databaseURL = try DatabaseLocation.databaseURL(containerURL: storage.containerURL)
        #expect(try await flow.session.store.card(phrase: sharedPhrase) == nil)
        #expect(FileManager.default.fileExists(atPath: databaseURL.path),
                "the extension opens the cache file inside the container the app writes")
        #expect(databaseURL.lastPathComponent == DatabaseLocation.databaseFileName)
    }

    /// AC10's setup half: with no backend stored, the run has nothing to look up with, and it says
    /// so before reading the shared text rather than inventing a backend of its own.
    @Test("AC10 An unset backend stops the run before any lookup")
    func unsetBackendStopsTheRun() throws {
        let storage = try makeSharedStorage(AppSettings(baseURL: nil, targets: .both))
        #expect(throws: ShareProblem.backendUnavailable) {
            _ = try ShareFlowFactory.make(storage: storage)
        }
    }

    /// A stored address this build's endpoint policy refuses reads as no backend, the same way
    /// `AppModel` reads it: the writer's text stays put for them to fix in Settings, and the
    /// extension does not rewrite what the app stored.
    @Test("A stored address this build refuses reads as no backend")
    func refusedStoredAddressReadsAsNoBackend() throws {
        let storage = try makeSharedStorage(AppSettings(baseURL: "http://pilot.example.org",
                                                        targets: .both))
        #expect(throws: ShareProblem.backendUnavailable) {
            _ = try ShareFlowFactory.make(storage: storage)
        }
        #expect(SettingsStore(defaults: storage.defaults).load().baseURL == "http://pilot.example.org",
                "the extension leaves the stored address alone")
    }

    /// The divergence guard: a process that only has private storage refuses to run a lookup there,
    /// because a card saved into a container the app never opens is a cache that looks shared and is
    /// not. `StorageLocations.isSharedAcrossProcesses` is the fact this decision reads.
    @Test("Private storage is refused instead of a divergent cache")
    func privateStorageIsRefused() throws {
        let privateStorage = StorageLocations(
            defaults: UserDefaults(suiteName: "SharedTextLoaderTests.private.\(UUID().uuidString)")!,
            containerURL: FileManager.default.temporaryDirectory
                .appending(path: "SharedTextLoaderTests-private-\(UUID().uuidString)",
                           directoryHint: .isDirectory),
            isSharedAcrossProcesses: false)

        #expect(throws: ShareProblem.sharedStorageUnavailable) {
            _ = try ShareFlowFactory.make(storage: privateStorage)
        }
        let untouchedFile = try DatabaseLocation.databaseURL(containerURL: privateStorage.containerURL)
        #expect(!FileManager.default.fileExists(atPath: untouchedFile.path),
                "refusing to run wrote no database of its own")
    }
}

// MARK: - The screen inside the sheet

/// The lookup surface the extension presents: the shared text in the app's own phrase field, the
/// app's own result surface under it, and the two controls that end the request — with nothing that
/// belongs to the app's own screens copied in.
@MainActor
@Suite("ShareLookupView", .serialized)
struct ShareLookupViewTests {

    /// AC7's composition half: the screen is `PhraseInputView` over `LookupResultView` over the
    /// coordinator it is handed, the target visibility travels to the reused result surface, Done and
    /// Cancel are its only controls, and rendering the screen asks for no lookup.
    @Test("AC7 The screen reuses the app's input, result surface and target visibility")
    func screenReusesTheAppsOwnViews() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL, targets: .english))
        let flow = try #require(try ShareFlowFactory.make(storage: storage,
                                                          transport: fixture.transport()))
        defer { flow.session.cancel() }

        let screen = ShareLookupView(initialPhrase: sharedPhrase,
                                     coordinator: flow.coordinator,
                                     targets: flow.targets,
                                     onDone: {}, onCancel: {})

        let body = screen.body
        let input = try #require(nodes(PhraseInputView.self, in: body).first,
                                 "the shared text goes into the app's own phrase field")
        let results = nodes(LookupResultView.self, in: body)
        #expect(results.count == 1, "the app's own result surface sits under the field exactly once")
        let result = try #require(results.first)
        #expect(result.targets == .english,
                "the visibility the writer chose in the app reaches the reused result surface")

        let strings = collectedStrings(in: body)
        #expect(strings.contains("share.done"), "Done must be identified")
        #expect(strings.contains("Done"), "Done must be visibly labelled")
        #expect(strings.contains("share.cancel"), "Cancel must be identified")
        #expect(strings.contains("Cancel"), "Cancel must be visibly labelled")
        #expect(hasText(collectedStrings(in: input.body), "lookup.submit"),
                "the Look up control must stay the one submission door")
        #expect(hasText(collectedStrings(in: input.body), "lookup.input"),
                "the field must keep the identifier the app's own screens use")

        // What the ticket leaves out of the extension stays out: the app's settings action, the
        // editor control, and the "stop this lookup and stay" control the sheet has no use for.
        #expect(!hasText(strings, "settings."), "settings belong to the app")
        #expect(!hasText(strings, "history"), "history belongs to the app")
        #expect(!strings.contains("card.edit"), "the editor belongs to the app")
        #expect(!strings.contains("lookup.cancel"), "both exits leave the sheet, so there is no stay control")

        // Rendering is not a submission.
        await settle()
        #expect(fixture.requests.isEmpty,
                "rendering the screen must send nothing: \(fixture.trace)")
    }

    /// The field the shared text lands in is the screen's own editable state, not a constant: the
    /// screen composes `PhraseInputView` with its own binding, exactly as `LookupView` does, and the
    /// submitted text is that state's value — which is what AC8's history row then keeps.
    @Test("The shared text prefills a field the writer can edit")
    func prefilledFieldIsEditable() throws {
        let source = try String(contentsOf: URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()          // ios/PhraseMatchTests
            .deletingLastPathComponent()          // ios
            .appendingPathComponent("PhraseMatchShare/ShareLookupView.swift"),
            encoding: .utf8)
        #expect(source.contains("PhraseInputView(phrase: $phrase)"),
                "the screen must hand the field its own editable state rather than a constant")
        #expect(!source.contains("PhraseInputView(phrase: .constant"),
                "a constant binding would leave the shared text uneditable")

        let screen = ShareLookupView(initialPhrase: sharedPhrase,
                                     coordinator: try idleCoordinator(),
                                     targets: .both,
                                     onDone: {}, onCancel: {})
        let field = try #require(stored("_phrase", State<String>.self, in: screen))
        #expect(field.wrappedValue == sharedPhrase, "the shared text is what the field starts from")
    }

    /// Done and Cancel are the controller's own acts, not local state changes: they are the closures
    /// the screen was built with, and calling one is what the pressed button does.
    @Test("Done and Cancel run the controller's own ending")
    func doneAndCancelRunTheControllersEnding() throws {
        let endings = EndingRecorder()
        let screen = ShareLookupView(initialPhrase: sharedPhrase,
                                     coordinator: try idleCoordinator(),
                                     targets: .both,
                                     onDone: { endings.done += 1 },
                                     onCancel: { endings.cancel += 1 })
        let body = screen.body

        let onDone = try #require(stored("onDone", (() -> Void).self, in: screen))
        let onCancel = try #require(stored("onCancel", (() -> Void).self, in: screen))
        #expect(hasText(collectedStrings(in: body), "Done"), "the button the closures are behind is on screen")
        #expect(hasText(collectedStrings(in: body), "Cancel"))
        onDone()
        onCancel()
        #expect(endings.done == 1, "Done must run the host-completion act")
        #expect(endings.cancel == 1, "Cancel must run the host-cancellation act")
    }
}

// MARK: - The run itself

/// One Share-extension run in the app-hosted test process: the text the host shared, the shared
/// storage resolved into a session, the screen installed over it, and the two acts that end it — all
/// driven through the contract's own stream fixtures, replayed for a host of the test's own.
@MainActor
@Suite("ShareViewController", .serialized)
struct ShareViewControllerTests {

    /// AC6: reading the settings and the shared text is local work only. The run's transport answers
    /// every request its session could make, so a trace with no request line in it is the proof that
    /// nothing left the process before the writer pressed Look up.
    @Test("AC6 Reading the shared text sends no request")
    func readingSharedTextSendsNoRequest() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, _) = makeRun(storage: storage,
                                      items: [plainTextItem(sharedPhrase)],
                                      fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()

        try await waitUntil("the shared text to be read") { controller.sharedText == sharedPhrase }
        let flow = try #require(controller.flow)
        let configuredKey = try BackendSession.backendKey(for: fixture.baseURL)
        #expect(flow.session.backendKey == configuredKey,
                "the run looks up against the endpoint the shared settings name")
        #expect(controller.problem == nil)
        await settle()
        #expect(fixture.requests.isEmpty,
                "loading must not reach the transport at all: \(fixture.trace)")
    }

    /// AC2 end to end: the attached selection lands in the installed screen's field, editable from
    /// there.
    @Test("AC2 A shared attachment prefills the installed screen")
    func sharedAttachmentPrefillsTheInstalledScreen() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, _) = makeRun(storage: storage,
                                      items: [plainTextItem(sharedPhrase)],
                                      fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()

        try await waitUntil("the lookup screen to be installed") { installedScreen(controller) != nil }
        let screen = try #require(installedScreen(controller))
        let field = try #require(stored("_phrase", State<String>.self, in: screen))
        #expect(field.wrappedValue == sharedPhrase,
                "the shared text must be what the writer's field shows")
        #expect(controller.sharedText == sharedPhrase)
        #expect(controller.children.count == 1, "a run installs exactly one screen")
    }

    /// AC3 end to end, for the other shape a share of a selection arrives in.
    @Test("AC3 An attributed share prefills the installed screen")
    func attributedSharePrefillsTheInstalledScreen() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, _) = makeRun(storage: storage,
                                      items: [attributedItem(sharedPhrase)],
                                      fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()

        try await waitUntil("the lookup screen to be installed") { installedScreen(controller) != nil }
        let screen = try #require(installedScreen(controller))
        let field = try #require(stored("_phrase", State<String>.self, in: screen))
        #expect(field.wrappedValue == sharedPhrase)
    }

    /// A share that is not one usable text ends on the screen that says which kind of wrong it was,
    /// with no session lookup behind it and no request sent.
    @Test("AC4 AC5 A share the loader refuses shows its own reason")
    func refusedShareShowsItsOwnReason() async throws {
        let cases: [(NSExtensionItem, SharedTextError)] = [
            (twoTextItem(), .multipleItems),
            (attachmentItem(Data([0x89, 0x50, 0x4e, 0x47]), type: .png), .unsupportedAttachment),
        ]
        for (item, error) in cases {
            let fixture = try installFixture()
            let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
            let (controller, _) = makeRun(storage: storage,
                                          items: [item],
                                          fixture: fixture)
            defer { controller.flow?.session.cancel() }
            controller.loadViewIfNeeded()

            try await waitUntil("the problem screen for \(error)") { installedProblem(controller) != nil }
            let problem = try #require(installedProblem(controller))
            let shown = ShareProblem.sharedText(error)
            #expect(problem.problem == shown)
            #expect(controller.flow != nil, "the run is configured; only the share failed")
            let strings = collectedStrings(in: problem.body)
            #expect(strings.contains(shown.headline), "the screen names the reason the loader gave")
            #expect(strings.contains(shown.detail))
            #expect(strings.contains("share.done"), "the writer needs a way out of the sheet")
            #expect(!strings.contains("lookup.input"), "no lookup is offered for a share there is no text in")
            #expect(fixture.requests.isEmpty, "a refused share must never start a lookup")
        }
    }

    /// AC7 and AC2 together at the far end of the admission rule: a share longer than the app's own
    /// 160-code-point limit prefills the field, and pressing Look up is what refuses it — with no
    /// request sent, because the app's rule refuses it first.
    @Test("AC7 An oversized share prefills and is refused by the app's own rule on submission")
    func oversizedShareIsRefusedOnSubmissionByTheAppsRule() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, _) = makeRun(storage: storage,
                                      items: [plainTextItem(oversizedPhrase)],
                                      fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()

        try await waitUntil("the oversized text to prefill") { installedScreen(controller) != nil }
        let screen = try #require(installedScreen(controller))
        let field = try #require(stored("_phrase", State<String>.self, in: screen))
        #expect(field.wrappedValue == oversizedPhrase)

        let flow = try #require(controller.flow)
        let submit = try #require(submitAction(of: screen))
        submit()
        try await waitUntil("the submission to be refused") { flow.coordinator.state.failure == .invalidInput }
        #expect(flow.coordinator.state.cachedCard == nil,
                "a refused submission reads nothing: there is no phrase to read a cache for")
        await settle()
        #expect(fixture.trace.isEmpty,
                "refused input must not reach the transport at all: \(fixture.trace)")
    }

    /// AC7's submission half and AC6's explicit half: the field's one submission path is the
    /// coordinator's `submit`, it is the pressed control that opens it, and each press earns exactly
    /// one lookup.
    @Test("AC7 Pressing Look up submits once through the coordinator")
    func lookUpPressSubmitsOnceThroughTheCoordinator() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, requests) = makeRun(storage: storage,
                                             items: [plainTextItem(sharedPhrase)],
                                             fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()

        try await waitUntil("the shared text to be read") { controller.sharedText == sharedPhrase }
        let screen = try #require(installedScreen(controller))
        let submit = try #require(submitAction(of: screen))
        let flow = try #require(controller.flow)
        let posts = { fixture.trace.filter { $0 == lookupTraceLine }.count }
        #expect(posts() == 0, "reading the text started nothing: \(fixture.trace)")

        submit()
        try await waitUntil("the first lookup's request") { posts() == 1 }
        #expect(flow.coordinator.state.isRefreshing, "the submission is on screen as progress")

        submit()
        try await waitUntil("the second lookup's request") { posts() == 2 }
        #expect(posts() == 2,
                "one press is one lookup; a second press replaces the first rather than adding to it")

        controller.finishWithCancellation()
        #expect(requests.cancellations.count == 1)
    }

    /// AC8, the ticket's worked example end to end: Notes' text is shared, the writer presses Look
    /// up inside the sheet, the fixture completes the lookup, and the row it earns is the app's own
    /// device history — read back through a second store over the same container and the same
    /// backend scope, with the submitted text kept as it was shared.
    @Test("AC8 A completed extension lookup becomes device history the app can read")
    func completedExtensionLookupBecomesHistoryTheAppCanRead() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, requests) = makeRun(storage: storage,
                                             items: [plainTextItem(sharedPhrase)],
                                             fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()

        try await waitUntil("the shared text to be read") { controller.sharedText == sharedPhrase }
        let screen = try #require(installedScreen(controller))
        let submit = try #require(submitAction(of: screen))
        let flow = try #require(controller.flow)

        submit()
        try await waitUntil("the extension's POST") { fixture.trace.contains(lookupTraceLine) }
        fixture.releasePreview()
        fixture.releaseTerminal()
        try await waitUntil("the lookup to complete") {
            if case .complete = flow.coordinator.state.lookup { return true }
            return false
        }
        try await waitUntil("the completion to be written") {
            try await flow.session.store.deviceHistory().count == 1
        }
        // The save clearing its own slot is what makes the act below run in this turn rather than
        // after a wait, so this test states that the slot is empty before it presses Done. Waiting
        // for it here rather than assuming keeps the assertion off the race between two queued
        // main-actor continuations.
        try await waitUntil("the coordinator to offer nothing pending") {
            flow.coordinator.pendingCompletionSave == nil
        }

        controller.finishWithCompletion()
        #expect(requests.completions == 1, "Done returns the writer to their app")
        #expect(fixture.trace.filter { $0 == lookupTraceLine }.count == 1,
                "the history row came from the extension's own one POST: \(fixture.trace)")

        let app = try makeAppStore(storage: storage, backendKey: flow.session.backendKey)
        let history = try await app.deviceHistory()
        #expect(history.count == 1)
        #expect(history[0].phrase == sharedPhrase, "the entry shows the phrase as it was shared")
        let card = try await app.card(phrase: sharedPhrase)
        #expect(card != nil, "the card the lookup resolved to is readable offline in the app's store")
        #expect(card?.id == history[0].cardID,
                "the entry opens the very card the completion stored")
    }

    /// AC8 and AC11 on the one path the app never has to take: the card has arrived and the writer
    /// presses Done while the history row it earned is still on its way to storage. An extension does
    /// not outlive its request — the host may end this process as soon as it is told the run ended —
    /// so the act waits for the write the run already claimed, and the row the writer waited a moment
    /// for is the app's own device history, written by the extension's own single POST.
    @Test("AC8 AC11 Done waits for a completion write the run already claimed")
    func doneWaitsForACompletionWriteTheRunAlreadyClaimed() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, requests, heldWrite, flow) =
            try await runWithCompletionWriteHeld(fixture, storage: storage)
        defer { flow.session.cancel() }

        #expect(requests.completions == 0 && requests.cancellations.isEmpty,
                "nothing has been asked of the host before Done")

        controller.finishWithCompletion()
        #expect(requests.completions == 0,
                "Done ended the run underneath a write that had not reached storage")
        #expect(isComplete(flow.coordinator.state),
                "Done took the card the lookup earned off the screen it is leaving")
        #expect(flow.coordinator.pendingCompletionSave == nil,
                "retiring the run left a second exit something to wait for")
        await settle()
        #expect(requests.completions == 0, "the act stayed held while the write was still parked")

        heldWrite.openWrite()
        try await waitUntil("the host to be told the run is over") { requests.completions == 1 }
        #expect(requests.cancellations.isEmpty, "Done reports no cancellation")
        #expect(fixture.trace.filter { $0 == lookupTraceLine }.count == 1,
                "the row the writer waited for came from the extension's own one POST: \(fixture.trace)")

        let app = try makeAppStore(storage: storage, backendKey: flow.session.backendKey)
        let history = try await app.deviceHistory()
        #expect(history.count == 1, "the write the run waited for is not in the app's device history")
        #expect(history.first?.phrase == sharedPhrase, "the entry shows the phrase as it was shared")
    }

    /// Cancel takes the same wait, because the same order of events is real: the writer backs out
    /// while a completed lookup's row is still being written. Retirement never cancels a claimed
    /// write, so the run waits for it and then tells the host, and the row survives the writer leaving.
    @Test("AC11 Cancel waits for a completion write the run already claimed")
    func cancelWaitsForACompletionWriteTheRunAlreadyClaimed() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, requests, heldWrite, flow) =
            try await runWithCompletionWriteHeld(fixture, storage: storage)
        defer { flow.session.cancel() }

        controller.finishWithCancellation()
        #expect(requests.cancellations.isEmpty,
                "Cancel ended the run underneath a write that had not reached storage")
        #expect(isComplete(flow.coordinator.state),
                "Cancel took the card the lookup earned off the screen it is leaving")
        #expect(flow.coordinator.pendingCompletionSave == nil,
                "retiring the run left a second exit something to wait for")

        heldWrite.openWrite()
        try await waitUntil("the host to be told the writer backed out") {
            requests.cancellations.count == 1
        }
        let error = (try #require(requests.cancellations.first)) as NSError
        #expect(error.domain == NSCocoaErrorDomain && error.code == NSUserCancelledError,
                "the host is still told the writer backed out, in cancelRequest's own domain")
        #expect(requests.completions == 0, "Cancel reports no completion")

        let app = try makeAppStore(storage: storage, backendKey: flow.session.backendKey)
        #expect(try await app.deviceHistory().count == 1,
                "the row a completed lookup earned outlives the writer backing out")
    }

    /// AC9: the cache the app filled is what the extension reads. The device cannot reach the
    /// backend — the fixture transport answers every request as a device with no connection — so the
    /// lookup fails retryably and the stored card is what the writer is shown beside that failure,
    /// with nothing written by the read.
    @Test("AC9 The cache the app filled stays readable when the backend cannot be reached")
    func cachedCardIsReadableOffline() async throws {
        let fixture = try installFixture(.offline)
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let seed = seedCard()
        let backendKey = try #require(try BackendSession.backendKey(for: fixture.baseURL))
        let app = try makeAppStore(storage: storage, backendKey: backendKey)
        try await app.upsert(seed)

        let (controller, _) = makeRun(storage: storage,
                                      items: [plainTextItem(sharedPhrase)],
                                      fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()
        try await waitUntil("the shared text to be read") { controller.sharedText == sharedPhrase }

        let screen = try #require(installedScreen(controller))
        let submit = try #require(submitAction(of: screen))
        let flow = try #require(controller.flow)
        submit()
        try await waitUntil("the cached card beside an offline failure") {
            flow.coordinator.state.failure == .offline && flow.coordinator.state.cachedCard == seed
        }

        let shown = ShareLookupView(initialPhrase: sharedPhrase,
                                    coordinator: flow.coordinator,
                                    targets: flow.targets,
                                    onDone: {}, onCancel: {})
        let result = try #require(nodes(LookupResultView.self, in: shown.body).first,
                                   "the reused result surface is what shows the stored card")
        let strings = collectedStrings(in: result.body)
        #expect(strings.contains("lookup.cached"),
                "the stored card must be on screen as the device's own copy")
        #expect(hasText(strings, "Saved on this device"))

        #expect(try await app.deviceHistory().isEmpty, "an offline read writes no submission")
        #expect(try await app.card(phrase: sharedPhrase) == seed, "an offline read changes nothing")
        #expect(fixture.requests == [lookupTraceLine],
                "the offline verdict came from the transport, not from an injected flag: \(fixture.trace)")
        #expect(fixture.trace.contains("fail offline"))
    }

    /// AC12's deterministic delayed generation, and the terminal-failure shape beside it: the stream
    /// stays open with nothing handed back until the fixture releases its frames, and `error.sse` ends
    /// a lookup with the backend's own code — which writes nothing.
    @Test("AC12 Delayed generation and a terminal failure are both exercised on the fixture")
    func delayedGenerationAndTerminalFailure() async throws {
        // Delayed generation: the request is out, the stream is open, and no card has arrived.
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, _) = makeRun(storage: storage,
                                      items: [plainTextItem(sharedPhrase)],
                                      fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()
        try await waitUntil("the shared text to be read") { controller.sharedText == sharedPhrase }
        let screen = try #require(installedScreen(controller))
        let submit = try #require(submitAction(of: screen))
        let flow = try #require(controller.flow)

        submit()
        try await waitUntil("the events stream to be open") {
            fixture.trace.contains(fixture.jobEventsTraceLine)
                && fixture.trace.contains("respond 200")
        }
        #expect(flow.coordinator.state.isRefreshing, "progress is on screen while generation runs")
        await settle(rounds: 60)
        #expect(fixture.trace == [lookupTraceLine, "respond 201",
                                  fixture.jobEventsTraceLine, "respond 200", "deliver accepted"],
                "generation is held back behind the two gates over a bounded quiet window")

        fixture.releasePreview()
        try await waitUntil("the provisional card") { isProvisional(flow.coordinator.state) }
        fixture.releaseTerminal()
        try await waitUntil("the completed card") {
            if case .complete = flow.coordinator.state.lookup { return true }
            return false
        }
        #expect(fixture.trace == [lookupTraceLine, "respond 201",
                                  fixture.jobEventsTraceLine, "respond 200",
                                  "deliver accepted", "deliver preview", "deliver complete"],
                "the frames leave in fixture order, each behind its own gate")
        controller.finishWithCompletion()

        // A terminal failure: the backend's own code, kept as it arrived, and nothing written.
        let failing = try installFixture(.lookupError)
        let failingStorage = try makeSharedStorage(AppSettings(baseURL: failing.baseURL))
        let (failedController, _) = makeRun(storage: failingStorage,
                                            items: [plainTextItem(sharedPhrase)],
                                            fixture: failing)
        defer { failedController.flow?.session.cancel() }
        failedController.loadViewIfNeeded()
        try await waitUntil("the second run's text to be read") { failedController.sharedText == sharedPhrase }
        let failedScreen = try #require(installedScreen(failedController))
        let failedSubmit = try #require(submitAction(of: failedScreen))
        let failedFlow = try #require(failedController.flow)
        failedSubmit()
        failing.releaseTerminal()
        try await waitUntil("the backend's own refusal") {
            failedFlow.coordinator.state.failure == .generation(code: "unsupported_phrase", retryable: false)
        }
        #expect(failing.trace.last == "deliver lookup_error", "the fixture's terminal frame answered")
        #expect(failedFlow.coordinator.state.cachedCard == nil)

        let shown = ShareLookupView(initialPhrase: sharedPhrase,
                                    coordinator: failedFlow.coordinator,
                                    targets: failedFlow.targets,
                                    onDone: {}, onCancel: {})
        let shownResult = try #require(nodes(LookupResultView.self, in: shown.body).first)
        #expect(!collectedStrings(in: shownResult.body).contains("lookup.complete"),
                "a failed lookup has no completed card")
        let failure = try #require(nodes(FailureView.self, in: shownResult.body).first,
                                   "the refusal is what the writer is shown")
        #expect(failure.failure == .generation(code: "unsupported_phrase", retryable: false),
                "the backend's code and its own retryable flag are kept as they arrived")
        let failureStrings = collectedStrings(in: failure.body)
        #expect(failureStrings.contains("failure.message"), "the backend's message is what the writer reads")
        #expect(!failureStrings.contains("lookup.retry"),
                "a non-retryable refusal offers no retry — the fixture says retryable: false")

        let app = try makeAppStore(storage: failingStorage, backendKey: failedFlow.session.backendKey)
        #expect(try await app.deviceHistory().isEmpty, "a failed lookup writes no history")
        failedController.finishWithCompletion()
    }

    /// AC11 and AC12 together on the path no button runs: generation is still running when the host
    /// takes the sheet away, so the run's work is retired, the transport reports the cancelled
    /// stream, the preview that never landed is not persisted, and the host is told nothing — it
    /// already left.
    @Test("AC11 AC12 A host dismissal during generation retires the lookup and persists nothing")
    func hostDismissalDuringGenerationRetiresWorkAndPersistsNothing() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, requests) = makeRun(storage: storage,
                                             items: [plainTextItem(sharedPhrase)],
                                             fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()
        try await waitUntil("the shared text to be read") { controller.sharedText == sharedPhrase }
        let screen = try #require(installedScreen(controller))
        let submit = try #require(submitAction(of: screen))
        let flow = try #require(controller.flow)

        submit()
        try await waitUntil("the stream to be open") { fixture.trace.contains(lookupTraceLine) }
        fixture.releasePreview()
        try await waitUntil("the provisional card") { isProvisional(flow.coordinator.state) }

        hostTookTheSheetAway(controller)
        try await waitUntil("the cancelled stream to be reported") { fixture.stoppedStreams == 1 }
        #expect(fixture.stoppedStreams == 1, "one running lookup is retired once: \(fixture.trace)")
        #expect(isIdle(flow.coordinator.state), "a dismissed run ends its display at idle")
        #expect(requests.completions == 0 && requests.cancellations.isEmpty,
                "the host took the sheet away, so the extension reports no act of its own")

        let app = try makeAppStore(storage: storage, backendKey: flow.session.backendKey)
        #expect(try await app.deviceHistory().isEmpty, "a cancelled lookup writes no history")
        #expect(try await app.card(phrase: sharedPhrase) == nil,
                "provisional content is content, not a completion: nothing reached storage")
    }

    /// AC11 and the exactly-once rule on the path Done runs: the preview on screen is retired and
    /// left unpersisted, the host is completed once, and the host's own dismissal that follows
    /// cannot cancel the same request a second time.
    @Test("AC11 Done during generation retires the lookup once, returns once, and persists nothing")
    func doneDuringGenerationRetiresOnceAndPersistsNothing() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, requests) = makeRun(storage: storage,
                                             items: [plainTextItem(sharedPhrase)],
                                             fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()
        try await waitUntil("the shared text to be read") { controller.sharedText == sharedPhrase }
        let screen = try #require(installedScreen(controller))
        let submit = try #require(submitAction(of: screen))
        let flow = try #require(controller.flow)

        submit()
        try await waitUntil("the stream to be open") { fixture.trace.contains(lookupTraceLine) }
        fixture.releasePreview()
        try await waitUntil("the provisional card") { isProvisional(flow.coordinator.state) }
        #expect(fixture.stoppedStreams == 0, "nothing has been retired yet")

        controller.finishWithCompletion()
        #expect(requests.completions == 1, "Done is the run's one completion")
        #expect(requests.cancellations.isEmpty, "Done does not also report a cancellation")
        #expect(isIdle(flow.coordinator.state), "Done retires the lookup the writer is leaving")
        try await waitUntil("the cancelled stream to be reported") { fixture.stoppedStreams == 1 }

        hostTookTheSheetAway(controller)
        await settle()
        #expect(requests.completions == 1, "a dismissal after Done adds no second act")
        #expect(requests.cancellations.isEmpty)
        #expect(fixture.stoppedStreams == 1,
                "the running lookup is cancelled exactly once, however many doors are walked through")

        let app = try makeAppStore(storage: storage, backendKey: flow.session.backendKey)
        #expect(try await app.deviceHistory().isEmpty)
        #expect(try await app.card(phrase: sharedPhrase) == nil)
    }

    /// Cancel backs out the way the host expects: `cancelRequest(withError:)` with the standard
    /// user-cancelled error, the running lookup retired, nothing persisted.
    @Test("Cancel backs out of the request with the user-cancelled error")
    func cancelBacksOutOfTheRequest() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
        let (controller, requests) = makeRun(storage: storage,
                                             items: [plainTextItem(sharedPhrase)],
                                             fixture: fixture)
        defer { controller.flow?.session.cancel() }
        controller.loadViewIfNeeded()
        try await waitUntil("the shared text to be read") { controller.sharedText == sharedPhrase }
        let screen = try #require(installedScreen(controller))
        let submit = try #require(submitAction(of: screen))
        let flow = try #require(controller.flow)

        submit()
        try await waitUntil("the stream to be open") { fixture.trace.contains(lookupTraceLine) }
        fixture.releasePreview()
        try await waitUntil("the provisional card") { isProvisional(flow.coordinator.state) }

        controller.finishWithCancellation()
        #expect(requests.completions == 0)
        let error = (try #require(requests.cancellations.first)) as NSError
        #expect(error.domain == NSCocoaErrorDomain && error.code == NSUserCancelledError,
                "the host is told the writer backed out, in the domain cancelRequest expects")
        #expect(isIdle(flow.coordinator.state))
        try await waitUntil("the cancelled stream to be reported") { fixture.stoppedStreams == 1 }

        let app = try makeAppStore(storage: storage, backendKey: flow.session.backendKey)
        #expect(try await app.deviceHistory().isEmpty)
        #expect(try await app.card(phrase: sharedPhrase) == nil)
    }

    /// AC10 on screen: a device with nothing configured is sent to the app that configures it, the
    /// session is never built, and the shared text is never even loaded for a lookup that cannot run.
    @Test("AC10 An unconfigured device is directed to the app's own Settings")
    func unconfiguredDeviceIsDirectedToTheAppsSettings() async throws {
        let fixture = try installFixture()
        let storage = try makeSharedStorage(AppSettings(baseURL: nil, targets: .both))
        let (controller, requests) = makeRun(storage: storage,
                                             items: [plainTextItem(sharedPhrase)],
                                             fixture: fixture)
        controller.loadViewIfNeeded()

        #expect(controller.problem == .backendUnavailable)
        #expect(controller.flow == nil, "no session is built for a device with no backend")
        #expect(controller.sharedText == nil, "there is nothing to prefill a lookup for")

        let problem = try #require(installedProblem(controller))
        let strings = collectedStrings(in: problem.body)
        #expect(hasText(strings, "PhraseMatch"), "the writer must be told which app to open")
        #expect(hasText(strings, "Settings"), "and which screen inside it to use")
        #expect(strings.contains("share.done"), "the sheet still needs a way out")
        #expect(!strings.contains("lookup.input"), "and no empty lookup in its place")

        let onDone = try #require(stored("onDone", (() -> Void).self, in: problem))
        onDone()
        #expect(requests.completions == 1, "the problem screen's Done returns the writer to their app")
        #expect(fixture.trace.isEmpty, "an unconfigured run sends nothing at all: \(fixture.trace)")
    }

    /// The shared-storage answer, and the divergence it prevents: a process whose only container is
    /// its own says so instead of running a lookup whose cache the app would never see.
    @Test("A run with no shared container says so instead of building its own store")
    func missingSharedStorageIsNamed() async throws {
        let fixture = try installFixture()
        let suite = "SharedTextLoaderTests.private.\(UUID().uuidString)"
        let container = FileManager.default.temporaryDirectory
            .appending(path: "SharedTextLoaderTests-private-\(UUID().uuidString)",
                       directoryHint: .isDirectory)
        let storage = StorageLocations(defaults: UserDefaults(suiteName: suite)!,
                                       containerURL: container,
                                       isSharedAcrossProcesses: false)
        try SettingsStore(defaults: storage.defaults).save(AppSettings(baseURL: fixture.baseURL))

        let (controller, _) = makeRun(storage: storage,
                                      items: [plainTextItem(sharedPhrase)],
                                      fixture: fixture)
        controller.loadViewIfNeeded()

        #expect(controller.problem == .sharedStorageUnavailable)
        #expect(controller.flow == nil)
        let problem = try #require(installedProblem(controller))
        let strings = collectedStrings(in: problem.body)
        #expect(hasText(strings, "container"), "the writer is told what the extension could not open")
        #expect(!strings.contains("lookup.input"))
        let untouchedFile = try DatabaseLocation.databaseURL(containerURL: container)
        #expect(!FileManager.default.fileExists(atPath: untouchedFile.path),
                "refusing to run opened no database of its own")
        #expect(fixture.trace.isEmpty,
                "a run that refused itself asked the backend for nothing: \(fixture.trace)")
    }

    /// AC14 at the seam: the only acts this extension performs on its host are the two the ticket
    /// names, and the act an extension reaching for its containing app would use is never taken.
    @Test("AC14 The host is asked to complete or cancel, and is never asked to open anything")
    func hostActsAreCompleteAndCancelOnly() throws {
        let context = RecordingExtensionContext()
        let host = HostRequests { context }

        host.complete()
        host.cancel(with: ShareViewController.cancellationError)

        #expect(context.acts == ["complete", "cancel"],
                "the run ends one way or the other: \(context.acts)")
        let error = (try #require(context.cancelError)) as NSError
        #expect(error.domain == NSCocoaErrorDomain && error.code == NSUserCancelledError)
        #expect(!context.acts.contains("open"),
                "the extension never asks the host to open a URL on its behalf")
    }
}

// MARK: - The extension as built

/// One share shaped the way the host's activation rule reads it: `extensionItems` holding items,
/// each with `attachments` whose providers carry `registeredTypeIdentifiers`, and the item's own
/// `attributedContentText` when the host states the selection instead of attaching it.
///
/// Only the nesting and the UTI strings matter: the rule counts attachments and asks whether their
/// identifiers conform to a type, so a payload is whatever the key needs to be. An absent key is
/// read as "the item has none of that", which is what a share that attached nothing looks like.
private func share(attaching typeIdentifiers: [String] = [],
                   attributedText: String? = nil) -> [String: Any] {
    var item: [String: Any] = [:]
    if !typeIdentifiers.isEmpty {
        item["attachments"] = [["registeredTypeIdentifiers": typeIdentifiers]]
    }
    if let attributedText {
        item["attributedContentText"] = NSAttributedString(string: attributedText)
    }
    return ["extensionItems": [item]]
}

/// The declaration and the wiring a host needs, read from this build and from the project that
/// produces it: the embedded product, its Info.plist, the App Group both processes ask for, and the
/// absence of a developer team anything here depends on.
@MainActor
@Suite("PhraseMatchShare declaration")
struct ShareExtensionDeclarationTests {

    /// AC1: the host embeds `PhraseMatchShare`, and what it embeds is a share extension whose
    /// principal class is this ticket's view controller, with a text-only activation rule and the
    /// containing app's own transport settings — all of it from a simulator build signed with no team.
    @Test("AC1 The host embeds a share extension declared for the text it accepts")
    func embeddedExtensionIsDeclaredForTheSharePoint() throws {
        let appex = Bundle.main.bundleURL
            .appendingPathComponent("PlugIns")
            .appendingPathComponent("PhraseMatchShare.appex")
        let info = try #require(NSDictionary(contentsOf: appex.appendingPathComponent("Info.plist"))
            as? [String: Any], "the app bundle must carry the embedded extension at \(appex.lastPathComponent)")

        let extensionInfo = try #require(info["NSExtension"] as? [String: Any])
        #expect(extensionInfo["NSExtensionPointIdentifier"] as? String == "com.apple.share-services")
        #expect(extensionInfo["NSExtensionPrincipalClass"] as? String
                == "PhraseMatchShare.ShareViewController",
                "the principal class must be the extension's own view controller")
        #expect(info["CFBundleIdentifier"] as? String == "dev.phrasematch.ios.share")
        #expect(info["CFBundleExecutable"] as? String == "PhraseMatchShare")
        #expect(FileManager.default.isReadableFile(
            atPath: appex.appendingPathComponent("PhraseMatchShare").path))

        let attributes = try #require(extensionInfo["NSExtensionAttributes"] as? [String: Any])
        let rule = try #require(attributes["NSExtensionActivationRule"] as? String)
        #expect(rule.contains("UTI-CONFORMS-TO \"public.plain-text\""),
                "the rule must admit plain text and everything conforming to it")
        #expect(rule.contains("attributedContentText"),
                "and the share that states the selection in the item's own attributed text")
        #expect(!rule.contains("public.image") && !rule.contains("public.url"),
                "a text-only rule must not admit an image or a link")
        #expect(rule.contains("SUBQUERY"), "the rule must hold for the items a share carries")

        // The rule is the contract between the host and this extension, and the host reads it as an
        // NSPredicate *before* the extension is ever started: a rule that does not parse, or that
        // admits the wrong shares, keeps Phrase Match out of the share sheet while every test that
        // builds a `ShareViewController` by hand still passes. Parsing the copy that was embedded
        // and running it over share-shaped items is what closes that gap. A rule the parser cannot
        // read raises an Objective-C exception out of `NSPredicate(format:)` rather than throwing a
        // Swift error, so a malformed rule fails this test loudly instead of passing quietly.
        let activation = NSPredicate(format: rule)
        #expect(activation.evaluate(with: share(attaching: ["public.plain-text", "public.text"])),
                "a plain-text attachment must be offered to the extension")
        #expect(activation.evaluate(with: share(attaching: ["public.utf8-plain-text"])),
                "and the utf8 spelling a selection arrives under")
        #expect(activation.evaluate(with: share(attributedText: sharedPhrase)),
                "and a share that states the selection in the item's own attributed text")
        #expect(!activation.evaluate(with: share(attaching: ["public.png", "public.image"])),
                "an image-only share is not a lookup this extension can do")
        #expect(!activation.evaluate(with: share(attaching: ["public.url"])),
                "and neither is a link-only share")

        // The transport rules, because the extension is a separate bundle and iOS reads only its own
        // Info.plist: without these keys a backend the app may reach — a development build's
        // loopback backend, or a Mac's plain-http .local or LAN address that the endpoint policy
        // accepts — is refused in the sheet the moment the writer presses Look up. Same scope as the
        // app's own, which is the address that has to keep working here.
        let transport = try #require(info["NSAppTransportSecurity"] as? [String: Any],
                                     "the embedded extension gets no transport exception by inheritance")
        let appTransport = try #require(Bundle.main.infoDictionary?["NSAppTransportSecurity"] as? [String: Any],
                                        "the app bundle must carry the exception the extension copies")
        #expect((transport as NSDictionary) == (appTransport as NSDictionary),
                "the sheet must accept exactly the backend addresses the app accepts")
        #expect(transport["NSAllowsArbitraryLoads"] == nil,
                "and must not re-admit plain http for every host")
        #expect(transport["NSAllowsLocalNetworking"] as? Bool == true,
                "simulator LAN http that the endpoint policy accepts must not fail at ATS in the sheet")
        let domains = try #require(transport["NSExceptionDomains"] as? [String: Any],
                                   "no exception domains for the development hosts")
        #expect(Set(domains.keys) == Set(["127.0.0.1", "localhost"]))
        for host in ["127.0.0.1", "localhost"] {
            let domain = try #require(domains[host] as? [String: Any], "no domain for \(host)")
            #expect(domain["NSExceptionAllowsInsecureHTTPLoads"] as? Bool == true)
        }

        let reason = try #require(info["NSLocalNetworkUsageDescription"] as? String,
                                  "the extension needs its own explanation for local network access")
        #expect(!reason.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
    }

    /// AC1's entitlement half, and the reason one group string matters: the app and the extension
    /// declare the same App Group and nothing else, neither commits a team or a profile, and the
    /// project carries no team for any target — which is why the simulator build needs no paid team.
    @Test("AC1 Both processes declare one shared App Group and no team")
    func bothProcessesDeclareTheSameAppGroup() throws {
        let iosDirectory = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()      // ios/PhraseMatchTests
            .deletingLastPathComponent()      // ios

        let appGroups = try ["PhraseMatch/PhraseMatch.entitlements",
                            "PhraseMatchShare/PhraseMatchShare.entitlements"].map { name in
            let url = iosDirectory.appendingPathComponent(name)
            let plist = try #require(NSDictionary(contentsOf: url) as? [String: Any],
                                    "\(name) must be readable")
            #expect(Set(plist.keys.compactMap { $0 as? String })
                    == Set(["com.apple.security.application-groups"]),
                    "\(name) must declare this one entitlement and nothing else")
            let groups = try #require(plist["com.apple.security.application-groups"] as? [String])
            #expect(groups == [DatabaseLocation.appGroupIdentifier],
                    "\(name) must declare the group `DatabaseLocation` names")
            return groups
        }
        #expect(appGroups[0] == appGroups[1], "the two processes must ask for the same group")

        let project = try String(contentsOf: iosDirectory.appendingPathComponent(
            "PhraseMatch.xcodeproj/project.pbxproj"), encoding: .utf8)
        #expect(!project.contains("DEVELOPMENT_TEAM"),
                "no target may pin a hard-coded developer team")
        #expect(!project.contains("PROVISIONING_PROFILE"),
                "no target may pin a provisioning profile")
    }

    /// AC14, read off the extension's own sources: it never names the containing app's lifecycle,
    /// never asks to be opened in it, and the only host acts it can take are the two the host offers.
    @Test("AC14 The extension sources launch nothing and open nothing in the containing app")
    func extensionSourcesLaunchNothing() throws {
        let shareDirectory = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()      // ios/PhraseMatchTests
            .deletingLastPathComponent()      // ios
            .appendingPathComponent("PhraseMatchShare", isDirectory: true)
        let forbidden = ["UIApplication", "openURL", "NSExtensionApplication",
                         "canOpenURL", "launchServices", "Scene"]

        for name in ["ShareViewController.swift", "ShareLookupView.swift", "SharedTextLoader.swift"] {
            let source = try String(contentsOf: shareDirectory.appendingPathComponent(name),
                                    encoding: .utf8)
            for symbol in forbidden {
                #expect(!source.contains(symbol),
                        "\(name) reaches for \(symbol): the extension has no containing app to reach for")
            }
        }

        let controller = try String(contentsOf: shareDirectory
            .appendingPathComponent("ShareViewController.swift"), encoding: .utf8)
        #expect(controller.contains("completeRequest(returningItems:"),
                "Done must go through the host's own completion")
        #expect(controller.contains("cancelRequest(withError:"),
                "Cancel must go through the host's own cancellation")
    }
}

// MARK: - Shared helpers used by more than one suite

/// The typed reason `SharedTextLoader` refused a share with. An error of any other type escapes and
/// fails the test, so a wrong-shaped refusal cannot pass by being unrecognised.
@MainActor
private func refused(_ body: () async throws -> String) async throws -> SharedTextError {
    do {
        _ = try await body()
    } catch let error as SharedTextError {
        return error
    }
    Issue.record("the share was accepted, but the test expects a refusal")
    return .missingText
}

/// A shared item with two independent plain-text attachments.
private func twoTextItem() -> NSExtensionItem {
    let item = NSExtensionItem()
    item.attachments = [provider(Data(sharedPhrase.utf8), .plainText),
                        provider(Data("делать из мухи слона".utf8), .plainText)]
    return item
}

/// A coordinator with nothing running, over storage of its own: enough to build a screen when the
/// test is about the screen rather than about a lookup.
@MainActor
private func idleCoordinator() throws -> LookupCoordinator {
    let fixture = try installFixture()
    let storage = try makeSharedStorage(AppSettings(baseURL: fixture.baseURL))
    let flow = try ShareFlowFactory.make(storage: storage, transport: fixture.transport())
    flow.session.cancel()
    return flow.coordinator
}
