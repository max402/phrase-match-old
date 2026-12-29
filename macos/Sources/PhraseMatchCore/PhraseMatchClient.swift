import Foundation

/// Typed failures of the PhraseMatch HTTP and SSE contract.
///
/// The contract distinguishes errors that happen before a stream starts
/// (HTTP statuses with the `{code,message,retryable}` envelope), conflicts
/// during a card save, and streams that die before their terminal event.
/// Each is exposed as a distinct case so views can react without inspecting
/// strings.
public enum PhraseMatchClientError: Error, Equatable, Sendable {
    /// The configured base URL is not a loopback http(s) URL, or carries a
    /// query or fragment that endpoint paths would otherwise inherit.
    case invalidBaseURL(String)
    /// A history `limit` outside the contract range 1...100.
    case invalidLimit(Int)
    /// The card PUT body is over the contract's 32 KiB request cap, so the
    /// client refuses it instead of sending a body the backend rejects with
    /// `413 payload_too_large` before decoding (see
    /// `PhraseMatchClient.maxRequestBodyBytes`). `byteCount` is the length of
    /// the exact body the PUT would have sent.
    case requestBodyTooLarge(byteCount: Int, limit: Int)
    /// A non-success HTTP status. `error` is the decoded `{code,message,
    /// retryable}` envelope when the body carried one.
    case http(status: Int, error: ErrorEnvelope?)
    /// A card PUT hit a stale revision (412). `current` is the card
    /// re-read (without reusing a cached response) after the conflict, or
    /// nil when that re-read itself failed. The conflict is typed either
    /// way so the editor can keep the user's draft and reload deliberately
    /// (plan §5.5).
    case conflict(current: CardEnvelope?)
    /// A card response carried no `ETag` header.
    case missingETag
    /// The lookup stream ended (EOF or broken transport) before its
    /// terminal event: an interrupted lookup.
    case interruptedStream
    /// An SSE frame for a known event could not be decoded.
    case malformedEvent(ServerEventError)
    /// A `200` response whose content type is not `text/event-stream`.
    case unexpectedContentType(String)
    /// A success body could not be decoded into the contract type.
    case invalidResponse(String)
    /// A transport-level failure; carries the underlying description.
    case transport(String)
    /// The device has no network connection at all
    /// (`URLError.notConnectedToInternet`): an offline device, not a backend
    /// that is merely down or refusing connections.
    case offline
    /// The endpoint's host could not be found or reached
    /// (`URLError.cannotFindHost`, `URLError.dnsLookupFailed`,
    /// `URLError.cannotConnectToHost`): the name resolves nowhere, or nothing
    /// answers at the address.
    case unreachable
    /// The operation's deadline elapsed — the lookup stream's or a single
    /// JSON request's, whichever budget the call was configured with.
    case timeout
}

/// Rejects every HTTP redirect so a request stays on the configured
/// loopback origin (plan §2: no cross-origin access). Used for both the
/// JSON calls and the lookup stream: the task then completes with the 3xx
/// response and the caller surfaces it as a typed HTTP error.
///
/// Tests may construct the delegate with `rejectsRedirects: false` to hand
/// the redirect back and let the session follow it — the control that proves
/// the rejection assertion is not vacuous.
final class RedirectRejectingDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let rejectsRedirects: Bool

    init(rejectsRedirects: Bool) {
        self.rejectsRedirects = rejectsRedirects
        super.init()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(rejectsRedirects ? nil : request)
    }
}

/// The event sequence returned by `lookup(phrase:)`.
///
/// A thin `AsyncSequence` wrapper around the `AsyncThrowingStream` that
/// carries the events. Its iterator checks cancellation at every boundary —
/// before suspending, on the value path, and on the throwing path: the
/// stream's own iterator hands already-buffered elements *and* retained
/// failures to a cancelled consumer without re-checking cancellation (the
/// buffered fast path never suspends), so a superseded lookup could
/// otherwise still deliver a queued `preview` or `complete`, or rethrow a
/// queued `.interruptedStream`, to a caller that has moved on. A cancelled
/// consumer ends the lookup quietly at the next boundary instead.
public struct LookupStream: AsyncSequence, Sendable {
    public typealias Element = ServerEvent

    private let stream: AsyncThrowingStream<ServerEvent, any Error>
    private let continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation

    /// Wrap the stream built by `build`. The build closure runs synchronously
    /// during initialization, so the continuation is captured before the
    /// wrapper escapes.
    init(_ build: (AsyncThrowingStream<ServerEvent, any Error>.Continuation) -> Void) {
        var captured: AsyncThrowingStream<ServerEvent, any Error>.Continuation!
        stream = AsyncThrowingStream { continuation in
            captured = continuation
            build(continuation)
        }
        continuation = captured
    }

    public func makeAsyncIterator() -> Iterator {
        Iterator(stream: stream, continuation: continuation)
    }

    /// The iterator: drops events *and* failures that were queued across a
    /// cancellation and ends the lookup quietly instead of delivering them.
    public struct Iterator: AsyncIteratorProtocol {
        private let continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation
        private var base: AsyncThrowingStream<ServerEvent, any Error>.AsyncIterator

        init(stream: AsyncThrowingStream<ServerEvent, any Error>,
             continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation) {
            self.continuation = continuation
            self.base = stream.makeAsyncIterator()
        }

        public mutating func next() async throws -> Element? {
            // Cancellation wins over anything queued — value *or* failure —
            // and the check must run before suspending: a failure buffered
            // while the consumer was paused (a stream that died before its
            // terminal event, say) is retained by the runtime and rethrown
            // by `base.next()` without consulting `Task.isCancelled`.
            guard !Task.isCancelled else {
                continuation.finish()
                return nil
            }
            do {
                guard let event = try await base.next() else { return nil }
                // The consumer moved on while this event sat in the buffer:
                // drop it and finish the stream — which cancels the network
                // task — rather than deliver a stale event.
                guard !Task.isCancelled else {
                    continuation.finish()
                    return nil
                }
                return event
            } catch {
                // The same guard applies to the throwing path: a queued
                // failure must not outrank a cancellation that arrived while
                // the consumer was paused. The failure has already finished
                // the stream (that is the only way `base.next()` throws), so
                // ending the iteration here needs no further teardown.
                guard !Task.isCancelled else { return nil }
                throw error
            }
        }
    }
}

