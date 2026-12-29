import Foundation
import PhraseMatchCore
import SQLite3

/// The local card cache and device history for one backend scope, in SQLite.
///
/// The store is an actor because SQLite serializes its own writers and this is
/// the one place the device's saved cards and submissions live: the lookup
/// screen, the history list and later the Share extension all read through it,
/// and actor isolation is what makes "one local transaction per completion"
/// (ADR 0001) a property of the code rather than a habit of the caller.
///
/// The file is a plain SQLite database, opened with the system library: no
/// third-party persistence layer crosses the iOS dependency boundary set by
/// ADR 0001, and every statement is written out here with bound parameters.
///
/// A scope is a column value, never a file name, so two `SQLiteCardStore`
/// instances over one file with different `backendKey` values are two
/// independent views of the same database — that is how switching the backend
/// base URL switches cache and history without touching the file.
actor SQLiteCardStore: CardStore {
    /// SQLite settings a store connection always asks for, read back from the
    /// store's own connection so a test can pin them instead of trusting the
    /// pragmas in the source.
    struct StorageSettings: Sendable {
        let busyTimeoutMilliseconds: Int
        let journalMode: String
    }

    private let database: SQLiteConnection
    private let backendKey: String

    // Statements are prepared once when the store opens and reused for the
    // store's whole life; each run resets the cursor first and releases it on
    // the way out, so a reused statement never carries a previous run's
    // bindings or a read snapshot into the next write.
    private let selectCardByID: SQLiteStatement
    private let selectCardByPhrase: SQLiteStatement
    private let selectOtherSourceKey: SQLiteStatement
    private let writeCardRow: SQLiteStatement
    private let insertPhraseKey: SQLiteStatement
    private let updatePhraseKey: SQLiteStatement
    private let appendDeviceRow: SQLiteStatement
    private let selectDeviceHistory: SQLiteStatement
    private let mergeServerRow: SQLiteStatement
    private let selectServerHistory: SQLiteStatement
    private let deleteServerHistory: SQLiteStatement

    /// Opens (creating the file when it is not there yet) the database at
    /// `databaseURL` and looks every row up under `backendKey`.
    ///
    /// `backendKey` is used exactly as it arrives: turning a base URL into the
    /// canonical scope key is the endpoint configuration's job — #120 extracts
    /// that normalization from the shared client — and re-normalizing it here
    /// would let two spellings of one backend reach one store by different
    /// routes and disagree about what a scope is.
    ///
    /// A directory that does not exist yet is created, so the very first launch
    /// into a fresh container works; a database at a schema version newer than
    /// this build knows is refused, and so is a schema this build cannot read
    /// — in that case the version bump rolls back with it and the file is left
    /// for a build that can handle it.
    init(databaseURL: URL, backendKey: String) throws {
        let database = try SQLiteConnection.open(fileURL: databaseURL)
        try DatabaseMigration.apply(to: database)

        // The store's statements are prepared immediately after the migration,
        // so a schema the two of them disagree about fails at open rather than
        // at the first lookup the user is waiting for.
        self.database = database
        self.backendKey = backendKey
        self.selectCardByID = try database.prepare(
            """
            SELECT card_json FROM cards
                WHERE backend_key = ?1 AND card_id = ?2;
            """)
        self.selectCardByPhrase = try database.prepare(
            """
            SELECT cards.card_json FROM cards
                JOIN card_phrase_keys ON card_phrase_keys.backend_key = cards.backend_key
                    AND card_phrase_keys.card_id = cards.card_id
                WHERE cards.backend_key = ?1 AND card_phrase_keys.normalized_phrase = ?2;
            """)
        // A snapshot row carries the source phrase it was cached for, and the
        // contract forbids re-keying a card, so a row that already holds this id
        // under another key is the one thing a cache write may not accept. Once the
        // phrase moved out of `cards`' own uniqueness no SQLite rule covers it — the
        // id is unique by itself, not unique per phrase — so this read is what finds
        // the clash and `requireSingleSourceKey` refuses it, inside the transaction
        // that would have done the re-keying and before any of it is written.
        self.selectOtherSourceKey = try database.prepare(
            """
            SELECT normalized_phrase FROM cards
                WHERE backend_key = ?1 AND card_id = ?2 AND normalized_phrase <> ?3;
            """)
        // The guard is on the row for this card's id, which is the point of the
        // primary key: an arriving revision is compared against the revision *this
        // card* has stored, never against another card that merely normalizes to
        // the same phrase. The row's own key is not in the update list, so nothing
        // this statement does can move a snapshot onto another card's phrase.
        self.writeCardRow = try database.prepare(
            """
            INSERT INTO cards (backend_key, card_id, normalized_phrase, revision, card_json)
                VALUES (?1, ?2, ?3, ?4, ?5)
                ON CONFLICT (backend_key, card_id) DO UPDATE SET
                    revision = excluded.revision,
                    card_json = excluded.card_json
                WHERE excluded.revision >= cards.revision;
            """)
        // The two mapping writes differ in exactly one clause, and the clause is
        // the difference between a cache write and a completed lookup. A key that
        // already answers a phrase keeps the card it names: storing a card, or a
        // late arrival of one the device already has, never re-points a phrase
        // somebody else's lookup established.
        self.insertPhraseKey = try database.prepare(
            """
            INSERT INTO card_phrase_keys (backend_key, normalized_phrase, card_id)
                VALUES (?1, ?2, ?3)
                ON CONFLICT (backend_key, normalized_phrase) DO NOTHING;
            """)
        // A completed lookup is the one thing that does move a key: the phrase the
        // writer typed just resolved to this card, so this is the snapshot the next
        // offline read of that phrase shows (ADR 0001 item 11). It runs after the
        // snapshot write, so the card it names has a snapshot by then.
        self.updatePhraseKey = try database.prepare(
            """
            INSERT INTO card_phrase_keys (backend_key, normalized_phrase, card_id)
                VALUES (?1, ?2, ?3)
                ON CONFLICT (backend_key, normalized_phrase) DO UPDATE SET
                    card_id = excluded.card_id;
            """)
        // `card_id` is nullable and this layer has no NULL bind: an empty
        // string stands for nil on the way in (`NULLIF`) and `COALESCE`
        // stands it back on the way out.
        self.appendDeviceRow = try database.prepare(
            """
            INSERT INTO device_history
                (backend_key, id, card_id, phrase, completed_at_reference_seconds,
                 outcome, sequence)
                SELECT ?1, ?2, NULLIF(?3, ''), ?4, ?5, ?6,
                       COALESCE(MAX(sequence), 0) + 1
                    FROM device_history WHERE backend_key = ?1;
            """)
        self.selectDeviceHistory = try database.prepare(
            """
            SELECT id, COALESCE(card_id, ''), phrase,
                   completed_at_reference_seconds, outcome
                FROM device_history WHERE backend_key = ?1 ORDER BY sequence ASC;
            """)
        // The merge is the idempotent half of the server-history contract:
        // the row keys on the scope plus the history id the server gave, so a
        // page merged twice lands on the same keys and the second pass
        // rewrites the same rows to the same values instead of duplicating
        // them. The id is bound as text — the exact decimal string the wire
        // carried — because server ids are bigints and a float cannot hold
        // every one exactly.
        self.mergeServerRow = try database.prepare(
            """
            INSERT INTO server_history
                (backend_key, history_id, card_id, phrase, source_language,
                 looked_up_at, outcome)
                VALUES (?1, ?2, NULLIF(?3, ''), ?4, NULLIF(?5, ''), ?6, ?7)
                ON CONFLICT (backend_key, history_id) DO UPDATE SET
                    card_id = excluded.card_id,
                    phrase = excluded.phrase,
                    source_language = excluded.source_language,
                    looked_up_at = excluded.looked_up_at,
                    outcome = excluded.outcome;
            """)
        // Read in any order: the numeric order of the ids is decided here in
        // Swift from the stored decimal strings, never by casting the column
        // to a number SQLite or a float could round.
        self.selectServerHistory = try database.prepare(
            """
            SELECT history_id, COALESCE(card_id, ''), phrase,
                   COALESCE(source_language, ''), looked_up_at, outcome
                FROM server_history WHERE backend_key = ?1;
            """)
        self.deleteServerHistory = try database.prepare(
            """
            DELETE FROM server_history WHERE backend_key = ?1;
            """)
    }

    /// The settings this store's connection is actually running with.
    var storageSettings: StorageSettings {
        get throws {
            StorageSettings(busyTimeoutMilliseconds: try database.busyTimeoutMilliseconds,
                            journalMode: try database.journalMode)
        }
    }

    // MARK: - Reading

    func card(id: UUID) throws -> CardEnvelope? {
        try readCard(using: selectCardByID, secondColumnValue: id.uuidString)
    }

    /// The snapshot this scope's key for the phrase's normalized form points at,
    /// so every spelling that normalizes alike finds one snapshot and a lookup
    /// never re-reads a card the device already has. The key answers with the card
    /// the last completed lookup of that phrase resolved to, which is not the same
    /// thing as the only card cached under it: two cards that normalize alike here
    /// while the backend keeps them apart each keep a snapshot of their own,
    /// readable by the id the backend gave them.
    func card(phrase: String) throws -> CardEnvelope? {
        try readCard(using: selectCardByPhrase, secondColumnValue: PhraseKey.normalize(phrase))
    }

    func deviceHistory() throws -> [DeviceHistoryEntry] {
        try selectDeviceHistory.reset()
        defer { try? selectDeviceHistory.reset() }
        try selectDeviceHistory.bind(backendKey, at: 1)

        var entries: [DeviceHistoryEntry] = []
        while try selectDeviceHistory.step() {
            let entryID = try Self.decodedUUID(selectDeviceHistory.text(at: 0),
                                               table: "device_history", column: "id")
            let cardID = try Self.decodedOptionalUUID(selectDeviceHistory.text(at: 1),
                                                      table: "device_history", column: "card_id")
            let phrase = try selectDeviceHistory.text(at: 2)
            let completedAt =
                Date(timeIntervalSinceReferenceDate: try selectDeviceHistory.double(at: 3))
            let outcome = try selectDeviceHistory.text(at: 4)
            entries.append(DeviceHistoryEntry(id: entryID, cardID: cardID,
                                              phrase: phrase, completedAt: completedAt,
                                              outcome: outcome))
        }
        return entries
    }

    /// This scope's cached server history, newest id first.
    ///
    /// The order is computed here from the stored decimal strings — never by
    /// casting `history_id` to an integer or a float, which would round away
    /// the last digit of any id past 2^53 — so an id like
    /// `9007199254740993` compares exactly and the list matches the order the
    /// server's own descending id order gives.
    func serverHistory() throws -> [HistoryItem] {
        try selectServerHistory.reset()
        defer { try? selectServerHistory.reset() }
        try selectServerHistory.bind(backendKey, at: 1)

        var items: [HistoryItem] = []
        while try selectServerHistory.step() {
            // Every field comes back as the wire carried it: the id is the
            // exact decimal string, the phrase and the source language are
            // the server's own text, and the instant is the same REAL round
            // trip a device-history completion takes.
            let id = try selectServerHistory.text(at: 0)
            let cardID = try Self.decodedOptionalUUID(selectServerHistory.text(at: 1),
                                                      table: "server_history", column: "card_id")
            let phrase = try selectServerHistory.text(at: 2)
            let sourceText = try selectServerHistory.text(at: 3)
            let lookedUpAt = Date(timeIntervalSinceReferenceDate: try selectServerHistory.double(at: 4))
            let outcome = try selectServerHistory.text(at: 5)
            items.append(HistoryItem(id: id, cardId: cardID, phrase: phrase,
                                     sourceLanguage: sourceText.isEmpty ? nil : sourceText,
                                     lookedUpAt: lookedUpAt, outcome: outcome))
        }
        return items.sorted { Self.decimalGreater($0.id, than: $1.id) }
    }

    // MARK: - Writing

    /// Stores `card` as this scope's snapshot for its own id and gives the card's
    /// own source phrase a key pointing at it, leaving a key that another card
    /// already answers exactly where it is.
    func upsert(_ card: CardEnvelope) throws {
        try inTransaction {
            try self.requireSingleSourceKey(card)
            try self.writeSnapshot(card)
            try self.mapSourceKey(card)
        }
    }

    /// Appends the submission and writes the card in one transaction — ADR 0001's
    /// "one local transaction per completion" — with the submission row first and
    /// the guarded cache writes after it. The order matters twice over: the cache
    /// writes are the guarded, skippable half of a completion, so an arriving
    /// revision that loses to the stored one commits the row and nothing else (ADR
    /// 0001 item 9); and a cache write that fails outright, whatever the reason,
    /// takes the row it just appended back with it, so a completion never leaves one
    /// half stored.
    ///
    /// The submitted phrase's key is the one mapping a completion moves: it ends up
    /// naming the card this device's lookup just resolved to, which is the snapshot
    /// the next offline read of that phrase shows (ADR 0001 item 11). It is moved
    /// after the snapshot is written, so it can only point at a card this
    /// transaction really stored — and a card keeps its snapshot even after some
    /// other card takes its key, which is why every row `deviceHistory()` answers
    /// can still be opened.
    func recordCompletion(card: CardEnvelope, submittedPhrase: String,
                          completedAt: Date) throws {
        try inTransaction {
            try self.appendSubmission(cardID: card.id, submittedPhrase: submittedPhrase,
                                      completedAt: completedAt)
            try self.requireSingleSourceKey(card)
            try self.writeSnapshot(card)
            try self.mapSourceKey(card)
            try self.mapSubmittedKey(cardID: card.id, submittedPhrase: submittedPhrase)
        }
    }

    /// Caches one page of the server's history in this scope in a single
    /// transaction: every row keys on the scope plus the history id the
    /// server gave, so the merge is idempotent — replaying the same page
    /// rewrites the same rows to the same values instead of adding rows — and
    /// a failure partway through the page takes the whole page back with it.
    /// Device history and the card cache are not touched.
    func mergeServerHistory(_ page: HistoryPage) throws {
        try inTransaction {
            for item in page.items {
                try self.writeServerHistoryRow(item)
            }
        }
    }

    /// Appends one failed lookup to this scope's device history: no card,
    /// no phrase key, and no snapshot — just the submission row in order.
    func recordFailure(phrase: String, outcome: String, at: Date) throws {
        try inTransaction {
            try self.appendFailure(phrase: phrase, outcome: outcome, at: at)
        }
    }

    /// Deletes this scope's cached server history only.
    func clearServerHistory() throws {
        try inTransaction {
            try deleteServerHistory.reset()
            defer { try? deleteServerHistory.reset() }
            try deleteServerHistory.bind(backendKey, at: 1)
            try deleteServerHistory.execute()
        }
    }

    // MARK: - Statement plumbing

    private func readCard(using statement: SQLiteStatement,
                          secondColumnValue: String) throws -> CardEnvelope? {
        try statement.reset()
        defer { try? statement.reset() }
        try statement.bind(backendKey, at: 1)
        try statement.bind(secondColumnValue, at: 2)
        guard try statement.step() else { return nil }
        return try Self.decodeCard(statement.text(at: 0))
    }

    /// Refuses a card id that this scope already caches under another source
    /// phrase. The contract forbids re-keying a card, and a snapshot quietly moved
    /// to another phrase would leave the key it still answers showing the writer a
    /// card they never looked up.
    ///
    /// SQLite has no rule to break here any more: the id is unique by itself, not
    /// unique per phrase, so the clash is found by this read and refused here —
    /// inside the transaction that would have done the re-keying, before any of it
    /// is written. The failure still carries SQLite's own result code for a refused
    /// rule, because the question a caller asks is "was this uniqueness?" and not
    /// "which layer said so?".
    private func requireSingleSourceKey(_ card: CardEnvelope) throws {
        try selectOtherSourceKey.reset()
        defer { try? selectOtherSourceKey.reset() }
        try selectOtherSourceKey.bind(backendKey, at: 1)
        try selectOtherSourceKey.bind(card.id.uuidString, at: 2)
        try selectOtherSourceKey.bind(PhraseKey.normalize(card.content.source.phrase), at: 3)
        guard try selectOtherSourceKey.step() else { return }
        let stored = try selectOtherSourceKey.text(at: 0)
        throw CardStoreFailure.sql(
            operation: "cache card \(card.id.uuidString) as \(card.content.source.phrase)",
            result: SQLITE_CONSTRAINT,  // No SQLite rule here; this store refuses the re-key.
            message: "this scope already caches that card as \(stored)")
    }

    /// Stores `card` as this scope's snapshot for its own card id.
    ///
    /// The revision guard lives in the statement's own `WHERE`, so an older revision
    /// is a step that changes no row rather than a decision made here in Swift from a
    /// value read a moment earlier. It guards the row for *this* card's id for the
    /// same reason the primary key is the id: a late arrival for one card cannot
    /// overwrite a newer snapshot of another card that merely normalizes to the same
    /// phrase here. The row's own key is not in the update list, so nothing this
    /// statement does can move a snapshot onto another card's phrase —
    /// `requireSingleSourceKey` has already refused that case.
    private func writeSnapshot(_ card: CardEnvelope) throws {
        try writeCardRow.reset()
        defer { try? writeCardRow.reset() }
        try writeCardRow.bind(backendKey, at: 1)
        try writeCardRow.bind(card.id.uuidString, at: 2)
        try writeCardRow.bind(PhraseKey.normalize(card.content.source.phrase), at: 3)
        try writeCardRow.bind(Int64(clamping: card.revision), at: 4)
        try writeCardRow.bind(Self.encodeCard(card), at: 5)
        try writeCardRow.execute()
    }

    /// Gives `card`'s own normalized source phrase a key pointing at its snapshot,
    /// doing nothing when the phrase already answers with another card: a cache
    /// write on its own never re-points a phrase somebody else's lookup established.
    private func mapSourceKey(_ card: CardEnvelope) throws {
        try insertPhraseKey.reset()
        defer { try? insertPhraseKey.reset() }
        try insertPhraseKey.bind(backendKey, at: 1)
        try insertPhraseKey.bind(PhraseKey.normalize(card.content.source.phrase), at: 2)
        try insertPhraseKey.bind(card.id.uuidString, at: 3)
        try insertPhraseKey.execute()
    }

    /// Points the submitted phrase's key at `cardID`: the card the lookup that
    /// completed resolved to is the card the next offline read of the phrase the
    /// writer typed should show (ADR 0001 item 11).
    private func mapSubmittedKey(cardID: UUID, submittedPhrase: String) throws {
        try updatePhraseKey.reset()
        defer { try? updatePhraseKey.reset() }
        try updatePhraseKey.bind(backendKey, at: 1)
        try updatePhraseKey.bind(PhraseKey.normalize(submittedPhrase), at: 2)
        try updatePhraseKey.bind(cardID.uuidString, at: 3)
        try updatePhraseKey.execute()
    }

    private func appendSubmission(cardID: UUID, submittedPhrase: String,
                                  completedAt: Date) throws {
        try appendDeviceRow.reset()
        defer { try? appendDeviceRow.reset() }
        // ?1 is the scope twice over: the row's own column and the partition
        // the next sequence number is counted within, so two backends in one
        // file never share a position.
        try appendDeviceRow.bind(backendKey, at: 1)
        try appendDeviceRow.bind(UUID().uuidString, at: 2)
        try appendDeviceRow.bind(cardID.uuidString, at: 3)
        try appendDeviceRow.bind(submittedPhrase, at: 4)
        // The column is a `REAL` count of seconds since Foundation's reference
        // date, which is the number a `Date` already is, so the instant the
        // lookup finished is stored and read back unchanged — device-history
        // entries are stamped mid-second, not on a millisecond boundary.
        try appendDeviceRow.bind(completedAt.timeIntervalSinceReferenceDate, at: 5)
        try appendDeviceRow.bind("completed", at: 6)
        try appendDeviceRow.execute()
    }

    private func appendFailure(phrase: String, outcome: String, at: Date) throws {
        try appendDeviceRow.reset()
        defer { try? appendDeviceRow.reset() }
        try appendDeviceRow.bind(backendKey, at: 1)
        try appendDeviceRow.bind(UUID().uuidString, at: 2)
        // Empty stands for a nil card id through the statement's NULLIF.
        try appendDeviceRow.bind("", at: 3)
        try appendDeviceRow.bind(phrase, at: 4)
        try appendDeviceRow.bind(at.timeIntervalSinceReferenceDate, at: 5)
        try appendDeviceRow.bind(outcome, at: 6)
        try appendDeviceRow.execute()
    }

    /// Writes one server-history row exactly as its wire item arrived: the
    /// id as the decimal string the server sent (never converted to a number),
    /// the phrase and source language as the server's text, and the card by the
    /// id the server named — which needs no snapshot of the card to exist here.
    private func writeServerHistoryRow(_ item: HistoryItem) throws {
        try mergeServerRow.reset()
        defer { try? mergeServerRow.reset() }
        try mergeServerRow.bind(backendKey, at: 1)
        try mergeServerRow.bind(item.id, at: 2)
        // Empty stands for a nil card id / source language through NULLIF.
        try mergeServerRow.bind(item.cardId?.uuidString ?? "", at: 3)
        try mergeServerRow.bind(item.phrase, at: 4)
        try mergeServerRow.bind(item.sourceLanguage ?? "", at: 5)
        try mergeServerRow.bind(item.lookedUpAt.timeIntervalSinceReferenceDate, at: 6)
        try mergeServerRow.bind(item.outcome, at: 7)
        try mergeServerRow.execute()
    }

    /// Orders two server ids numerically without a floating point anywhere:
    /// the string with more significant digits is the greater number, and
    /// equal-length digit strings compare lexicographically, which is exactly
    /// numeric order for digits. Leading zeros are not significant, so they
    /// are dropped before either rule; a string that is all zeros ties with
    /// every other zero. This is what keeps `9007199254740993` — past the
    /// first integer a `Double` cannot represent exactly — sorting above `10`
    /// and `9` by its exact value.
    private static func decimalGreater(_ lhs: String, than rhs: String) -> Bool {
        let left = lhs.drop(while: { $0 == "0" })
        let right = rhs.drop(while: { $0 == "0" })
        if left.count != right.count {
            return left.count > right.count
        }
        return left > right
    }

    private func inTransaction(_ body: () throws -> Void) throws {
        try database.run("BEGIN IMMEDIATE")
        do {
            try body()
            try database.run("COMMIT")
        } catch {
            // The failure the caller caused is the one worth reporting; a
            // rollback that itself fails leaves the transaction open, and the
            // next statement's own error says so.
            try? database.run("ROLLBACK")
            throw error
        }
    }

    // MARK: - Values in columns

    /// A card is cached as the exact envelope the backend sent, so a snapshot
    /// reopened after a relaunch compares equal to the card the lookup displayed.
    ///
    /// `card_json` is this store's own column rather than a message on the wire,
    /// so it is written and read by a matched plain `JSONEncoder` and
    /// `JSONDecoder`, which keep a `Date` as the number of seconds since
    /// Foundation's reference date that a `Date` already holds. The contract's
    /// `WireCoding` is the right tool for HTTP bodies and the wrong one here: its
    /// canonical timestamp form stops at milliseconds, so re-encoding a card
    /// through it would quietly cut anything finer away before caching. A lookup
    /// backend stamps a generated card with its system clock and persists
    /// microseconds, so an arriving `updatedAt` is routinely finer than the wire
    /// encoder would keep.
    private static func encodeCard(_ card: CardEnvelope) throws -> String {
        // Per call rather than shared: `JSONEncoder` is a mutable class, and this
        // store encodes once per cached card, so a process-long instance would be
        // state to police for no gain.
        let data = try JSONEncoder().encode(card)
        return String(decoding: data, as: UTF8.self)
    }

    private static func decodeCard(_ cardJSON: String) throws -> CardEnvelope {
        do {
            // The encoder's matched partner: the same default `Date` coding, so
            // whatever precision went into the column comes back out of it.
            return try JSONDecoder().decode(CardEnvelope.self, from: Data(cardJSON.utf8))
        } catch {
            throw CardStoreFailure.sql(
                operation: "decode a cached card",
                result: SQLITE_ERROR,  // SQLite stored it; this build cannot read it back.
                message: "the cached card_json is not an envelope this build can decode: \(error)")
        }
    }

    private static func decodedUUID(_ text: String, table: String, column: String) throws -> UUID {
        guard let uuid = UUID(uuidString: text) else {
            throw CardStoreFailure.sql(
                operation: "read \(table).\(column)",
                result: SQLITE_ERROR,  // SQLite stored it; this build cannot read it back.
                message: "\(text) is not a UUID")
        }
        return uuid
    }

    /// The nullable twin of `decodedUUID`: an empty string (the `COALESCE`
    /// stand-in for SQL NULL) reads as nil.
    private static func decodedOptionalUUID(_ text: String, table: String, column: String) throws -> UUID? {
        guard !text.isEmpty else { return nil }
        return try decodedUUID(text, table: table, column: column)
    }
}

