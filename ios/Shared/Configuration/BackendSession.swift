import Foundation
import PhraseMatchCore

/// The device's live connection to one backend: its client, its scoped local data, and the
/// operations a retiring backend has to stop.
///
/// One session exists per active *normalized* endpoint, so `https://PILOT.example.org:443/`
/// and `https://pilot.example.org` are the same session rather than two caches of one
/// backend, while `https://pilot.example.org/pilot-a` and `.../pilot-b` are two sessions
/// that can never see each other's cards (ADR 0001 item 8). The key is the validated base
/// URL's absolute string, produced once by `ClientConfiguration` and then immutable, which
/// is also what makes the "did the backend change?" comparison a string comparison instead
/// of a re-parse.
///
/// A session is retired, not reused: `AppModel` replaces it on a genuine backend change and
/// calls `cancel` on the old one. `isRetired` is what every callback that still carries the
/// old session checks — through `AppModel.deliverIfCurrent` — so a late frame, a late
/// history page or a late card read cannot update the screen the new backend owns (AC8).
@MainActor
final class BackendSession {
    /// This session's identity, unique among all sessions the app has created — including
    /// two sessions pointing at the same backend, which is why a settings value that merely
    /// respells the current address keeps the session it already had.
    let id: UUID

    /// The immutable backend key: the normalized base URL's absolute string. `CardStore`
    /// scopes both of its collections by exactly this string, so the key the cache is
    /// partitioned by and the key a settings change is compared against cannot drift apart.
    let backendKey: String

    /// The client for this backend, built from the configuration the key came from.
    let client: PhraseMatchClient

    /// This backend's cache and device history, and nothing else's (AC7).
    let store: any CardStore

    /// The lazy owner of this backend's account session (GH-313, ticket
    /// #398): the one place the app reads, creates, signs in and drops
    /// this backend's session. The owner itself is built on first access
    /// and kept for this session's lifetime, so a reopened Settings
    /// screen finds the same owner — the same `isSigningIn` guard — and
    /// later features have a single owner to ask for the credential.
    /// Holding a session starts no request and reads nothing: lookup
    /// and reading work with the owner nil — because it cannot be opened
    /// — exactly as well as with one.
    private let accountOwner: LazyAccountOwner

    /// The account session owner of this backend, built on first access, or
    /// nil when it cannot be opened.
    var account: IOSAccountSession? {
        accountOwner.account
    }

    /// Whether this session has been retired by `cancel`.
    private(set) var isRetired = false

    /// The lookup stream deadline a mobile client runs on, seconds (AC10): a generated
    /// lookup outlives a JSON request, so the two operations get their own budgets.
    ///
    /// `nonisolated` because `productionConfiguration` is a plain `@Sendable` closure that has
    /// to read them, and they are two immutable numbers nothing about them ties to the main
    /// actor.
    nonisolated static let lookupDeadline: TimeInterval = 120

    /// A single JSON request's deadline, seconds (AC10).
    nonisolated static let requestDeadline: TimeInterval = 15

    /// How a raw endpoint string becomes a validated, normalized `ClientConfiguration`.
    typealias EndpointConfiguration = @Sendable (String) throws -> ClientConfiguration

    /// The production validator: the mobile policy, the two mobile deadlines, and this
    /// environment's own device-or-simulator answer — a physical device refuses plain http
    /// for every host, and the simulator accepts it only against local-only hosts.
    ///
    /// Tests inject a different validator to exercise the other half of that split on the
    /// simulator they run on; production never does.
    nonisolated static let productionConfiguration: EndpointConfiguration = { rawEndpoint in
        try ClientConfiguration(baseURLString: rawEndpoint,
                                policy: .mobile,
                                lookupDeadline: BackendSession.lookupDeadline,
                                requestDeadline: BackendSession.requestDeadline)
    }

