import AuthenticationServices
import CryptoKit
import Foundation
import Observation
import PhraseMatchCore
import Security
import UIKit

// GH-313 (part of #57): the iOS account session — the iPhone half of the
// pattern Android's `AccountSessionManager` (#255) and `AccountSection`
// (#257) already ship, on top of the shared Swift `IdentityClient` (#311).
//
// One session owner per backend, keyed by the normalized backend key so two
// backends never share a credential. The session is stored in the Keychain,
// not in defaults: like Android's `KeystoreSessionCredentialStore`, the
// credential never lands in a settings file. Sign-in walks the backend's own
// route order — reuse or create the anonymous session, mint a nonce, hand the
// nonce to the injected ID-token provider, exchange the credential and the ID
// token — and a failure leaves the stored session exactly as it was, with one
// exception: a `401` from the nonce route means the backend no longer knows
// the credential this device holds, so that credential is cleared.
//
// The ID-token provider is injected so CI needs no Google account: the
// production provider (`GoogleIdTokenProvider`) runs Google Sign-In over
// `ASWebAuthenticationSession` carrying the server's nonce, and a test hands
// in a fake that answers whatever nonce it is given.
//
// This file compiles into the Share extension too (the `Shared` folder is a
// synchronized group of both targets); nothing here names an app-target type,
// and the extension simply never constructs one.

// MARK: - The stored session

/// One backend's stored session, exactly as the app keeps it: the persisted
/// shape of what the backend's identity routes issued. Mirrors Android's
/// `StoredSession`, except that the expiry is a `Date` — the shared Swift
/// client decodes `expiresAt` through `WireDate` already, so keeping the
/// instant is the module's own convention rather than a re-parse of a string.
struct IOSStoredSession: Codable, Equatable, Sendable {
    /// The principal the session resolves to.
    var principalId: String
    /// The opaque session credential.
    var credential: String
    /// When the session stops being valid; the backend's sessions are valid
    /// *until* this instant, so an instant equal to "now" is already gone.
    var expiresAt: Date
    /// True only for a session the Google exchange issued: the signed-in
    /// state names this and nothing else.
    var isAccount: Bool
}

/// Thrown by the credential stores when the Keychain itself refuses.
enum IOSAccountSessionStoreError: Error, Equatable, Sendable {
    /// A Keychain operation answered with an OSStatus other than success or
    /// "item not found".
    case keychain(OSStatus)
    /// A stored value could not be decoded into an ``IOSStoredSession``.
    case undecodable(String)
}

/// The store of one session per backend. The seam lets a test run the whole
/// flow over an in-memory store; the production store is the Keychain.
protocol IOSAccountSessionStore: Sendable {
    /// The session stored for `backendKey`, or nil when nothing is stored
    /// for it.
    func read(backendKey: String) throws -> IOSStoredSession?
    /// Stores `session` as the session for `backendKey`, replacing whatever
    /// was stored for that key before.
    func write(backendKey: String, session: IOSStoredSession) throws
    /// Removes the session stored for `backendKey`, if any.
    func clear(backendKey: String) throws
}

/// The production store: one generic-password Keychain item per backend,
/// keyed by the normalized backend key under one service. The item is
/// readable after the first unlock so a background refresh can present the
/// credential, and it stays on this device only — like Android's Keystore
/// store, the credential is not part of a backup.
struct KeychainAccountSessionStore: IOSAccountSessionStore {
    /// The Keychain service every item of this store lives under. Tests pass
    /// a unique service so no test reads another's items.
    let service: String

    init(service: String = "dev.phrasematch.ios.account-session") {
        self.service = service
    }

    func read(backendKey: String) throws -> IOSStoredSession? {
        var result: CFTypeRef?
        let status = SecItemCopyMatching([
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: backendKey,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ] as CFDictionary, &result)
        switch status {
        case errSecSuccess:
            guard let data = result as? Data else {
                throw IOSAccountSessionStoreError.undecodable("the Keychain answer carried no data")
            }
            do {
                return try JSONDecoder().decode(IOSStoredSession.self, from: data)
            } catch {
                throw IOSAccountSessionStoreError.undecodable(String(describing: error))
            }
        case errSecItemNotFound:
            return nil
        default:
            throw IOSAccountSessionStoreError.keychain(status)
        }
    }

