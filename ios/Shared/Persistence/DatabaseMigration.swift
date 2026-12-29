import Foundation
import SQLite3

/// The local database's schema, one step at a time.
///
/// The version a file carries is SQLite's own `PRAGMA user_version`, which is
/// transactional: bumping it and creating the tables it describes commit
/// together, so an interrupted or half-applied step leaves the file exactly as
/// the next launch will expect it to be — either the step ran and its version
/// is recorded, or neither happened and the step runs again. There is no side
/// table of version records to keep in sync.
///
/// Steps run in version order and only the missing ones run, so an up-to-date
/// file runs no DDL at all and a file left by an earlier build is brought
/// forward in place. Each pass reads the recorded version and applies the step it
/// is missing under the same write lock, so two openers cannot both plan the same
/// migration — `apply` says what that is for. A file *newer* than this build knows
/// is refused rather than silently downgraded.
enum DatabaseMigration {
    /// A table the store's own statements read, and the columns they read from
    /// it. Declaring them lets `apply` prove the schema really has them — by
    /// preparing the select over those columns, which is exactly the check
    /// SQLite makes when the store prepares its statements — before the step
    /// that was supposed to create them commits.
    struct TableContract: Sendable {
        let table: String
        let columns: [String]
    }

    /// One schema step. `statements` run in order, then `tables` are verified,
    /// then `version` is recorded, all inside the step's transaction.
    struct Step: Sendable {
        let version: Int
        let statements: [String]
        let tables: [TableContract]
    }

    /// Version 1 is the base store ADR 0001 describes for one device:
    ///
    /// - `cards` holds the cache. Its primary key is the backend scope plus the id
    ///   the backend gave the card — the partition ADR 0001 item 8 requires — so two
    ///   backends' cards for the same phrase coexist as two rows, and so do two
    ///   cards the shared normalization folds onto one iOS key while the backend
    ///   keeps them apart (`Α-Σ` and `α-σ`, the divergence `PhraseKey` documents).
    ///   A snapshot therefore has exactly the identity the backend gave it:
    ///   `SQLiteCardStore` guards revisions on this row and no other, so a late
    ///   arrival for one card cannot overwrite a different card's newer snapshot,
    ///   and `normalized_phrase` records the source phrase that card was cached
    ///   for, which is what refuses a write that would re-key an existing id onto
    ///   another card's phrase. `revision` is what the guard compares instead of
    ///   decoding `card_json`.
    /// - `card_phrase_keys` is what a lookup by phrase addresses: one row per
    ///   backend scope plus normalized phrase, naming the card that answers it.
    ///   Keeping the mapping in its own table is what lets one normalized phrase
    ///   have several cached cards at once — the key points at exactly one of them
    ///   while every cached card keeps a snapshot of its own, readable by the id
    ///   the backend gave it, which is how a device-history entry keeps opening the
    ///   card its own lookup resolved to.
    /// - `device_history` holds one row per lookup this device saw complete
    ///   (ADR 0001 item 10). `phrase` keeps the submitted bytes, and
    ///   `sequence` is what keeps submissions in the order they happened: two
    ///   submissions of the same instant, or two rows sharing a card id, stay
    ///   in submission order because the sequence, not the timestamp, orders
    ///   them. `completed_at_reference_seconds` is a `REAL` count of seconds
    ///   since Foundation's reference date (2001-01-01T00:00:00Z), which is the
    ///   number a `Date` already holds: SQLite stores an 8-byte float unchanged,
    ///   so a completion stamped partway through a second comes back from the
    ///   file as the instant that was written, and the name says which epoch the
    ///   value is measured from.
    static let steps: [Step] = [
        Step(
            version: 1,
            statements: [
                """
                CREATE TABLE IF NOT EXISTS cards (
                    backend_key TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    normalized_phrase TEXT NOT NULL,
                    revision INTEGER NOT NULL,
                    card_json TEXT NOT NULL,
                    PRIMARY KEY (backend_key, card_id)
                );
                """,
                """
                CREATE TABLE IF NOT EXISTS card_phrase_keys (
                    backend_key TEXT NOT NULL,
                    normalized_phrase TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    PRIMARY KEY (backend_key, normalized_phrase)
                );
                """,
                """
                CREATE TABLE IF NOT EXISTS device_history (
                    id TEXT NOT NULL,
                    backend_key TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    phrase TEXT NOT NULL,
                    completed_at_reference_seconds REAL NOT NULL,
                    sequence INTEGER NOT NULL,
                    PRIMARY KEY (backend_key, id)
                );
                """,
                """
                CREATE INDEX IF NOT EXISTS device_history_order
                    ON device_history (backend_key, sequence);
                """,
            ],
            tables: [
                TableContract(table: "cards",
                              columns: ["backend_key", "card_id", "normalized_phrase",
                                        "revision", "card_json"]),
                TableContract(table: "card_phrase_keys",
                              columns: ["backend_key", "normalized_phrase", "card_id"]),
                TableContract(table: "device_history",
                              columns: ["id", "backend_key", "card_id", "phrase",
                                        "completed_at_reference_seconds", "sequence"]),
            ]
        ),
        // Version 2 adds the server-history half of GH-131 (#57): a locally
        // cached copy of `GET /history` rows, kept beside — never merged into —
        // `device_history`.
        //
        // - `server_history` holds one row per server history row this device
        //   has seen. Its primary key is the backend scope plus `history_id`,
        //   the same partition ADR 0001 item 8 applies everywhere, so two
        //   backends' histories coexist in one file and merging a page twice
        //   lands on the same keys instead of duplicating rows.
        // - `history_id` is the id the server gave the row, kept as the exact
        //   decimal string the wire carried: server ids are bigints, and a
        //   float cannot hold every one exactly (2^53+1 is the first that a
        //   REAL rounds away), so the column is TEXT and the store orders it
        //   by significant digit count and lexicographic value rather than
        //   casting it to a number.
        // - The item's original fields are stored even when this device has
        //   no snapshot of the card: `card_id` is the id the server named,
        //   not a reference into `cards`, so a server row for a card never
        //   cached here still persists and re-reads as it arrived.
        Step(
            version: 2,
            statements: [
                """
                CREATE TABLE IF NOT EXISTS server_history (
                    backend_key TEXT NOT NULL,
                    history_id TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    phrase TEXT NOT NULL,
                    source_language TEXT NOT NULL,
                    looked_up_at REAL NOT NULL,
                    PRIMARY KEY (backend_key, history_id)
                );
                """,
            ],
            tables: [
                TableContract(table: "server_history",
                              columns: ["backend_key", "history_id", "card_id", "phrase",
                                        "source_language", "looked_up_at"]),
            ]
        ),
        // Version 3 adds `outcome` to both history tables and makes the
        // card/language references nullable, so a failed lookup — which has
        // no card — is a row like any other. `device_history` is rebuilt
        // (SQLite cannot relax a NOT NULL in place) carrying existing rows
        // forward as `completed`; `server_history` is dropped and recreated
        // because it is a cache that the next page rebuilds.
        Step(
            version: 3,
            statements: [
                """
                CREATE TABLE device_history_v3 (
                    id TEXT NOT NULL,
                    backend_key TEXT NOT NULL,
                    card_id TEXT,
                    phrase TEXT NOT NULL,
                    completed_at_reference_seconds REAL NOT NULL,
                    outcome TEXT NOT NULL,
                    sequence INTEGER NOT NULL,
                    PRIMARY KEY (backend_key, id)
                );
                """,
                """
                INSERT INTO device_history_v3
                    (id, backend_key, card_id, phrase,
                     completed_at_reference_seconds, outcome, sequence)
                    SELECT id, backend_key, card_id, phrase,
                           completed_at_reference_seconds, 'completed', sequence
                      FROM device_history;
                """,
                "DROP TABLE device_history;",
                "ALTER TABLE device_history_v3 RENAME TO device_history;",
                """
                CREATE INDEX device_history_order
                    ON device_history (backend_key, sequence);
                """,
                "DROP TABLE IF EXISTS server_history;",
                """
                CREATE TABLE server_history (
                    backend_key TEXT NOT NULL,
                    history_id TEXT NOT NULL,
                    card_id TEXT,
                    phrase TEXT NOT NULL,
                    source_language TEXT,
                    looked_up_at REAL NOT NULL,
                    outcome TEXT NOT NULL,
                    PRIMARY KEY (backend_key, history_id)
                );
                """,
            ],
            tables: [
                TableContract(table: "device_history",
                              columns: ["id", "backend_key", "card_id", "phrase",
                                        "completed_at_reference_seconds", "outcome",
                                        "sequence"]),
                TableContract(table: "server_history",
                              columns: ["backend_key", "history_id", "card_id", "phrase",
                                        "source_language", "looked_up_at", "outcome"]),
            ]
        ),
    ]

