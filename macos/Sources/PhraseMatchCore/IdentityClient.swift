import Foundation

// GH-311 (part of #3): the shared Swift session client — the same session
// surface Android's `IdentityClient`/`OkHttpIdentityClient` implement, so Mac
// and iPhone sign in the way Android already does. The five `/api/v1` identity
// routes of the backend's `http/IdentityController.kt` (#288 moved them under
// `/api/v1`):
//
// - POST /api/v1/sessions/anonymous       -> 201 {"principalId","credential","expiresAt"}
// - GET  /api/v1/sessions/current         -> 200 {"principalId","expiresAt"} (Bearer)
// - POST /api/v1/sessions/google/nonce    -> 201 {"nonce","expiresAt"} (Bearer)
// - POST /api/v1/sessions/google          -> 201 like anonymous (Bearer + {"idToken":…})
// - POST /api/v1/sessions/google/restore  -> the exchange's confirmation (GH-290)
//
// The sign-in order is Android's (`AccountSessionManager.signIn`): mint a
// nonce, hand it to the Google SDK to get the ID token, then exchange the
// credential and the ID token. A 409 `account_deletion_pending` from the
// exchange route is the restore offer: the user confirms by posting the same
// request to the restore route. This ticket ships the client only — the
// session owner, the screens, and the Google SDK wiring come later.

/// A session the backend just issued: the anonymous creation and the Google
/// exchange answer 201 with these three values, and the credential is its one
/// and only appearance on the wire.
public struct IssuedSession: Sendable, Equatable {
    /// The principal the session resolves to (a UUID string on the wire).
    public var principalId: String
    /// The opaque session credential.
    public var credential: String
    /// When the session stops being valid: the exact canonical-UTC instant the
    /// backend sent, validated through `WireDate` like every other contract
    /// timestamp.
    public var expiresAt: Date

    public init(principalId: String, credential: String, expiresAt: Date) {
        self.principalId = principalId
        self.credential = credential
        self.expiresAt = expiresAt
    }
}

/// The caller's resolved session: what `GET /api/v1/sessions/current` answers
/// 200 with for a presented credential.
public struct CurrentSession: Sendable, Equatable {
    public var principalId: String
    public var expiresAt: Date

    public init(principalId: String, expiresAt: Date) {
        self.principalId = principalId
        self.expiresAt = expiresAt
    }
}

/// The single-use sign-in nonce minted for the caller's current session, with
/// how long it is spendable.
public struct IssuedNonce: Sendable, Equatable {
    public var nonce: String
    public var expiresAt: Date

    public init(nonce: String, expiresAt: Date) {
        self.nonce = nonce
        self.expiresAt = expiresAt
    }
}

/// Typed failures of the identity routes.
///
/// The contract distinguishes the two refusals a sign-in flow must react to
/// differently from an ordinary HTTP failure: `401 unauthorized` (no session,
/// an unknown or expired credential, a refused Google token) and `409
/// account_deletion_pending` (GH-290's restore offer — the account is awaiting
/// deletion inside its recovery window, and the user must confirm through the
/// restore route). Each is its own case, so a caller can branch on the verdict
/// without inspecting statuses or envelope strings.
public enum IdentityClientError: Error, Equatable, Sendable {
    /// The configured base URL is not a loopback http(s) URL, or carries a
    /// query or fragment that endpoint paths would otherwise inherit.
    case invalidBaseURL(String)
    /// A `401`: the credential is absent, unknown, expired, or the Google
    /// token was refused. The status is the verdict; the envelope (when the
    /// body carried one) says nothing more — `unauthorized` is the code for
    /// every refusal on these routes.
    case unauthorized
    /// A `409` whose envelope code is `account_deletion_pending`: the exchange
    /// route's restore offer. Nothing was written; confirming means posting
    /// the same request to `POST /api/v1/sessions/google/restore`.
    case accountDeletionPending
    /// Any other non-success HTTP status. `error` is the decoded
    /// `{code,message,retryable}` envelope when the body carried one.
    case http(status: Int, error: ErrorEnvelope?)
    /// A success response that is not the route's exact shape: a 2xx with the
    /// wrong status (201 for the creation routes, 200 for the current route),
    /// a body with a missing or unknown field, an undecodable body, or a
    /// non-canonical `expiresAt`.
    case invalidResponse(String)
    /// The operation's request deadline elapsed.
    case timeout
    /// A transport-level failure; carries the underlying description.
    case transport(String)
    /// The device has no network connection at all.
    case offline
    /// The endpoint's host could not be found or reached.
    case unreachable
}

