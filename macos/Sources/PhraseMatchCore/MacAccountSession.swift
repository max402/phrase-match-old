import Foundation
import Security

// GH-312 (part of #3): the Mac session owner, mirroring Android's
// `AccountSessionManager` on top of GH-311's `IdentityClient`.
//
// One session per backend, kept in the Keychain across restarts and turned
// into an account by the Google exchange — never a new visitor per app
// start. The session is created lazily: nothing here runs at app start, and
// lookups work without a session at all. A stored session is reused while
// its `expiresAt` is still ahead of now; once it is not, the next caller
// gets a fresh anonymous one. A thrown store read is not a missing
// session: it is rethrown, so a transient Keychain error cannot replace
// a still-live credential.
//
// Every failure is handed back to the caller as the error the client or the
// store produced and is never retried here: the app makes exactly the
// requests the named method makes.

/// One backend's stored session, exactly as the app keeps it in the Keychain.
///
/// The persisted shape of the credential the backend's identity controller
/// issued: the principal it belongs to, the credential itself, when it
/// expires, and whether the principal is a user account rather than this
/// installation's anonymous one. A `StoredSession` belongs to exactly one
/// backend, identified by the backend key the session owner was created
/// with; the store keeps one session per key and never mixes sessions
/// across backends.
public struct StoredSession: Codable, Sendable, Equatable {
    /// The principal the session resolves to.
    public var principalId: String
    /// The opaque session credential.
    public var credential: String
    /// When the session stops being valid.
    public var expiresAt: Date
    /// Whether the principal is a signed-in user account rather than this
    /// installation's anonymous session.
    public var isAccount: Bool

    public init(principalId: String,
                credential: String,
                expiresAt: Date,
                isAccount: Bool) {
        self.principalId = principalId
        self.credential = credential
        self.expiresAt = expiresAt
        self.isAccount = isAccount
    }
}

/// Whose session this app is using on one backend.
///
/// `signedIn` only ever names a stored, unexpired session whose principal is
/// an account: an expired account session, a session that is this
/// installation's anonymous one, and having no session at all are all
/// `anonymous`.
public enum AccountState: Sendable, Equatable {
    /// The backend sees this installation's anonymous session, or none yet.
    case anonymous
    /// The backend sees the stored account session of a signed-in user.
    case signedIn
}

/// The identity routes the Mac session owner walks. `IdentityClient`
/// (GH-311) conforms; tests substitute a fake that records the calls.
public protocol MacIdentityClient: Sendable {
    /// `POST /api/v1/sessions/anonymous`.
    func createAnonymous() async throws -> IssuedSession
    /// `POST /api/v1/sessions/google/nonce`.
    func googleNonce(credential: String) async throws -> IssuedNonce
    /// `POST /api/v1/sessions/google`.
    func exchangeGoogle(credential: String, idToken: String) async throws -> IssuedSession
}

extension IdentityClient: MacIdentityClient {}

/// The identity provider's report that the user dismissed the Google
/// sign-in prompt. Not a failure: the panel shows nothing for it.
public struct GoogleSignInCancelled: Error, Equatable, Sendable {
    public init() {}
}

/// The default production ID token provider's failure: the Google SDK is
/// not wired into the Mac app yet (GH-311 deferred the SDK wiring to a
/// later ticket), so until one is injected every sign-in attempt ends
/// here and the panel shows `account.error`.
public struct GoogleIdTokenUnavailable: Error, Equatable, Sendable {
    public init() {}
}

/// The platform-secure store of `StoredSession` sessions, one per backend
/// key. `KeychainSessionCredentialStore` is the production implementation;
/// tests substitute an in-memory fake.
public protocol MacSessionCredentialStore: Sendable {
    /// The session stored for `backendKey`, or nil when nothing is
    /// stored for it or the stored value cannot be decoded as a session.
    func read(backendKey: String) throws -> StoredSession?
    /// Stores `session` as the session for `backendKey`, replacing
    /// whatever was stored for that key before.
    func write(backendKey: String, session: StoredSession) throws
    /// Removes the session stored for `backendKey`, if any.
    func clear(backendKey: String) throws
}

