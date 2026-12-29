import Foundation
import Testing

@testable import PhraseMatch
@testable import PhraseMatchCore

/// What a backend address normalizes to, what gets refused and why, and what the app does
/// when the answer changes.
///
/// The endpoint rules themselves live in `PhraseMatchCore`'s `ClientConfiguration`; these
/// tests hold the iOS side to them: the key the cache is partitioned by, the mobile policy and
/// deadlines the session is configured with, and the order `AppModel.apply` commits things in —
/// validate and build, persist, swap, retire. Two tests need a physical device's answers on the
/// simulator they run on and inject them, through the same seam
/// `BackendSession.productionConfiguration` leaves open.
///
/// Storage is injected everywhere: each test gets its own container directory and its own
/// defaults suite, so no test reads another's cards or settings and nothing here writes the
/// app's real database or the app's real settings.
@MainActor
// Serialized: two cases share the process-global `RecordingProtocol.requests` tally, so they
// must not interleave with each other.
// `FixtureTestSupport` supplies the bounded `waitUntil`/`settle` the job-route case waits on,
// the same helpers the streaming and offline suites use.
@Suite("BackendSession", .serialized)
struct BackendSessionTests: FixtureTestSupport {
    /// AC6: one backend answered through different valid spellings is one backend. Host case,
    /// an explicit default port and a trailing slash are spelling, not identity (ADR 0001
    /// item 8), so none of them may split a cache or replace a running session.
    @Test("Equivalent spellings normalize to one backend key",
          arguments: [
              "https://PILOT.example.org:443/",
              "https://pilot.example.org",
              "HTTPS://Pilot.Example.ORG",
              "https://pilot.example.org:443",
              "https://pilot.example.org/",
              "https://pilot.example.org///",
          ] as [String])
    func equivalentSpellingsNormalizeToOneRoot(_ spelling: String) throws {
        #expect(try BackendSession.backendKey(for: spelling) == "https://pilot.example.org")
    }

