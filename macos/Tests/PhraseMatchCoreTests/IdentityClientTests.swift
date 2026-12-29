import Foundation
@testable import PhraseMatchCore
import Testing

// GH-311: the shared Swift session client against a local stub transport —
// every acceptance criterion is proved with the exact recorded request:
// AC1 one POST to /api/v1/sessions/anonymous returning the stub credential,
// AC2 the Bearer credential and the {"idToken":"tok"} body on the exchange
// route, AC3 the configured percent-encoded prefix surviving on the wire for
// every modeled route (the nonce route named by the ticket), and AC4 the 409
// account_deletion_pending restore offer mapping separately from a 401. Plus
// the current and restore routes, the strict body decoding, the sign-in route
// order, the redirect rejection, and the request deadline.

// MARK: - Stub transport

/// A `URLProtocol` stub server whose behaviour each test supplies through the
/// static handler: the request is recorded, and the handler answers it —
/// immediately (`respond`), as a redirect (`redirect`), in controlled pieces
/// (`beginResponse`/`write`/`end`), or with a transport failure (`fail`).
/// The `PhraseMatchClientTests` mock is private to that file, and this ticket
/// touches only these two files, so the identity suite carries its own copy
/// of the same control surface.
private final class StubURLProtocol: URLProtocol, @unchecked Sendable {
    typealias Handler = @Sendable (URLRequest, StubURLProtocol) -> Void

    nonisolated(unsafe) static var handler: Handler?
    nonisolated(unsafe) static var recordedRequests: [URLRequest] = []

    static func reset() {
        handler = nil
        recordedRequests = []
    }

    private let lock = NSLock()
    private var finished = false
    private var stopped = false

    /// True once `stopLoading` ran: the transfer was torn down (cancellation
    /// or deadline expiry) rather than completing normally.
    var didStop: Bool {
        lock.lock(); defer { lock.unlock() }
        return stopped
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
            client?.urlProtocol(self, didFailWithError: URLError(.cancelled))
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

    /// Report a redirect through Foundation's redirect callback, so the
    /// session runs its real redirect handling and consults the task
    /// delegate's `willPerformHTTPRedirection`.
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
        lock.lock()
        let isDone = stopped || finished
        lock.unlock()
        if isDone { return }
        client?.urlProtocol(self, didLoad: data)
    }

    func end() {
        lock.lock()
        finished = true
        lock.unlock()
        client?.urlProtocolDidFinishLoading(self)
    }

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

/// Thread-safe handoff of a stub instance from the transport thread to the
/// test.
private final class StubBox: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: StubURLProtocol?

    func store(_ proto: StubURLProtocol) {
        lock.lock(); stored = proto; lock.unlock()
    }

    var value: StubURLProtocol? {
        lock.lock(); defer { lock.unlock() }
        return stored
    }
}

// MARK: - Harness helpers