// MARK: - SQLite handles

/// One open SQLite file, plus the statements prepared against it.
///
/// Not `Sendable`: the store's actor isolation serializes every use, which is
/// what lets a plain class hold a non-thread-safe C handle. Closing is the
/// connection's own job — the statements it prepared are finalized first, and
/// `sqlite3_close_v2` is used so that a statement outliving this object by one
/// release step closes the handle when it goes away instead of leaking it.
final class SQLiteConnection {
    /// How long a writer waits for a lock another connection holds before it
    /// gives up. Bounded on purpose: a lookup screen must not hang behind a
    /// stalled reader, and two seconds is longer than any write this store
    /// makes and short enough to feel like a failure to the person waiting.
    static let busyTimeoutMilliseconds: Int = 2_000

    private let handle: OpaquePointer
    let fileURL: URL
    private var prepared: [SQLiteStatement] = []

    /// Opens `fileURL`, creating the file and any missing parent directory, and
    /// confirms the file is really in write-ahead logging before handing the
    /// connection back.
    ///
    /// The busy timeout goes on first. It is per-connection, so it is applied
    /// here rather than expected to be inherited from the file, and it has to be
    /// in place before the one setting that can be blocked by another connection:
    /// switching a file to WAL needs an exclusive lock, so with SQLite's default
    /// zero timeout a second opener colliding with a first one fails the open at
    /// once instead of waiting for the first to finish.
    ///
    /// WAL is what lets the history list keep reading while a completion is
    /// committing, so the mode is not taken on trust: `journal_mode` answers with
    /// the mode the connection ended up in, and a file that will not take the
    /// mode — SQLite reports `delete` or `memory` rather than failing — is refused
    /// here rather than opened as a shared database that is not one.
    static func open(fileURL: URL) throws -> SQLiteConnection {
        let directory = fileURL.deletingLastPathComponent()
        if !FileManager.default.fileExists(atPath: directory.path) {
            try FileManager.default.createDirectory(at: directory,
                                                    withIntermediateDirectories: true)
        }

        var handle: OpaquePointer?
        let result = fileURL.path.withCString { path in
            sqlite3_open_v2(path, &handle,
                            SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX,
                            nil)
        }
        guard result == SQLITE_OK, let opened = handle else {
            // SQLite may hand back a handle even when the open failed, and its
            // error text is only reachable through that handle, so read the
            // message before releasing it.
            let message = handle.flatMap { sqlite3_errmsg($0).map { String(cString: $0) } }
                ?? "sqlite3_open_v2 returned no handle"
            if let handle { sqlite3_close_v2(handle) }
            throw CardStoreFailure.sql(operation: "open \(fileURL.path)", result: result,
                                       message: message)
        }

        let connection = SQLiteConnection(handle: opened, fileURL: fileURL)
        try connection.run("PRAGMA busy_timeout = \(SQLiteConnection.busyTimeoutMilliseconds);")

        // The mode SQLite reports is the only proof the file is the kind of file
        // this store's readers and writers need, and reading it through the same
        // call that applies it carries SQLite's own reason out when the step
        // itself fails — `SQLITE_BUSY` from a competing writer, for example, once
        // the wait above has already been given its chance.
        let reportedJournalMode = try connection.selectText("PRAGMA journal_mode=WAL;")
        guard reportedJournalMode == "wal" else {
            throw CardStoreFailure.sql(
                operation: connection.naming("PRAGMA journal_mode=WAL"),
                result: SQLITE_ERROR,  // SQLite was satisfied; this build refused what it answered.
                message: "the file reported journal mode "
                    + "\(reportedJournalMode ?? "nothing") instead of wal, so it cannot hold "
                    + "the shared cache and history for one backend scope")
        }
        return connection
    }