    func write(backendKey: String, session: IOSStoredSession) throws {
        let data = try JSONEncoder().encode(session)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: backendKey,
        ]
        let attributes: [String: Any] = [
            kSecValueData as String: data,
            // Device-only, as the store's documentation promises: an
            // `AfterFirstUnlock` item is included in a backup, the
            // `ThisDeviceOnly` variant is not.
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        // An update of an existing item, or an add when there is none: the
        // Keychain has no upsert, and a plain add over an existing item
        // fails with a duplicate.
        let updateStatus = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        switch updateStatus {
        case errSecSuccess:
            return
        case errSecItemNotFound:
            var item = query
            for (key, value) in attributes { item[key] = value }
            let addStatus = SecItemAdd(item as CFDictionary, nil)
            guard addStatus == errSecSuccess else {
                throw IOSAccountSessionStoreError.keychain(addStatus)
            }
        default:
            throw IOSAccountSessionStoreError.keychain(updateStatus)
        }
    }

    func clear(backendKey: String) throws {
        let status = SecItemDelete([
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: backendKey,
        ] as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw IOSAccountSessionStoreError.keychain(status)
        }
    }
}

// MARK: - The ID-token provider seam

/// Hands the backend's single-use sign-in nonce to the identity provider and
/// returns the Google ID token minted for it. The one piece of the exchange a
/// CI test replaces with a fake: the provider decides nothing about the
/// session, and the session owner decides nothing about how the token is
/// obtained.
protocol IOSIdTokenProviding: Sendable {
    func idToken(nonce: String) async throws -> String
}

/// The production provider: Google Sign-In over `ASWebAuthenticationSession`,
/// carrying the server's nonce and this build's Google client id. This is the
/// installed-app OAuth contract: the authorization-code flow with PKCE
/// (`response_type=code` and an S256 `code_challenge` of a random verifier),
/// then a token request presenting the code and the verifier without a client
/// secret — an installed app has no secret to keep. The nonce travels as the
/// OAuth `nonce` parameter, so the `nonce` claim of the ID token the token
/// endpoint returns is exactly the nonce the backend minted — the claim the
/// backend's verifier reads and the exchange spends.
///
/// The user closing the sheet without choosing an account is a cancellation,
/// not a failure, and surfaces as ``ProviderError/cancelled``; the caller
/// shows nothing for it, the way Android's view model shows nothing for
/// `GoogleSignInCancelled`.
struct GoogleIdTokenProvider: IOSIdTokenProviding {
    /// This build's Google OAuth client id, the exchange's audience.
    let clientId: String

    enum ProviderError: Error, Equatable, Sendable {
        /// The user closed the sign-in sheet: nothing failed, nothing to show.
        case cancelled
        /// The callback carried no authorization `code` — or the sheet never
        /// started, so no callback is coming at all.
        case missingAuthorizationCode
        /// The callback's `state` was not the one this request sent.
        case stateMismatch
        /// Google answered with its own `error` parameter.
        case googleError(String)
        /// Google's token endpoint refused the code exchange with a status
        /// outside 2xx and a body carrying no JSON `error`.
        case tokenExchangeFailed(Int)
        /// The token endpoint's answer carried no `id_token`.
        case missingIdToken
    }

    static let authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth"

    /// The token endpoint the code exchange POSTs to. An installed app
    /// authenticates with its PKCE verifier alone — no client secret.
    static let tokenEndpoint = URL(string: "https://oauth2.googleapis.com/token")!

