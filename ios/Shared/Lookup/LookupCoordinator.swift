import Foundation
import Observation
import os
import PhraseMatchCore

/// The subsystem the lookup surface logs under: the app's own bundle identifier,
/// so the device's console groups these lines with the app that wrote them.
///
/// The category is `lookup`, which is also the category the reused core view
/// model writes its one timing line under.
private let lookupLogSubsystem = "dev.phrasematch.ios"

/// Drives the iOS lookup surface: the phrase's cached snapshot, the one live
/// refresh a submission earns, and the one device-history entry a completion
/// writes.
///
/// `LookupViewModel` (T-012, reused from `PhraseMatchCore` by ADR 0001) already
/// owns one lookup at a time: it starts exactly one stream per explicit submit,
/// retires and cancels the previous one, guards every state change behind its own
/// request identity, and never retries by itself. Wrapping it is therefore not
/// about re-doing cancellation and supersession — those already hold — it is
/// about the two things the view model has no idea about, because they are not
/// wire behaviour:
///
/// - the device's own memory, read at submission time and shown as a read-only
///   cached snapshot while, before, and after the refresh (ADR 0001 item 11); and
/// - the local write a completion earns, which is one guarded transaction
///   appended exactly once (item 9, item 10, "one local transaction per
///   completion").
///
/// Those two are asynchronous, and the view model's identity does not cover
/// them: its guard is the identity of the *stream*, and it says nothing about a
/// cache read that resolves three turns later or a completion write whose save
/// comes back after the user has already submitted something else. So this type
/// keeps its **own** request identity, bumped on every submission and cleared on
/// every retirement, and every asynchronous effect — the cache read, the offline
/// verdict, and the outcome of the completion write — is checked against it before
/// it lands, and the write's outcome again after every `await` it takes (AC9). A
/// retired request therefore neither repaints the newer one's screen nor reports a
/// save into it. The one thing retirement does not take away is a completion write
/// this request already earned: that row belongs to the lookup, not to whichever
/// request is on screen (AC7), so it commits as itself and stays quiet.
///
/// # How the state arrives
///
/// The view model reports through `onStateChange`, which it calls synchronously
/// on the main actor. The coordinator mirrors those states into
/// `LookupScreenState` while a submission it started is still open, and closes
/// the mirror on a terminal event, on retirement, on cancellation and while a
/// correction is being applied. Closing it is what makes the coordinator the
/// author of the rules the view model does not have: an offline submission never
/// reached the view model at all, a cancelled lookup ends at `idle` with its
/// snapshot kept, and a saved correction is a *replacement of visible content*,
/// not a second completion — so the mirror is re-opened around it only so the
/// corrected card reaches the screen through the one path that knows how to
/// render a completed card, and the write that path would otherwise trigger is
/// suppressed by `isApplyingCorrection`.
///
/// # Write counts
///
/// Nothing here writes for a failed, cancelled or offline lookup, and nothing here
/// writes for a lookup whose `complete` never arrived — retirement closes the
/// mirror, so a terminal event that lands afterwards is not seen at all. What a
/// request did see it keeps: a claimed write runs to the store even if the next
/// submission retires the request before the save is reached. And nothing here
/// writes twice: the completion effect is claimed once per request
/// (`completionRecorded`) before it starts, so neither a duplicate callback nor a
/// correction re-claims it (AC7, AC12). A preview is content, not a completion,
/// and it never reaches storage (AC6). If the save itself fails, the delivered
/// card stays on screen and `failure` says `storage` (AC8), because the lookup
/// succeeded even though the device could not keep its copy.
@MainActor
@Observable
final class LookupCoordinator {
    /// What the lookup surface shows right now.
    private(set) var state = LookupScreenState(lookup: .idle, cachedCard: nil,
                                               failure: nil, isRefreshing: false)

