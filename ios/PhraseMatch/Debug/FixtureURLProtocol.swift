#if DEBUG
// The whole file is the UI-test fixture seam, so a Release build compiles none of it: no
// fixture launch hooks and no fixture-reading code — and, with the project's Debug-only copy
// phase for `contract/fixtures`, no fixture assets either (GH-57.4 AC4).
import Foundation
import PhraseMatchCore

/// The Debug fixture transport: a `URLProtocol` that answers the contract's device routes from
/// this repository's own fixtures, and holds a lookup stream's `preview` and terminal frames
/// back until something in the app releases them.
///
/// It exists so a UI test can drive the real app process — not a stubbed view model — through
/// the real transport: `PhraseMatchClient` builds the request, `URLSession` streams the bytes,
/// and `SSEParser` with `ServerEvent` decode them (AC1). Only the far end of the socket is
/// replaced, so what a test sees is what a deployed backend would make it see.
///
/// The routes it models, and what each one says:
/// - `POST /api/v1/lookups` → `200 text/event-stream`, then the installed fixture's frames:
///   `accepted` — with the file's leading comments still attached — at once, `preview` after
///   ``releasePreview()`` and the terminal frame after ``releaseTerminal()``. A fixture with no
///   preview, like `stored.sse`, needs only the terminal release.
/// - `GET /api/v1/cards/<id>` → the card the fixture's `complete` frame carries, as that frame's
///   own bytes, with the strong `ETag` its revision gives it.
/// - `GET /api/v1/history` → `wire/history-page.json` unchanged. That page names the card above,
///   so a UI test can walk history to card without a second fixture.
/// - `POST /api/v1/lookup-jobs` → `201` with `mvp/job-submit.json`, the durable job's submit
///   (GH-284): a non-JSON `Content-Type` is `415`, a missing or empty `Idempotency-Key` is
///   `400 missing_idempotency_key`, and a missing `Authorization: Bearer` token is
///   `401 job_unauthorized`. The first accepted submit's token becomes the installed job's
///   owner for the rest of the launch.
/// - `GET /api/v1/lookup-jobs/<jobId>/events` → the frames of `mvp/job-<name>.sse`, the job's
///   event stream, but only for the id `mvp/job-submit.json` carries and only for the owner
///   token: a missing token is `401 job_unauthorized`, a token other than the submit's is
///   `403 job_forbidden`. Its frames gate by position, not by event name: every frame before
///   the `preview` — or before the terminal one when there is no preview — goes at once, the
///   `preview` waits for ``releasePreview()``, and everything after it waits for
///   ``releaseTerminal()``.
/// - `PUT /api/v1/cards/<id>` → honours the precondition: `428` (`precondition_required`) with no
///   `If-Match`, `400` (`invalid_request`) for a body that is not complete card content, `412`
///   (`stale_revision`) for a validator that is not the current one, and otherwise `200` with the
///   submitted content at the next revision and a new `ETag`. The saved card is the current card
///   for the rest of the launch, which is what lets a save-and-reopen smoke test be written
///   against this transport at all.
///
/// Anything else — an unmodelled method, a path outside those routes, a card id the fixture does
/// not carry, or a header the route needs that the caller did not send — is refused *here*, in
/// the contract's `{code,message,retryable}` envelope, instead of being handed to a transport that
/// could reach the network (AC3). ``canInit(with:)`` answers `true` for every request precisely so
/// that no fallback exists.
///
/// The fixture, both gates and the trace are per *install*, not per request, and a launch installs
/// exactly one: `UITestConfiguration` calls ``install(fixture:offline:)`` from `PhraseMatchApp`,
/// and a unit test calls it directly. Both gates start closed at every install, so a fixture
/// answers the same way twice running whatever an earlier test or lookup released.
///
/// `@unchecked Sendable`: URLSession makes one instance per response, sets `request` and `client`
/// before it calls `startLoading`, and calls `startLoading` and `stopLoading` on it in order. This
/// class's own fields are read and written under `stateLock`, and every callback it makes — stream
/// headers, frame writes, the stream's finish and its teardown — runs on that response's one serial
/// drain queue, so a response's work is confined to two places: the lock, and its own queue.
final class FixtureURLProtocol: URLProtocol, @unchecked Sendable {
    /// The stages a fixture delivery pauses at, in the order the fixture's frames arrive.
    ///
    /// A stage holds its own frame and nothing else, yet frames still leave in fixture order:
    /// releasing the terminal gate does not release the preview, and it cannot pull `complete`
    /// in front of an unreleased `preview`, because the client ends a lookup at its terminal
    /// event (AC2).
    enum Stage: Hashable {
        case preview
        case terminal
    }

    /// The fixture this process replays, its two gates, and the trace of what it has done.
    private static let state = FixtureState()

    // MARK: - The installed fixture

    /// Install `name` as this process's fixture — `generated` is `wire/generated.sse` — with both
    /// stage gates closed.
    ///
    /// - Parameter offline: answer every request as a device with no connection at all, which is
    ///   how a UI test reaches `PhraseMatchClientError.offline` without touching the simulator's
    ///   own network state.
    /// - Throws: ``FixtureTransportInstallError`` when this build's bundle does not carry the
    ///   fixture, or when the card inside it cannot be read.
    static func install(fixture name: String, offline: Bool = false) throws {
        Self.state.install(script: try script(named: name), offline: offline)
    }

    /// Forget the installed fixture. A test does this when it is done with one; a launch that
    /// never passed the UI-test arguments never installed anything in the first place.
    static func reset() {
        Self.state.reset()
    }

    /// Whether this process is answering from an installed fixture. `RootView` offers the stage
    /// controls only for such a launch.
    static var isInstalled: Bool {
        Self.state.isInstalled
    }