    /// The callback scheme for an installed iOS app: Google registers the
    /// *reversed* client id — for `123-abc.apps.googleusercontent.com` the
    /// scheme is `com.googleusercontent.apps.123-abc`. The client id without
    /// its Google suffix travels verbatim after the prefix. The OAuth
    /// `client_id` parameter keeps the full client id.
    static func callbackScheme(clientId: String) -> String {
        let suffix = ".apps.googleusercontent.com"
        let reversedBase = clientId.hasSuffix(suffix)
            ? String(clientId.dropLast(suffix.count))
            : clientId
        return "com.googleusercontent.apps.\(reversedBase)"
    }

    /// The authorization request URL: the installed-app authorization-code
    /// flow (`response_type=code`) with PKCE — the S256 `code_challenge` of
    /// the verifier this sign-in will present to the token endpoint — the raw
    /// server nonce as the `nonce` parameter, and one random `state` the
    /// callback must echo back.
    static func authorizationURL(clientId: String,
                                 nonce: String,
                                 state: String,
                                 codeVerifier: String) -> URL {
        var components = URLComponents(string: authorizationEndpoint)!
        components.queryItems = [
            URLQueryItem(name: "client_id", value: clientId),
            URLQueryItem(name: "redirect_uri",
                         value: "\(callbackScheme(clientId: clientId)):/oauth2redirect"),
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "code_challenge", value: codeChallenge(for: codeVerifier)),
            URLQueryItem(name: "code_challenge_method", value: "S256"),
            URLQueryItem(name: "scope", value: "openid email"),
            URLQueryItem(name: "nonce", value: nonce),
            URLQueryItem(name: "state", value: state),
            URLQueryItem(name: "prompt", value: "select_account"),
        ]
        return components.url!
    }

    /// The PKCE `code_challenge`: the verifier's SHA-256 digest, base64url
    /// encoded without padding — RFC 7636's S256 method.
    static func codeChallenge(for verifier: String) -> String {
        Data(SHA256.hash(data: Data(verifier.utf8)))
            .base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// A fresh random code verifier: 32 random bytes in the base64url alphabet
    /// (43 characters), inside RFC 7636's 43–128-character unreserved range.
    static func makeCodeVerifier() -> String {
        Data((0..<32).map { _ in UInt8.random(in: 0...255) })
            .base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// The token request: the `authorization_code` grant, the callback's
    /// `code`, this sign-in's verifier, the client id, and the same
    /// `redirect_uri` the authorization URL used — and no client secret, the
    /// installed app's proof being the verifier itself. Google binds the
    /// issued code to that redirect URI, so the token POST must repeat it.
    static func tokenRequest(clientId: String, code: String, codeVerifier: String) -> URLRequest {
        var components = URLComponents()
        components.queryItems = [
            URLQueryItem(name: "grant_type", value: "authorization_code"),
            URLQueryItem(name: "code", value: code),
            URLQueryItem(name: "code_verifier", value: codeVerifier),
            URLQueryItem(name: "client_id", value: clientId),
            URLQueryItem(name: "redirect_uri",
                         value: "\(callbackScheme(clientId: clientId)):/oauth2redirect"),
        ]
        var request = URLRequest(url: tokenEndpoint)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.httpBody = components.percentEncodedQuery?.data(using: .utf8)
        return request
    }

    func idToken(nonce: String) async throws -> String {
        let state = UUID().uuidString
        let codeVerifier = Self.makeCodeVerifier()
        let authorizationURL = Self.authorizationURL(clientId: clientId,
                                                     nonce: nonce,
                                                     state: state,
                                                     codeVerifier: codeVerifier)
        let callbackURL: URL = try await withCheckedThrowingContinuation { continuation in
            // The UIKit session work runs on the main actor; the retainers
            // keep the session and its context provider alive until the
            // completion fires — `ASWebAuthenticationSession` holds its
            // presentation-context provider weakly, and nothing else retains
            // either once this function suspends.
            Task { @MainActor in
                let sessionRetainer = ValueRetainer<ASWebAuthenticationSession?>(nil)
                let anchorRetainer =
                    ValueRetainer<ASWebAuthenticationPresentationContextProviding?>(nil)
                // Both the completion handler and the `start()` answer run on
                // the main actor, so this flag is the single guard against
                // resuming the continuation twice.
                let resumed = ValueRetainer<Bool>(false)
                let session = ASWebAuthenticationSession(
                    url: authorizationURL,
                    callbackURLScheme: Self.callbackScheme(clientId: clientId)
                ) { callback, error in
                    guard !resumed.value else { return }
                    resumed.value = true
                    sessionRetainer.value = nil
                    anchorRetainer.value = nil
                    if let error {
                        if (error as? ASWebAuthenticationSessionError)?.code == .canceledLogin {
                            continuation.resume(throwing: ProviderError.cancelled)
                        } else {
                            continuation.resume(throwing: error)
                        }
                        return
                    }
                    guard let callback else {
                        continuation.resume(throwing: ProviderError.missingAuthorizationCode)
                        return
                    }
                    continuation.resume(returning: callback)
                }
                let anchor = GoogleSignInPresentationAnchor()
                sessionRetainer.value = session
                anchorRetainer.value = anchor
                session.presentationContextProvider = anchor
                if !session.start() {
                    // The session never started, so its completion handler is
                    // not coming: release the retainers and resume here rather
                    // than suspending forever with the button disabled. No
                    // callback means no code.
                    sessionRetainer.value = nil
                    anchorRetainer.value = nil
                    if !resumed.value {
                        resumed.value = true
                        continuation.resume(throwing: ProviderError.missingAuthorizationCode)
                    }
                }
            }
        }
        let code = try Self.authorizationCode(fromCallback: callbackURL, expectedState: state)
        let (data, response) = try await URLSession.shared.data(
            for: Self.tokenRequest(clientId: clientId, code: code, codeVerifier: codeVerifier))
        let status = (response as? HTTPURLResponse)?.statusCode ?? -1
        guard (200..<300).contains(status) else {
            // A refusal that names its cause is that cause; any other non-2xx
            // keeps its status.
            if let error = Self.tokenError(in: data) {
                throw ProviderError.googleError(error)
            }
            throw ProviderError.tokenExchangeFailed(status)
        }
        return try Self.idToken(fromTokenResponse: data)
    }

    /// The authorization `code` out of the callback URL: the code flow answers
    /// with the code in the query (a fragment is also read, so a redirect that
    /// carries Google's `error` there reads the same way), the `state` must be
    /// the one this request sent, and Google's own `error` parameter is that
    /// error.
    static func authorizationCode(fromCallback callbackURL: URL,
                                  expectedState: String) throws -> String {
        let components = URLComponents(url: callbackURL, resolvingAgainstBaseURL: false)
        let queryItems = Self.queryItems(from: components?.percentEncodedQuery)
        let items = queryItems.isEmpty
            ? Self.queryItems(from: components?.percentEncodedFragment)
            : queryItems
        if let error = items["error"], !error.isEmpty {
            throw ProviderError.googleError(error)
        }
        guard let state = items["state"], state == expectedState else {
            throw ProviderError.stateMismatch
        }
        guard let code = items["code"], !code.isEmpty else {
            throw ProviderError.missingAuthorizationCode
        }
        return code
    }

    /// Google's own `error` parameter from a token endpoint answer, if any.
    private static func tokenError(in data: Data) -> String? {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let error = object["error"] as? String, !error.isEmpty else { return nil }
        return error
    }

    /// The `id_token` out of the token endpoint's JSON answer.
    static func idToken(fromTokenResponse data: Data) throws -> String {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let token = object["id_token"] as? String, !token.isEmpty else {
            throw ProviderError.missingIdToken
        }
        return token
    }

    /// One `a=b&c=d` pair list, percent-decoded, from an encoded string.
    private static func queryItems(from encoded: String?) -> [String: String] {
        guard let encoded, !encoded.isEmpty else { return [:] }
        var items: [String: String] = [:]
        for pair in encoded.split(separator: "&") {
            let parts = pair.split(separator: "=", maxSplits: 1)
            guard parts.count == 2 else { continue }
            let key = parts[0].removingPercentEncoding ?? String(parts[0])
            let value = parts[1].removingPercentEncoding ?? String(parts[1])
            items[key] = value
        }
        return items
    }
}

/// A mutable box that outlives the scope that filled it, so a value another
/// API holds only weakly stays alive until this code releases it.
private final class ValueRetainer<Value>: @unchecked Sendable {
    var value: Value
    init(_ value: Value) { self.value = value }
}

/// The window the Google sign-in sheet is presented over: the key window of
/// the first connected window scene, or an empty anchor when no scene is
/// connected at all. The Share extension has no `UIApplication.shared` of its
/// own (`PHRASEMATCH_SHARE_TARGET` keeps that read out of it, the way
/// `BackendSession` keeps its fixture seam out), and it never signs in anyway.
@MainActor
private final class GoogleSignInPresentationAnchor: NSObject,
    ASWebAuthenticationPresentationContextProviding {
    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        #if !PHRASEMATCH_SHARE_TARGET
        for scene in UIApplication.shared.connectedScenes {
            guard let windowScene = scene as? UIWindowScene else { continue }
            if let keyWindow = windowScene.windows.first(where: { $0.isKeyWindow }) {
                return keyWindow
            }
            if let firstWindow = windowScene.windows.first {
                return firstWindow
            }
        }
        #endif
        return ASPresentationAnchor()
    }
}

