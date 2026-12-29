#if DEBUG
import Foundation
import Testing
@testable import PhraseMatch
@testable import PhraseMatchCore

// MARK: - The suite

/// The offline half of the shared lookup vectors over the real components
/// (GH-73): a known-offline submission, the transport's own offline verdict, and
/// a relaunch that reads the device's own copy back through a reopened store —
/// all of it against the Debug fixture transport installed with the offline
/// override, so every request that *should* fail as offline really does fail as
/// one, and every request that should never be made provably is not.
///
/// The suite runs serialized: the installed fixture and its trace are process
/// state, for the reason `FixtureURLProtocolTests` states.
@MainActor
@Suite("OfflineIntegration", .serialized)
struct OfflineIntegrationTests: FixtureTestSupport {

    // MARK: The offline vectors, known-offline

    /// The `offline-hit` and `offline-miss` vectors: a submission made while the
    /// device is known offline sends nothing at all — the installed offline
    /// fixture's trace stays empty, which is the proof — ends at the vectors'
    /// failure (`failureCode: null`, retryable) beside the scope's snapshot when
    /// it has one and with no snapshot when it has none, and writes one failure
    /// row beside the seed: the cached card is exactly what the seed left.
    @Test("A known-offline submission ends at the vectors' failure and reaches no transport")
    func knownOfflineSubmissionsEndAtTheVectorsFailure() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated", offline: true)
        defer { FixtureURLProtocol.reset() }

        let published = try generatedFixtureCard()

        // offline-hit: the scope already holds the phrase's snapshot.
        let hitContainer = newScenarioContainer("offline-hit")
        defer { try? FileManager.default.removeItem(at: hitContainer) }
        let hitURL = try DatabaseLocation.databaseURL(containerURL: hitContainer)
        let hitStore = try SQLiteCardStore(databaseURL: hitURL,
                                           backendKey: "https://fixture.invalid")
        try await hitStore.recordCompletion(card: published,
                                            submittedPhrase: "делать из мухи слона",
                                            completedAt: Date(timeIntervalSince1970: 1_700_000_000))