    /// A base path is part of the backend, and its case is part of the path: two deployments
    /// behind one host — a tunnel prefix here, two pilot installations there — must not share
    /// cards or history.
    @Test("Distinct base paths and their case are distinct backends")
    func distinctBasePathsAreDistinctBackends() throws {
        let upperCasePath = try BackendSession.backendKey(for: "https://pilot.example.org/Test/")
        let lowerCasePath = try BackendSession.backendKey(for: "https://pilot.example.org/test")
        let installationA = try BackendSession.backendKey(for: "https://pilot.example.org/pilot-a/")
        let installationB = try BackendSession.backendKey(for: "https://pilot.example.org/pilot-b")

        // A trailing slash goes, the components and their case do not.
        #expect(upperCasePath == "https://pilot.example.org/Test")
        #expect(upperCasePath != lowerCasePath)
        #expect(installationA == "https://pilot.example.org/pilot-a")
        #expect(installationA != installationB)
        #expect(try BackendSession.backendKey(for: "https://PILOT.example.org:443/Tunnel/Sub")
                == "https://pilot.example.org/Tunnel/Sub")
    }

    /// Only the default port of the scheme is spelling. A non-default port is part of the
    /// backend; dropping `:8443` would merge two services running on one host.
    @Test("Only the default port of the scheme is removed")
    func defaultPortsAreRemovedAndOthersAreKept() throws {
        #expect(try BackendSession.backendKey(for: "https://pilot.example.org:443")
                == "https://pilot.example.org")
        #expect(try BackendSession.backendKey(for: "https://pilot.example.org:8443")
                == "https://pilot.example.org:8443")
        #expect(try BackendSession.backendKey(for: "http://127.0.0.1:8080")
                == "http://127.0.0.1:8080")
        #expect(try BackendSession.backendKey(for: "http://127.0.0.1:80")
                == "http://127.0.0.1")
    }

    /// Case normalization reaches a fully qualified host too: the single DNS root dot the core
    /// validator ignores for its checks is kept in the key, so an upper-case spelling and a
    /// lower-case one of the same host still agree.
    @Test("A fully qualified host is accepted and lower-cased")
    func fullyQualifiedHostIsLowerCased() throws {
        let dottedUpper = try BackendSession.backendKey(for: "https://MacStudio.local./")
        let dottedLower = try BackendSession.backendKey(for: "https://macstudio.local.")

        #expect(dottedLower?.hasPrefix("https://macstudio.local") == true)
        #expect(dottedUpper == dottedLower)
    }

    /// Every refusal names its own reason before any networking, which is what lets the
    /// Settings screen tell the user what to type instead instead of refusing silently.
    @Test("A refused address reports the reason it was refused",
          arguments: [
              ("pilot.example.org", ClientConfigurationError.invalidBaseURL("pilot.example.org")),
              ("ftp://pilot.example.org", ClientConfigurationError.schemeNotAllowed("ftp")),
              ("https://exa mple.org", ClientConfigurationError.invalidHost("exa mple.org")),
              ("https://999.1.1.1", ClientConfigurationError.invalidHost("999.1.1.1")),
              ("https://user@pilot.example.org", ClientConfigurationError.credentialsNotAllowed),
              ("https://pilot.example.org?debug=1", ClientConfigurationError.queryNotAllowed),
              ("https://pilot.example.org#top", ClientConfigurationError.fragmentNotAllowed),
              ("https://pilot.example.org:", ClientConfigurationError.invalidPort("")),
              ("https://pilot.example.org:0", ClientConfigurationError.invalidPort("0")),
              ("https://pilot.example.org:99999", ClientConfigurationError.invalidPort("99999")),
          ] as [(String, ClientConfigurationError)])
    func refusedAddressesReportTheirReason(_ refusal: (String, ClientConfigurationError)) {
        #expect(throws: refusal.1) {
            _ = try BackendSession.backendKey(for: refusal.0)
        }
    }

    /// AC5's simulator half, and the reason the Debug default is a loopback address: this run
    /// is a simulator build, so plain http is accepted for the hosts a development backend
    /// really listens on and refused for anything public.
    @Test("The simulator accepts plain http only for local development hosts")
    func simulatorAcceptsHttpOnlyForLocalHosts() throws {
        #expect(try BackendSession.backendKey(for: "http://127.0.0.1:8080")
                == "http://127.0.0.1:8080")
        #expect(try BackendSession.backendKey(for: "http://192.168.1.20:8080")
                == "http://192.168.1.20:8080")
        #expect(try BackendSession.backendKey(for: "http://MacStudio.local:8080")
                == "http://macstudio.local:8080")
        #expect(try BackendSession.backendKey(for: "https://pilot.example.org")
                == "https://pilot.example.org")
        #expect(throws: ClientConfigurationError.hostNotAllowedByPolicy("pilot.example.org")) {
            _ = try BackendSession.backendKey(for: "http://pilot.example.org")
        }
    }

    /// AC5: on a physical device every plain http endpoint is refused, loopback included, and
    /// the refusal happens while the address is being parsed — no request is ever created.
    ///
    /// The device's answer is injected (`isSimulator: false`) because the tests run on the
    /// simulator. Both halves are then checked: through `AppModel.apply`, which must refuse and
    /// change nothing, and against a transport that counts the requests it is asked to perform —
    /// the only way to tell "refused before a request existed" from "refused after one was sent".
    /// The control request at the end is what makes the zero count mean something: it shows the
    /// same transport does count a request when there is one.
    @Test("A physical device refuses plain http before any request is created")
    func physicalDeviceRefusesHttpBeforeAnyRequest() async throws {
        RecordingProtocol.requests = []
        let storage = testStorage("device-http")
        // Start from an unconfigured device rather than this build's simulator default, so the
        // only plain http in the test is the http being refused.
        try SettingsStore(defaults: storage.defaults)
            .save(AppSettings(baseURL: nil, targets: .both))
        let model = AppModel(storage: storage, configuration: Self.deviceConfiguration)

        for endpoint in Self.httpEndpoints {
            #expect(throws: ClientConfigurationError.schemeNotAllowed("http")) {
                try model.apply(AppSettings(baseURL: endpoint, targets: .both))
            }
            #expect(model.session == nil, "\(endpoint) must not have opened a session")
        }
        #expect(model.settings.baseURL == nil, "a refused address must not be persisted")

        // The same endpoints through a counting transport: the validator answers before the client
        // that would own the session is built, so the transport is never asked for anything.
        let transport = URLSession(configuration: Self.recordingConfiguration())
        for endpoint in Self.httpEndpoints {
            #expect(throws: ClientConfigurationError.schemeNotAllowed("http")) {
                _ = try BackendSession.make(rawEndpoint: endpoint,
                                            databaseURL: databaseURL(in: storage),
                                            configuration: Self.deviceConfiguration,
                                            session: transport)
            }
        }
        #expect(RecordingProtocol.requests.isEmpty, "a refused endpoint must not create a request")

        _ = try? await transport.data(from: URL(string: "https://control.example.org")!)
        #expect(RecordingProtocol.requests.count == 1,
                "the control request must reach the recording transport")
    }

    /// AC10: the configuration a session is built from runs 120 seconds for the lookup stream
    /// and 15 for a JSON request, and the client carries those numbers into the session it
    /// builds for itself, so the transport cannot cut the longer operation short.
    @Test("The mobile configuration uses 120 seconds for lookup and 15 for JSON")
    func mobileConfigurationDeadlines() throws {
        let configuration = try BackendSession.productionConfiguration("https://pilot.example.org")
        #expect(configuration.lookupDeadline == 120)
        #expect(configuration.requestDeadline == 15)

        let session = try BackendSession.make(
            rawEndpoint: "https://pilot.example.org",
            databaseURL: databaseURL(in: testStorage("deadlines")))
        #expect(session.client.baseURL.absoluteString == "https://pilot.example.org")
        #expect(session.client.configuredResourceTimeout == 120)
    }

    /// A session's identity is its own: two sessions opened against one backend are
    /// distinguishable even though their keys match, which is what lets a callback name the
    /// session it belongs to (AC8) and what makes "keep the session" a real statement (AC6).
    @Test("Two sessions on one backend have distinct identities")
    func sessionsHaveDistinctIdentities() throws {
        let storage = testStorage("identity")
        let first = try BackendSession.make(rawEndpoint: "https://pilot.example.org",
                                            databaseURL: databaseURL(in: storage))
        let second = try BackendSession.make(rawEndpoint: "https://pilot.example.org",
                                             databaseURL: databaseURL(in: storage))

        #expect(first.backendKey == "https://pilot.example.org")
        #expect(first.backendKey == second.backendKey)
        #expect(first.id != second.id)
    }

    /// Cancelling retires a session once: registered operations run exactly once, a repeated
    /// `cancel` is inert, and a registration made afterwards is cancelled at once instead of
    /// being left running with no right to be seen.
    @Test("Cancellation runs each registered operation once")
    func cancellationIsOnceOnly() throws {
        let storage = testStorage("cancel")
        let session = try BackendSession.make(rawEndpoint: "https://pilot.example.org",
                                              databaseURL: databaseURL(in: storage))
        var ran: [String] = []

        session.registerCancellation { ran.append("lookup") }
        session.registerCancellation { ran.append("history") }
        #expect(!session.isRetired)

        session.cancel()
        session.cancel()
        #expect(ran == ["lookup", "history"])
        #expect(session.isRetired)

        session.registerCancellation { ran.append("late") }
        #expect(ran == ["lookup", "history", "late"])
    }

    /// AC1 (ticket #359): the configured production session runs its lookup as a durable job.
    /// The client under test is the one `BackendSession.make` composes, over the Debug fixture
    /// transport: its lookup performs exactly two requests — the job submit and the job's event
    /// stream — on the job paths, and it reaches `complete` on the job fixture's terminal frame.
    @Test("The configured production session looks up on the job routes")
    func sessionLookupUsesTheJobRoutes() async throws {
        await FixtureTransportLease.acquire()
        defer { FixtureTransportLease.release() }
        try FixtureURLProtocol.install(fixture: "generated")
        defer { FixtureURLProtocol.reset() }

        let storage = testStorage("job-routes")
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [FixtureURLProtocol.self]
        let transport = URLSession(configuration: configuration)
        let session = try BackendSession.make(rawEndpoint: "https://fixture.invalid",
                                              databaseURL: databaseURL(in: storage),
                                              session: transport)
        let eventsPath = jobEventsPath(try fixtureJobID())

        let collector = LookupEventCollector()
        let consumer = Task {
            do {
                for try await event in session.client.lookup(phrase: "делать из мухи слона") {
                    collector.append(event)
                }
            } catch {
                collector.fail(error)
            }
            collector.finish()
        }
        defer { consumer.cancel() }

        // The submit, the events attach, and the frames their position releases at once.
        try await waitUntil("the submit and the frames before the preview") {
            FixtureURLProtocol.trace.count == 6 && collector.all.count == 1
        }
        FixtureURLProtocol.releasePreview()
        FixtureURLProtocol.releaseTerminal()
        try await waitUntil("the terminal event") { collector.isStopped }

        #expect(collector.lastFailure == nil,
                "a released job lookup must end without a failure, got \(String(describing: collector.lastFailure))")
        let delivered = collector.all
        #expect(delivered.count == 3)
        guard case .complete = delivered.last else {
            Issue.record("expected a complete event last, got \(delivered)")
            return
        }

        let requests = FixtureURLProtocol.trace.filter { $0.hasPrefix("request ") }
        #expect(requests.count == 2,
                "the lookup must be exactly the two job requests, got \(requests)")
        #expect(FixtureURLProtocol.trace.prefix(4)
                == [jobSubmitTraceLine, "respond 201",
                    "request GET \(eventsPath)", "respond 200"],
                "the session must submit to the job route and attach to the job's events")
    }

    /// AC3 (ticket #359): two sessions built with `DeviceTokenStore` instances over the same
    /// defaults suite send the same Bearer device token — the installation owns one token, and
    /// the first use of either creates it while the second reads it back. The counting
    /// transport answers 599, so each submit fails as the typed HTTP failure, but the request
    /// with its Bearer header is on record either way.
    @Test("Two sessions on one defaults suite send the same device token")
    func sessionsOnOneSuiteSendTheSameDeviceToken() async throws {
        RecordingProtocol.requests = []
        let storage = testStorage("device-token-sessions")
        let transport = URLSession(configuration: Self.recordingConfiguration())

        // Two stores of their own over the one suite — method references rather than a
        // local closure, because a closure declared in this `@MainActor` context would
        // carry the actor into the client's `@Sendable` provider.
        let firstStore = DeviceTokenStore(
            storage: DefaultsDeviceTokenStorage(defaults: storage.defaults))
        let secondStore = DeviceTokenStore(
            storage: DefaultsDeviceTokenStorage(defaults: storage.defaults))
        let first = try BackendSession.make(rawEndpoint: "https://pilot.example.org",
                                            databaseURL: databaseURL(in: storage),
                                            session: transport,
                                            deviceToken: firstStore.token)
        let second = try BackendSession.make(rawEndpoint: "https://pilot.example.org",
                                             databaseURL: databaseURL(in: storage),
                                             session: transport,
                                             deviceToken: secondStore.token)

        for session in [first, second] {
            do {
                for try await _ in session.client.lookup(phrase: "делать из мухи слона") {}
            } catch {
                // The recorder answers 599: the submit fails, with its token on record.
            }
        }

        let requests = RecordingProtocol.requests
        #expect(requests.count == 2,
                "each session's lookup must submit once, got \(requests.map(\.url?.path))")
        #expect(requests.allSatisfy { $0.url?.path == "/api/v1/lookup-jobs" },
                "the session must submit to the job route, not the old lookup route")
        let tokens = requests.map { $0.value(forHTTPHeaderField: "Authorization") }
        #expect(tokens[0] == tokens[1],
                "two stores over one defaults suite must send the installation's one token")
        #expect(tokens[0]?.hasPrefix("Bearer ") == true,
                "the token travels as the contract's Bearer credential")
    }

    /// Every spelling of plain http a device must refuse: the simulator's development default,
    /// the other loopback spelling, a LAN address the Mac's development backend could answer on,
    /// and a public host.
    private static let httpEndpoints = ["http://127.0.0.1:8080", "http://localhost:8080",
                                        "http://192.168.1.20:8080", "http://pilot.example.org"]

    /// A session configuration whose only transport counts requests. Installed on the
    /// configuration rather than registered globally, because the point is to hand *this* test's
    /// transport to the client under test.
    private static func recordingConfiguration() -> URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [RecordingProtocol.self]
        return configuration
    }

    /// A physical device's answers on the simulator: the same validator the app installs, with
    /// the simulator flag pinned off through the core's injected initialiser. Production uses
    /// `productionConfiguration`, which asks the environment instead.
    private static let deviceConfiguration: BackendSession.EndpointConfiguration = { rawEndpoint in
        try ClientConfiguration(baseURLString: rawEndpoint,
                                policy: .mobile,
                                isSimulator: false,
                                lookupDeadline: BackendSession.lookupDeadline,
                                requestDeadline: BackendSession.requestDeadline)
    }
}