    /// The completion write this coordinator claimed and the store has not finished, or nil
    /// when nothing is being saved.
    ///
    /// Retirement leaves a claimed write running on purpose (see `retireActiveRequest`), so an
    /// owner with a short life has to be able to see it: the host may suspend or terminate an
    /// extension process as soon as the request is handed back, which would lose the card and the
    /// history row a completion just earned. Read this **before** retiring the request — retirement
    /// drops the coordinator's reference — and await what you read, and the run ends with its own
    /// write committed. The save clears this slot itself when it lands, so a nil answer means there
    /// is nothing left to wait for rather than "a write happened".
    var pendingCompletionSave: Task<Void, Never>? { completionTask }

    private let viewModel: LookupViewModel
    private let store: any CardStore
    private let isOffline: @MainActor () -> Bool
    private let emitLog: @Sendable (String) -> Void

    /// The in-flight cache read (and, for a known-offline submission, the
    /// offline verdict that follows it). Cancelled when the request is retired.
    private var cacheTask: Task<Void, Never>?

    /// The in-flight completion write.
    ///
    /// Not cancelled when the request is retired: a write this request already
    /// claimed is that lookup's own, and it commits as itself even after a newer
    /// submission took the screen away (AC9). Dropping the reference is enough to
    /// stop caring about it. The save clears this slot itself once it is over, so
    /// the slot only ever names a write that is still running — see
    /// `pendingCompletionSave`.
    private var completionTask: Task<Void, Never>?

    /// How many completion writes have been claimed, which is how a finished save tells
    /// whether the slot still belongs to it. A save that lands after its request was
    /// superseded has its own row to commit and nothing to clear: by then a newer claim may
    /// have taken the slot, and emptying it from the older save would hide a write that is
    /// still on its way to the store.
    private var completionSaves = 0

    /// The coordinator's own request identity: the id of the submission whose
    /// asynchronous work may still land on the screen. nil once the submission
    /// has been retired or cancelled, which is what makes a late cache hit, a
    /// late completion save and a late storage failure all land nowhere.
    private var activeRequestID: Int?

    private var nextRequestID = 0

    /// The newest submission's text exactly as the user typed it, which is what
    /// `retry()` re-sends (AC10) and what the completion records in device
    /// history (ADR 0001 item 10: an entry shows the phrase as submitted).
    private var savedPhrase: String?

    /// Whether states reported by the view model may still repaint the screen.
    private var isStreamMirrored = false

    /// Set while a saved correction is being pushed through the view model, so
    /// the `complete` it emits is read as replacement content and not as a
    /// network completion that owes another history entry.
    private var isApplyingCorrection = false

    /// Whether the current request has already put its own answer on screen: a
    /// terminal completion, a correction to that completion, or the offline
    /// verdict. Late cache data arriving after it is ignored (AC9) — the snapshot
    /// was overtaken by an answer.
    ///
    /// A *failed* lookup is deliberately not in this set. A failed refresh has no
    /// answer of its own to protect: the snapshot the submission read is what the
    /// screen keeps beside the failure (item 11), so a read that finishes after
    /// the stream broke still lands, beside that failure and changing nothing else.
    private var terminalSeen = false

    /// Whether the current request has already claimed its completion write.
    private var completionRecorded = false

    /// Create the coordinator over a lookup client and the store for the backend
    /// scope the lookup belongs to.
    ///
    /// - Parameters:
    ///   - client: the typed lookup client for the active session. The coordinator
    ///     is the seam the app hands a session's client to, so it is never nil
    ///     here: an unconfigured device has no session, and the surface that
    ///     shows "configure a backend" is the Settings screen, not this type.
    ///   - store: this scope's card cache and device history.
    ///   - isOffline: the device's connectivity, read once per submission. A
    ///     submission made while the device is already known offline sends no
    ///     request at all (AC2); once a request is in flight the transport's own
    ///     offline error is what decides, because a flag polled at submit time
    ///     cannot know what the network did afterwards.
    ///   - emitLog: receives every line this coordinator logs. Progress only —
    ///     state names, failure tokens and counts — never the submitted phrase,
    ///     a card body or a response body (AC13), for the same reason the core
    ///     view model logs its timing line without the phrase.
    init(client: any LookupClient, store: any CardStore,
         isOffline: @escaping @MainActor () -> Bool,
         emitLog: @escaping @Sendable (String) -> Void) {
        self.store = store
        self.isOffline = isOffline
        self.emitLog = emitLog
        self.viewModel = LookupViewModel(client: client, emitLog: emitLog)
        // The one place the core view model's states are turned into a screen
        // state. It is called synchronously on the main actor, which is what
        // makes "retire, then validate" and "state changes in this exact order"
        // hold without a hop through a task queue.
        self.viewModel.onStateChange = { [weak self] lookupState in
            MainActor.assumeIsolated {
                self?.mirror(lookupState)
            }
        }
    }