    /// Everything the transport has done since the last install, oldest first, one line per event:
    /// `request <METHOD> <path>`, `respond <status>[ <code>]`, `deliver <event>`,
    /// `pause <event>`, `pause after commit <event>`, `advance card rev <n>`, `fail offline`,
    /// `stop`. The trace makes route and cancellation ordering observable to the tests.
    static var trace: [String] {
        Self.state.trace
    }

    /// Every byte handed to a response since the last install, in order. A byte-for-byte
    /// comparison against ``FixtureLoader``'s copy of the same fixture belongs here.
    static var servedBytes: Data {
        Self.state.served
    }

    /// Release the gate in front of the `preview` frame.
    static func releasePreview() {
        Self.state.release(.preview)
    }

    /// Release the gate in front of the terminal frame — `complete` or `lookup_error`.
    static func releaseTerminal() {
        Self.state.release(.terminal)
    }

    /// Move the served card the way an out-of-band write would (GH-122): the
    /// test changes the stored card *behind* an editor that is still open on
    /// an older revision, so the next PUT that editor sends is stale and the
    /// contract's 412 path — the client's one automatic re-read and the typed
    /// conflict — is exercised for real.
    ///
    /// `transform` receives the currently served envelope and returns the new
    /// one; the served body, `ETag` and revision are derived from it, and a
    /// later save compares against the new validator. A no-op when the
    /// installed fixture carries no card.
    static func advanceCurrentCard(applying transform: (CardEnvelope) -> CardEnvelope) {
        Self.state.advanceCard(applying: transform)
    }

    // MARK: - URLProtocol

    /// `true` for every request, so a session built on this transport has no route left to fall
    /// back on: an unmodelled request is answered here rather than sent to a host (AC3).
    override class func canInit(with request: URLRequest) -> Bool { true }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let method = request.httpMethod ?? "GET"
        Self.state.log("request \(method) \(Self.requestPath(of: request))")

        guard let url = request.url else {
            Self.state.log("fail badURL")
            fail(with: URLError(.badURL))
            return
        }
        guard let snapshot = Self.state.snapshot() else {
            // Built on this transport with nothing installed: answer in the one language the
            // client already understands instead of falling back to the network.
            respond(status: 404, code: "not_found", message: "no fixture is installed in this launch",
                    to: url)
            return
        }
        guard !snapshot.offline else {
            Self.state.log("fail offline")
            fail(with: URLError(.notConnectedToInternet))
            return
        }
        guard let route = Self.route(of: request, method: method, script: snapshot.script) else {
            respond(status: 404, code: "not_found",
                    message: "the fixture transport models only \(Self.modelledRoutes(snapshot.script))",
                    to: url)
            return
        }
        if let problem = Self.headerProblem(of: request, route: route) {
            respond(status: problem.status, code: problem.code, message: problem.message, to: url)
            return
        }