/// The session lifecycle `AppModel` owns: what a settings edit costs, what it preserves, and
/// which session is allowed to paint.
@MainActor
@Suite("AppModel")
struct AppModelTests {
    /// AC1 end to end: a first launch on the Debug simulator has a working session aimed at
    /// the loopback development backend, before the user has typed anything.
    @Test("A first launch configures the loopback backend on the simulator")
    func firstLaunchUsesTheLoopbackBackend() async throws {
        let model = AppModel(storage: testStorage("launch"))
        let session = try #require(model.session,
                                   "the Debug simulator default must yield a session")

        #expect(model.settings.baseURL == "http://127.0.0.1:8080")
        #expect(model.settings.targets == .both)
        #expect(session.backendKey == "http://127.0.0.1:8080")
        #expect(session.client.baseURL.absoluteString == "http://127.0.0.1:8080")
        // The store the session hands its features is a live store for that scope, opened in
        // the container the model was given.
        #expect(try await session.store.deviceHistory().isEmpty)
        #expect(try extraDatabaseFiles(in: model.storage.containerURL).isEmpty)
    }

    /// AC4: a refused address is a no-op in every direction — not in memory, not in the
    /// defaults, not in the session, and not on disk.
    @Test("An invalid address leaves the session and the stored settings unchanged")
    func invalidAddressChangesNothing() throws {
        let typed = AppSettings(baseURL: "https://PILOT.example.org/", targets: .german)
        let storage = testStorage("invalid")
        try SettingsStore(defaults: storage.defaults).save(typed)
        let model = AppModel(storage: storage)
        let before = model.session

        #expect(throws: ClientConfigurationError.self) {
            try model.apply(AppSettings(baseURL: "https://exa mple.org", targets: .english))
        }

        #expect(model.settings == typed, "the in-memory settings must be untouched")
        #expect(model.settings.baseURL == "https://PILOT.example.org/",
                "a stored address is kept as it was typed, not normalized")
        #expect(SettingsStore(defaults: storage.defaults).load() == typed,
                "the persisted settings must be untouched")
        #expect(model.session === before, "the session already there must still be the session")
        #expect(before?.backendKey == "https://pilot.example.org")
        // No store was opened for the refused address: the container still holds only the one
        // database the accepted backend opened.
        #expect(try extraDatabaseFiles(in: storage.containerURL).isEmpty)
    }

    /// AC6: retyping the same backend in an equivalent spelling is not a backend change. The
    /// session object and its identity carry over, and nothing running on it is disturbed —
    /// cancelling a running lookup because the user pressed Save on the same address would
    /// otherwise be the most expensive way of doing nothing.
    @Test("An equivalent endpoint keeps the existing session")
    func equivalentEndpointKeepsTheExistingSession() throws {
        let model = try seededModel("equivalent", AppSettings(baseURL: nil, targets: .both))

        try model.apply(AppSettings(baseURL: "https://PILOT.example.org:443/", targets: .both))
        let session = try #require(model.session)
        var cancelled = false
        session.registerCancellation { cancelled = true }

        try model.apply(AppSettings(baseURL: "https://pilot.example.org", targets: .both))

        #expect(model.session === session, "the same session must be kept")
        #expect(model.session?.id == session.id)
        #expect(!cancelled, "an equivalent spelling must not cancel a running operation")
        #expect(!session.isRetired)
        // What the user typed is what is stored; what the cache is scoped by stays normalized.
        #expect(model.settings.baseURL == "https://pilot.example.org")
        #expect(model.session?.backendKey == "https://pilot.example.org")
    }

    /// AC9: changing which target languages are shown touches no session and cancels nothing.
    /// The request the next lookup sends still carries both targets in contract order, because
    /// visibility is a display rule (ADR 0001 item 13).
    @Test("A visibility change keeps the session, its request, and its running operations")
    func visibilityChangeDoesNotCancel() throws {
        let model = try seededModel("visibility",
                                    AppSettings(baseURL: "https://pilot.example.org", targets: .both))
        let session = try #require(model.session)
        var cancelled = false
        session.registerCancellation { cancelled = true }

        try model.apply(AppSettings(baseURL: "https://pilot.example.org", targets: .english))

        #expect(!cancelled, "a visibility change must not cancel a running request")
        #expect(model.session === session)
        #expect(model.session?.id == session.id, "the session UUID must be preserved")
        #expect(model.settings.targets == .english)
        #expect(SettingsStore(defaults: model.storage.defaults).load()
                == AppSettings(baseURL: "https://pilot.example.org", targets: .english))

        let body = try WireCoding.makeEncoder().encode(LookupRequest(phrase: "делать из мухи слона"))
        let request = try #require(JSONSerialization.jsonObject(with: body) as? [String: Any])
        #expect(request["targetLanguages"] as? [String] == ["de", "en"],
                "hiding English on screen must not drop it from the request")
    }

    /// AC7 (the operations half), seen from the cancelled operation itself: the old session's
    /// cancellation runs only after the new session is in place, so an operation that reacts to
    /// being cancelled — a lookup returning to idle, a history page giving up — already finds
    /// the new backend active and is refused by the same guard every later callback uses.
    @Test("A backend change cancels the old operations after the new session is active")
    func backendChangeCancelsAfterTheSwap() throws {
        let model = try seededModel("cancel-order",
                                    AppSettings(baseURL: "https://pilot.example.org/pilot-a",
                                                targets: .both))
        let retired = try #require(model.session)
        let firstID = retired.id
        var log: [String] = []

        retired.registerCancellation {
            // One shared log, so the order is what is being asserted rather than inferred.
            log.append("active=\(model.session?.id == firstID ? "old" : "new")")
            model.deliverIfCurrent(retired) { log.append("painted") }
            log.append("cancelled")
        }

        try model.apply(AppSettings(baseURL: "https://pilot.example.org/pilot-b", targets: .both))

        #expect(log == ["active=new", "cancelled"],
                "the retired session must stop after the new one is active, and must not paint")
        #expect(retired.isRetired)
        #expect(model.session?.id != firstID)
        #expect(model.session?.backendKey == "https://pilot.example.org/pilot-b")
        #expect(model.settings.baseURL == "https://pilot.example.org/pilot-b")
    }

    /// AC7 (the data half): two backends sharing one database file cannot see each other's
    /// cards or each other's history, because a scope is a column and the key is the scope.
    ///
    /// Real SQLite against a real file in the injected container: a fake store would pass this
    /// by accident, and two backends' histories leaking into one list is exactly the accident
    /// worth catching.
    @Test("Backends isolate their cards and their history in the one database file")
    func backendsIsolateTheirLocalData() async throws {
        let storage = testStorage("isolation")
        let model = try seededModelFrom(storage,
                                        AppSettings(baseURL: "https://pilot.example.org", targets: .both))
        let pilot = try #require(model.session)
        let card = testCard(id: UUID())

        try await pilot.store.upsert(card)
        try await pilot.store.recordCompletion(card: card,
                                               submittedPhrase: "делать из мухи слона",
                                               completedAt: Date(timeIntervalSince1970: 1_700_000_000))

        try model.apply(AppSettings(baseURL: "https://pilot.example.org/pilot-b", targets: .both))
        let beta = try #require(model.session)

        #expect(beta.backendKey != pilot.backendKey)
        #expect(try await beta.store.card(id: card.id) == nil)
        #expect(try await beta.store.card(phrase: "делать из мухи слона") == nil)
        #expect(try await beta.store.deviceHistory().isEmpty)
        // The retired session's own store still answers for its scope, and both scopes live in
        // the one file the container was given.
        #expect(try await pilot.store.card(id: card.id) == card)
        #expect(try await pilot.store.deviceHistory().count == 1)
        #expect(try extraDatabaseFiles(in: storage.containerURL).isEmpty)
    }

    /// AC8: a session the settings change replaced has lost its right to update the screen. Its
    /// late result is guarded by the session it started on, not by the request having been
    /// started, so the new backend's screen keeps the new backend's data — including after the
    /// user comes back to the backend the retired session used.
    @Test("A retired session cannot repaint the active session")
    func retiredSessionCannotPaint() throws {
        let model = try seededModel("paint",
                                    AppSettings(baseURL: "https://pilot.example.org", targets: .both))
        let retired = try #require(model.session)
        var painted: String?

        // A callback the retired backend delivers after the settings change: it still holds its
        // own session, and it reaches the model exactly as a live one would.
        let lateComplete = { (phrase: String) in
            model.deliverIfCurrent(retired) { painted = phrase }
        }

        try model.apply(AppSettings(baseURL: "https://other.example.org", targets: .both))
        let active = try #require(model.session)

        lateComplete("делать из мухи слона")
        #expect(painted == nil, "a retired session's late result must not paint")

        model.deliverIfCurrent(retired) { painted = "old backend" }
        #expect(painted == nil)

        var paintedByActive = false
        model.deliverIfCurrent(active) { paintedByActive = true }
        #expect(paintedByActive, "the active session keeps its right to paint")

        try model.apply(AppSettings(baseURL: "https://pilot.example.org", targets: .both))
        model.deliverIfCurrent(retired) { painted = "back again" }
        #expect(painted == nil, "session identity decides who may paint, not the address")
    }

    /// Clearing the address retires the session — the state a device that was never configured
    /// is in, and the state a user can return to — and the cleared value is what the next
    /// launch finds rather than the backend that was retired.
    @Test("A cleared address retires the session and is remembered")
    func clearedAddressRetiresTheSession() throws {
        let storage = testStorage("cleared-session")
        let model = try seededModelFrom(storage,
                                        AppSettings(baseURL: "https://pilot.example.org", targets: .german))
        let session = try #require(model.session)
        var cancelled = false
        session.registerCancellation { cancelled = true }

        try model.apply(AppSettings(baseURL: nil, targets: .german))

        #expect(model.session == nil)
        #expect(cancelled, "retiring the backend must stop the operations it started")
        #expect(session.isRetired)
        #expect(model.settings == AppSettings(baseURL: nil, targets: .german))
        #expect(SettingsStore(defaults: storage.defaults).load()
                == AppSettings(baseURL: nil, targets: .german))
        #expect(AppModel(storage: storage).session == nil,
                "a relaunch finds the cleared backend, not the retired one")
    }

    /// Configuring a backend for the first time is a backend change too: no session to cancel,
    /// a session to get, and the language choice the user already made stays theirs.
    @Test("Configuring a backend for the first time opens a session")
    func configuringFromNothing() throws {
        let model = try seededModel("first-backend", AppSettings(baseURL: nil, targets: .english))
        #expect(model.session == nil)

        try model.apply(AppSettings(baseURL: "https://pilot.example.org", targets: .english))

        let session = try #require(model.session)
        #expect(session.backendKey == "https://pilot.example.org")
        #expect(model.settings.targets == .english)
    }
}

