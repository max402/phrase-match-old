import Foundation
import PhraseMatchCore
import SQLite3

/// Everything the local store reports when it cannot do what was asked.
///
/// Two shapes only: SQLite refusing a step (`sql`, carrying SQLite's own result
/// code and its own text, so a refused unique index or an unopenable file stays
/// diagnosable), and a storage location that cannot hold the database at all
/// (`location`). The store adds no interpretation on top: the caller decides
/// whether a failure is worth surfacing to a writer, and ADR 0001 says a
/// failed local save never discards the delivered card.
enum CardStoreFailure: Error, Equatable, Sendable {
    /// SQLite refused a step. `operation` names the statement or call,
    /// `result` is SQLite's raw result code and `message` is the text SQLite
    /// returned for it (empty when SQLite had none).
    case sql(operation: String, result: Int32, message: String)

    /// The requested storage location cannot hold the database, for example a
    /// relative URL or a non-file URL. The text says what to pass instead.
    case location(String)

    /// Whether SQLite refused because of a rule the schema itself enforces: a
    /// primary key, a unique index, or a `RAISE(ABORT)` trigger. SQLite numbers a
    /// constraint failure as its `SQLITE_CONSTRAINT` class in the low byte with
    /// the specific rule above it, and the extended codes for the individual rules
    /// are macros Swift cannot import, so the class is what a caller can test
    /// against.
    var isConstraintViolation: Bool {
        guard case let .sql(_, result, _) = self else { return false }
        return result & 0xff == SQLITE_CONSTRAINT
    }
}

extension CardStoreFailure: CustomStringConvertible {
    var description: String {
        switch self {
        case let .sql(operation, result, message):
            let detail = message.isEmpty ? "no message from SQLite" : message
            return "SQLite refused \(operation) (code \(result)): \(detail)"
        case let .location(reason):
            return "Unusable database location: \(reason)"
        }
    }
}

/// The device's own card cache and submission history for one backend scope.
///
/// Scope is the constructor's `backendKey`, never a settings string: ADR 0001
/// item 8 scopes everything the device stores by the normalized backend key, so
/// switching backends switches both collections and the two never merge. A
/// card is found by the phrase that keys it (`card(phrase:)`) or by the id the
/// backend gave it (`card(id:)`), always inside the store's scope.
///
/// A snapshot is stored under the id the backend gave the card, and the phrase
/// keys are a separate mapping onto those snapshots. That is what keeps a
/// device-history entry openable offline: when a different card takes the key for
/// a phrase that normalizes alike here — the iOS and server rules do not agree on
/// every pair — the card the entry points at keeps its own snapshot and is still
/// readable by `card(id:)`.
///
/// What a completed lookup writes is one decision, not two:
/// `recordCompletion(card:submittedPhrase:completedAt:)` commits the guarded
/// cache snapshot and exactly one device-history row in one SQLite
/// transaction, so a completion can never leave a history row pointing at a
/// snapshot that was never written, or a snapshot whose lookup is missing from
/// history (ADR 0001, "One local transaction per completion").
protocol CardStore: Sendable {
    /// The cached snapshot for `id` in this scope, or nil when this device has
    /// never cached that card — including a card cached under another backend.
    func card(id: UUID) async throws -> CardEnvelope?

    /// The cached snapshot a lookup of `phrase` would use in this scope: the
    /// phrase is normalized with the shared rule, so every equivalent spelling
    /// finds the same snapshot, or nil when nothing is cached for it. The key
    /// answers with the card the last completed lookup of that phrase resolved to,
    /// or with the card that first filled the key when no completed lookup has
    /// touched it; a second card that normalizes to the same key keeps a snapshot
    /// of its own, readable by `card(id:)`. Reading writes nothing (ADR 0001
    /// item 10, "Reading adds nothing").
    func card(phrase: String) async throws -> CardEnvelope?

    /// Persist one completed lookup: append exactly one device-history row for
    /// `submittedPhrase` as it was submitted; store the card's snapshot under the
    /// card's own id, replacing that card's own older snapshot and never another
    /// card's (ADR 0001 item 9); and point the submitted phrase's key at the card,
    /// because that card is what the next offline read of the phrase the writer
    /// typed should show (ADR 0001 item 11). The row and the cache writes commit
    /// together; a failure rolls all of them back, and the row's card always ends
    /// up with a snapshot.
    ///
    /// Only a *completed* lookup is recorded, and only by the request that saw
    /// it complete: a failure, a cancellation, a retired request and every
    /// offline read leave both collections alone (ADR 0001, "Write counts"). The
    /// store does not police `submittedPhrase` — the lookup path admits it with
    /// `PhraseKey.isValid` first — because this is the layer that keeps the
    /// submitted text exactly as typed.
    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) async throws

    /// Store `card` as this scope's snapshot under the card's own id, guarded the
    /// same way `recordCompletion` guards it: an older arriving revision cannot
    /// replace a newer cached snapshot of the same card, and a snapshot is never
    /// re-keyed onto another card's id (ADR 0001 item 9). The card's own normalized
    /// phrase gets a key pointing at it only where the phrase has no key yet — a
    /// cache write on its own never re-points a phrase another card answers.
    func upsert(_ card: CardEnvelope) async throws

    /// This scope's device history: what this device submitted, oldest
    /// submitted first, with every submission in its own row and its own
    /// submitted spelling (ADR 0001 item 10 — repeats of the same phrase are
    /// separate entries, and the entry shows the phrase as submitted, never
    /// the normalized key). A display list may reverse this; the store keeps
    /// the order the submissions happened in.
    func deviceHistory() async throws -> [DeviceHistoryEntry]

    /// Caches one page of the server's history in this scope, beside — never
    /// merged into — the device history. The merge is transactional and
    /// idempotent: the rows key on the backend scope plus the history id the
    /// server gave, so merging the same page twice leaves exactly the same
    /// rows, and a page merged twice never duplicates a row. Each item keeps
    /// its original fields, including the id as the exact decimal string the
    /// wire carried, whether or not this device has a snapshot of the card.
    func mergeServerHistory(_ page: HistoryPage) async throws

    /// This scope's cached server history, newest first: ids are compared
    /// numerically as the exact decimal strings they are — by significant
    /// digit count and then lexicographic value, never through a float — so
    /// an id beyond a float's exact range still orders correctly. Device
    /// history is untouched by these reads and writes.
    func serverHistory() async throws -> [HistoryItem]

    /// Record one failed lookup in this scope's device history: a row with
    /// no card and the failure outcome, in the same submission order as
    /// completions. Nothing is written to the card cache or phrase keys.
    func recordFailure(phrase: String, outcome: String, at: Date) async throws

    /// Delete this scope's cached server history. Device history and the
    /// card cache are untouched.
    func clearServerHistory() async throws
}

extension CardStore {
    /// No-op default so stores that do not yet record failures keep
    /// conforming.
    func recordFailure(phrase: String, outcome: String, at: Date) async throws {}

    /// No-op default so stores that do not yet clear cached server history
    /// keep conforming.
    func clearServerHistory() async throws {}
}
