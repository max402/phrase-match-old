import Foundation
import Security
@testable import PhraseMatchCore
import Testing

// GH-312: the Mac session owner against fakes that record every call in
// one shared trace — the acceptance criteria are proved with the exact
// call sequence, not just the end state:
//
// - AC1 `signInStoresTheAccountCredential`: lazy anonymous creation, the
//   nonce, the fake ID token and the exchange, and the stored account
//   credential (`isAccount` true).
// - AC2 `failedExchangeKeepsTheAnonymousSession`: a failed exchange
//   leaves the previous credential exactly as it was — including a 401
//   from the *exchange*, which must not clear anything.
// - The nonce route's 401 is the one failure that clears the stored
//   credential, and the next session starts a fresh anonymous one.
// - A live stored session is reused with no request; an expired one is
//   replaced; `state` is signed in only for a live account session.
// - The Keychain store round-trips a `StoredSession` under the backend
//   key and clears it again.

// MARK: - Shared call trace

/// One trace every collaborator records into, so a test can assert the
/// full call sequence — including which routes ran and what the store
/// received — instead of only the end state.
private final class CallTrace: @unchecked Sendable {
    private let lock = NSLock()
    private var entries: [String] = []

    func record(_ entry: String) {
        lock.lock()
        entries.append(entry)
        lock.unlock()
    }

    var all: [String] {
        lock.lock()
        defer { lock.unlock() }
        return entries
    }
}

// MARK: - Fakes

private let backendKey = "http://127.0.0.1:8080"

private func issuedSession(principalId: String,
                           credential: String,
                           expiresAt: Date) -> IssuedSession {
    IssuedSession(principalId: principalId, credential: credential, expiresAt: expiresAt)
}

/// The fake identity client: answers each route with configured values,
/// throws the configured failure for its route, and records every call.
private final class FakeIdentityClient: MacIdentityClient, @unchecked Sendable {
    let trace: CallTrace

    var anonymousPrincipal = "anon-principal"
    var anonymousCredential = "anon-credential"
    var nonceValue = "nonce-1"
    var accountPrincipal = "account-principal"
    var accountCredential = "account-credential"
    var expiresAt = Date(timeIntervalSinceNow: 30 * 86_400)

    var createFailure: (any Error)?
    var nonceFailure: (any Error)?
    var exchangeFailure: (any Error)?

    init(trace: CallTrace) {
        self.trace = trace
    }

    func createAnonymous() async throws -> IssuedSession {
        trace.record("createAnonymous")
        if let createFailure { throw createFailure }
        return issuedSession(principalId: anonymousPrincipal,
                             credential: anonymousCredential,
                             expiresAt: expiresAt)
    }

    func googleNonce(credential: String) async throws -> IssuedNonce {
        trace.record("googleNonce(\(credential))")
        if let nonceFailure { throw nonceFailure }
        return IssuedNonce(nonce: nonceValue, expiresAt: expiresAt)
    }

    func exchangeGoogle(credential: String, idToken: String) async throws -> IssuedSession {
        trace.record("exchangeGoogle(\(credential), \(idToken))")
        if let exchangeFailure { throw exchangeFailure }
        return issuedSession(principalId: accountPrincipal,
                             credential: accountCredential,
                             expiresAt: expiresAt)
    }
}

/// The in-memory credential store: one session per backend key.
/// `seed` pre-populates without recording, so the asserted trace holds
/// only the calls the code under test made.
private final class InMemoryCredentialStore: MacSessionCredentialStore, @unchecked Sendable {
    let trace: CallTrace

    private let lock = NSLock()
    private var sessions: [String: StoredSession] = [:]
    var readFailure: (any Error)?
    var clearFailure: (any Error)?

    init(trace: CallTrace) {
        self.trace = trace
    }

    func seed(_ session: StoredSession, backendKey: String = backendKey) {
        lock.lock()
        sessions[backendKey] = session
        lock.unlock()
    }

    func read(backendKey: String) throws -> StoredSession? {
        trace.record("read(\(backendKey))")
        if let readFailure { throw readFailure }
        lock.lock()
        defer { lock.unlock() }
        return sessions[backendKey]
    }