/// Which lookup route `lookup(phrase:)` runs on.
///
/// `.requestStream` (the default) posts `POST /api/v1/lookups` and
/// consumes its response stream — the route both apps run today.
/// `.jobs` runs the lookup as a durable job (contract
/// docs/plan/mvp-lookup-job-contract.md): `POST /api/v1/lookup-jobs`
/// with the device token and an `Idempotency-Key`, then
/// `GET /api/v1/lookup-jobs/{jobId}/events` for the same event stream.
/// Nothing turns `.jobs` on yet: both apps keep the request stream
/// until #170 replaces it.
public enum LookupTransport: Sendable {
    /// `POST /api/v1/lookups`, consumed as it streams.
    case requestStream
    /// The durable job routes: submit, then replay the event stream.
    case jobs
}

/// The in-memory idempotency keys of the job transport, one per phrase
/// string (ticket #283, owner decision "Q1 A").
///
/// A submit generates a fresh key (`UUID().uuidString`) the first time a
/// phrase is looked up and keeps it while the attempt is unfinished: a
/// timeout, a cancellation, a transport failure, or an interrupted stream
/// leaves the key retained, so the next submit for the same phrase
/// re-attaches to the same job instead of starting a second generation.
/// A terminal event or any non-2xx answer spends the key: it is discarded,
/// and the next submit for that phrase uses a new one.
final class JobIdempotencyKeys: @unchecked Sendable {
    private let lock = NSLock()
    private var keys: [String: String] = [:]

    /// The key for `phrase`: the retained key of an unfinished attempt, or
    /// a freshly generated one, retained until the attempt finishes or is
    /// refused.
    func key(for phrase: String) -> String {
        lock.lock()
        defer { lock.unlock() }
        if let retained = keys[phrase] { return retained }
        let fresh = UUID().uuidString
        keys[phrase] = fresh
        return fresh
    }

    /// Drop the retained key for `phrase` only if it is still `key` — the
    /// key of the attempt being retired — so the next submit for the
    /// phrase uses a new one. A late exit from an attempt that a newer
    /// attempt has already replaced must not remove the newer key.
    func discard(for phrase: String, key: String) {
        lock.lock()
        defer { lock.unlock() }
        if keys[phrase] == key { keys[phrase] = nil }
    }
}

/// Supplies the credential of a live *account* session for a job submit
/// (ticket #398): called once per `.jobs` lookup, and its value — when
/// non-nil — rides the submit as `X-Session-Credential`. Returning nil
/// submits anonymously; the provider must make no request and create no
/// session to answer.
public typealias AccountCredentialProvider = @Sendable () async -> String?

/// Called with the account credential a job submit presented when the
/// submit is answered 401: the stored credential is no longer accepted,
/// so the session owner drops it before the lookup fails.
public typealias AccountRejectionHandler = @Sendable (String) async -> Void

/// The typed client for the PhraseMatch API (plan §4).
///
/// - Base URL defaults to `http://127.0.0.1:8080` and accepts a validated
///   loopback `PHRASEMATCH_BASE_URL` override; `init(configuration:)` takes a
///   validated endpoint and its deadlines instead, which is how mobile points
///   at a deployed backend.
/// - Each operation carries its own deadline, whatever session the client was
///   constructed with: the lookup stream gets `lookupDeadline`, a single JSON
///   request gets `requestDeadline`. The macOS default paths keep the
///   twelve-second resource deadline for both (plan §6).
/// - `lookup(phrase:)` streams semantic events as they arrive using
///   `URLSession.bytes(for:delegate:)`; cancelling the stream cancels the
///   network task, and a terminal event ends delivery.
public struct PhraseMatchClient: Sendable {
    /// Default loopback base URL.
    public static let defaultBaseURLString = "http://127.0.0.1:8080"

    /// Per-request deadline for every resource on the macOS default paths
    /// (plan §6: twelve seconds for the client, against a ten-second server
    /// stream budget). A `ClientConfiguration` replaces it with one deadline
    /// per operation.
    public static let resourceDeadline: TimeInterval = 12

    /// Environment override for the backend base URL. Must resolve to a
    /// loopback http(s) URL.
    public static let baseURLEnvironmentKey = "PHRASEMATCH_BASE_URL"

    /// The cache policy every *current card* read carries (T-014 review
    /// round 2 MUST_FIX 1): the editor open, the explicit conflict reload,
    /// the history selection, and the automatic post-conflict re-read all
    /// fetch `GET /cards/{id}`, and a locally cached response could serve a
    /// revision that is no longer stored — the editor would edit, and the
    /// conflict review would show, a stale card.
    static let currentCardCachePolicy: URLRequest.CachePolicy =
        .reloadIgnoringLocalCacheData

    /// The contract's request-body cap (plan §4: "cap request bodies at 32
    /// KiB before decoding"), mirrored from the backend's
    /// `CardController.MAX_BODY_BYTES`.
    ///
    /// The unit is *bytes of the body*, which is not the unit of any field
    /// limit: the schema and the backend count Unicode code points, so a
    /// draft whose every field sits at its own cap can still encode to more
    /// than 32 KiB whenever the text is multibyte (Cyrillic is 2 bytes per
    /// code point, emoji 4). `saveCard` therefore measures the exact JSON
    /// body before sending it.
    static let maxRequestBodyBytes = 32 * 1024

    /// The validated backend base URL. Contract paths are appended to its
    /// path, so a configured prefix survives: `https://host/pm` plus a lookup
    /// is `POST /pm/api/v1/lookups`.
    public let baseURL: URL

    private let session: URLSession
    private let redirectRejector: RedirectRejectingDelegate
    /// The lookup stream's deadline, enforced client-side whatever session
    /// carries it (see `withResourceDeadline`).
    private let lookupDeadline: TimeInterval
    /// A single JSON request's deadline, enforced client-side whatever session
    /// carries it (see `withResourceDeadline`).
    private let requestDeadline: TimeInterval