    private init(handle: OpaquePointer, fileURL: URL) {
        self.handle = handle
        self.fileURL = fileURL
    }

    deinit {
        for statement in prepared { statement.finalize() }
        sqlite3_close_v2(handle)
    }

    /// Runs one statement to completion and releases it, for DDL, pragmas and
    /// transaction control: nothing that runs once stays prepared. A pragma that
    /// answers a row (`user_version`) is stepped over; a caller that has to know
    /// what the row said uses `selectText`.
    func run(_ sql: String) throws {
        let statement = try prepareTemporary(sql)
        defer { sqlite3_finalize(statement) }
        try stepUntilDone(statement, operation: naming(sql))
    }

    /// The first column of the first row of a one-shot query, or nil when it
    /// returns no rows.
    func selectInt64(_ sql: String) throws -> Int64? {
        let statement = try prepareTemporary(sql)
        defer { sqlite3_finalize(statement) }
        guard sqlite3_step(statement) == SQLITE_ROW else { return nil }
        return sqlite3_column_int64(statement, 0)
    }

    /// Runs a statement to completion and returns the first column of its first
    /// row, or nil when it answered no rows.
    ///
    /// Stepping to `SQLITE_DONE` rather than stopping at the first row is what
    /// lets this serve a pragma that both changes something and reports what it
    /// became — `PRAGMA journal_mode=WAL` switches the file and answers with the
    /// mode it switched it to: stopping at the row would leave the change
    /// half-applied, and treating a failed step as "no rows" would let a file that
    /// refused the mode look like a file that accepted it. Whatever SQLite says on
    /// failure is what the caller gets, because the caller is asking whether the
    /// change took effect.
    func selectText(_ sql: String) throws -> String? {
        let statement = try prepareTemporary(sql)
        defer { sqlite3_finalize(statement) }
        var reported: String?
        var result = sqlite3_step(statement)
        while result == SQLITE_ROW {
            if reported == nil, let text = sqlite3_column_text(statement, 0) {
                reported = String(cString: text)
            }
            result = sqlite3_step(statement)
        }
        guard result == SQLITE_DONE else {
            throw CardStoreFailure.sql(operation: naming(sql), result: result, message: lastMessage)
        }
        return reported
    }