    /// The connectivity a device has: nothing known to say otherwise, so every
    /// valid configured submission goes to the network (ADR 0001 item 11).
    convenience init(client: any LookupClient, store: any CardStore) {
        self.init(client: client, store: store, isOffline: Self.alwaysReachable,
                  emitLog: Self.systemLog)
    }

    /// The coordinator over an explicit connectivity signal, for the app's own
    /// reachability monitor and for tests that need a known-offline device.
    convenience init(client: any LookupClient, store: any CardStore,
                     isOffline: @escaping @MainActor () -> Bool) {
        self.init(client: client, store: store, isOffline: isOffline,
                  emitLog: Self.systemLog)
    }

    private static let alwaysReachable: @MainActor () -> Bool = { false }

    private static let systemLog: @Sendable (String) -> Void = { line in
        Logger(subsystem: lookupLogSubsystem, category: "lookup")
            .debug("\(line, privacy: .public)")
    }

    // MARK: - Explicit submission

    /// Submit a phrase: the only way a lookup starts.
    ///
    /// The order is the contract, not an implementation detail (AC9, and the
    /// core view model's own note on the same point):
    ///
    /// 1. The previous request is retired *first*, before anything is validated,
    ///    so a blank or over-long replacement silences the lookup it replaced:
    ///    that lookup's later `complete` can neither repaint the validation error
    ///    nor write history for it.
    /// 2. The cache read for the new phrase starts immediately, on its own task.
    /// 3. A valid configured online submission then starts its one lookup without
    ///    waiting for that read, so the network is never behind the disk (AC3,
    ///    and AC4's "before" is this ordering rather than a race).
    ///
    /// A known-offline submission takes step 3 off the table entirely: the
    /// lookup itself fails, retryably, with the snapshot beside it if the scope
    /// has one.
    func submit(phrase: String) {
        retireActiveRequest()
        savedPhrase = phrase

        let id = beginRequest()
        let knownOffline = isOffline()

        guard PhraseKey.isValid(phrase) else {
            // Refused input sends nothing and reads nothing: there is no phrase
            // to look up (AC2). The retired request above is what carries the
            // "and it cannot come back later" half of this branch.
            if !phrase.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
               phrase.unicodeScalars.count <= PhraseKey.maximumCodePoints {
                recordFailure(phrase: phrase, outcome: "invalid_request")
            }
            publish(LookupScreenState(lookup: .failed(Self.invalidInputFailure),
                                      cachedCard: nil, failure: .invalidInput,
                                      isRefreshing: false))
            return
        }

        cacheTask = Task { @MainActor [weak self] in
            await self?.readCache(requestID: id, knownOffline: knownOffline, phrase: phrase)
        }

        if knownOffline {
            // No request will ever run, so nothing is being refreshed: the
            // screen says submitting only for as long as the local read takes,
            // and then says offline.
            publish(LookupScreenState(lookup: .submitting, cachedCard: nil,
                                      failure: nil, isRefreshing: false))
            return
        }

        isStreamMirrored = true
        viewModel.submit(phrase: phrase)
    }

    /// Stop watching the running lookup, and stop it.
    ///
    /// An in-flight or provisional display ends at `idle` (ADR 0001 item 5), and
    /// the snapshot the submission read stays on screen: cancellation is a change
    /// of what the user is watching, not a deletion of what the device knows. A
    /// completed card or a failure survives until the next submit, exactly as the
    /// view model keeps its own, and the frames the cancelled stream still sends
    /// land nowhere — the retired identity took them away when it went.
    func cancel() {
        retireActiveRequest()
        switch state.lookup {
        case .submitting, .provisional:
            publish(LookupScreenState(lookup: .idle, cachedCard: state.cachedCard,
                                      failure: nil, isRefreshing: false))
        case .idle, .complete, .failed:
            break
        }
    }

