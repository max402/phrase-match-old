import Foundation
@testable import PhraseMatchCore
import Testing

// MARK: - Gated fake client

/// A `HistoryClient` whose responses are controlled call by call: each
/// `fetchHistory`/`fetchCard` call registers its continuation, and the test
/// decides which page or card — or which failure — each call receives, and
/// when. This is the gate that makes pagination, selection supersession,
/// and the retry paths deterministic.
///
/// Every `fetchHistory` arrival is also *published* to the reservations
/// registered by `waitForHistoryCall`, inside the same lock region that
/// records the arguments and indexes the response continuation, so an
/// observed arrival never overstates what the test may read or release.
private final class GatedHistoryClient: HistoryClient, @unchecked Sendable {
    private let lock = NSLock()
    private var historyContinuations: [CheckedContinuation<HistoryPage, any Error>] = []
    private var cardContinuations: [CheckedContinuation<FetchedCard, any Error>] = []
    private var recordedHistoryCalls: [(limit: Int?, before: String?)] = []
    private var recordedCardCalls: [UUID] = []

    /// Parked waits for a history call, keyed by reservation token.
    fileprivate var historyWaiters: [UInt64: HistoryWaiter] = [:]
    fileprivate var nextHistoryWaiterToken: UInt64 = 0

    func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        try await withCheckedThrowingContinuation { continuation in
            self.lock.lock()
            self.recordedHistoryCalls.append((limit, before))
            self.historyContinuations.append(continuation)
            // Publish only now, with the arguments recorded and this call's
            // response continuation indexed: a test that observes the
            // arrival can read the arguments *and* release the response.
            var arrivals: [HistoryWaiter] = []
            for (token, waiter) in Array(self.historyWaiters)
            where waiter.target <= self.recordedHistoryCalls.count {
                self.historyWaiters[token] = nil
                arrivals.append(waiter)
            }
            self.lock.unlock()
            for waiter in arrivals {
                // Arrival won the wait: retire that waiter's guard too.
                waiter.guardTask.cancel()
                waiter.continuation.resume()
            }
        }
    }

    func fetchCard(id: UUID) async throws -> FetchedCard {
        try await withCheckedThrowingContinuation { continuation in
            self.lock.lock()
            self.recordedCardCalls.append(id)
            self.cardContinuations.append(continuation)
            self.lock.unlock()
        }
    }

    /// The `(limit, before)` arguments of every `fetchHistory` call, in
    /// call order.
    var historyCalls: [(limit: Int?, before: String?)] {
        lock.lock(); defer { lock.unlock() }
        return recordedHistoryCalls
    }

    /// The card IDs every `fetchCard` call requested, in call order.
    var cardCalls: [UUID] {
        lock.lock(); defer { lock.unlock() }
        return recordedCardCalls
    }

    var historyCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return recordedHistoryCalls.count
    }

    var cardCallCount: Int {
        lock.lock(); defer { lock.unlock() }
        return recordedCardCalls.count
    }

    /// The absolute call index stays stable: continuations are never
    /// removed, and a resumed index is skipped rather than resumed twice.
    private var resumedHistory: Set<Int> = []
    private var resumedCards: Set<Int> = []

    func completeHistory(_ page: HistoryPage, call index: Int = 0) {
        if let continuation = takeHistory(at: index) {
            continuation.resume(returning: page)
        }
    }

    func failHistory(_ error: any Error, call index: Int = 0) {
        if let continuation = takeHistory(at: index) {
            continuation.resume(throwing: error)
        }
    }

    func completeCard(_ card: FetchedCard, call index: Int = 0) {
        if let continuation = takeCard(at: index) {
            continuation.resume(returning: card)
        }
    }

    func failCard(_ error: any Error, call index: Int = 0) {
        if let continuation = takeCard(at: index) {
            continuation.resume(throwing: error)
        }
    }

    private func takeHistory(
        at index: Int
    ) -> CheckedContinuation<HistoryPage, any Error>? {
        lock.lock(); defer { lock.unlock() }
        guard historyContinuations.indices.contains(index),
              !resumedHistory.contains(index)
        else { return nil }
        resumedHistory.insert(index)
        return historyContinuations[index]
    }

    private func takeCard(
        at index: Int
    ) -> CheckedContinuation<FetchedCard, any Error>? {
        lock.lock(); defer { lock.unlock() }
        guard cardContinuations.indices.contains(index),
              !resumedCards.contains(index)
        else { return nil }
        resumedCards.insert(index)
        return cardContinuations[index]
    }
}