// MARK: - The Google client id

/// Where this build's Google client id comes from: the `PMGoogleClientID`
/// Info.plist key, empty by default — a build that carries no client id says
/// sign-in is not configured rather than failing at the exchange.
///
/// A Debug launch can override it with the launch-argument pair
/// `-PMGoogleClientID <value>`, the way `SettingsStore` carries a settings
/// override: a UI test states the client id its launch needs instead of
/// inheriting the build's, and an empty override is how a test states an
/// unconfigured build. Like every launch argument it dies with the process.
enum GoogleClientId {
    static let infoPlistKey = "PMGoogleClientID"
    static let launchArgumentFlag = "-PMGoogleClientID"

    /// The client id this process should use: the launch-argument override in
    /// a Debug build when one is present, the build's Info.plist value
    /// otherwise, and empty when the build carries no key.
    static func current(arguments: [String] = ProcessInfo.processInfo.arguments) -> String {
        #if DEBUG
        if let override = launchArgumentOverride(in: arguments) {
            return override
        }
        #endif
        return (Bundle.main.object(forInfoDictionaryKey: infoPlistKey) as? String) ?? ""
    }

    /// The value after the last occurrence of ``launchArgumentFlag``, or nil
    /// when it has none. A repeated flag resolves to its last occurrence, the
    /// way every other launch argument in this app does.
    static func launchArgumentOverride(in arguments: [String]) -> String? {
        guard let found = arguments.lastIndex(of: launchArgumentFlag),
              found + 1 < arguments.count else {
            return nil
        }
        return arguments[found + 1]
    }
}

