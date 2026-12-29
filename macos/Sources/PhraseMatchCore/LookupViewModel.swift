import Foundation
import os

/// The slice of the typed client (T-011) the view model consumes.
///
/// `PhraseMatchClient` conforms; tests supply a gated fake so event
/// delivery, supersession, and cancellation are controlled frame by frame.
public protocol LookupClient: Sendable {
    /// Stream the semantic events for one lookup (plan §4).
    func lookup(phrase: String) -> LookupStream
}

extension PhraseMatchClient: LookupClient {}

/// A user-presentable lookup failure: the typed contract's
/// `{code, message, retryable}` envelope for stream and pre-stream errors,
/// and a mapped description for transport-level failures.
public struct LookupFailure: Equatable, Sendable {
    public var code: String
    public var message: String
    public var retryable: Bool

    public init(code: String, message: String, retryable: Bool) {
        self.code = code
        self.message = message
        self.retryable = retryable
    }
}

/// The lookup states of the panel's result surface.
///
/// - `submitting`: a lookup is in flight; `accepted` keeps this state
///   (plan §6: it is not useful content).
/// - `provisional`: a `preview` arrived — interpreted meaning plus one
///   ranked target variant with its example. Visibly provisional until
///   `complete` replaces it.
/// - `complete`: the persisted card arrived; terminal for this lookup.
/// - `failed`: a `lookup_error` event or a transport failure. Replaces any
///   provisional display.
public enum LookupState: Equatable, Sendable {
    case idle
    case submitting
    case provisional(PreviewEvent)
    case complete(CompleteEvent)
    case failed(LookupFailure)
}

/// Drives one lookup at a time through the panel's result surface.
///
/// Semantics required by T-012 and plan §4/§6:
/// - An explicit `submit` starts exactly one lookup; a new submit cancels
///   the previous task and its events can no longer repaint state
///   (the active lookup identity guards every update, including the error
///   path — architect notes from the T-011 review).
/// - `cancel()` (panel dismissal or the panel's Cancel control) cancels
///   the in-flight lookup and resets an in-progress or provisional
///   display; a completed card or a failure survives until the next
///   submit or cancel-then-submit cycle.
/// - The first *useful* display state — a parsed preview with meaning,
///   variant and example, or a complete card — is timed from the explicit
///   submit with a monotonic clock. Header arrival and `accepted` are
///   ignored for the metric (plan §6). Exactly one duration per lookup is
///   logged, without the phrase text.
@MainActor
public final class LookupViewModel {
    /// The current state, mirrored by `onStateChange` for the view layer.
    public private(set) var state: LookupState = .idle

    /// Called synchronously on the main actor after every state change.
    public var onStateChange: ((LookupState) -> Void)?

    /// Monotonic nanoseconds from the explicit submit to the first visible
    /// useful state of the current lookup (plan §6), or nil when the
    /// current lookup has not shown useful content yet.
    public private(set) var timeToFirstUsefulNanos: UInt64?

    private let client: (any LookupClient)?
    private let clockNanos: @Sendable () -> UInt64
    private let emitLog: @Sendable (String) -> Void

    /// Reports the submitted phrase and the completed card of the active
    /// lookup, once, when its `complete` event arrives (GH-293): the app
    /// records the entry in its local history store. Never called for a
    /// failed, superseded, or cancelled lookup, or from `applyCorrection`.
    private let onCompleted: (@MainActor @Sendable (String, CardEnvelope) -> Void)?

    /// Reports the submitted phrase and the mapped outcome, once, when the
    /// active lookup lands a failure from `runLookup`. Never called for
    /// blank input, `not_configured`, or a superseded or cancelled lookup.
    private let onFailed: (@MainActor @Sendable (String, String) -> Void)?

    private var activeTask: Task<Void, Never>?
    private var lastSupersededTask: Task<Void, Never>?
    /// The identity of the lookup whose events may still repaint state.
    /// Bumped on every submit and cleared on cancel, so a superseded or
    /// dismissed lookup — including its failure path — is ignored.
    private var activeLookupID: Int?
    private var nextLookupID = 0
    private var submitStartedAtNanos: UInt64 = 0
    private var recordedFirstUseful = false

    /// Test seam: the in-flight consumer task, so tests can await its exit
    /// instead of guessing when a cancelled lookup has finished.
    var lookupTask: Task<Void, Never>? { activeTask }

    /// Test seam: the consumer task retired by the most recent submit, so
    /// tests can await the superseded lookup's exit and assert that no
    /// transient repaint slipped through instead of sleeping a fixed time.
    var supersededTask: Task<Void, Never>? { lastSupersededTask }