    /// The lookup route `lookup(phrase:)` runs on (ticket #283).
    private let lookupTransport: LookupTransport
    /// The installation's device token provider: called once per job
    /// submit and attached as `Authorization: Bearer` on the job calls.
    private let deviceToken: DeviceTokenProvider
    /// The live account credential provider (ticket #398): called once
    /// per job lookup, attached as `X-Session-Credential` on the submit
    /// only when it returns a value.
    private let accountCredential: AccountCredentialProvider
    /// Called with a credential whose job submit was answered 401.
    private let onAccountRejected: AccountRejectionHandler
    /// The retained idempotency keys of the job transport (memory only).
    private let idempotencyKeys = JobIdempotencyKeys()

    /// The resource timeout the client's own session carries: the longest of
    /// the two operation deadlines, so the transport never cuts the lookup
    /// stream short because the JSON budget is smaller. An injected session
    /// reports whatever it was built with — for those the client-side race in
    /// `withResourceDeadline` is what makes the deadlines authoritative.
    var configuredResourceTimeout: TimeInterval {
        session.configuration.timeoutIntervalForResource
    }

    /// The idle timeout the client's own session carries: also the longest of
    /// the two operation deadlines. Foundation lets a *more restrictive*
    /// session policy beat a request's own `timeoutInterval`, so the default
    /// sixty-second session value would otherwise cut a lookup configured for
    /// 120 seconds short while it waited for more data — the per-operation
    /// value on the `URLRequest` is only the ceiling the session does not
    /// clamp. An injected session reports whatever it was built with; there
    /// the client-side race in `withResourceDeadline` is authoritative.
    var configuredRequestTimeout: TimeInterval {
        session.configuration.timeoutIntervalForRequest
    }

    /// Create a client from a validated endpoint and its operation deadlines
    /// (ticket #62, GH-57): the configuration's normalised base URL, the
    /// lookup stream on `lookupDeadline`, and a single JSON request on
    /// `requestDeadline`. This is the path a mobile build uses to point at a
    /// deployed backend; the macOS defaults stay on `init(baseURLString:)`.
    ///
    /// - Parameters:
    ///   - session: an injected session (tests register mock protocols);
    ///     otherwise a session whose timeout intervals cover the longest
    ///     operation — so the session never clamps a shorter request policy
    ///     — with each request's idle timeout set to its own operation.
    ///   - lookupTransport: the lookup route `lookup(phrase:)` runs on;
    ///     the request-stream route stays the default (ticket #283).
    ///   - deviceToken: the installation's device token provider, used on
    ///     every job call when the transport is `.jobs`.
    public init(configuration: ClientConfiguration,
                session: URLSession? = nil,
                lookupTransport: LookupTransport = .requestStream,
                deviceToken: @escaping DeviceTokenProvider = DeviceToken.ephemeral,
                accountCredential: @escaping AccountCredentialProvider = { nil },
                onAccountRejected: @escaping AccountRejectionHandler = { _ in }) throws {
        self.init(baseURL: configuration.baseURL,
                  session: session,
                  lookupDeadline: configuration.lookupDeadline,
                  requestDeadline: configuration.requestDeadline,
                  rejectsRedirects: true,
                  lookupTransport: lookupTransport,
                  deviceToken: deviceToken,
                  accountCredential: accountCredential,
                  onAccountRejected: onAccountRejected)
    }

    /// Create a macOS client: the twelve-second resource deadline for every
    /// operation, on the validated `PHRASEMATCH_BASE_URL` override when one is
    /// set and on the loopback default otherwise.
    ///
    /// - Parameters:
    ///   - baseURLString: explicit base URL; when nil, the validated
    ///     `PHRASEMATCH_BASE_URL` environment override is used, falling back
    ///     to `http://127.0.0.1:8080`.
    ///   - session: an injected session (tests register mock protocols);
    ///     a fresh session with the resource deadline is built otherwise.
    ///   - lookupTransport: the lookup route `lookup(phrase:)` runs on;
    ///     the request-stream route stays the default (ticket #283).
    ///   - deviceToken: the installation's device token provider, used on
    ///     every job call when the transport is `.jobs`.
    public init(baseURLString: String? = nil,
                session: URLSession? = nil,
                lookupTransport: LookupTransport = .requestStream,
                deviceToken: @escaping DeviceTokenProvider = DeviceToken.ephemeral,
                accountCredential: @escaping AccountCredentialProvider = { nil },
                onAccountRejected: @escaping AccountRejectionHandler = { _ in }) throws {
        let raw = baseURLString
            ?? ProcessInfo.processInfo.environment[Self.baseURLEnvironmentKey]
            ?? Self.defaultBaseURLString
        self.init(baseURL: try Self.validatedBaseURL(raw),
                  session: session,
                  lookupDeadline: Self.resourceDeadline,
                  requestDeadline: Self.resourceDeadline,
                  rejectsRedirects: true,
                  lookupTransport: lookupTransport,
                  deviceToken: deviceToken,
                  accountCredential: accountCredential,
                  onAccountRejected: onAccountRejected)
    }

    /// Test-facing initializer: the shortened resource deadline and the
    /// redirect policy stay internal to the module,
    /// so the public API cannot be handed values such as `.infinity` that
    /// would trap during conversion to the timer's nanoseconds, nor silently
    /// widen the loopback-only redirect policy.
    ///
    /// - Parameter resourceDeadline: the deadline for *every* operation —
    ///   lookup and JSON alike. Each one is enforced client-side for every
    ///   session — Foundation's `timeoutInterval` measures idle time only, so
    ///   a stream that keeps trickling data would otherwise run past it.
    /// - Parameter rejectsRedirects: when false (tests only), the session
    ///   follows redirects; the control that the rejection is observable.
    init(baseURLString: String? = nil,
         session: URLSession? = nil,
         resourceDeadline: TimeInterval = PhraseMatchClient.resourceDeadline,
         rejectsRedirects: Bool = true,
         lookupTransport: LookupTransport = .requestStream,
         deviceToken: @escaping DeviceTokenProvider = DeviceToken.ephemeral,
         accountCredential: @escaping AccountCredentialProvider = { nil },
         onAccountRejected: @escaping AccountRejectionHandler = { _ in }) throws {
        let raw = baseURLString
            ?? ProcessInfo.processInfo.environment[Self.baseURLEnvironmentKey]
            ?? Self.defaultBaseURLString
        self.init(baseURL: try Self.validatedBaseURL(raw),
                  session: session,
                  lookupDeadline: resourceDeadline,
                  requestDeadline: resourceDeadline,
                  rejectsRedirects: rejectsRedirects,
                  lookupTransport: lookupTransport,
                  deviceToken: deviceToken,
                  accountCredential: accountCredential,
                  onAccountRejected: onAccountRejected)
    }