        switch route {
        case .lookup:
            openStream(to: url, frames: snapshot.script.frames)
        case .jobSubmit:
            // The contract's owner is the token that submitted the job (contract §4): the first
            // accepted submit of this install fixes it, and the events route answers for that
            // token alone from then on.
            if let token = Self.bearerToken(of: request) {
                Self.state.recordJobOwner(token)
            }
            respond(status: 201, headers: ["Content-Type": "application/json"],
                    body: snapshot.script.jobSubmit, to: url)
        case .jobEvents:
            if let token = Self.bearerToken(of: request),
               let owner = Self.state.currentJobOwner(), token != owner {
                respond(status: 403, code: "job_forbidden",
                        message: "This caller does not own the job.", to: url)
                return
            }
            openStream(to: url, frames: snapshot.script.jobFrames)
        case .cardRead:
            if let card = Self.state.currentCard() {
                respond(status: 200, headers: ["Content-Type": "application/json", "ETag": card.etag],
                        body: card.body, to: url)
            } else {
                respond(status: 404, code: "not_found",
                        message: "the \(snapshot.script.name) fixture carries no card", to: url)
            }
        case .cardWrite:
            saveCard(to: url, script: snapshot.script)
        case .history:
            respond(status: 200, headers: ["Content-Type": "application/json"],
                    body: snapshot.script.history, to: url)
        }
    }

    /// Cancel under the same lock that commits frames. If a committed frame's callback is in
    /// flight, put the stop trace and cancellation callback behind that handoff on the drain queue.
    override func stopLoading() {
        stateLock.lock()
        stopped = true
        let claimsCancellation = !settled
        if claimsCancellation { settled = true }
        let hadQueued = Self.state.dropDeliveries(ownedBy: owner)
        let traceAfterHandoff = claimsCancellation && handingOffFrame
        if (hadQueued || claimsCancellation) && !traceAfterHandoff { Self.state.log("stop") }
        stateLock.unlock()

        guard claimsCancellation else { return }
        drainQueue.async { [self] in
            if traceAfterHandoff { Self.state.log("stop") }
            client?.urlProtocol(self, didFailWithError: URLError(.cancelled))
        }
    }

    // MARK: - Streaming one fixture

    /// Publish the event-stream headers, then hand over as many frames as their gates allow: the
    /// leading `accepted` frame at once, the rest stage by stage.
    ///
    /// Nothing is written from here directly — everything goes through ``drain()``, one execution
    /// context per response — so the headers can never follow a frame a release squeezed in during
    /// setup.
    private func openStream(to url: URL, frames: [FixtureFrame]) {
        stateLock.lock()
        self.frames = frames
        self.streamURL = url
        stateLock.unlock()

        // Register before scheduling anything: a release that lands before the first drain runs
        // must still find this response, and a gate an earlier release opened is covered by that
        // same drain, because the drain reads the gates rather than the release's answer.
        for stage in [Stage.preview, .terminal] {
            _ = Self.state.register(stage: stage, owner: owner) { [weak self] in
                self?.scheduleDrain()
            }
        }
        scheduleDrain()
    }

    /// Ask this response's queue for a drain, coalescing with one that is already queued.
    ///
    /// The serial queue is the response's single execution context: headers, frame writes, the
    /// stream's finish and the teardown all run there, in the order they were queued. That is what
    /// makes an overlapping release impossible to lose — a release that lands while a drain is busy
    /// or parked can only queue another drain behind it, and ``drain()`` clears its own flag before
    /// it reads the gates, so a release that lands from that point on is never coalesced away.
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

    /// Publish the headers if nobody has yet, write the longest run of frames whose gates are open,
    /// and finish the response once the last frame has gone.
    ///
    /// Every pass starts by clearing `drainScheduled` under the lock and only then looks at the
    /// gates, and it re-checks the gates after each batch of writes, so a gate opened during a write
    /// is either written by this pass or by one queued behind it. A pass that finds the response
    /// stopped writes nothing. Each selected frame must still commit under the cancellation lock.
    private func drain() {
        while true {
            stateLock.lock()
            if stopped || settled {
                drainScheduled = false
                stateLock.unlock()
                return
            }
            drainScheduled = false
            guard let url = streamURL else {
                stateLock.unlock()
                return
            }
            let publishHeaders = !headersSent
            if publishHeaders { headersSent = true }
            var pending: [FixtureFrame] = []
            while nextFrame < frames.count {
                let frame = frames[nextFrame]
                if let stage = frame.stage, !Self.state.isReleased(stage) { break }
                pending.append(frame)
                nextFrame += 1
            }
            let completedStream = nextFrame == frames.count
            let response = publishHeaders
                ? HTTPURLResponse(url: url, statusCode: 200, httpVersion: "HTTP/1.1",
                                  headerFields: ["Content-Type": "text/event-stream",
                                                 "Cache-Control": "no-cache"])!
                : nil
            stateLock.unlock()

            if let response {
                Self.state.log("respond 200")
                client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            }
            for frame in pending {
                Self.state.holdWritePause(at: .beforeCommit, label: frame.label)
                stateLock.lock()
                guard !stopped, !settled else {
                    stateLock.unlock()
                    return
                }
                handingOffFrame = true
                Self.state.serve(frame.bytes, recording: "deliver \(frame.label)")
                stateLock.unlock()

                Self.state.holdWritePause(at: .afterCommit, label: frame.label)
                client?.urlProtocol(self, didLoad: frame.bytes)

                stateLock.lock()
                handingOffFrame = false
                stateLock.unlock()
            }

            if completedStream {
                stateLock.lock()
                let claimsFinish = !settled
                if claimsFinish {
                    settled = true
                    _ = Self.state.dropDeliveries(ownedBy: owner)
                }
                stateLock.unlock()
                guard claimsFinish else { return }
                client?.urlProtocolDidFinishLoading(self)
                return
            }
            // Nothing gated the stream open again, so this drain is done; a release that lands
            // after here queues the next one.
            if pending.isEmpty && !publishHeaders { return }
        }
    }

    // MARK: - The one-shot write pause a test arms

    enum WriteCheckpoint {
        case beforeCommit
        case afterCommit
    }

    /// Hold the drain at the chosen checkpoint until the returned block runs.
    static func armWritePause(at checkpoint: WriteCheckpoint = .beforeCommit) -> () -> Void {
        Self.state.armWritePause(at: checkpoint)
    }

    // MARK: - The conditional card save

    /// Honour the contract's precondition rules on the one card the fixture carries: absent
    /// precondition, malformed body, stale validator, then a save that becomes the current card.
    private func saveCard(to url: URL, script: FixtureScript) {
        guard let card = Self.state.currentCard() else {
            respond(status: 404, code: "not_found",
                    message: "the \(script.name) fixture carries no card", to: url)
            return
        }
        guard let ifMatch = request.value(forHTTPHeaderField: "If-Match") else {
            respond(status: 428, code: "precondition_required",
                    message: "a card save must send If-Match with the revision it read", to: url)
            return
        }
        guard let content = Self.cardContent(of: request) else {
            respond(status: 400, code: "invalid_request",
                    message: "the card body must be the complete content in the wire shape", to: url)
            return
        }

        // A fixture has no clock: the new revision keeps the timestamp the fixture published and
        // changes only the content and the revision, so a save-and-reopen sequence stays
        // reproducible.
        let saved = CardEnvelope(id: script.cardID ?? card.envelope.id,
                                 revision: card.revision + 1,
                                 updatedAt: card.envelope.updatedAt,
                                 provenance: card.envelope.provenance,
                                 content: content)
        let body = (try? WireCoding.makeEncoder().encode(saved)) ?? Data()
        // The validator check and the replacement are one operation on the stored card, so two
        // overlapping saves that read the same validator cannot both move it to the same next
        // revision: the loser sees the winner's validator and conflicts.
        guard Self.state.replaceCard(ifETag: ifMatch,
                                     with: ServedCard(body: body,
                                                      etag: "\"\(saved.revision)\"",
                                                      revision: saved.revision,
                                                      envelope: saved)) else {
            respond(status: 412, code: "stale_revision",
                    message: "the card changed after \(ifMatch) was read", to: url)
            return
        }
        respond(status: 200, headers: ["Content-Type": "application/json",
                                       "ETag": "\"\(saved.revision)\""], body: body, to: url)
    }

    /// Fail a transfer outright — a request with no URL, or the offline scenario — and settle it,
    /// because the teardown that follows a reported failure must report nothing extra.
    private func fail(with error: URLError) {
        stateLock.lock()
        settled = true
        stateLock.unlock()
        client?.urlProtocol(self, didFailWithError: error)
    }

    /// Send one non-streaming response and finish: the JSON routes and every refusal.
    private func respond(status: Int, headers: [String: String], body: Data, to url: URL) {
        stateLock.lock()
        settled = true
        stateLock.unlock()

        let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                                       headerFields: headers)!
        Self.state.log("respond \(status)")
        Self.state.serve(body)
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }

    /// Refuse with the contract's error envelope, and put the code in the trace next to the status
    /// so a test can pin *why* a request was refused from the trace alone.
    private func respond(status: Int, code: String, message: String, to url: URL) {
        let body = (try? WireCoding.makeEncoder().encode(
            ErrorEnvelope(code: code, message: message, retryable: false))) ?? Data()
        let headers = ["Content-Type": "application/json"]
        stateLock.lock()
        settled = true
        stateLock.unlock()

        let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                                       headerFields: headers)!
        Self.state.log("respond \(status) \(code)")
        Self.state.serve(body)
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }

    // MARK: - Instance state

    /// This response's name in the stage gates: `stopLoading` drops exactly this response's
    /// queued deliveries.
    private let owner = UUID()
    private let stateLock = NSLock()
    /// This response's one execution context: stream headers, frame writes, the stream's finish and
    /// the teardown all run here, in the order they were queued.
    private let drainQueue = DispatchQueue(label: "dev.phrasematch.fixture.response")
    /// The fixture's frames, in order, as soon as the response knows its stream.
    private var frames: [FixtureFrame] = []
    /// The URL the stream headers are answered on, set with `frames` before the first drain.
    private var streamURL: URL?
    /// How many frames the drain has selected.
    private var nextFrame = 0
    /// Whether a drain is already queued, so releases coalesce into one instead of piling up. It is
    /// cleared at the start of a pass, before that pass reads the gates.
    private var drainScheduled = false
    /// Whether this response's event-stream headers have gone out.
    private var headersSent = false
    /// The caller has abandoned this response, so a queued drain writes nothing.
    private var stopped = false
    /// A frame has committed and its client callback has yet to return.
    private var handingOffFrame = false
    /// This response's terminal callback has been delivered, or claimed by whoever is delivering it.
    private var settled = false

    // MARK: - Route and header checks

    /// The routes this transport answers.
    private enum Route {
        case lookup
        case jobSubmit
        case jobEvents
        case cardRead
        case cardWrite
        case history
    }

    /// Why a request was refused before it could be served: the status, the contract code, and the
    /// message the caller sees.
    private struct HeaderProblem {
        let status: Int
        let code: String
        let message: String
    }

    /// The route a request is aimed at, or nil when the fixture models none like it.
    ///
    /// Matching is on the contract tail of the path, so a deployment behind a prefix —
    /// `/pilot-a/api/v1/lookups` — is the same route as `/api/v1/lookups`; ``trace`` records the
    /// full percent-encoded path either way, so a test still pins the route that went out. The
    /// card id has to be the one the installed fixture carries, because that is the only card this
    /// fixture has.
    private static func route(of request: URLRequest, method: String,
                              script: FixtureScript) -> Route? {
        guard let path = Self.percentEncodedPath(of: request) else { return nil }
        if path.hasSuffix(lookupPath) { return method == "POST" ? .lookup : nil }
        if path.hasSuffix(jobSubmitPath) { return method == "POST" ? .jobSubmit : nil }
        if path.hasSuffix(historyPath) { return method == "GET" ? .history : nil }
        if let id = jobEventsID(in: path) {
            return method == "GET" && id == script.jobID ? .jobEvents : nil
        }
        guard let id = cardID(in: path), let cardID = script.cardID, id == cardID else { return nil }
        switch method {
        case "GET": return .cardRead
        case "PUT": return .cardWrite
        default: return nil
        }
    }

    /// The job id a `/api/v1/lookup-jobs/<id>/events` path names, or nil for any other path.
    ///
    /// The prefix is looked for from the *end* of the path, exactly as the card id is, so a
    /// deployment behind a prefix answers the same route; the id has to be the whole remainder
    /// before `/events`, so a longer tail names no job stream.
    private static func jobEventsID(in path: String) -> UUID? {
        guard let found = path.range(of: jobEventsPathPrefix, options: .backwards) else { return nil }
        let remainder = path[found.upperBound...]
        guard remainder.hasSuffix(jobEventsPathSuffix) else { return nil }
        return UUID(uuidString: String(remainder.dropLast(jobEventsPathSuffix.count)))
    }

    /// The UUID a `/api/v1/cards/<id>` path names, or nil for any other path.
    ///
    /// The prefix is looked for from the *end* of the path, because the production client keeps a
    /// configured backend's own path prefix on every route: a launch aimed at
    /// `https://pilot.example.org/pilot-a` asks for `/pilot-a/api/v1/cards/<id>`, which is the same
    /// route as `/api/v1/cards/<id>`. The UUID must then be the whole remainder, so
    /// `…/cards/<id>/notes` names no card.
    private static func cardID(in path: String) -> UUID? {
        guard let found = path.range(of: cardPathPrefix, options: .backwards) else { return nil }
        return UUID(uuidString: String(path[found.upperBound...]))
    }

    /// The headers a route needs from its caller, in the contract's own order: a body the route
    /// cannot read is `415`, a missing or unusable `Accept` is `400`.
    private static func headerProblem(of request: URLRequest, route: Route) -> HeaderProblem? {
        switch route {
        case .lookup:
            guard hasJSONBody(request) else {
                return HeaderProblem(status: 415, code: "unsupported_media_type",
                                     message: "POST \(lookupPath) needs a Content-Type of application/json")
            }
            guard request.value(forHTTPHeaderField: "Accept")?.contains("text/event-stream") ?? false
            else {
                return HeaderProblem(status: 400, code: "invalid_request",
                                     message: "a lookup must send Accept: text/event-stream")
            }
        case .jobSubmit:
            // The contract's own order for the submit's refusals: body first (415), then the
            // idempotency key (400), then the device token (401).
            guard hasJSONBody(request) else {
                return HeaderProblem(status: 415, code: "unsupported_media_type",
                                     message: "POST \(jobSubmitPath) needs a Content-Type of application/json")
            }
            guard let key = request.value(forHTTPHeaderField: "Idempotency-Key"), !key.isEmpty else {
                return HeaderProblem(status: 400, code: "missing_idempotency_key",
                                     message: "Idempotency-Key header is required.")
            }
            guard bearerToken(of: request) != nil else {
                return HeaderProblem(status: 401, code: "job_unauthorized",
                                     message: "Provide the caller's device token.")
            }
        case .jobEvents:
            guard bearerToken(of: request) != nil else {
                return HeaderProblem(status: 401, code: "job_unauthorized",
                                     message: "Provide the caller's device token.")
            }
        case .cardRead, .history:
            guard acceptsJSON(request) else {
                return HeaderProblem(status: 400, code: "invalid_request",
                                     message: "a card or history read must send Accept: application/json")
            }
        case .cardWrite:
            guard hasJSONBody(request) else {
                return HeaderProblem(status: 415, code: "unsupported_media_type",
                                     message: "a card save needs a Content-Type of application/json")
            }
            guard acceptsJSON(request) else {
                return HeaderProblem(status: 400, code: "invalid_request",
                                     message: "a card save must send Accept: application/json")
            }
        }
        return nil
    }

    private static func acceptsJSON(_ request: URLRequest) -> Bool {
        request.value(forHTTPHeaderField: "Accept")?.contains("application/json") ?? false
    }

    /// A request whose body says it is JSON.
    private static func hasJSONBody(_ request: URLRequest) -> Bool {
        request.value(forHTTPHeaderField: "Content-Type")?.contains("application/json") ?? false
    }

    /// The device token behind an `Authorization: Bearer <token>` header, or nil when the header
    /// is missing, carries no `Bearer` scheme, or the token is empty.
    private static func bearerToken(of request: URLRequest) -> String? {
        guard let header = request.value(forHTTPHeaderField: "Authorization"),
              header.hasPrefix(bearerScheme) else { return nil }
        let token = header.dropFirst(bearerScheme.count)
            .trimmingCharacters(in: .whitespaces)
        return token.isEmpty ? nil : token
    }

    /// The PUT body, decoded as the complete card content the contract asks for.
    private static func cardContent(of request: URLRequest) -> CardContent? {
        guard let body = body(of: request) else { return nil }
        return try? WireCoding.makeDecoder().decode(CardContent.self, from: body)
    }

    /// The request body, whole or streamed: a protocol-backed session hands a POST or PUT body
    /// over as a stream rather than as `httpBody`.
    private static func body(of request: URLRequest) -> Data? {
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

    /// The path a request is aimed at, still percent-encoded, exactly as `URLComponents` builds it,
    /// or nil for a request with no URL at all.
    private static func percentEncodedPath(of request: URLRequest) -> String? {
        guard let url = request.url else { return nil }
        return URLComponents(url: url, resolvingAgainstBaseURL: false)?.percentEncodedPath
    }

    /// The path ``trace`` records: the percent-encoded path, plus its query when there is one, so a
    /// paged history request shows up as the route the client actually sent.
    private static func requestPath(of request: URLRequest) -> String {
        guard let url = request.url,
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return "<no url>"
        }
        let path = components.percentEncodedPath
        guard let query = components.percentEncodedQuery, !query.isEmpty else { return path }
        return "\(path)?\(query)"
    }

    /// The routes a refusal names, so a UI failure says which fixture answered and what it knows.
    private static func modelledRoutes(_ script: FixtureScript) -> String {
        "POST \(lookupPath), POST \(jobSubmitPath), GET \(jobSubmitPath)/<id>/events, "
            + "GET and PUT \(cardPathPrefix)<id>, GET \(historyPath) — and only the card and the job "
            + "the \(script.name) fixture carries"
    }

    private static let lookupPath = "/api/v1/lookups"
    private static let historyPath = "/api/v1/history"
    /// The contract's own card path, so the id is whatever follows its last occurrence — behind a
    /// deployment prefix too, since every route is matched on the contract's own path.
    private static let cardPathPrefix = "/api/v1/cards/"
    /// The durable job's submit route (GH-284), matched on the contract tail like every other
    /// route, so a deployment prefix stays in front of it.
    private static let jobSubmitPath = "/api/v1/lookup-jobs"
    /// The parts of the events route: the id is whatever follows the prefix's last occurrence,
    /// and `/events` has to close the path.
    private static let jobEventsPathPrefix = "/api/v1/lookup-jobs/"
    private static let jobEventsPathSuffix = "/events"
    private static let bearerScheme = "Bearer "

    // MARK: - Reading the installed fixtures

    /// The frames, the card, the durable job and the shared history page of one installed fixture.
    private static func script(named name: String) throws -> FixtureScript {
        let frames = frames(from: try fixtureBytes("wire/\(name).sse"))
        let history = try fixtureBytes("wire/history-page.json")

        // The durable job routes (GH-284) are part of every install: the shared submit document
        // and the job's own event stream for this fixture's name. A name the build does not carry
        // is the install failure it is, exactly like a missing `wire/<name>.sse`.
        let jobSubmit = try fixtureBytes("mvp/job-submit.json")
        guard let jobID = try? WireCoding.makeDecoder()
            .decode(JobSubmission.self, from: jobSubmit).jobId
        else {
            throw FixtureTransportInstallError(
                reason: "mvp/job-submit.json carries no jobId this transport can read")
        }
        let jobFrames = jobFrames(from: try fixtureBytes("mvp/job-\(name).sse"))

        guard let complete = frames.first(where: { $0.label == "complete" }) else {
            // A fixture that never completes carries no card, so the card routes refuse. That is
            // the honest answer for `error.sse`, which has no card to hand over.
            return FixtureScript(name: name, frames: frames, history: history,
                                 jobID: jobID, jobSubmit: jobSubmit, jobFrames: jobFrames,
                                 cardID: nil, card: nil)
        }
        guard let json = dataLine(in: complete),
              let envelopeData = envelopeBytes(in: json),
              let envelope = try? WireCoding.makeDecoder().decode(CardEnvelope.self,
                                                                  from: envelopeData)
        else {
            throw FixtureTransportInstallError(
                reason: "wire/\(name).sse carries a complete frame this transport cannot read")
        }
        let card = ServedCard(body: envelopeData,
                              etag: "\"\(envelope.revision)\"",
                              revision: envelope.revision,
                              envelope: envelope)
        return FixtureScript(name: name, frames: frames, history: history,
                             jobID: jobID, jobSubmit: jobSubmit, jobFrames: jobFrames,
                             cardID: envelope.id, card: card)
    }

    /// Fixture bytes out of this process's own bundle.
    ///
    /// The project copies `contract/fixtures` into the app bundle for Debug builds only, so the
    /// launched app replays the bytes the contract tests read rather than a copy made for the app,
    /// and a Release build has nothing here to read (AC4).
    private static func fixtureBytes(_ relativePath: String) throws -> Data {
        guard let resources = Bundle.main.resourceURL else {
            throw FixtureTransportInstallError(reason: "this bundle has no resource directory")
        }
        let file = resources.appending(path: "fixtures/\(relativePath)")
        guard FileManager.default.isReadableFile(atPath: file.path) else {
            throw FixtureTransportInstallError(reason: "\(relativePath) is not in this build's bundle")
        }
        return try Data(contentsOf: file)
    }

    // MARK: - Splitting a stream fixture into frames

    /// Split a stream fixture into the frames it already holds, byte for byte.
    ///
    /// Each chunk runs from the end of the previous blank line to the end of its own, which is how
    /// a file's leading `:` comments travel with the `accepted` frame written under them instead of
    /// being dropped. The `event:` line names the gate a frame waits behind: `accepted` needs none,
    /// `preview` waits for ``releasePreview()`` and `complete` or `lookup_error` for
    /// ``releaseTerminal()``; a frame with no event of its own — comments alone, or an event name
    /// this client ignores — goes out at once.
    private static func frames(from data: Data) -> [FixtureFrame] {
        let bytes = [UInt8](data)
        var frames: [FixtureFrame] = []
        var frameStart = 0
        var position = 0
        while position < bytes.count {
            let closesFrame = position + 1 < bytes.count
                && bytes[position] == newline
                && bytes[position + 1] == newline
            if closesFrame {
                frames.append(FixtureFrame(bytes: Array(bytes[frameStart..<(position + 2)])))
                frameStart = position + 2
                position = frameStart
            } else {
                position += 1
            }
        }
        if frameStart < bytes.count {
            // A trailing frame the file never terminated. The contract's parser discards one
            // instead of flushing it, so terminate it here rather than hand over bytes whose only
            // effect would be a `.interruptedStream`. No fixture in `contract/fixtures` needs this.
            var tail = Array(bytes[frameStart...])
            if tail.last != newline { tail.append(newline) }
            tail.append(newline)
            frames.append(FixtureFrame(bytes: tail))
        }
        return frames
    }

    private static let newline = UInt8(ascii: "\n")

    /// Split a job stream fixture into its frames and gate them by position (GH-284): every
    /// frame before the `preview` — or before the terminal one when there is no `preview` —
    /// goes out at once, the `preview` waits for ``releasePreview()``, and everything after
    /// it, the job's later `progress` frames and its terminal frame, waits for
    /// ``releaseTerminal()``.
    ///
    /// The job fixtures carry `progress` frames on both sides of the preview, so their gates
    /// cannot come from event names the way the request stream's do — the ticket's job
    /// contract holds the whole rest of the stream behind the terminal release.
    private static func jobFrames(from data: Data) -> [FixtureFrame] {
        var frames = frames(from: data)
        let previewIndex = frames.firstIndex { $0.label == "preview" }
        for index in frames.indices {
            if let previewIndex {
                frames[index].stage = index < previewIndex ? nil
                    : index == previewIndex ? .preview : .terminal
            } else {
                frames[index].stage = frames[index].label == "complete"
                    || frames[index].label == "lookup_error" ? .terminal : nil
            }
        }
        return frames
    }

    /// The JSON on a frame's `data:` line, as the fixture's own bytes.
    private static func dataLine(in frame: FixtureFrame) -> Data? {
        let bytes = [UInt8](frame.bytes)
        let prefix = Array("data:".utf8)
        var index = 0
        while index < bytes.count {
            var lineEnd = index
            while lineEnd < bytes.count, bytes[lineEnd] != newline { lineEnd += 1 }
            if lineEnd - index >= prefix.count, Array(bytes[index..<index + prefix.count]) == prefix {
                var start = index + prefix.count
                while start < lineEnd, bytes[start] == UInt8(ascii: " ") { start += 1 }
                return Data(bytes[start..<lineEnd])
            }
            index = lineEnd + 1
        }
        return nil
    }

    /// The `card` object's own bytes inside a `complete` frame's JSON.
    ///
    /// A complete frame carries `{"card":{…},"servedFrom":…}`, so the envelope is the object after
    /// the fixed `{"card":` prefix. Slicing it by brace matching over the bytes — strings and their
    /// escapes included, because the fixture's own notes contain braces inside quotes — keeps the
    /// bytes this transport serves identical to the fixture's and leaves the published key order
    /// alone. `{`, `}`, `"` and `\` are ASCII, so counting them in UTF-8 bytes is safe whatever the
    /// text around them.
    private static func envelopeBytes(in json: Data) -> Data? {
        let bytes = [UInt8](json)
        let prefix = Array(#"{"card":"#.utf8)
        guard bytes.count > prefix.count, Array(bytes[..<prefix.count]) == prefix else { return nil }

        var depth = 0
        var inString = false
        var escaped = false
        var index = prefix.count
        while index < bytes.count {
            let byte = bytes[index]
            if inString {
                if escaped {
                    escaped = false
                } else if byte == UInt8(ascii: "\\") {
                    escaped = true
                } else if byte == UInt8(ascii: "\"") {
                    inString = false
                }
            } else if byte == UInt8(ascii: "\"") {
                inString = true
            } else if byte == UInt8(ascii: "{") {
                depth += 1
            } else if byte == UInt8(ascii: "}") {
                depth -= 1
                if depth == 0 { return Data(bytes[prefix.count...index]) }
            }
            index += 1
        }
        return nil
    }
}