/// The device token store the app and the Share extension share (GH-284): the one token of an
/// installation, kept in the defaults suite both processes already resolve through
/// `StorageLocations.defaults`, under the key the 2026-12-26 decision names — no Keychain
/// access group, because the token opens this installation's own short-lived jobs and not an
/// account credential.
@Suite("DefaultsDeviceTokenStorage")
struct DefaultsDeviceTokenStorageTests {
    /// AC3: two `DeviceTokenStore` instances over `DefaultsDeviceTokenStorage` on the same suite
    /// hand out the same token — the first call creates it and writes it, the second reads it
    /// back — and the value lands under the decision's key, so a process reading the suite
    /// directly finds it. A second suite is a second installation: it makes its own token and
    /// leaves the first installation's alone.
    @Test("The device token is shared through the defaults suite")
    func deviceTokenIsSharedThroughTheDefaultsSuite() throws {
        let storage = testStorage("device-token")
        let first = try DeviceTokenStore(
            storage: DefaultsDeviceTokenStorage(defaults: storage.defaults)).token()
        let second = try DeviceTokenStore(
            storage: DefaultsDeviceTokenStorage(defaults: storage.defaults)).token()

        #expect(first == second, "two stores over one suite must hand out the one token")
        #expect(first.count == 64, "the token is 32 random bytes as 64 hex characters")
        // The key is the decision's, so the token is findable without the storage type.
        #expect(storage.defaults.string(forKey: "phrasematch.deviceToken") == first)

        let other = testStorage("device-token-other")
        let otherToken = try DeviceTokenStore(
            storage: DefaultsDeviceTokenStorage(defaults: other.defaults)).token()
        #expect(otherToken != first, "a different suite must not inherit the first installation's token")
        #expect(storage.defaults.string(forKey: "phrasematch.deviceToken") == first,
                "the second installation must not have moved the first one's token")
    }
}