    /// The one designated initializer: the two deadlines are stored as given,
    /// and only a session the client builds itself is configured.
    private init(baseURL: URL,
                 session: URLSession?,
                 lookupDeadline: TimeInterval,
                 requestDeadline: TimeInterval,
                 rejectsRedirects: Bool,
                 lookupTransport: LookupTransport,
                 deviceToken: @escaping DeviceTokenProvider,
                 accountCredential: @escaping AccountCredentialProvider = { nil },
                 onAccountRejected: @escaping AccountRejectionHandler = { _ in }) {
        self.baseURL = baseURL
        self.lookupDeadline = lookupDeadline
        self.requestDeadline = requestDeadline
        self.lookupTransport = lookupTransport
        self.deviceToken = deviceToken
        self.accountCredential = accountCredential
        self.onAccountRejected = onAccountRejected
        self.redirectRejector = RedirectRejectingDelegate(rejectsRedirects: rejectsRedirects)
        if let session {
            self.session = session
        } else {
            let configuration = URLSessionConfiguration.default
            let longestOperation = max(lookupDeadline, requestDeadline)
            // `timeoutIntervalForResource` is a ceiling on the whole transfer,
            // so it takes the *longest* operation: a lookup may legitimately run
            // for its full budget while a JSON request is cut off far earlier.
            // `timeoutIntervalForRequest` takes the same value only because a
            // more restrictive *session* policy outranks a request's own
            // `timeoutInterval`: left at the sixty-second default it would cap a
            // 120-second lookup stream at 60 seconds of waiting for data. It
            // stays above every per-operation idle timeout, so it never decides
            // which operation ends when — the shorter per-operation value on the
            // `URLRequest` in `send` and `runLookup`, plus the client-side race,
            // do that.
            configuration.timeoutIntervalForResource = longestOperation
            configuration.timeoutIntervalForRequest = longestOperation
            self.session = URLSession(configuration: configuration)
        }
    }

    /// Validate a base URL: absolute, http(s), loopback only, and free of
    /// query or fragment (endpoint paths are built through `URLComponents`
    /// and must not land inside an inherited query or fragment). The
    /// service binds to `127.0.0.1` and there is no cross-origin access
    /// (plan §2), so a non-loopback override is a configuration error.
    public static func validatedBaseURL(_ raw: String) throws -> URL {
        guard let url = URL(string: raw),
              let scheme = url.scheme?.lowercased(),
              ["http", "https"].contains(scheme),
              let host = url.host.map({ $0.lowercased() }),
              ["127.0.0.1", "::1", "[::1]", "localhost"].contains(host),
              url.query == nil,
              url.fragment == nil
        else {
            throw PhraseMatchClientError.invalidBaseURL(raw)
        }
        return url
    }

    // MARK: - Card GET

    /// `GET /cards/{id}`: returns the card with its strong ETag.
    ///
    /// The read bypasses the local HTTP cache
    /// (`currentCardCachePolicy`, T-014 review round 2 MUST_FIX 1): the
    /// editor open, the explicit conflict reload, and the history
    /// selection all go through this fetch, and a cached response could
    /// hand the editor a revision that is no longer stored.
    public func fetchCard(id: UUID) async throws -> FetchedCard {
        var request = URLRequest(url: cardURL(id))
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.cachePolicy = Self.currentCardCachePolicy
        let (data, http) = try await send(request)
        guard (200..<300).contains(http.statusCode) else {
            throw httpError(status: http.statusCode, body: data)
        }
        return try FetchedCard(
            card: decode(CardEnvelope.self, from: data),
            etag: try requireETag(http)
        )
    }

    // MARK: - History GET

    /// `GET /history?limit=<n>&before=<id>`: one page of lookup history.
    ///
    /// `before` is an exclusive cursor and stays a decimal string (the
    /// contract keeps bigint precision for JavaScript); `limit` defaults to
    /// 20 and must sit in 1...100.
    public func fetchHistory(limit: Int? = nil, before: String? = nil) async throws -> HistoryPage {
        let effectiveLimit = limit ?? 20
        guard (1...100).contains(effectiveLimit) else {
            throw PhraseMatchClientError.invalidLimit(effectiveLimit)
        }
        var query = [URLQueryItem(name: "limit", value: String(effectiveLimit))]
        if let before, !before.isEmpty {
            query.append(URLQueryItem(name: "before", value: before))
        }
        var request = URLRequest(url: historyURL(query: query))
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        let credential = await accountCredential()
        if let credential {
            request.setValue("Bearer \(credential)", forHTTPHeaderField: "Authorization")
        }
        let (data, http) = try await send(request)
        guard (200..<300).contains(http.statusCode) else {
            if http.statusCode == 401, let credential {
                await onAccountRejected(credential)
            }
            throw httpError(status: http.statusCode, body: data)
        }
        return try decode(HistoryPage.self, from: data)
    }

    // MARK: - Card PUT