    /// Prepares a statement the caller keeps for repeated execution. It is
    /// finalized when this connection goes away, before the handle closes.
    func prepare(_ sql: String) throws -> SQLiteStatement {
        let raw = try prepareTemporary(sql)
        let statement = SQLiteStatement(database: handle, handle: raw, sql: sql)
        prepared.append(statement)
        return statement
    }

    /// Runs `body` between `BEGIN IMMEDIATE` and `COMMIT`, and rolls the whole
    /// thing back if `body` — or the commit — fails. `IMMEDIATE` takes the write
    /// lock at the start so a completion either gets the lock now or waits for
    /// the busy timeout, instead of failing partway when another writer commits
    /// first.
    ///
    /// `body` answers with whatever the caller needs out of the transaction — for
    /// the migration, the version it planned from and applied, which is only a
    /// fact about the file while this connection is the one writer. A body that
    /// returns nothing infers `Void`, so a caller that only writes is unchanged.
    func transaction<T>(_ body: () throws -> T) throws -> T {
        try run("BEGIN IMMEDIATE")
        do {
            let result = try body()
            try run("COMMIT")
            return result
        } catch {
            try? run("ROLLBACK")
            throw error
        }
    }

    var userVersion: Int {
        get throws { Int(try selectInt64("PRAGMA user_version;") ?? 0) }
    }