    /// Create the view model.
    ///
    /// - Parameters:
    ///   - client: the lookup client; nil (an invalid `PHRASEMATCH_BASE_URL`
    ///     override) makes every submit fail with a configuration error.
    ///   - clockNanos: a monotonic clock in nanoseconds. Defaults to
    ///     `DispatchTime` uptime, which is monotonic and immune to wall
    ///     clock adjustments.
    ///   - emitLog: receives the one duration line per lookup. Defaults to
    ///     an `os.Logger` line; the phrase text is never logged (plan §10:
    ///     private writing stays out of logs).
    ///   - onCompleted: called exactly once, on the main actor, with the
    ///     submitted phrase unchanged and the completed card, when the
    ///     active lookup's `complete` event arrives (GH-293). Not called
    ///     from `applyCorrection`, on failure, or for a superseded or
    ///     cancelled lookup.
    public init(
        client: (any LookupClient)? = nil,
        clockNanos: @escaping @Sendable () -> UInt64 = { DispatchTime.now().uptimeNanoseconds },
        emitLog: @escaping @Sendable (String) -> Void = { line in
            Logger(subsystem: AppDefaults.bundleIdentifier, category: "lookup")
                .debug("\(line, privacy: .public)")
        },
        onCompleted: (@MainActor @Sendable (String, CardEnvelope) -> Void)? = nil,
        onFailed: (@MainActor @Sendable (String, String) -> Void)? = nil
    ) {
        self.client = client
        self.clockNanos = clockNanos
        self.emitLog = emitLog
        self.onCompleted = onCompleted
        self.onFailed = onFailed
    }