    func write(backendKey: String, session: StoredSession) throws {
        lock.lock()
        sessions[backendKey] = session
        lock.unlock()
        trace.record("write(\(session.credential), isAccount: \(session.isAccount))")
    }

    func clear(backendKey: String) throws {
        trace.record("clear(\(backendKey))")
        if let clearFailure { throw clearFailure }
        lock.lock()
        defer { lock.unlock() }
        sessions.removeValue(forKey: backendKey)
    }
}

private func storedSession(credential: String,
                           isAccount: Bool,
                           expiresAt: Date) -> StoredSession {
    StoredSession(principalId: isAccount ? "account-principal" : "anon-principal",
                  credential: credential,
                  expiresAt: expiresAt,
                  isAccount: isAccount)
}

private func makeSession(client: FakeIdentityClient,
                         store: InMemoryCredentialStore) -> MacAccountSession {
    MacAccountSession(client: client, store: store, backendKey: backendKey)
}

// MARK: - Tests

struct MacAccountSessionTests {

    /// AC1: `signIn` walks the backend's route order on an empty store —
    /// lazy anonymous creation, the nonce for that credential, the fake
    /// ID token for the minted nonce, and the exchange — and stores the
    /// answered account session with `isAccount` true. The full call
    /// sequence is asserted, and the stored credential is the exchange's.
    @Test func signInStoresTheAccountCredential() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        let store = InMemoryCredentialStore(trace: trace)
        let session = makeSession(client: client, store: store)

        let result = try await session.signIn { nonce in
            trace.record("idToken(\(nonce))")
            return "fake-id-token"
        }