    func setUserVersion(_ version: Int) throws {
        // SQLite interpolates nothing here: the version is an Int this file
        // wrote, so the statement is safe to build by interpolation.
        try run("PRAGMA user_version = \(version);")
    }

    var busyTimeoutMilliseconds: Int {
        get throws { Int(try selectInt64("PRAGMA busy_timeout;") ?? 0) }
    }

    var journalMode: String {
        get throws { try selectText("PRAGMA journal_mode;") ?? "" }
    }

    /// Proves the table and every column a later statement reads really exist,
    /// by preparing the select over them: exactly what SQLite checks when the
    /// store prepares its own statements, run here while the schema step can
    /// still be rolled back.
    func validate(table: String, columns: [String]) throws {
        try run("SELECT \(columns.joined(separator: ", ")) FROM \(table) WHERE 0;")
    }

    private func prepareTemporary(_ sql: String) throws -> OpaquePointer {
        var raw: OpaquePointer?
        let result = sql.withCString { text in
            sqlite3_prepare_v2(handle, text, -1, &raw, nil)
        }
        guard result == SQLITE_OK, let raw else {
            // A rejected statement can still leave a half-built one behind, and
            // only finalizing it releases the memory SQLite attached to it.
            if let raw { sqlite3_finalize(raw) }
            throw CardStoreFailure.sql(operation: naming("prepare \(sql)"), result: result,
                                       message: lastMessage)
        }
        return raw
    }