// MARK: - Arrival reservations

/// One parked wait for a history call, held by the fake until the awaited
/// calls arrive, the wait's own guard expires, or the waiter is cancelled.
///
/// The guard task travels with the reservation: whoever removes the reservation
/// from under the lock cancels the guard with it, so a retired wait never
/// leaves its guard running to fail a later reservation.
private struct HistoryWaiter {
    let target: Int
    let continuation: CheckedContinuation<Void, any Error>
    let guardTask: Task<Void, Never>
}

/// The failure guard's error: the request a test was waiting for never
/// reached the fake. Named and worded so a CI log names the request rather
/// than reporting a bare timeout.
private struct MissingHistoryCall: Error, CustomStringConvertible {
    let target: Int
    let seen: Int
    let waited: Duration

    var description: String {
        "the fake recorded \(seen) fetchHistory call(s) within \(waited); expected \(target)"
    }
}

extension GatedHistoryClient {
    /// Wait until this fake has recorded `count` `fetchHistory` calls.
    ///
    /// The notification is explicit and the wait is bounded:
    /// - A call that reached the fake *before* the wait started is observed
    ///   on entry, and a wait that parked first is published by the arrival,
    ///   so either order works.
    /// - A call that never arrives fails with `MissingHistoryCall` after
    ///   `timeout`, from a guard task of its own; the wait is never
    ///   open-ended.
    /// - Whichever event reaches the reservation first — arrival, guard, or
    ///   cancellation — removes it under the lock and resumes it, so a
    ///   reservation publishes at most once and a retired reservation can
    ///   never be published late. Arrival and cancellation cancel the
    ///   guard task along with the reservation, so a finished wait never
    ///   leaves its guard running.
    ///
    /// The guard starts in the same locked region that inserts the
    /// reservation, so its deadline can only be examined after the wait is
    /// findable: a guard that expires while the runner is busy cannot miss a
    /// waiter that registers moments later and then leave it parked with no
    /// guard left to wake it.
    ///
    /// The waiter parks on a continuation the fake resumes from the
    /// request's own task, so observing an arrival costs no main-actor time.
    /// The five-second poll this replaces spent its deadline waiting for
    /// main-actor turns behind the run's other main-actor suites (GH-183):
    /// its deadline measured the run's contention, not the refresh.
    fileprivate func waitForHistoryCalls(reaching count: Int,
                                         within timeout: Duration) async throws {
        // Reserve the place before checking the count, so a call that
        // arrives between the check and the parking still publishes to us.
        let token = reserveHistoryWaiter()
        return try await withTaskCancellationHandler {
            try await awaitHistoryWaiter(token, target: count, within: timeout)
        } onCancel: { [weak self] in
            self?.cancelHistoryWaiter(token)
        }
    }

    /// Take the next reservation token.
    private func reserveHistoryWaiter() -> UInt64 {
        lock.lock(); defer { lock.unlock() }
        let token = nextHistoryWaiterToken
        nextHistoryWaiterToken += 1
        return token
    }

    /// Park the reservation for `token` together with its guard, or take it
    /// immediately when the awaited calls are already recorded (or the waiter
    /// is already cancelled). The guard task is created while the lock is
    /// still held, so the guard cannot reach its deadline — and therefore
    /// cannot look for this reservation — before the registration is visible
    /// to it. A cancellation that lands between the check and the parking is
    /// caught by the handler; the rare one that lands after the handler has
    /// looked and before the insertion still has its own guard to bound it.
    private func awaitHistoryWaiter(_ token: UInt64,
                                    target: Int,
                                    within timeout: Duration) async throws {
        try await withCheckedThrowingContinuation {
            (continuation: CheckedContinuation<Void, any Error>) in
            lock.lock()
            if recordedHistoryCalls.count >= target {
                lock.unlock()
                continuation.resume()
            } else if Task.isCancelled {
                lock.unlock()
                continuation.resume(throwing: CancellationError())
            } else {
                let guardTask = Task { [weak self] in
                    // A thrown sleep means the wait already ended; nothing to fail.
                    do { try await Task.sleep(for: timeout) } catch { return }
                    self?.timeOutHistoryWaiter(token, target: target, waited: timeout)
                }
                historyWaiters[token] = HistoryWaiter(target: target,
                                                      continuation: continuation,
                                                      guardTask: guardTask)
                lock.unlock()
            }
        }
    }

