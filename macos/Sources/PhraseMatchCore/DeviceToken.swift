import Foundation
import Security

// GH-283 (part of #3): the durable lookup job's device token (contract
// §4 of docs/plan/mvp-lookup-job-contract.md).
//
// Each installation owns exactly one random device token, generated
// client-side, kept locally, and sent as `Authorization: Bearer <token>`
// on every job call (submit, status, replay). The server never issues or
// rotates it and stores only a digest, so a copied database row cannot be
// presented as the token. An installation that loses the token loses
// access to its own jobs and simply generates a new one.

/// Supplies the installation's device token to a job call. The client
/// calls it once per job submit; the default provider keeps one ephemeral
/// value per process, and the Mac app's Keychain-backed store keeps the
/// one per installation.
public typealias DeviceTokenProvider = @Sendable () throws -> String

/// The installation's device token: 32 secure random bytes, rendered as
/// 64 lowercase hex characters (the contract requires at least 128 bits
/// of entropy; 256 bits leaves margin for the digest comparison).
public enum DeviceToken {
    /// The lowercase hex alphabet the token is rendered in.
    private static let hexDigits: [Character] = Array("0123456789abcdef")

    /// The token's length in bytes: 32 bytes, 64 hex characters.
    static let byteCount = 32

    /// Generate one fresh device token: 32 secure random bytes as 64
    /// lowercase hex characters.
    public static func generate() -> String {
        var bytes = [UInt8](repeating: 0, count: byteCount)
        let status = bytes.withUnsafeMutableBytes { buffer in
            SecRandomCopyBytes(kSecRandomDefault, buffer.count, buffer.baseAddress!)
        }
        precondition(status == errSecSuccess,
                     "SecRandomCopyBytes failed with OSStatus \(status)")
        var token = String()
        token.reserveCapacity(byteCount * 2)
        for byte in bytes {
            token.append(hexDigits[Int(byte >> 4)])
            token.append(hexDigits[Int(byte & 0x0F)])
        }
        return token
    }

    /// One ephemeral value per process: the first call generates a token
    /// and every later call returns that same value. This is the client's
    /// default provider until the Mac app wires the Keychain-backed store
    /// in; it proves ownership only for the lifetime of the process.
    public static let ephemeral: DeviceTokenProvider = {
        let cache = EphemeralTokenCache()
        return { try cache.token() }
    }()

    /// The lock-protected one-value cache behind `ephemeral`.
    private final class EphemeralTokenCache: @unchecked Sendable {
        private let lock = NSLock()
        private var cached: String?

        func token() throws -> String {
            lock.lock()
            defer { lock.unlock() }
            if let cached { return cached }
            let fresh = DeviceToken.generate()
            cached = fresh
            return fresh
        }
    }
}

/// Where a `DeviceTokenStore` keeps the installation's token. Tests
/// substitute an in-memory fake; production is
/// `KeychainDeviceTokenStorage`.
public protocol DeviceTokenStorage: Sendable {
    /// The stored token, or nil when nothing is stored yet. A thrown error
    /// is a storage failure, not a missing token.
    func read() throws -> String?
    /// Stores `token` as the installation's device token.
    func write(_ token: String) throws
}

/// The one device token of this installation, created on first use.
///
/// `token()` takes one lock, so concurrent callers cannot race into two
/// tokens: the first call reads the storage and, when nothing is stored,
/// generates one token and writes it; every other caller waits for that
/// call and then reads the stored value back from the storage instead of
/// generating a second one. A thrown read is rethrown, not treated as
/// missing: a transient storage failure cannot silently replace the
/// installation's token with a fresh one it cannot reconcile.
public final class DeviceTokenStore: @unchecked Sendable {
    private let storage: any DeviceTokenStorage
    private let lock = NSLock()

    public init(storage: any DeviceTokenStorage) {
        self.storage = storage
    }

    /// The installation's device token: the stored one, or one created
    /// and written by this call.
    public func token() throws -> String {
        lock.lock()
        defer { lock.unlock() }
        if let stored = try storage.read() {
            return stored
        }
        let fresh = DeviceToken.generate()
        try storage.write(fresh)
        return fresh
    }
}

/// The Keychain-backed device token storage: one generic-password item
/// under this app's service name, the token protected by the login
/// Keychain rather than written to app files — the same shape
/// `KeychainSessionCredentialStore` gives the Mac session.
public struct KeychainDeviceTokenStorage: DeviceTokenStorage {
    /// The account the single token item is keyed by under the service.
    private static let account = "installation"

    /// The Keychain service the token item lives under.
    public let service: String

    public init(service: String = AppDefaults.bundleIdentifier + ".device-token") {
        self.service = service
    }

    private func query() -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: Self.account,
        ]
    }

    public func read() throws -> String? {
        var query = query()
        query[kSecReturnData as String] = kCFBooleanTrue
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        switch status {
        case errSecSuccess:
            guard let data = result as? Data,
                  let token = String(data: data, encoding: .utf8),
                  !token.isEmpty
            else {
                throw KeychainStoreError.unexpectedStatus(status)
            }
            return token
        case errSecItemNotFound:
            return nil
        default:
            throw KeychainStoreError.unexpectedStatus(status)
        }
    }

    public func write(_ token: String) throws {
        var query = query()
        let updateStatus = SecItemUpdate(
            query as CFDictionary,
            [kSecValueData as String: Data(token.utf8)] as CFDictionary
        )
        switch updateStatus {
        case errSecSuccess:
            return
        case errSecItemNotFound:
            query[kSecValueData as String] = Data(token.utf8)
            let addStatus = SecItemAdd(query as CFDictionary, nil)
            guard addStatus == errSecSuccess else {
                throw KeychainStoreError.unexpectedStatus(addStatus)
            }
        default:
            throw KeychainStoreError.unexpectedStatus(updateStatus)
        }
    }
}