/// Why a fixture could not become this process's answer.
///
/// A UI-test launch whose fixture cannot be read stops there with this error rather than falling
/// through to the ordinary transport, so a misspelled or missing fixture is the setup failure it is
/// instead of a fixture run that quietly talked to a real backend.
struct FixtureTransportInstallError: Error, CustomStringConvertible {
    let reason: String
    var description: String { reason }
}

/// The frames, the card, the durable job and the shared history page of one installed fixture.
///
/// A value type: installing a fixture parses it once, and every response replays the same frames,
/// so two lookups in one launch cannot disagree about what the fixture said.
private struct FixtureScript {
    /// The fixture's own name, quoted in refusal messages so a UI test can tell which fixture
    /// answered.
    let name: String
    /// The lookup stream's frames, in the file's order.
    let frames: [FixtureFrame]
    /// What `GET /api/v1/history` serves: the shared `wire/history-page.json`, unchanged.
    let history: Data
    /// The durable job's id: the `jobId` of `mvp/job-submit.json`, the only id the events route
    /// answers for (GH-284).
    let jobID: UUID
    /// What `POST /api/v1/lookup-jobs` serves: the shared `mvp/job-submit.json`, unchanged.
    let jobSubmit: Data
    /// The durable job's event-stream frames, in the file's order, gated by position.
    let jobFrames: [FixtureFrame]
    /// The card the `complete` frame carries, and so the only card id this fixture answers.
    let cardID: UUID?
    /// That card as the transport serves it: body bytes, `ETag`, revision, and the decoded envelope
    /// a saved revision is rebuilt from.
    let card: ServedCard?
}