/// Poll `condition` until true or the timeout expires; returns whether it held.
private func waitUntil(_ condition: @Sendable () -> Bool, timeout: Duration = .seconds(10)) async -> Bool {
    let deadline = ContinuousClock.now + timeout
    while !condition() {
        if ContinuousClock.now >= deadline { return false }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    return true
}

/// The percent-encoded path Foundation reports for a URL: the spelling that
/// left the client. `URL.path` is decoded, so it cannot tell an escaped
/// separator kept as path content (`/proxy%2Fapi`) apart from a real one
/// (`/proxy/api`).
private func encodedPath(of url: URL?) -> String? {
    guard let url, let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
    else { return nil }
    return components.percentEncodedPath
}

/// An identity client on the suite's stub transport.
private func makeIdentityClient(baseURLString: String = "http://127.0.0.1:8080",
                                requestDeadline: TimeInterval = PhraseMatchClient.resourceDeadline,
                                deviceToken: DeviceTokenProvider? = nil
) throws -> IdentityClient {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [StubURLProtocol.self]
    return try IdentityClient(baseURLString: baseURLString,
                              session: URLSession(configuration: configuration),
                              requestDeadline: requestDeadline,
                              deviceToken: deviceToken)
}

private let principalId = "11111111-1111-1111-1111-111111111111"
private let expiresAtText = "2026-01-01T00:00:00Z"

/// The 201 issued-session body the stub answers with.
private func issuedSessionBody(credential: String = "cred-issued") -> Data {
    Data("""
    {"principalId":"\(principalId)","credential":"\(credential)","expiresAt":"\(expiresAtText)"}
    """.utf8)
}

/// The 200 current-session body the stub answers with.
private let currentSessionBody = Data("""
{"principalId":"\(principalId)","expiresAt":"\(expiresAtText)"}
""".utf8)

/// The 201 nonce body the stub answers with.
private let nonceBody = Data("""
{"nonce":"nonce-1","expiresAt":"\(expiresAtText)"}
""".utf8)

/// The exact instant the stub's `expiresAt` text names, built independently
/// of the client's decoder.
private let expiresAtInstant: Date = {
    var components = DateComponents()
    components.year = 2026
    components.month = 1
    components.day = 1
    components.timeZone = TimeZone(identifier: "UTC")
    return Calendar(identifier: .gregorian).date(from: components)!
}()

private let jsonHeaders = ["Content-Type": "application/json"]

// MARK: - Tests

@Suite(.serialized) struct IdentityClientTests {
    init() {
        StubURLProtocol.reset()
    }

    // MARK: Base URL validation

    /// A refused base URL is this client's `invalidBaseURL`, carrying the
    /// same raw string `PhraseMatchClient` rejected — a caller that catches
    /// `IdentityClientError` must see the configuration error.
    @Test func refusedBaseURLIsIdentityInvalidBaseURL() throws {
        let raw = "https://pilot.example.org"
        do {
            _ = try IdentityClient(baseURLString: raw)
            Issue.record("expected invalidBaseURL for \(raw)")
        } catch IdentityClientError.invalidBaseURL(let rejected) {
            #expect(rejected == raw)
        }
        do {
            _ = try IdentityClient(baseURLString: raw,
                                   requestDeadline: PhraseMatchClient.resourceDeadline)
            Issue.record("expected invalidBaseURL for \(raw) on the test initializer")
        } catch IdentityClientError.invalidBaseURL(let rejected) {
            #expect(rejected == raw)
        }
    }

    // MARK: AC1 — anonymous creation

    /// AC1: `createAnonymous()` records exactly one POST to
    /// `/api/v1/sessions/anonymous` and returns the stub's credential with
    /// the principal and expiry from the 201 body.
    @Test func createAnonymousPostsApiV1SessionsAnonymous() async throws {
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 201, headers: jsonHeaders,
                          body: issuedSessionBody(credential: "cred-anon-1"))
        }
        let client = try makeIdentityClient()
        let session = try await client.createAnonymous()

        #expect(session.credential == "cred-anon-1")
        #expect(session.principalId == principalId)
        #expect(session.expiresAt == expiresAtInstant)

        let recorded = try #require(StubURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "POST")
        #expect(encodedPath(of: recorded.url) == "/api/v1/sessions/anonymous")
        #expect(recorded.value(forHTTPHeaderField: "Accept") == "application/json")
        #expect(StubURLProtocol.recordedRequests.count == 1,
                "the client issues no follow-up call")
    }

    // MARK: AC2 — the exchange route's Bearer and ID token

    /// AC2: `exchangeGoogle` sends `Authorization: Bearer <credential>` and
    /// the body exactly `{"idToken":"tok"}` with the concrete JSON media
    /// type to `POST /api/v1/sessions/google`, and returns the 201 session.
    @Test func exchangeGoogleSendsBearerAndIdToken() async throws {
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 201, headers: jsonHeaders,
                          body: issuedSessionBody(credential: "cred-account"))
        }
        let client = try makeIdentityClient()
        let session = try await client.exchangeGoogle(credential: "cred-1", idToken: "tok")

        #expect(session.credential == "cred-account")
        #expect(session.principalId == principalId)

        let recorded = try #require(StubURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "POST")
        #expect(encodedPath(of: recorded.url) == "/api/v1/sessions/google")
        #expect(recorded.value(forHTTPHeaderField: "Authorization") == "Bearer cred-1")
        #expect(recorded.value(forHTTPHeaderField: "Content-Type") == "application/json")
        let sentBody = try #require(StubURLProtocol.body(of: recorded))
        #expect(String(data: sentBody, encoding: .utf8) == #"{"idToken":"tok"}"#)
    }

    /// AC4 (#398): `exchangeGoogle` on a client with device token `dt`
    /// sends `X-Device-Token: dt`.
    @Test func exchangeSendsDeviceTokenHeader() async throws {
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 201, headers: jsonHeaders,
                          body: issuedSessionBody(credential: "cred-account"))
        }
        let client = try makeIdentityClient(deviceToken: { "dt" })
        _ = try await client.exchangeGoogle(credential: "cred-1", idToken: "tok")

        let recorded = try #require(StubURLProtocol.recordedRequests.first)
        #expect(encodedPath(of: recorded.url) == "/api/v1/sessions/google")
        #expect(recorded.value(forHTTPHeaderField: "X-Device-Token") == "dt")
        #expect(StubURLProtocol.recordedRequests.count == 1)
    }

    /// AC5 (#398): `restoreGoogle` on a client with device token `dt`
    /// sends `X-Device-Token: dt`.
    @Test func restoreSendsDeviceTokenHeader() async throws {
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 201, headers: jsonHeaders,
                          body: issuedSessionBody(credential: "cred-restored"))
        }
        let client = try makeIdentityClient(deviceToken: { "dt" })
        _ = try await client.restoreGoogle(credential: "cred-1", idToken: "tok")

        let recorded = try #require(StubURLProtocol.recordedRequests.first)
        #expect(encodedPath(of: recorded.url) == "/api/v1/sessions/google/restore")
        #expect(recorded.value(forHTTPHeaderField: "X-Device-Token") == "dt")
        #expect(StubURLProtocol.recordedRequests.count == 1)
    }

    // MARK: AC3 — the configured prefix survives on the wire

    /// AC3: a base URL with a percent-encoded prefix
    /// (`http://127.0.0.1:8080/proxy%2Fapi`) keeps that prefix on every
    /// identity route — the ticket names the nonce route, and the client
    /// preserves prefixes on all of them, so every modeled route is asserted:
    /// the escaped slash stays one path segment (`/proxy%2Fapi/api/v1/…`,
    /// never `/proxy/api/…`), and no query or fragment is inherited.
    @Test func prefixedBaseURLKeepsThePrefixOnTheNonceRoute() async throws {
        StubURLProtocol.handler = { request, proto in
            let path = request.url?.path ?? ""
            if path.hasSuffix("/current") {
                proto.respond(status: 200, headers: jsonHeaders, body: currentSessionBody)
            } else if path.hasSuffix("/nonce") {
                proto.respond(status: 201, headers: jsonHeaders, body: nonceBody)
            } else {
                proto.respond(status: 201, headers: jsonHeaders,
                              body: issuedSessionBody(credential: "cred-prefixed"))
            }
        }
        let client = try makeIdentityClient(baseURLString: "http://127.0.0.1:8080/proxy%2Fapi")

        _ = try await client.createAnonymous()
        _ = try await client.current(credential: "cred-1")
        let nonce = try await client.googleNonce(credential: "cred-1")
        _ = try await client.exchangeGoogle(credential: "cred-1", idToken: "tok")
        _ = try await client.restoreGoogle(credential: "cred-1", idToken: "tok")

        #expect(nonce.nonce == "nonce-1")
        let recorded = StubURLProtocol.recordedRequests
        #expect(recorded.count == 5)
        #expect(encodedPath(of: recorded[0].url) == "/proxy%2Fapi/api/v1/sessions/anonymous")
        #expect(encodedPath(of: recorded[1].url) == "/proxy%2Fapi/api/v1/sessions/current")
        // The ticket's example: the prefix keeps its escape on the nonce route.
        #expect(encodedPath(of: recorded[2].url) == "/proxy%2Fapi/api/v1/sessions/google/nonce")
        #expect(encodedPath(of: recorded[3].url) == "/proxy%2Fapi/api/v1/sessions/google")
        #expect(encodedPath(of: recorded[4].url) == "/proxy%2Fapi/api/v1/sessions/google/restore")
        for request in recorded {
            #expect(request.url?.query == nil)
            #expect(request.url?.fragment == nil)
        }
        // The decoded spelling cannot tell the escaped prefix from a mangled
        // one; the assertions above read `percentEncodedPath` for that reason.
        #expect(recorded[2].url?.path == "/proxy/api/api/v1/sessions/google/nonce")
    }

    // MARK: AC4 — the deletion-pending restore offer is distinct from 401

    /// AC4: the exchange route's `409 account_deletion_pending` — the restore
    /// offer — throws `.accountDeletionPending`, while a `401` on any identity
    /// route throws `.unauthorized`, whatever the body says. A `409` with any
    /// other envelope code is an ordinary `.http` failure, not the offer.
    @Test func deletionPendingIsDistinctFromUnauthorized() async throws {
        // The restore offer on the exchange route.
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 409, headers: jsonHeaders, body: Data("""
            {"code":"account_deletion_pending","message":"this account is scheduled for deletion; confirm to restore it","retryable":false}
            """.utf8))
        }
        let client = try makeIdentityClient()
        do {
            _ = try await client.exchangeGoogle(credential: "cred-1", idToken: "tok")
            Issue.record("expected the restore offer")
        } catch let error as IdentityClientError {
            guard case .accountDeletionPending = error else {
                Issue.record("expected .accountDeletionPending, got \(error)")
                return
            }
        }

        // A 401 on the current route, with the `unauthorized` envelope the
        // backend answers: the status alone is the verdict.
        StubURLProtocol.reset()
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 401, headers: jsonHeaders, body: Data("""
            {"code":"unauthorized","message":"this route needs a session credential","retryable":false}
            """.utf8))
        }
        do {
            _ = try await client.current(credential: "stale-credential")
            Issue.record("expected unauthorized")
        } catch let error as IdentityClientError {
            guard case .unauthorized = error else {
                Issue.record("expected .unauthorized, got \(error)")
                return
            }
        }

        // The 401 verdict does not depend on the body: an unreadable or
        // foreign envelope is still `.unauthorized`.
        StubURLProtocol.reset()
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 401, headers: jsonHeaders, body: Data("not json".utf8))
        }
        do {
            _ = try await client.googleNonce(credential: "cred-1")
            Issue.record("expected unauthorized")
        } catch let error as IdentityClientError {
            guard case .unauthorized = error else {
                Issue.record("expected .unauthorized, got \(error)")
                return
            }
        }

        // A 409 that is not the restore offer stays an ordinary HTTP failure
        // carrying its envelope.
        StubURLProtocol.reset()
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 409, headers: jsonHeaders, body: Data("""
            {"code":"stale_revision","message":"conflict","retryable":true}
            """.utf8))
        }
        do {
            _ = try await client.exchangeGoogle(credential: "cred-1", idToken: "tok")
            Issue.record("expected the typed 409")
        } catch let error as IdentityClientError {
            guard case .http(409, .some(let envelope)) = error else {
                Issue.record("expected .http(409), got \(error)")
                return
            }
            #expect(envelope.code == "stale_revision")
        }
    }

    // MARK: The current route

    /// The current route resolves the presented credential: one GET to
    /// `/api/v1/sessions/current` with the Bearer header, decoding the 200
    /// `{principalId, expiresAt}` body.
    @Test func currentResolvesThePresentedCredential() async throws {
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 200, headers: jsonHeaders, body: currentSessionBody)
        }
        let client = try makeIdentityClient()
        let current = try await client.current(credential: "cred-1")

        #expect(current.principalId == principalId)
        #expect(current.expiresAt == expiresAtInstant)

        let recorded = try #require(StubURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "GET")
        #expect(encodedPath(of: recorded.url) == "/api/v1/sessions/current")
        #expect(recorded.value(forHTTPHeaderField: "Authorization") == "Bearer cred-1")
        // AC3 (GH-350): a cached 200 must not outlive a revoked session.
        #expect(recorded.cachePolicy == .reloadIgnoringLocalCacheData)
        #expect(StubURLProtocol.recordedRequests.count == 1)
    }

    // MARK: The restore route

    /// The restore confirmation posts the same headers and body as the
    /// exchange to `/api/v1/sessions/google/restore` and answers 201 like
    /// any sign-in.
    @Test func restoreGooglePostsTheConfirmationToTheRestoreRoute() async throws {
        StubURLProtocol.handler = { _, proto in
            proto.respond(status: 201, headers: jsonHeaders,
                          body: issuedSessionBody(credential: "cred-restored"))
        }
        let client = try makeIdentityClient()
        let session = try await client.restoreGoogle(credential: "cred-1", idToken: "tok")

        #expect(session.credential == "cred-restored")

        let recorded = try #require(StubURLProtocol.recordedRequests.first)
        #expect(recorded.httpMethod == "POST")
        #expect(encodedPath(of: recorded.url) == "/api/v1/sessions/google/restore")
        #expect(recorded.value(forHTTPHeaderField: "Authorization") == "Bearer cred-1")
        let sentBody = try #require(StubURLProtocol.body(of: recorded))
        #expect(String(data: sentBody, encoding: .utf8) == #"{"idToken":"tok"}"#)
    }

    // MARK: The sign-in route order

    /// The sign-in order the client supports is Android's: the nonce route
    /// first, then the exchange — one request each, in that order, and no
    /// call of either route is repeated.
    @Test func signInOrderIsNonceThenExchange() async throws {
        StubURLProtocol.handler = { request, proto in
            let path = request.url?.path ?? ""
            if path.hasSuffix("/nonce") {
                proto.respond(status: 201, headers: jsonHeaders, body: nonceBody)
            } else {
                proto.respond(status: 201, headers: jsonHeaders,
                              body: issuedSessionBody(credential: "cred-account"))
            }
        }
        let client = try makeIdentityClient()
        let nonce = try await client.googleNonce(credential: "cred-1")
        // The caller hands the nonce to the Google SDK and gets the ID token
        // for it (out of this ticket's scope); the exchange then carries it.
        _ = try await client.exchangeGoogle(credential: "cred-1", idToken: "tok-for-\(nonce.nonce)")

        let paths = StubURLProtocol.recordedRequests.compactMap { encodedPath(of: $0.url) }
        #expect(paths == ["/api/v1/sessions/google/nonce", "/api/v1/sessions/google"])
    }

    // MARK: Strict success decoding

    /// The success bodies decode strictly: a missing required field, an
    /// unknown extra property, a non-canonical `expiresAt`, and a 2xx with
    /// the wrong status are all `.invalidResponse` — the same reading the
    /// shared `WireJson` and Android's client apply.
    @Test func successBodiesDecodeStrictly() async throws {
        func expectInvalidResponse(_ body: Data, status: Int = 201) async throws {
            StubURLProtocol.reset()
            StubURLProtocol.handler = { _, proto in
                proto.respond(status: status, headers: jsonHeaders, body: body)
            }
            let client = try makeIdentityClient()
            do {
                _ = try await client.createAnonymous()
                Issue.record("expected .invalidResponse for \(String(data: body, encoding: .utf8) ?? "?") at \(status)")
            } catch let error as IdentityClientError {
                guard case .invalidResponse = error else {
                    Issue.record("expected .invalidResponse, got \(error)")
                    return
                }
            }
        }

        // A 201 body without `credential`.
        try await expectInvalidResponse(Data("""
        {"principalId":"\(principalId)","expiresAt":"\(expiresAtText)"}
        """.utf8))
        // An unknown extra property.
        try await expectInvalidResponse(Data("""
        {"principalId":"\(principalId)","credential":"c","expiresAt":"\(expiresAtText)","extra":true}
        """.utf8))
        // A non-canonical `expiresAt`: a numeric offset instead of `Z`.
        try await expectInvalidResponse(Data("""
        {"principalId":"\(principalId)","credential":"c","expiresAt":"2026-01-01T00:00:00+00:00"}
        """.utf8))
        // A 200 where the creation route answers 201.
        try await expectInvalidResponse(issuedSessionBody(), status: 200)
    }

    // MARK: No-redirect rule

    /// A redirect on an identity route is rejected like everywhere else in
    /// the client: the 3xx completes as the typed HTTP failure and the
    /// destination is never requested.
    @Test func identityRouteRedirectsAreRejected() async throws {
        let destination = URL(string: "http://127.0.0.1:8080/elsewhere")!
        StubURLProtocol.handler = { _, proto in
            proto.redirect(to: destination, status: 302)
        }
        let client = try makeIdentityClient()
        do {
            _ = try await client.createAnonymous()
            Issue.record("expected the redirect to surface as a typed HTTP error")
        } catch let error as IdentityClientError {
            guard case .http(302, _) = error else {
                Issue.record("expected .http(302), got \(error)")
                return
            }
        }
        let recorded = StubURLProtocol.recordedRequests
        #expect(recorded.count == 1, "the destination must never be requested")
        #expect(encodedPath(of: recorded.first?.url) == "/api/v1/sessions/anonymous")
    }

    // MARK: Deadline rule

    /// Every identity request runs under the request deadline on the
    /// client-side race: a response that keeps trickling data past the budget
    /// is cut off with `.timeout` and the transfer is cancelled, even though
    /// no idle timeout fires. The request also carries its idle timeout.
    @Test func identityRequestExpiresOnItsDeadline() async throws {
        let box = StubBox()
        StubURLProtocol.handler = { _, proto in
            proto.beginResponse(status: 201, headers: jsonHeaders)
            proto.write(Data("{\"principalId\":".utf8))
            box.store(proto)
            // The response stays open: only the deadline can end it.
        }
        let client = try makeIdentityClient(requestDeadline: 0.5)
        let outcome = CallOutcome()
        let caller = Task {
            do {
                _ = try await client.createAnonymous()
                outcome.complete(error: nil)
            } catch {
                outcome.complete(error: error)
            }
        }
        #expect(await waitUntil { box.value != nil })

        // Whitespace keeps the body arriving without ever completing the JSON
        // document, well inside the idle-timeout window.
        let proto = try #require(box.value)
        let pollingCeiling = ContinuousClock.now + .seconds(5)
        while !outcome.isDone && ContinuousClock.now < pollingCeiling {
            proto.write(Data(" ".utf8))
            try? await Task.sleep(nanoseconds: 25_000_000)
        }
        // A call still in flight at the ceiling gets cancelled so the await
        // below cannot hang; the assertions then report the miss.
        if !outcome.isDone { caller.cancel() }
        await caller.value

        guard case .some(.timeout) = outcome.error as? IdentityClientError else {
            Issue.record("expected .timeout, got \(String(describing: outcome.error))")
            return
        }
        #expect(await waitUntil({ proto.didStop }, timeout: .seconds(5)))
        let recorded = try #require(StubURLProtocol.recordedRequests.first)
        #expect(recorded.timeoutInterval == 0.5)
    }
}

/// Thread-safe outcome handoff for an awaited call.
private final class CallOutcome: @unchecked Sendable {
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