    private func stepUntilDone(_ statement: OpaquePointer, operation: String) throws {
        var result = sqlite3_step(statement)
        while result == SQLITE_ROW { result = sqlite3_step(statement) }
        guard result == SQLITE_DONE else {
            throw CardStoreFailure.sql(operation: operation, result: result, message: lastMessage)
        }
    }

    /// SQLite's own words about the last failure on this connection, which are
    /// the only diagnosis worth handing a caller: they name the constraint, the
    /// table and the columns.
    private var lastMessage: String {
        sqlite3_errmsg(handle).map { String(cString: $0) } ?? ""
    }

    /// Names the file a statement ran on, so a caller that resolved the wrong
    /// container sees which file it actually reached.
    private func naming(_ statement: String) -> String {
        "\(statement) on \(fileURL.lastPathComponent)"
    }
}

/// A prepared statement bound to the connection that prepared it.
///
/// Not `Sendable`, for the same reason the connection is not: the store's
/// actor isolation owns it. `finalize` is idempotent, so the connection's
/// closing sweep and this object's own deallocation cannot finalize twice.
final class SQLiteStatement {
    private var handle: OpaquePointer?
    private let database: OpaquePointer
    let sql: String

    /// SQLite copies a bound text value when it is given the transient
    /// destructor, so the Swift string may go away as soon as the bind returns.
    /// `SQLITE_TRANSIENT` is a cast in a C macro and Swift cannot import that,
    /// so the same destructor is spelled directly.
    private static let transientDestructor: sqlite3_destructor_type =
        unsafeBitCast(-1, to: sqlite3_destructor_type.self)

