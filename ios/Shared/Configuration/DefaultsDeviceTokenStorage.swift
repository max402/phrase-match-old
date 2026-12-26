import Foundation
import PhraseMatchCore

// GH-284 (part of #57, #3): where the iOS device token lives, per the
// 2026-12-26 decision — the UserDefaults suite the app and the Share
// extension already share (`StorageLocations.defaults`, contract §4 of
// docs/plan/mvp-lookup-job-contract.md), under the key
// `phrasematch.deviceToken`. Callers always pass the resolved
// `StorageLocations.defaults`, never `UserDefaults.standard` directly, so
// the two processes cannot silently sit on different suites.
//
// No Keychain access group or entitlement is added: the entitlements grant
// only the App Group, and the token is a random per-installation value that
// opens this installation's own short-lived jobs, not an account credential.
// The `DeviceTokenStorage` protocol allows a later move to the Keychain
// without touching callers.
//
// `UserDefaults` is itself thread-safe, so the storage needs no lock of its
// own; the `@unchecked Sendable` is only for the wrapper, because
// `UserDefaults` is not `Sendable`.
//
// `DeviceTokenStore` locks per instance, so a process should create one store
// over this storage and pass that instance's `token()` as its
// `DeviceTokenProvider`: two stores could each generate a token on first use.
struct DefaultsDeviceTokenStorage: DeviceTokenStorage, @unchecked Sendable {
    /// The one defaults key the installation's device token lives under.
    static let tokenKey = "phrasematch.deviceToken"

    private let defaults: UserDefaults

    init(defaults: UserDefaults) {
        self.defaults = defaults
    }

    /// The stored token, or nil when nothing is stored yet.
    func read() throws -> String? {
        defaults.string(forKey: Self.tokenKey)
    }

    /// Stores `token` as the installation's device token.
    func write(_ token: String) throws {
        defaults.set(token, forKey: Self.tokenKey)
    }
}