/// The `jobId` member of the submit fixture's status document — the only member this transport
/// uses, and the id the events route answers for.
private struct JobSubmission: Decodable {
    let jobId: UUID
}

/// One frame of a stream fixture, plus the gate it waits behind.
private struct FixtureFrame {
    /// The fixture's own bytes for this frame, terminating blank line included.
    let bytes: Data
    /// Its `event:` name, or `comment` for a frame with none — the label the transport records in
    /// its trace.
    let label: String
    /// The stage that must be released before these bytes go out, or nil to send them at once. A
    /// `var` because the job fixtures re-gate their frames by position after the split
    /// (``FixtureURLProtocol/jobFrames(from:)``); the request stream's frames keep the stage this
    /// initializer reads off the event name.
    var stage: FixtureURLProtocol.Stage?

    init(bytes rawBytes: [UInt8]) {
        bytes = Data(rawBytes)
        switch FixtureFrame.eventName(in: String(decoding: rawBytes, as: UTF8.self)) {
        case "preview":
            label = "preview"
            stage = .preview
        case "complete":
            label = "complete"
            stage = .terminal
        case "lookup_error":
            label = "lookup_error"
            stage = .terminal
        case .some(let event):
            // An event this client ignores for forward compatibility, or a comment-only frame:
            // nothing to gate.
            label = event
            stage = nil
        case nil:
            label = "comment"
            stage = nil
        }
    }

