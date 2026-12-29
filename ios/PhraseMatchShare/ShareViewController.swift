import PhraseMatchCore
import SwiftUI
import UIKit

/// Why this run has no lookup to show, and what to say about it.
///
/// Three answers because the writer has three different fixes. The two setup ones are the device's
/// state rather than the share's, and both are fixed in the main app: nothing has been configured
/// yet, or the container the app and the extension are meant to share is not open to this process.
/// The third is about the share itself and carries the loader's own typed reason.
///
/// A missing backend is called "unavailable" rather than "unset" on purpose: `AppModel` comes up the
/// same way in the app when the stored address cannot be validated, and the stored text stays put
/// for the writer to fix. The extension does not invent a backend of its own and does not rewrite
/// what the app stored.
enum ShareProblem: Error, Equatable, Sendable {
    /// The shared settings hold no backend this build can look up against — nothing stored, or a
    /// stored address the endpoint policy refuses. The writer fixes it in the app's Settings.
    case backendUnavailable

    /// The App Group container is not available to this process, so the extension would read and
    /// write a cache the app never sees. Running anyway would be the divergence this ticket exists
    /// to avoid, so the extension stops and says so instead.
    case sharedStorageUnavailable

    /// The share itself carried nothing usable, for the reason the loader gives.
    case sharedText(SharedTextError)

    /// The line the writer sees first. The wording is a catalog key resolved
    /// in the device's language (GH-71); the case decides the key, and the
    /// extension's own bundle carries the catalog.
    var headline: String {
        switch self {
        case .backendUnavailable:
            return LocalizedStringResource("share.problem.backendUnavailable.headline").resolved
        case .sharedStorageUnavailable:
            return LocalizedStringResource("share.problem.sharedStorageUnavailable.headline")
                .resolved
        case .sharedText(.missingText):
            return LocalizedStringResource("share.problem.missingText.headline").resolved
        case .sharedText(.multipleItems):
            return LocalizedStringResource("share.problem.multipleItems.headline").resolved
        case .sharedText(.unsupportedAttachment):
            return LocalizedStringResource("share.problem.unsupportedAttachment.headline")
                .resolved
        case .sharedText(.unreadableText):
            return LocalizedStringResource("share.problem.unreadableText.headline").resolved
        }
    }

    /// The one thing the writer can do about it.
    var detail: String {
        switch self {
        case .backendUnavailable:
            return LocalizedStringResource("share.problem.backendUnavailable.detail").resolved
        case .sharedStorageUnavailable:
            return LocalizedStringResource("share.problem.sharedStorageUnavailable.detail")
                .resolved
        case .sharedText(.missingText):
            return LocalizedStringResource("share.problem.missingText.detail").resolved
        case .sharedText(.multipleItems):
            return LocalizedStringResource("share.problem.multipleItems.detail").resolved
        case .sharedText(.unsupportedAttachment):
            return LocalizedStringResource("share.problem.unsupportedAttachment.detail")
                .resolved
        case .sharedText(.unreadableText):
            return LocalizedStringResource("share.problem.unreadableText.detail").resolved
        }
    }
}

/// Where one extension request ends.
///
/// The two acts `NSExtensionContext` performs for the host, taken as a seam so a simulator test can
/// record a run's ending instead of asking a host to dismiss a sheet it cannot see. Production
/// installs `HostRequests`; a test installs a recorder.
@MainActor
protocol ShareRequests: AnyObject {
    /// Return to the writer's app: `completeRequest(returningItems:completionHandler:)` with no
    /// result items, which is what tells the host to dismiss the sheet.
    func complete()

    /// Back out: `cancelRequest(withError:)`, which is what tells the host the writer abandoned the
    /// request.
    func cancel(with error: any Error)
}

/// The production half of `ShareRequests`: the host's own extension context.
///
/// The context is read when the act runs, not when this object is made: UIKit puts the principal
/// view controller into the extension's responder chain only after it has created it, so a context
/// captured at init time could be the nil the chain had not filled in yet.
@MainActor
final class HostRequests: ShareRequests {
    private let context: () -> NSExtensionContext?