        let hit = try runOfflineSubmission(store: hitStore, phrase: "делать из мухи слона")
        try await waitUntil("the offline hit to fail") { hit.coordinator.state.failure == .offline }
        await settle()
        #expect(hit.log.stateNames == ["submitting", "failed"],
                "the offline hit reported \(hit.log.stateNames)")
        #expect(hit.coordinator.state.failure == .offline,
                "the offline hit reported \(String(describing: hit.coordinator.state.failure))")
        #expect(hit.coordinator.state.failure?.isRetryable == true,
                "the offline failure is not retryable")
        #expect(hit.coordinator.state.cachedCard == published,
                "the offline hit did not show the device's snapshot")
        #expect(FixtureURLProtocol.trace.isEmpty,
                "a known-offline submission reached the transport: \(FixtureURLProtocol.trace)")
        // The failure state is on screen before `recordFailure`'s async task writes
        // its row, so wait for the claimed write before reading the history.
        if let save = hit.coordinator.pendingCompletionSave { await save.value }
        let hitHistory = try await hitStore.deviceHistory()
        #expect(hitHistory.count == 2,
                "the offline hit wrote \(hitHistory.count) history rows, wanted the seed and one failure row")
        #expect(hitHistory.filter { $0.cardID == nil }.count == 1,
                "the offline hit left no failure row beside the seed")
        #expect(hitHistory.first(where: { $0.cardID == nil })?.outcome == "no_response",
                "the offline hit's failure row does not carry no_response")
        #expect(try await hitStore.card(phrase: "делать из мухи слона") == published,
                "the offline run changed the cached card")

        // offline-miss: the scope holds nothing for the phrase.
        let missContainer = newScenarioContainer("offline-miss")
        defer { try? FileManager.default.removeItem(at: missContainer) }
        let missURL = try DatabaseLocation.databaseURL(containerURL: missContainer)
        let missStore = try SQLiteCardStore(databaseURL: missURL,
                                            backendKey: "https://fixture.invalid")

        let miss = try runOfflineSubmission(store: missStore, phrase: "делать из мухи слона")
        try await waitUntil("the offline miss to fail") { miss.coordinator.state.failure == .offline }
        await settle()
        #expect(miss.log.stateNames == ["submitting", "failed"],
                "the offline miss reported \(miss.log.stateNames)")
        #expect(miss.coordinator.state.failure == .offline,
                "the offline miss reported \(String(describing: miss.coordinator.state.failure))")
        #expect(miss.coordinator.state.cachedCard == nil,
                "the offline miss invented a snapshot")
        #expect(FixtureURLProtocol.trace.isEmpty,
                "a known-offline miss reached the transport: \(FixtureURLProtocol.trace)")
        // The failure state is on screen before `recordFailure`'s async task writes
        // its row, so wait for the claimed write before reading the history.
        if let save = miss.coordinator.pendingCompletionSave { await save.value }
        let missHistory = try await missStore.deviceHistory()
        #expect(missHistory.count == 1,
                "the offline miss wrote \(missHistory.count) history rows, wanted one failure row")
        #expect(missHistory.first?.cardID == nil, "the offline miss row opens a card")
        #expect(missHistory.first?.outcome == "no_response",
                "the offline miss row outcome is \(missHistory.first?.outcome ?? "none")")
        #expect(missHistory.first?.phrase == "делать из мухи слона",
                "the offline miss row does not show the submitted phrase")
    }

    // MARK: The offline vectors, transport-decided

    /// The offline verdict the transport itself makes: the device believed it was
    /// reachable when the submission went out, the request failed at the offline
    /// fixture, and the client's typed offline failure — not the stale flag —
    /// decides the screen. The snapshot stays beside the failure, the failure is
    /// retryable, and an explicit retry re-sends the same phrase to the same
    /// offline wall — one more request, and nothing before the tap.
    @Test("The transport's offline failure decides the screen and only a tap replays it")
    func transportOfflineFailureIsAuthoritative() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated", offline: true)
        defer { FixtureURLProtocol.reset() }

        let container = newScenarioContainer("transport-offline")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let store = try SQLiteCardStore(databaseURL: databaseURL,
                                        backendKey: "https://fixture.invalid")
        // A seed the submission reads: an upsert, so the history stays empty and
        // the run's write counts stay the vector's.
        try await store.upsert(cachedSnapshot())

        let log = DeliveryStateLog()
        let coordinator = LookupCoordinator(client: try fixtureClient(), store: store,
                                            isOffline: { false }, emitLog: log.append)
        defer { coordinator.cancel() }

        coordinator.submit(phrase: "делать из мухи слона")
        try await waitUntil("the transport's offline failure") {
            FixtureURLProtocol.trace.contains("fail offline")
        }
        try await waitUntil("the screen's offline failure") {
            coordinator.state.failure == .offline
        }
        try await waitUntil("the cached snapshot beside it") {
            coordinator.state.cachedCard != nil
        }
        await settle()

        #expect(log.stateNames == ["submitting", "failed"],
                "the transport-offline run reported \(log.stateNames)")
        #expect(coordinator.state.failure == .offline,
                "the transport's offline failure was rewritten: \(String(describing: coordinator.state.failure))")
        #expect(coordinator.state.failure?.isRetryable == true,
                "the transport's offline failure is not retryable")
        #expect(coordinator.state.cachedCard == cachedSnapshot(),
                "the offline failure dropped the device's snapshot")
        // The failure state is on screen before `recordFailure`'s async task writes
        // its row, so wait for the claimed write before reading the history.
        if let save = coordinator.pendingCompletionSave { await save.value }
        let history = try await store.deviceHistory()
        #expect(history.count == 1,
                "the offline failure wrote \(history.count) history rows, wanted one failure row")
        #expect(history.first?.cardID == nil, "the offline failure row opens a card")
        #expect(history.first?.outcome == "no_response",
                "the offline failure row outcome is \(history.first?.outcome ?? "none")")
        #expect(history.first?.phrase == "делать из мухи слона",
                "the offline failure row does not show the submitted phrase")

        // Nothing replays by itself; only the explicit retry sends again.
        await settle()
        #expect(FixtureURLProtocol.trace.filter { $0.hasPrefix("request") }.count == 1,
                "the offline failure replayed itself")
        coordinator.retry()
        try await waitUntil("the retry to reach the transport") {
            FixtureURLProtocol.trace.filter { $0.hasPrefix("request") }.count == 2
        }
        try await waitUntil("the retry's offline failure") {
            FixtureURLProtocol.trace.filter { $0.contains("fail offline") }.count == 2
        }
        // The transport's trace runs ahead of the main actor: the retry's failure
        // reaches the screen through the same main-actor hops the first submission
        // took (URLSession → the client's stream → the view model → this
        // coordinator), so wait for that state the way the first half does rather
        // than trust a fixed settle to outlast a loaded run's main actor.
        try await waitUntil("the retry's offline failure to decide the screen") {
            coordinator.state.failure == .offline
        }
        await settle()
        #expect(coordinator.state.failure == .offline,
                "the retry did not fail the same way")
    }

    // MARK: AC3's unit half — the relaunch through a reopened store

    /// What the offline relaunch reads, without a process and without a transport:
    /// one completed lookup and one merged server page, then a second store
    /// instance over the same file — the relaunch — reads the card back by id and
    /// by the phrase as submitted, the single device-history row with the phrase
    /// exactly as typed, and the server rows newest first with their ids as the
    /// wire's exact decimal strings.
    @Test("A relaunch reads the card, the history row and the server page back through a reopened store")
    func relaunchReadsBackThroughAReopenedStore() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        let page = try WireCoding.makeDecoder().decode(
            HistoryPage.self, from: FixtureLoader.data("wire/history-page.json"))

        let container = newScenarioContainer("relaunch")
        defer { try? FileManager.default.removeItem(at: container) }
        let databaseURL = try DatabaseLocation.databaseURL(containerURL: container)
        let backendKey = "https://fixture.invalid"

        // The first process: one completed lookup and one merged server page.
        let published = try generatedFixtureCard()
        let first = try SQLiteCardStore(databaseURL: databaseURL, backendKey: backendKey)
        try await first.recordCompletion(card: published,
                                         submittedPhrase: "делать из мухи слона",
                                         completedAt: Date(timeIntervalSince1970: 1_700_000_000))
        try await first.mergeServerHistory(page)

        // The relaunch: no fixture installed and no client built — a request here
        // would have nowhere to go — and every read comes out of the file.
        FixtureURLProtocol.reset()
        let relaunched = try SQLiteCardStore(databaseURL: databaseURL, backendKey: backendKey)

        #expect(try await relaunched.card(id: published.id) == published,
                "the relaunch cannot read the card back by id")
        #expect(try await relaunched.card(phrase: "делать из мухи слона") == published,
                "the relaunch cannot read the card back by the phrase as submitted")

        let history = try await relaunched.deviceHistory()
        #expect(history.count == 1, "the relaunch holds \(history.count) device-history rows")
        #expect(history.first?.phrase == "делать из мухи слона",
                "the row does not show the phrase as submitted")
        #expect(history.first?.cardID == published.id,
                "the row does not point at the completed card")

        let serverRows = try await relaunched.serverHistory()
        #expect(serverRows.map(\.id) == ["9007199254740997", "9007199254740993"],
                "the relaunch's server rows are not the fixture's page, newest first")
    }

    // MARK: - Helpers

    /// One known-offline submission and everything it left behind.
    @MainActor
    private struct OfflineRun {
        let coordinator: LookupCoordinator
        let log: DeliveryStateLog
    }

    private func runOfflineSubmission(store: SQLiteCardStore, phrase: String) throws -> OfflineRun {
        let log = DeliveryStateLog()
        let coordinator = LookupCoordinator(client: try fixtureClient(), store: store,
                                            isOffline: { true }, emitLog: log.append)
        coordinator.submit(phrase: phrase)
        return OfflineRun(coordinator: coordinator, log: log)
    }
}
#endif