    /// The frame's `event:` field, or nil for a frame of comments only.
    private static func eventName(in text: String) -> String? {
        for line in text.split(separator: "\n", omittingEmptySubsequences: false) {
            guard line.hasPrefix("event:") else { continue }
            let name = line.dropFirst("event:".count).trimmingCharacters(in: .whitespaces)
            if !name.isEmpty { return String(name) }
        }
        return nil
    }
}

/// One card as the transport serves it.
private struct ServedCard {
    /// The card envelope's JSON bytes. Until something saves, these are the fixture's own bytes.
    let body: Data
    /// The strong validator for that revision, quotes included — the shape `If-Match` must carry.
    let etag: String
    let revision: Int
    /// The same card decoded, which is where a saved revision takes its id, timestamp and
    /// provenance from.
    let envelope: CardEnvelope
}

/// The one fixture a process replays, its two stage gates, and the trace of what it has done.
///
/// `@unchecked Sendable`: every field is read and written under `lock`, and a queued delivery — like
/// an armed write pause — runs only after the lock is dropped, so releasing a stage never writes to a
/// transport inside the lock and never waits on one.
private final class FixtureState: @unchecked Sendable {
    private let lock = NSLock()
    private var script: FixtureScript?
    private var offline = false
    /// Which stages have been released since the last install.
    private var released: Set<FixtureURLProtocol.Stage> = []
    /// The responses waiting behind each stage, in the order they asked.
    private var waiting: [FixtureURLProtocol.Stage: [Delivery]] = [:]
    private var lines: [String] = []
    private var bytes = Data()
    /// The device token of the first accepted job submit of this install (GH-284), which is the
    /// owner the events route answers for. Nil until a submit lands.
    private var jobOwner: String?
    /// The card the card routes answer with, which a successful save moves forward one revision.
    private var card: ServedCard?
    private struct WritePause {
        let checkpoint: FixtureURLProtocol.WriteCheckpoint
        let gate: DispatchSemaphore
        var reached = false
    }