    init(_ context: @escaping () -> NSExtensionContext?) {
        self.context = context
    }

    func complete() {
        context()?.completeRequest(returningItems: nil, completionHandler: nil)
    }

    func cancel(with error: any Error) {
        context()?.cancelRequest(withError: error)
    }
}

/// What one Share-extension run resolved to: the session the shared settings and the shared
/// container produced, the lookup surface's coordinator built over it, and the visibility the
/// writer chose in the app.
struct ShareFlow {
    let session: BackendSession
    let coordinator: LookupCoordinator
    let targets: TargetVisibility
}

/// The extension's own composition, reached the same way the app reaches its session: settings read
/// through `SettingsStore`, the database location resolved through `DatabaseLocation` for the same
/// container, and the endpoint validated by `BackendSession.make`.
///
/// There is no second settings file and no second database here on purpose. The two processes share
/// one App Group container and one versioned settings key, so the extension looks up against the
/// backend the writer configured in the app, in the cache the app fills (AC8). When the group is
/// unavailable the extension reports it instead of opening a private store: a lookup on private
/// storage would complete, save a card no one else will ever read, and report sharing a cache it
/// does not share.
@MainActor
enum ShareFlowFactory {
    /// Resolve `storage` into the session and coordinator for this run.
    ///
    /// - Parameters:
    ///   - configuration: the endpoint validator, injected so a test can carry a physical device's
    ///     answers on the simulator it runs on, exactly as `AppModel` does.
    ///   - transport: the transport the session's client runs on, or nil to let the client build its
    ///     own. A test hands in the Debug fixture transport to make the extension's own POST a
    ///     deterministic one.
    ///   - store: the store the run's coordinator writes to, or nil for the container's own SQLite
    ///     store. A test hands in the container's store behind a gate so a completion write can be
    ///     held open, which is what turns "Done waits for the write this run already earned" into an
    ///     assertion rather than a guess about how long a disk write takes. Production passes nothing.
    ///   - isOffline: what this device knows about its own connection, read once per submission.
    ///     Production knows nothing — the same answer `LookupCoordinator`'s own convenience
    ///     initializer gives the app — so an offline verdict arrives from the transport, and the
    ///     cached snapshot beside it is what a known-offline submission answers with.
    static func make(storage: StorageLocations,
                     configuration: BackendSession.EndpointConfiguration =
                         BackendSession.productionConfiguration,
                     transport: URLSession? = nil,
                     store: (any CardStore)? = nil,
                     isOffline: @escaping @MainActor () -> Bool = Self.reachable) throws(ShareProblem)
        -> ShareFlow {
        guard storage.isSharedAcrossProcesses else { throw .sharedStorageUnavailable }

        let settings = SettingsStore(defaults: storage.defaults).load()
        guard let rawEndpoint = settings.baseURL else { throw .backendUnavailable }

        let databaseURL: URL
        do {
            databaseURL = try DatabaseLocation.databaseURL(containerURL: storage.containerURL)
        } catch {
            throw .sharedStorageUnavailable
        }

        // The installation's device token (ticket #359): one `DeviceTokenStore` over
        // `DefaultsDeviceTokenStorage` on the shared defaults suite, which is what the app
        // resolves too — the extension and the app send the one Bearer token, and the first
        // use of either process creates it.
        let deviceToken = DeviceTokenStore(
            storage: DefaultsDeviceTokenStorage(defaults: storage.defaults)).token

        let session: BackendSession
        do {
            let built = try BackendSession.make(rawEndpoint: rawEndpoint,
                                                databaseURL: databaseURL,
                                                configuration: configuration,
                                                session: transport,
                                                deviceToken: deviceToken)
            // An injected store replaces the session's own, so the run's coordinator and the
            // session agree on which store this run writes through.
            if let store {
                session = BackendSession(id: built.id, backendKey: built.backendKey,
                                         client: built.client, store: store)
            } else {
                session = built
            }
        } catch is ClientConfigurationError {
            // The stored address is not usable here. `AppModel` reads the same refusal as
            // "unconfigured" and leaves the text for the writer to fix; this does the same.
            throw .backendUnavailable
        } catch {
            throw .sharedStorageUnavailable
        }

        return ShareFlow(session: session,
                         coordinator: LookupCoordinator(client: session.client,
                                                        store: session.store,
                                                        isOffline: isOffline),
                         targets: settings.targets)
    }