    /// Ask for the newest submission again, on explicit action only.
    ///
    /// Nothing in this type resubmits on its own — not a failure, and not the
    /// connection coming back (AC11) — so this is the only door back to the
    /// network. It re-sends `savedPhrase`, the text as typed, which is also the
    /// text a completion records, so a retry and the lookup it replaces differ
    /// in nothing but the request (AC10). A failure that is not retryable, or a
    /// screen with no failure at all, sends nothing: `unsupported_phrase` twice
    /// is the same refusal twice.
    func retry() {
        guard let failure = state.failure, failure.isRetryable, let phrase = savedPhrase
        else { return }
        submit(phrase: phrase)
    }

    /// Show a saved correction in place of the card it corrected.
    ///
    /// The editor's save already PUT the full content and already wrote the
    /// snapshot; what the lookup surface still shows is the pre-save revision.
    /// A matching newer card therefore replaces the visible one *and* the
    /// snapshot beside it, and it does that without a history entry: this device
    /// saw one lookup complete for this phrase, and correcting the card it
    /// resolved to is a second look at the same lookup, not a second lookup
    /// (AC12, ADR 0001 item 10).
    ///
    /// A card for another id is left alone — saving from History must not replace
    /// an unrelated lookup's result — and an older revision is left alone, because
    /// a late arrival may not overwrite a newer one (item 9).
    func applyCorrection(_ card: CardEnvelope) {
        guard case let .complete(complete) = state.lookup,
              complete.card.id == card.id,
              card.revision >= complete.card.revision else { return }

        // Re-open the mirror only for the length of this call, so the corrected
        // card reaches the screen through the path that renders a completed card
        // — and so the completion effect that path normally triggers is skipped:
        // this callback is not a network completion (AC6, AC12).
        isApplyingCorrection = true
        isStreamMirrored = true
        defer {
            isApplyingCorrection = false
            isStreamMirrored = false
        }
        viewModel.applyCorrection(card)
    }

    // MARK: - Request identity

    /// Start a new request and return its id, clearing the flags the previous
    /// request's effects were checked against.
    private func beginRequest() -> Int {
        nextRequestID += 1
        activeRequestID = nextRequestID
        terminalSeen = false
        completionRecorded = false
        return nextRequestID
    }

    /// Retire the current request: its id goes, its cache read is cancelled, and
    /// the view model is told to stop before its states are mirrored any further.
    ///
    /// The mirror closes *before* `viewModel.cancel()`, because the reset the view
    /// model reports on its own way out is the view model's rule about its own
    /// states; `cancel()` and `submit()` decide what the *screen* keeps, with the
    /// snapshot and the failure in the balance.
    ///
    /// The completion write is the one effect that is **not** cancelled here. A
    /// write was claimed only by a completion this request actually saw, so the row
    /// it writes belongs to this lookup whether or not the user is still watching
    /// it (AC7), and cancelling the task could drop a claimed write before the
    /// store was even reached — losing the history entry for a lookup that did
    /// complete. What retirement takes away is the write's right to report: the id
    /// check after its `await` keeps a retired request's outcome off the newer
    /// screen (AC9). A write nobody claimed yet is claimed by nobody, because the
    /// mirror closed and `recordCompletion` is reached only through it.
    ///
    /// Dropping `completionTask` here stops the coordinator from caring about the write; it does
    /// not stop the write. An owner that cannot afford to be suspended underneath it — a Share
    /// extension whose process the host may tear down the moment the request is handed back — reads
    /// `pendingCompletionSave` *before* retiring, and waits for what it read.
    private func retireActiveRequest() {
        isStreamMirrored = false
        activeRequestID = nil
        terminalSeen = false
        cacheTask?.cancel()
        cacheTask = nil
        completionTask = nil
        viewModel.cancel()
    }

    // MARK: - Cache read and the offline verdict