    private var writePause: WritePause?

    struct Snapshot {
        let script: FixtureScript
        let offline: Bool
    }

    /// Replace everything this process replays, and close both gates.
    func install(script newScript: FixtureScript, offline newOffline: Bool) {
        lock.lock()
        script = newScript
        offline = newOffline
        released = []
        waiting = [:]
        lines = []
        bytes = Data()
        jobOwner = nil
        card = newScript.card
        let armedPause = writePause
        writePause = nil
        lock.unlock()
        armedPause?.gate.signal()
    }

    func reset() {
        lock.lock()
        script = nil
        offline = false
        released = []
        waiting = [:]
        lines = []
        bytes = Data()
        jobOwner = nil
        card = nil
        // A pause no stream ever consumed goes with the fixture, and it is resumed rather than
        // dropped so a drain already parked on it cannot outlive the test that armed it.
        let armedPause = writePause
        writePause = nil
        lock.unlock()
        armedPause?.gate.signal()
    }

    var isInstalled: Bool {
        lock.lock(); defer { lock.unlock() }
        return script != nil
    }

    var trace: [String] {
        lock.lock(); defer { lock.unlock() }
        return lines
    }

    var served: Data {
        lock.lock(); defer { lock.unlock() }
        return bytes
    }

    /// The installed fixture, or nil when nothing is installed.
    func snapshot() -> Snapshot? {
        lock.lock(); defer { lock.unlock() }
        guard let script else { return nil }
        return Snapshot(script: script, offline: offline)
    }

