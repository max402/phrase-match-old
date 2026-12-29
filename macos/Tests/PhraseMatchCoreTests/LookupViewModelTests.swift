import Foundation
@testable import PhraseMatchCore
import Testing

// MARK: - Gated fake client

/// A `LookupClient` whose stream delivery is controlled frame by frame by
/// the test: each `lookup(phrase:)` call registers its continuation, and
/// the test decides when events, failures, or the quiet end are delivered.
/// This is the gate that makes supersession, cancellation, and the
/// first-useful timing deterministic.
private final class GatedLookupClient: LookupClient, @unchecked Sendable {
    private let lock = NSLock()
    private var continuations: [AsyncThrowingStream<ServerEvent, any Error>.Continuation] = []
    private var phrases: [String] = []

    func lookup(phrase: String) -> LookupStream {
        LookupStream { continuation in
            self.lock.lock()
            self.phrases.append(phrase)
            self.continuations.append(continuation)
            self.lock.unlock()
        }
    }

    var streamCount: Int {
        lock.lock(); defer { lock.unlock() }
        return continuations.count
    }

    /// The phrases handed to `lookup(phrase:)`, in call order.
    var submittedPhrases: [String] {
        lock.lock(); defer { lock.unlock() }
        return phrases
    }

    func yield(_ event: ServerEvent, toStream index: Int = 0) {
        continuation(at: index)?.yield(event)
    }

    /// End the stream with a thrown failure (the typed client's error
    /// path: interrupted streams, timeouts, transport failures).
    func fail(_ error: any Error, toStream index: Int = 0) {
        continuation(at: index)?.finish(throwing: error)
    }

    /// End the stream quietly (a terminal event already delivered).
    func finish(toStream index: Int = 0) {
        continuation(at: index)?.finish()
    }

    private func continuation(
        at index: Int
    ) -> AsyncThrowingStream<ServerEvent, any Error>.Continuation? {
        lock.lock(); defer { lock.unlock() }
        guard continuations.indices.contains(index) else { return nil }
        return continuations[index]
    }
}

// MARK: - Test doubles

/// A manually advanced monotonic clock, so the measured duration is exact
/// rather than wall-clock dependent.
private final class ClockBox: @unchecked Sendable {
    var nanos: UInt64 = 0
}

/// Captures the view model's log lines for the "one duration, no phrase
/// text" assertions.
private final class LogBox: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: [String] = []

    func append(_ line: String) {
        lock.lock(); stored.append(line); lock.unlock()
    }

    var lines: [String] {
        lock.lock(); defer { lock.unlock() }
        return stored
    }
}

/// Captures every `onCompleted` report (phrase and card), so the
/// GH-293 completion hook can be asserted call by call.
private final class CompletionLog: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: [(phrase: String, card: CardEnvelope)] = []

    func append(_ phrase: String, _ card: CardEnvelope) {
        lock.lock(); stored.append((phrase, card)); lock.unlock()
    }

    var entries: [(phrase: String, card: CardEnvelope)] {
        lock.lock(); defer { lock.unlock() }
        return stored
    }

    var count: Int {
        lock.lock(); defer { lock.unlock() }
        return stored.count
    }
}

// MARK: - Fixture helpers

private let cardID = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!

private func makeVariant(phrase: String) -> CardVariant {
    CardVariant(phrase: phrase,
                register: "idiomatic",
                closenessNote: "Closest counterpart.",
                example: "Ein Beispiel mit \(phrase).")
}

private func makePreview(
    phrase: String = "aus einer Mücke einen Elefanten machen"
) -> PreviewEvent {
    PreviewEvent(meaning: "To blow up a trivial matter into a big issue.",
                 language: "de",
                 variant: makeVariant(phrase: phrase))
}

private func makeTarget(language: String, phrase: String) -> CardTarget {
    CardTarget(
        language: language,
        variants: [makeVariant(phrase: phrase)],
        warnings: language == "de"
            ? [CardWarning(phrase: "eine Fliege", note: "Avoid the literal wording.")]
            : []
    )
}