    #if DEBUG && !PHRASEMATCH_SHARE_TARGET
    /// A session configuration whose only transport is the Debug fixture protocol (Debug only).
    ///
    /// `UITestConfiguration` builds a launched app's session from this, and a unit test hands the
    /// same configuration to `make` to exercise that composition without launching anything. The
    /// fixture protocol answers *every* request the session makes, so a route the installed fixture
    /// does not model fails inside the process instead of reaching a network (AC3) — the reason this
    /// replaces the transport list rather than adding to it. Ephemeral because a fixture launch must
    /// not inherit another launch's cached responses.
    ///
    /// The Share extension target sets `PHRASEMATCH_SHARE_TARGET`, which keeps this seam out of it:
    /// the seam names the app target's `FixtureURLProtocol`, a type the extension does not compile,
    /// and the extension has no fixture of its own to replay — a deterministic extension run comes
    /// from the transport its tests inject, not from a launch flag inside the extension.
    nonisolated static func fixtureSessionConfiguration() -> URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [FixtureURLProtocol.self]
        return configuration
    }
    #endif

    init(id: UUID = UUID(),
         backendKey: String,
         client: PhraseMatchClient,
         store: any CardStore,
         accountOwner: LazyAccountOwner? = nil) {
        self.id = id
        self.backendKey = backendKey
        self.client = client
        self.store = store
        self.accountOwner = accountOwner
            ?? LazyAccountOwner(backendKey: backendKey,
                                deviceToken: nil,
                                accountStore: KeychainAccountSessionStore())
    }

    /// The key `rawEndpoint` normalizes to, or nil for no backend.
    ///
    /// Validation is the same call `make` performs, so a caller can decide whether an edit
    /// is a backend change *before* building any replacement resources — which is what keeps
    /// an equivalent spelling (`https://PILOT.example.org:443/` typed again as
    /// `https://pilot.example.org`) from opening a second store and cancelling a lookup that
    /// is running happily against the same backend (AC6, AC9).
    static func backendKey(for rawEndpoint: String?,
                           configuration: EndpointConfiguration = productionConfiguration) throws
        -> String? {
        guard let rawEndpoint else { return nil }
        return try configuration(rawEndpoint).baseURL.absoluteString
    }

    /// Validate `rawEndpoint` and build everything the session needs: the client for the
    /// normalized endpoint and the cache scoped to its key.
    ///
    /// Everything happens before anything is committed, and a throw leaves the caller's
    /// current session and stored settings untouched (AC4). Nothing here sends a request:
    /// a refused address never reaches the network, because `ClientConfiguration` rejects it
    /// during parsing (AC5).
    ///
    /// - Parameter session: the transport the client is built over. nil lets the client build its
    ///   own, which is what an ordinary launch does; a test hands in a transport that counts requests
    ///   to see that a refused endpoint never reached one, and a Debug UI-test launch hands in the
    ///   fixture transport `fixtureSessionConfiguration` builds.
    static func make(rawEndpoint: String,
                     databaseURL: URL,
                     configuration: EndpointConfiguration = productionConfiguration,
                     session: URLSession? = nil) throws -> BackendSession {
        let validated = try configuration(rawEndpoint)
        let key = validated.baseURL.absoluteString
        return BackendSession(backendKey: key,
                              client: try PhraseMatchClient(configuration: validated,
                                                           session: session),
                              store: try SQLiteCardStore(databaseURL: databaseURL,
                                                         backendKey: key))
    }

    /// Validate `rawEndpoint` and build the app's session on the durable
    /// job transport (ticket #398): one device token store over `defaults`,
    /// one lazy account owner carrying that token, and a `.jobs` client
    /// whose account closures call the owner — so a signed-in writer's
    /// lookups are submitted with the device-token Bearer and the account
    /// credential, and a 401 clears the rejected credential.
    ///
    /// Like `make`, everything happens before anything is committed and
    /// nothing here sends a request.
    static func makeApp(rawEndpoint: String,
                        databaseURL: URL,
                        defaults: UserDefaults,
                        configuration: EndpointConfiguration = productionConfiguration,
                        session: URLSession? = nil,
                        accountStore: any IOSAccountSessionStore = KeychainAccountSessionStore())
        throws -> BackendSession {
        let validated = try configuration(rawEndpoint)
        let key = validated.baseURL.absoluteString
        let tokens = DeviceTokenStore(storage: DefaultsDeviceTokenStorage(defaults: defaults))
        let store = try SQLiteCardStore(databaseURL: databaseURL, backendKey: key)
        let owner = LazyAccountOwner(backendKey: key,
                                     deviceToken: { try tokens.token() },
                                     accountStore: accountStore,
                                     onSignedIn: { try? await store.clearServerHistory() })
        return BackendSession(backendKey: key,
                              client: try PhraseMatchClient(configuration: validated,
                                                           session: session,
                                                           lookupTransport: .jobs,
                                                           deviceToken: { try tokens.token() },
                                                           accountCredential: { await owner.accountCredential() },
                                                           onAccountRejected: { await owner.invalidate(credential: $0) }),
                              store: store,
                              accountOwner: owner)
    }

    /// Register `cancel` to run when this session is retired.
    ///
    /// The owner of an in-flight lookup, a history page, or any other backend operation
    /// registers here rather than holding a private reference, so replacing the session is
    /// enough to stop every operation the retired backend started (AC7). A registration made
    /// after retirement is run at once: the operation it guards has already lost its right to
    /// be seen, so leaving it running would only cost work.
    func registerCancellation(_ cancel: @escaping @MainActor () -> Void) {
        guard !isRetired else {
            cancel()
            return
        }
        cancellations.append(cancel)
    }

    /// Retire this session: run every registered cancellation exactly once, and mark the
    /// session retired so nothing it still has in flight can paint.
    ///
    /// Calling it again does nothing, which lets `AppModel` retire a session from more than
    /// one path without double-cancelling.
    func cancel() {
        guard !isRetired else { return }
        isRetired = true
        let registered = cancellations
        cancellations.removeAll()
        for cancel in registered {
            cancel()
        }
    }

    private var cancellations: [@MainActor () -> Void] = []
}