/// The container and defaults suite a process resolves, proven with injected values so the
/// sharing the app promises needs no developer team (AC11).
@MainActor
@Suite("SharedStorage")
struct SharedStorageTests {
    /// AC11: two Phrase Match processes given the same injected group container and the same
    /// defaults suite get the same storage, so the settings one writes are the settings the
    /// other reads and the cards one caches are the cards the other finds.
    ///
    /// The container is injected rather than created by an App Group entitlement because an
    /// entitlement needs a registered group and a team, and the point of the injection is that
    /// proving the sharing needs neither.
    @Test("The same injected defaults and container give two processes one storage")
    func injectedGroupStorageIsShared() async throws {
        let group = "group.dev.phrasematch.test.\(UUID().uuidString)"
        let container = FileManager.default.temporaryDirectory
            .appending(path: "phrasematch-tests-shared-\(UUID().uuidString)")
        let settings = AppSettings(baseURL: "https://PILOT.example.org/Tunnel/A", targets: .german)
        let card = testCard(id: UUID())

        // The app process.
        let app = AppModel(storage: DatabaseLocation.resolveStorage(groupIdentifier: group,
                                                                    containerURL: container))
        try app.apply(settings)
        let appSession = try #require(app.session)
        try await appSession.store.upsert(card)
        try await appSession.store.recordCompletion(card: card,
                                                    submittedPhrase: "делать из мухи слона",
                                                    completedAt: Date(timeIntervalSince1970: 1_700_000_000))

        // A second process resolving the same group: what the Share extension does.
        let secondStorage = DatabaseLocation.resolveStorage(groupIdentifier: group,
                                                           containerURL: container)
        #expect(secondStorage.isSharedAcrossProcesses)
        #expect(secondStorage.containerURL == container)

        let second = AppModel(storage: secondStorage)
        #expect(second.settings == settings, "the second process must read the first's settings")
        let secondSession = try #require(second.session)
        #expect(secondSession.backendKey == appSession.backendKey)
        #expect(try await secondSession.store.card(id: card.id) == card,
                "the second process must find the first's cached card")
        #expect(try await secondSession.store.deviceHistory().count == 1)
    }

    /// The resolver tells the truth about the group this process really has: it uses the group
    /// container when one exists and reports `isSharedAcrossProcesses == false` when one does
    /// not, so no build can claim a cross-process cache it does not have.
    @Test("The resolver reports the group container it actually has")
    func resolverReportsTheGroupItHas() throws {
        let available = FileManager.default.containerURL(
            forSecurityApplicationGroupIdentifier: DatabaseLocation.appGroupIdentifier)
        let storage = DatabaseLocation.resolveStorage()

        #expect((available != nil) == storage.isSharedAcrossProcesses)
        if let available {
            #expect(storage.containerURL == available.standardizedFileURL)
        }
        #expect(storage.containerURL.isFileURL)
        #expect(DatabaseLocation.appGroupIdentifier == "group.dev.phrasematch.ios")
    }

    /// The fallback keeps the app working on its own storage and names that as the fallback.
    /// `StorageLocations` carries the flag instead of letting a private container look like a
    /// shared one, which is the mistake this test exists to prevent: an app and an extension on
    /// separate private databases have two caches, whatever the screens say.
    @Test("A missing group container falls back to private storage and says so")
    func privateFallbackIsNamedAsPrivate() throws {
        let marker = "dev.phrasematch.unittest.private.\(UUID().uuidString)"
        UserDefaults.standard.set("standard suite", forKey: marker)
        defer { UserDefaults.standard.removeObject(forKey: marker) }

        let storage = DatabaseLocation.resolveStorage(containerURL: nil)

        #expect(!storage.isSharedAcrossProcesses)
        #expect(storage.defaults.object(forKey: marker) as? String == "standard suite",
                "the fallback must be the process's own defaults")
        #expect(storage.containerURL.isFileURL)
        #expect(!storage.containerURL.path.contains("Group Containers"),
                "private storage must not be presented as the group container")
    }
}