/// The typed client for the five `/api/v1` identity routes (GH-311).
///
/// It follows `PhraseMatchClient`'s delivery rules exactly:
/// - the base URL is validated the same way (loopback http(s), no query or
///   fragment, `PHRASEMATCH_BASE_URL` default), and endpoint paths are
///   appended through `URLComponents.percentEncodedPath`, so a configured
///   path prefix — escapes included — survives on the wire;
/// - redirects are rejected by the same `RedirectRejectingDelegate`: a 3xx
///   completes as the typed HTTP error and the destination is never requested;
/// - every operation runs under the request deadline on a client-side race,
///   whatever session the client was constructed with, and expiry is
///   `.timeout`; caller cancellation stays cancellation.
///
/// Success bodies decode strictly: the exact field set of each route, and no
/// unknown extra property (the reading the shared `WireJson` and Android's
/// `OkHttpIdentityClient` apply — an unknown property is a refusal, not a
/// forward-compatible extra). `expiresAt` is validated as a canonical UTC
/// timestamp through `WireCoding`, like every other contract timestamp.
public struct IdentityClient: Sendable {

    /// The validated backend base URL. Contract paths are appended to its
    /// path, so a configured prefix survives.
    public let baseURL: URL

    private let session: URLSession
    private let redirectRejector: RedirectRejectingDelegate
    /// A single JSON request's deadline, enforced client-side whatever session
    /// carries it.
    private let requestDeadline: TimeInterval

    /// The installation's device token provider (ticket #398): when it
    /// yields a value, the Google exchange and restore carry it as
    /// `X-Device-Token`; a thrown read sends the request without it.
    private let deviceToken: DeviceTokenProvider?

    /// Create a client from a validated endpoint and its operation deadlines,
    /// the path a mobile build takes; the identity routes run on the
    /// configuration's `requestDeadline`.
    public init(configuration: ClientConfiguration,
                session: URLSession? = nil,
                deviceToken: DeviceTokenProvider? = nil) throws {
        self.init(baseURL: configuration.baseURL,
                  session: session,
                  requestDeadline: configuration.requestDeadline,
                  rejectsRedirects: true,
                  deviceToken: deviceToken)
    }

    /// Create a client on the validated `PHRASEMATCH_BASE_URL` override when
    /// one is set and on the loopback default otherwise, with the shared
    /// resource deadline for every request — the macOS default paths.
    public init(baseURLString: String? = nil,
                session: URLSession? = nil,
                deviceToken: DeviceTokenProvider? = nil) throws {
        let raw = baseURLString
            ?? ProcessInfo.processInfo.environment[PhraseMatchClient.baseURLEnvironmentKey]
            ?? PhraseMatchClient.defaultBaseURLString
        self.init(baseURL: try Self.validatedBaseURL(raw),
                  session: session,
                  requestDeadline: PhraseMatchClient.resourceDeadline,
                  rejectsRedirects: true,
                  deviceToken: deviceToken)
    }

    /// Test-facing initializer: the request deadline and the redirect policy
    /// stay internal to the module, mirroring `PhraseMatchClient`'s.
    init(baseURLString: String? = nil,
         session: URLSession? = nil,
         requestDeadline: TimeInterval = PhraseMatchClient.resourceDeadline,
         rejectsRedirects: Bool = true,
         deviceToken: DeviceTokenProvider? = nil) throws {
        let raw = baseURLString
            ?? ProcessInfo.processInfo.environment[PhraseMatchClient.baseURLEnvironmentKey]
            ?? PhraseMatchClient.defaultBaseURLString
        self.init(baseURL: try Self.validatedBaseURL(raw),
                  session: session,
                  requestDeadline: requestDeadline,
                  rejectsRedirects: rejectsRedirects,
                  deviceToken: deviceToken)
    }

    /// Reuse `PhraseMatchClient`'s loopback check, but surface a refusal as
    /// this client's own `invalidBaseURL` so a caller catching
    /// `IdentityClientError` sees the rejected string.
    private static func validatedBaseURL(_ raw: String) throws -> URL {
        do {
            return try PhraseMatchClient.validatedBaseURL(raw)
        } catch PhraseMatchClientError.invalidBaseURL(let rejected) {
            throw IdentityClientError.invalidBaseURL(rejected)
        }
    }