    /// Read the phrase's snapshot in this scope, then land it — or land the
    /// offline verdict that a snapshot is the whole answer for.
    ///
    /// The read is a `card(phrase:)` on the captured store: it sends no request
    /// and writes nothing (item 11). Both guards below are the point of the
    /// coordinator's own identity: the first stops a retired request's read
    /// landing on a newer screen, the second stops a read that arrives after its
    /// own request already completed (or was corrected) from putting the older
    /// snapshot back over the answer the user is looking at.
    ///
    /// A lookup that *failed* is not in that second group. It produced no answer
    /// to overtake, and the snapshot is the content a failed refresh keeps (item
    /// 11), so a read that finishes after the stream broke still lands — beside
    /// the failure, changing nothing about it.
    private func readCache(requestID id: Int, knownOffline: Bool, phrase: String) async {
        let snapshot: CardEnvelope?
        do {
            snapshot = try await store.card(phrase: phrase)
        } catch {
            guard activeRequestID == id, !Task.isCancelled else { return }
            // The snapshot is simply unavailable; the phrase is still worth a
            // lookup, so this is logged and not shown — except offline, where the
            // snapshot was the only thing a submission could answer with.
            emitLog("cache read refused -> storage")
            if knownOffline { finishOffline(requestID: id, snapshot: nil) }
            return
        }

        // `terminalSeen` is set by a completion, by a correction to it and by the
        // offline verdict — never by a failed refresh — so this guard ignores a
        // late snapshot only where a newer answer is already on screen. After a
        // failure the read still lands, beside the failure it does not change.
        guard activeRequestID == id, !Task.isCancelled, !terminalSeen else {
            if snapshot != nil { emitLog("cache snapshot ignored -> late") }
            return
        }

        if knownOffline {
            finishOffline(requestID: id, snapshot: snapshot)
            return
        }

        emitLog(snapshot == nil ? "cache read -> miss" : "cache read -> hit")
        publish(LookupScreenState(lookup: state.lookup, cachedCard: snapshot,
                                  failure: state.failure, isRefreshing: state.isRefreshing))
    }

    /// End a known-offline submission: the lookup itself failed, retryably, and
    /// the scope's snapshot — if it has one — is what the screen shows beside it.
    ///
    /// The shared vectors read this ending as `failureCode: null` with
    /// `retryable: true`, which is what `MobileFailure.offline` is: no server
    /// envelope exists behind it, and resubmitting is the fix once the device can
    /// reach the backend again.
    private func finishOffline(requestID id: Int, snapshot: CardEnvelope?) {
        guard activeRequestID == id, !Task.isCancelled, !terminalSeen else { return }
        terminalSeen = true
        isStreamMirrored = false
        if let phrase = savedPhrase {
            recordFailure(phrase: phrase, outcome: "no_response")
        }
        emitLog(snapshot == nil ? "lookup offline -> no snapshot" : "lookup offline -> snapshot")
        publish(LookupScreenState(lookup: .failed(Self.offlineFailure), cachedCard: snapshot,
                                  failure: .offline, isRefreshing: false))
    }

    // MARK: - The completion effect

    /// Record the completed lookup: the card and the submission, once, in the one
    /// transaction the store keeps them in.
    ///
    /// The claim happens here, synchronously, so a duplicate `complete` callback
    /// or the `complete` a correction emits cannot start a second write. The
    /// guards *after* the `await` are what AC9 asks for: the delivered card is
    /// already on screen and stays there, and a save that comes back after the
    /// request was retired or superseded reports into a screen that is no longer
    /// this request's, so it reports nothing there.
    ///
    /// There is deliberately no identity guard *before* the `await`. Reaching this
    /// function at all means the request saw its own completion, and the row that
    /// completion earns is the lookup's, not the screen's: a submission that
    /// retires this request one turn later removes its right to repaint, not its
    /// history entry (AC7). So the claimed write runs to the store whatever
    /// happens to the request meanwhile, and commits as itself.
    private func recordCompletion(_ complete: CompleteEvent, requestID id: Int) {
        guard !completionRecorded else { return }
        completionRecorded = true
        guard let phrase = savedPhrase else { return }
        let card = complete.card

        completionSaves += 1
        let saveCount = completionSaves
        completionTask = Task { @MainActor [weak self] in
            guard let self else { return }
            // Give the slot back once this write is over, unless a newer claim took it while
            // this one was still committing: `pendingCompletionSave` must name a save that is
            // really still running, and an older save has no right to empty a newer one's slot.
            defer { if self.completionSaves == saveCount { self.completionTask = nil } }
            do {
                try await self.store.recordCompletion(card: card, submittedPhrase: phrase,
                                                      completedAt: Date())
            } catch {
                guard self.activeRequestID == id, !Task.isCancelled else {
                    self.emitLog("completion save failed -> late")
                    return
                }
                // The lookup succeeded: the card the backend delivered stays
                // readable and the device says its copy did not land (AC8).
                self.emitLog("completion save failed -> storage")
                self.publishStorageFailure()
                return
            }
            guard self.activeRequestID == id, !Task.isCancelled else {
                self.emitLog("completion save ignored -> late")
                return
            }
            self.emitLog("completion saved -> servedFrom=\(complete.servedFrom.rawValue)")
        }
    }