    /// Fail the reservation for `token` because its calls never arrived. A
    /// no-op when the arrival or a cancellation already published it.
    private func timeOutHistoryWaiter(_ token: UInt64, target: Int, waited: Duration) {
        lock.lock()
        let waiter = historyWaiters.removeValue(forKey: token)
        let seen = recordedHistoryCalls.count
        lock.unlock()
        waiter?.continuation.resume(
            throwing: MissingHistoryCall(target: target, seen: seen, waited: waited))
    }

    /// Retire the reservation for `token` because the waiting task was
    /// cancelled, cancelling its guard with it. A no-op when something
    /// already published it.
    private func cancelHistoryWaiter(_ token: UInt64) {
        lock.lock()
        let waiter = historyWaiters.removeValue(forKey: token)
        lock.unlock()
        waiter?.guardTask.cancel()
        waiter?.continuation.resume(throwing: CancellationError())
    }
}

// MARK: - Fixture helpers

private let epoch: Date = Date(timeIntervalSince1970: 1_765_446_300)

private func makeItem(id: String,
                      cardID: UUID,
                      phrase: String,
                      secondsAfterEpoch: TimeInterval = 0) -> HistoryItem {
    HistoryItem(id: id,
                cardId: cardID,
                phrase: phrase,
                sourceLanguage: "ru",
                lookedUpAt: epoch.addingTimeInterval(secondsAfterEpoch))
}

private func makePage(items: [HistoryItem], nextBefore: String?) -> HistoryPage {
    HistoryPage(items: items, nextBefore: nextBefore)
}

private func makeCard(id: UUID, revision: Int) -> FetchedCard {
    FetchedCard(
        card: CardEnvelope(
            id: id,
            revision: revision,
            updatedAt: epoch.addingTimeInterval(60),
            provenance: CardProvenance(origin: .generated,
                                       provider: "fake",
                                       model: "fake-deterministic",
                                       promptVersion: "poc-1"),
            content: CardContent(
                source: CardSource(phrase: "делать из мухи слона", language: "ru"),
                meaning: "To blow up a trivial matter into a big issue.",
                targets: [
                    CardTarget(language: "de",
                               variants: [CardVariant(phrase: "aus einer Mücke einen Elefanten machen",
                                                      register: "idiomatic",
                                                      closenessNote: "Closest counterpart.",
                                                      example: "Ein Beispiel.")],
                               warnings: []),
                    CardTarget(language: "en",
                               variants: [CardVariant(phrase: "to make a mountain out of a molehill",
                                                      register: "idiomatic",
                                                      closenessNote: "Standard equivalent.",
                                                      example: "An example.")],
                               warnings: []),
                ],
                usageNotes: [],
                origin: CardOrigin(status: "imagery", note: "Shared tall-tale imagery.")
            )
        ),
        etag: "\"\(revision)\""
    )
}

// MARK: - Test support

/// Poll `condition` on the main actor until it holds or the timeout
/// expires. The view model's tasks are main-actor isolated too, so
/// suspending here lets them process the gated responses.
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

/// The bound on waiting for a request to reach the fake.
///
/// Not a polling interval — the wait is published by the fake itself — so it
/// only bounds a request that never arrives. It stays generous on purpose:
/// the scheduled request needs one main-actor turn to reach the client, and
/// the test process shares that single thread with the AppKit panel and
/// hotkey suites, whose synchronous waits can hold it for seconds (GH-183).
private let historyCallTimeout: Duration = .seconds(30)

/// Wait until `client` has recorded `count` `fetchHistory` calls, throwing
/// `MissingHistoryCall` when a call never arrives.
///
/// Deliberately not main-actor isolated: the wait suspends off the main
/// actor, so it neither needs main-actor time nor spends it. A caller that
/// has passed this wait knows the call's arguments are recorded and its
/// response continuation is indexed, and may release that response.
private func waitForHistoryCall(_ client: GatedHistoryClient,
                                count: Int,
                                timeout: Duration = historyCallTimeout) async throws {
    try await client.waitForHistoryCalls(reaching: count, within: timeout)
}

@MainActor
private func waitForCardCall(_ client: GatedHistoryClient, count: Int) async -> Bool {
    await waitUntil { client.cardCallCount >= count }
}

// MARK: - Tests