        #expect(trace.all == [
            "read(\(backendKey))",
            "createAnonymous",
            "write(anon-credential, isAccount: false)",
            "googleNonce(anon-credential)",
            "idToken(nonce-1)",
            "exchangeGoogle(anon-credential, fake-id-token)",
            "write(account-credential, isAccount: true)",
        ], "the sign-in call sequence drifted: \(trace.all)")

        // The returned and stored credential is the exchange's account
        // session, marked as an account.
        #expect(result.isAccount)
        #expect(result.credential == "account-credential")
        #expect(result.principalId == "account-principal")
        #expect(result.expiresAt == client.expiresAt)
        let stored = try #require(try store.read(backendKey: backendKey))
        // The read above recorded itself; strip it before comparing.
        #expect(stored.isAccount)
        #expect(stored.credential == "account-credential")
        #expect(stored.principalId == "account-principal")
        #expect(stored.expiresAt == client.expiresAt)

        #expect(await session.state == .signedIn)
    }

    /// AC2: a failed exchange keeps the anonymous session. The stored
    /// credential — the one the writer can still keep using — is left
    /// exactly as it was: no clear, no account write, and the state
    /// stays anonymous. A 401 from the *exchange* is an ordinary
    /// failure here; only the nonce route's 401 clears anything.
    @Test func failedExchangeKeepsTheAnonymousSession() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        client.exchangeFailure = IdentityClientError.unauthorized
        let store = InMemoryCredentialStore(trace: trace)
        // The session the writer already has: the previous credential.
        let previous = storedSession(credential: "anon-credential",
                                     isAccount: false,
                                     expiresAt: Date(timeIntervalSinceNow: 86_400))
        store.seed(previous)
        let session = makeSession(client: client, store: store)

        await #expect(throws: IdentityClientError.unauthorized) {
            _ = try await session.signIn { _ in "fake-id-token" }
        }

        // The previous credential is untouched: no clear and no account
        // write ran after the base session's read.
        #expect(trace.all == [
            "read(\(backendKey))",
            "googleNonce(anon-credential)",
            "exchangeGoogle(anon-credential, fake-id-token)",
        ], "the failed sign-in touched the store beyond its read: \(trace.all)")
        let stored = try #require(try store.read(backendKey: backendKey))
        #expect(stored == previous, "the failed exchange changed the stored session")
        #expect(await session.state == .anonymous)
    }

    /// The one failure that clears: a 401 from the *nonce* route means
    /// the backend no longer knows the credential, so it is dropped and
    /// the next `session()` mints a fresh anonymous one.
    @Test func nonceUnauthorizedClearsTheStoredCredential() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        client.nonceFailure = IdentityClientError.unauthorized
        let store = InMemoryCredentialStore(trace: trace)
        store.seed(storedSession(credential: "stale-credential",
                                 isAccount: false,
                                 expiresAt: Date(timeIntervalSinceNow: 86_400)))
        let session = makeSession(client: client, store: store)

        await #expect(throws: IdentityClientError.unauthorized) {
            _ = try await session.signIn { _ in "fake-id-token" }
        }
        #expect(trace.all == [
            "read(\(backendKey))",
            "googleNonce(stale-credential)",
            "clear(\(backendKey))",
        ], "the nonce 401 did not clear exactly the stale credential: \(trace.all)")
        #expect(try store.read(backendKey: backendKey) == nil)
        #expect(await session.state == .anonymous)

        // The next session starts a fresh anonymous one; the exchange
        // now succeeds so the trace shows the fresh credential walking
        // the whole sign-in order.
        client.nonceFailure = nil
        client.anonymousCredential = "fresh-credential"
        let result = try await session.signIn { _ in "fake-id-token" }
        #expect(result.isAccount)
        #expect(result.credential == "account-credential")
        #expect(trace.all.suffix(6) == [
            "read(\(backendKey))",
            "createAnonymous",
            "write(fresh-credential, isAccount: false)",
            "googleNonce(fresh-credential)",
            "exchangeGoogle(fresh-credential, fake-id-token)",
            "write(account-credential, isAccount: true)",
        ], "the fresh session did not walk the sign-in order: \(trace.all)")
    }

    /// A user cancellation from the ID token provider is not a failure:
    /// it propagates untouched, the exchange never runs, and the stored
    /// session is left alone.
    @Test func userCancellationPropagatesAndKeepsTheSession() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        let store = InMemoryCredentialStore(trace: trace)
        let previous = storedSession(credential: "anon-credential",
                                     isAccount: false,
                                     expiresAt: Date(timeIntervalSinceNow: 86_400))
        store.seed(previous)
        let session = makeSession(client: client, store: store)

        await #expect(throws: GoogleSignInCancelled.self) {
            _ = try await session.signIn { _ in throw GoogleSignInCancelled() }
        }

        #expect(trace.all == [
            "read(\(backendKey))",
            "googleNonce(anon-credential)",
        ], "the cancelled sign-in went past the token provider: \(trace.all)")
        let stored = try #require(try store.read(backendKey: backendKey))
        #expect(stored == previous)
        #expect(await session.state == .anonymous)
    }

    /// A live stored session is reused with no request at all, and a
    /// stored *account* session makes `state` signed in.
    @Test func liveStoredSessionIsReusedWithoutARequest() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        let store = InMemoryCredentialStore(trace: trace)
        let stored = storedSession(credential: "account-credential",
                                   isAccount: true,
                                   expiresAt: Date(timeIntervalSinceNow: 86_400))
        store.seed(stored)
        let session = makeSession(client: client, store: store)

        let result = try await session.session()

        #expect(result == stored)
        #expect(trace.all == ["read(\(backendKey))"],
                "reusing a live session made a request: \(trace.all)")
        #expect(await session.state == .signedIn)
    }

    /// An expired stored session — an account one included — is not
    /// trusted: the next `session()` creates a fresh anonymous one, and
    /// the expired account session must not keep the state signed in.
    @Test func expiredStoredSessionIsReplaced() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        let store = InMemoryCredentialStore(trace: trace)
        store.seed(storedSession(credential: "expired-account",
                                 isAccount: true,
                                 expiresAt: Date(timeIntervalSinceNow: -1)))
        let session = makeSession(client: client, store: store)

        let result = try await session.session()

        #expect(!result.isAccount)
        #expect(result.credential == "anon-credential")
        #expect(trace.all == [
            "read(\(backendKey))",
            "createAnonymous",
            "write(anon-credential, isAccount: false)",
        ], "the expired session was not replaced with a fresh anonymous one: \(trace.all)")
        #expect(await session.state == .anonymous)
    }

    /// `refresh` republishes the state from the store alone: signed in
    /// only for a live account session — a stored anonymous credential
    /// shows anonymous — and it makes no request.
    @Test func refreshPublishesSignedInOnlyForALiveAccountSession() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        let store = InMemoryCredentialStore(trace: trace)
        let session = makeSession(client: client, store: store)

        // No session stored yet: anonymous.
        await session.refresh()
        #expect(await session.state == .anonymous)

        // A stored anonymous credential: still anonymous.
        store.seed(storedSession(credential: "anon-credential",
                                 isAccount: false,
                                 expiresAt: Date(timeIntervalSinceNow: 86_400)))
        await session.refresh()
        #expect(await session.state == .anonymous)

        // A stored live account session: signed in.
        store.seed(storedSession(credential: "account-credential",
                                 isAccount: true,
                                 expiresAt: Date(timeIntervalSinceNow: 86_400)))
        await session.refresh()
        #expect(await session.state == .signedIn)

        #expect(trace.all.allSatisfy { $0.hasPrefix("read(") },
                "refresh made a request: \(trace.all)")
    }

    /// AC6 (#398): `accountCredential()` names only a live account
    /// session — nil for a stored anonymous one and for an expired
    /// account one — and makes no identity request in any case.
    @Test func accountCredentialNamesOnlyALiveAccount() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        let store = InMemoryCredentialStore(trace: trace)
        let session = makeSession(client: client, store: store)

        store.seed(storedSession(credential: "anon-credential",
                                 isAccount: false,
                                 expiresAt: Date(timeIntervalSinceNow: 86_400)))
        #expect(await session.accountCredential() == nil)
        #expect(await session.state == .anonymous)

        store.seed(storedSession(credential: "stale-account",
                                 isAccount: true,
                                 expiresAt: Date(timeIntervalSinceNow: -86_400)))
        #expect(await session.accountCredential() == nil)
        #expect(await session.state == .anonymous)

        store.seed(storedSession(credential: "account-credential",
                                 isAccount: true,
                                 expiresAt: Date(timeIntervalSinceNow: 86_400)))
        #expect(await session.accountCredential() == "account-credential")
        #expect(await session.state == .signedIn)

        #expect(trace.all.allSatisfy { $0.hasPrefix("read(") },
                "accountCredential made a request: \(trace.all)")
    }

    /// AC7 (#398): `invalidate(credential:)` with a different credential
    /// keeps the stored session; with the stored one it clears it and
    /// `state` is `.anonymous`.
    @Test func invalidateClearsOnlyTheMatchingCredential() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        let store = InMemoryCredentialStore(trace: trace)
        let stored = storedSession(credential: "acct-1",
                                   isAccount: true,
                                   expiresAt: Date(timeIntervalSinceNow: 86_400))
        store.seed(stored)
        let session = makeSession(client: client, store: store)

        await session.invalidate(credential: "acct-2")
        #expect(try store.read(backendKey: backendKey) == stored)

        await session.invalidate(credential: "acct-1")
        #expect(try store.read(backendKey: backendKey) == nil)
        #expect(await session.state == .anonymous)
    }

    /// A thrown store read is not a missing session: `session()` rethrows
    /// it and does not create an anonymous credential over a still-live
    /// stored one. `refresh` likewise leaves the last published state.
    @Test func thrownStoreReadDoesNotReplaceTheStoredSession() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        let store = InMemoryCredentialStore(trace: trace)
        let previous = storedSession(credential: "account-credential",
                                     isAccount: true,
                                     expiresAt: Date(timeIntervalSinceNow: 86_400))
        store.seed(previous)
        let session = makeSession(client: client, store: store)

        await session.refresh()
        #expect(await session.state == .signedIn)

        store.readFailure = KeychainStoreError.unexpectedStatus(-1)
        await #expect(throws: KeychainStoreError.unexpectedStatus(-1)) {
            _ = try await session.session()
        }
        #expect(!trace.all.contains("createAnonymous"),
                "a thrown store read created a new anonymous session: \(trace.all)")
        await session.refresh()
        #expect(await session.state == .signedIn,
                "a thrown store read published anonymous over a live account")

        store.readFailure = nil
        let stored = try #require(try store.read(backendKey: backendKey))
        #expect(stored == previous, "a thrown store read overwrote the stored session")
    }

    /// A nonce-route 401 must not swallow a failed Keychain delete: the
    /// stale credential stays stored, and the clear error is what the
    /// caller sees.
    @Test func nonceUnauthorizedPropagatesAClearFailure() async throws {
        let trace = CallTrace()
        let client = FakeIdentityClient(trace: trace)
        client.nonceFailure = IdentityClientError.unauthorized
        let store = InMemoryCredentialStore(trace: trace)
        let previous = storedSession(credential: "stale-credential",
                                     isAccount: true,
                                     expiresAt: Date(timeIntervalSinceNow: 86_400))
        store.seed(previous)
        store.clearFailure = KeychainStoreError.unexpectedStatus(-2)
        let session = makeSession(client: client, store: store)

        await #expect(throws: KeychainStoreError.unexpectedStatus(-2)) {
            _ = try await session.signIn { _ in "fake-id-token" }
        }
        #expect(trace.all == [
            "read(\(backendKey))",
            "googleNonce(stale-credential)",
            "clear(\(backendKey))",
        ], "the nonce 401 did not attempt to clear the stale credential: \(trace.all)")
        let stored = try #require(try store.read(backendKey: backendKey))
        #expect(stored == previous, "a failed clear dropped the stored session")
        #expect(await session.state == .signedIn,
                "a failed clear published anonymous while the credential remained")
    }

    /// The Keychain store round-trips a `StoredSession` under the
    /// backend key — the production credential storage — and clears it
    /// again. A fresh backend key keeps the test independent of
    /// whatever the machine's Keychain already holds.
    @Test func keychainStoreRoundTripsTheStoredSession() async throws {
        let uniqueKey = "http://127.0.0.1:8080/\(UUID().uuidString)"
        let store = KeychainSessionCredentialStore()
        defer { try? store.clear(backendKey: uniqueKey) }

        #expect(try store.read(backendKey: uniqueKey) == nil,
                "a fresh backend key already holds a session")

        let session = StoredSession(principalId: "principal-1",
                                    credential: "credential-1",
                                    expiresAt: Date(timeIntervalSince1970: 1_893_456_000),
                                    isAccount: true)
        try store.write(backendKey: uniqueKey, session: session)

        let stored = try #require(try store.read(backendKey: uniqueKey))
        #expect(stored == session)

        try store.clear(backendKey: uniqueKey)
        #expect(try store.read(backendKey: uniqueKey) == nil)
    }

    /// AC2 (GH-350): an undecodable Keychain item is a damaged session,
    /// not a Keychain failure. `read` drops the item and returns nil
    /// instead of throwing `undecodableStoredSession`, and a later write
    /// and read round-trip a fresh session under the same backend key —
    /// a later sign-in is not blocked by the damaged item forever.
    @Test func keychainStoreDropsAnUndecodableSession() async throws {
        let uniqueKey = "http://127.0.0.1:8080/\(UUID().uuidString)"
        let store = KeychainSessionCredentialStore()
        defer { try? store.clear(backendKey: uniqueKey) }

        // A generic-password item under the store's service name whose
        // value is not a `StoredSession` encoding at all.
        let addStatus = SecItemAdd([
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: KeychainSessionCredentialStore.serviceName,
            kSecAttrAccount as String: uniqueKey,
            kSecValueData as String: Data("not json".utf8),
        ] as CFDictionary, nil)
        try #require(addStatus == errSecSuccess)

        // The damaged item reads as missing...
        #expect(try store.read(backendKey: uniqueKey) == nil,
                "an undecodable stored session must read as missing")
        // ...and it is gone: a direct Keychain query, not another read
        // through the recovery path, must find no item left to overwrite.
        #expect(SecItemCopyMatching([
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: KeychainSessionCredentialStore.serviceName,
            kSecAttrAccount as String: uniqueKey,
        ] as CFDictionary, nil) == errSecItemNotFound,
                "the undecodable item was not cleared")

        // The write-and-read round-trip proves the cleared key accepts a
        // fresh session: a later sign-in works.
        let session = StoredSession(principalId: "principal-2",
                                    credential: "credential-2",
                                    expiresAt: Date(timeIntervalSince1970: 1_893_456_000),
                                    isAccount: false)
        try store.write(backendKey: uniqueKey, session: session)

        let stored = try #require(try store.read(backendKey: uniqueKey))
        #expect(stored == session)
    }
}