    /// `PUT /cards/{id}` with the complete content and the exact strong
    /// `If-Match: "<revision>"` precondition.
    ///
    /// On a stale revision (412) the current card is re-read — without
    /// reusing a cached response — and the typed `.conflict` is thrown
    /// either way: with the re-read card when it is available, or with
    /// `nil` when the re-read itself fails, so the editor can still surface
    /// the conflict and keep the user's draft (plan §5.5).
    ///
    /// The exact body is measured against the 32 KiB request cap first: the
    /// backend enforces that cap on the raw bytes *before* decoding and
    /// before the `If-Match` precondition, so an oversized body earns a
    /// `413` whatever the revision is and can never be saved as submitted.
    /// Refusing it here issues no request and leaves the draft untouched.
    public func saveCard(id: UUID, revision: Int, content: CardContent) async throws -> FetchedCard {
        let body = try WireCoding.makeEncoder().encode(content)
        guard body.count <= Self.maxRequestBodyBytes else {
            throw PhraseMatchClientError.requestBodyTooLarge(
                byteCount: body.count, limit: Self.maxRequestBodyBytes
            )
        }
        var request = URLRequest(url: cardURL(id))
        request.httpMethod = "PUT"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        // Strong ETag: quoted revision, never a weak `W/` validator.
        request.setValue("\"\(revision)\"", forHTTPHeaderField: "If-Match")
        request.httpBody = body
        let (data, http) = try await send(request)
        guard (200..<300).contains(http.statusCode) else {
            if http.statusCode == 412 {
                // Re-read the current card on conflict (plan §4/§5.5); a
                // failed re-read still yields the typed conflict. Cancellation
                // of the re-read is *not* a failed re-read: it propagates so
                // a cancelled save is not masked as `.conflict(current: nil)`.
                let current = try await latestCardAfterConflict(id: id)
                // The re-read reports every transport, status, and decoding
                // failure as `nil`, so the save has to name a cancelled
                // caller itself: an editor closed while the re-read was
                // settling must end as cancellation, not as a conflict —
                // with or without the re-read card (ticket #62, AC4).
                try Task.checkCancellation()
                throw PhraseMatchClientError.conflict(current: current)
            }
            throw httpError(status: http.statusCode, body: data)
        }
        return try FetchedCard(
            card: decode(CardEnvelope.self, from: data),
            etag: try requireETag(http)
        )
    }

    /// The card as stored right now, after a 412 conflict. The re-read must
    /// not be served from cache, and any failure (transport, status, or
    /// decoding) yields nil: the caller still throws the typed conflict.
    /// Cancellation is the exception — it propagates instead of masquerading
    /// as a failed re-read.
    private func latestCardAfterConflict(id: UUID) async throws -> CardEnvelope? {
        var request = URLRequest(url: cardURL(id))
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.cachePolicy = Self.currentCardCachePolicy
        do {
            let (data, http) = try await send(request)
            guard (200..<300).contains(http.statusCode) else { return nil }
            return try decode(CardEnvelope.self, from: data)
        } catch is CancellationError {
            throw CancellationError()
        } catch let error as URLError where error.code == .cancelled {
            throw CancellationError()
        } catch {
            return nil
        }
    }

    // MARK: - Lookup stream

    /// Run a lookup and stream its semantic events as they arrive, without
    /// waiting for the response to finish.
    ///
    /// On the default `.requestStream` transport this is `POST /lookups`
    /// consumed as it streams. On `.jobs` (ticket #283) the same stream
    /// comes from the durable job routes — submit, then the job's events —
    /// under one `lookupDeadline`; see `runJobLookup`.
    ///
    /// Delivery rules from the contract (plan §4):
    /// - Events are yielded as frames complete: `accepted`, at most one
    ///   provisional `preview`, then exactly one terminal `complete` or
    ///   `lookup_error`. Unknown event names are ignored for forward
    ///   compatibility.
    /// - A stream that ends before its terminal event — EOF, a broken
    ///   transport, or an unterminated trailing frame — throws
    ///   `.interruptedStream`.
    /// - The stream runs on the configured `lookupDeadline`; expiry throws
    ///   `.timeout` and consumer cancellation is quiet.
    /// - Cancelling the consumer (or the stream) cancels the network task;
    ///   reaching the terminal event also cancels it, so superseded or
    ///   dismissed lookups stop delivering and stop consuming a slot. Events
    ///   already queued at cancellation time are dropped, not delivered
    ///   (see `LookupStream`).
    public func lookup(phrase: String) -> LookupStream {
        LookupStream { continuation in
            let task = Task {
                do {
                    // The lookup deadline holds for the whole stream on
                    // every session: an idle-timeout-only Foundation setup
                    // would never cut off a stream that keeps delivering
                    // data. On the job transport it covers the submit and
                    // the events stream alike: one lookup, one budget.
                    try await withResourceDeadline(lookupDeadline) {
                        switch self.lookupTransport {
                        case .requestStream:
                            try await self.runLookup(phrase: phrase, continuation: continuation)
                        case .jobs:
                            try await self.runJobLookup(phrase: phrase, continuation: continuation)
                        }
                    }
                } catch is CancellationError {
                    // The consumer went away: cancellation is not a failure.
                    continuation.finish()
                } catch let error as URLError where error.code == .cancelled {
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            // Forward cancellation to the network task, whatever ends the
            // stream first.
            continuation.onTermination = { _ in
                task.cancel()
            }
        }
    }

    /// Race one operation against its own deadline, for every session the
    /// client was constructed with.
    ///
    /// Foundation only enforces `URLRequest.timeoutInterval` (and
    /// `URLSessionConfiguration.timeoutIntervalForRequest`) as *idle*
    /// timeouts — they reset whenever data arrives — `timeoutIntervalForResource`
    /// is a ceiling the client cannot share between a long lookup and a short
    /// JSON request, and an injected session may carry no resource timeout at
    /// all. Racing the work against a timer enforces the configured deadline
    /// regardless: when it expires, the work task is cancelled — which tears
    /// down the underlying transport — and `.timeout` is thrown.
    ///
    /// A cancelled caller wins over anything the race had already settled on:
    /// the group drains first and the parent's cancellation is checked on both
    /// exits, so an abandoned call reports cancellation rather than a queued
    /// `.timeout` or network failure (ticket #62, AC4).
    ///
    /// - Parameter deadline: the budget for *this* operation — the lookup
    ///   stream's or a single JSON request's. The race, not the session's
    ///   timeouts, is what the contract relies on.
    private func withResourceDeadline<T: Sendable>(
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
                // when the caller cancels an in-flight request, the timer
                // wakes with `CancellationError` and has to lose the race
                // against the cancelled work as *cancellation* — reporting
                // `.deadlineExceeded` here would turn a cancelled request
                // into a spurious `.timeout`. When the work finishes first,
                // `cancelAll()` stops this timer
                // and its (unread) `CancellationError` is discarded with it.
                try await Task.sleep(nanoseconds: nanoseconds)
                return .deadlineExceeded
            }
            // Both child tasks are always pending at this point, so `next()`
            // yields a result rather than nil; a child that throws (only the
            // cancellation path) is recorded and reported after the group has
            // drained, below.
            let raced: Result<DeadlineRace<T>, any Error>
            do {
                raced = .success(try await group.next()!)
            } catch {
                raced = .failure(error)
            }
            // The loser is cancelled: on expiry this tears down the transfer;
            // on completion it stops the timer. Drain it here rather than at
            // the group's end so the cancellation check below sees a group
            // with nothing left in flight — and swallow its teardown failure,
            // which belongs to that teardown, not to the caller.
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
            // `next()` hands a finished value or an already-produced failure
            // to a cancelled parent without consulting its cancellation. A
            // caller that went away mid-call must not inherit a `.timeout` or
            // an `.offline` the race happened to settle with first (ticket
            // #62, AC4), so cancellation outranks both exits.
            try Task.checkCancellation()
            switch raced {
            case .success(.finished(let value)):
                return value
            case .success(.deadlineExceeded):
                throw PhraseMatchClientError.timeout
            case .failure(let error):
                throw error
            }
        }
    }