    init(database: OpaquePointer, handle: OpaquePointer, sql: String) {
        self.database = database
        self.handle = handle
        self.sql = sql
    }

    deinit { finalize() }

    /// Releases the cursor and any bindings a previous run left behind, so the
    /// next run starts from the beginning. A select left partway through keeps
    /// SQLite's read snapshot open, which is why every caller releases it —
    /// including the ones that fail.
    func reset() throws {
        guard let handle else { return }
        let result = sqlite3_reset(handle)
        guard result == SQLITE_OK else {
            throw CardStoreFailure.sql(operation: "reset \(sql)", result: result,
                                       message: message)
        }
    }

    /// Steps once. True when a row is now readable, false when the statement is
    /// exhausted.
    func step() throws -> Bool {
        let result = sqlite3_step(try requiredHandle())
        switch result {
        case SQLITE_ROW: return true
        case SQLITE_DONE: return false
        default:
            throw CardStoreFailure.sql(operation: "step \(sql)", result: result, message: message)
        }
    }

    /// Runs a statement that returns no rows — an INSERT, UPDATE or DDL — to
    /// completion.
    func execute() throws {
        let returnedARow = try step()
        guard !returnedARow else {
            throw CardStoreFailure.sql(
                operation: "run \(sql)", result: SQLITE_ROW,
                message: "expected a write statement and got a row")
        }
    }