    func currentCard() -> ServedCard? {
        lock.lock(); defer { lock.unlock() }
        return card
    }

    /// Fix the installed job's owner: the first accepted submit's token wins and later submits
    /// cannot move it, which is the contract's one-owner rule for an installation's job.
    func recordJobOwner(_ token: String) {
        lock.lock()
        if jobOwner == nil { jobOwner = token }
        lock.unlock()
    }

    /// The installed job's owner token, or nil when no submit has landed yet.
    func currentJobOwner() -> String? {
        lock.lock(); defer { lock.unlock() }
        return jobOwner
    }

    /// Replace the current card with `saved` only while `expected` is still its validator, and report
    /// whether the replacement happened.
    ///
    /// The comparison and the write are one operation under this lock, which is what keeps two
    /// overlapping saves that read the same validator from both landing at the same next revision:
    /// the loser compares against the winner's card and reports no.
    func replaceCard(ifETag expected: String, with saved: ServedCard) -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard card?.etag == expected else { return false }
        card = saved
        return true
    }

    /// Replace the served card with the transformed one, the way
    /// ``FixtureURLProtocol/advanceCurrentCard(applying:)`` describes: one
    /// operation under the lock, so a save that overlaps the mutation compares
    /// against exactly one of the two validators.
    func advanceCard(applying transform: (CardEnvelope) -> CardEnvelope) {
        lock.lock()
        guard let current = card else {
            lock.unlock()
            return
        }
        let next = transform(current.envelope)
        let rebuilt = ServedCard(body: (try? WireCoding.makeEncoder().encode(next)) ?? current.body,
                                 etag: "\"\(next.revision)\"",
                                 revision: next.revision,
                                 envelope: next)
        card = rebuilt
        lines.append("advance card rev \(next.revision)")
        lock.unlock()
    }

    func isReleased(_ stage: FixtureURLProtocol.Stage) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return released.contains(stage)
    }

    /// Park `delivery` behind `stage`, or report that the stage is already open so the caller
    /// delivers now. A gate an earlier release opened covers every response that starts after it,
    /// which is what lets a UI test release once and then run several lookups.
    func register(stage: FixtureURLProtocol.Stage, owner: UUID,
                  delivery: @escaping () -> Void) -> Bool {
        lock.lock()
        if released.contains(stage) {
            lock.unlock()
            return true
        }
        waiting[stage, default: []].append(Delivery(owner: owner, run: delivery))
        lock.unlock()
        return false
    }

    /// Open one stage for the rest of this install and run whatever was waiting behind it.
    func release(_ stage: FixtureURLProtocol.Stage) {
        lock.lock()
        released.insert(stage)
        let queued = waiting[stage] ?? []
        waiting[stage] = nil
        lock.unlock()
        for delivery in queued { delivery.run() }
    }

    func armWritePause(at checkpoint: FixtureURLProtocol.WriteCheckpoint) -> () -> Void {
        let gate = DispatchSemaphore(value: 0)
        lock.lock()
        let previous = writePause
        writePause = WritePause(checkpoint: checkpoint, gate: gate)
        lock.unlock()
        previous?.gate.signal()
        return { [self] in
            lock.lock()
            let armed = writePause?.gate === gate
            if armed { writePause = nil }
            lock.unlock()
            if armed { gate.signal() }
        }
    }

    /// Record the checkpoint before blocking. Keep the gate accessible to resume or reset, while
    /// allowing only one drain to claim it.
    func holdWritePause(at checkpoint: FixtureURLProtocol.WriteCheckpoint, label: String) {
        lock.lock()
        guard let pause = writePause, pause.checkpoint == checkpoint, !pause.reached else {
            lock.unlock()
            return
        }
        writePause?.reached = true
        switch checkpoint {
        case .beforeCommit: lines.append("pause \(label)")
        case .afterCommit: lines.append("pause after commit \(label)")
        }
        lock.unlock()
        pause.gate.wait()
    }

    /// Drop everything the response `owner` had queued behind a gate, and report whether it had
    /// queued anything — which is how `stopLoading` tells an abandoned response from a completed one.
    func dropDeliveries(ownedBy owner: UUID) -> Bool {
        lock.lock(); defer { lock.unlock() }
        var hadQueued = false
        for (stage, deliveries) in waiting {
            let kept = deliveries.filter { $0.owner != owner }
            hadQueued = hadQueued || kept.count != deliveries.count
            waiting[stage] = kept.isEmpty ? nil : kept
        }
        return hadQueued
    }

    func log(_ line: String) {
        lock.lock(); defer { lock.unlock() }
        lines.append(line)
    }

    func serve(_ data: Data, recording delivery: String? = nil) {
        lock.lock(); defer { lock.unlock() }
        bytes.append(data)
        if let delivery { lines.append(delivery) }
    }

    /// One response's interest in one gate.
    private struct Delivery {
        let owner: UUID
        let run: () -> Void
    }
}
#endif