    /// What production knows about the device's connection: nothing known to say otherwise.
    nonisolated static let reachable: @MainActor () -> Bool = { false }
}

/// The Share extension's view controller: the extension's own lifecycle, over the app's own lookup
/// machinery.
///
/// It is the principal class named in `Info.plist`, so it is the whole extension: read what the host
/// shared (`SharedTextLoader`), resolve the shared settings and container into a session
/// (`ShareFlowFactory`), and host the lookup screen in a `UIHostingController`. The extension is a
/// separate process from the app, so nothing here shares a coordinator or a session with it — the
/// two share the settings value and the SQLite file, and everything else each one builds for itself.
///
/// # What ends the run
///
/// Two acts, both taking the writer back to their app: **Done** calls
/// `completeRequest(returningItems:completionHandler:)`, and **Cancel** calls
/// `cancelRequest(withError:)`. Either one retires the active lookup first, and retirement happens
/// at most once per run — a run that reaches Done with a provisional card on screen leaves that
/// preview as content it never persisted, because `LookupCoordinator` writes only for a lookup that
/// actually completed (AC11). Both acts wait for a completion write the run already claimed before
/// telling the host, because this process ends with the request and a write cut off by that ending
/// would lose the history row the writer earned. The host can also take the sheet away itself, which
/// is what `viewDidDisappear` covers.
///
/// # Injected for the simulator
///
/// `storage`, `transport`, `configuration`, `store` and `isOffline` come from the initialisers:
/// production resolves the App Group, lets the client build its transport and writes to the
/// container's own SQLite store; a test hands in one common container so two store instances really
/// are two views of one file, the fixture transport makes the extension's POST a known exchange, and
/// a store behind a gate holds a completion write open so the run's ending can be shown to wait for
/// it. `requests` is the seam that records where the run ended, and `sharedItems` is how a test
/// states what the host shared.
final class ShareViewController: UIViewController {
    /// Where this run's two terminal acts go. Production installs `HostRequests`, which reads the
    /// view controller's own extension context when the act runs; a simulator test installs a
    /// recorder so "Done called completeRequest" is an assertion in the test process.
    ///
    /// Optional because the production host needs the controller, and `self` is not available until
    /// `super.init` has run: it is set in the same breath, so nil only ever means "this controller
    /// has not finished being made", and an act on a run with no host goes nowhere.
    var requests: ShareRequests?

    /// The storage this run resolves its settings and database from. Production answers
    /// `DatabaseLocation.resolveStorage()`; a test injects one container shared with the "app"
    /// store it reads back.
    let storage: StorageLocations

    /// The endpoint validator, the transport and the store the session is built with, all injected
    /// for tests: production resolves the endpoint and the container's own SQLite store, and never
    /// reads these three back.
    private let configuration: BackendSession.EndpointConfiguration
    private let transport: URLSession?
    private let store: (any CardStore)?
    private let isOffline: @MainActor () -> Bool

    /// The items to read the shared text from. A test sets them before the view loads; production
    /// leaves them nil and reads the host's `inputItems`, which is where the share sheet puts them.
    var sharedItems: [NSExtensionItem]?

    /// What this run resolved to look up with, once the shared settings and container are in hand —
    /// and nil for a run that has nothing to look up with, which is what `problem` then says.
    private(set) var flow: ShareFlow?

    /// The text the writer shared, once it has been read: what the phrase field starts from.
    private(set) var sharedText: String?

    /// Why there is no lookup to show: the device has nothing configured, the shared container is
    /// not available, or the share carried nothing usable.
    private(set) var problem: ShareProblem?

