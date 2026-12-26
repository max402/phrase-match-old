import Foundation
import Observation
import PhraseMatchCore

/// The app's configuration and the one backend session it implies.
///
/// `AppModel` is the only place that decides what a settings edit means, because it is the
/// only place holding both the stored value and the live session, and the difference between
/// them is the whole question: an edit that changes the normalized key switches backends,
/// and an edit that does not — a language choice, or the same address respelled with another
/// case, port or trailing slash — must not disturb the running lookup. `BackendSession`'s key
/// does that comparing; this type does the ordering.
///
/// The order `apply` uses is the contract: validate and build, then persist, then swap, and
/// only then retire the session it replaced. A refused address therefore never writes, never
/// cancels, and never replaces anything (AC4), and a change that does land has its
/// replacement client and store in hand before the first byte is committed.
@MainActor
@Observable
final class AppModel {
    /// The settings the device has committed, as the user left them: the address is the
    /// spelling that was typed, not a normalized copy of it.
    private(set) var settings: AppSettings

    /// The session for the active backend, or nil when no backend is configured. Every
    /// feature that talks to the backend captures the session it started on and delivers
    /// through `deliverIfCurrent`, so a retired session cannot repaint the active one (AC8).
    private(set) var session: BackendSession?

    /// Where this process keeps its settings and its database, and whether that place is
    /// shared with the Share extension. Surfaced because a build on private storage must not
    /// present itself as sharing a cache it does not share.
    let storage: StorageLocations

    private let settingsStore: SettingsStore
    private let configuration: BackendSession.EndpointConfiguration

    /// This process's device token provider (ticket #359): one `DeviceTokenStore` over
    /// `DefaultsDeviceTokenStorage` on the resolved defaults suite, whose `token` every
    /// session this model opens sends as its Bearer credential. One store per model —
    /// two stores could each generate a token on first use — and the suite is the one the
    /// Share extension resolves too, so both processes send the installation's one token.
    private let deviceToken: DeviceTokenProvider

    /// The transport every session this model opens is built over, or nil to let each client
    /// build its own.
    ///
    /// A Debug UI-test launch passes the fixture transport here — see `UITestConfiguration` —
    /// which is why it survives a settings change: replacing the backend replaces the client, and
    /// the new client has to answer from the same fixture as the one it replaced. Tests pass a
    /// counting transport for the same reason.
    private let transport: URLSession?

    /// Over `storage`: the settings suite and container the process resolved through
    /// `DatabaseLocation.resolveStorage`, the validator an endpoint is checked against — which
    /// lets a simulator test carry a physical device's answers — and the transport every session
    /// this model opens is built over.
    init(storage: StorageLocations,
         configuration: @escaping BackendSession.EndpointConfiguration =
             BackendSession.productionConfiguration,
         transport: URLSession? = nil) {
        let settingsStore = SettingsStore(defaults: storage.defaults)
        let loaded = settingsStore.load()

        self.storage = storage
        self.configuration = configuration
        self.transport = transport
        self.settingsStore = settingsStore
        self.settings = loaded
        self.deviceToken = DeviceTokenStore(
            storage: DefaultsDeviceTokenStorage(defaults: storage.defaults)).token
        // A stored address was validated before `apply` saved it, so opening its session
        // normally cannot fail. If it does — defaults edited outside the app, or a later and
        // stricter validator — the app comes up unconfigured, which is the state that shows
        // the Settings action, and the stored text stays for the user to fix instead of being
        // silently rewritten.
        self.session = loaded.baseURL.flatMap { rawEndpoint in
            try? Self.makeSession(rawEndpoint: rawEndpoint,
                                  storage: storage,
                                  configuration: configuration,
                                  transport: transport,
                                  deviceToken: self.deviceToken)
        }
    }

    /// Commit new settings.
    ///
    /// - Throws `ClientConfigurationError` — the exact reason the endpoint was refused —
    ///   before anything is written, leaving the previous settings in memory, the previous
    ///   settings in the defaults, and the previous session and its running operations
    ///   unchanged (AC4). A refused address never reaches the network: it is rejected while
    ///   being parsed.
    func apply(_ newSettings: AppSettings) throws {
        let newKey = try BackendSession.backendKey(for: newSettings.baseURL,
                                                   configuration: configuration)
        let retired: BackendSession?
        let replacement: BackendSession?

        if newKey == session?.backendKey {
            // The same backend — or still none. This is a language-visibility change, or the
            // current address typed again in an equivalent spelling: the session, its identity
            // and everything running on it carry over untouched (AC6, AC9), which is what a
            // running lookup needs from a settings screen.
            retired = nil
            replacement = session
        } else {
            // A genuine backend change, including configuring a backend for the first time and
            // clearing one away. The replacement is built now, before anything is committed.
            if let rawEndpoint = newSettings.baseURL {
                replacement = try Self.makeSession(rawEndpoint: rawEndpoint,
                                                   storage: storage,
                                                   configuration: configuration,
                                                   transport: transport,
                                                   deviceToken: deviceToken)
            } else {
                replacement = nil
            }
            retired = session
        }

        try settingsStore.save(newSettings)

        session = replacement
        settings = newSettings
        // The retired session goes last, once the new one is in place, so a cancellation
        // callback that runs synchronously — a lookup returning to idle, a history page giving
        // up — already fails `deliverIfCurrent` and cannot paint over the new backend (AC7,
        // AC8).
        retired?.cancel()
    }

    /// Run `body` only while `candidate` is still this model's active session.
    ///
    /// Every callback a backend operation eventually hands the UI goes through here with the
    /// session it started on. A callback from the session the settings change replaced returns
    /// without running, so the retired backend's late result — a lookup `complete`, a history
    /// page, a card read — can neither update the screen nor write to the store the new
    /// backend owns (AC8). Guarding on session identity is what makes that true whatever the
    /// callback was asked to show.
    func deliverIfCurrent(_ candidate: BackendSession, _ body: @MainActor () -> Void) {
        guard candidate === session, !candidate.isRetired else { return }
        body()
    }

    /// Validate `rawEndpoint` and open the client and backend-scoped store it needs, in this
    /// process's container, over `transport`, and with the process's device token (ticket
    /// #359): the durable job routes carry it as the Bearer credential on every job call.
    private static func makeSession(
        rawEndpoint: String,
        storage: StorageLocations,
        configuration: BackendSession.EndpointConfiguration,
        transport: URLSession?,
        deviceToken: @escaping DeviceTokenProvider
    ) throws -> BackendSession {
        try BackendSession.make(rawEndpoint: rawEndpoint,
                                databaseURL: DatabaseLocation.databaseURL(containerURL: storage.containerURL),
                                configuration: configuration,
                                session: transport,
                                deviceToken: deviceToken)
    }
}