    private enum DeadlineRace<T: Sendable>: Sendable {
        case finished(T)
        case deadlineExceeded
    }

    private func runLookup(
        phrase: String,
        continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation
    ) async throws {
        var request = URLRequest(url: url(path: "/api/v1/lookups"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        request.httpBody = try WireCoding.makeEncoder().encode(LookupRequest(phrase: phrase))
        // The lookup's own idle timeout: a stream that keeps trickling bytes
        // never trips it, which is why the client-side race carries the real
        // budget.
        request.timeoutInterval = lookupDeadline

        let bytes: URLSession.AsyncBytes
        let response: URLResponse
        do {
            (bytes, response) = try await session.bytes(for: request, delegate: redirectRejector)
        } catch {
            // The stream never started: a transport failure is typed as
            // such, deadline expiry as `.timeout`.
            throw mapLookupFailure(error, streamStarted: false)
        }
        // Release the transfer on every exit path — terminal event, typed
        // error, cancellation, deadline, or broken transport — by cancelling
        // the task behind the byte stream directly, even while the response
        // is still open.
        defer { bytes.task.cancel() }

        do {
            try await consumeLookup(bytes: bytes, response: response, continuation: continuation)
        } catch {
            // After the headers arrived, a broken stream before the
            // terminal event is an interrupted lookup.
            throw mapLookupFailure(error, streamStarted: true)
        }
    }

    // MARK: - Durable job lookup (transport `.jobs`)

    /// The durable job lookup (ticket #283, contract
    /// docs/plan/mvp-lookup-job-contract.md): submit the phrase with the
    /// device token and an `Idempotency-Key`, then stream the job's
    /// events through the same `consumeLookup` the request-stream route
    /// feeds.
    ///
    /// One `lookupDeadline` covers the submit and the events stream —
    /// the caller's race in `lookup(phrase:)` wraps both. Redirects stay
    /// rejected and non-2xx answers go through `httpError(status:body:)`;
    /// nothing here retries or reconnects.
    ///
    /// Idempotency key policy (owner decision "Q1 A"): the phrase's key
    /// is retained across an unfinished attempt — a timeout, a
    /// cancellation, a transport failure, or an interrupted stream — so
    /// the next submit for the same phrase re-attaches to the same job;
    /// a terminal event or any non-2xx answer spends the key and the next
    /// submit uses a new one.
    ///
    /// The spend is ordered with delivery: a terminal event reaches the
    /// consumer before this function can observe it, and a caller that
    /// resubmits the phrase the moment `complete` arrives must not see
    /// the finished attempt's key. The guarded discard therefore runs
    /// from `consumeLookup`'s terminal callback — before the terminal
    /// event is yielded — and is scoped to this attempt's key, so a
    /// late exit from an overlapping attachment cannot retire the key a
    /// newer attempt has stored.
    private func runJobLookup(
        phrase: String,
        continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation
    ) async throws {
        let token = try deviceToken()
        // The account credential rides the submit only (ticket #398): one
        // read per lookup, whatever the submit's answer.
        let credential = await accountCredential()
        let idempotencyKey = idempotencyKeys.key(for: phrase)
        let retireKey = {
            self.idempotencyKeys.discard(for: phrase, key: idempotencyKey)
        }
        do {
            let jobId = try await submitLookupJob(phrase: phrase,
                                                  deviceToken: token,
                                                  idempotencyKey: idempotencyKey,
                                                  accountCredential: credential)
            // `consumeLookup` returns only on the terminal event, and its
            // terminal callback has retired this attempt's key before the
            // event was delivered.
            try await streamLookupJobEvents(jobId: jobId,
                                            deviceToken: token,
                                            continuation: continuation,
                                            onTerminal: retireKey)
        } catch {
            // A refusal — any non-2xx answer, surfaced as the typed HTTP
            // error — spends the key too. Every other failure keeps it
            // retained for the re-attach.
            if case .http = error as? PhraseMatchClientError {
                retireKey()
            }
            throw error
        }
    }

    /// `POST /api/v1/lookup-jobs`: the submit. Accepts `201` (new job)
    /// or `200` (idempotent replay of an existing job) and reads the
    /// `jobId` out of the status document; any other answer is the typed
    /// HTTP error carrying the envelope.
    private func submitLookupJob(phrase: String,
                                 deviceToken: String,
                                 idempotencyKey: String,
                                 accountCredential: String? = nil) async throws -> UUID {
        var request = URLRequest(url: url(path: "/api/v1/lookup-jobs"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("Bearer \(deviceToken)", forHTTPHeaderField: "Authorization")
        request.setValue(idempotencyKey, forHTTPHeaderField: "Idempotency-Key")
        if let accountCredential {
            request.setValue(accountCredential, forHTTPHeaderField: "X-Session-Credential")
        }
        request.httpBody = try WireCoding.makeEncoder().encode(LookupRequest(phrase: phrase))
        // The submit runs on the lookup's budget, not the JSON one: one
        // lookup, one deadline.
        request.timeoutInterval = lookupDeadline

        let data: Data
        let http: HTTPURLResponse
        do {
            (data, http) = try await performSend(request)
        } catch {
            // The stream never started: a transport failure is typed as
            // such, deadline expiry as `.timeout`.
            throw mapLookupFailure(error, streamStarted: false)
        }
        guard http.statusCode == 200 || http.statusCode == 201 else {
            // A 401 on a submit that presented an account credential means
            // that credential is no longer accepted: report it (once, for
            // the value this submit actually sent) before throwing, and
            // never resubmit. An anonymous 401 has nothing to report.
            if http.statusCode == 401, let accountCredential {
                await onAccountRejected(accountCredential)
            }
            throw httpError(status: http.statusCode, body: data)
        }
        // The status document carries more (status, attempt, timestamps);
        // the client uses its `jobId` and nothing else. A 2xx whose body
        // carries no decodable UUID jobId is an invalid response, not a
        // silent guess.
        return try decode(JobSubmission.self, from: data).jobId
    }

    /// `GET /api/v1/lookup-jobs/{jobId}/events`: attach to the job's
    /// event stream with the same device token and feed the existing
    /// `consumeLookup`. No `Last-Event-ID` and no reconnect: the ticket
    /// keeps both out of scope, so an interrupted stream stays an
    /// interrupted lookup and the retained idempotency key re-attaches
    /// on the next submit instead.
    private func streamLookupJobEvents(
        jobId: UUID,
        deviceToken: String,
        continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation,
        onTerminal: (() -> Void)? = nil
    ) async throws {
        var request = URLRequest(
            url: url(path: "/api/v1/lookup-jobs/\(jobId.uuidString.lowercased())/events")
        )
        request.httpMethod = "GET"
        request.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        request.setValue("Bearer \(deviceToken)", forHTTPHeaderField: "Authorization")
        request.timeoutInterval = lookupDeadline

        let bytes: URLSession.AsyncBytes
        let response: URLResponse
        do {
            (bytes, response) = try await session.bytes(for: request, delegate: redirectRejector)
        } catch {
            // The stream never started: a transport failure is typed as
            // such, deadline expiry as `.timeout`.
            throw mapLookupFailure(error, streamStarted: false)
        }
        // Release the transfer on every exit path, exactly as the
        // request-stream route does.
        defer { bytes.task.cancel() }

        do {
            try await consumeLookup(bytes: bytes, response: response,
                                    continuation: continuation, onTerminal: onTerminal)
        } catch {
            // After the headers arrived, a broken stream before the
            // terminal event is an interrupted lookup.
            throw mapLookupFailure(error, streamStarted: true)
        }
    }

    /// The `jobId` member of the submit's status document. The other
    /// members (`status`, `attempt`, timestamps, `result`, `error`) are
    /// ignored: JSON decoding skips unknown members, and the client only
    /// ever uses the identifier to attach to the events route.
    private struct JobSubmission: Decodable, Sendable {
        let jobId: UUID
    }

    /// Consume a 200 event-stream response: deliver frames as they complete,
    /// finish on the terminal event, and treat anything else as interrupted.
    ///
    /// `onTerminal` runs synchronously before the terminal event is
    /// yielded, so any state the attempt must commit — the job
    /// transport's idempotency-key retirement — is done by the time the
    /// terminal result can wake the consumer and start another operation.
    private func consumeLookup(
        bytes: URLSession.AsyncBytes,
        response: URLResponse,
        continuation: AsyncThrowingStream<ServerEvent, any Error>.Continuation,
        onTerminal: (() -> Void)? = nil
    ) async throws {
        guard let http = response as? HTTPURLResponse else {
            throw PhraseMatchClientError.transport("lookup response has no HTTP header block")
        }

        guard http.statusCode == 200 else {
            // Errors before the stream start carry the JSON envelope (plan
            // §4). Drain the body, capped, and surface it typed.
            var body = Data()
            for try await byte in bytes {
                body.append(byte)
                if body.count > 64 * 1024 { break }
            }
            throw httpError(status: http.statusCode, body: body)
        }
        guard let contentType = http.value(forHTTPHeaderField: "Content-Type"),
              contentType.contains("text/event-stream") else {
            throw PhraseMatchClientError.unexpectedContentType(
                http.value(forHTTPHeaderField: "Content-Type") ?? "none"
            )
        }

        var parser = SSEParser()
        var sawTerminal = false
        frameLoop: for try await byte in bytes {
            for frame in parser.feed([byte]) {
                guard case .decoded(let event) = try decodeFrame(frame) else { continue }
                if event.isTerminal {
                    // Commit the attempt's state before the terminal
                    // event can wake the consumer.
                    onTerminal?()
                    sawTerminal = true
                    continuation.yield(event)
                    continuation.finish()
                    break frameLoop
                }
                continuation.yield(event)
            }
        }
        // EOF: per the SSE framing algorithm a frame is dispatched only on
        // its terminating blank line, so an unterminated trailing frame is
        // discarded (not flushed). Anything short of a terminal event is an
        // interrupted lookup.
        parser.finish()
        guard sawTerminal else {
            throw PhraseMatchClientError.interruptedStream
        }
    }

    /// Map a lookup failure onto the typed contract errors, in this order of
    /// precedence: consumer cancellation stays a `CancellationError` (quiet),
    /// deadline expiry becomes `.timeout`, a stream that broke *after* the
    /// response started becomes `.interruptedStream` whatever the transport
    /// said about why, and only a failure *before* the stream started names
    /// the network condition — offline, unreachable, or transport.
    /// Errors that are already part of the typed contract pass through.
    private func mapLookupFailure(_ error: any Error, streamStarted: Bool) -> any Error {
        if let clientError = error as? PhraseMatchClientError {
            return clientError
        }
        if error is CancellationError {
            return error
        }
        if let urlError = error as? URLError {
            switch urlError.code {
            case .cancelled:
                return CancellationError()
            case .timedOut:
                return PhraseMatchClientError.timeout
            default:
                break
            }
        }
        if streamStarted {
            return PhraseMatchClientError.interruptedStream
        }
        if let urlError = error as? URLError {
            return Self.networkError(for: urlError.code)
                ?? PhraseMatchClientError.transport(urlError.localizedDescription)
        }
        return PhraseMatchClientError.transport(String(describing: error))
    }

    /// The typed error for a transport failure that names the *network*
    /// rather than the request: a device with no connection at all is
    /// `.offline`, and a host that cannot be resolved or answered is
    /// `.unreachable`. Both are retryable, and both are distinct from
    /// `.transport` so a client can tell "no network on this device" from
    /// "something went wrong on the way to the backend" (ticket #62).
    /// Cancellation and deadline expiry are handled by the callers before
    /// this is consulted, so they keep their precedence.
    ///
    /// - Returns: the typed error, or nil when the code says nothing more
    ///   than "transport".
    private static func networkError(for code: URLError.Code) -> PhraseMatchClientError? {
        switch code {
        case .notConnectedToInternet:
            return .offline
        case .cannotFindHost, .dnsLookupFailed, .cannotConnectToHost:
            return .unreachable
        default:
            return nil
        }
    }

    private enum FrameDelivery {
        case decoded(ServerEvent)
        case ignored
    }

    /// Decode one frame. Unknown event names are ignored for forward
    /// compatibility; undecodable data for a known event is a typed error.
    private func decodeFrame(_ frame: SSEFrame) throws -> FrameDelivery {
        do {
            let event = try ServerEvent(frame: frame)
            // Plan §4: unknown event names may be ignored for forward
            // compatibility, so they never reach the view layer.
            if case .unknown = event { return .ignored }
            return .decoded(event)
        } catch let error as ServerEventError {
            // A keep-alive style blank frame ("message" with no data) is
            // ignored rather than fatal.
            if error.eventName == "message" && frame.data.isEmpty { return .ignored }
            throw PhraseMatchClientError.malformedEvent(error)
        }
    }

    // MARK: - Helpers

    /// Build an endpoint URL from the base URL through `URLComponents`, so
    /// the contract path is always a path — never inherited query or
    /// fragment content of an accepted override.
    ///
    /// The concatenation happens on `percentEncodedPath`, not `path`: `path`
    /// is the *decoded* form, so reading the configured prefix through it and
    /// assigning the result back would turn an escaped slash kept by the
    /// endpoint validation (`/My%20Path/Deep%2FValue`, see
    /// `ClientConfigurationTests`) into a real path separator and send the
    /// request to another route. Only *literal* trailing slashes are trimmed —
    /// a trailing `%2F` is path content, not a separator.
    private func url(path: String, query: [URLQueryItem] = []) -> URL {
        var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false)
            ?? URLComponents(string: baseURL.absoluteString)
        var basePath = components?.percentEncodedPath ?? ""
        while basePath.hasSuffix("/") { basePath.removeLast() }
        components?.percentEncodedPath = basePath + path
        if !query.isEmpty {
            components?.queryItems = query
        }
        guard let url = components?.url else {
            // `path` and the base are static contract constants; a failure
            // here is a programming error.
            return URL(fileURLWithPath: baseURL.absoluteString + path)
        }
        return url
    }

    private func cardURL(_ id: UUID) -> URL {
        url(path: "/api/v1/cards/\(id.uuidString.lowercased())")
    }

    private func historyURL(query: [URLQueryItem]) -> URL {
        url(path: "/api/v1/history", query: query)
    }

    /// Run one JSON call on the request deadline: GET a card, GET a history
    /// page, PUT a card, and the uncached re-read after a conflict all share
    /// this single-request budget, never the lookup stream's longer one.
    private func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        // The JSON deadline holds on every construction path, including an
        // injected session whose configuration carries no timeout.
        var prepared = request
        prepared.timeoutInterval = requestDeadline
        let request = prepared
        return try await withResourceDeadline(requestDeadline) {
            try await self.performSend(request)
        }
    }

    /// One `data(for:)` round trip, with the transport's failures mapped onto
    /// the typed contract errors. Cancellation is checked first, so a call the
    /// caller abandoned stays a `CancellationError` — never a `.timeout`, and
    /// never an `.offline`/`.unreachable` report that would hide the cancel
    /// (ticket #62, AC4). Then an idle timeout the session tripped itself is
    /// `.timeout`, an offline or unreachable network is typed as such, and
    /// anything else stays `.transport`.
    private func performSend(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        do {
            let (data, response) = try await session.data(for: request, delegate: redirectRejector)
            guard let http = response as? HTTPURLResponse else {
                throw PhraseMatchClientError.transport("response has no HTTP header block")
            }
            return (data, http)
        } catch let error as PhraseMatchClientError {
            throw error
        } catch is CancellationError {
            throw CancellationError()
        } catch let error as URLError where error.code == .cancelled {
            throw CancellationError()
        } catch let error as URLError {
            throw transportError(error)
        } catch {
            throw PhraseMatchClientError.transport(String(describing: error))
        }
    }

    private func transportError(_ error: URLError) -> PhraseMatchClientError {
        if error.code == .timedOut { return .timeout }
        return Self.networkError(for: error.code)
            ?? .transport(error.localizedDescription)
    }

    private func httpError(status: Int, body: Data) -> PhraseMatchClientError {
        let envelope = try? WireCoding.makeDecoder().decode(ErrorEnvelope.self, from: body)
        return .http(status: status, error: envelope)
    }

    private func decode<T: Decodable & Sendable>(_ type: T.Type, from data: Data) throws -> T {
        do {
            return try WireCoding.makeDecoder().decode(type, from: data)
        } catch {
            throw PhraseMatchClientError.invalidResponse("undecodable \(type): \(error)")
        }
    }

    private func requireETag(_ http: HTTPURLResponse) throws -> String {
        guard let etag = http.value(forHTTPHeaderField: "ETag"), !etag.isEmpty else {
            throw PhraseMatchClientError.missingETag
        }
        return etag
    }
}