    /// The one hosting controller this controller owns, replaced when the screen it shows changes.
    /// Read-only outside the class so a test can reach the screen the run installed — and check that
    /// replacing a screen leaves exactly one.
    private(set) var hosted: UIHostingController<AnyView>?

    /// Whether this run's lookup has already been retired, so Done, Cancel and a host-side
    /// dismissal cannot each cancel the same request.
    private var hasRetiredWork = false

    /// The error the host is told when the writer backs out: the standard user-cancelled error, in
    /// the domain `cancelRequest(withError:)` expects.
    static let cancellationError = NSError(domain: NSCocoaErrorDomain,
                                           code: NSUserCancelledError,
                                           userInfo: nil)

    /// The designated initialiser: everything this run needs, so a test can state the whole
    /// environment of a share instead of approximating it with process-wide defaults.
    init(storage: StorageLocations,
         configuration: @escaping BackendSession.EndpointConfiguration =
             BackendSession.productionConfiguration,
         transport: URLSession? = nil,
         store: (any CardStore)? = nil,
         isOffline: @escaping @MainActor () -> Bool = ShareFlowFactory.reachable) {
        self.storage = storage
        self.configuration = configuration
        self.transport = transport
        self.store = store
        self.isOffline = isOffline
        super.init(nibName: nil, bundle: nil)
        self.requests = HostRequests { [weak self] in self?.extensionContext }
    }

    /// The initialiser UIKit uses for a principal class named in `NSExtensionPrincipalClass`: the
    /// production answers, resolved from the process's own container.
    override init(nibName nibNameOrNil: String?, bundle nibBundleOrNil: Bundle?) {
        self.storage = DatabaseLocation.resolveStorage()
        self.configuration = BackendSession.productionConfiguration
        self.transport = nil
        self.store = nil
        self.isOffline = ShareFlowFactory.reachable
        super.init(nibName: nibNameOrNil, bundle: nibBundleOrNil)
        self.requests = HostRequests { [weak self] in self?.extensionContext }
    }

    required convenience init?(coder: NSCoder) {
        self.init(storage: DatabaseLocation.resolveStorage())
    }

    // MARK: - The run

    /// Read the shared text and resolve the shared storage, then show whichever screen the two
    /// answers say.
    ///
    /// The order is what AC6 asks for: the settings read and the text read are both local, and no
    /// request goes out until the writer presses Look up. Resolving the run first is also the
    /// cheap failure first — a device with no backend has nothing to load the text *for*.
    override func viewDidLoad() {
        super.viewDidLoad()

        let flow: ShareFlow
        do {
            flow = try ShareFlowFactory.make(storage: storage,
                                             configuration: configuration,
                                             transport: transport,
                                             store: store,
                                             isOffline: isOffline)
        } catch {
            presentProblem(error)
            return
        }
        self.flow = flow

        Task { @MainActor [weak self] in
            guard let self else { return }
            // Read the host's items here rather than passing them in: an `NSExtensionItem` is a
            // plain ObjC class and the task is a `@Sendable` closure, so the array has to be made
            // inside the task's own isolation to move without a data-race warning. What it reads is
            // the same thing either way — the test's `sharedItems`, or the share sheet's own items.
            let items = self.sharedItems ?? ((self.extensionContext?.inputItems as? [NSExtensionItem]) ?? [])
            do {
                let text = try await SharedTextLoader.load(from: items)
                self.sharedText = text
                self.presentLookup(initialPhrase: text, flow: flow)
            } catch let failure as SharedTextError {
                self.presentProblem(.sharedText(failure))
            } catch {
                // The loader types every answer it knows; anything else is the same dead end for
                // the writer — the text did not come through.
                self.presentProblem(.sharedText(.unreadableText))
            }
        }
    }