/// The transport configuration that has to sit next to the endpoint policy: a device refuses
/// plain http itself, so the built Info.plist must not quietly re-admit it for every host
/// (AC13).
@Suite("AppTransportPolicy")
struct AppTransportPolicyTests {
    /// No global arbitrary-load exception. Local networking is allowed so the simulator can
    /// reach the RFC 1918 and .local hosts the endpoint policy already accepts; insecure http
    /// remains scoped to those local hosts plus the loopback exception domains.
    @Test("App Transport Security has no global arbitrary-load exception")
    func noGlobalArbitraryLoadsException() throws {
        let info = try #require(Bundle.main.infoDictionary, "the app bundle has no Info.plist")
        let ats = try #require(info["NSAppTransportSecurity"] as? [String: Any],
                               "no NSAppTransportSecurity in the built Info.plist")

        #expect(ats["NSAllowsArbitraryLoads"] == nil,
                "a global exception would undo the device rule that refuses plain http")
        #expect(ats["NSAllowsLocalNetworking"] as? Bool == true,
                "simulator LAN http that policy accepts must not then fail at ATS")

        let domains = try #require(ats["NSExceptionDomains"] as? [String: Any],
                                   "no exception domains for the development hosts")
        #expect(Set(domains.keys) == Set(["127.0.0.1", "localhost"]))
        for host in ["127.0.0.1", "localhost"] {
            let domain = try #require(domains[host] as? [String: Any], "no domain for \(host)")
            #expect(domain["NSExceptionAllowsInsecureHTTPLoads"] as? Bool == true)
        }
    }

    /// The explanation iOS shows before a development build may reach the local network, plus
    /// the bundle and scene keys the generated Info.plist still contributes alongside this file.
    @Test("The app explains why it needs the local network")
    func localNetworkUsageIsExplained() throws {
        let info = try #require(Bundle.main.infoDictionary)

        let reason = try #require(info["NSLocalNetworkUsageDescription"] as? String,
                                  "no local-network usage explanation")
        #expect(!reason.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        #expect(info["NSBonjourServices"] == nil, "backend discovery is not this ticket")
        #expect(info["CFBundleIdentifier"] as? String == "dev.phrasematch.ios")
        #expect(info["UIApplicationSceneManifest"] != nil,
                "the generated scene manifest must survive a custom Info.plist")
    }
}