private let cardIDA = UUID(uuidString: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")!
private let cardIDB = UUID(uuidString: "8c1e5f0a-9b73-4d6e-a2f4-1d5b6e7c8a90")!

@Suite(.serialized) @MainActor
struct HistoryViewModelTests {

    // MARK: First page and pagination

    /// Reopening the history refreshes the first page: the rows arrive in
    /// the server's order — newest first, repeats included (plan §3: every
    /// successful submission creates one entry) — and `hasMore` mirrors
    /// `nextBefore != null`.
    @Test func refreshLoadsFirstPageInServerOrderIncludingRepeats() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        // Reopening: `refresh()` sets the loading state synchronously, so it
        // is observable before the fake has released any page, and the
        // request it scheduled must be recorded — with its response
        // continuation registered — before this test releases that response.
        model.refresh()
        #expect(model.listState.isLoading)
        try await waitForHistoryCall(client, count: 1)

        // The first page carries no cursor; the limit stays at the
        // contract default.
        let firstCall = try #require(client.historyCalls.first)
        #expect(firstCall.before == nil)
        #expect(firstCall.limit == nil)

        // Two submissions of the *same* card (a repeat lookup) plus an
        // older one, exactly as the server ordered them.
        let page = makePage(items: [
            makeItem(id: "42", cardID: cardIDA, phrase: "делать из мухи слона",
                     secondsAfterEpoch: 300),
            makeItem(id: "41", cardID: cardIDA, phrase: "делать из мухи слона",
                     secondsAfterEpoch: 200),
            makeItem(id: "40", cardID: cardIDB, phrase: "закручивание гаек",
                     secondsAfterEpoch: 100),
        ], nextBefore: "40")
        client.completeHistory(page)
        await model.runningListTask?.value

        // Server order preserved — newest first, the repeat kept because a
        // repeat lookup is its own entry — and `hasMore` mirrors the
        // non-null `nextBefore`.
        #expect(!model.listState.isLoading)
        #expect(model.listState.items == page.items)
        #expect(model.listState.hasMore)
        #expect(model.listState.failure == nil)

        // `hasMore` is only useful if the cursor behind it survives: the
        // next request must carry `40` exactly.
        model.loadMore()
        try await waitForHistoryCall(client, count: 2)
        let secondCall = try #require(client.historyCalls.last)
        #expect(secondCall.before == "40")
        #expect(model.listState.isLoadingMore)

        // Drain that request: a null `nextBefore` ends the history, and the
        // page appends behind the first page's rows in server order.
        client.completeHistory(makePage(items: [
            makeItem(id: "39", cardID: cardIDB, phrase: "ахов"),
        ], nextBefore: nil), call: 1)
        await model.runningListTask?.value
        #expect(model.listState.items.map(\.id) == ["42", "41", "40", "39"])
        #expect(!model.listState.hasMore)
        #expect(model.listState.failure == nil)
    }

    /// Load more pages with the decimal-string `nextBefore` cursor
    /// (architect notes, T-011 review: server order preserved, bigint
    /// precision kept), appends in that order, and stops on null: a further
    /// load-more issues no request. The cursor is above 2^53
    /// (review round 1, nice-to-have): a pipeline that ever round-trips it
    /// through a `Double` or `Int64`-via-double would lose precision, so
    /// the re-requested cursor must be the exact decimal string.
    @Test func loadMoreUsesNextBeforeCursorAndStopsOnNull() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        // 2^53 + 1: the first integer a double cannot represent exactly.
        let cursorAboveDoublePrecision = "9007199254740993"
        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        client.completeHistory(makePage(items: [
            makeItem(id: "62", cardID: cardIDA, phrase: "первая"),
            makeItem(id: "61", cardID: cardIDB, phrase: "вторая"),
        ], nextBefore: cursorAboveDoublePrecision))
        #expect(await waitUntil { model.listState.items.count == 2 })

        model.loadMore()
        try await waitForHistoryCall(client, count: 2)
        let secondCall = try #require(client.historyCalls.last)
        // The exact decimal string, not a precision-lost re-encoding
        // (2^53 + 1 would collapse to 2^53 as a double).
        #expect(secondCall.before == "9007199254740993")
        #expect(model.listState.isLoadingMore)
        #expect(model.listState.items.count == 2)

        let page2 = makePage(items: [
            makeItem(id: "60", cardID: cardIDA, phrase: "третья"),
            makeItem(id: "59", cardID: cardIDB, phrase: "четвёртая"),
        ], nextBefore: nil)
        client.completeHistory(page2, call: 1)
        #expect(await waitUntil { !model.listState.isLoadingMore })
        await model.runningListTask?.value

        // Server order preserved across the page boundary; the end of
        // history is `nextBefore: null`.
        #expect(model.listState.items.map(\.id) == ["62", "61", "60", "59"])
        #expect(!model.listState.hasMore)
        #expect(model.listState.failure == nil)

        // A load-more at the end of history is a no-op: no further request.
        model.loadMore()
        try? await Task.sleep(nanoseconds: 50_000_000)
        #expect(client.historyCallCount == 2)
    }

    /// Load more is ignored while a first page or another page is in
    /// flight, so a double tap cannot race two requests.
    @Test func loadMoreIsIgnoredWhileAListOperationIsInFlight() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        // While the first page is in flight there is no cursor yet.
        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        model.loadMore()
        try? await Task.sleep(nanoseconds: 20_000_000)
        #expect(client.historyCallCount == 1)

        client.completeHistory(makePage(items: [
            makeItem(id: "10", cardID: cardIDA, phrase: "первая"),
        ], nextBefore: "10"))
        #expect(await waitUntil { model.listState.items.count == 1 })

        // While the next page is in flight, a second load-more is ignored.
        model.loadMore()
        try await waitForHistoryCall(client, count: 2)
        model.loadMore()
        try? await Task.sleep(nanoseconds: 20_000_000)
        #expect(client.historyCallCount == 2)

        client.completeHistory(makePage(items: [], nextBefore: nil), call: 1)
        #expect(await waitUntil { !model.listState.isLoadingMore })
        await model.runningListTask?.value
        #expect(model.listState.items.map(\.id) == ["10"])
        #expect(!model.listState.hasMore)
    }

    /// Reopening the history replaces the rows with the fresh first page
    /// instead of appending to what a previous visit loaded.
    @Test func refreshReplacesRowsOnReopen() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        client.completeHistory(makePage(items: [
            makeItem(id: "30", cardID: cardIDA, phrase: "старая"),
        ], nextBefore: "30"))
        #expect(await waitUntil { model.listState.items.count == 1 })

        // The user completes a new lookup elsewhere, then reopens: the
        // refresh supersedes the stale list.
        model.refresh()
        try await waitForHistoryCall(client, count: 2)
        let secondCall = try #require(client.historyCalls.last)
        #expect(secondCall.before == nil)
        client.completeHistory(makePage(items: [
            makeItem(id: "31", cardID: cardIDB, phrase: "новая"),
            makeItem(id: "30", cardID: cardIDA, phrase: "старая"),
        ], nextBefore: nil), call: 1)
        #expect(await waitUntil { model.listState.items.count == 2 })
        await model.runningListTask?.value
        #expect(model.listState.items.map(\.id) == ["31", "30"])
    }

    /// An in-flight load-more superseded by a refresh cannot repaint: its
    /// page arrives after the newer first page and is dropped.
    @Test func supersededLoadMoreCannotRepaintRefreshedPage() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        client.completeHistory(makePage(items: [
            makeItem(id: "20", cardID: cardIDA, phrase: "первая"),
        ], nextBefore: "20"))
        #expect(await waitUntil { model.listState.items.count == 1 })

        model.loadMore()
        try await waitForHistoryCall(client, count: 2)
        let supersededTask = model.runningListTask

        // The user reopens before the page lands.
        model.refresh()
        try await waitForHistoryCall(client, count: 3)

        // The superseded load-more's page arrives late…
        client.completeHistory(makePage(items: [
            makeItem(id: "19", cardID: cardIDB, phrase: "поздняя"),
        ], nextBefore: nil), call: 1)
        await supersededTask?.value
        #expect(model.listState.items.map(\.id) == ["20"])
        #expect(model.listState.isLoading)

        // …and the fresh page replaces the list.
        client.completeHistory(makePage(items: [
            makeItem(id: "21", cardID: cardIDB, phrase: "свежая"),
        ], nextBefore: nil), call: 2)
        #expect(await waitUntil { !model.listState.isLoading })
        await model.runningListTask?.value
        #expect(model.listState.items.map(\.id) == ["21"])
    }

    // MARK: Empty and failed states

    /// Empty history is a distinct, usable state: no rows, no cursor, no
    /// failure — and Load more has nothing to page.
    @Test func emptyHistoryIsDistinguishableFromFailure() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        client.completeHistory(makePage(items: [], nextBefore: nil))
        #expect(await waitUntil { !model.listState.isLoading })
        await model.runningListTask?.value

        #expect(model.listState.items.isEmpty)
        #expect(!model.listState.hasMore)
        #expect(model.listState.failure == nil)

        model.loadMore()
        try? await Task.sleep(nanoseconds: 20_000_000)
        #expect(client.historyCallCount == 1)
    }

    /// A failed first page shows the typed failure (the contract envelope
    /// survives); `retry()` refreshes the first page again and the rows
    /// load normally.
    @Test func failedFirstPageShowsFailureAndRetryRefreshes() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        client.failHistory(PhraseMatchClientError.http(
            status: 503,
            error: ErrorEnvelope(code: "storage_failure",
                                 message: "The storage is busy.",
                                 retryable: true)
        ))
        #expect(await waitUntil { model.listState.failure != nil })
        await model.runningListTask?.value

        let failure = try #require(model.listState.failure)
        #expect(failure.code == "storage_failure")
        #expect(failure.retryable)
        #expect(model.listState.items.isEmpty)

        // Retry re-requests the *first* page (no cursor yet).
        model.retry()
        try await waitForHistoryCall(client, count: 2)
        let retryCall = try #require(client.historyCalls.last)
        #expect(retryCall.before == nil)
        client.completeHistory(makePage(items: [
            makeItem(id: "15", cardID: cardIDA, phrase: "первая"),
        ], nextBefore: nil), call: 1)
        #expect(await waitUntil { model.listState.failure == nil })
        await model.runningListTask?.value
        #expect(model.listState.items.map(\.id) == ["15"])
    }

    /// A failed *later* page keeps the loaded rows and the failure is
    /// shown over them; retrying re-requests the same cursor and does not
    /// duplicate rows — even when the retried page repeats an ID.
    @Test func failedPageKeepsRowsAndRetryDoesNotDuplicate() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        client.completeHistory(makePage(items: [
            makeItem(id: "52", cardID: cardIDA, phrase: "первая"),
            makeItem(id: "51", cardID: cardIDB, phrase: "вторая"),
        ], nextBefore: "51"))
        #expect(await waitUntil { model.listState.items.count == 2 })

        model.loadMore()
        try await waitForHistoryCall(client, count: 2)
        client.failHistory(PhraseMatchClientError.timeout, call: 1)
        #expect(await waitUntil { model.listState.failure != nil })
        await model.runningListTask?.value

        // The rows survive the failed page; the failure is retryable and
        // the cursor is intact.
        #expect(model.listState.items.map(\.id) == ["52", "51"])
        let failure = try #require(model.listState.failure)
        #expect(failure.code == "timeout")
        #expect(failure.retryable)
        #expect(model.listState.hasMore)

        // Retry re-requests the same exclusive cursor.
        model.retry()
        try await waitForHistoryCall(client, count: 3)
        let retryCall = try #require(client.historyCalls.last)
        #expect(retryCall.before == "51")

        // The retried page repeats one ID (a defensive-dedupe check): the
        // list must not show it twice.
        client.completeHistory(makePage(items: [
            makeItem(id: "51", cardID: cardIDB, phrase: "вторая"),
            makeItem(id: "50", cardID: cardIDA, phrase: "третья"),
        ], nextBefore: nil), call: 2)
        #expect(await waitUntil { model.listState.failure == nil })
        await model.runningListTask?.value
        #expect(model.listState.items.map(\.id) == ["52", "51", "50"])
    }

    /// A transport failure on the first page becomes an understandable,
    /// retryable failure rather than a raw error string.
    @Test func transportFailureIsMappedToRetryableFailure() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        client.failHistory(PhraseMatchClientError.transport("boom"))
        #expect(await waitUntil { model.listState.failure != nil })
        await model.runningListTask?.value

        let failure = try #require(model.listState.failure)
        #expect(failure.code == "transport")
        #expect(failure.retryable)
    }

    /// The two network conditions the typed client names for mobile (ticket
    /// #62) reach the list and the card selection with their own retryable
    /// codes: an offline device is told to reconnect, a backend whose address
    /// does not answer is told to check the address.
    @Test func offlineAndUnreachableFailuresAreRetryable() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        client.failHistory(PhraseMatchClientError.offline)
        #expect(await waitUntil { model.listState.failure != nil })
        await model.runningListTask?.value
        let listFailure = try #require(model.listState.failure)
        #expect(listFailure == LookupFailure(
            code: "offline",
            message: "You appear to be offline. Reconnect, then try again.",
            retryable: true
        ))

        // The other condition reaches the selection half.
        model.select(cardID: cardIDA)
        #expect(await waitForCardCall(client, count: 1))
        client.failCard(PhraseMatchClientError.unreachable)
        let cardFailure = LookupFailure(
            code: "unreachable",
            message: "Could not find the PhraseMatch backend at its address. "
                + "Check the address, then try again.",
            retryable: true
        )
        #expect(await waitUntil {
            if case .failed(let id, let failure) = model.cardState {
                return id == cardIDA && failure == cardFailure
            }
            return false
        })
        await model.runningCardTask?.value
        #expect(cardFailure.retryable)
    }

    // MARK: Selection

    /// Selecting an item fetches its card *by ID* and shows the current
    /// revision the server returns.
    @Test func selectingFetchesCardByIDAndShowsCurrentRevision() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.select(cardID: cardIDA)
        #expect(model.cardState == .loading(cardIDA))
        #expect(await waitForCardCall(client, count: 1))
        #expect(client.cardCalls == [cardIDA])

        // The card is at revision 3 — the current revision, not whatever
        // the history row was created against.
        client.completeCard(makeCard(id: cardIDA, revision: 3))
        #expect(await waitUntil {
            if case .loaded(let id, let card) = model.cardState {
                return id == cardIDA && card.revision == 3
            }
            return false
        })
        await model.runningCardTask?.value
    }

    /// A stale selection's *failure* cannot overwrite a newer selection
    /// that is still loading.
    @Test func staleSelectionFailureCannotOverwriteNewerLoading() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.select(cardID: cardIDA)
        #expect(await waitForCardCall(client, count: 1))
        let staleTask = model.runningCardTask

        model.select(cardID: cardIDB)
        #expect(await waitForCardCall(client, count: 2))
        #expect(model.cardState == .loading(cardIDB))

        // The slow first selection fails after the newer one took over.
        client.failCard(PhraseMatchClientError.timeout, call: 0)
        await staleTask?.value
        #expect(model.cardState == .loading(cardIDB))

        // The newer selection completes normally.
        client.completeCard(makeCard(id: cardIDB, revision: 1), call: 1)
        #expect(await waitUntil {
            if case .loaded(let id, _) = model.cardState { return id == cardIDB }
            return false
        })
        await model.runningCardTask?.value
    }

    /// A stale selection's *success* cannot overwrite a newer selection's
    /// loaded card: the more recent selection wins even when the older
    /// fetch lands later.
    @Test func staleSelectionSuccessCannotOverwriteNewerLoaded() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.select(cardID: cardIDA)
        #expect(await waitForCardCall(client, count: 1))
        let staleTask = model.runningCardTask

        model.select(cardID: cardIDB)
        #expect(await waitForCardCall(client, count: 2))

        client.completeCard(makeCard(id: cardIDB, revision: 7), call: 1)
        #expect(await waitUntil {
            if case .loaded(let id, _) = model.cardState { return id == cardIDB }
            return false
        })

        // The older selection's card lands last and must be dropped.
        client.completeCard(makeCard(id: cardIDA, revision: 2), call: 0)
        await staleTask?.value
        try? await Task.sleep(nanoseconds: 50_000_000)
        #expect(model.cardState == .loaded(cardID: cardIDB,
                                         card: makeCard(id: cardIDB, revision: 7).card))
    }

    /// A card fetch failure shows a retryable failure for the selected
    /// item; the list state is untouched.
    @Test func cardFailureIsShownForTheSelectedItem() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.select(cardID: cardIDA)
        #expect(await waitForCardCall(client, count: 1))
        client.failCard(PhraseMatchClientError.http(
            status: 404,
            error: ErrorEnvelope(code: "not_found",
                                 message: "No such card.",
                                 retryable: false)
        ))
        #expect(await waitUntil {
            if case .failed(let id, let failure) = model.cardState {
                return id == cardIDA && failure.code == "not_found"
                    && !failure.retryable
            }
            return false
        })
        await model.runningCardTask?.value
        #expect(model.listState.items.isEmpty)
        #expect(model.listState.failure == nil)
    }

    /// `clearSelection` (the card page's back control) cancels the
    /// in-flight fetch and resets to `idle`; its late result cannot
    /// repaint.
    @Test func clearSelectionResetsAndLateResultCannotRepaint() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.select(cardID: cardIDA)
        #expect(await waitForCardCall(client, count: 1))
        let pendingTask = model.runningCardTask

        model.clearSelection()
        #expect(model.cardState == .idle)

        client.completeCard(makeCard(id: cardIDA, revision: 1))
        await pendingTask?.value
        try? await Task.sleep(nanoseconds: 50_000_000)
        #expect(model.cardState == .idle)
    }

    // MARK: Configuration

    /// An invalid backend base URL (nil client) fails every operation
    /// with a configuration error instead of crashing the surface.
    @Test func missingClientFailsWithConfigurationError() async throws {
        let model = HistoryViewModel(client: nil)

        model.refresh()
        #expect(await waitUntil { model.listState.failure != nil })
        await model.runningListTask?.value
        let listFailure = try #require(model.listState.failure)
        #expect(listFailure.code == "not_configured")
        #expect(!listFailure.retryable)

        model.select(cardID: cardIDA)
        #expect(await waitUntil {
            if case .failed = model.cardState { return true }
            return false
        })
        await model.runningCardTask?.value
        guard case .failed(_, let cardFailure) = model.cardState else {
            Issue.record("expected a failed card state, got \(model.cardState)")
            return
        }
        #expect(cardFailure.code == "not_configured")
        #expect(!cardFailure.retryable)
    }

    // MARK: Arrival notifications

    /// The synchronization `waitForHistoryCall` relies on, in the order that
    /// a poll got wrong: a request that reached the fake *before* any wait
    /// started is still observed, and releasing its response resumes exactly
    /// one task.
    @Test func lateWaiterObservesAnAlreadyRecordedCallAndReleasesItOnce() async throws {
        let client = GatedHistoryClient()
        let model = HistoryViewModel(client: client)

        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        // The same call awaited a second time, after it was recorded: an
        // arrival already in place satisfies a waiter on entry rather than
        // requiring it to have been parked when the call landed.
        try await waitForHistoryCall(client, count: 1)

        let page = makePage(items: [
            makeItem(id: "7", cardID: cardIDA, phrase: "одна"),
        ], nextBefore: nil)
        client.completeHistory(page)
        // A second release of the same call index resumes nothing: the fake
        // skips an index it has already resumed, so the continuation's
        // resume-once rule is never violated and the refresh is unaffected.
        client.completeHistory(makePage(items: [], nextBefore: nil))
        await model.runningListTask?.value

        #expect(model.listState.items == page.items)
        #expect(!model.listState.isLoading)
        #expect(model.listState.failure == nil)
    }

    /// A request that never arrives fails the wait with a named error inside
    /// the guard's own bound instead of leaving the test parked, and the
    /// reservation the guard retired does not publish late: the next
    /// request's wait observes the next arrival.
    @Test func missingCallFailsTheWaitAndRetiresItsReservation() async throws {
        let client = GatedHistoryClient()

        do {
            try await waitForHistoryCall(client, count: 1, timeout: .milliseconds(200))
            Issue.record("expected a missing-call failure, got none")
        } catch let failure as MissingHistoryCall {
            #expect(failure.target == 1)
            #expect(failure.seen == 0)
        }

        // The expired reservation is gone: a following request publishes to
        // its own reservation, and its wait passes.
        let model = HistoryViewModel(client: client)
        model.refresh()
        try await waitForHistoryCall(client, count: 1)
        #expect(client.historyCallCount == 1)
        #expect(client.historyCalls.first?.before == nil)

        // Hand the registered call its response and await the refresh, so the
        // task, model and client are all finished before this test returns
        // instead of outliving it with the response still held by the fake.
        let refreshTask = model.runningListTask
        client.completeHistory(makePage(items: [], nextBefore: nil))
        await refreshTask?.value
        #expect(!model.listState.isLoading)
    }

    @Test func failedHistoryPageDecodes() throws {
        let json = Data(#"{"items":[{"id":"9007199254740999","cardId":null,"phrase":"делать из мухи слона","sourceLanguage":null,"lookedUpAt":"2026-12-11T10:07:00.000001Z","outcome":"invalid_request"}],"nextBefore":null}"#.utf8)
        let page = try WireCoding.makeDecoder().decode(HistoryPage.self, from: json)
        #expect(page.items.count == 1)
        #expect(page.items[0].cardId == nil)
        #expect(page.items[0].outcome == "invalid_request")
        #expect(page.items[0].sourceLanguage == nil)

        let mismatched = Data(#"{"items":[{"id":"1","cardId":null,"phrase":"x","sourceLanguage":null,"lookedUpAt":"2026-12-11T10:07:00Z","outcome":"completed"}],"nextBefore":null}"#.utf8)
        #expect(throws: DecodingError.self) {
            try WireCoding.makeDecoder().decode(HistoryPage.self, from: mismatched)
        }
    }
}