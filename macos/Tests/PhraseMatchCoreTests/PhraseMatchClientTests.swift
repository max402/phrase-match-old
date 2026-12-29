import Foundation
#if canImport(Darwin)
// `setenv`/`unsetenv` for the `PHRASEMATCH_BASE_URL` override tests.
import Darwin
#endif
// `@testable` for the internal initializer that carries the shortened
// resource deadline and the redirect-allowance control: both stay out of
// the public API, and for `configuredResourceTimeout` and
// `configuredRequestTimeout`, the timeout intervals the client's own session
// carries.
@testable import PhraseMatchCore
import Testing

// MARK: - Mock transport

/// A `URLProtocol` whose behaviour is supplied per test through a static
/// handler. The handler receives the request and the protocol instance, which
/// exposes response-control methods so tests can either answer immediately
/// (`respond`) or stream in controlled pieces (`beginResponse`/`write`/`end`).
private final class MockURLProtocol: URLProtocol, @unchecked Sendable {
    typealias Handler = @Sendable (URLRequest, MockURLProtocol) -> Void

    nonisolated(unsafe) static var handler: Handler?
    nonisolated(unsafe) static var recordedRequests: [URLRequest] = []

    static func reset() {
        handler = nil
        recordedRequests = []
    }

    private let lock = NSLock()
    private var finished = false
    private var stopped = false

    /// The error reported when the transport is torn down mid-response.
    /// Foundation names a transfer the caller cancelled `.cancelled` whatever
    /// reason the transport happened to name, so a test can set this to a
    /// connection-failure code to show that the cancellation outcome does not
    /// depend on the transport's wording (ticket #62, AC4). Set it from the
    /// handler, which runs before any teardown.
    var teardownError: any Error = URLError(.cancelled)

    /// True once `stopLoading` ran: the transport observed cancellation or
    /// teardown of the network task.
    var didStop: Bool {
        lock.lock(); defer { lock.unlock() }
        return stopped
    }

    /// True once `urlProtocolDidFinishLoading` ran: the response completed
    /// normally, rather than being cancelled or failed mid-flight.
    var didComplete: Bool {
        lock.lock(); defer { lock.unlock() }
        return finished
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        Self.recordedRequests.append(request)
        guard let handler = Self.handler else {
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
            return
        }
        handler(request, self)
    }

    override func stopLoading() {
        lock.lock()
        let alreadyFinished = finished
        stopped = true
        lock.unlock()
        if !alreadyFinished {
            client?.urlProtocol(self, didFailWithError: teardownError)
        }
    }

    // MARK: Response control (safe from the test thread)

    func respond(status: Int, headers: [String: String], body: Data) {
        beginResponse(status: status, headers: headers)
        write(body)
        end()
    }

    func beginResponse(status: Int, headers: [String: String]) {
        guard let client, let url = request.url else { return }
        let response = HTTPURLResponse(
            url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers
        )!
        client.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    }

    /// Report a redirect through Foundation's `URLProtocolClient` redirect
    /// callback, so the session runs its real redirect handling and consults
    /// the task delegate's `willPerformHTTPRedirection` — a 3xx merely
    /// delivered via `didReceive` bypasses that callback entirely. The
    /// redirect is then answered with the 3xx itself and completion: a
    /// rejecting delegate makes that the response the task completes with,
    /// and the destination URL is requested only if the redirect is followed.
    func redirect(to destination: URL, status: Int) {
        guard let client, let url = request.url else { return }
        let redirectResponse = HTTPURLResponse(
            url: url, statusCode: status, httpVersion: "HTTP/1.1",
            headerFields: ["Location": destination.absoluteString]
        )!
        client.urlProtocol(self, wasRedirectedTo: URLRequest(url: destination),
                           redirectResponse: redirectResponse)
        client.urlProtocol(self, didReceive: redirectResponse, cacheStoragePolicy: .notAllowed)
        end()
    }

    func write(_ data: Data) {
        // A write after teardown or completion is a no-op: the session no
        // longer accepts data for this task.
        lock.lock()
        let isDone = stopped || finished
        lock.unlock()
        if isDone { return }
        // ObjC `URLProtocol:didLoadData:` imports as `urlProtocol(_:didLoad:)`.
        client?.urlProtocol(self, didLoad: data)
    }

    func end() {
        lock.lock()
        finished = true
        lock.unlock()
        client?.urlProtocolDidFinishLoading(self)
    }

    /// Fail the response mid-stream (broken transport, deadline expiry).
    func fail(_ error: any Error) {
        lock.lock()
        let alreadyFinished = finished
        finished = true
        lock.unlock()
        if !alreadyFinished {
            client?.urlProtocol(self, didFailWithError: error)
        }
    }

    /// The request body, whether URLSession handed it over as `httpBody` or
    /// as an input stream.
    static func body(of request: URLRequest) -> Data? {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return nil }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 8192)
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: buffer.count)
            if count <= 0 { break }
            data.append(contentsOf: buffer[0..<count])
        }
        return data
    }
}

/// Thread-safe handoff of a streaming mock instance from the transport
/// thread to the test.
private final class StreamBox: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: MockURLProtocol?

    func store(_ proto: MockURLProtocol) {
        lock.lock(); stored = proto; lock.unlock()
    }

    var value: MockURLProtocol? {
        lock.lock(); defer { lock.unlock() }
        return stored
    }
}

/// Thread-safe collection of stream events for the consumer task.
private final class EventBox: @unchecked Sendable {
    private let lock = NSLock()
    private var events: [ServerEvent] = []
    private var error: (any Error)?

    func append(_ event: ServerEvent) {
        lock.lock(); events.append(event); lock.unlock()
    }

    func setError(_ error: any Error) {
        lock.lock(); self.error = error; lock.unlock()
    }

    var all: [ServerEvent] {
        lock.lock(); defer { lock.unlock() }
        return events
    }

    var lastError: (any Error)? {
        lock.lock(); defer { lock.unlock() }
        return error
    }
}

/// Thread-safe outcome handoff for an awaited call that a test must keep
/// feeding data to while it is in flight.
private final class CallBox: @unchecked Sendable {
    private let lock = NSLock()
    private var storedError: (any Error)?
    private var completed = false

    func complete(error: (any Error)?) {
        lock.lock(); storedError = error; completed = true; lock.unlock()
    }

    var error: (any Error)? {
        lock.lock(); defer { lock.unlock() }
        return storedError
    }

    var isDone: Bool {
        lock.lock(); defer { lock.unlock() }
        return completed
    }
}

/// A one-shot pause/resume gate. `wait()` suspends until `open()` is called;
/// task cancellation does not release the waiter — the point is to resume an
/// already-cancelled consumer deterministically.
private final class Gate: @unchecked Sendable {
    private let lock = NSLock()
    private var opened = false
    private var waiter: CheckedContinuation<Void, Never>?

    func wait() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            lock.lock()
            if opened {
                lock.unlock()
                continuation.resume()
                return
            }
            waiter = continuation
            lock.unlock()
        }
    }

    func open() {
        lock.lock()
        opened = true
        let pending = waiter
        waiter = nil
        lock.unlock()
        pending?.resume()
    }
}

// MARK: - Fixture and mock helpers