// MARK: - The session owner

/// The one owner of this device's session on one backend (GH-313): the iOS
/// counterpart of Android's `AccountSessionManager`, over the shared Swift
/// `IdentityClient` and a Keychain store keyed by the backend.
///
/// ## What it guarantees
///
/// A stored session is reused while it is still live — its `expiresAt` is
/// after now — and no request is made to reuse it; an expired or absent
/// session is replaced by a fresh anonymous one, stored as this installation's
/// (`isAccount = false`). Nothing runs at launch: the owner is constructed
/// when a screen needs it, and it reads the store once, synchronously.
///
/// `signIn` walks the backend's own route order on the session the store
/// settled on: mint a nonce, hand it to the injected ID-token provider,
/// exchange the credential and the ID token, and store the account session the
/// backend answers with (`isAccount = true`). Every failure leaves the stored
/// session exactly as it was and raises ``hasFailed`` — a rejected exchange
/// keeps the session the user can still keep using — with one exception: a
/// `401` from the nonce route means the backend no longer knows the credential
/// this device holds, so that credential is cleared and the next sign-in
/// starts a new anonymous session. A store *read failure* is a failure like
/// any other: only a successful nil read, an expired session or an
/// undecodable stored item counts as absent, so a transient Keychain error
/// cannot overwrite a credential that may still be live. Nothing is retried
/// here: each route is called at most once per `signIn`.
///
/// A `409 account_deletion_pending` from the exchange is the restore offer
/// (GH-299). The restore dialog is out of this ticket's scope, so the offer
/// surfaces as the generic failure like any other refusal, with the stored
/// session untouched.
///
/// ## State
///
/// ``isSignedIn`` names a stored session and nothing else: only a stored,
/// unexpired session whose principal is an account. A stored anonymous
/// credential, an expired account session, and having no session at all are
/// all signed out.
@MainActor
@Observable
final class IOSAccountSession {
    /// This owner's backend: the normalized base URL's absolute string, the
    /// same key the card cache and every other session-scoped store use.
    let backendKey: String