/// Why a Keychain operation failed.
public enum KeychainStoreError: Error, Equatable, Sendable {
    /// A `SecItem*` call answered with an unexpected `OSStatus`.
    case unexpectedStatus(Int32)
}

/// The Keychain-backed session store: one generic-password item per
/// backend key, the credential protected by the login Keychain rather
/// than written to app files.
///
/// The item is keyed by the backend key (`kSecAttrAccount`) under this
/// app's fixed service name, and its value is the `StoredSession` encoded
/// through `WireCoding` — the same canonical-UTC timestamp rule every
/// other persisted contract value follows.
public final class KeychainSessionCredentialStore: MacSessionCredentialStore,
    @unchecked Sendable {

    /// The Keychain service every session item of this app lives under.
    public static let serviceName = AppDefaults.bundleIdentifier + ".session-credential"

    public init() {}

    private func query(backendKey: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: Self.serviceName,
            kSecAttrAccount as String: backendKey,
        ]
    }

    public func read(backendKey: String) throws -> StoredSession? {
        var query = query(backendKey: backendKey)
        query[kSecReturnData as String] = kCFBooleanTrue
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        switch status {
        case errSecSuccess:
            guard let data = result as? Data else {
                throw KeychainStoreError.unexpectedStatus(status)
            }
            do {
                return try WireCoding.makeDecoder().decode(StoredSession.self, from: data)
            } catch {
                // An undecodable item is a damaged session, not a Keychain
                // failure: it is dropped like a missing one (Android's
                // `KeystoreSessionCredentialStore.read` does the same), so
                // the next sign-in starts fresh instead of failing on the
                // same item forever (GH-350).
                try clear(backendKey: backendKey)
                return nil
            }
        case errSecItemNotFound:
            return nil
        default:
            throw KeychainStoreError.unexpectedStatus(status)
        }
    }

    public func write(backendKey: String, session: StoredSession) throws {
        let data = try WireCoding.makeEncoder().encode(session)
        var query = query(backendKey: backendKey)
        let updateStatus = SecItemUpdate(
            query as CFDictionary,
            [kSecValueData as String: data] as CFDictionary
        )
        switch updateStatus {
        case errSecSuccess:
            return
        case errSecItemNotFound:
            query[kSecValueData as String] = data
            let addStatus = SecItemAdd(query as CFDictionary, nil)
            guard addStatus == errSecSuccess else {
                throw KeychainStoreError.unexpectedStatus(addStatus)
            }
        default:
            throw KeychainStoreError.unexpectedStatus(updateStatus)
        }
    }

    public func clear(backendKey: String) throws {
        let status = SecItemDelete(query(backendKey: backendKey) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw KeychainStoreError.unexpectedStatus(status)
        }
    }
}