    /// Submit a phrase: retires any in-flight lookup, resets the timing,
    /// then either fails whitespace-only text before a request is made
    /// (plan §3 rejects it server-side anyway) or starts the stream.
    ///
    /// The previous task is cancelled and its lookup identity retired
    /// *before* validation, so a blank submit that shows a validation
    /// error also silences the lookup it replaced: that lookup's later
    /// completion or failure cannot overwrite the error.
    ///
    /// The trimmed text is only used to detect blank input. The original
    /// submitted phrase goes to the client unchanged, because the history
    /// keeps the query text as submitted (plan §3).
    public func submit(phrase: String) {
        lastSupersededTask = activeTask
        activeTask?.cancel()
        nextLookupID += 1
        let id = nextLookupID
        activeLookupID = id
        submitStartedAtNanos = clockNanos()
        recordedFirstUseful = false
        timeToFirstUsefulNanos = nil

        let trimmed = phrase.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            setState(.failed(LookupFailure(
                code: "invalid_request",
                message: "Type a phrase to look up.",
                retryable: false
            )))
            return
        }
        setState(.submitting)
        activeTask = Task { [weak self] in
            await self?.runLookup(id: id, phrase: phrase)
        }
    }

    /// Cancel the in-flight lookup (panel dismissal or the Cancel control).
    /// An in-progress or provisional display resets to `idle`; a completed
    /// card or a failure is kept until the next submit. Late events from
    /// the cancelled lookup cannot repaint anything: its identity is
    /// retired along with the task.
    public func cancel() {
        activeTask?.cancel()
        activeLookupID = nil
        switch state {
        case .submitting, .provisional:
            setState(.idle)
        case .idle, .complete, .failed:
            break
        }
    }

    /// Apply a saved correction to the retained result (T-014 review
    /// round 1 MUST_FIX 1): when the result surface currently shows the
    /// corrected card, replace it with the saved revision, so the current
    /// view shows the saved text and the state restored on a return from
    /// History carries the correction instead of the pre-save revision.
    ///
    /// A state holding a *different* card — or no completed card at all —
    /// is left untouched: saving from History must not replace an
    /// unrelated lookup result with the edited one.
    public func applyCorrection(_ card: CardEnvelope) {
        guard case .complete(let complete) = state,
              complete.card.id == card.id else { return }
        setState(.complete(CompleteEvent(card: card, servedFrom: .stored)))
    }

    // MARK: - Stream consumption

    private func runLookup(id: Int, phrase: String) async {
        guard let client else {
            apply(id, .failed(LookupFailure(
                code: "not_configured",
                message: "The PhraseMatch backend URL is not a valid loopback URL. "
                    + "Check PHRASEMATCH_BASE_URL.",
                retryable: false
            )))
            return
        }
        do {
            for try await event in client.lookup(phrase: phrase) {
                // The active lookup identity guards every UI update: a
                // superseded or dismissed lookup's events are dropped even
                // if the stream still delivers them.
                guard activeLookupID == id else { return }
                switch event {
                case .accepted:
                    // "Show lookup in progress": already represented by
                    // `.submitting`, and not useful content (plan §6).
                    break
                case .preview(let preview):
                    apply(id, .provisional(preview))
                case .complete(let complete):
                    apply(id, .complete(complete))
                    // Report the completed lookup for the local history
                    // (GH-293). The identity guard above already retired
                    // this lookup's identity on supersede or cancel, so
                    // only the active lookup reaches here — exactly once,
                    // `complete` being the terminal event.
                    onCompleted?(phrase, complete.card)
                case .lookupError(let envelope):
                    apply(id, .failed(LookupFailure(
                        code: envelope.code,
                        message: envelope.message,
                        retryable: envelope.retryable
                    )))
                    onFailed?(phrase, HistoryOutcome.local(envelope.code))
                case .unknown:
                    // Forward compatibility: unknown names never reach the
                    // view layer (the client already filters them).
                    break
                }
            }
            // The stream ended. A typed client throws instead of ending
            // quietly short of a terminal event, but a quiet end while the
            // display still says "submitting" — or still shows a provisional
            // preview — would otherwise leave the panel hanging on content
            // that will never complete: treat it as an interrupted,
            // retryable lookup and clear the display.
            guard activeLookupID == id else { return }
            switch state {
            case .submitting, .provisional:
                apply(id, .failed(LookupFailure(
                    code: "interrupted",
                    message: "The lookup stream ended before its result. Try again.",
                    retryable: true
                )))
                onFailed?(phrase, HistoryOutcome.local("interrupted"))
            case .idle, .complete, .failed:
                break
            }
        } catch {
            // The identity guard applies to the error path as well: a
            // superseded lookup's failure must not paint over the newer
            // request's state (architect note, T-011 review).
            guard activeLookupID == id else { return }
            let failure = Self.failure(from: error)
            apply(id, .failed(failure))
            onFailed?(phrase, HistoryOutcome.local(failure.code))
        }
    }

    // MARK: - State plumbing

    /// Apply a state on behalf of a lookup, guarded by its identity.
    private func apply(_ id: Int, _ newState: LookupState) {
        guard activeLookupID == id else { return }
        setState(newState)
    }

    private func setState(_ newState: LookupState) {
        state = newState
        // The view layer renders and lays out the new state synchronously
        // inside this callback (plan §6: the metric covers the display
        // work up to the first *visible* useful state), so the timestamp
        // must be taken after the callback, not before it.
        onStateChange?(newState)
        recordFirstUsefulIfNeeded(newState)
    }

    /// Time the first *useful* display state — a provisional preview or a
    /// complete card — from the explicit submit to the point the panel has
    /// rendered and laid it out, and log that one duration without the
    /// phrase text. `accepted` and header arrival do not count (plan §6).
    /// Exactly one duration per lookup: the later `complete` neither
    /// re-logs nor overwrites the preview's timing.
    private func recordFirstUsefulIfNeeded(_ newState: LookupState) {
        guard !recordedFirstUseful else { return }
        switch newState {
        case .provisional, .complete:
            recordedFirstUseful = true
            let now = clockNanos()
            let elapsed = now > submitStartedAtNanos ? now - submitStartedAtNanos : 0
            timeToFirstUsefulNanos = elapsed
            let milliseconds = Double(elapsed) / 1_000_000
            emitLog(String(format: "first useful content after %.1f ms", milliseconds))
        case .idle, .submitting, .failed:
            break
        }
    }

    /// Map a thrown error onto a user-presentable failure. Stream and
    /// pre-stream contract errors keep their envelope; transport-level
    /// failures get an understandable, retryable description (plan §4).
    static func failure(from error: any Error) -> LookupFailure {
        guard let clientError = error as? PhraseMatchClientError else {
            return LookupFailure(
                code: "lookup_failed",
                message: "The lookup failed. Try again.",
                retryable: true
            )
        }
        switch clientError {
        case .http(_, .some(let envelope)):
            return LookupFailure(
                code: envelope.code, message: envelope.message, retryable: envelope.retryable
            )
        case .timeout:
            return LookupFailure(
                code: "timeout",
                message: "The lookup took too long. Try again.",
                retryable: true
            )
        case .interruptedStream:
            return LookupFailure(
                code: "interrupted",
                message: "The connection dropped before the result arrived. Try again.",
                retryable: true
            )
        case .offline:
            // The device has no connection at all, so the advice is about the
            // device, not the backend. Retrying once the connection is back is
            // the fix.
            return LookupFailure(
                code: "offline",
                message: "You appear to be offline. Reconnect, then try again.",
                retryable: true
            )
        case .unreachable:
            return LookupFailure(
                code: "unreachable",
                message: "Could not find the PhraseMatch backend at its address. "
                    + "Check the address, then try again.",
                retryable: true
            )
        case .transport:
            return LookupFailure(
                code: "transport",
                message: "Could not reach the PhraseMatch backend. "
                    + "Check that it is running, then try again.",
                retryable: true
            )
        case .malformedEvent:
            return LookupFailure(
                code: "malformed_event",
                message: "The backend sent an unreadable result.",
                retryable: false
            )
        default:
            return LookupFailure(
                code: "lookup_failed",
                message: "The lookup failed. Try again.",
                retryable: true
            )
        }
    }
}