    /// The identity client of this backend, built from the same validated
    /// endpoint the backend session runs on.
    private let identityClient: IdentityClient

    /// The Keychain-backed store of this backend's session.
    private let store: any IOSAccountSessionStore

    /// The session the store holds for this backend, or nil when it holds
    /// none. Republished by every method that settles one, so it can only
    /// describe a session that is actually stored.
    private(set) var storedSession: IOSStoredSession?

    /// True while a `signIn` is walking the exchange.
    private(set) var isSigningIn = false

    /// True when the last `signIn` ended in a failure. Cleared when the next
    /// attempt starts, exactly as Android's view model clears `failed`.
    private(set) var hasFailed = false

    /// Called, awaited, after a successful sign-in has written the account
    /// session — for example to drop cached server history that belongs to
    /// a previous sign-in state.
    var onSignedIn: (@MainActor () async -> Void)?

    /// True only for a stored, unexpired session that belongs to an account:
    /// the signed-in state the Settings screen announces, and nothing an
    /// anonymous credential can reach.
    var isSignedIn: Bool {
        guard let storedSession, storedSession.isAccount else { return false }
        return isLive(storedSession)
    }

    init(backendKey: String,
         identityClient: IdentityClient,
         store: any IOSAccountSessionStore) {
        self.backendKey = backendKey
        self.identityClient = identityClient
        self.store = store
        // The stored session is read once, synchronously: an unreadable or
        // absent value is the signed-out state, not a failure.
        if let stored = try? store.read(backendKey: backendKey) {
            self.storedSession = stored
        }
    }

    /// The production construction: an identity client on this backend's own
    /// validated endpoint — the same mobile policy and deadlines the backend
    /// session runs on — over the Keychain store.
    ///
    /// - Throws: whatever the endpoint validation and the client construction
    ///   throw; a backend key that normalizes already answers, so a throw here
    ///   means the store or the environment is broken, and the caller treats a
    ///   nil owner as the section's disabled state.
    static func make(backendKey: String,
                     store: any IOSAccountSessionStore = KeychainAccountSessionStore(),
                     deviceToken: DeviceTokenProvider? = nil)
        throws -> IOSAccountSession {
        let configuration = try BackendSession.productionConfiguration(backendKey)
        return IOSAccountSession(backendKey: backendKey,
                                 identityClient: try IdentityClient(configuration: configuration,
                                                                     deviceToken: deviceToken),
                                 store: store)
    }

    /// The credential of a live *account* session, or nil — with no
    /// anonymous fallback and no request (ticket #398). A stored anonymous
    /// session and an expired account session both answer nil; a thrown
    /// store read also answers nil, so a transient Keychain error submits
    /// the lookup anonymously instead of failing it.
    func accountCredential() -> String? {
        guard let stored = try? store.read(backendKey: backendKey) else { return nil }
        storedSession = stored
        guard stored.isAccount, isLive(stored) else { return nil }
        return stored.credential
    }

    /// Drop the stored session, but only when `credential` is the one
    /// stored (ticket #398): a 401 on a submit that presented a stale
    /// credential must not clear a newer session stored since. A matching
    /// credential clears the store and the in-memory session; any other
    /// value changes nothing.
    func invalidate(credential: String) {
        guard let stored = try? store.read(backendKey: backendKey),
              stored.credential == credential else { return }
        try? store.clear(backendKey: backendKey)
        storedSession = nil
    }