/// Lazily builds one `IOSAccountSession` for one backend (ticket #398).
///
/// The owner is built on first use and kept for the session's lifetime, so
/// reopened screens find the same owner — and a lookup that asks for the
/// account credential builds it then, not at launch. Building starts no
/// request and reads nothing beyond the store read the owner makes once.
///
/// `accountCredential()` and `invalidate(credential:)` delegate to that
/// owner, building it on first use: a 401 on a submit must be able to
/// clear the stored credential even when nothing else has opened the
/// owner yet.
@MainActor
final class LazyAccountOwner {
    private let backendKey: String
    private let deviceToken: DeviceTokenProvider?
    private let accountStore: any IOSAccountSessionStore
    private let onSignedIn: (@MainActor () async -> Void)?

    private var owner: IOSAccountSession?
    private var ownerIsBuilt = false

    init(backendKey: String,
         deviceToken: DeviceTokenProvider? = nil,
         accountStore: any IOSAccountSessionStore = KeychainAccountSessionStore(),
         onSignedIn: (@MainActor () async -> Void)? = nil) {
        self.backendKey = backendKey
        self.deviceToken = deviceToken
        self.accountStore = accountStore
        self.onSignedIn = onSignedIn
    }

    /// The account session owner of this backend, built on first access,
    /// or nil when it cannot be opened.
    var account: IOSAccountSession? {
        if !ownerIsBuilt {
            ownerIsBuilt = true
            let built = try? IOSAccountSession.make(backendKey: backendKey,
                                                    store: accountStore,
                                                    deviceToken: deviceToken)
            built?.onSignedIn = onSignedIn
            owner = built
        }
        return owner
    }

    /// The live account credential of this backend, or nil (see
    /// `IOSAccountSession.accountCredential`).
    func accountCredential() -> String? {
        account?.accountCredential()
    }

    /// Drop the stored session when `credential` is the one stored (see
    /// `IOSAccountSession.invalidate`).
    func invalidate(credential: String) {
        account?.invalidate(credential: credential)
    }
}