    func bind(_ text: String, at index: Int32) throws {
        // The handle is read outside the `withCString` closure, which cannot
        // throw: the pointer it hands over is only valid inside, and the
        // transient destructor makes SQLite copy the text before the closure
        // returns, so nothing here outlives the call.
        let handle = try requiredHandle()
        let result = text.withCString { value in
            sqlite3_bind_text(handle, index, value, -1, Self.transientDestructor)
        }
        try checkBind(result, index: index)
    }

    func bind(_ value: Int64, at index: Int32) throws {
        try checkBind(sqlite3_bind_int64(requiredHandle(), index, value), index: index)
    }

    /// Binds the 8-byte float a `REAL` column holds, exactly as this process
    /// carries it.
    func bind(_ value: Double, at index: Int32) throws {
        try checkBind(sqlite3_bind_double(requiredHandle(), index, value), index: index)
    }

    /// The text in a column of the current row.
    func text(at column: Int32) throws -> String {
        guard let text = sqlite3_column_text(try requiredHandle(), column) else {
            throw CardStoreFailure.sql(
                operation: "read column \(column) of \(sql)", result: SQLITE_ERROR,
                message: "column \(column) is not text this build can read")
        }
        return String(cString: text)
    }

    /// The integer in a column of the current row.
    func int64(at column: Int32) throws -> Int64 {
        sqlite3_column_int64(try requiredHandle(), column)
    }

    /// The 8-byte float in a column of the current row, exactly as SQLite holds
    /// it — the representation a `REAL` timestamp column is written with.
    func double(at column: Int32) throws -> Double {
        sqlite3_column_double(try requiredHandle(), column)
    }

    /// Finalizes this statement, releasing it from the connection that prepared
    /// it. Idempotent.
    func finalize() {
        guard let handle else { return }
        self.handle = nil
        sqlite3_finalize(handle)
    }

    private func requiredHandle() throws -> OpaquePointer {
        guard let handle else {
            throw CardStoreFailure.sql(operation: "use \(sql)", result: SQLITE_MISUSE,
                                       message: "the statement was already finalized")
        }
        return handle
    }

    private func checkBind(_ result: Int32, index: Int32) throws {
        guard result == SQLITE_OK else {
            throw CardStoreFailure.sql(
                operation: "bind parameter \(index) of \(sql)", result: result, message: message)
        }
    }

    private var message: String {
        sqlite3_errmsg(database).map { String(cString: $0) } ?? ""
    }
}