    /// The highest version this build can bring a file to.
    static var latestVersion: Int { steps.map(\.version).max() ?? 0 }

    /// The steps in the order they have to run in, whichever order `steps` lists
    /// them in: a step may only build on the schema the version below it created.
    private static let orderedSteps = steps.sorted { $0.version < $1.version }

    /// Brings `database` to `latestVersion`, running only the steps it is missing.
    ///
    /// Every pass reads `PRAGMA user_version` and applies the next missing step
    /// inside the *same* `BEGIN IMMEDIATE` transaction, because the read is only
    /// worth planning from while this connection holds the write lock: a version
    /// read outside the lock describes the file as it was a moment ago, and two
    /// openers that both planned from it would both apply the same step — harmless
    /// for version 1's `IF NOT EXISTS` DDL, and a replayed data migration for any
    /// step that moves rows. A pass that waits behind another connection's commit
    /// re-reads the version once it gets the lock and finds the step already there.
    ///
    /// The pass repeats while the version confirmed under the lock is behind this
    /// build, so a file several steps old is brought forward one confirmed version
    /// at a time. A failure anywhere in a pass — including the schema check at the
    /// end, and including the refusal of a file *newer* than this build knows —
    /// rolls the pass back, leaving `user_version` where it was and storing no
    /// table of its own.
    static func apply(to database: SQLiteConnection) throws {
        var installed = 0
        repeat {
            // The first pass always runs: it is the pass that reads the version,
            // and a file that is already current — or ahead of this build — is
            // settled by this pass alone, having written nothing of its own.
            installed = try database.transaction {
                let version = try database.userVersion
                guard version <= latestVersion else {
                    throw CardStoreFailure.sql(
                        operation: "PRAGMA user_version",
                        result: SQLITE_ERROR,  // SQLite had no opinion here; this build refused the file.
                        message: "the database is at schema version \(version), above the "
                            + "\(latestVersion) this build knows; open it with the build that wrote it")
                }
                guard let step = orderedSteps.first(where: { $0.version > version }) else {
                    return version
                }
                for statement in step.statements { try database.run(statement) }
                for table in step.tables {
                    try database.validate(table: table.table, columns: table.columns)
                }
                try database.setUserVersion(step.version)
                return step.version
            }
        } while installed < latestVersion
    }
}