private func makeComplete(
    id: UUID = cardID,
    sourcePhrase: String = "делать из мухи слона",
    servedFrom: ServedFrom = .generated
) -> CompleteEvent {
    CompleteEvent(
        card: CardEnvelope(
            id: id,
            revision: 1,
            updatedAt: Date(timeIntervalSince1970: 1_765_446_300),
            provenance: CardProvenance(origin: .generated,
                                       provider: "fake",
                                       model: "fake-deterministic",
                                       promptVersion: "poc-1"),
            content: CardContent(
                source: CardSource(phrase: sourcePhrase, language: "ru"),
                meaning: "To blow up a trivial matter into a big issue.",
                targets: [
                    makeTarget(language: "de",
                               phrase: "aus einer Mücke einen Elefanten machen"),
                    makeTarget(language: "en",
                               phrase: "to make a mountain out of a molehill"),
                ],
                usageNotes: ["Softens when the concern is legitimate."],
                origin: CardOrigin(status: "imagery", note: "Shared tall-tale imagery.")
            )
        ),
        servedFrom: servedFrom
    )
}

// MARK: - Test support

/// Poll `condition` on the main actor until it holds or the timeout
/// expires. The consumer task is main-actor isolated too, so suspending
/// here lets it process the gated events.
@MainActor
private func waitUntil(
    _ condition: @MainActor () -> Bool,
    timeout: Duration = .seconds(5)
) async -> Bool {
    let deadline = ContinuousClock.now + timeout
    while !condition() {
        if ContinuousClock.now >= deadline { return false }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    return true
}

@MainActor
private func waitForStream(_ client: GatedLookupClient, count: Int = 1) async -> Bool {
    await waitUntil { client.streamCount >= count }
}

// MARK: - Tests

@Suite(.serialized) @MainActor
struct LookupViewModelTests {

    // MARK: State transitions

    /// The core flow: an explicit submit moves to `submitting`; `accepted`
    /// keeps it there (plan §6: not useful content); a `preview` shows the
    /// provisional state; `complete` replaces it with the card.
    @Test func submitModelsSubmittingProvisionalAndComplete() async throws {
        let client = GatedLookupClient()
        let clock = ClockBox()
        let model = LookupViewModel(client: client,
                                    clockNanos: { clock.nanos },
                                    emitLog: { _ in })
        #expect(model.state == .idle)

        clock.nanos = 2_000_000_000
        model.submit(phrase: "  закручивание гаек  ")
        #expect(model.state == .submitting)
        #expect(model.timeToFirstUsefulNanos == nil)
        #expect(await waitForStream(client))
        // The phrase is sent exactly as submitted — trimming only detects
        // blank input — because the history keeps the query text as
        // submitted (plan §3).
        #expect(client.submittedPhrases == ["  закручивание гаек  "])

        client.yield(.accepted(AcceptedEvent(requestId: UUID())))
        // Give the consumer a chance to (wrongly) treat `accepted` as
        // useful content.
        try? await Task.sleep(nanoseconds: 50_000_000)
        #expect(model.state == .submitting)
        #expect(model.timeToFirstUsefulNanos == nil)

        let preview = makePreview()
        client.yield(.preview(preview))
        #expect(await waitUntil { model.state == .provisional(preview) })

        let complete = makeComplete()
        client.yield(.complete(complete))
        client.finish()
        #expect(await waitUntil { model.state == .complete(complete) })
        await model.lookupTask?.value
        #expect(model.state == .complete(complete))
    }

    /// A `lookup_error` event replaces the provisional display with the
    /// typed, retryable failure (plan §4: "Clear the provisional display
    /// and present the error").
    @Test func lookupErrorEventClearsProvisionalDisplay() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "копаться в грязном белье")
        #expect(await waitForStream(client))

        client.yield(.preview(makePreview()))
        #expect(await waitUntil {
            if case .provisional = model.state { return true }
            return false
        })

        client.yield(.lookupError(ErrorEnvelope(
            code: "provider_timeout",
            message: "The provider took too long.",
            retryable: true
        )))
        client.finish()
        #expect(await waitUntil {
            model.state == .failed(LookupFailure(
                code: "provider_timeout",
                message: "The provider took too long.",
                retryable: true
            ))
        })
        await model.lookupTask?.value
    }

    /// A thrown transport failure becomes an understandable, retryable
    /// error — and the identity guard covers the error path too
    /// (architect note, T-011 review).
    @Test func thrownTransportFailureBecomesRetryableError() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "делать из мухи слона")
        #expect(await waitForStream(client))

        client.fail(PhraseMatchClientError.timeout)
        #expect(await waitUntil {
            if case .failed(let failure) = model.state {
                return failure.code == "timeout" && failure.retryable
            }
            return false
        })
        await model.lookupTask?.value

        // An interrupted stream (EOF before the terminal event) is also
        // retryable.
        let client2 = GatedLookupClient()
        let model2 = LookupViewModel(client: client2, clockNanos: { 0 },
                                     emitLog: { _ in })
        model2.submit(phrase: "закручивание гаек")
        #expect(await waitForStream(client2))
        client2.fail(PhraseMatchClientError.interruptedStream)
        #expect(await waitUntil {
            if case .failed(let failure) = model2.state {
                return failure.code == "interrupted" && failure.retryable
            }
            return false
        })
        await model2.lookupTask?.value
    }

    /// The two network conditions the typed client names for mobile (ticket
    /// #62) are retryable and carry their own codes and advice: "no connection
    /// on this device" is not "nothing answers at that address", and neither
    /// is "the backend refused".
    @Test func thrownOfflineAndUnreachableFailuresAreRetryable() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "делать из мухи слона")
        #expect(await waitForStream(client))
        client.fail(PhraseMatchClientError.offline)
        let offline = LookupFailure(
            code: "offline",
            message: "You appear to be offline. Reconnect, then try again.",
            retryable: true
        )
        #expect(await waitUntil { model.state == .failed(offline) })
        await model.lookupTask?.value
        #expect(model.state == .failed(offline))

        let client2 = GatedLookupClient()
        let model2 = LookupViewModel(client: client2, clockNanos: { 0 },
                                     emitLog: { _ in })
        model2.submit(phrase: "закручивание гаек")
        #expect(await waitForStream(client2))
        client2.fail(PhraseMatchClientError.unreachable)
        let unreachable = LookupFailure(
            code: "unreachable",
            message: "Could not find the PhraseMatch backend at its address. "
                + "Check the address, then try again.",
            retryable: true
        )
        #expect(await waitUntil { model2.state == .failed(unreachable) })
        await model2.lookupTask?.value
        #expect(unreachable.retryable)
    }

    /// A blank submit after a provisional preview retires the previous
    /// lookup before validating: the validation error is shown, and the
    /// retired lookup's later completion or failure cannot overwrite it.
    @Test func blankSubmitRetiresPreviousLookupBeforeValidating() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "делать из мухи слона")
        #expect(await waitForStream(client))

        client.yield(.preview(makePreview()))
        #expect(await waitUntil {
            if case .provisional = model.state { return true }
            return false
        })

        // A blank submit while the preview is on screen: the old lookup is
        // cancelled and its identity retired, and the validation error is
        // shown.
        model.submit(phrase: "   ")
        let expected = LookupFailure(
            code: "invalid_request",
            message: "Type a phrase to look up.",
            retryable: false
        )
        #expect(model.state == .failed(expected))

        // The retired lookup's terminal events still arrive. None may
        // repaint the validation error — not the completion, not the
        // failure, not a quiet stream end.
        client.yield(.complete(makeComplete(sourcePhrase: "делать из мухи слона")),
                     toStream: 0)
        client.fail(PhraseMatchClientError.interruptedStream, toStream: 0)
        client.finish(toStream: 0)
        await model.supersededTask?.value
        #expect(model.state == .failed(expected))
    }

    /// Whitespace-only text fails before any request is made (plan §3
    /// rejects it server-side; the client spares the round trip).
    @Test func whitespaceOnlySubmitFailsBeforeRequesting() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "   \n\u{00A0} ")
        #expect(model.state == .failed(LookupFailure(
            code: "invalid_request",
            message: "Type a phrase to look up.",
            retryable: false
        )))
        #expect(client.streamCount == 0)
    }

    /// An invalid backend base URL (nil client) fails every submit with a
    /// configuration error instead of crashing the panel.
    @Test func missingClientFailsWithConfigurationError() async throws {
        let model = LookupViewModel(client: nil, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "любая фраза")
        #expect(await waitUntil {
            if case .failed(let failure) = model.state {
                return failure.code == "not_configured" && !failure.retryable
            }
            return false
        })
        await model.lookupTask?.value
    }

    // MARK: Cancellation and supersession

    /// Dismissal or the Cancel control resets an in-flight or provisional
    /// display to `idle`, and late events from the cancelled lookup cannot
    /// repaint anything.
    @Test func cancelResetsToIdleAndLateEventsCannotRepaint() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "копаться в грязном белье")
        #expect(await waitForStream(client))
        client.yield(.accepted(AcceptedEvent(requestId: UUID())))

        model.cancel()
        #expect(model.state == .idle)

        // The cancelled stream is still open in the fake: deliver its
        // events anyway, then end it. None may repaint.
        client.yield(.preview(makePreview()))
        client.yield(.complete(makeComplete()))
        client.finish()
        await model.lookupTask?.value
        #expect(model.state == .idle)
    }

    /// Cancelling from the *provisional* state — the Cancel control stays
    /// available while a preview is showing — resets the display to `idle`,
    /// and the cancelled lookup's late events cannot repaint anything.
    @Test func cancelFromProvisionalResetsToIdle() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "копаться в грязном белье")
        #expect(await waitForStream(client))

        let preview = makePreview()
        client.yield(.preview(preview))
        #expect(await waitUntil { model.state == .provisional(preview) })

        model.cancel()
        #expect(model.state == .idle)

        // The cancelled stream is still open in the fake: deliver its
        // events anyway. None may repaint the reset display.
        client.yield(.complete(makeComplete()))
        client.finish()
        await model.lookupTask?.value
        #expect(model.state == .idle)
    }

    /// A quiet stream end while a provisional preview is showing clears the
    /// preview and shows a retryable interruption: the preview must not
    /// stay on screen indefinitely without a terminal event.
    @Test func quietStreamEndFromProvisionalIsRetryableInterruption() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "делать из мухи слона")
        #expect(await waitForStream(client))

        let preview = makePreview()
        client.yield(.preview(preview))
        #expect(await waitUntil { model.state == .provisional(preview) })

        // The stream ends quietly without `complete` or `lookup_error`.
        client.finish()
        #expect(await waitUntil {
            model.state == .failed(LookupFailure(
                code: "interrupted",
                message: "The lookup stream ended before its result. Try again.",
                retryable: true
            ))
        })
        await model.lookupTask?.value
        #expect(model.state == .failed(LookupFailure(
            code: "interrupted",
            message: "The lookup stream ended before its result. Try again.",
            retryable: true
        )))
    }

    /// Cancelling a *completed* lookup keeps the card; the Cancel control
    /// and dismissal only retire in-flight and provisional displays.
    @Test func cancelKeepsCompletedCard() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        model.submit(phrase: "закручивание гаек")
        #expect(await waitForStream(client))
        let complete = makeComplete()
        client.yield(.complete(complete))
        client.finish()
        #expect(await waitUntil { model.state == .complete(complete) })
        await model.lookupTask?.value

        model.cancel()
        #expect(model.state == .complete(complete))
    }

    /// A new submit supersedes the previous lookup: its events — preview,
    /// complete, and its failure path — can no longer repaint the newer
    /// request's state (architect notes, T-011 review). The superseded
    /// consumer is awaited and the full sequence of state changes
    /// asserted, so a transient repaint cannot slip between a fixed sleep
    /// and a single state check.
    @Test func supersededLookupCannotRepaintNewerState() async throws {
        let client = GatedLookupClient()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in })
        var observed: [LookupState] = []
        model.onStateChange = { observed.append($0) }

        model.submit(phrase: "первая фраза")
        #expect(await waitForStream(client, count: 1))

        model.submit(phrase: "вторая фраза")
        #expect(await waitForStream(client, count: 2))
        #expect(model.state == .submitting)

        // The first stream is still open in the fake. Deliver its whole
        // lifecycle — preview, complete, and a failure — after the newer
        // submit took over, then await the superseded consumer's exit so
        // every chance to repaint wrongly has passed.
        client.yield(.preview(makePreview(phrase: "первый вариант")), toStream: 0)
        client.yield(.complete(makeComplete(sourcePhrase: "первая фраза")), toStream: 0)
        client.fail(PhraseMatchClientError.interruptedStream, toStream: 0)
        client.finish(toStream: 0)
        await model.supersededTask?.value
        #expect(observed == [.submitting, .submitting])

        // The newer lookup proceeds normally.
        let previewB = makePreview(phrase: "to make a mountain out of a molehill")
        client.yield(.preview(previewB), toStream: 1)
        #expect(await waitUntil { model.state == .provisional(previewB) })

        let completeB = makeComplete(sourcePhrase: "вторая фраза")
        client.yield(.complete(completeB), toStream: 1)
        client.finish(toStream: 1)
        #expect(await waitUntil { model.state == .complete(completeB) })
        await model.lookupTask?.value
        #expect(model.state == .complete(completeB))
        #expect(observed == [
            .submitting, .submitting, .provisional(previewB), .complete(completeB),
        ])
    }

    // MARK: First useful timing (plan §6)

    /// The first useful display state is timed from the explicit submit
    /// with the monotonic clock, exactly one duration per lookup is
    /// logged, and the phrase text never appears in the log. A later
    /// `complete` neither re-logs nor overwrites the preview's timing.
    @Test func previewTimingIsMeasuredFromSubmitAndLoggedOnce() async throws {
        let client = GatedLookupClient()
        let clock = ClockBox()
        let logs = LogBox()
        let phrase = "делать из мухи слона"
        let model = LookupViewModel(client: client,
                                    clockNanos: { clock.nanos },
                                    emitLog: { logs.append($0) })

        clock.nanos = 5_000_000_000
        model.submit(phrase: phrase)
        #expect(await waitForStream(client))

        // 120 ms of "network and backend" time before the preview lands.
        clock.nanos = 5_120_000_000
        client.yield(.accepted(AcceptedEvent(requestId: UUID())))
        client.yield(.preview(makePreview()))
        #expect(await waitUntil { model.timeToFirstUsefulNanos == 120_000_000 })
        #expect(await waitUntil {
            if case .provisional = model.state { return true }
            return false
        })

        #expect(logs.lines.count == 1)
        let line = try #require(logs.lines.first)
        #expect(line.contains("120.0"))
        #expect(!line.contains("муха"))
        #expect(!line.contains(phrase))

        // The completed card replaces the preview but is not a second
        // useful-start event.
        clock.nanos = 9_000_000_000
        client.yield(.complete(makeComplete()))
        client.finish()
        #expect(await waitUntil {
            if case .complete = model.state { return true }
            return false
        })
        await model.lookupTask?.value
        #expect(logs.lines.count == 1)
        #expect(model.timeToFirstUsefulNanos == 120_000_000)
    }

    /// The first-useful timestamp is taken *after* the panel has rendered
    /// and laid out the useful state, not before: display work performed
    /// inside the state-change callback (plan §6: the metric covers the
    /// first *visible* useful state) is included in the duration, and the
    /// one-record-per-lookup behavior is unchanged.
    @Test func firstUsefulTimingIsRecordedAfterRender() async throws {
        let client = GatedLookupClient()
        let clock = ClockBox()
        let logs = LogBox()
        let model = LookupViewModel(client: client,
                                    clockNanos: { clock.nanos },
                                    emitLog: { logs.append($0) })

        // 120 ms of network/backend time, then 30 ms of "display work"
        // performed while the state-change callback renders the preview.
        clock.nanos = 5_000_000_000
        model.onStateChange = { [weak clock] state in
            if case .provisional = state {
                clock?.nanos += 30_000_000
            }
        }
        model.submit(phrase: "делать из мухи слона")
        #expect(await waitForStream(client))

        clock.nanos = 5_120_000_000
        client.yield(.preview(makePreview()))
        // Recorded after the render callback: 150 ms, not 120 ms.
        #expect(await waitUntil { model.timeToFirstUsefulNanos == 150_000_000 })

        let line = try #require(logs.lines.first)
        #expect(line.contains("150.0"))

        // The later complete card neither re-logs nor re-times.
        clock.nanos = 8_000_000_000
        client.yield(.complete(makeComplete()))
        client.finish()
        #expect(await waitUntil {
            if case .complete = model.state { return true }
            return false
        })
        await model.lookupTask?.value
        #expect(logs.lines.count == 1)
        #expect(model.timeToFirstUsefulNanos == 150_000_000)
    }

    /// A stored hit goes straight from `accepted` to `complete`: the
    /// complete card is the first useful display state and is timed and
    /// logged exactly once.
    @Test func completeOnlyLookupTimesTheCompletedCard() async throws {
        let client = GatedLookupClient()
        let clock = ClockBox()
        let logs = LogBox()
        let model = LookupViewModel(client: client,
                                    clockNanos: { clock.nanos },
                                    emitLog: { logs.append($0) })

        clock.nanos = 10_000_000_000
        model.submit(phrase: "закручивание гаек")
        #expect(await waitForStream(client))

        client.yield(.accepted(AcceptedEvent(requestId: UUID())))
        clock.nanos = 10_250_000_000 // 250 ms: the stored-hit budget (plan §6)
        let complete = makeComplete(servedFrom: .stored)
        client.yield(.complete(complete))
        client.finish()
        #expect(await waitUntil { model.timeToFirstUsefulNanos == 250_000_000 })
        #expect(await waitUntil { model.state == .complete(complete) })
        await model.lookupTask?.value
        #expect(logs.lines.count == 1)
    }

    /// A lookup that never shows useful content (failure only) logs no
    /// duration: the metric measures first *useful* display state.
    @Test func failedLookupLogsNoDuration() async throws {
        let client = GatedLookupClient()
        let logs = LogBox()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { logs.append($0) })
        model.submit(phrase: "что-нибудь неподдерживаемое")
        #expect(await waitForStream(client))

        client.yield(.lookupError(ErrorEnvelope(
            code: "unsupported_phrase",
            message: "This phrase is not in the dictionary yet.",
            retryable: false
        )))
        client.finish()
        #expect(await waitUntil {
            if case .failed = model.state { return true }
            return false
        })
        await model.lookupTask?.value
        #expect(logs.lines.isEmpty)
        #expect(model.timeToFirstUsefulNanos == nil)
    }

    // MARK: - Completion hook (GH-293)

    /// A completed lookup reports `onCompleted` exactly once, with the
    /// submitted phrase unchanged and the completed card. A failed lookup,
    /// a superseded lookup, a cancelled lookup, and `applyCorrection`
    /// report nothing.
    @Test func reportsOnlyACompletedLookup() async throws {
        let client = GatedLookupClient()
        let completions = CompletionLog()
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in },
                                    onCompleted: { phrase, card in
                                        completions.append(phrase, card)
                                    })

        // A completed lookup: reported exactly once, the phrase exactly
        // as submitted (whitespace included), with the completed card.
        let complete = makeComplete()
        model.submit(phrase: "  делать из мухи слона  ")
        #expect(await waitForStream(client))
        client.yield(.complete(complete))
        client.finish()
        #expect(await waitUntil { model.state == .complete(complete) })
        await model.lookupTask?.value
        #expect(completions.count == 1)
        #expect(completions.entries[0].phrase == "  делать из мухи слона  ")
        #expect(completions.entries[0].card == complete.card)

        // A failed lookup reports nothing.
        model.submit(phrase: "копаться в грязном белье")
        #expect(await waitForStream(client, count: 2))
        client.fail(PhraseMatchClientError.timeout, toStream: 1)
        #expect(await waitUntil {
            if case .failed(let failure) = model.state {
                return failure.code == "timeout"
            }
            return false
        })
        await model.lookupTask?.value
        #expect(completions.count == 1)

        // A superseded lookup reports nothing: a later submit retires its
        // identity, and its late `complete` is dropped like any other
        // repaint.
        model.submit(phrase: "первое")
        #expect(await waitForStream(client, count: 3))
        model.submit(phrase: "второе")
        #expect(await waitForStream(client, count: 4))
        client.yield(.complete(makeComplete(id: UUID(), sourcePhrase: "первое")),
                     toStream: 2)
        client.finish(toStream: 2)
        // Give the superseded consumer the chance to drop the event.
        try? await Task.sleep(nanoseconds: 50_000_000)
        #expect(completions.count == 1)

        // A cancelled lookup reports nothing: dismissal retires its
        // identity too, so a late `complete` cannot report.
        model.submit(phrase: "третье")
        #expect(await waitForStream(client, count: 5))
        model.cancel()
        client.yield(.complete(makeComplete(id: UUID(), sourcePhrase: "третье")),
                     toStream: 4)
        client.finish(toStream: 4)
        try? await Task.sleep(nanoseconds: 50_000_000)
        #expect(completions.count == 1)

        // The next completed lookup reports once more; `applyCorrection`
        // then replaces the displayed card without a new report.
        model.submit(phrase: "четвертое")
        #expect(await waitForStream(client, count: 6))
        let corrected = makeComplete(id: UUID(), sourcePhrase: "четвертое")
        client.yield(.complete(corrected), toStream: 5)
        client.finish(toStream: 5)
        #expect(await waitUntil { model.state == .complete(corrected) })
        await model.lookupTask?.value
        #expect(completions.count == 2)
        #expect(completions.entries[1].phrase == "четвертое")
        #expect(completions.entries[1].card == corrected.card)

        model.applyCorrection(corrected.card)
        #expect(completions.count == 2)
    }

    @Test func failedLookupReportsItsOutcomeOnce() async throws {
        let client = GatedLookupClient()
        var failures: [(String, String)] = []
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in },
                                    onFailed: { phrase, outcome in failures.append((phrase, outcome)) })
        model.submit(phrase: "делать из мухи слона")
        #expect(await waitForStream(client))
        client.yield(.lookupError(ErrorEnvelope(code: "provider_timeout",
                                                 message: "slow", retryable: true)))
        client.finish()
        #expect(await waitUntil { failures.count == 1 })
        await model.lookupTask?.value
        #expect(failures.count == 1)
        #expect(failures[0].0 == "делать из мухи слона")
        #expect(failures[0].1 == "provider_timeout")
        // Blank input reports nothing.
        model.submit(phrase: "  ")
        try? await Task.sleep(nanoseconds: 20_000_000)
        #expect(failures.count == 1)
    }

    @Test func supersededLookupReportsNoFailure() async throws {
        let client = GatedLookupClient()
        var failures: [(String, String)] = []
        let model = LookupViewModel(client: client, clockNanos: { 0 },
                                    emitLog: { _ in },
                                    onFailed: { phrase, outcome in failures.append((phrase, outcome)) })
        model.submit(phrase: "первое")
        #expect(await waitForStream(client))
        model.submit(phrase: "второе")
        #expect(await waitForStream(client, count: 2))
        client.yield(.lookupError(ErrorEnvelope(code: "busy", message: "busy", retryable: true)),
                     toStream: 0)
        client.finish(toStream: 0)
        try? await Task.sleep(nanoseconds: 50_000_000)
        #expect(failures.isEmpty)
    }
}