// MARK: - Test support

/// The storage one test owns: a container directory of its own under the temporary directory
/// and a defaults suite no other test names, so no test reads another's cards or settings and
/// nothing here writes the app's real database or the app's real settings.
private func testStorage(_ label: String) -> StorageLocations {
    StorageLocations(
        defaults: UserDefaults(
            suiteName: "dev.phrasematch.unittest.wiring.\(label).\(UUID().uuidString)")!,
        containerURL: FileManager.default.temporaryDirectory
            .appending(path: "phrasematch-tests-\(label)-\(UUID().uuidString)"),
        isSharedAcrossProcesses: true)
}

private func databaseURL(in storage: StorageLocations) throws -> URL {
    try DatabaseLocation.databaseURL(containerURL: storage.containerURL)
}

/// A model over storage of its own whose settings were written before launch, which is how the
/// app finds a configured backend: through the defaults, not through a call.
@MainActor
private func seededModel(_ label: String, _ settings: AppSettings) throws -> AppModel {
    try seededModelFrom(testStorage(label), settings)
}

@MainActor
private func seededModelFrom(_ storage: StorageLocations,
                             _ settings: AppSettings) throws -> AppModel {
    try SettingsStore(defaults: storage.defaults).save(settings)
    return AppModel(storage: storage)
}