    /// Say the save failed, without touching the card that is already on screen.
    private func publishStorageFailure() {
        publish(LookupScreenState(lookup: state.lookup, cachedCard: state.cachedCard,
                                  failure: .storage, isRefreshing: false))
    }

    // MARK: - State plumbing

    /// Turn one state the core view model reported into the screen's state.
    ///
    /// Only reached while `isStreamMirrored` is open, which is only ever while the
    /// request the coordinator itself submitted is still open. A superseded or
    /// cancelled stream reports nothing at all here — the view model retires its
    /// own identity first, exactly as this type retires its own — so a state
    /// arriving through this function always belongs to the request the screen is
    /// showing, and the delivery states themselves stay as the shared client
    /// produced them. The one thing this type may replace is a `complete`'s card,
    /// and only when this scope already shows a newer revision of that same card
    /// (see `presentedCard`).
    private func mirror(_ lookupState: LookupState) {
        guard isStreamMirrored else { return }
        switch lookupState {
        case .idle:
            publish(LookupScreenState(lookup: .idle, cachedCard: state.cachedCard,
                                      failure: nil, isRefreshing: false))
        case .submitting:
            publish(LookupScreenState(lookup: .submitting, cachedCard: nil,
                                      failure: nil, isRefreshing: true))
        case let .provisional(preview):
            // Provisional content is the refresh's own work-in-progress: the
            // snapshot the submission read stays on screen beside it, and a
            // snapshot is what survives the failure this preview may run into.
            publish(LookupScreenState(lookup: .provisional(preview),
                                      cachedCard: state.cachedCard, failure: nil,
                                      isRefreshing: true))
        case let .complete(complete):
            terminalSeen = true
            isStreamMirrored = false
            // The persisted card is this scope's snapshot for the phrase from here
            // on, so the two halves of the screen agree — unless this scope already
            // shows a newer revision of that very card, in which case the newer one
            // stays in view: the store keeps the higher revision of a card a
            // completion re-delivers (item 9), and a screen that displayed the
            // older one would then disagree with the cache it is reading.
            let shown = Self.presentedCard(delivered: complete.card, held: state.cachedCard)
            publish(LookupScreenState(
                lookup: .complete(CompleteEvent(card: shown, servedFrom: complete.servedFrom)),
                cachedCard: shown, failure: nil, isRefreshing: false))
            if !isApplyingCorrection, let id = activeRequestID {
                recordCompletion(complete, requestID: id)
            }
        case let .failed(lookupFailure):
            // Not `terminalSeen`: a failure is the end of the stream, but it is not
            // an answer. The snapshot this request read is what the screen keeps
            // beside it, so a cache read that is still in flight when the stream
            // breaks may finish and put that snapshot up (item 11).
            isStreamMirrored = false
            // A failed refresh clears provisional content — the state itself says
            // so — and keeps the snapshot (item 11), so only the delivery half of
            // the screen changes here.
            publish(LookupScreenState(lookup: .failed(lookupFailure),
                                      cachedCard: state.cachedCard,
                                      failure: MobileFailure(lookupFailure),
                                      isRefreshing: false))
            if let phrase = savedPhrase {
                recordFailure(phrase: phrase,
                              outcome: HistoryOutcome.local(lookupFailure.code))
            }
        }
    }

