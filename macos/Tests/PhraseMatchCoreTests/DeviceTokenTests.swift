import Foundation
import Security
import PhraseMatchCore
import Testing

// GH-283: the durable lookup job's device token (contract §4 of
// docs/plan/mvp-lookup-job-contract.md).
//
// - AC6 `deviceTokenIsCreatedOnceAndReused`: `DeviceTokenStore` over an
//   empty in-memory storage creates one 64-hex token and writes it once;
//   a second store over the same storage returns the same value without
//   a second write.
// - A stored token is handed back, never regenerated.
// - `generate()` gives fresh 64-character lowercase hex tokens; the
//   default `ephemeral` provider keeps one value per process.
// - The Keychain-backed storage round-trips the token under a unique
//   service, so the test touches nothing the machine's Keychain already
//   holds.

// MARK: - Test doubles

/// The in-memory `DeviceTokenStorage` fake the AC6 store tests run on:
/// it records every write so the tests can prove the token is created
/// and written exactly once.
private final class InMemoryTokenStorage: DeviceTokenStorage, @unchecked Sendable {
    private let lock = NSLock()
    private var stored: String?
    private var writes = 0

    func read() throws -> String? {
        lock.lock(); defer { lock.unlock() }
        return stored
    }

    func write(_ token: String) throws {
        lock.lock(); defer { lock.unlock() }
        stored = token
        writes += 1
    }

    var writeCount: Int {
        lock.lock(); defer { lock.unlock() }
        return writes
    }
}

/// True for a 64-character token built only from lowercase hex digits.
private func isLowercaseHexToken(_ token: String) -> Bool {
    token.count == 64 && token.allSatisfy { "0123456789abcdef".contains($0) }
}

// MARK: - Tests

@Suite struct DeviceTokenTests {
    /// AC6: `DeviceTokenStore` over an empty in-memory storage creates one
    /// 64-hex token and writes it once; a second store over the same
    /// storage returns the same value without a second write.
    @Test func deviceTokenIsCreatedOnceAndReused() throws {
        let storage = InMemoryTokenStorage()

        let first = try DeviceTokenStore(storage: storage).token()
        #expect(isLowercaseHexToken(first))
        #expect(storage.writeCount == 1, "creating the token writes it once")

        let second = try DeviceTokenStore(storage: storage).token()
        #expect(second == first)
        #expect(storage.writeCount == 1, "a stored token is read, not rewritten")
        #expect(try storage.read() == first)
    }

    /// A token already in the storage is handed back: no generation and
    /// no second write.
    @Test func deviceTokenStoreHandsBackAStoredToken() throws {
        let storage = InMemoryTokenStorage()
        let existing = DeviceToken.generate()
        try storage.write(existing)

        #expect(try DeviceTokenStore(storage: storage).token() == existing)
        #expect(storage.writeCount == 1)
    }

    /// `generate()` gives fresh tokens: 64 lowercase hex characters, and
    /// two calls do not collide.
    @Test func generateGivesFreshLowercaseHexTokens() {
        let first = DeviceToken.generate()
        let second = DeviceToken.generate()
        #expect(isLowercaseHexToken(first))
        #expect(isLowercaseHexToken(second))
        #expect(first != second)
    }

    /// The default `ephemeral` provider keeps one value per process:
    /// repeated calls return the same 64-hex token.
    @Test func ephemeralProviderKeepsOneValuePerProcess() throws {
        let first = try DeviceToken.ephemeral()
        let second = try DeviceToken.ephemeral()
        #expect(first == second)
        #expect(isLowercaseHexToken(first))
    }

    /// The Keychain-backed storage round-trips the token under its
    /// service, and a `DeviceTokenStore` over it keeps one installation
    /// token across stores — under a unique service, so the test neither
    /// reads nor disturbs anything the machine's Keychain already holds.
    @Test func keychainStorageRoundTripsTheDeviceToken() throws {
        let service = AppDefaults.bundleIdentifier + ".device-token-test-\(UUID().uuidString)"
        let storage = KeychainDeviceTokenStorage(service: service)
        defer {
            SecItemDelete([
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: service,
            ] as CFDictionary)
        }

        #expect(try storage.read() == nil, "a fresh service holds no token")

        let token = try DeviceTokenStore(storage: storage).token()
        #expect(isLowercaseHexToken(token))
        #expect(try storage.read() == token)

        // A second store over the same storage reads the same item.
        #expect(try DeviceTokenStore(storage: storage).token() == token)
    }
}