    /// The one designated initializer: the deadline is stored as given, and
    /// only a session the client builds itself is configured.
    private init(baseURL: URL,
                 session: URLSession?,
                 requestDeadline: TimeInterval,
                 rejectsRedirects: Bool,
                 deviceToken: DeviceTokenProvider? = nil) {
        self.baseURL = baseURL
        self.requestDeadline = requestDeadline
        self.deviceToken = deviceToken
        self.redirectRejector = RedirectRejectingDelegate(rejectsRedirects: rejectsRedirects)
        if let session {
            self.session = session
        } else {
            let configuration = URLSessionConfiguration.default
            // The session's intervals cover the deadline so it never clamps
            // the operation; the client-side race is what enforces it.
            configuration.timeoutIntervalForResource = requestDeadline
            configuration.timeoutIntervalForRequest = requestDeadline
            self.session = URLSession(configuration: configuration)
        }
    }

    // MARK: - Session routes

    /// `POST /api/v1/sessions/anonymous`: issues one anonymous session. The
    /// credential in the answer is its one and only appearance on the wire.
    public func createAnonymous() async throws -> IssuedSession {
        var request = URLRequest(url: url(path: "/api/v1/sessions/anonymous"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        let (data, http) = try await send(request)
        try checkStatus(http.statusCode, expectedStatus: 201, body: data)
        let wire = try IdentityClientStrict.decode(
            IssuedSessionWire.self,
            allowedKeys: ["principalId", "credential", "expiresAt"],
            from: data
        )
        return IssuedSession(principalId: wire.principalId,
                             credential: wire.credential,
                             expiresAt: wire.expiresAt)
    }

    /// `GET /api/v1/sessions/current`: resolves the presented credential to
    /// its principal, or throws `.unauthorized`.
    public func current(credential: String) async throws -> CurrentSession {
        var request = URLRequest(url: url(path: "/api/v1/sessions/current"))
        request.httpMethod = "GET"
        // A cached 200 must not outlive a revoked session: the current
        // route is always answered fresh (GH-350). No other request's
        // cache policy changes.
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue(bearer(credential), forHTTPHeaderField: "Authorization")
        let (data, http) = try await send(request)
        try checkStatus(http.statusCode, expectedStatus: 200, body: data)
        let wire = try IdentityClientStrict.decode(
            CurrentSessionWire.self,
            allowedKeys: ["principalId", "expiresAt"],
            from: data
        )
        return CurrentSession(principalId: wire.principalId, expiresAt: wire.expiresAt)
    }

    /// `POST /api/v1/sessions/google/nonce`: mints one sign-in nonce for the
    /// session the credential holds — the first step of the sign-in order
    /// (nonce, ID token, exchange).
    public func googleNonce(credential: String) async throws -> IssuedNonce {
        var request = URLRequest(url: url(path: "/api/v1/sessions/google/nonce"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue(bearer(credential), forHTTPHeaderField: "Authorization")
        let (data, http) = try await send(request)
        try checkStatus(http.statusCode, expectedStatus: 201, body: data)
        let wire = try IdentityClientStrict.decode(
            IssuedNonceWire.self,
            allowedKeys: ["nonce", "expiresAt"],
            from: data
        )
        return IssuedNonce(nonce: wire.nonce, expiresAt: wire.expiresAt)
    }

    /// `POST /api/v1/sessions/google`: exchanges the session the credential
    /// holds and the Google ID token for an account session — the last step of
    /// the sign-in order. A `.accountDeletionPending` here is the restore
    /// offer: confirm with `restoreGoogle(credential:idToken:)`.
    public func exchangeGoogle(credential: String, idToken: String) async throws -> IssuedSession {
        try await googleExchange(path: "/api/v1/sessions/google",
                                 credential: credential,
                                 idToken: idToken)
    }

    /// `POST /api/v1/sessions/google/restore`: the user's confirmation of a
    /// pending deletion (GH-290) — the same headers, body, and validation as
    /// the exchange route, with the restore flag the backend's recovery
    /// judgment reads. Inside the recovery window it answers 201 like any
    /// sign-in and clears the pending deletion.
    public func restoreGoogle(credential: String, idToken: String) async throws -> IssuedSession {
        try await googleExchange(path: "/api/v1/sessions/google/restore",
                                 credential: credential,
                                 idToken: idToken)
    }

    /// The one exchange handler behind both Google routes: the restore route
    /// differs only in the path, exactly as the backend's single handler
    /// differs only in its flag.
    private func googleExchange(path: String, credential: String, idToken: String) async throws
        -> IssuedSession {
        // The exchange body is exactly {"idToken": "…"} — one property.
        let body = try WireCoding.makeEncoder().encode(GoogleExchangeBody(idToken: idToken))
        var request = URLRequest(url: url(path: path))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(bearer(credential), forHTTPHeaderField: "Authorization")
        // The device token rides the session routes only (ticket #398):
        // a provider that throws leaves the exchange without it, never
        // fails the sign-in over a token read.
        if let deviceToken = try? deviceToken?() {
            request.setValue(deviceToken, forHTTPHeaderField: "X-Device-Token")
        }
        request.httpBody = body
        let (data, http) = try await send(request)
        try checkStatus(http.statusCode, expectedStatus: 201, body: data)
        let wire = try IdentityClientStrict.decode(
            IssuedSessionWire.self,
            allowedKeys: ["principalId", "credential", "expiresAt"],
            from: data
        )
        return IssuedSession(principalId: wire.principalId,
                             credential: wire.credential,
                             expiresAt: wire.expiresAt)
    }

    // MARK: - Response verification

    /// The status verdict for one identity route: the exact expected status
    /// (201 for the creation routes, 200 for the current route) proceeds to
    /// the strict decode; a 2xx with any *other* status is an invalid
    /// response; every non-success status is mapped by `httpFailure`.
    private func checkStatus(_ statusCode: Int, expectedStatus: Int, body: Data) throws {
        guard (200..<300).contains(statusCode) else {
            throw httpFailure(status: statusCode, body: body)
        }
        guard statusCode == expectedStatus else {
            throw IdentityClientError.invalidResponse(
                "route answers \(expectedStatus), got \(statusCode)"
            )
        }
    }

    /// A non-success status on an identity route: `401` is `.unauthorized`
    /// whatever the body says (the status is the verdict, exactly as on
    /// Android — the `unauthorized` envelope code classifies nothing), a
    /// `409` whose envelope code is `account_deletion_pending` is the restore
    /// offer, and every other status is `.http` with the decoded envelope
    /// when the body carried one.
    private func httpFailure(status: Int, body: Data) -> IdentityClientError {
        let envelope = try? WireCoding.makeDecoder().decode(ErrorEnvelope.self, from: body)
        if status == 401 { return .unauthorized }
        if status == 409, envelope?.code == "account_deletion_pending" {
            return .accountDeletionPending
        }
        return .http(status: status, error: envelope)
    }

    // MARK: - Transport

    /// Build an endpoint URL from the base URL through `URLComponents`, the
    /// same rule `PhraseMatchClient` follows: the concatenation happens on
    /// `percentEncodedPath`, so an escaped slash kept by endpoint validation
    /// stays one path segment, and only literal trailing slashes are trimmed.
    private func url(path: String) -> URL {
        var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false)
            ?? URLComponents(string: baseURL.absoluteString)
        var basePath = components?.percentEncodedPath ?? ""
        while basePath.hasSuffix("/") { basePath.removeLast() }
        components?.percentEncodedPath = basePath + path
        guard let url = components?.url else {
            // `path` and the base are static contract constants; a failure
            // here is a programming error.
            return URL(fileURLWithPath: baseURL.absoluteString + path)
        }
        return url
    }

    private func bearer(_ credential: String) -> String { "Bearer \(credential)" }

    /// Run one request on the request deadline and map its failures onto the
    /// typed contract errors — the same delivery rules as
    /// `PhraseMatchClient.send`: the deadline holds on every session through
    /// a client-side race, cancellation of the caller stays a
    /// `CancellationError`, and the transport's conditions are typed.
    private func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        var prepared = request
        prepared.timeoutInterval = requestDeadline
        let request = prepared
        return try await withRequestDeadline(requestDeadline) {
            try await self.performSend(request)
        }
    }

    /// One `data(for:)` round trip with the transport's failures mapped:
    /// cancellation first (so a call the caller abandoned stays a
    /// `CancellationError` — never a `.timeout` or an `.offline` report that
    /// would hide the cancel), then an idle timeout, then the offline and
    /// unreachable codes, and anything else stays `.transport`.
    private func performSend(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        do {
            let (data, response) = try await session.data(for: request, delegate: redirectRejector)
            guard let http = response as? HTTPURLResponse else {
                throw IdentityClientError.transport("response has no HTTP header block")
            }
            return (data, http)
        } catch let error as IdentityClientError {
            throw error
        } catch is CancellationError {
            throw CancellationError()
        } catch let error as URLError where error.code == .cancelled {
            throw CancellationError()
        } catch let error as URLError {
            throw transportError(error)
        } catch {
            throw IdentityClientError.transport(String(describing: error))
        }
    }

    private func transportError(_ error: URLError) -> IdentityClientError {
        if error.code == .timedOut { return .timeout }
        switch error.code {
        case .notConnectedToInternet:
            return .offline
        case .cannotFindHost, .dnsLookupFailed, .cannotConnectToHost:
            return .unreachable
        default:
            return .transport(error.localizedDescription)
        }
    }

    /// Race one operation against its own deadline, for every session the
    /// client was constructed with — the mechanism `PhraseMatchClient` uses,
    /// reproduced here because its helper is private to that type. Foundation
    /// only enforces idle timeouts, so a response that keeps trickling data
    /// would otherwise run forever; when the budget expires the work task is
    /// cancelled — which tears down the transfer — and `.timeout` is thrown.
    /// A cancelled caller wins over anything the race had already settled on.
    private func withRequestDeadline<T: Sendable>(
        _ deadline: TimeInterval,
        _ work: @Sendable @escaping () async throws -> T
    ) async throws -> T {
        // Clamp before converting: a value outside the representable range
        // (negative, NaN, `.infinity`) would otherwise trap the `UInt64`
        // conversion.
        let seconds = min(max(0, deadline), Double(UInt32.max))
        let nanoseconds = UInt64(seconds * 1_000_000_000)
        return try await withThrowingTaskGroup(of: DeadlineRace<T>.self) { group in
            group.addTask {
                .finished(try await work())
            }
            group.addTask {
                // The sleep's cancellation must propagate, not be swallowed:
                // when the caller cancels an in-flight request the timer wakes
                // with `CancellationError` and has to lose the race as
                // *cancellation* — reporting expiry here would turn a
                // cancelled request into a spurious `.timeout`.
                try await Task.sleep(nanoseconds: nanoseconds)
                return .deadlineExceeded
            }
            let raced: Result<DeadlineRace<T>, any Error>
            do {
                raced = .success(try await group.next()!)
            } catch {
                raced = .failure(error)
            }
            // The loser is cancelled: on expiry this tears down the transfer;
            // on completion it stops the timer. Drain it here so the
            // cancellation check below sees nothing in flight.
            group.cancelAll()
            while true {
                do {
                    if try await group.next() == nil { break }
                } catch {
                    // The cancelled loser's own teardown error: the race is
                    // already decided, so it says nothing to the caller.
                }
            }
            // A result can already have been queued when the caller cancels:
            // cancellation outranks both exits.
            try Task.checkCancellation()
            switch raced {
            case .success(.finished(let value)):
                return value
            case .success(.deadlineExceeded):
                throw IdentityClientError.timeout
            case .failure(let error):
                throw error
            }
        }
    }

    private enum DeadlineRace<T: Sendable>: Sendable {
        case finished(T)
        case deadlineExceeded
    }
}

// MARK: - Wire models

// Strict by construction: `IdentityClientStrict.decode` refuses any property
// outside each route's exact field set, the reading the shared `WireJson` and
// Android's `OkHttpIdentityClient` apply to these bodies. Timestamps decode
// through `WireCoding`'s canonical-UTC rule, so a non-canonical `expiresAt`
// is an invalid response rather than a leniently accepted one.

private struct IssuedSessionWire: Decodable, Sendable {
    var principalId: String
    var credential: String
    var expiresAt: Date
}

private struct CurrentSessionWire: Decodable, Sendable {
    var principalId: String
    var expiresAt: Date
}

private struct IssuedNonceWire: Decodable, Sendable {
    var nonce: String
    var expiresAt: Date
}

/// The exchange body: one `idToken` property, nothing else.
private struct GoogleExchangeBody: Encodable, Sendable {
    var idToken: String
}

/// The strict decoding of a route's success body: the top-level JSON object
/// must carry exactly the route's field set — a missing field fails in
/// `JSONDecoder`, and an unknown extra property is refused here before the
/// body is decoded at all.
private enum IdentityClientStrict {
    static func decode<T: Decodable & Sendable>(_ type: T.Type,
                                                allowedKeys: Set<String>,
                                                from data: Data) throws -> T {
        let object: [String: Any]
        do {
            guard let parsed = try JSONSerialization.jsonObject(with: data) as? [String: Any]
            else {
                throw IdentityClientError.invalidResponse(
                    "\(type) body is not a JSON object"
                )
            }
            object = parsed
        } catch let error as IdentityClientError {
            throw error
        } catch {
            throw IdentityClientError.invalidResponse("undecodable \(type): \(error)")
        }
        let unknown = object.keys.filter { !allowedKeys.contains($0) }.sorted()
        guard unknown.isEmpty else {
            throw IdentityClientError.invalidResponse(
                "\(type) body carries unknown fields: \(unknown.joined(separator: ", "))"
            )
        }
        do {
            return try WireCoding.makeDecoder().decode(type, from: data)
        } catch {
            throw IdentityClientError.invalidResponse("undecodable \(type): \(error)")
        }
    }
}