    /// The ticket's interface entry point: sign in over the production
    /// Google provider for this build's client id. The injectable overload
    /// below is the same exchange with a test-supplied provider.
    func signIn() async {
        await signIn(idTokenProvider: GoogleIdTokenProvider(clientId: GoogleClientId.current()))
    }

    /// Turn this backend's session into the caller's account session, walking
    /// the backend's own route order over `idTokenProvider`.
    ///
    /// Any failure ends in ``hasFailed`` with the stored session untouched;
    /// the one exception is the nonce route's `401`, which clears the stored
    /// credential because the backend no longer recognizes it. A caller
    /// cancellation — the abandoned task or the user closing the Google
    /// sheet — is not a failure and sets nothing.
    func signIn(idTokenProvider: any IOSIdTokenProviding) async {
        guard !isSigningIn else { return }
        isSigningIn = true
        hasFailed = false
        do {
            let base = try await obtainBaseSession()

            let nonce: IssuedNonce
            do {
                nonce = try await identityClient.googleNonce(credential: base.credential)
            } catch IdentityClientError.unauthorized {
                // The backend does not know this credential any more, so it is
                // dropped; the next sign-in mints a fresh anonymous one. The
                // failure still surfaces like any other.
                try? store.clear(backendKey: backendKey)
                storedSession = nil
                throw IdentityClientError.unauthorized
            }

            // A failure here — a 401 included — keeps the session the user
            // already has: only the nonce route's 401 clears anything, and
            // the exchange is not retried.
            let idToken = try await idTokenProvider.idToken(nonce: nonce.nonce)
            let issued = try await identityClient.exchangeGoogle(credential: base.credential,
                                                                 idToken: idToken)
            let account = IOSStoredSession(principalId: issued.principalId,
                                           credential: issued.credential,
                                           expiresAt: issued.expiresAt,
                                           isAccount: true)
            try store.write(backendKey: backendKey, session: account)
            storedSession = account
            await onSignedIn?()
        } catch is CancellationError {
            // The task was abandoned: not a failure, nothing to show.
        } catch let error as GoogleIdTokenProvider.ProviderError where error == .cancelled {
            // The user closed the Google sheet: a cancellation, not a
            // failure — the provider's documentation promises the caller
            // shows nothing for it, the way Android shows nothing for
            // `GoogleSignInCancelled`.
        } catch {
            hasFailed = true
        }
        isSigningIn = false
    }

    // MARK: - The locked paths

    /// The live stored session, or a fresh anonymous one: the store is read
    /// first, so a session another process stored is reused rather than
    /// replaced, and only an expired or absent session costs a request.
    ///
    /// A Keychain *failure* is not an absence: it propagates, so `signIn`
    /// raises `hasFailed` and writes nothing rather than replacing a
    /// credential that may still be live with one minted over a transient
    /// read error. Only a successful nil read, an expired session, or an
    /// undecodable (corrupt) item counts as absent and lets the fresh
    /// session replace it.
    private func obtainBaseSession() async throws -> IOSStoredSession {
        do {
            if let stored = try store.read(backendKey: backendKey) {
                storedSession = stored
                if isLive(stored) { return stored }
            }
        } catch IOSAccountSessionStoreError.undecodable {
            // A corrupt item counts as absent: the fresh session below replaces it.
        }
        let issued = try await identityClient.createAnonymous()
        let created = IOSStoredSession(principalId: issued.principalId,
                                       credential: issued.credential,
                                       expiresAt: issued.expiresAt,
                                       isAccount: false)
        try store.write(backendKey: backendKey, session: created)
        storedSession = created
        return created
    }

    /// True while the session's expiry still lies ahead of now: the backend's
    /// sessions are valid *until* `expiresAt`, so an instant equal to now is
    /// not live.
    private func isLive(_ session: IOSStoredSession) -> Bool {
        session.expiresAt > Date()
    }
}