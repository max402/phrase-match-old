import Foundation

/// One lookup this device saw complete: the row the local device-history list
/// shows, mirroring a `lookup_history` row (ADR 0001 item 10).
///
/// `phrase` is the text **as submitted** — display form, case and spelling
/// preserved, not the normalized key the cache is addressed by — because the
/// writer recognises what they typed, and because two submissions that
/// normalize alike are two separate lookups. The store keeps the submitted
/// bytes, so `е\u{0308}ж` and `ёж` stay distinguishable rows even though Swift
/// calls those two strings equal.
///
/// `cardID` is the card the lookup resolved to, kept as the backend named it. A
/// snapshot is addressed by that id, so the card a row points at stays readable
/// even when a different card — one the shared normalization folds onto the same
/// key here — takes the phrase's slot; clearing local data is what takes
/// snapshots away (ADR 0001, "Retention").
///
/// `id` is the row's own identity, so a list of submissions can be rendered and
/// diffed from the entry alone instead of inventing one per row that changes when
/// the list is re-read.
struct DeviceHistoryEntry: Sendable, Equatable, Identifiable {
    let id: UUID
    let cardID: UUID?
    let phrase: String
    let completedAt: Date
    let outcome: String
}