/// Resolve a shared contract fixture by repository-relative path.
///
/// `#filePath` is `<repo>/macos/Tests/PhraseMatchCoreTests/<this file>`;
/// stripping four path components reaches the repository root.
private func fixtureURL(_ relativePath: String) -> URL {
    var dir = (#filePath as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    return URL(fileURLWithPath: dir).appendingPathComponent(relativePath)
}

private func fixtureData(_ relativePath: String) throws -> Data {
    try Data(contentsOf: fixtureURL(relativePath))
}

/// Split an SSE fixture into per-frame byte chunks (each chunk is one
/// `event:`/`data:` pair plus its blank line), comments included, so tests can
/// push frames into a stream one at a time.
private func fixtureFrameChunks(_ name: String,
                                directory: String = "contract/fixtures/wire") throws -> [Data] {
    let text = try String(contentsOf: fixtureURL("\(directory)/\(name)"),
                          encoding: .utf8)
    var chunks: [Data] = []
    var current = ""
    for line in text.components(separatedBy: "\n") {
        if line.isEmpty {
            if !current.isEmpty {
                chunks.append(Data((current + "\n").utf8))
                current = ""
            }
        } else {
            current += line + "\n"
        }
    }
    if !current.isEmpty {
        chunks.append(Data((current + "\n").utf8))
    }
    return chunks
}

private func makeClient(resourceDeadline: TimeInterval = PhraseMatchClient.resourceDeadline,
                        rejectsRedirects: Bool = true,
                        baseURLString: String = "http://127.0.0.1:8080",
                        lookupTransport: LookupTransport = .requestStream,
                        deviceToken: @escaping DeviceTokenProvider = DeviceToken.ephemeral,
                        accountCredential: @escaping AccountCredentialProvider = { nil },
                        onAccountRejected: @escaping AccountRejectionHandler = { _ in }
) throws -> PhraseMatchClient {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [MockURLProtocol.self]
    let session = URLSession(configuration: configuration)
    return try PhraseMatchClient(baseURLString: baseURLString,
                                 session: session,
                                 resourceDeadline: resourceDeadline,
                                 rejectsRedirects: rejectsRedirects,
                                 lookupTransport: lookupTransport,
                                 deviceToken: deviceToken,
                                 accountCredential: accountCredential,
                                 onAccountRejected: onAccountRejected)
}

/// The credentials a job submit's 401 reported through
/// `onAccountRejected`, in order.
private final class RejectionBox: @unchecked Sendable {
    private let lock = NSLock()
    private var recorded: [String] = []

    func record(_ credential: String) {
        lock.lock()
        recorded.append(credential)
        lock.unlock()
    }

    var all: [String] {
        lock.lock()
        defer { lock.unlock() }
        return recorded
    }
}

/// A client built from a validated `ClientConfiguration` — the path a mobile
/// build takes — on the suite's mock transport, with one deadline per
/// operation instead of the macOS single resource deadline.
private func makeConfiguredClient(
    baseURLString: String = "http://127.0.0.1:8080",
    policy: EndpointPolicy = .loopbackOnly,
    lookupDeadline: TimeInterval = PhraseMatchClient.resourceDeadline,
    requestDeadline: TimeInterval = PhraseMatchClient.resourceDeadline
) throws -> PhraseMatchClient {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [MockURLProtocol.self]
    return try PhraseMatchClient(
        configuration: ClientConfiguration(baseURLString: baseURLString,
                                           policy: policy,
                                           lookupDeadline: lookupDeadline,
                                           requestDeadline: requestDeadline),
        session: URLSession(configuration: configuration)
    )
}

/// The body the mock answers a card GET or PUT with: the `make-mountain`
/// fixture content at `revision`, so the shape is the contract's own.
private func cardEnvelopeBody(revision: Int) throws -> Data {
    let content = try JSONDecoder().decode(
        CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
    )
    let contentJSON = String(data: try WireCoding.makeEncoder().encode(content), encoding: .utf8)!
    return Data("""
    {"id":"\(cardID.uuidString)","revision":\(revision),"updatedAt":"2026-12-11T13:00:00Z",\
    "provenance":{"origin":"generated","provider":"fake","model":"fake-deterministic","promptVersion":"poc-1"},\
    "content":\(contentJSON)}
    """.utf8)
}

/// The card endpoint path as a configured client with the base path `/pm`
/// serves it: the configured prefix plus the contract path.
private let configuredCardPath = "/pm/api/v1/cards/\(cardID.uuidString.lowercased())"

/// The percent-encoded path Foundation reports for a URL.
///
/// `URL.path` is the *decoded* spelling, so it cannot tell an escaped
/// separator kept as path content (`/Deep%2FValue`) apart from a real path
/// separator (`/Deep/Value`) — both decode to `/Deep/Value`. Darwin's `URL`
/// publishes no `percentEncodedPath` of its own, so the spelling that left the
/// client is read back through `URLComponents`.
private func encodedPath(of url: URL?) -> String? {
    guard let url, let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
    else { return nil }
    return components.percentEncodedPath
}

/// The 412 body a stale save is answered with.
private let staleRevisionBody = Data("""
{"code":"stale_revision","message":"The card changed since it was loaded.","retryable":true}
""".utf8)

/// Poll `condition` until true or the timeout expires; returns whether it held.
private func waitUntil(_ condition: @Sendable () -> Bool, timeout: Duration = .seconds(10)) async -> Bool {
    let deadline = ContinuousClock.now + timeout
    while !condition() {
        if ContinuousClock.now >= deadline { return false }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    return true
}

private let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!

// MARK: - Durable job fixtures (ticket #283)

/// The device token the job-transport tests present on every job call.
private let jobDeviceToken =
    "b1af4d9c0e5a4f7891ab2cd34ef567890123456789abcdef0123456789abcdef0"

/// The `jobId` and `status` members of the shared job submit document.
private struct JobSubmitDocument: Decodable {
    let jobId: UUID
    let status: String
}

/// The shared submit document `contract/fixtures/mvp/job-submit.json`
/// with its decoded `jobId`.
private func jobSubmitDocument() throws -> (data: Data, jobId: UUID) {
    let data = try fixtureData("contract/fixtures/mvp/job-submit.json")
    let document = try JSONDecoder().decode(JobSubmitDocument.self, from: data)
    return (data, document.jobId)
}

/// A client on the suite's mock transport with the job transport on,
/// behind the `/pm` prefix, presenting `jobDeviceToken`.
private func makeJobClient(baseURLString: String = "http://127.0.0.1:8080/pm",
                           resourceDeadline: TimeInterval = PhraseMatchClient.resourceDeadline,
                           accountCredential: @escaping AccountCredentialProvider = { nil },
                           onAccountRejected: @escaping AccountRejectionHandler = { _ in }
) throws -> PhraseMatchClient {
    try makeClient(resourceDeadline: resourceDeadline,
                   baseURLString: baseURLString,
                   lookupTransport: .jobs,
                   deviceToken: { jobDeviceToken },
                   accountCredential: accountCredential,
                   onAccountRejected: onAccountRejected)
}

private func utcDate(year: Int, month: Int, day: Int, hour: Int, minute: Int,
                     second: Int, nanos: Int = 0) -> Date {
    var components = DateComponents()
    components.year = year
    components.month = month
    components.day = day
    components.hour = hour
    components.minute = minute
    components.second = second
    components.nanosecond = nanos
    components.timeZone = TimeZone(identifier: "UTC")
    return Calendar(identifier: .gregorian).date(from: components)!
}

/// Fractional-second timestamps are compared with a microsecond tolerance.
///
/// `WireDate.parse` keeps the full 0–9-digit fraction (T-011b), so a
/// six-digit fixture fraction such as `.412377` decodes exactly; the
/// tolerance only absorbs the `Double` representation of the instant (a
/// few ulps at ~1.8e9 s is under 1e-6). A millisecond tolerance would
/// have passed a fraction truncated to `.412` (3.8e-4 off); 1e-6 still
/// catches that and any wrong second.
private func datesEqual(_ a: Date, _ b: Date) -> Bool {
    abs(a.timeIntervalSince1970 - b.timeIntervalSince1970) < 1e-6
}

// MARK: - Request-size fixtures
//
// The 32 KiB request cap (plan §4) counts *bytes of the body*; the field
// caps count *Unicode code points*. Multibyte text is what lets a document
// satisfy every field rule and still be refused, so these fixtures are
// multibyte on purpose: `ё`/`ü`-bearing tags and U+1F998 KANGAROO (one
// scalar, four UTF-8 bytes) for the bulk.

/// 400 code points — the longest note the contract allows — of 4-byte text,
/// i.e. 1,600 UTF-8 bytes. `tag` is the ASCII head that keeps otherwise
/// identical notes distinguishable, and never pushes the total past 400.
private func longNote(_ tag: String = "") -> String {
    tag + String(repeating: "\u{1F998}", count: 400 - tag.count)
}

/// 160 code points — the longest phrase the contract allows — of 4-byte
/// text, i.e. 640 UTF-8 bytes. The ASCII tag keeps each phrase distinct,
/// which the no-duplicate rule requires within a target.
private func longPhrase(_ tag: String) -> String {
    tag + " " + String(repeating: "\u{1F998}", count: 160 - tag.count - 1)
}

/// One target whose lists are filled to the requested sizes with
/// max-length multibyte text.
private func multibyteTarget(language: String,
                             variants: Int,
                             warnings: Int) -> CardTarget {
    let variantTag = language == "de" ? "variante" : "variant"
    let warningTag = language == "de" ? "warnung" : "caution"
    return CardTarget(
        language: language,
        variants: (1...variants).map { index in
            CardVariant(phrase: longPhrase("\(variantTag) \(index)"),
                        register: "idiomatic",
                        closenessNote: longNote("closeness "),
                        example: longNote("example "))
        },
        warnings: (1...warnings).map { index in
            CardWarning(phrase: longPhrase("\(warningTag) \(index)"),
                        note: longNote("warning "))
        }
    )
}

/// A draft that satisfies every length, count, duplicate, and control
/// character rule the editor and the backend enforce, and still encodes to
/// more than the 32 KiB the request cap allows: three variants and three
/// warnings per target, four usage notes, and a maximum-length note in every
/// note-shaped field.
func makeOversizedContent() -> CardContent {
    CardContent(
        source: CardSource(phrase: "делать из мухи слона", language: "ru"),
        meaning: longNote("meaning "),
        targets: [
            multibyteTarget(language: "de", variants: 3, warnings: 3),
            multibyteTarget(language: "en", variants: 3, warnings: 3),
        ],
        usageNotes: (1...4).map { index in longNote("usage note \(index) ") },
        origin: CardOrigin(status: "imagery", note: longNote("origin "))
    )
}

/// `makeOversizedContent()` at two variants and one warning per target: the
/// same kind of document, comfortably inside the byte cap. The control that
/// the size check is a cap and not a refusal to save anything at all.
func makeFittingContent() -> CardContent {
    CardContent(
        source: CardSource(phrase: "делать из мухи слона", language: "ru"),
        meaning: longNote("meaning "),
        targets: [
            multibyteTarget(language: "de", variants: 2, warnings: 1),
            multibyteTarget(language: "en", variants: 2, warnings: 1),
        ],
        usageNotes: (1...4).map { index in longNote("usage note \(index) ") },
        origin: CardOrigin(status: "imagery", note: longNote("origin "))
    )
}

// MARK: - Tests

@Suite(.serialized) struct PhraseMatchClientTests {
    init() {
        MockURLProtocol.reset()
    }

    // MARK: Base URL validation

    @Test func baseURLMustBeLoopbackHTTP() throws {
        for raw in ["http://127.0.0.1:8080", "http://localhost:8080",
                    "http://127.0.0.1:1", "https://[::1]:8443"] {
            #expect(throws: Never.self) {
                _ = try PhraseMatchClient.validatedBaseURL(raw)
            }
        }
        for raw in ["http://example.com:8080", "ftp://127.0.0.1:8080",
                    "http://192.168.1.10:8080", "",
                    // A query or fragment on the override would otherwise
                    // swallow the endpoint path appended to it.
                    "http://127.0.0.1:8080/?debug=1",
                    "http://localhost:8080/base#frag"] {
            do {
                _ = try PhraseMatchClient.validatedBaseURL(raw)
                Issue.record("expected invalidBaseURL for \(raw)")
            } catch PhraseMatchClientError.invalidBaseURL(let rejected) {
                #expect(rejected == raw)
            }
        }
        #expect(PhraseMatchClient.defaultBaseURLString == "http://127.0.0.1:8080")
        #expect(PhraseMatchClient.resourceDeadline == 12)
    }

    /// Endpoint paths are built through `URLComponents`: an override with a
    /// path prefix keeps it, and the contract path always lands in the path.
    @Test func endpointPathsAreBuiltThroughURLComponents() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [MockURLProtocol.self]
        let session = URLSession(configuration: configuration)
        let client = try PhraseMatchClient(baseURLString: "http://127.0.0.1:8080/prefix/",
                                           session: session)
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json"],
                          body: Data("{}".utf8))
        }
        _ = try? await client.fetchCard(id: cardID)
        let recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(recorded.url?.path == "/prefix/api/v1/cards/\(cardID.uuidString.lowercased())")
        #expect(recorded.url?.query == nil)
        #expect(recorded.url?.fragment == nil)
    }

    /// `PHRASEMATCH_BASE_URL` still selects the base URL when the caller does
    /// not name one, an explicit argument still wins over it, and a bad value
    /// is refused at init — which is what makes the app fall back to its
    /// `not_configured` state instead of guessing an endpoint.
    @Test func environmentOverrideStillSelectsTheBaseURL() throws {
        setenv(PhraseMatchClient.baseURLEnvironmentKey, "http://127.0.0.1:9999/pm", 1)
        defer { unsetenv(PhraseMatchClient.baseURLEnvironmentKey) }

        let fromEnvironment = try PhraseMatchClient()
        #expect(fromEnvironment.baseURL.absoluteString == "http://127.0.0.1:9999/pm")

        // The explicit argument outranks the override, as before.
        let explicit = try PhraseMatchClient(baseURLString: "http://localhost:8080")
        #expect(explicit.baseURL.absoluteString == "http://localhost:8080")

        // A non-loopback override is still a configuration error.
        setenv(PhraseMatchClient.baseURLEnvironmentKey, "https://pilot.example.org", 1)
        #expect(throws: PhraseMatchClientError.invalidBaseURL("https://pilot.example.org")) {
            _ = try PhraseMatchClient()
        }
    }

    /// With the override absent the macOS defaults apply unchanged: the
    /// loopback backend and the twelve-second resource deadline for every
    /// operation.
    @Test func unsetEnvironmentKeepsTheLoopbackDefaultAndTheTwelveSecondDefault() throws {
        unsetenv(PhraseMatchClient.baseURLEnvironmentKey)
        let client = try PhraseMatchClient()
        #expect(client.baseURL.absoluteString == PhraseMatchClient.defaultBaseURLString)
        #expect(PhraseMatchClient.defaultBaseURLString == "http://127.0.0.1:8080")
        #expect(PhraseMatchClient.resourceDeadline == 12)
        // Both operations on the default paths keep the twelve-second budget,
        // which is what both of the session's timeout intervals then carry.
        #expect(client.configuredResourceTimeout == 12)
        #expect(client.configuredRequestTimeout == 12)
    }

    // MARK: Configured client (ticket #62 / GH-57)

    /// A configured endpoint keeps its path prefix and the contract path is
    /// appended to it — `https://pilot.example.org/pm` plus a lookup is
    /// `POST /pm/api/v1/lookups` — while each request carries its own
    /// operation's idle timeout: 120 s for the lookup stream, 15 s for a
    /// single JSON request.
    @Test func configuredClientKeepsTheBasePathAndSetsAnIdleTimeoutPerOperation() async throws {
        let client = try makeConfiguredClient(baseURLString: "https://pilot.example.org/pm/",
                                              policy: .mobile,
                                              lookupDeadline: 120,
                                              requestDeadline: 15)
        #expect(client.baseURL.absoluteString == "https://pilot.example.org/pm")
        let card = try cardEnvelopeBody(revision: 4)
        let card5 = try cardEnvelopeBody(revision: 5)

        // Lookup: POST, under the prefix, on the lookup idle timeout.
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 503,
                          headers: ["Content-Type": "application/json"],
                          body: Data("""
                          {"code":"storage_failure","message":"Try again.","retryable":true}
                          """.utf8))
        }
        do {
            for try await _ in client.lookup(phrase: "делать из мухи слона") {}
            Issue.record("expected the typed 503")
        } catch let error as PhraseMatchClientError {
            guard case .http(503, .some(let envelope)) = error else {
                Issue.record("expected .http(503), got \(error)"); return
            }
            #expect(envelope.code == "storage_failure")
        }
        // `percentEncodedPath` is the spelling that must survive: `URL.path`
        // is decoded, so it cannot tell an escaped separator kept as path
        // content apart from a real one (see the escaped-prefix test below).
        var recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "POST")
        #expect(encodedPath(of: recorded.url) == "/pm/api/v1/lookups")
        #expect(recorded.value(forHTTPHeaderField: "Accept") == "text/event-stream")
        #expect(recorded.timeoutInterval == 120)

        // Card GET: on the JSON idle timeout, under the same prefix.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"4\""],
                          body: card)
        }
        let fetched = try await client.fetchCard(id: cardID)
        #expect(fetched.card.revision == 4)
        recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(encodedPath(of: recorded.url) == configuredCardPath)
        #expect(recorded.timeoutInterval == 15)

        // History GET: same budget.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json"],
                          body: Data(#"{"items":[],"nextBefore":null}"#.utf8))
        }
        _ = try await client.fetchHistory(limit: 20)
        recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(encodedPath(of: recorded.url) == "/pm/api/v1/history")
        #expect(recorded.url?.query == "limit=20")
        #expect(recorded.timeoutInterval == 15)

        // Card PUT: same budget, still one request.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"5\""],
                          body: card5)
        }
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let saved = try await client.saveCard(id: cardID, revision: 4, content: content)
        #expect(saved.card.revision == 5)
        recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "PUT")
        #expect(encodedPath(of: recorded.url) == configuredCardPath)
        #expect(recorded.timeoutInterval == 15)
        #expect(MockURLProtocol.recordedRequests.count == 1)
    }

    /// The session the client builds for itself lifts *both* of its timeout
    /// intervals to the longest of the two operation deadlines.
    /// `timeoutIntervalForResource` is a ceiling on the whole transfer, so it
    /// must cover a full lookup even though a JSON request is cut off far
    /// earlier; `timeoutIntervalForRequest` matters for the same reason a more
    /// restrictive session policy outranks a request's own `timeoutInterval` —
    /// at Foundation's sixty-second default it would cap a lookup configured
    /// for 120 seconds at 60 seconds of waiting for data. Neither interval ever
    /// decides which operation ends first (the per-request idle timeouts and the
    /// client-side race do), and the macOS default paths keep both at the
    /// twelve-second ceiling.
    @Test func productionSessionTimeoutsCoverTheLongestOperation() throws {
        let mobile = try PhraseMatchClient(configuration: ClientConfiguration(
            baseURLString: "https://pilot.example.org",
            policy: .mobile,
            lookupDeadline: 120,
            requestDeadline: 15
        ))
        #expect(mobile.configuredResourceTimeout == 120)
        #expect(mobile.configuredRequestTimeout == 120)

        // The other way round: the longest operation is the JSON budget.
        let inverted = try PhraseMatchClient(configuration: ClientConfiguration(
            baseURLString: "https://pilot.example.org",
            policy: .mobile,
            lookupDeadline: 15,
            requestDeadline: 120
        ))
        #expect(inverted.configuredResourceTimeout == 120)
        #expect(inverted.configuredRequestTimeout == 120)

        let mac = try PhraseMatchClient(baseURLString: "http://127.0.0.1:8080")
        #expect(mac.configuredResourceTimeout == PhraseMatchClient.resourceDeadline)
        #expect(mac.configuredRequestTimeout == PhraseMatchClient.resourceDeadline)
    }

    /// A session the caller injects is never reconfigured: the client reports
    /// its timeouts as they were built, and its own deadline race is what makes
    /// the operation budgets authoritative on such a session.
    @Test func injectedSessionsKeepTheirOwnTimeouts() throws {
        let plain = URLSessionConfiguration.default
        plain.timeoutIntervalForRequest = 60
        plain.timeoutIntervalForResource = 60
        let client = try PhraseMatchClient(configuration: ClientConfiguration(
            baseURLString: "https://pilot.example.org",
            policy: .mobile,
            lookupDeadline: 120,
            requestDeadline: 15
        ), session: URLSession(configuration: plain))
        #expect(client.configuredResourceTimeout == 60)
        #expect(client.configuredRequestTimeout == 60)
    }

    /// A configured base path is the only prefix: the contract path is not
    /// reset to `/api/v1/…` and the prefix is not duplicated, whether or not
    /// the configured spelling carried a trailing slash.
    @Test func configuredBasePathsArePrefixedOnce() async throws {
        for base in ["https://pilot.example.org/pm", "https://pilot.example.org/pm/"] {
            MockURLProtocol.reset()
            let client = try makeConfiguredClient(baseURLString: base,
                                                  policy: .mobile,
                                                  lookupDeadline: 120,
                                                  requestDeadline: 15)
            MockURLProtocol.handler = { _, proto in
                proto.respond(status: 200,
                              headers: ["Content-Type": "application/json"],
                              body: Data(#"{"items":[],"nextBefore":null}"#.utf8))
            }
            _ = try await client.fetchHistory(limit: 20)
            let recorded = try #require(MockURLProtocol.recordedRequests.first)
            #expect(recorded.url?.path == "/pm/api/v1/history", "for base \(base)")
        }
    }

    /// The configured prefix reaches the wire exactly as configured, escapes
    /// included. `URLComponents.path` is the *decoded* spelling, so concatenating
    /// the contract route through it turns the escaped slash that endpoint
    /// validation deliberately keeps (`ClientConfigurationTests` accepts
    /// `/My%20Path/Deep%2FValue`) into a path separator: the request would land
    /// on `/My%20Path/Deep/Value/api/v1/…`, a different route on a backend
    /// mounted behind such a proxy prefix. The assertions read the recorded
    /// request's percent-encoded path because the decoded `path` of the two
    /// spellings is the same string.
    @Test func configuredPrefixKeepsItsPercentEncodingOnTheWire() async throws {
        let prefix = "/My%20Path/Deep%2FValue"
        let client = try makeConfiguredClient(baseURLString: "https://pilot.example.org\(prefix)/",
                                              policy: .mobile,
                                              lookupDeadline: 120,
                                              requestDeadline: 15)
        // One trailing slash goes, and the escaped spellings survive the
        // endpoint normalisation intact.
        #expect(encodedPath(of: client.baseURL) == prefix)

        let card = try cardEnvelopeBody(revision: 4)
        let card5 = try cardEnvelopeBody(revision: 5)
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let cardPath = "\(prefix)/api/v1/cards/\(cardID.uuidString.lowercased())"

        // History GET: the escaped slash stays one segment, and the query items
        // still land in the query.
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json"],
                          body: Data(#"{"items":[],"nextBefore":null}"#.utf8))
        }
        _ = try await client.fetchHistory(limit: 20)
        var recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(encodedPath(of: recorded.url) == "\(prefix)/api/v1/history")
        #expect(recorded.url?.query == "limit=20")

        // Card GET and PUT: same prefix, no double-encoding of `%20`/`%2F`.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"4\""],
                          body: card)
        }
        _ = try await client.fetchCard(id: cardID)
        recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(encodedPath(of: recorded.url) == cardPath)
        // What the decoded spelling cannot tell apart: the escaped prefix and
        // the mangled one both read back as `/My Path/Deep/Value/…`.
        #expect(recorded.url?.path == "/My Path/Deep/Value/api/v1/cards/\(cardID.uuidString.lowercased())")

        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"5\""],
                          body: card5)
        }
        _ = try await client.saveCard(id: cardID, revision: 4, content: content)
        recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(encodedPath(of: recorded.url) == cardPath)

        // Lookup POST.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 503,
                          headers: ["Content-Type": "application/json"],
                          body: Data("""
                          {"code":"storage_failure","message":"Try again.","retryable":true}
                          """.utf8))
        }
        do {
            for try await _ in client.lookup(phrase: "делать из мухи слона") {}
            Issue.record("expected the typed 503")
        } catch let error as PhraseMatchClientError {
            guard case .http(503, _) = error else {
                Issue.record("expected .http(503), got \(error)"); return
            }
        }
        recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(encodedPath(of: recorded.url) == "\(prefix)/api/v1/lookups")
    }

    // MARK: Card GET

    /// A seed-provenance card must survive a GET, and UTC timestamps must
    /// decode with and without fractional seconds (architect note, T-003).
    @Test func fetchCardDecodesSeedProvenanceWithAndWithoutFractionalSeconds() async throws {
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/seed/tighten-screws.json")
        )
        let contentJSON = String(data: try WireCoding.makeEncoder().encode(content), encoding: .utf8)!

        @Sendable func envelope(updatedAt: String) -> Data {
            Data("""
            {"id":"\(cardID.uuidString)","revision":7,"updatedAt":"\(updatedAt)",\
            "provenance":{"origin":"seed"},\
            "content":\(contentJSON)}
            """.utf8)
        }

        // Fractional seconds.
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"7\""],
                          body: envelope(updatedAt: "2026-12-11T10:05:00.412377Z"))
        }
        let client = try makeClient()
        let fractional = try await client.fetchCard(id: cardID)
        #expect(fractional.etag == "\"7\"")
        #expect(fractional.card.id == cardID)
        #expect(fractional.card.revision == 7)
        #expect(fractional.card.provenance.origin == .seed)
        #expect(fractional.card.provenance.provider == nil)
        #expect(datesEqual(fractional.card.updatedAt,
                           utcDate(year: 2026, month: 12, day: 11,
                                   hour: 10, minute: 5, second: 0,
                                   nanos: 412_377_000)))
        #expect(fractional.card.content == content)

        // Whole seconds only.
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"7\""],
                          body: envelope(updatedAt: "2026-12-11T10:05:00Z"))
        }
        let whole = try await client.fetchCard(id: cardID)
        #expect(whole.card.updatedAt == utcDate(year: 2026, month: 12, day: 11,
                                                 hour: 10, minute: 5, second: 0))
        #expect(whole.card.updatedAt != fractional.card.updatedAt)
    }

    /// Both targets of a generated card decode through the GET path: `de`
    /// first, then `en`, with variants, warnings, and notes intact.
    @Test func fetchCardDecodesBothTargets() async throws {
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let contentJSON = String(data: try WireCoding.makeEncoder().encode(content), encoding: .utf8)!
        let body = Data("""
        {"id":"\(cardID.uuidString)","revision":1,"updatedAt":"2026-12-11T10:05:00.412377Z",\
        "provenance":{"origin":"generated","provider":"fake","model":"fake-deterministic","promptVersion":"poc-1"},\
        "content":\(contentJSON)}
        """.utf8)
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"1\""],
                          body: body)
        }
        let client = try makeClient()
        let fetched = try await client.fetchCard(id: cardID)
        #expect(fetched.card.content == content)
        #expect(fetched.card.content.targets.map(\.language) == ["de", "en"])
        #expect(fetched.card.content.targets[0].variants.first?.phrase
                == "aus einer Mücke einen Elefanten machen")
        #expect(fetched.card.content.targets[0].warnings.count == 1)
        #expect(fetched.card.content.targets[1].variants.count == 3)
        #expect(fetched.card.content.origin.status == "imagery")
        #expect(fetched.card.provenance.origin == .generated)
    }

    /// A missing card is a typed 404 carrying the error envelope.
    @Test func fetchCardMissingIsTypedNotFound() async throws {
        let envelope = try fixtureData("contract/fixtures/wire/error.json")
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 404,
                          headers: ["Content-Type": "application/json"],
                          body: Data("""
                          {"code":"not_found","message":"No such card.","retryable":false}
                          """.utf8))
            _ = envelope
        }
        let client = try makeClient()
        do {
            _ = try await client.fetchCard(id: cardID)
            Issue.record("expected a typed 404")
        } catch let error as PhraseMatchClientError {
            guard case .http(404, .some(let decoded)) = error else {
                Issue.record("expected .http(404), got \(error)")
                return
            }
            #expect(decoded.code == "not_found")
            #expect(decoded.retryable == false)
        }
    }

    /// Regression (T-014 review round 2 MUST_FIX 1): the *current card*
    /// fetch — the one the editor open, the explicit conflict reload, and
    /// the history selection all read through — bypasses the local HTTP
    /// cache with the same policy the automatic post-conflict re-read
    /// uses, so a cached revision can never be served as current.
    @Test func fetchCardBypassesTheLocalCache() async throws {
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let contentJSON = String(data: try WireCoding.makeEncoder().encode(content), encoding: .utf8)!
        let body = Data("""
        {"id":"\(cardID.uuidString)","revision":4,"updatedAt":"2026-12-11T13:00:00Z",\
        "provenance":{"origin":"generated","provider":"fake","model":"fake-deterministic","promptVersion":"poc-1"},\
        "content":\(contentJSON)}
        """.utf8)
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"4\""],
                          body: body)
        }
        let client = try makeClient()
        _ = try await client.fetchCard(id: cardID)
        let recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "GET")
        #expect(recorded.cachePolicy == .reloadIgnoringLocalCacheData)
    }

    /// Regression (T-014 review round 2 MUST_FIX 1), end to end through
    /// the real client and the real view model: every *current card* read
    /// the editor drives — the open fetch, the automatic post-conflict
    /// re-read, and the explicit reload — bypasses the local HTTP cache.
    @Test @MainActor func everyEditorCurrentCardReadBypassesTheCache() async throws {
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let contentJSON = String(data: try WireCoding.makeEncoder().encode(content), encoding: .utf8)!
        let current = Data("""
        {"id":"\(cardID.uuidString)","revision":4,"updatedAt":"2026-12-11T13:00:00Z",\
        "provenance":{"origin":"generated","provider":"fake","model":"fake-deterministic","promptVersion":"poc-1"},\
        "content":\(contentJSON)}
        """.utf8)
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "PUT" {
                proto.respond(status: 412,
                              headers: ["Content-Type": "application/json"],
                              body: Data("""
                              {"code":"stale_revision","message":"The card changed since it was loaded.","retryable":true}
                              """.utf8))
            } else {
                proto.respond(status: 200,
                              headers: ["Content-Type": "application/json", "ETag": "\"4\""],
                              body: current)
            }
        }
        let client = try makeClient()
        let model = CardEditViewModel(client: client)

        // Poll the main-actor state: the sleeps yield the main actor, so
        // the transport-driven view model tasks make progress.
        func settle(_ phase: CardEditPhase) async -> Bool {
            let deadline = ContinuousClock.now + .seconds(10)
            while model.state.phase != phase {
                if ContinuousClock.now >= deadline { return false }
                try? await Task.sleep(nanoseconds: 5_000_000)
            }
            return true
        }

        model.open(cardID: cardID)
        #expect(await settle(.editing))
        await model.runningTask?.value

        var draft = try #require(model.state.draft)
        draft.meaning = "Corrected meaning."
        model.save(draft: draft)
        #expect(await settle(.conflict))
        await model.runningTask?.value

        model.reloadCurrent()
        #expect(await settle(.reloaded))
        await model.runningTask?.value

        let gets = MockURLProtocol.recordedRequests.filter { $0.httpMethod == "GET" }
        #expect(gets.count == 3,
                "expected the open fetch, the conflict re-read, and the explicit reload")
        for request in gets {
            #expect(request.cachePolicy == .reloadIgnoringLocalCacheData)
        }
    }

    // MARK: History GET

    /// The history cursor is forwarded as an exact decimal string (values
    /// above 2^53 must not lose precision) alongside the default limit, and
    /// page IDs decode as strings.
    @Test func fetchHistoryEncodesCursorAsDecimalString() async throws {
        let page = try fixtureData("contract/fixtures/wire/history-page.json")
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json"],
                          body: page)
        }
        let client = try makeClient()
        let result = try await client.fetchHistory(before: "9007199254740993")

        let recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(recorded.url?.path == "/api/v1/history")
        #expect(recorded.url?.query == "limit=20&before=9007199254740993")

        // 9007199254740997 is 2^53 + 5: a Double would round it away.
        #expect(result.items.map(\.id) == ["9007199254740997", "9007199254740993"])
        #expect(result.nextBefore == "9007199254740993")
        #expect(result.items[0].cardId == cardID)
        #expect(result.items[0].phrase == "делать из мухи слона")
        #expect(datesEqual(result.items[0].lookedUpAt,
                           utcDate(year: 2026, month: 12, day: 11, hour: 10, minute: 6,
                                   second: 12, nanos: 89_154_000)))

        // An explicit limit is forwarded too.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json"],
                          body: page)
        }
        _ = try await client.fetchHistory(limit: 50, before: "12")
        #expect(MockURLProtocol.recordedRequests.first?.url?.query == "limit=50&before=12")

        // Out-of-range limits are rejected before the request.
        do {
            _ = try await client.fetchHistory(limit: 0)
            Issue.record("expected invalidLimit")
        } catch PhraseMatchClientError.invalidLimit(let limit) {
            #expect(limit == 0)
        }
    }

    @Test func historySendsTheAccountCredential() async throws {
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json"],
                          body: Data(#"{"items":[],"nextBefore":null}"#.utf8))
        }
        let client = try makeClient(accountCredential: { "acct-1" })
        _ = try await client.fetchHistory(limit: 20)
        #expect(MockURLProtocol.recordedRequests.first?.value(
            forHTTPHeaderField: "Authorization") == "Bearer acct-1")
        #expect(MockURLProtocol.recordedRequests.first?.url?.path == "/api/v1/history")
    }

    @Test func rejectedHistoryCredentialIsReportedOnce() async throws {
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 401,
                          headers: ["Content-Type": "application/json"],
                          body: Data(#"{"code":"unauthorized","message":"no","retryable":false}"#.utf8))
        }
        let rejections = RejectionBox()
        let client = try makeClient(accountCredential: { "acct-1" },
                                    onAccountRejected: { rejections.record($0) })
        do {
            _ = try await client.fetchHistory(limit: 20)
            Issue.record("expected http error")
        } catch PhraseMatchClientError.http(let status, _) {
            #expect(status == 401)
        }
        #expect(rejections.all == ["acct-1"])
    }

    // MARK: Card PUT

    /// The PUT sends the complete content and the exact strong
    /// `If-Match: "<revision>"` precondition, and returns the updated card.
    @Test func saveCardSendsStrongIfMatchPrecondition() async throws {
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let contentJSON = String(data: try WireCoding.makeEncoder().encode(content), encoding: .utf8)!
        let updated = Data("""
        {"id":"\(cardID.uuidString)","revision":2,"updatedAt":"2026-12-11T12:00:00.250000Z",\
        "provenance":{"origin":"generated","provider":"fake","model":"fake-deterministic","promptVersion":"poc-1"},\
        "content":\(contentJSON)}
        """.utf8)
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"2\""],
                          body: updated)
        }
        let client = try makeClient()
        let saved = try await client.saveCard(id: cardID, revision: 1, content: content)
        #expect(saved.card.revision == 2)
        #expect(saved.etag == "\"2\"")

        let recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "PUT")
        #expect(recorded.url?.path == "/api/v1/cards/\(cardID.uuidString.lowercased())")
        // Strong ETag: the quoted revision, never a weak validator.
        #expect(recorded.value(forHTTPHeaderField: "If-Match") == "\"1\"")
        let sentBody = try #require(MockURLProtocol.body(of: recorded))
        #expect(try JSONDecoder().decode(CardContent.self, from: sentBody) == content)
    }

    /// A stale save (412) re-reads the current card and surfaces it as a
    /// typed conflict so the draft can be reconciled (plan §5.5).
    @Test func saveCardConflictReReadsCurrentCard() async throws {
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let contentJSON = String(data: try WireCoding.makeEncoder().encode(content), encoding: .utf8)!
        let current = Data("""
        {"id":"\(cardID.uuidString)","revision":4,"updatedAt":"2026-12-11T13:00:00Z",\
        "provenance":{"origin":"generated","provider":"fake","model":"fake-deterministic","promptVersion":"poc-1"},\
        "content":\(contentJSON)}
        """.utf8)
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "PUT" {
                proto.respond(status: 412,
                              headers: ["Content-Type": "application/json"],
                              body: Data("""
                              {"code":"stale_revision","message":"The card changed since it was loaded.","retryable":true}
                              """.utf8))
            } else {
                proto.respond(status: 200,
                              headers: ["Content-Type": "application/json", "ETag": "\"4\""],
                              body: current)
            }
        }
        let client = try makeClient()
        do {
            _ = try await client.saveCard(id: cardID, revision: 1, content: content)
            Issue.record("expected a conflict")
        } catch let error as PhraseMatchClientError {
            guard case .conflict(let reRead) = error else {
                Issue.record("expected .conflict, got \(error)")
                return
            }
            let current = try #require(reRead)
            #expect(current.revision == 4)
            #expect(current.updatedAt == utcDate(year: 2026, month: 12, day: 11,
                                                 hour: 13, minute: 0, second: 0))
        }
        #expect(MockURLProtocol.recordedRequests.map(\.httpMethod) == ["PUT", "GET"])

        // The re-read must not reuse a cached response: it has to reflect
        // what is stored right now, not what the editor saw earlier.
        let reReadRequest = try #require(MockURLProtocol.recordedRequests.last)
        #expect(reReadRequest.cachePolicy == .reloadIgnoringLocalCacheData)
    }

    /// A 412 conflict survives a failed re-read: the typed conflict still
    /// reaches the caller (with no current card attached) so the editor can
    /// keep the draft, instead of the refresh error masking the conflict.
    @Test func saveCardConflictSurvivesFailedRefresh() async throws {
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "PUT" {
                proto.respond(status: 412,
                              headers: ["Content-Type": "application/json"],
                              body: Data("""
                              {"code":"stale_revision","message":"The card changed since it was loaded.","retryable":true}
                              """.utf8))
            } else {
                proto.respond(status: 503,
                              headers: ["Content-Type": "application/json"],
                              body: Data("""
                              {"code":"storage_failure","message":"Try again.","retryable":true}
                              """.utf8))
            }
        }
        let client = try makeClient()
        do {
            _ = try await client.saveCard(id: cardID, revision: 1, content: content)
            Issue.record("expected a conflict")
        } catch let error as PhraseMatchClientError {
            guard case .conflict(let reRead) = error else {
                Issue.record("expected .conflict, got \(error)")
                return
            }
            #expect(reRead == nil)
        }
        #expect(MockURLProtocol.recordedRequests.map(\.httpMethod) == ["PUT", "GET"])
    }

    /// Regression (PR 23 review finding 3): the save path has to honour the
    /// same 32 KiB request cap the backend enforces on the raw bytes — before
    /// decoding, before the `If-Match` precondition, so an oversized body
    /// earns a 413 whatever the revision is and can never be saved as
    /// submitted. A draft can satisfy every field rule and still be over it,
    /// because the field caps count Unicode code points and the cap counts
    /// UTF-8 bytes, so the client measures the exact body it is about to send
    /// and refuses it: no request at all, and the draft survives.
    @Test func oversizedCardBodyIsRefusedBeforeTheRequest() async throws {
        let content = makeOversizedContent()
        // Within every rule the editor and the backend apply to the content...
        #expect(CardContentValidator.validate(content,
                                              originalSource: content.source).isEmpty,
                "the fixture should be a *valid* card that is merely too large")
        // ...and still over the request cap, because it is multibyte.
        let body = try WireCoding.makeEncoder().encode(content)
        #expect(body.count > PhraseMatchClient.maxRequestBodyBytes)

        MockURLProtocol.handler = { request, proto in
            Issue.record("an oversized body reached the transport: \(request.httpMethod ?? "?") \(request.url?.path ?? "?")")
            proto.fail(URLError(.unsupportedURL))
        }
        let client = try makeClient()
        do {
            _ = try await client.saveCard(id: cardID, revision: 1, content: content)
            Issue.record("expected an oversized-body rejection")
        } catch let error as PhraseMatchClientError {
            guard case .requestBodyTooLarge(let byteCount, let limit) = error else {
                Issue.record("expected .requestBodyTooLarge, got \(error)")
                return
            }
            // The limit the backend applies, and the length of the very body
            // this PUT would have sent.
            #expect(limit == 32 * 1024)
            #expect(byteCount == body.count)
        }
        #expect(MockURLProtocol.recordedRequests.isEmpty,
                "an oversized body must not reach the transport")
    }

    /// Control for the same rule (PR 23 review finding 3): the same kind of
    /// multibyte document, inside the cap, is still sent — the check is a cap
    /// and not a refusal to save anything with non-ASCII text in it.
    @Test func multibyteBodyInsideTheCapIsSent() async throws {
        let content = makeFittingContent()
        let body = try WireCoding.makeEncoder().encode(content)
        #expect(body.count <= PhraseMatchClient.maxRequestBodyBytes)
        #expect(CardContentValidator.validate(content,
                                              originalSource: content.source).isEmpty)

        let contentJSON = String(data: body, encoding: .utf8)!
        let updated = Data("""
        {"id":"\(cardID.uuidString)","revision":2,"updatedAt":"2026-12-11T12:00:00.250000Z",\
        "provenance":{"origin":"generated","provider":"fake","model":"fake-deterministic","promptVersion":"poc-1"},\
        "content":\(contentJSON)}
        """.utf8)
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 200,
                          headers: ["Content-Type": "application/json", "ETag": "\"2\""],
                          body: updated)
        }
        let client = try makeClient()
        let saved = try await client.saveCard(id: cardID, revision: 1, content: content)
        #expect(saved.card.revision == 2)
        #expect(MockURLProtocol.recordedRequests.count == 1,
                "a body within the cap must still be PUT")
        let sent = try #require(MockURLProtocol.recordedRequests.first)
        #expect(sent.httpMethod == "PUT")
        let sentBody = try #require(MockURLProtocol.body(of: sent))
        #expect(sentBody.count == body.count)
    }

    /// Cancelling an in-flight JSON request surfaces cancellation, not
    /// `.timeout`: the deadline timer must not
    /// swallow the `Task.sleep` cancellation and win the race against the
    /// cancelled work as `.deadlineExceeded`.
    @Test func cancellingInFlightJsonRequestIsNotReportedAsTimeout() async throws {
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200,
                                headers: ["Content-Type": "application/json"])
            proto.write(Data("{\"id\":".utf8))
            box.store(proto)
            // The response stays open: only cancellation can end it.
        }
        let client = try makeClient()
        let outcome = CallBox()
        let fetcher = Task {
            do {
                _ = try await client.fetchCard(id: cardID)
                outcome.complete(error: nil)
            } catch {
                outcome.complete(error: error)
            }
        }
        #expect(await waitUntil { box.value != nil })

        // Cancel the caller mid-transfer.
        fetcher.cancel()
        await fetcher.value

        guard let outcomeError = outcome.error else {
            Issue.record("expected the fetch to fail with cancellation")
            return
        }
        guard outcomeError is CancellationError else {
            Issue.record("expected CancellationError, got \(outcomeError)")
            return
        }
        // Cancellation reaches the caller before the transport teardown is
        // necessarily observable by the mock: `stopLoading` is delivered to
        // the `URLProtocol` asynchronously, and under load that delivery can
        // lag the caller's resumption. Poll for the stop (as the other
        // teardown checks here do, T-011c) instead of asserting it the
        // instant the call returns; a fetch that is never stopped still
        // fails after the timeout.
        let proto = try #require(box.value)
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))
    }

    /// Cancelling during the 412 conflict re-read surfaces cancellation, not
    /// a bare `.conflict(current: nil)`: the
    /// re-read's catch-all must not turn cancellation into a failed re-read.
    @Test func cancellingConflictRefreshIsNotMaskedByConflict() async throws {
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let box = StreamBox()
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "PUT" {
                proto.respond(status: 412,
                              headers: ["Content-Type": "application/json"],
                              body: Data("""
                              {"code":"stale_revision","message":"The card changed.","retryable":true}
                              """.utf8))
            } else {
                // The re-read stays open with a partial body: only
                // cancellation can end it.
                proto.beginResponse(status: 200,
                                    headers: ["Content-Type": "application/json"])
                proto.write(Data("{\"id\":".utf8))
                box.store(proto)
            }
        }
        let client = try makeClient()
        let outcome = CallBox()
        let saver = Task {
            do {
                _ = try await client.saveCard(id: cardID, revision: 1, content: content)
                outcome.complete(error: nil)
            } catch {
                outcome.complete(error: error)
            }
        }
        // Wait until the PUT's 412 has been answered and the re-read is in
        // flight, then cancel the caller.
        #expect(await waitUntil { box.value != nil })
        saver.cancel()
        await saver.value

        guard let outcomeError = outcome.error else {
            Issue.record("expected the save to fail with cancellation")
            return
        }
        guard outcomeError is CancellationError else {
            Issue.record("expected CancellationError, got \(outcomeError)")
            return
        }
        // Cancellation reaches the caller before the transport teardown is
        // necessarily observable by the mock: the re-read's network task is
        // cancelled, but `stopLoading` is delivered to the `URLProtocol`
        // asynchronously, and under load that delivery can lag the caller's
        // resumption. Poll for the stop (as the other teardown checks here
        // do) instead of asserting it the instant the call returns; a re-read
        // that is never stopped still fails after the timeout.
        let proto = try #require(box.value)
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))
    }

    /// Late cancellation — the caller going away while a request is already in
    /// flight — stays cancellation on a configured client whatever the two
    /// budgets are, and stays cancellation when the mock names the torn-down
    /// transfer a connection failure instead of naming the cancellation
    /// (ticket #62, AC4). The client checks cancellation before the offline and
    /// unreachable codes, so: a cancelled call is neither `.timeout` nor
    /// `.offline`, a cancelled conflict re-read stays cancellation rather than
    /// a `.conflict(current: nil)` that would hide the cancel behind a failed
    /// re-read, and a cancelled lookup ends quietly.
    @Test func lateCancellationStaysCancellationOnAConfiguredClient() async throws {
        // The JSON budget is the long one, so a cancelled call that ends inside
        // a fraction of a second cannot have been reported as a timeout.
        let client = try makeConfiguredClient(lookupDeadline: 0.6, requestDeadline: 3)
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            // The teardown arrives named as a lost connection, not as the
            // cancellation that caused it.
            proto.teardownError = URLError(.notConnectedToInternet)
            proto.beginResponse(status: 200,
                                headers: ["Content-Type": "application/json", "ETag": "\"4\""])
            proto.write(Data(" ".utf8))
            box.store(proto)
        }
        let outcome = CallBox()
        let started = ContinuousClock.now
        let fetcher = Task {
            do {
                _ = try await client.fetchCard(id: cardID)
                outcome.complete(error: nil)
            } catch {
                outcome.complete(error: error)
            }
        }
        #expect(await waitUntil { box.value != nil })
        let proto = try #require(box.value)
        fetcher.cancel()
        // Poll for the teardown as the other teardown checks here do:
        // `stopLoading` is delivered to the protocol asynchronously.
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))
        await fetcher.value
        let elapsed = started.duration(to: ContinuousClock.now)
        #expect(elapsed < .seconds(2),
                "a cancelled call must not run out its 3-second budget: \(elapsed)")
        guard let outcomeError = outcome.error else {
            Issue.record("expected the fetch to fail with cancellation"); return
        }
        guard outcomeError is CancellationError else {
            Issue.record("expected CancellationError, got \(outcomeError)"); return
        }

        // The conflict re-read, cancelled in flight, ends the same way.
        MockURLProtocol.reset()
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let reReadBox = StreamBox()
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "PUT" {
                proto.respond(status: 412,
                              headers: ["Content-Type": "application/json"],
                              body: staleRevisionBody)
            } else {
                // The re-read's teardown is reported as a refused connection.
                proto.teardownError = URLError(.cannotConnectToHost)
                proto.beginResponse(status: 200,
                                    headers: ["Content-Type": "application/json"])
                proto.write(Data(" ".utf8))
                reReadBox.store(proto)
            }
        }
        let saveOutcome = CallBox()
        let saver = Task {
            do {
                _ = try await client.saveCard(id: cardID, revision: 1, content: content)
                saveOutcome.complete(error: nil)
            } catch {
                saveOutcome.complete(error: error)
            }
        }
        #expect(await waitUntil { reReadBox.value != nil })
        let reRead = try #require(reReadBox.value)
        saver.cancel()
        #expect(await waitUntil({ reRead.didStop }, timeout: .seconds(5)))
        await saver.value
        guard let saveError = saveOutcome.error else {
            Issue.record("expected the save to fail with cancellation"); return
        }
        guard saveError is CancellationError else {
            Issue.record("expected CancellationError, got \(saveError)"); return
        }

        // A lookup whose consumer goes away before the stream starts ends
        // quietly even when the transport's own reason for the teardown is
        // "no connection on this device": the abandoned lookup shows no
        // failure at all.
        MockURLProtocol.reset()
        let lookupBox = StreamBox()
        MockURLProtocol.handler = { _, proto in
            // No response at all: the stream never starts, and the teardown is
            // reported as "no connection on this device".
            proto.teardownError = URLError(.notConnectedToInternet)
            lookupBox.store(proto)
        }
        let events = EventBox()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        #expect(await waitUntil { lookupBox.value != nil })
        let lookupProto = try #require(lookupBox.value)
        consumer.cancel()
        #expect(await waitUntil({ lookupProto.didStop }, timeout: .seconds(5)))
        await consumer.value
        #expect(events.all.isEmpty)
        #expect(events.lastError == nil,
                "a cancelled lookup must end quietly, got \(String(describing: events.lastError))")
    }

    // MARK: Lookup stream

    /// The lookup POST carries the wire-fixture request shape, and events are
    /// delivered as frames complete: the preview arrives while the stream is
    /// still open, before the terminal complete event.
    @Test func lookupDeliversPreviewWhileStreamIsOpen() async throws {
        let chunks = try fixtureFrameChunks("generated.sse")
        #expect(chunks.count == 3)
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
                "Cache-Control": "no-cache",
            ])
            proto.write(chunks[0]) // accepted
            box.store(proto)
        }
        let client = try makeClient()
        let events = EventBox()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }

        #expect(await waitUntil { box.value != nil })
        #expect(await waitUntil { events.all.count == 1 })
        guard case .accepted = try #require(events.all.first) else {
            Issue.record("expected accepted first, got \(events.all)")
            return
        }

        // The stream is still open: push the preview frame and observe it.
        let proto = try #require(box.value)
        proto.write(chunks[1])
        #expect(await waitUntil { events.all.count == 2 })
        guard case .preview(let preview) = try #require(events.all.dropFirst().first) else {
            Issue.record("expected preview, got \(events.all)"); return
        }
        #expect(preview.language == "de")
        #expect(preview.variant.phrase == "aus einer Mücke einen Elefanten machen")

        // Terminal event finishes the stream.
        proto.write(chunks[2])
        proto.end()
        await consumer.value
        let delivered = events.all
        #expect(delivered.count == 3)
        guard case .complete(let complete) = try #require(delivered.last) else {
            Issue.record("expected complete, got \(delivered)"); return
        }
        #expect(complete.servedFrom == .generated)
        #expect(complete.card.revision == 1)
        #expect(events.lastError == nil)

        // The request matches the shared wire fixture.
        let recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "POST")
        #expect(recorded.url?.path == "/api/v1/lookups")
        #expect(recorded.value(forHTTPHeaderField: "Accept") == "text/event-stream")
        let body = try #require(MockURLProtocol.body(of: recorded))
        let expectedRequest = try JSONDecoder().decode(
            LookupRequestBody.self,
            from: fixtureData("contract/fixtures/wire/lookup-request.json")
        )
        #expect(try JSONDecoder().decode(LookupRequestBody.self, from: body) == expectedRequest)
    }

    /// A pre-stream HTTP failure surfaces as a typed `.http` error carrying
    /// the shared error envelope (plan §4).
    @Test func lookupPreStreamErrorIsTyped() async throws {
        let envelope = try fixtureData("contract/fixtures/wire/error.json")
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 400,
                          headers: ["Content-Type": "application/json"],
                          body: envelope)
        }
        let client = try makeClient()
        do {
            for try await _ in client.lookup(phrase: "") {}
            Issue.record("expected a typed HTTP error")
        } catch let error as PhraseMatchClientError {
            guard case .http(400, .some(let decoded)) = error else {
                Issue.record("expected .http(400), got \(error)")
                return
            }
            #expect(decoded.code == "invalid_request")
            #expect(decoded.retryable == false)
        }
    }

    /// The error fixture streams `accepted -> lookup_error` with the typed,
    /// non-retryable code.
    @Test func lookupDeliversLookupErrorEvent() async throws {
        let chunks = try fixtureFrameChunks("error.sse")
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200,
                                headers: ["Content-Type": "text/event-stream"])
            for chunk in chunks { proto.write(chunk) }
            proto.end()
        }
        let client = try makeClient()
        var received: [ServerEvent] = []
        do {
            for try await event in client.lookup(phrase: "что-нибудь") {
                received.append(event)
            }
        }
        #expect(received.count == 2)
        guard case .accepted = received[0] else { Issue.record("expected accepted"); return }
        guard case .lookupError(let envelope) = received[1] else {
            Issue.record("expected lookup_error"); return
        }
        #expect(envelope.code == "unsupported_phrase")
        #expect(envelope.retryable == false)
    }

    /// Unknown event names are ignored for forward compatibility; the stream
    /// still delivers the terminal event.
    @Test func lookupIgnoresUnknownEvents() async throws {
        let chunks = try fixtureFrameChunks("generated.sse")
        let unknown = Data("event: future_widget\ndata: {\"hello\":\"world\"}\n\n".utf8)
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200,
                                headers: ["Content-Type": "text/event-stream"])
            proto.write(chunks[0])
            proto.write(unknown)
            proto.write(chunks[2])
            proto.end()
        }
        let client = try makeClient()
        var received: [ServerEvent] = []
        do {
            for try await event in client.lookup(phrase: "делать из мухи слона") {
                received.append(event)
            }
        }
        #expect(received.count == 2)
        guard case .accepted = received[0] else { Issue.record("expected accepted"); return }
        guard case .complete = received[1] else {
            Issue.record("expected complete, got \(received)"); return
        }
    }

    /// EOF before a terminal event is an interrupted lookup.
    @Test func lookupInterruptedStreamThrows() async throws {
        let chunks = try fixtureFrameChunks("stored.sse")
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200,
                                headers: ["Content-Type": "text/event-stream"])
            proto.write(chunks[0]) // accepted only
            proto.end()            // EOF, no terminal event
        }
        let client = try makeClient()
        do {
            for try await _ in client.lookup(phrase: "делать из мухи слона") {}
            Issue.record("expected interruptedStream")
        } catch let error as PhraseMatchClientError {
            guard case .interruptedStream = error else {
                Issue.record("expected .interruptedStream, got \(error)")
                return
            }
        }
    }

    /// A connection drop after a delivered preview is an interrupted lookup,
    /// not a raw Foundation error.
    @Test func lookupConnectionDropAfterPreviewIsInterrupted() async throws {
        let chunks = try fixtureFrameChunks("generated.sse")
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
            ])
            proto.write(chunks[0]) // accepted
            proto.write(chunks[1]) // preview
            box.store(proto)
        }
        let client = try makeClient()
        let events = EventBox()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        #expect(await waitUntil { events.all.count == 2 })
        let delivered = events.all
        #expect(delivered.count == 2)
        guard case .preview = try #require(delivered.dropFirst().first) else {
            Issue.record("expected preview second, got \(delivered)"); return
        }

        // The transport breaks mid-stream, before the terminal event.
        try #require(box.value).fail(URLError(.networkConnectionLost))
        await consumer.value

        let failed = events.lastError
        guard case .some(.interruptedStream) = failed as? PhraseMatchClientError else {
            Issue.record("expected .interruptedStream, got \(String(describing: failed))")
            return
        }
    }

    /// Deadline expiry on the lookup stream is the typed `.timeout`, and
    /// every request carries the twelve-second
    /// resource deadline whatever session the client was constructed with.
    @Test func lookupDeadlineExpiryIsTypedTimeout() async throws {
        let chunks = try fixtureFrameChunks("generated.sse")
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
            ])
            proto.write(chunks[0]) // accepted
            box.store(proto)
        }
        let client = try makeClient()
        let events = EventBox()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        #expect(await waitUntil { events.all.count == 1 })

        try #require(box.value).fail(URLError(.timedOut))
        await consumer.value

        let failed = events.lastError
        guard case .some(.timeout) = failed as? PhraseMatchClientError else {
            Issue.record("expected .timeout, got \(String(describing: failed))")
            return
        }

        // The request handed to the transport carries the resource deadline.
        let recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(recorded.timeoutInterval == PhraseMatchClient.resourceDeadline)
    }

    /// The resource deadline covers a stream that keeps delivering data:
    /// `URLRequest.timeoutInterval` only measures
    /// idle time and an injected session carries no
    /// `timeoutIntervalForResource`, so a client-side deadline must still
    /// fire — as `.timeout` — and cancel the transfer while the response is
    /// open. The short injected deadline stands in for the twelve-second
    /// default; the mechanism is identical.
    @Test func lookupResourceDeadlineCoversContinuousData() async throws {
        let client = try makeClient(resourceDeadline: 0.5)
        let chunks = try fixtureFrameChunks("generated.sse")
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
            ])
            proto.write(chunks[0]) // accepted
            box.store(proto)
        }
        let events = EventBox()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        #expect(await waitUntil { events.all.count == 1 })

        // Keep the connection busy past every idle timeout while the
        // deadline approaches: comment frames keep arriving (well inside
        // the 0.5 s idle window), but no terminal event ever does. Only a
        // true resource deadline can end this stream.
        let proto = try #require(box.value)
        let pollingDeadline = ContinuousClock.now + .seconds(5)
        while events.lastError == nil && ContinuousClock.now < pollingDeadline {
            proto.write(Data(": keep-alive\n\n".utf8))
            try? await Task.sleep(nanoseconds: 25_000_000)
        }

        await consumer.value

        let delivered = events.all
        #expect(delivered.count == 1) // the keep-alives yield no events
        guard case .accepted = try #require(delivered.first) else {
            Issue.record("expected accepted, got \(delivered)"); return
        }
        let failed = events.lastError
        guard case .some(.timeout) = failed as? PhraseMatchClientError else {
            Issue.record("expected .timeout, got \(String(describing: failed))")
            return
        }
        // The deadline cancelled the transfer itself: the mock observed
        // teardown of the network task while the response was still open.
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))
        #expect(!proto.didComplete)
    }

    /// The resource deadline also covers ordinary JSON calls on an injected
    /// session: a response that keeps trickling
    /// data past the deadline is cut off with `.timeout` and the transfer is
    /// cancelled, even though no idle timeout fires.
    @Test func jsonResourceDeadlineCoversContinuousData() async throws {
        let client = try makeClient(resourceDeadline: 0.5)
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "application/json", "ETag": "\"1\"",
            ])
            proto.write(Data("{\"id\":".utf8))
            box.store(proto)
        }
        let outcome = CallBox()
        let fetcher = Task {
            do {
                _ = try await client.fetchCard(id: cardID)
                outcome.complete(error: nil)
            } catch {
                outcome.complete(error: error)
            }
        }
        #expect(await waitUntil { box.value != nil })

        // Whitespace keeps the body arriving without ever completing the
        // JSON document, well inside the idle-timeout window.
        let proto = try #require(box.value)
        let pollingDeadline = ContinuousClock.now + .seconds(5)
        while !outcome.isDone && ContinuousClock.now < pollingDeadline {
            proto.write(Data(" ".utf8))
            try? await Task.sleep(nanoseconds: 25_000_000)
        }
        // Cancel rather than await a call that outlived the ceiling, so a
        // missed deadline fails an assertion instead of hanging the suite.
        if !outcome.isDone { fetcher.cancel() }
        await fetcher.value

        guard case .some(.timeout) = outcome.error as? PhraseMatchClientError else {
            Issue.record("expected .timeout, got \(String(describing: outcome.error))")
            return
        }
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))
        #expect(!proto.didComplete)
    }

    /// A continuous JSON body on the configuration-initializer path, where the
    /// two budgets deliberately differ: the call must be cut off by the
    /// *configured* JSON deadline, not by the twelve-second value the macOS
    /// initializers use for every operation. The lookup budget is 30 seconds
    /// and the request's idle timeout resets on every byte, so a `.timeout`
    /// that lands inside the short JSON budget can only have come from that
    /// budget's own race (`configuredDeadlinesAreIndependentBudgets` proves the
    /// other direction — that the JSON call is not cut off by the lookup's
    /// shorter budget — and the test above uses one deadline for both, so
    /// neither one notices a JSON race silently pinned to the default).
    @Test func configuredJsonDeadlineCoversContinuousData() async throws {
        let client = try makeConfiguredClient(lookupDeadline: 30, requestDeadline: 0.5)
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "application/json", "ETag": "\"1\"",
            ])
            proto.write(Data("{\"id\":".utf8))
            box.store(proto)
        }
        let outcome = CallBox()
        let started = ContinuousClock.now
        let fetcher = Task {
            do {
                _ = try await client.fetchCard(id: cardID)
                outcome.complete(error: nil)
            } catch {
                outcome.complete(error: error)
            }
        }
        #expect(await waitUntil { box.value != nil })

        // Whitespace keeps the body arriving without ever completing the JSON
        // document, well inside the idle-timeout window.
        let proto = try #require(box.value)
        let pollingCeiling = ContinuousClock.now + .seconds(2.5)
        while !outcome.isDone && ContinuousClock.now < pollingCeiling {
            proto.write(Data(" ".utf8))
            try? await Task.sleep(nanoseconds: 25_000_000)
        }
        // A call still in flight at the ceiling is running on a budget this
        // test does not test: cancel it so the await below cannot hang, and let
        // the error and elapsed-time assertions report the miss.
        if !outcome.isDone { fetcher.cancel() }
        await fetcher.value
        let elapsed = started.duration(to: ContinuousClock.now)

        guard case .some(.timeout) = outcome.error as? PhraseMatchClientError else {
            Issue.record("expected .timeout, got \(String(describing: outcome.error))")
            return
        }
        #expect(elapsed >= .seconds(0.4),
                "the call must have had its own 0.5-second budget: \(elapsed)")
        #expect(elapsed < .seconds(2),
                "expected the 0.5-second JSON budget, not the lookup's 30 s or the 12 s default: \(elapsed)")
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))
        #expect(!proto.didComplete)
    }

    /// The two configured deadlines are two budgets, and the client-side race
    /// enforces each one even on an injected session whose own timeouts are
    /// much longer. The pair is reversed on purpose (`lookupDeadline` 0.6
    /// against `requestDeadline` 3) so the direction of the difference cannot
    /// be faked by a client that reused one value for both: a lookup stream fed
    /// bytes nonstop still ends at its own budget with `.timeout`, and a JSON
    /// call fed bytes nonstop is still in flight well past the stream's budget
    /// and finishes normally when its body arrives.
    @Test func configuredDeadlinesAreIndependentBudgets() async throws {
        let client = try makeConfiguredClient(lookupDeadline: 0.6, requestDeadline: 3)

        // Lookup: 0.6 seconds, whatever keeps arriving and whatever the JSON
        // budget allows.
        let chunks = try fixtureFrameChunks("generated.sse")
        let streamBox = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
            ])
            proto.write(chunks[0]) // accepted
            streamBox.store(proto)
        }
        let events = EventBox()
        let started = ContinuousClock.now
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        #expect(await waitUntil { events.all.count == 1 })
        let streamProto = try #require(streamBox.value)
        let lookupFeedCeiling = ContinuousClock.now + .seconds(2.5)
        while events.lastError == nil && ContinuousClock.now < lookupFeedCeiling {
            streamProto.write(Data(": keep-alive\n\n".utf8))
            try? await Task.sleep(nanoseconds: 25_000_000)
        }
        if events.lastError == nil { consumer.cancel() }
        await consumer.value
        let lookupElapsed = started.duration(to: ContinuousClock.now)
        #expect(lookupElapsed >= .seconds(0.5),
                "the lookup ran on its own 0.6-second budget, not less: \(lookupElapsed)")
        #expect(lookupElapsed < .seconds(1.5),
                "the lookup must not inherit the 3-second JSON budget: \(lookupElapsed)")
        guard case .some(.timeout) = events.lastError as? PhraseMatchClientError else {
            Issue.record("expected .timeout, got \(String(describing: events.lastError))"); return
        }
        #expect(await waitUntil({ streamProto.didStop }, timeout: .seconds(5)))

        // JSON: still running past the lookup budget, and completing on its own
        // terms — the stream's shorter deadline cut nothing here.
        MockURLProtocol.reset()
        let jsonBox = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "application/json", "ETag": "\"4\"",
            ])
            proto.write(Data(" ".utf8))
            jsonBox.store(proto)
        }
        let outcome = CallBox()
        let fetcher = Task {
            do {
                _ = try await client.fetchCard(id: cardID)
                outcome.complete(error: nil)
            } catch {
                outcome.complete(error: error)
            }
        }
        #expect(await waitUntil { jsonBox.value != nil })
        let jsonProto = try #require(jsonBox.value)
        let pastTheLookupBudget = ContinuousClock.now + .seconds(1.2)
        while ContinuousClock.now < pastTheLookupBudget && !outcome.isDone {
            jsonProto.write(Data(" ".utf8))
            try? await Task.sleep(nanoseconds: 25_000_000)
        }
        #expect(!outcome.isDone,
                "the JSON call must not be cut off by the lookup stream's deadline")
        jsonProto.write(try cardEnvelopeBody(revision: 4))
        jsonProto.end()
        await fetcher.value
        #expect(outcome.error == nil, "got \(String(describing: outcome.error))")
    }

    // MARK: Typed network failures

    /// A transport failure that names the network is typed: no connection at
    /// all is `.offline`, a host that cannot be found, resolved, or reached is
    /// `.unreachable`, and a code that says nothing more than "transport"
    /// stays `.transport` (ticket #62, AC4).
    @Test func jsonCallsTypeOfflineAndUnreachableFailures() async throws {
        for code in [URLError.Code.notConnectedToInternet,
                     .cannotFindHost, .dnsLookupFailed, .cannotConnectToHost] {
            MockURLProtocol.reset()
            MockURLProtocol.handler = { _, proto in
                proto.fail(URLError(code))
            }
            let client = try makeClient()
            do {
                _ = try await client.fetchCard(id: cardID)
                Issue.record("expected a typed failure for code \(code.rawValue)")
            } catch let error as PhraseMatchClientError {
                switch (code, error) {
                case (.notConnectedToInternet, .offline),
                     (.cannotFindHost, .unreachable),
                     (.dnsLookupFailed, .unreachable),
                     (.cannotConnectToHost, .unreachable):
                    break
                default:
                    Issue.record("code \(code.rawValue) became \(error), expected offline or unreachable")
                }
            }
        }

        // Control: an unrelated code is still just a transport failure.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.fail(URLError(.badServerResponse))
        }
        let client = try makeClient()
        do {
            _ = try await client.fetchCard(id: cardID)
            Issue.record("expected a typed transport failure")
        } catch let error as PhraseMatchClientError {
            guard case .transport = error else {
                Issue.record("expected .transport, got \(error)")
                return
            }
        }
    }

    /// The lookup stream types the same conditions before it starts, and keeps
    /// `.interruptedStream` for anything that breaks *after* the response
    /// started: a stream cut off by a lost connection is an interrupted
    /// lookup, not an offline one, whatever the transport said about why.
    @Test func lookupTypesNetworkFailuresBeforeTheStreamStarts() async throws {
        for code in [URLError.Code.notConnectedToInternet,
                     .cannotFindHost, .dnsLookupFailed, .cannotConnectToHost] {
            MockURLProtocol.reset()
            MockURLProtocol.handler = { _, proto in
                proto.fail(URLError(code))
            }
            let client = try makeClient()
            do {
                for try await _ in client.lookup(phrase: "делать из мухи слона") {}
                Issue.record("expected a typed failure for code \(code.rawValue)")
            } catch let error as PhraseMatchClientError {
                switch (code, error) {
                case (.notConnectedToInternet, .offline),
                     (.cannotFindHost, .unreachable),
                     (.dnsLookupFailed, .unreachable),
                     (.cannotConnectToHost, .unreachable):
                    break
                default:
                    Issue.record("code \(code.rawValue) became \(error), expected offline or unreachable")
                }
            }
        }

        // After the header block arrived, the same code is an interrupted
        // stream: the caller already has a response half-read.
        MockURLProtocol.reset()
        let chunks = try fixtureFrameChunks("generated.sse")
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
            ])
            proto.write(chunks[0]) // accepted
            box.store(proto)
        }
        let events = EventBox()
        let client = try makeClient()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        #expect(await waitUntil { events.all.count == 1 })
        try #require(box.value).fail(URLError(.notConnectedToInternet))
        await consumer.value
        #expect(events.all.count == 1)
        guard case .some(.interruptedStream) = events.lastError as? PhraseMatchClientError else {
            Issue.record("expected .interruptedStream, got \(String(describing: events.lastError))")
            return
        }
    }

    /// Reaching the terminal event cancels the transfer even though the
    /// server keeps the response open: a superseded or dismissed lookup
    /// stops consuming a slot without waiting for the server to finish.
    @Test func terminalEventCancelsTransferWhileResponseOpen() async throws {
        let chunks = try fixtureFrameChunks("generated.sse")
        #expect(chunks.count == 3)
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
            ])
            proto.write(chunks[0]) // accepted
            proto.write(chunks[2]) // complete — terminal
            box.store(proto)
            // The response stays open: `end()` is never called.
        }
        let client = try makeClient()
        let events = EventBox()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        await consumer.value

        let delivered = events.all
        #expect(delivered.count == 2)
        guard case .accepted = try #require(delivered.first) else {
            Issue.record("expected accepted, got \(delivered)"); return
        }
        guard case .complete = try #require(delivered.last) else {
            Issue.record("expected complete, got \(delivered)"); return
        }
        #expect(events.lastError == nil)

        // The transfer was torn down by the client while the response was
        // still open, not by the server finishing it.
        let proto = try #require(box.value)
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))
        #expect(!proto.didComplete)
    }

    /// An unterminated `complete` frame at EOF is discarded, not flushed:
    /// the SSE framing algorithm dispatches a frame only on its terminating
    /// blank line, so the lookup is interrupted.
    @Test func lookupUnterminatedCompleteIsInterrupted() async throws {
        let chunks = try fixtureFrameChunks("stored.sse")
        #expect(chunks.count == 2)
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
            ])
            proto.write(chunks[0]) // accepted, terminated
            // The complete frame's bytes arrive, but the stream ends before
            // its blank line: strip the trailing blank line from the chunk.
            proto.write(Data(chunks[1].dropLast(2)))
            box.store(proto)
        }
        let client = try makeClient()
        let events = EventBox()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        #expect(await waitUntil { box.value != nil })
        #expect(await waitUntil { events.all.count == 1 })
        guard case .accepted = try #require(events.all.first) else {
            Issue.record("expected accepted, got \(events.all)"); return
        }

        try #require(box.value).end()
        await consumer.value

        let delivered = events.all
        #expect(delivered.count == 1) // the unterminated complete is discarded
        let failed = events.lastError
        guard case .some(.interruptedStream) = failed as? PhraseMatchClientError else {
            Issue.record("expected .interruptedStream, got \(String(describing: failed))")
            return
        }
    }

    /// HTTP redirects are rejected for both the JSON and the lookup path:
    /// requests stay on the configured loopback origin. The redirect is
    /// exercised for real — reported through
    /// Foundation's `URLProtocolClient` redirect callback so the session runs
    /// its redirect handling. The client returns
    /// the original typed 3xx and never requests the destination.
    @Test func redirectsAreRejectedForJsonAndLookupCalls() async throws {
        let client = try makeClient()
        let destination = URL(string: "http://127.0.0.1:8080/elsewhere")!

        // JSON call: GET /cards/{id} -> 302.
        MockURLProtocol.handler = { _, proto in
            proto.redirect(to: destination, status: 302)
        }
        do {
            _ = try await client.fetchCard(id: cardID)
            Issue.record("expected the redirect to surface as a typed HTTP error")
        } catch let error as PhraseMatchClientError {
            guard case .http(302, _) = error else {
                Issue.record("expected .http(302), got \(error)")
                return
            }
        }
        #expect(MockURLProtocol.recordedRequests.count == 1)
        #expect(MockURLProtocol.recordedRequests.first?.url?.path
                == "/api/v1/cards/\(cardID.uuidString.lowercased())")

        // Lookup call: POST /lookups -> 307.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.redirect(to: destination, status: 307)
        }
        do {
            for try await _ in client.lookup(phrase: "делать из мухи слона") {}
            Issue.record("expected the redirect to surface as a typed HTTP error")
        } catch let error as PhraseMatchClientError {
            guard case .http(307, _) = error else {
                Issue.record("expected .http(307), got \(error)")
                return
            }
        }
        #expect(MockURLProtocol.recordedRequests.count == 1)
        #expect(MockURLProtocol.recordedRequests.first?.url?.path == "/api/v1/lookups")
    }

    /// Control for the redirect rejection test: with the rejection lifted,
    /// the very same mock redirect
    /// really does carry the session to the destination — the destination is
    /// requested and answered — so the rejection assertions above (exactly
    /// one recorded request, typed 3xx) are not vacuous.
    @Test func redirectControlReachesDestinationWhenAllowed() async throws {
        let client = try makeClient(rejectsRedirects: false)
        let destination = URL(string: "http://127.0.0.1:8080/elsewhere")!
        MockURLProtocol.handler = { request, proto in
            if request.url == destination {
                // The destination answers with a typed error: reaching it at
                // all is what this control verifies.
                proto.respond(status: 404,
                              headers: ["Content-Type": "application/json"],
                              body: Data("""
                              {"code":"not_found","message":"Gone.","retryable":false}
                              """.utf8))
            } else {
                proto.redirect(to: destination, status: 302)
            }
        }
        do {
            _ = try await client.fetchCard(id: cardID)
            Issue.record("expected the destination's typed 404")
        } catch let error as PhraseMatchClientError {
            guard case .http(404, .some(let decoded)) = error else {
                Issue.record("expected .http(404) from the destination, got \(error)")
                return
            }
            #expect(decoded.code == "not_found")
        }
        let paths = MockURLProtocol.recordedRequests.compactMap(\.url?.path)
        #expect(paths == ["/api/v1/cards/\(cardID.uuidString.lowercased())", "/elsewhere"])
    }

    /// A configured client rejects a redirect on every operation and never
    /// asks the destination: one request per call under the configured prefix,
    /// including a PUT, where a 3xx is not a conflict and must not trigger the
    /// re-read either (ticket #62, AC5).
    @Test func configuredClientRejectsRedirectsWithOneRequestPerOperation() async throws {
        let client = try makeConfiguredClient(baseURLString: "https://pilot.example.org/pm",
                                              policy: .mobile,
                                              lookupDeadline: 120,
                                              requestDeadline: 15)
        let destination = URL(string: "https://elsewhere.example.org/away")!
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )

        func expectRejected(status: Int, _ call: () async throws -> Void) async throws {
            do {
                try await call()
                Issue.record("expected the redirect to surface as .http(\(status))")
            } catch let error as PhraseMatchClientError {
                guard case .http(let got, _) = error else {
                    Issue.record("expected .http(\(status)), got \(error)")
                    return
                }
                #expect(got == status)
            }
        }

        // Card GET -> 302.
        MockURLProtocol.handler = { _, proto in
            proto.redirect(to: destination, status: 302)
        }
        try await expectRejected(status: 302) { _ = try await client.fetchCard(id: cardID) }
        #expect(MockURLProtocol.recordedRequests.compactMap(\.url?.path) == [configuredCardPath])

        // History GET -> 302.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.redirect(to: destination, status: 302)
        }
        try await expectRejected(status: 302) { _ = try await client.fetchHistory(limit: 20) }
        #expect(MockURLProtocol.recordedRequests.compactMap(\.url?.path) == ["/pm/api/v1/history"])

        // Card PUT -> 307: a redirect is not a 412, so no conflict re-read.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.redirect(to: destination, status: 307)
        }
        try await expectRejected(status: 307) {
            _ = try await client.saveCard(id: cardID, revision: 1, content: content)
        }
        #expect(MockURLProtocol.recordedRequests.map(\.httpMethod) == ["PUT"],
                "a redirected save is one request: a 3xx must not trigger the conflict re-read")

        // Lookup -> 307.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { _, proto in
            proto.redirect(to: destination, status: 307)
        }
        try await expectRejected(status: 307) {
            for try await _ in client.lookup(phrase: "делать из мухи слона") {}
        }
        #expect(MockURLProtocol.recordedRequests.compactMap(\.url?.path) == ["/pm/api/v1/lookups"])
    }

    /// A stale save on a configured client performs exactly one *uncached*
    /// conflict GET — under the configured prefix, on the JSON deadline, never
    /// on the lookup stream's longer one — and attaches the re-read card to the
    /// typed conflict (ticket #62, AC5).
    @Test func configuredClientStaleSavePerformsOneUncachedConflictRead() async throws {
        let client = try makeConfiguredClient(baseURLString: "https://pilot.example.org/pm",
                                              policy: .mobile,
                                              lookupDeadline: 120,
                                              requestDeadline: 15)
        let content = try JSONDecoder().decode(
            CardContent.self, from: fixtureData("contract/fixtures/fake/make-mountain.json")
        )
        let current = try cardEnvelopeBody(revision: 4)
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "PUT" {
                proto.respond(status: 412,
                              headers: ["Content-Type": "application/json"],
                              body: staleRevisionBody)
            } else {
                proto.respond(status: 200,
                              headers: ["Content-Type": "application/json", "ETag": "\"4\""],
                              body: current)
            }
        }
        do {
            _ = try await client.saveCard(id: cardID, revision: 1, content: content)
            Issue.record("expected a conflict")
        } catch let error as PhraseMatchClientError {
            guard case .conflict(let reRead) = error else {
                Issue.record("expected .conflict, got \(error)")
                return
            }
            let current = try #require(reRead)
            #expect(current.revision == 4)
        }
        let requests = MockURLProtocol.recordedRequests
        #expect(requests.map(\.httpMethod) == ["PUT", "GET"])
        let gets = requests.filter { $0.httpMethod == "GET" }
        #expect(gets.count == 1, "a stale save performs one conflict re-read, got \(requests.count) requests")
        let reReadRequest = try #require(gets.first)
        #expect(reReadRequest.url?.path == configuredCardPath)
        // The re-read reflects what is stored right now, and runs on the
        // single-request budget.
        #expect(reReadRequest.cachePolicy == .reloadIgnoringLocalCacheData)
        for request in requests {
            #expect(request.timeoutInterval == 15,
                    "the PUT and its conflict re-read run on the JSON deadline")
        }
    }

    /// Cancelling the consumer cancels the network task and stops delivery:
    /// superseded work does not continue to emit events.
    @Test func lookupCancellationStopsDelivery() async throws {
        let chunks = try fixtureFrameChunks("generated.sse")
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200,
                                headers: ["Content-Type": "text/event-stream"])
            proto.write(chunks[0]) // accepted
            box.store(proto)
        }
        let client = try makeClient()
        let events = EventBox()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        #expect(await waitUntil { box.value != nil })
        #expect(await waitUntil { events.all.count == 1 })

        // Cancel the superseded lookup.
        consumer.cancel()
        let proto = try #require(box.value)
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))

        // Anything the server sends afterwards must not be delivered.
        proto.write(chunks[1])
        proto.write(chunks[2])
        proto.end()
        // Awaiting the cancelled consumer is deterministic: when it returns,
        // every delivered event has already been appended.
        await consumer.value
        let delivered = events.all
        #expect(delivered.count == 1)
        #expect(events.lastError == nil)
        guard case .accepted = try #require(delivered.first) else {
            Issue.record("expected accepted"); return
        }
    }

    /// A cancelled consumer must not receive events that were already queued:
    /// `AsyncThrowingStream` delivers buffered elements without re-checking
    /// cancellation, so the lookup wrapper drops them and the stream ends
    /// quietly after the last event the caller actually consumed. The
    /// cancellation-while-waiting case is covered by
    /// `lookupCancellationStopsDelivery`; this is the buffered variant.
    @Test func cancelledConsumerDoesNotReceiveQueuedEvents() async throws {
        let chunks = try fixtureFrameChunks("generated.sse")
        #expect(chunks.count == 3)
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
            ])
            proto.write(chunks[0]) // accepted
            box.store(proto)
        }
        let client = try makeClient()
        let events = EventBox()
        let gate = Gate()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                    if events.all.count == 1 {
                        // Pause after `accepted`: the remaining frames are
                        // queued while this consumer is not reading.
                        await gate.wait()
                    }
                }
            } catch {
                events.setError(error)
            }
        }
        // Release the consumer on every exit path — an assertion failure
        // before the explicit cancel/resume below must not leave the task
        // suspended at the gate.
        defer {
            consumer.cancel()
            gate.open()
        }
        #expect(await waitUntil { events.all.count == 1 })

        // Queue the rest of the stream while the consumer is paused. The
        // terminal event's teardown of the transfer proves both frames were
        // parsed and buffered for the not-yet-resumed consumer.
        let proto = try #require(box.value)
        proto.write(chunks[1]) // preview
        proto.write(chunks[2]) // complete — terminal
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))

        // Cancel the superseded lookup, then resume the consumer: the queued
        // preview and complete must not reach the caller.
        consumer.cancel()
        gate.open()
        await consumer.value

        let delivered = events.all
        #expect(delivered.count == 1)
        #expect(events.lastError == nil)
        guard case .accepted = try #require(delivered.first) else {
            Issue.record("expected accepted, got \(delivered)"); return
        }
    }

    /// A failure queued across a cancellation must not outrank it either:
    /// the stream dies before its terminal event (EOF short of `complete`
    /// is `.interruptedStream`) while the consumer is paused, the failure is
    /// retained by the runtime, and the cancelled consumer's resumption must
    /// end the iteration quietly instead of rethrowing it. The value-side
    /// counterpart is `cancelledConsumerDoesNotReceiveQueuedEvents`.
    @Test func cancelledConsumerDoesNotReceiveQueuedFailure() async throws {
        let chunks = try fixtureFrameChunks("generated.sse")
        let box = StreamBox()
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200, headers: [
                "Content-Type": "text/event-stream",
            ])
            proto.write(chunks[0]) // accepted
            box.store(proto)
        }
        let client = try makeClient()
        let events = EventBox()
        let gate = Gate()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                    if events.all.count == 1 {
                        // Pause after `accepted`: the failure below is
                        // queued while this consumer is not reading.
                        await gate.wait()
                    }
                }
            } catch {
                events.setError(error)
            }
        }
        // Release the consumer on every exit path — an assertion failure
        // before the explicit cancel/resume below must not leave the task
        // suspended at the gate.
        defer {
            consumer.cancel()
            gate.open()
        }
        #expect(await waitUntil { events.all.count == 1 })

        // End the stream without a terminal event: the lookup fails with
        // `.interruptedStream`, and the failure is buffered while the
        // consumer is paused. The transfer teardown proves the stream side
        // unwound into the failure that is about to be buffered.
        let proto = try #require(box.value)
        proto.end()
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))

        // Cancel the superseded lookup, then resume the consumer: the queued
        // failure must end the iteration quietly, not be rethrown.
        consumer.cancel()
        gate.open()
        await consumer.value

        let delivered = events.all
        #expect(delivered.count == 1)
        #expect(events.lastError == nil)
        guard case .accepted = try #require(delivered.first) else {
            Issue.record("expected accepted, got \(delivered)"); return
        }
    }

    // MARK: Durable job lookup (ticket #283)

    /// AC1: with `.jobs` and a `/pm` prefix, a lookup posts the submit to
    /// the prefixed `/api/v1/lookup-jobs` and attaches to the prefixed
    /// events route — both with the Bearer device token, the POST with an
    /// `Idempotency-Key` — and delivers the shared `job-generated.sse`
    /// fixture through its terminal `complete`, skipping the `progress`
    /// frames as unknown events.
    @Test func jobLookupSubmitsThenStreamsEvents() async throws {
        let submit = try jobSubmitDocument()
        let generated = try fixtureData("contract/fixtures/mvp/job-generated.sse")
        let eventsPath = "/pm/api/v1/lookup-jobs/\(submit.jobId.uuidString.lowercased())/events"

        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "POST" {
                proto.respond(status: 201,
                              headers: ["Content-Type": "application/json",
                                        "Location": "/api/v1/lookup-jobs/\(submit.jobId.uuidString)"],
                              body: submit.data)
            } else {
                proto.beginResponse(status: 200, headers: [
                    "Content-Type": "text/event-stream",
                    "Cache-Control": "no-cache",
                ])
                proto.write(generated)
                proto.end()
            }
        }
        let client = try makeJobClient()
        var received: [ServerEvent] = []
        for try await event in client.lookup(phrase: "делать из мухи слона") {
            received.append(event)
        }

        // The documented event order is accepted -> progress -> preview ->
        // progress x3 -> complete: the progress frames are unknown events
        // and never reach the view layer, so the delivered sequence is the
        // three known events, ending in the terminal complete.
        #expect(received.count == 3)
        guard case .accepted(let accepted) = try #require(received.first) else {
            Issue.record("expected accepted first, got \(received)")
            return
        }
        #expect(accepted.requestId == submit.jobId,
                "the accepted frame's jobId reaches AcceptedEvent.requestId")
        guard case .preview = try #require(received.dropFirst().first) else {
            Issue.record("expected preview second, got \(received)")
            return
        }
        guard case .complete(let complete) = try #require(received.last) else {
            Issue.record("expected complete last, got \(received)")
            return
        }
        #expect(complete.servedFrom == .generated)
        #expect(complete.card.revision == 1)

        // The two requests: the prefixed submit, then the prefixed events
        // route, both carrying the Bearer device token.
        #expect(MockURLProtocol.recordedRequests.count == 2)
        let submitRequest = try #require(MockURLProtocol.recordedRequests.first)
        #expect(submitRequest.httpMethod == "POST")
        #expect(encodedPath(of: submitRequest.url) == "/pm/api/v1/lookup-jobs")
        #expect(submitRequest.value(forHTTPHeaderField: "Authorization")
                == "Bearer \(jobDeviceToken)")
        let idempotencyKey = try #require(
            submitRequest.value(forHTTPHeaderField: "Idempotency-Key"))
        #expect(UUID(uuidString: idempotencyKey) != nil,
                "the idempotency key is a fresh UUID")
        // The submit body is the contract's lookup request shape.
        let body = try #require(MockURLProtocol.body(of: submitRequest))
        let expectedRequest = try JSONDecoder().decode(
            LookupRequestBody.self,
            from: fixtureData("contract/fixtures/wire/lookup-request.json")
        )
        #expect(try JSONDecoder().decode(LookupRequestBody.self, from: body) == expectedRequest)

        let eventsRequest = try #require(MockURLProtocol.recordedRequests.last)
        #expect(eventsRequest.httpMethod == "GET")
        #expect(encodedPath(of: eventsRequest.url) == eventsPath)
        #expect(eventsRequest.value(forHTTPHeaderField: "Authorization")
                == "Bearer \(jobDeviceToken)")
        #expect(eventsRequest.value(forHTTPHeaderField: "Accept") == "text/event-stream")
    }

    /// AC2: a `409 lookup_in_progress` submit throws the typed HTTP error
    /// with that code — the envelope's extra `jobId` member is ignored by
    /// `ErrorEnvelope` — and no events request is sent.
    @Test func jobLookupSurfacesLookupInProgress() async throws {
        let submit = try jobSubmitDocument()
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 409,
                          headers: ["Content-Type": "application/json"],
                          body: Data("""
                          {"code":"lookup_in_progress","message":"A lookup job for this phrase is already running.","retryable":true,"jobId":"\(submit.jobId.uuidString)"}
                          """.utf8))
        }
        let client = try makeJobClient()
        do {
            for try await _ in client.lookup(phrase: "делать из мухи слона") {}
            Issue.record("expected the typed 409")
        } catch let error as PhraseMatchClientError {
            guard case .http(409, .some(let envelope)) = error else {
                Issue.record("expected .http(409), got \(error)")
                return
            }
            #expect(envelope.code == "lookup_in_progress")
            #expect(envelope.retryable)
        }
        // The refusal ends the lookup: one request only, no events attach.
        #expect(MockURLProtocol.recordedRequests.count == 1)
        #expect(MockURLProtocol.recordedRequests.first?.httpMethod == "POST")
    }

    /// AC1 (#398): a `.jobs` lookup whose account provider returns
    /// `acct-1` sends `X-Session-Credential: acct-1` on the submit and
    /// no such header on the events request.
    @Test func signedInSubmitSendsAccountCredential() async throws {
        let submit = try jobSubmitDocument()
        let generated = try fixtureData("contract/fixtures/mvp/job-generated.sse")
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "POST" {
                proto.respond(status: 201,
                              headers: ["Content-Type": "application/json"],
                              body: submit.data)
            } else {
                proto.beginResponse(status: 200, headers: [
                    "Content-Type": "text/event-stream",
                ])
                proto.write(generated)
                proto.end()
            }
        }
        let client = try makeJobClient(accountCredential: { "acct-1" })
        var received: [ServerEvent] = []
        for try await event in client.lookup(phrase: "делать из мухи слона") {
            received.append(event)
        }
        guard case .complete = received.last else {
            Issue.record("expected the lookup to complete, got \(received)")
            return
        }
        #expect(MockURLProtocol.recordedRequests.count == 2)
        let submitRequest = try #require(MockURLProtocol.recordedRequests.first)
        #expect(submitRequest.value(forHTTPHeaderField: "X-Session-Credential") == "acct-1")
        let eventsRequest = try #require(MockURLProtocol.recordedRequests.last)
        #expect(eventsRequest.value(forHTTPHeaderField: "X-Session-Credential") == nil,
                "the account header rides the submit only")
    }

    /// AC2 (#398): a `.jobs` lookup whose account provider returns nil
    /// sends no `X-Session-Credential` on the submit.
    @Test func anonymousSubmitOmitsAccountCredential() async throws {
        let submit = try jobSubmitDocument()
        let generated = try fixtureData("contract/fixtures/mvp/job-generated.sse")
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "POST" {
                proto.respond(status: 201,
                              headers: ["Content-Type": "application/json"],
                              body: submit.data)
            } else {
                proto.beginResponse(status: 200, headers: [
                    "Content-Type": "text/event-stream",
                ])
                proto.write(generated)
                proto.end()
            }
        }
        let client = try makeJobClient(accountCredential: { nil })
        var received: [ServerEvent] = []
        for try await event in client.lookup(phrase: "делать из мухи слона") {
            received.append(event)
        }
        guard case .complete = received.last else {
            Issue.record("expected the lookup to complete, got \(received)")
            return
        }
        #expect(MockURLProtocol.recordedRequests.count == 2)
        #expect(MockURLProtocol.recordedRequests.first?
            .value(forHTTPHeaderField: "X-Session-Credential") == nil,
                "an anonymous submit carries no account header")
    }

    /// AC3 (#398): a submit answered 401 while `acct-1` was sent calls
    /// `onAccountRejected("acct-1")` once, makes exactly one request and
    /// throws `.http(status: 401, …)` — no resubmit.
    @Test func unauthorizedSubmitReportsTheRejectedCredentialOnce() async throws {
        let rejections = RejectionBox()
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 401,
                          headers: ["Content-Type": "application/json"],
                          body: Data("""
                          {"code":"unauthorized","message":"The session credential is unknown or expired.","retryable":false}
                          """.utf8))
        }
        let client = try makeJobClient(accountCredential: { "acct-1" },
                                       onAccountRejected: { rejections.record($0) })
        do {
            for try await _ in client.lookup(phrase: "делать из мухи слона") {}
            Issue.record("expected the typed 401")
        } catch let error as PhraseMatchClientError {
            guard case .http(401, _) = error else {
                Issue.record("expected .http(401), got \(error)")
                return
            }
        }
        #expect(MockURLProtocol.recordedRequests.count == 1)
        #expect(MockURLProtocol.recordedRequests.first?
            .value(forHTTPHeaderField: "X-Session-Credential") == "acct-1")
        #expect(rejections.all == ["acct-1"])
    }

    /// AC3: an events stream kept open past `lookupDeadline` throws
    /// `.timeout` — one budget covering the submit and the stream alike —
    /// and cancels the open transfer.
    @Test func jobLookupTimesOutOnAnOpenStream() async throws {
        let client = try makeJobClient(resourceDeadline: 0.5)
        let submit = try jobSubmitDocument()
        let chunks = try fixtureFrameChunks("job-generated.sse",
                                            directory: "contract/fixtures/mvp")
        let box = StreamBox()
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "POST" {
                proto.respond(status: 201,
                              headers: ["Content-Type": "application/json"],
                              body: submit.data)
            } else {
                proto.beginResponse(status: 200, headers: [
                    "Content-Type": "text/event-stream",
                ])
                proto.write(chunks[0]) // accepted
                box.store(proto)
                // The events response stays open: only the deadline can
                // end it.
            }
        }
        let events = EventBox()
        let consumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    events.append(event)
                }
            } catch {
                events.setError(error)
            }
        }
        #expect(await waitUntil { events.all.count == 1 })

        await consumer.value

        #expect(events.all.count == 1)
        guard case .accepted = try #require(events.all.first) else {
            Issue.record("expected accepted, got \(events.all)")
            return
        }
        guard case .some(.timeout) = events.lastError as? PhraseMatchClientError else {
            Issue.record("expected .timeout, got \(String(describing: events.lastError))")
            return
        }
        // The deadline cancelled the open events transfer itself.
        let proto = try #require(box.value)
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))
        #expect(!proto.didComplete)
    }

    /// AC4 (owner decision "Q1 A"): the same phrase after a timed-out
    /// attempt — the job still running on the server — reuses the
    /// `Idempotency-Key`, and the 200 replay re-attaches to the same
    /// job's events route; a submit started the moment the completed
    /// lookup delivers its terminal result uses a new key, because the
    /// finished attempt's key is retired before the terminal event is
    /// delivered.
    @Test func jobLookupReusesTheKeyOnlyAfterAnUnfinishedAttempt() async throws {
        let submit = try jobSubmitDocument()
        let chunks = try fixtureFrameChunks("job-generated.sse",
                                            directory: "contract/fixtures/mvp")
        let eventsPath = "/pm/api/v1/lookup-jobs/\(submit.jobId.uuidString.lowercased())/events"
        let client = try makeJobClient(resourceDeadline: 0.5)

        // Attempt 1: the submit is admitted (201) and the events response
        // stays open past the deadline — a timeout with the job still
        // running.
        let openStream = StreamBox()
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "POST" {
                proto.respond(status: 201,
                              headers: ["Content-Type": "application/json"],
                              body: submit.data)
            } else {
                proto.beginResponse(status: 200, headers: [
                    "Content-Type": "text/event-stream",
                ])
                proto.write(chunks[0]) // accepted
                openStream.store(proto)
                // The events response stays open: only the deadline can
                // end it.
            }
        }
        let firstEvents = EventBox()
        let firstConsumer = Task {
            do {
                for try await event in client.lookup(phrase: "делать из мухи слона") {
                    firstEvents.append(event)
                }
            } catch {
                firstEvents.setError(error)
            }
        }
        #expect(await waitUntil { firstEvents.all.count == 1 })
        await firstConsumer.value
        #expect(firstEvents.all.count == 1)
        guard case .some(.timeout) = firstEvents.lastError as? PhraseMatchClientError else {
            Issue.record("expected .timeout, got \(String(describing: firstEvents.lastError))")
            return
        }
        let firstKey = try #require(
            MockURLProtocol.recordedRequests.first?.value(forHTTPHeaderField: "Idempotency-Key"))
        #expect(UUID(uuidString: firstKey) != nil)
        // The deadline cancelled the open events transfer itself.
        let openProto = try #require(openStream.value)
        #expect(await waitUntil({ openProto.didStop }, timeout: .seconds(5)))
        #expect(!openProto.didComplete)

        // Attempt 2: the same phrase is submitted again while the job
        // runs: the submit is answered 200 — the idempotent replay of
        // the same job. The timed-out attempt left its key retained, so
        // this submit reuses it and attaches to the same job's events.
        MockURLProtocol.reset()
        MockURLProtocol.handler = { request, proto in
            if request.httpMethod == "POST" {
                proto.respond(status: 200,
                              headers: ["Content-Type": "application/json"],
                              body: submit.data)
            } else {
                proto.beginResponse(status: 200, headers: [
                    "Content-Type": "text/event-stream",
                ])
                for chunk in chunks { proto.write(chunk) }
                proto.end()
            }
        }
        var sawTerminalComplete = false
        var resubmitted: Task<Void, any Error>?
        for try await event in client.lookup(phrase: "делать из мухи слона") {
            if case .complete = event {
                sawTerminalComplete = true
                // The completed lookup's terminal result must arrive
                // only after its key is retired: resubmit the phrase at
                // once, from the consumer that just saw the terminal
                // event, and the fresh submit must use a new key.
                resubmitted = Task {
                    for try await _ in client.lookup(phrase: "делать из мухи слона") {}
                }
            }
        }
        #expect(sawTerminalComplete)
        let replaySubmit = try #require(
            MockURLProtocol.recordedRequests.first { $0.httpMethod == "POST" })
        let replayKey = try #require(replaySubmit.value(forHTTPHeaderField: "Idempotency-Key"))
        #expect(replayKey == firstKey,
                "an unfinished attempt's key must be reused to re-attach")
        let replayEvents = try #require(
            MockURLProtocol.recordedRequests.first { $0.httpMethod == "GET" })
        #expect(encodedPath(of: replayEvents.url) == eventsPath,
                "the replay re-attaches to the same job's events route")

        // The immediate resubmission after the completed lookup used a
        // fresh key: the finished attempt's key was retired before its
        // terminal event was delivered.
        try await resubmitted?.value
        let thirdKey = try #require(
            MockURLProtocol.recordedRequests
                .filter { $0.httpMethod == "POST" }
                .last?
                .value(forHTTPHeaderField: "Idempotency-Key"))
        #expect(thirdKey != firstKey, "a finished attempt's key must not be reused")
        #expect(UUID(uuidString: thirdKey) != nil)
    }

    /// AC7: a default-constructed client — no transport argument — still
    /// posts the request-stream route `POST /api/v1/lookups`, carrying
    /// neither the device token nor an idempotency key.
    @Test func defaultTransportStillPostsToLookups() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [MockURLProtocol.self]
        let client = try PhraseMatchClient(baseURLString: "http://127.0.0.1:8080",
                                           session: URLSession(configuration: configuration))
        MockURLProtocol.handler = { _, proto in
            proto.respond(status: 503,
                          headers: ["Content-Type": "application/json"],
                          body: Data("""
                          {"code":"busy","message":"Try again.","retryable":true}
                          """.utf8))
        }
        do {
            for try await _ in client.lookup(phrase: "делать из мухи слона") {}
            Issue.record("expected the typed 503")
        } catch let error as PhraseMatchClientError {
            guard case .http(503, _) = error else {
                Issue.record("expected .http(503), got \(error)")
                return
            }
        }
        let recorded = try #require(MockURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "POST")
        #expect(recorded.url?.path == "/api/v1/lookups")
        #expect(recorded.value(forHTTPHeaderField: "Authorization") == nil)
        #expect(recorded.value(forHTTPHeaderField: "Idempotency-Key") == nil)
    }

    /// A malformed frame for a known event is a typed SSE error.
    @Test func lookupMalformedEventIsTyped() async throws {
        MockURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 200,
                                headers: ["Content-Type": "text/event-stream"])
            proto.write(Data("event: accepted\ndata: {not json}\n\n".utf8))
            proto.end()
        }
        let client = try makeClient()
        do {
            for try await _ in client.lookup(phrase: "x") {}
            Issue.record("expected malformedEvent")
        } catch let error as PhraseMatchClientError {
            guard case .malformedEvent(let details) = error else {
                Issue.record("expected .malformedEvent, got \(error)")
                return
            }
            #expect(details.eventName == "accepted")
        }
    }
}

/// Test-side mirror of the `POST /lookups` body fixture.
private struct LookupRequestBody: Codable, Equatable {
    var phrase: String
    var sourceLanguage: String
    var targetLanguages: [String]
}