    /// Record one failed lookup, once, on the completion task so an owner
    /// that waits on `pendingCompletionSave` (the Share extension) waits
    /// for this write too. A write failure is only logged.
    private func recordFailure(phrase: String, outcome: String) {
        completionSaves += 1
        let saveCount = completionSaves
        completionTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer { if self.completionSaves == saveCount { self.completionTask = nil } }
            do {
                try await self.store.recordFailure(phrase: phrase, outcome: outcome,
                                                   at: Date())
            } catch {
                self.emitLog("failure save failed -> storage")
            }
        }
    }

    /// The card a completion puts on screen: the one the backend delivered, unless
    /// this scope already holds a newer revision of that same card.
    ///
    /// A completion re-delivers a card the device may know a later revision of — the
    /// snapshot the submission read can be a corrected copy of the card the lookup
    /// then resolves to. The store settles that clash by keeping the higher revision
    /// (ADR 0001 item 9), so the screen settles it the same way instead of showing an
    /// older revision the cache has already moved past. A *different* card is not a
    /// clash at all: the phrase's lookup resolved to it, so it is what the screen
    /// shows, and it becomes this phrase's snapshot.
    private static func presentedCard(delivered: CardEnvelope,
                                      held: CardEnvelope?) -> CardEnvelope {
        guard let held, held.id == delivered.id, held.revision > delivered.revision
        else { return delivered }
        return held
    }

    /// Publish one whole screen state, logging the transition when the delivery
    /// state changed name.
    ///
    /// The line carries the state name and — for a failure — its token: a client
    /// case name, or the fixed `generation` token with the server's retryable
    /// flag. Never the phrase, never a card body, never a response body (AC13) —
    /// and a backend code is response content, so it goes in the log as nothing
    /// but that token.
    private func publish(_ next: LookupScreenState) {
        let previous = state.lookup.screenName
        state = next
        let current = next.lookup.screenName
        guard current != previous else { return }
        emitLog("lookup state -> \(current)\(Self.failureToken(next.failure))")
    }

    // MARK: - Failures and log lines

    /// The refusal `submit` makes itself for text the shared admission rule
    /// rejects, in the words the core view model uses for the same code.
    private static let invalidInputFailure = LookupFailure(
        code: "invalid_request", message: "Type a phrase to look up.", retryable: false)

    /// The failure of a lookup that never reached a backend because the device
    /// could not reach one at all.
    private static let offlineFailure = LookupFailure(
        code: "offline", message: "You appear to be offline. Reconnect, then try again.",
        retryable: true)

    /// The failure part of a transition line: a client case name, or the fixed
    /// `generation` token with the server's retryable flag. Empty when the state
    /// carries no failure.
    private static func failureToken(_ failure: MobileFailure?) -> String {
        switch failure {
        case nil: return ""
        case .invalidInput: return " failure=invalidInput"
        case .notConfigured: return " failure=notConfigured"
        case .offline: return " failure=offline"
        case .unreachable: return " failure=unreachable"
        case .timeout: return " failure=timeout"
        case .interrupted: return " failure=interrupted"
        case .invalidResponse: return " failure=invalidResponse"
        case .storage: return " failure=storage"
        case let .generation(_, retryable):
            // The server's own code is deliberately absent: `ErrorEnvelope.code` is
            // an unrestricted string off the wire, and a malformed or unexpected
            // envelope can put anything in it — including the very text the lookup
            // was about. The screen still has the code for its own decisions; the
            // log gets the situation ("generation failed") and the one flag it needs
            // to say whether a retry is on the table (AC13).
            return " failure=generation retryable=\(retryable)"
        }
    }
}

private extension LookupState {
    /// The name the shared vectors in `contract/fixtures/mobile/` use for this
    /// state, which is what the coordinator logs a transition to.
    var screenName: String {
        switch self {
        case .idle: return "idle"
        case .submitting: return "submitting"
        case .provisional: return "provisional"
        case .complete: return "complete"
        case .failed: return "failed"
        }
    }
}