/// Database files in `container` that are neither the one shared database nor its SQLite
/// write-ahead-logging siblings: a non-empty answer means a second store opened a second file,
/// which is not how a backend scope works.
private func extraDatabaseFiles(in container: URL) throws -> [String] {
    let shared: Set<String> = [
        DatabaseLocation.databaseFileName,
        "\(DatabaseLocation.databaseFileName)-wal",
        "\(DatabaseLocation.databaseFileName)-shm",
    ]
    return try FileManager.default.contentsOfDirectory(atPath: container.path)
        .filter { $0.contains(".sqlite") && !shared.contains($0) }
}

/// A card in the contract shape, for the scope-isolation checks. Only its identity varies; the
/// cache's own rules are pinned in `SQLiteCardStoreTests`.
private func testCard(id: UUID) -> CardEnvelope {
    CardEnvelope(
        id: id,
        revision: 1,
        updatedAt: Date(timeIntervalSince1970: 1_700_000_000),
        provenance: CardProvenance(origin: .generated, provider: "flash",
                                   model: "Flash Next", promptVersion: "v1"),
        content: CardContent(
            source: CardSource(phrase: "делать из мухи слона", language: "ru"),
            meaning: "Из маленькой проблемы делают большую.",
            targets: [
                CardTarget(language: "de",
                           variants: [CardVariant(phrase: "die Affen steif machen",
                                                  register: "umgangssprachlich",
                                                  closenessNote: "nah dran",
                                                  example: "Beispiel.")],
                           warnings: []),
                CardTarget(language: "en",
                           variants: [CardVariant(phrase: "make a big fuss",
                                                  register: "informal",
                                                  closenessNote: "close",
                                                  example: "Example.")],
                           warnings: []),
            ],
            usageNotes: ["About small problems made large."],
            origin: CardOrigin(status: "imagery", note: "From the image of a flea made large.")))
}

/// Thread-safe collection of what one lookup stream produced, the same shape the fixture
/// transport's suites collect with — one here so the job-route case can wait for the stream
/// to end without borrowing another file's private collector.
private final class LookupEventCollector: @unchecked Sendable {
    private let lock = NSLock()
    private var events: [ServerEvent] = []
    private var failure: (any Error)?
    private var stopped = false

    func append(_ event: ServerEvent) {
        lock.lock(); events.append(event); lock.unlock()
    }

    func fail(_ error: any Error) {
        lock.lock(); failure = error; stopped = true; lock.unlock()
    }

    func finish() {
        lock.lock(); stopped = true; lock.unlock()
    }

    var all: [ServerEvent] {
        lock.lock(); defer { lock.unlock() }; return events
    }

    var lastFailure: (any Error)? {
        lock.lock(); defer { lock.unlock() }; return failure
    }

    var isStopped: Bool {
        lock.lock(); defer { lock.unlock() }; return stopped
    }
}

/// A transport that remembers every request it was asked to perform and answers 599.
///
/// Installed on one test's own `URLSessionConfiguration`, so it is the transport the client
/// under test would have used: a zero count means the request was refused before it existed,
/// and the test's control request shows the transport does count one when there is one.
/// `nonisolated(unsafe)` because `URLProtocol` needs an unisolated class and the count is a
/// process-global tally shared with the transport's own queue.
private final class RecordingProtocol: URLProtocol {
    nonisolated(unsafe) static var requests: [URLRequest] = []

    override class func canInit(with request: URLRequest) -> Bool {
        let scheme = request.url?.scheme
        return scheme == "http" || scheme == "https"
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        RecordingProtocol.requests.append(request)
        let url = request.url ?? URL(string: "https://recorder.invalid")!
        let response = HTTPURLResponse(url: url, statusCode: 599, httpVersion: "HTTP/1.1",
                                       headerFields: ["Content-Type": "text/plain"])!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data("recorded".utf8))
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}