    /// Retirement on the paths no button runs: the host took the sheet away.
    ///
    /// Unconditional, because this extension has exactly one screen and no navigation: a Share
    /// view controller that has disappeared is at the end of its run whichever way it got there, so
    /// a drag-down that never touched either button retires the lookup just the same. The guard
    /// inside `retireActiveWorkOnce` is what keeps the button paths and this one from each cancelling
    /// the same request.
    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        retireActiveWorkOnce()
    }

    // MARK: - The two ways out

    /// Done: retire whatever is still running, then hand the request back to the host — once a
    /// completion write this run already earned has reached storage.
    ///
    /// The wait is what the extension needs and the app does not: retirement leaves a claimed write
    /// running (see `retireActiveWorkOnce`), and this process does not outlive its own request. The
    /// host may suspend or terminate the extension as soon as it is told the run ended, which would
    /// lose the card and the history row the writer just earned — and a write cut off mid-flight can
    /// leave a lock held on the SQLite file the app shares. So a save that is still running is
    /// awaited on the main actor before the act runs. A run with nothing to save answers nil and
    /// acts in this same turn, which is every run that ends during generation or before a card.
    func finishWithCompletion() {
        let pendingSave = flow?.coordinator.pendingCompletionSave
        retireActiveWorkOnce()
        guard let pendingSave else {
            requests?.complete()
            return
        }
        Task { @MainActor [weak self] in
            _ = await pendingSave.value
            // A controller that is already gone has no host left to answer.
            self?.requests?.complete()
        }
    }

    /// Cancel: retire whatever is still running, then tell the host the writer backed out — again
    /// only after a write this run already claimed has committed, for the same reason Done waits.
    ///
    /// Backing out after a card arrived is a real order of events: the writer pressed Cancel while
    /// the row was on its way to the store. Cancelling the request never cancels that write, so the
    /// run also waits for it rather than being suspended underneath it.
    func finishWithCancellation() {
        let pendingSave = flow?.coordinator.pendingCompletionSave
        retireActiveWorkOnce()
        guard let pendingSave else {
            requests?.cancel(with: Self.cancellationError)
            return
        }
        Task { @MainActor [weak self] in
            _ = await pendingSave.value
            self?.requests?.cancel(with: Self.cancellationError)
        }
    }

    /// Stop this run's lookup, at most once however many doors are walked through.
    ///
    /// Retirement is `LookupCoordinator.cancel()`, which retires the request and its cache read and
    /// leaves a provisional preview unpersisted. A write a completed lookup already claimed is not
    /// cancelled — that row belongs to the lookup that earned it — so Done a moment after a card
    /// arrives does not lose the history entry the writer just earned.
    private func retireActiveWorkOnce() {
        guard !hasRetiredWork else { return }
        hasRetiredWork = true
        flow?.coordinator.cancel()
    }

    // MARK: - Screens

    /// The lookup screen, over the run's own coordinator and the visibility the app stores beside
    /// the backend.
    private func presentLookup(initialPhrase: String, flow: ShareFlow) {
        install(ShareLookupView(initialPhrase: initialPhrase,
                                coordinator: flow.coordinator,
                                targets: flow.targets,
                                onDone: finishWithCompletion,
                                onCancel: finishWithCancellation))
    }

    /// The screen for a run with no lookup: the reason, and Done.
    private func presentProblem(_ problem: ShareProblem) {
        self.problem = problem
        install(ShareProblemView(problem: problem, onDone: finishWithCompletion))
    }

    /// Show `content` in this controller's own hosting controller, replacing whatever it showed.
    ///
    /// The child-controller dance is the ordinary one, because a `UIHostingController` is a view
    /// controller: adding it as a child keeps the appearance callbacks honest, and pinning its view
    /// to the container's edges is what fills the sheet at any size. Only one hosting controller is
    /// ever installed, so the text-read failure that replaces a loading screen leaves exactly one
    /// SwiftUI tree behind.
    private func install(_ content: some View) {
        hosted?.willMove(toParent: nil)
        hosted?.view.removeFromSuperview()
        hosted?.removeFromParent()

        let hosting = UIHostingController(rootView: AnyView(content))
        addChild(hosting)
        hosting.view.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(hosting.view)
        NSLayoutConstraint.activate([
            hosting.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            hosting.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            hosting.view.topAnchor.constraint(equalTo: view.topAnchor),
            hosting.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        hosting.didMove(toParent: self)
        hosted = hosting
    }
}