/// The one owner of this Mac app's session on its backend (GH-312), the
/// mirror of Android's `AccountSessionManager`.
///
/// ## What it guarantees
///
/// `state`, `session()` and `signIn(idToken:)` all take one lock, so
/// concurrent callers cannot race into two sessions: the first `session()`
/// call on an empty store creates the one anonymous session and every
/// other caller waits for it and gets that same credential from the store
/// instead of posting again. A stored session is reused while it is still
/// live — its `expiresAt` is after now — and no request is made to reuse
/// it. A session whose `expiresAt` equals the current instant is already
/// gone (the backend's sessions are valid *until* that instant), and a
/// successful nil read is treated as absent. A thrown read is rethrown
/// rather than treated as missing, so a transient Keychain error cannot
/// overwrite a still-live credential.
///
/// ## Sign-in
///
/// `signIn(idToken:)` walks the backend's own route order on the session
/// the store settled on: mint a nonce, hand it to the identity provider
/// through `idToken`, then exchange the credential and the ID token for an
/// account session, and store it with `isAccount = true`. A failure
/// leaves the stored session exactly as it was — a rejected exchange keeps
/// the session the user can still keep using — with one exception: a `401`
/// from the nonce route means the backend no longer knows the credential
/// this app holds, so that credential is cleared and the next `session()`
/// starts a fresh anonymous session. Nothing is retried automatically on
/// any failure; each route is called at most once per `signIn`.
///
/// A `409 account_deletion_pending` from the exchange is the restore
/// offer; the restore dialog is out of this ticket's scope, so it
/// surfaces as the `IdentityClientError.accountDeletionPending` failure
/// like any other.
///
/// ## State
///
/// `state` is recomputed from the session every method just settled on, so
/// it can only describe a session that is actually stored and still live.
/// It starts at `.anonymous` — before anything has been read, the app has
/// no session to call its own. A stored *anonymous* credential therefore
/// never shows signed in.
public actor MacAccountSession {

    /// The environment key carrying the Google web client id (GH-312,
    /// owner decision "312 A"). An empty value means the build is not
    /// configured for sign-in; the panel disables the button and says so.
    public static let googleClientIDEnvironmentKey = "PHRASEMATCH_MACOS_GOOGLE_CLIENT_ID"

    /// Whether this backend's session is the caller's account or this
    /// installation's anonymous one. Starts `.anonymous`: before anything
    /// has been read there is no session to call its own.
    public private(set) var state: AccountState = .anonymous

    private let client: any MacIdentityClient
    private let store: any MacSessionCredentialStore
    private let backendKey: String

    /// Serializes every session decision, mirroring Android's mutex: a
    /// waiter resumed by `releaseLock` takes the lock over directly, so no
    /// request can slip between a release and the next holder's read.
    private var lockHeld = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    /// - Parameters:
    ///   - client: the identity client of the backend.
    ///   - store: the credential store; production uses
    ///     `KeychainSessionCredentialStore`, tests an in-memory fake.
    ///   - backendKey: the normalized backend endpoint string whose
    ///     session this instance owns; sessions are never mixed across
    ///     backends.
    public init(client: any MacIdentityClient,
                store: any MacSessionCredentialStore,
                backendKey: String) {
        self.client = client
        self.store = store
        self.backendKey = backendKey
    }

    /// Re-read the stored session and republish `state`. Makes no request.
    /// Like every other method it waits for the lock, so a refresh can
    /// never publish a state older than an operation already in flight.
    /// A thrown store read leaves the last published state: a failed
    /// Keychain read is not evidence that the session is gone.
    public func refresh() async {
        await acquireLock()
        defer { releaseLock() }
        do {
            publish(try store.read(backendKey: backendKey))
        } catch {
            // Keep the last published state.
        }
    }

    /// The credential of a live *account* session, or nil — with no
    /// anonymous fallback and no request (ticket #398). A stored anonymous
    /// session and an expired account session both answer nil; a thrown
    /// store read also answers nil, so a transient Keychain error submits
    /// the lookup anonymously instead of failing it. `state` is republished
    /// from whatever the read found.
    public func accountCredential() async -> String? {
        await acquireLock()
        defer { releaseLock() }
        do {
            let stored = try store.read(backendKey: backendKey)
            publish(stored)
            guard let stored, stored.isAccount, isLive(stored) else { return nil }
            return stored.credential
        } catch {
            // A thrown read is not evidence of absence: keep the last
            // published state and let the lookup go anonymous.
            return nil
        }
    }

    /// Drop the stored session, but only when `credential` is the one
    /// stored (ticket #398): a 401 on a submit that presented a stale
    /// credential must not clear a newer session stored since. A matching
    /// credential clears the store and publishes `.anonymous`; any other
    /// value changes nothing.
    public func invalidate(credential: String) async {
        await acquireLock()
        defer { releaseLock() }
        guard let stored = try? store.read(backendKey: backendKey),
              stored.credential == credential else { return }
        do {
            try store.clear(backendKey: backendKey)
            publish(nil)
        } catch {
            // A failed clear leaves the stored session in place; state
            // keeps describing it rather than claiming it is gone.
        }
    }

    /// The session to authenticate as on this backend.
    ///
    /// Returns the stored session when it is still live, making no request
    /// at all; otherwise creates one anonymous session, stores it as this
    /// installation's (`isAccount = false`), and returns it. Concurrent
    /// callers get the same session: only the first one creates it.
    @discardableResult
    public func session() async throws -> StoredSession {
        await acquireLock()
        defer { releaseLock() }
        return try await obtainSession()
    }

    /// Turn this backend's session into the caller's account session.
    ///
    /// `session()` first, then the nonce for that credential, then
    /// `idToken` with the nonce, then the exchange; the account session
    /// the backend answers with is stored with `isAccount = true` and
    /// `state` becomes `.signedIn`.
    ///
    /// Any failure is rethrown as it came, with the stored session left
    /// alone — except a `401` from the nonce route, which clears the
    /// stored credential because the backend no longer recognizes it. A
    /// `GoogleSignInCancelled` from `idToken` propagates untouched: the
    /// user dismissed the prompt, which is not a failure. A failure is
    /// never retried here: each route is called at most once.
    ///
    /// - Parameter idToken: hands the minted nonce to the identity
    ///   provider and returns the Google ID token for it.
    @discardableResult
    public func signIn(idToken: @escaping (String) async throws -> String) async throws
        -> StoredSession {
        await acquireLock()
        defer { releaseLock() }

        let base = try await obtainSession()

        let nonce: IssuedNonce
        do {
            nonce = try await client.googleNonce(credential: base.credential)
        } catch IdentityClientError.unauthorized {
            // The backend does not know this credential any more, so it is
            // dropped; the next `session()` mints a fresh anonymous one.
            // A failed clear is rethrown: ignoring it would leave the
            // stale credential for the next `session()` to reuse.
            try store.clear(backendKey: backendKey)
            publish(nil)
            throw IdentityClientError.unauthorized
        }

        let token = try await idToken(nonce.nonce)

        // A failure here — a 401 included — keeps the session the caller
        // already has: only the nonce route's 401 clears anything, and
        // the exchange is not retried.
        let issued = try await client.exchangeGoogle(credential: base.credential,
                                                     idToken: token)

        let account = StoredSession(principalId: issued.principalId,
                                    credential: issued.credential,
                                    expiresAt: issued.expiresAt,
                                    isAccount: true)
        try store.write(backendKey: backendKey, session: account)
        publish(account)
        return account
    }

    // MARK: - The locked paths

    /// The live stored session, or a fresh anonymous one. The caller must
    /// hold the lock; `signIn` uses this so its base session cannot be
    /// replaced by another caller between the read and the exchange.
    private func obtainSession() async throws -> StoredSession {
        let now = Date()
        let stored = try store.read(backendKey: backendKey)
        if let stored, isLive(stored, now: now) {
            publish(stored)
            return stored
        }
        // Published before the request: if creation fails, an expired
        // account session must not stay signed in.
        publish(stored)
        let issued = try await client.createAnonymous()
        let created = StoredSession(principalId: issued.principalId,
                                    credential: issued.credential,
                                    expiresAt: issued.expiresAt,
                                    isAccount: false)
        try store.write(backendKey: backendKey, session: created)
        publish(created)
        return created
    }

    /// Publish `state` for `session`: `.signedIn` only for a stored, live
    /// session that belongs to an account.
    private func publish(_ session: StoredSession?) {
        if let session, session.isAccount, isLive(session) {
            state = .signedIn
        } else {
            state = .anonymous
        }
    }

    /// True while `session`'s expiry still lies ahead of the current
    /// instant: the backend's sessions are valid *until* `expiresAt`, so
    /// an instant equal to now is not live.
    private func isLive(_ session: StoredSession, now: Date = Date()) -> Bool {
        session.expiresAt > now
    }

    private func acquireLock() async {
        if !lockHeld {
            lockHeld = true
            return
        }
        await withCheckedContinuation { continuation in
            waiters.append(continuation)
        }
    }

    private func releaseLock() {
        if !waiters.isEmpty {
            // Hand the lock over: the resumed waiter holds it already, so
            // no other caller can slip in between.
            lockHeld = true
            waiters.removeFirst().resume()
        } else {
            lockHeld = false
        }
    }
}
