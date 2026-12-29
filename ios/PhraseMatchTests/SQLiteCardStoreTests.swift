import Foundation
import PhraseMatchCore
import SQLite3
import Testing

@testable import PhraseMatch

/// The device's offline memory, tested through the file rather than through a
/// fake: what a relaunch finds, what one backend's scope cannot see in
/// another's, and what a completion that fails halfway leaves behind.
///
/// Every test gets its own database file in its own temporary container, and the
/// store under test opens it the way the app does — through `DatabaseLocation` —
/// so the paths checked here are the paths the app reads.
@Suite("SQLiteCardStore")
struct SQLiteCardStoreTests {
    // MARK: - AC1: reopening the database

    /// A cache and a history list are worth having only if they survive the app
    /// being terminated, so the first session's store is released before the
    /// second one opens the same file.
    @Test("Reopening the database preserves the card and the ordered device history")
    func reopeningPreservesCachedCardAndSubmissionOrder() async throws {
        try await withDatabaseURL { url in
            let cardID = UUID()
            // Both snapshots carry a microsecond `updatedAt`, the precision at
            // which a lookup backend stamps and stores a generated card, and both
            // submissions are stamped partway through a second, as the device's
            // own clock does. Fixtures that stopped at the millisecond would let a
            // store that cut each timestamp to the millisecond pass this test.
            let draft = cardEnvelope(id: cardID, revision: 7, sourcePhrase: "ЁЖ",
                                     meaning: "Значение первой версии.")
            let corrected = cardEnvelope(id: cardID, revision: 8, sourcePhrase: "ЁЖ",
                                         meaning: "Значение после правки.")
            // The device clock moves backward between submissions.
            let draftCompletedAt = microInstant(1, 999_999)
            let correctedCompletedAt = microInstant(0, 500_000)

            try await withStore(at: url) { store in
                try await store.recordCompletion(card: draft, submittedPhrase: "ЁЖ",
                                                 completedAt: draftCompletedAt)
                try await store.recordCompletion(card: corrected, submittedPhrase: "е\u{0308}ж",
                                                 completedAt: correctedCompletedAt)
            }

            // The session's store is gone, so the file stands on its own: a
            // plain SQLite connection reads the corrected revision straight out
            // of the table, which says the data is the file's and not this
            // process's.
            let raw = try RawConnection(url: url)
            let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
            let fileSize = (attributes[.size] as? Int) ?? 0
            #expect(fileSize > 0, "the database file is empty")
            let storedRevision = try raw.int64("SELECT revision FROM cards;")
            #expect(storedRevision == 8, "the file holds the corrected card")

            // Nothing of the session is still attached to it, either. SQLite
            // lets a connection change the journal mode only while it is the one
            // connection on the file, so a store that kept its connection open —
            // or a prepared statement that outlived it, which is exactly what
            // holds a `sqlite3_close_v2` waiting — answers "database is locked"
            // here instead. The mode is set back to write-ahead logging first, so
            // the store below reopens the kind of file it wrote.
            let journalMode = try raw.text("PRAGMA journal_mode=DELETE;")
            #expect(journalMode == "delete", "another connection still had the file open")
            try raw.run("PRAGMA journal_mode=WAL;")

            let reopened = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let byID = try await reopened.card(id: cardID)
            #expect(byID == corrected, "the newest cached snapshot must be the one reopened")
            // The envelope comparison above already covers the timestamp; this
            // one names where the precision would be lost, because the cache
            // re-encodes the envelope into its own column rather than storing
            // the bytes it received.
            #expect(byID?.updatedAt == corrected.updatedAt,
                    "the cached updatedAt must survive to the microsecond it arrived at")
            let byPhrase = try await reopened.card(phrase: " ёж ")
            #expect(byPhrase == corrected, "a normalized lookup must find the reopened snapshot")

            let history = try await reopened.deviceHistory()
            #expect(history.count == 2, "two submissions, two rows")
            #expect(history.map(\.cardID) == [cardID, cardID])
            #expect(history.map(\.completedAt) == [draftCompletedAt, correctedCompletedAt],
                    "a reopened row keeps the completion instant exactly, part-second included")
            #expect(history[0].phrase.utf8.elementsEqual("ЁЖ".utf8),
                    "the first row keeps the first submitted spelling")
            #expect(history[1].phrase.utf8.elementsEqual("е\u{0308}ж".utf8),
                    "the second row keeps the second submitted spelling")
            #expect(history[0].id != history[1].id, "one row per submission")
        }
    }

    // MARK: - AC2: equivalent phrases, one scope

    @Test("Equivalent phrases find the same snapshot inside one backend partition")
    func equivalentPhrasesFindOneSnapshotInOneScope() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let cached = cardEnvelope(id: cardID, revision: 2, sourcePhrase: "ЁЖ")
                try await store.upsert(cached)

                // The one cached card, addressed every way a writer can spell it.
                // A combining mark composes into the letter before any spacing
                // is looked at, so `е\u{0308}Ж` is the same key as `ЁЖ` — while
                // `е\u{0308}\u{00a0}Ж`, with a space between the two letters, is
                // a different phrase and finds nothing.
                for spelling in ["ёж", "ЁЖ", " ЁЖ ", "\u{00a0}е\u{0308}ж\u{00a0}", "е\u{0308}Ж"] {
                    let found = try await store.card(phrase: spelling)
                    #expect(found == cached, "nothing cached for \(Array(spelling.unicodeScalars))")
                }
                let byID = try await store.card(id: cardID)
                #expect(byID == cached)
                let otherPhrase = try await store.card(phrase: "всё")
                #expect(otherPhrase == nil, "another phrase must not resolve to this snapshot")
                let spacedApart = try await store.card(phrase: "е\u{0308}\u{00a0}Ж")
                #expect(spacedApart == nil, "a space between the letters is another phrase")

                // A newer revision of the same id updates the one snapshot row that
                // id has, rather than adding a row per spelling: the key and the
                // snapshot are both addressed by id, and the id does not change with
                // the spelling that reached it.
                let revised = cardEnvelope(id: cardID, revision: 3, sourcePhrase: "е\u{0308}ж",
                                           meaning: "Значение после правки.")
                try await store.upsert(revised)
                let afterRevision = try await store.card(phrase: "ЁЖ")
                #expect(afterRevision == revised, "every spelling still finds one snapshot")
                let byIDAfterRevision = try await store.card(id: cardID)
                #expect(byIDAfterRevision == revised, "and finds this revision of the same id")

                let raw = try RawConnection(url: url)
                let keyRows = try raw.int64("SELECT COUNT(*) FROM card_phrase_keys;")
                #expect(keyRows == 1, "one normalized phrase, one key")
                let cardRows = try raw.int64("SELECT COUNT(*) FROM cards;")
                #expect(cardRows == 1, "one snapshot row for one card id")
            }
        }
    }

    /// The pair `PhraseKey` documents — `Α-Σ` and `α-σ`, which fold onto one iOS key
    /// while the backend's rule keeps them apart — so a completed lookup can hand
    /// this cache two card ids for one key. Neither may be discarded: ADR 0001 keeps
    /// cached cards until the user clears local data, and a device-history row names
    /// its card by the id the backend gave it, so both of its cards have to reopen.
    /// The key answers with the card the last completed lookup resolved to, and a
    /// cache write on its own does not move it.
    @Test("Colliding phrase keys preserve both completed cards after a reopen")
    func collidingPhraseKeysPreserveBothCompletedCardsAfterReopen() async throws {
        try await withDatabaseURL { url in
            let capitalID = UUID()
            let lowercaseID = UUID()
            let capital = cardEnvelope(id: capitalID, revision: 4, sourcePhrase: "Α-Σ",
                                       meaning: "Версия 4.")
            let lowercase = cardEnvelope(id: lowercaseID, revision: 1, sourcePhrase: "α-σ",
                                         meaning: "Версия 1.")
            let capitalLater = cardEnvelope(id: capitalID, revision: 5, sourcePhrase: "Α-Σ",
                                            meaning: "Версия 5, одна и та же карта.")
            // The premises, stated rather than assumed: two different phrases here,
            // folded onto one iOS key by the shared rule.
            let capitalPhrase = capital.content.source.phrase
            let lowercasePhrase = lowercase.content.source.phrase
            #expect(capitalPhrase != lowercasePhrase,
                    "the pair must be two different phrases here to be worth caching apart")
            #expect(PhraseKey.normalize(capitalPhrase) == PhraseKey.normalize(lowercasePhrase),
                    "and this build must fold them onto one key, or the test proves nothing")

            // The device clock moves backward between the two submissions, so the
            // order the rows come back in is the sequence column's doing and not the
            // timestamps'.
            try await withStore(at: url) { store in
                try await store.recordCompletion(card: capital, submittedPhrase: "Α-Σ",
                                                 completedAt: instant(1))
                try await store.recordCompletion(card: lowercase, submittedPhrase: "α-σ",
                                                 completedAt: instant(0))
            }

            let reopened = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let history = try await reopened.deviceHistory()
            #expect(history.map(\.cardID) == [capitalID, lowercaseID],
                    "both completions reopened, oldest submission first")
            let capitalSnapshot = try await reopened.card(id: capitalID)
            #expect(capitalSnapshot == capital, "the first card opens by the id it was given")
            let lowercaseSnapshot = try await reopened.card(id: lowercaseID)
            #expect(lowercaseSnapshot == lowercase, "and so does the second, at its own revision")
            for entry in history {
                let cardID = try #require(entry.cardID)
                let opened = try await reopened.card(id: cardID)
                #expect(opened != nil, "no submission is recorded for a card with no snapshot")
            }

            let byPhrase = try await reopened.card(phrase: "Α-Σ")
            #expect(byPhrase == lowercase,
                    "the shared key answers with the card the last lookup resolved to")
            let byOtherSpelling = try await reopened.card(phrase: " α-σ ")
            #expect(byOtherSpelling == byPhrase, "and every spelling of it finds one answer")

            // A cache write on its own leaves a key another card answers exactly
            // where it is — even for a newer revision of the card the key no longer
            // names — and the newer revision is still cached under its own id.
            try await reopened.upsert(capitalLater)
            let afterUpsert = try await reopened.card(phrase: "Α-Σ")
            #expect(afterUpsert == lowercase, "the key stayed where the completion put it")
            let upsertByID = try await reopened.card(id: capitalID)
            #expect(upsertByID == capitalLater, "and the newer revision is readable by id")

            let raw = try RawConnection(url: url)
            let keyRows = try raw.int64("SELECT COUNT(*) FROM card_phrase_keys;")
            #expect(keyRows == 1, "one normalized key, one row")
            let snapshotRows = try raw.int64("SELECT COUNT(*) FROM cards;")
            #expect(snapshotRows == 2, "one snapshot row per card id")
            let danglingKeys = try raw.int64("""
                SELECT COUNT(*) FROM card_phrase_keys
                    LEFT JOIN cards ON cards.backend_key = card_phrase_keys.backend_key
                        AND cards.card_id = card_phrase_keys.card_id
                    WHERE cards.card_id IS NULL;
                """)
            #expect(danglingKeys == 0, "a key never names a card this scope has no snapshot for")
        }
    }

    /// ADR 0001 item 8: cards and history are scoped by backend key, so two
    /// stores over one file are two independent views. Switching the base URL
    /// switches both collections at once and nothing leaks between them.
    @Test("One backend scope cannot read another scope's cards or history")
    func backendScopesStaySeparateInOneFile() async throws {
        try await withDatabaseURL { url in
            // One card id in both scopes on purpose: the primary key is the scope
            // plus the id, so the same card from two backends stays two rows.
            let sharedID = UUID()
            let pilotCard = cardEnvelope(id: sharedID, revision: 1, sourcePhrase: "ЁЖ",
                                         meaning: "Пилот.")
            let betaCard = cardEnvelope(id: sharedID, revision: 9, sourcePhrase: "е\u{0308}ж",
                                        meaning: "Пилот-бета.")

            let pilot = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let beta = try SQLiteCardStore(databaseURL: url, backendKey: betaBackend)

            try await pilot.upsert(pilotCard)
            try await beta.upsert(betaCard)
            try await pilot.recordCompletion(card: pilotCard, submittedPhrase: "ЁЖ",
                                             completedAt: instant(0))
            try await beta.recordCompletion(card: betaCard, submittedPhrase: " ЁЖ ",
                                            completedAt: instant(1))

            let inPilot = try await pilot.card(phrase: "ёж")
            #expect(inPilot == pilotCard, "the pilot scope answers")
            let inBeta = try await beta.card(phrase: "ёж")
            #expect(inBeta == betaCard, "the beta scope answers")
            let pilotByID = try await pilot.card(id: sharedID)
            #expect(pilotByID == pilotCard)
            let betaByID = try await beta.card(id: sharedID)
            #expect(betaByID == betaCard)

            let pilotHistory = try await pilot.deviceHistory()
            let betaHistory = try await beta.deviceHistory()
            #expect(pilotHistory.count == 1, "one scope's list holds only its own submissions")
            #expect(betaHistory.count == 1)
            #expect(pilotHistory[0].phrase.utf8.elementsEqual("ЁЖ".utf8))
            #expect(betaHistory[0].phrase.utf8.elementsEqual(" ЁЖ ".utf8))

            let raw = try RawConnection(url: url)
            let cardRows = try raw.int64("SELECT COUNT(*) FROM cards;")
            #expect(cardRows == 2, "the same card id is one row per scope")
            let historyRows = try raw.int64("SELECT COUNT(*) FROM device_history;")
            #expect(historyRows == 2)
        }
    }

    // MARK: - AC3: a completion is all of it or none of it

    /// A failure injected *inside* the completion transaction, after the device
    /// row was already written: the row has to disappear with the snapshot that
    /// never arrived, so the test reads both collections afterwards and the raw
    /// row counts too.
    @Test("A completion transaction that fails stores neither partial row")
    func failedCompletionStoresNeitherPartialRow() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let kept = cardEnvelope(id: UUID(), revision: 9,
                                        sourcePhrase: "делать из мухи слона")
                try await store.upsert(kept)

                // SQLite refuses every insert into `cards` while this trigger is
                // there; the device-history insert succeeds first, so the failure
                // lands with one half of the completion already written.
                let injected = try RawConnection(url: url)
                try injected.run("""
                    CREATE TRIGGER cards_refuse BEFORE INSERT ON cards
                        BEGIN SELECT RAISE(ABORT, 'injected snapshot failure'); END;
                    """)

                let arriving = cardEnvelope(id: UUID(), revision: 4, sourcePhrase: "всё")
                let failure = try await expectFailure {
                    try await store.recordCompletion(card: arriving, submittedPhrase: "всё",
                                                     completedAt: instant(2))
                }
                if case let .sql(_, _, message) = failure {
                    #expect(message.contains("injected snapshot failure"),
                            "SQLite's own reason should reach the caller: \(message)")
                }
                try injected.run("DROP TRIGGER cards_refuse;")

                let snapshot = try await store.card(phrase: "всё")
                #expect(snapshot == nil, "no snapshot stored")
                let snapshotByID = try await store.card(id: arriving.id)
                #expect(snapshotByID == nil, "no snapshot stored")
                let history = try await store.deviceHistory()
                #expect(history.isEmpty, "no history row left behind")
                let untouched = try await store.card(phrase: "делать из мухи слона")
                #expect(untouched == kept, "the earlier snapshot is untouched")

                let raw = try RawConnection(url: url)
                let cardRows = try raw.int64("SELECT COUNT(*) FROM cards;")
                #expect(cardRows == 1)
                let historyRows = try raw.int64("SELECT COUNT(*) FROM device_history;")
                #expect(historyRows == 0)

                // The rolled-back completion left the store usable: the same
                // submission works once the injected failure is gone.
                try await store.recordCompletion(card: arriving, submittedPhrase: "всё",
                                                 completedAt: instant(2))
                let afterRetry = try await store.card(phrase: "Всё")
                #expect(afterRetry == arriving)
                let historyAfterRetry = try await store.deviceHistory()
                #expect(historyAfterRetry.count == 1)
            }
        }
    }

    /// The same rollback on the last write a completion runs: the one that points
    /// the submitted phrase at the new snapshot. It lands after the submission row
    /// and the snapshot row are both already written, so a store that let any part
    /// of it through would leave a submission row for a card no phrase answers, or a
    /// snapshot no phrase can find.
    @Test("A refused phrase-key write takes the snapshot and the row back with it")
    func refusedPhraseKeyWriteRollsBackTheCompletion() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cachedID = UUID()
                let cached = cardEnvelope(id: cachedID, revision: 5, sourcePhrase: "ёж")
                try await store.upsert(cached)

                // The key for this phrase exists by now, so arriving with a newer
                // card means *updating* it: this trigger refuses exactly that write
                // and nothing else the completion does.
                let injected = try RawConnection(url: url)
                try injected.run("""
                    CREATE TRIGGER keys_refuse BEFORE UPDATE ON card_phrase_keys
                        BEGIN SELECT RAISE(ABORT, 'injected phrase-key failure'); END;
                    """)

                let arriving = cardEnvelope(id: UUID(), revision: 7, sourcePhrase: "е\u{0308}ж")
                let failure = try await expectFailure {
                    try await store.recordCompletion(card: arriving, submittedPhrase: "ЁЖ",
                                                     completedAt: instant(3))
                }
                #expect(failure.isConstraintViolation, "SQLite refused the key write")
                if case let .sql(_, _, message) = failure {
                    #expect(message.contains("injected phrase-key failure"),
                            "SQLite's own reason should reach the caller: \(message)")
                }
                try injected.run("DROP TRIGGER keys_refuse;")

                let cachedStillThere = try await store.card(id: cachedID)
                #expect(cachedStillThere == cached, "the cached card is intact")
                let stillAnswers = try await store.card(phrase: "е\u{0308}ж")
                #expect(stillAnswers == cached, "and still answers the phrase it was cached for")
                let nothingForArriving = try await store.card(id: arriving.id)
                #expect(nothingForArriving == nil, "the half-written snapshot is gone too")
                let history = try await store.deviceHistory()
                #expect(history.isEmpty, "the row appended before the failure is gone too")

                let raw = try RawConnection(url: url)
                let historyRows = try raw.int64("SELECT COUNT(*) FROM device_history;")
                #expect(historyRows == 0)
                let snapshotRows = try raw.int64("SELECT COUNT(*) FROM cards;")
                #expect(snapshotRows == 1, "only the snapshot written before the injection")
                let storedRevision = try raw.int64("SELECT revision FROM cards;")
                #expect(storedRevision == 5)

                // The rolled-back completion left the store usable: the same
                // submission works once the refusal is gone, and the card the key
                // leaves keeps its snapshot.
                try await store.recordCompletion(card: arriving, submittedPhrase: "ЁЖ",
                                                 completedAt: instant(3))
                let afterRetry = try await store.card(phrase: "ЁЖ")
                #expect(afterRetry == arriving, "the retry moves the key")
                let leftBehind = try await store.card(id: cachedID)
                #expect(leftBehind == cached, "and leaves the displaced snapshot readable")
            }
        }
    }

    /// The re-keying the card contract forbids, caught before any of it lands: the
    /// same card id arriving under a different source phrase. The store refuses it
    /// instead of rewriting the card's own phrase, and because the refusal happens
    /// inside the completion transaction, the submission row that was already
    /// appended goes back with it — the guard runs before the writes, not after.
    @Test("A card id arriving under another source phrase is refused, row and all")
    func refusedRekeyRollsBackTheAppendedRow() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let cached = cardEnvelope(id: cardID, revision: 5, sourcePhrase: "ёж")
                try await store.upsert(cached)

                let rekeyed = cardEnvelope(id: cardID, revision: 7, sourcePhrase: "всё")
                let failure = try await expectFailure {
                    try await store.recordCompletion(card: rekeyed, submittedPhrase: "всё",
                                                     completedAt: instant(3))
                }
                #expect(failure.isConstraintViolation, "the store refuses the rule the contract names")
                if case let .sql(_, _, message) = failure {
                    #expect(message.contains("already caches that card as"),
                            "and says which phrase it is cached under: \(message)")
                }

                let cachedStillThere = try await store.card(id: cardID)
                #expect(cachedStillThere == cached, "the cached card keeps its own phrase")
                let nothingForKey = try await store.card(phrase: "всё")
                #expect(nothingForKey == nil, "the refused write stored neither card nor key")
                let history = try await store.deviceHistory()
                #expect(history.isEmpty, "the row appended before the refusal is gone too")

                let raw = try RawConnection(url: url)
                let historyRows = try raw.int64("SELECT COUNT(*) FROM device_history;")
                #expect(historyRows == 0)
                let keyRows = try raw.int64("SELECT COUNT(*) FROM card_phrase_keys;")
                #expect(keyRows == 1, "only the key the earlier cache write made")
                let storedRevision = try raw.int64("SELECT revision FROM cards;")
                #expect(storedRevision == 5, "the refused revision never landed")

                // The refusal is about this card's phrase, not about the
                // connection: the same completion lands once the id comes back
                // under the phrase it is cached for.
                let retried = cardEnvelope(id: cardID, revision: 7, sourcePhrase: "ёж")
                try await store.recordCompletion(card: retried, submittedPhrase: "всё",
                                                 completedAt: instant(3))
                let bySubmittedKey = try await store.card(phrase: "всё")
                #expect(bySubmittedKey == retried, "the retry answers what the writer typed")
                let byID = try await store.card(id: cardID)
                #expect(byID == retried, "and the card has one snapshot, its newest revision")
                let byOwnPhrase = try await store.card(phrase: "ёж")
                #expect(byOwnPhrase == retried, "the phrase it is cached for still finds it")
                let historyAfterRetry = try await store.deviceHistory()
                #expect(historyAfterRetry.count == 1, "one row for the completion that landed")
            }
        }
    }

    // MARK: - AC4: revisions

    /// The ticket's worked example: a late arrival of an older revision keeps the
    /// newer snapshot on screen offline, and the writer's submission is still in
    /// history — two decisions in one transaction, with the guard on one of them
    /// (ADR 0001 items 9 and 10).
    @Test("An older revision keeps the newer snapshot and still records the submission")
    func olderRevisionKeepsNewerSnapshotAndRecordsSubmission() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let newer = cardEnvelope(id: cardID, revision: 4, sourcePhrase: "ЁЖ",
                                         meaning: "Версия 4.")
                try await store.upsert(newer)

                let older = cardEnvelope(id: cardID, revision: 3, sourcePhrase: "е\u{0308}ж",
                                         meaning: "Версия 3, запоздалая.")
                try await store.recordCompletion(card: older, submittedPhrase: "ЁЖ",
                                                 completedAt: instant(4))

                let byPhrase = try await store.card(phrase: "ёж")
                #expect(byPhrase == newer, "revision 4 must still be the cached snapshot")
                let byID = try await store.card(id: cardID)
                #expect(byID == newer)
                let history = try await store.deviceHistory()
                #expect(history.count == 1,
                        "the submission is recorded even though the card did not change")
                #expect(history[0].phrase.utf8.elementsEqual("ЁЖ".utf8))
                #expect(history[0].cardID == cardID)

                // The same guard on the plain cache write.
                try await store.upsert(older)
                let afterUpsert = try await store.card(phrase: "ЁЖ")
                #expect(afterUpsert == newer)
                let afterUpsertByID = try await store.card(id: cardID)
                #expect(afterUpsertByID == newer)
            }
        }
    }

    /// "Same or a newer revision" means equal revisions do land — a refreshed copy
    /// of the revision the device already holds is still the newest word on the
    /// card — and that a newer revision always replaces.
    @Test("An equal revision replaces the snapshot and a newer one always wins")
    func equalAndNewerRevisionsReplaceTheSnapshot() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let first = cardEnvelope(id: cardID, revision: 4, sourcePhrase: "ЁЖ",
                                         meaning: "Первое значение.")
                try await store.upsert(first)

                let sameRevision = cardEnvelope(id: cardID, revision: 4, sourcePhrase: "е\u{0308}ж",
                                                meaning: "Та же ревизия, свежие данные.")
                try await store.upsert(sameRevision)
                let afterSame = try await store.card(phrase: "ЁЖ")
                #expect(afterSame == sameRevision, "an equal revision may replace the snapshot")

                let newer = cardEnvelope(id: cardID, revision: 5, sourcePhrase: "ЁЖ",
                                         meaning: "Версия 5.")
                try await store.upsert(newer)
                let afterNewer = try await store.card(phrase: "е\u{0308}ж")
                #expect(afterNewer == newer)

                let olderAgain = cardEnvelope(id: cardID, revision: 2, sourcePhrase: "ЁЖ",
                                              meaning: "Запоздалая версия 2.")
                try await store.upsert(olderAgain)
                let afterOlderAgain = try await store.card(id: cardID)
                #expect(afterOlderAgain == newer, "the newest revision survives a late older one")

                let raw = try RawConnection(url: url)
                let storedRevision = try raw.int64("SELECT revision FROM cards;")
                #expect(storedRevision == 5)
            }
        }
    }

    // MARK: - Submitted spellings

    /// Repeats of the same phrase are separate lookups and separate rows, and
    /// each row shows what the writer typed. Swift's `==` calls `ЁЖ` and
    /// `е\u{0308}ж` the same string, so the rows are compared byte by byte.
    @Test("Two spellings of one phrase are two submissions and one cached card")
    func submittedSpellingsStaySeparateRows() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let first = cardEnvelope(id: cardID, revision: 1, sourcePhrase: "ЁЖ")
                // The backend keys the card by its stored source, so a second
                // lookup of the same card answers with the same source phrase;
                // only what the writer submitted differs. The ticket's example
                // pair is the first two rows: `ЁЖ` then `ёж`, one card.
                try await store.recordCompletion(card: first, submittedPhrase: "ЁЖ",
                                                 completedAt: instant(5))
                try await store.recordCompletion(card: first, submittedPhrase: "ёж",
                                                 completedAt: instant(6))
                let corrected = cardEnvelope(id: cardID, revision: 2, sourcePhrase: "ЁЖ",
                                             meaning: "После правки.")
                try await store.recordCompletion(card: corrected, submittedPhrase: "е\u{0308}ж",
                                                 completedAt: instant(7))

                let raw = try RawConnection(url: url)
                let cardRows = try raw.int64("SELECT COUNT(*) FROM cards;")
                #expect(cardRows == 1, "one card, one cached snapshot")
                let cached = try await store.card(id: cardID)
                #expect(cached == corrected, "the newest revision is what the card holds")
                let byNormalizedPhrase = try await store.card(phrase: "ЁЖ")
                #expect(byNormalizedPhrase == corrected,
                        "and the phrase key finds that same snapshot")

                let history = try await store.deviceHistory()
                #expect(history.count == 3, "three submissions, three rows")
                #expect(history.map(\.cardID) == [cardID, cardID, cardID])
                #expect(history[0].phrase.utf8.elementsEqual("ЁЖ".utf8))
                #expect(history[1].phrase.utf8.elementsEqual("ёж".utf8))
                #expect(history[2].phrase.utf8.elementsEqual("е\u{0308}ж".utf8))
                // Swift's `==` reads the decomposed and precomposed spellings as
                // the same string, so equality is not what separates these rows:
                // the bytes are, and they are what the store kept apart.
                #expect(history[1].phrase == history[2].phrase,
                        "Swift calls the two spellings the same phrase")
                #expect(!history[1].phrase.utf8.elementsEqual(history[2].phrase.utf8),
                        "the store kept the two spellings apart as bytes")
                #expect(!history[0].phrase.utf8.elementsEqual(history[1].phrase.utf8),
                        "the case pair is kept apart as bytes too")
                #expect(Set(history.map(\.id)).count == 3, "one row identity per submission")
            }
        }
    }

    /// The history list is what this store exists to feed, and a list renders rows
    /// by an identity of their own: `DeviceHistoryEntry` is `Identifiable` and its
    /// `id` is the row's UUID, so a view never has to invent an identity per row —
    /// and re-invent a different one on the next read — to tell two submissions of
    /// one phrase apart.
    @Test("A device-history entry is identifiable by its own row id")
    func deviceHistoryEntriesCarryTheirOwnIdentity() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                let card = cardEnvelope(id: cardID, revision: 1, sourcePhrase: "ЁЖ")
                try await store.recordCompletion(card: card, submittedPhrase: "ЁЖ",
                                                 completedAt: instant(0))
                try await store.recordCompletion(card: card, submittedPhrase: "ёж",
                                                 completedAt: instant(1))

                let history = try await store.deviceHistory()
                #expect(history.count == 2, "two submissions, two entries")
                // Reading the identities through `Identifiable` is the assertion:
                // this line does not compile unless the store's entry carries its
                // own identity, which is what a `List` asks for.
                let rowIDs = identityOf(history)
                #expect(rowIDs == history.map(\.id), "the identity is the entry's own id")
                #expect(Set(rowIDs).count == 2, "one row, one identity")
            }
        }
    }

    // MARK: - Statements, WAL and the busy timeout

    /// Statements are prepared once and run again for every lookup, so a binding
    /// left behind by one run is a wrong answer on the next. Two cards and two
    /// phrase keys are written and read on every round, and the two submissions
    /// in a round share one instant, so the order the list comes back in is the
    /// sequence column's doing rather than the timestamps'.
    @Test("Reused statements keep each run's bindings and order straight")
    func reusedStatementsKeepEachRunsBindings() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let firstID = UUID()
                let secondID = UUID()
                let rounds = 20
                var expectedSubmissions: [String] = []
                var expectedCardIDs: [UUID] = []
                var expectedInstants: [Date] = []

                for round in 1...rounds {
                    let first = cardEnvelope(id: firstID, revision: round, sourcePhrase: "ЁЖ",
                                             meaning: "Значение \(round).")
                    let second = cardEnvelope(id: secondID, revision: round,
                                              sourcePhrase: "делать из мухи слона",
                                              meaning: "Meaning \(round).")
                    try await store.recordCompletion(card: first,
                                                     submittedPhrase: "ЁЖ \(round)",
                                                     completedAt: instant(round))
                    try await store.recordCompletion(card: second,
                                                     submittedPhrase: "Делать из мухи слона \(round)",
                                                     completedAt: instant(round))
                    expectedSubmissions += ["ЁЖ \(round)", "Делать из мухи слона \(round)"]
                    expectedCardIDs += [firstID, secondID]
                    expectedInstants += [instant(round), instant(round)]

                    // Read both cards by phrase and by id after every write: a
                    // stale binding shows up as the wrong card, not as a crash.
                    let firstByPhrase = try await store.card(phrase: "ёж")
                    #expect(firstByPhrase == first, "round \(round): the ёж key")
                    let firstByID = try await store.card(id: firstID)
                    #expect(firstByID == first, "round \(round): the ёж card id")
                    let secondByPhrase = try await store.card(
                        phrase: "\u{00a0}ДЕЛАТЬ из  мухи слона\u{00a0}")
                    #expect(secondByPhrase == second, "round \(round): the long key")
                    let secondByID = try await store.card(id: secondID)
                    #expect(secondByID == second, "round \(round): the long card id")
                }

                let history = try await store.deviceHistory()
                #expect(history.count == rounds * 2)
                #expect(history.map(\.phrase) == expectedSubmissions,
                        "submissions come back in the order they happened")
                #expect(history.map(\.cardID) == expectedCardIDs)
                #expect(history.map(\.completedAt) == expectedInstants,
                        "equal instants do not scramble the order")

                // And nothing from those forty store calls is still running.
                // Truncating the write-ahead log is something SQLite refuses
                // while a reader is partway through it or a writer still holds a
                // transaction open — `checkpointNoticesAReadStillUsingTheLog`
                // shows the refusal — so an empty log here, with the store still
                // open, says every reused statement released its cursor and every
                // completion committed.
                let probe = try RawConnection(url: url)
                let checkpoint = try probe.checkpointAndTruncate()
                #expect(checkpoint == (busy: 0, log: 0, checkpointed: 0),
                        "a read cursor or an open transaction outlived a store call: \(checkpoint)")
            }
        }
    }

    /// The control for the checkpoint above: the same call on the same kind of
    /// file, with a read that is still using the log. Without this the empty
    /// result in the reuse test would prove nothing, because a log that was
    /// already empty truncates no matter what left it empty.
    @Test("A checkpoint notices a read that is still using the log")
    func checkpointNoticesAReadStillUsingTheLog() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let cardID = UUID()
                try await store.upsert(cardEnvelope(id: cardID, revision: 1, sourcePhrase: "ЁЖ"))

                let reader = try RawConnection(url: url)
                try reader.beginRead("SELECT card_id FROM cards;")

                // Pages the reader above has never seen: this is what the log
                // grows from, and it is why a checkpoint cannot truncate it yet.
                try await store.upsert(cardEnvelope(id: cardID, revision: 2, sourcePhrase: "ЁЖ"))

                let probe = try RawConnection(url: url)
                let blocked = try probe.checkpointAndTruncate()
                #expect(blocked.busy != 0 || blocked.log > 0,
                        "a reader still on the old snapshot did not stop the truncation: \(blocked)")

                try reader.endRead()
                let cleared = try probe.checkpointAndTruncate()
                #expect(cleared == (busy: 0, log: 0, checkpointed: 0),
                        "the log still held pages after the reader left: \(cleared)")
            }
        }
    }

    @Test("The store opens the file in WAL with a bounded busy timeout")
    func storeOpensInWALWithBoundedBusyTimeout() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                let settings = try await store.storageSettings
                #expect(settings.journalMode == "wal",
                        "a reader must not block a completion that is committing")
                #expect(settings.busyTimeoutMilliseconds == SQLiteConnection.busyTimeoutMilliseconds,
                        "the timeout the store asks for is the one its connection has")
                #expect(settings.busyTimeoutMilliseconds > 0,
                        "zero would fail at once instead of waiting for a co-writer")
                #expect(settings.busyTimeoutMilliseconds <= 5_000,
                        "the wait for another writer has to be bounded")
            }
            // Journal mode is a property of the file, so a plain connection on
            // the same path sees the same thing.
            let raw = try RawConnection(url: url)
            let journalMode = try raw.text("PRAGMA journal_mode;")
            #expect(journalMode == "wal")
        }
    }

    /// The mode is confirmed rather than assumed. A second store that opens a file
    /// while another writer is mid-transaction cannot put that file into
    /// write-ahead logging, and it is refused — with SQLite's own reason and the
    /// setting it could not confirm — instead of carrying on as a store whose
    /// readers are not really independent.
    @Test("A file that will not enter WAL at open time is refused, with SQLite's reason")
    func storeRefusesAFileThatCannotEnterWAL() async throws {
        try await withDatabaseURL { url in
            let writer = try RawConnection(url: url)
            try writer.run("BEGIN IMMEDIATE;")
            // The write is what takes the lock a journal-mode change needs, so the
            // file is still in its original mode with a writer standing on it.
            try writer.run("CREATE TABLE a_write_in_progress (n INTEGER);")

            let failure = try await expectFailure {
                _ = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            }
            #expect(failure.description.contains("journal_mode=WAL"),
                    "the refusal should name the setting it could not confirm: \(failure.description)")
            #expect(failure.description.contains("locked"),
                    "and carry SQLite's own reason: \(failure.description)")

            // The refusal left the file alone: once the other writer is done with
            // it, the store opens it in WAL like any other.
            try writer.run("COMMIT;")
            try await withStore(at: url) { store in
                let settings = try await store.storageSettings
                #expect(settings.journalMode == "wal")
                try await store.upsert(cardEnvelope(id: UUID(), revision: 1, sourcePhrase: "ЁЖ"))
                let cached = try await store.card(phrase: "е\u{0308}ж")
                #expect(cached != nil)
            }
        }
    }

    // MARK: - Schema initialization

    @Test("A fresh install reaches schema version 3 and reopening runs no further step")
    func freshInstallReachesVersionThree() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                try await store.upsert(cardEnvelope(id: UUID(), revision: 3, sourcePhrase: "ЁЖ"))
                try await store.recordCompletion(card: cardEnvelope(id: UUID(), revision: 1,
                                                                    sourcePhrase: "всё"),
                                                 submittedPhrase: "всё", completedAt: instant(0))
            }

            let raw = try RawConnection(url: url)
            let version = try raw.int64("PRAGMA user_version;")
            #expect(version == 3, "a fresh install is at the version this build knows")
            let tables = try raw.int64("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table';")
            #expect(tables == 4, "cards, card_phrase_keys, device_history and server_history")

            // The version is already current, so the second open runs no DDL at
            // all and finds both collections exactly as they were left.
            try await withStore(at: url) { store in
                let cached = try await store.card(phrase: "е\u{0308}ж")
                #expect(cached != nil)
                let history = try await store.deviceHistory()
                #expect(history.count == 1)
                let serverRows = try await store.serverHistory()
                #expect(serverRows.isEmpty)
                let settings = try await store.storageSettings
                #expect(settings.journalMode == "wal")
            }
            let versionAfterReopen = try raw.int64("PRAGMA user_version;")
            #expect(versionAfterReopen == 3)
            let tablesAfterReopen = try raw.int64(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table';")
            #expect(tablesAfterReopen == 4, "the current file ran no further step")
        }
    }

    /// Creating the tables, checking that they are the tables the store's own
    /// statements read, and recording the version are one transaction. A schema
    /// this build cannot use therefore leaves no version bump and no half-built
    /// schema behind, so a later launch can still try.
    @Test("A schema this build cannot read rolls the version bump back")
    func unreadableSchemaRollsBackTheVersionBump() async throws {
        try await withDatabaseURL { url in
            let blocking = try RawConnection(url: url)
            try blocking.run("CREATE TABLE cards (nonsense INTEGER);")

            let failure = try await expectFailure {
                _ = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            }
            #expect(failure.description.contains("FROM cards"),
                    "the failure should name the table whose schema is unreadable: \(failure.description)")
            #expect(failure.description.contains("normalized_phrase"),
                    "and the columns the store's statements need from it")

            let raw = try RawConnection(url: url)
            let version = try raw.int64("PRAGMA user_version;")
            #expect(version == 0, "the bump to version 1 rolled back with the step")
            let historyTable = try raw.int64(
                "SELECT COUNT(*) FROM sqlite_master WHERE name = 'device_history';")
            #expect(historyTable == 0, "the table this step did create rolled back with it")
            let keyTable = try raw.int64(
                "SELECT COUNT(*) FROM sqlite_master WHERE name = 'card_phrase_keys';")
            #expect(keyTable == 0, "so did the phrase mapping it created on the way")

            // And the file is still openable by a build that knows the schema:
            // with the impostor table gone, the same step applies cleanly, and
            // the version-2 and version-3 steps that follow it land in the same open.
            try blocking.run("DROP TABLE cards;")
            try await withStore(at: url) { store in
                let history = try await store.deviceHistory()
                #expect(history.isEmpty)
            }
            let versionAfterRepair = try raw.int64("PRAGMA user_version;")
            #expect(versionAfterRepair == 3)
        }
    }

    /// What a file looks like when two openers planned the same migration and one
    /// of them got there first: the schema and the rows are already there, and the
    /// recorded version is behind. Running the steps again over that has to change
    /// nothing but the version they record — the DDL is `IF NOT EXISTS` for exactly
    /// this, and `DatabaseMigration.apply` reads the version under the same write
    /// lock it applies the steps under so an opener that waits behind another
    /// commit re-plans from the version the first one recorded.
    @Test("Re-running a step over a schema that is already there keeps every row")
    func migrationReplaysOverExistingTables() async throws {
        try await withDatabaseURL { url in
            try await withStore(at: url) { store in
                try await store.upsert(cardEnvelope(id: UUID(), revision: 2, sourcePhrase: "ЁЖ"))
                try await store.recordCompletion(card: cardEnvelope(id: UUID(), revision: 1,
                                                                    sourcePhrase: "всё"),
                                                 submittedPhrase: "всё", completedAt: instant(0))
                try await store.mergeServerHistory(HistoryPage(
                    items: [serverItem(id: "77", cardId: UUID(), phrase: "ЁЖ")],
                    nextBefore: nil))
            }

            let raw = try RawConnection(url: url)
            let versionBeforeReplay = try raw.int64("PRAGMA user_version;")
            #expect(versionBeforeReplay == 3)
            // The version record goes missing while every table and row stays.
            try raw.run("PRAGMA user_version = 0;")

            try await withStore(at: url) { store in
                let cached = try await store.card(phrase: "е\u{0308}ж")
                #expect(cached != nil, "the replayed step did not disturb the snapshot")
                let history = try await store.deviceHistory()
                #expect(history.count == 1, "or the submission")
                let serverRows = try await store.serverHistory()
                // The version-3 step drops and recreates the server-history
                // cache, so a full replay from version 0 empties it.
                #expect(serverRows.isEmpty, "the version-3 step drops the cached server history")
            }

            let versionAfterReplay = try raw.int64("PRAGMA user_version;")
            #expect(versionAfterReplay == 3, "the version is recorded again")
            let snapshotRows = try raw.int64("SELECT COUNT(*) FROM cards;")
            #expect(snapshotRows == 2, "the replay added no snapshot")
            let keyRows = try raw.int64("SELECT COUNT(*) FROM card_phrase_keys;")
            #expect(keyRows == 2, "or no phrase key: still one per normalized phrase")
            let serverHistoryRows = try raw.int64("SELECT COUNT(*) FROM server_history;")
            #expect(serverHistoryRows == 0, "the version-3 step recreated the cache empty")
        }
    }

    /// A database written by a newer build is refused rather than quietly
    /// downgraded, and it is left exactly as it was found.
    @Test("A database from a newer build is refused and left alone")
    func newerSchemaVersionIsRefusedAndLeftAlone() async throws {
        try await withDatabaseURL { url in
            let future = try RawConnection(url: url)
            try future.run("PRAGMA user_version = 99;")

            _ = try await expectFailure {
                _ = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            }

            let raw = try RawConnection(url: url)
            let version = try raw.int64("PRAGMA user_version;")
            #expect(version == 99, "the refusal changed nothing")
            let objects = try raw.int64("SELECT COUNT(*) FROM sqlite_master;")
            #expect(objects == 0, "nothing was created in a file this build refused")
        }
    }

    // MARK: - Server history (GH-131)

    /// AC1, the fresh-install half: a page merged into a database this build
    /// created survives the relaunch field for field — the id as the exact
    /// decimal string, the phrase and source language as the server's text,
    /// and the instant to the microsecond — even though no snapshot of the
    /// card was ever cached beside it.
    @Test("A fresh install caches a server-history page and reopens it unchanged")
    func freshInstallCachesAndReopensServerHistory() async throws {
        try await withDatabaseURL { url in
            let cardID = UUID()
            // The wire instant, partway through a second at microsecond
            // precision: a store that cut the fraction fails the equality.
            let lookedUpAt = microInstant(11, 654_321)

            try await withStore(at: url) { store in
                try await store.mergeServerHistory(HistoryPage(
                    items: [serverItem(id: "42", cardId: cardID, phrase: "ЁЖ",
                                       sourceLanguage: "ru", lookedUpAt: lookedUpAt)],
                    nextBefore: "42"))
            }

            let reopened = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let history = try await reopened.serverHistory()
            #expect(history.count == 1, "one server row, one cache entry")
            #expect(history[0] == HistoryItem(id: "42", cardId: cardID, phrase: "ЁЖ",
                                              sourceLanguage: "ru", lookedUpAt: lookedUpAt),
                    "the reopened row keeps every field the wire carried")
            #expect(history[0].lookedUpAt == lookedUpAt,
                    "the instant survives to the microsecond it arrived at")

            // The row persisted although this device never cached the card:
            // `server_history` names the card by the id the server gave it and
            // holds no reference into `cards`.
            let raw = try RawConnection(url: url)
            let snapshotRows = try raw.int64("SELECT COUNT(*) FROM cards;")
            #expect(snapshotRows == 0, "no snapshot was needed for the server row")
            let version = try raw.int64("PRAGMA user_version;")
            #expect(version == 3, "the fresh install is at the version that has the table")
        }
    }

    /// AC1, the upgrade half: a file left by a version-1 build — the three
    /// original tables and a device submission in them — is brought to version
    /// 3 in place, keeps every row it already had, and then supports server
    /// history exactly like a fresh install.
    @Test("A version-1 database upgrades to server history and keeps its rows")
    func versionOneDatabaseUpgradesToServerHistory() async throws {
        try await withDatabaseURL { url in
            // The version-1 schema exactly as the first migration step wrote
            // it, plus one device submission and one cached card in it.
            let v1 = try RawConnection(url: url)
            try v1.run("""
                CREATE TABLE cards (
                    backend_key TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    normalized_phrase TEXT NOT NULL,
                    revision INTEGER NOT NULL,
                    card_json TEXT NOT NULL,
                    PRIMARY KEY (backend_key, card_id)
                );
                """)
            try v1.run("""
                CREATE TABLE card_phrase_keys (
                    backend_key TEXT NOT NULL,
                    normalized_phrase TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    PRIMARY KEY (backend_key, normalized_phrase)
                );
                """)
            try v1.run("""
                CREATE TABLE device_history (
                    id TEXT NOT NULL,
                    backend_key TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    phrase TEXT NOT NULL,
                    completed_at_reference_seconds REAL NOT NULL,
                    sequence INTEGER NOT NULL,
                    PRIMARY KEY (backend_key, id)
                );
                """)
            try v1.run("PRAGMA user_version = 1;")
            let legacyCardID = UUID()
            let legacyCompletedAt = microInstant(3, 111_222)
            try v1.run("INSERT INTO device_history "
                + "(id, backend_key, card_id, phrase, completed_at_reference_seconds, sequence) "
                + "VALUES ('\(UUID().uuidString)', '\(pilotBackend)', "
                + "'\(legacyCardID.uuidString)', 'старое', "
                + "\(legacyCompletedAt.timeIntervalSinceReferenceDate), 1);")

            // Opening the upgraded file runs the version-2 and version-3 steps in place.
            try await withStore(at: url) { store in
                let legacyHistory = try await store.deviceHistory()
                #expect(legacyHistory.count == 1, "the version-1 row survived the upgrade")
                #expect(legacyHistory[0].cardID == legacyCardID)
                #expect(legacyHistory[0].completedAt == legacyCompletedAt)
                #expect(legacyHistory[0].outcome == "completed")

                try await store.mergeServerHistory(HistoryPage(
                    items: [serverItem(id: "5", cardId: UUID(), phrase: "всё")],
                    nextBefore: nil))
                let serverRows = try await store.serverHistory()
                #expect(serverRows.count == 1, "the upgraded database supports server history")
            }

            let raw = try RawConnection(url: url)
            let version = try raw.int64("PRAGMA user_version;")
            #expect(version == 3, "the upgrade recorded version 3")
            let deviceHistoryRows = try raw.int64("SELECT COUNT(*) FROM device_history;")
            #expect(deviceHistoryRows == 1, "the upgrade added no device row")
            let serverHistoryRows = try raw.int64("SELECT COUNT(*) FROM server_history;")
            #expect(serverHistoryRows == 1, "one server row from the merge")
        }
    }

    @Test("A version-2 database upgrades to version 3 keeping its device row as completed")
    func versionTwoRowsSurviveTheUpgradeToThree() async throws {
        try await withDatabaseURL { url in
            let v2 = try RawConnection(url: url)
            try v2.run("""
                CREATE TABLE cards (
                    backend_key TEXT NOT NULL, card_id TEXT NOT NULL,
                    normalized_phrase TEXT NOT NULL, revision INTEGER NOT NULL,
                    card_json TEXT NOT NULL, PRIMARY KEY (backend_key, card_id));
                """)
            try v2.run("""
                CREATE TABLE card_phrase_keys (
                    backend_key TEXT NOT NULL, normalized_phrase TEXT NOT NULL,
                    card_id TEXT NOT NULL,
                    PRIMARY KEY (backend_key, normalized_phrase));
                """)
            try v2.run("""
                CREATE TABLE device_history (
                    id TEXT NOT NULL, backend_key TEXT NOT NULL,
                    card_id TEXT NOT NULL, phrase TEXT NOT NULL,
                    completed_at_reference_seconds REAL NOT NULL,
                    sequence INTEGER NOT NULL,
                    PRIMARY KEY (backend_key, id));
                """)
            try v2.run("CREATE INDEX device_history_order ON device_history (backend_key, sequence);")
            try v2.run("""
                CREATE TABLE server_history (
                    backend_key TEXT NOT NULL, history_id TEXT NOT NULL,
                    card_id TEXT NOT NULL, phrase TEXT NOT NULL,
                    source_language TEXT NOT NULL, looked_up_at REAL NOT NULL,
                    PRIMARY KEY (backend_key, history_id));
                """)
            try v2.run("PRAGMA user_version = 2;")
            let legacyCardID = UUID()
            let completedAt = microInstant(2, 500_000)
            try v2.run("INSERT INTO device_history "
                + "(id, backend_key, card_id, phrase, completed_at_reference_seconds, sequence) "
                + "VALUES ('\(UUID().uuidString)', '\(pilotBackend)', "
                + "'\(legacyCardID.uuidString)', 'старое', "
                + "\(completedAt.timeIntervalSinceReferenceDate), 1);")

            try await withStore(at: url) { store in
                let history = try await store.deviceHistory()
                #expect(history.count == 1)
                #expect(history[0].cardID == legacyCardID)
                #expect(history[0].outcome == "completed")
                #expect(history[0].completedAt == completedAt)
            }
            let raw = try RawConnection(url: url)
            #expect(try raw.int64("PRAGMA user_version;") == 3)
        }
    }

    /// AC2: the merge is idempotent. The rows key on the backend scope plus
    /// the history id the server gave, so replaying the same page — within one
    /// session or across a relaunch — lands on the same keys and leaves the
    /// cache exactly as the first merge left it.
    @Test("Merging one page twice does not duplicate rows")
    func mergingOnePageTwiceDoesNotDuplicateRows() async throws {
        try await withDatabaseURL { url in
            let firstID = UUID()
            let secondID = UUID()
            let page = HistoryPage(
                items: [serverItem(id: "10", cardId: firstID, phrase: "ЁЖ",
                                   lookedUpAt: instant(1)),
                        serverItem(id: "9", cardId: secondID, phrase: "всё",
                                   lookedUpAt: instant(0))],
                nextBefore: "9")

            try await withStore(at: url) { store in
                try await store.mergeServerHistory(page)
                // The same page again, then again: idempotent by contract.
                try await store.mergeServerHistory(page)
                try await store.mergeServerHistory(page)

                let history = try await store.serverHistory()
                // The page was built newest-id-first ("10" then "9"), which is
                // exactly the order the store answers with.
                #expect(history == page.items, "the cache holds exactly the page, once")
            }

            // And the same merge replayed by a later session changes nothing
            // either, because the keys the rows carry are the server's own.
            let reopened = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            try await reopened.mergeServerHistory(page)
            let afterRelaunch = try await reopened.serverHistory()
            #expect(afterRelaunch == page.items)

            let raw = try RawConnection(url: url)
            let serverHistoryRows = try raw.int64("SELECT COUNT(*) FROM server_history;")
            #expect(serverHistoryRows == 2, "two server ids, two rows — three merges later")
        }
    }

    /// AC3: the server-history half never touches the device-history half. A
    /// page merged over a card this device also submitted keeps both rows as
    /// they were — the submission still shows the spelling the writer typed,
    /// the snapshot still answers, and no row count moved.
    @Test("A server-history merge changes no device-history rows")
    func serverHistoryMergeChangesNoDeviceHistoryRows() async throws {
        try await withDatabaseURL { url in
            let cardID = UUID()
            let card = cardEnvelope(id: cardID, revision: 2, sourcePhrase: "ЁЖ")

            try await withStore(at: url) { store in
                try await store.recordCompletion(card: card, submittedPhrase: " ЁЖ ",
                                                 completedAt: instant(7))
                // A server row for the same card, under a server id of its own.
                try await store.mergeServerHistory(HistoryPage(
                    items: [serverItem(id: "77", cardId: cardID, phrase: "ЁЖ",
                                       sourceLanguage: "ru", lookedUpAt: instant(6))],
                    nextBefore: nil))

                let history = try await store.deviceHistory()
                #expect(history.count == 1, "still exactly the one submission")
                #expect(history[0].cardID == cardID)
                #expect(history[0].phrase.utf8.elementsEqual(" ЁЖ ".utf8),
                        "the submission keeps the spelling the writer typed")
                #expect(history[0].completedAt == instant(7))
                let cached = try await store.card(id: cardID)
                #expect(cached == card, "the device's own snapshot is untouched")

                let raw = try RawConnection(url: url)
                let deviceHistoryRows = try raw.int64("SELECT COUNT(*) FROM device_history;")
                #expect(deviceHistoryRows == 1)
                let snapshotRows = try raw.int64("SELECT COUNT(*) FROM cards;")
                #expect(snapshotRows == 1)
                let serverHistoryRows = try raw.int64("SELECT COUNT(*) FROM server_history;")
                #expect(serverHistoryRows == 1, "the merge wrote to its own table only")
            }
        }
    }

    /// AC4 and the ticket's worked example: ids `9`, `10` and `9007199254740993`
    /// order `9007199254740993`, `10`, `9`. The comparison runs on the decimal
    /// strings by significant digit count and lexicographic value, never
    /// through a float — `9007199254740993` is past the first integer a
    /// `Double` cannot hold exactly — and two rows sharing one card UUID both
    /// persist.
    @Test("Server-history order treats large ids as exact decimal strings")
    func serverHistoryOrdersLargeIdsExactly() async throws {
        try await withDatabaseURL { url in
            // One card behind three server rows: the primary key is the scope
            // plus the history id, so rows sharing a card UUID are three rows.
            let sharedCardID = UUID()
            let otherCardID = UUID()
            let page = HistoryPage(
                items: [serverItem(id: "9", cardId: sharedCardID, phrase: "девять",
                                   lookedUpAt: instant(0)),
                        serverItem(id: "10", cardId: sharedCardID, phrase: "десять",
                                   lookedUpAt: instant(1)),
                        serverItem(id: "9007199254740993", cardId: sharedCardID,
                                   phrase: "за пределами double", lookedUpAt: instant(2)),
                        serverItem(id: "8", cardId: otherCardID, phrase: "восемь",
                                   lookedUpAt: instant(3))],
                nextBefore: nil)

            try await withStore(at: url) { store in
                try await store.mergeServerHistory(page)
                let history = try await store.serverHistory()

                // Descending by exact value: a lexicographic order would put
                // "9" first and a float cast would collide the two 16-digit
                // neighbours; both failures show up here.
                #expect(history.map(\.id) == ["9007199254740993", "10", "9", "8"],
                        "the order is numeric on the exact decimal strings")
                let bySharedID = history.filter { $0.cardId == sharedCardID }
                #expect(bySharedID.count == 3, "two rows sharing one card UUID both persist")
                #expect(history.map(\.phrase) == ["за пределами double", "десять", "девять",
                                                  "восемь"])
            }

            // The large id came back as the exact wire string, not a rounded
            // number wearing one.
            let raw = try RawConnection(url: url)
            let storedID = try raw.text("""
                SELECT history_id FROM server_history WHERE length(history_id) = 16;
                """)
            #expect(storedID == "9007199254740993", "the column holds the wire string exactly")
        }
    }

    /// ADR 0001 item 8 for the new table: the partition is the backend scope,
    /// so the same server id merged into two scopes is two rows, and each
    /// scope's list answers with only its own.
    @Test("Server history is partitioned by backend scope in one file")
    func serverHistoryIsPartitionedByBackendScope() async throws {
        try await withDatabaseURL { url in
            let pilotCardID = UUID()
            let betaCardID = UUID()

            let pilot = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let beta = try SQLiteCardStore(databaseURL: url, backendKey: betaBackend)

            // The same server id in both scopes on purpose: the primary key is
            // the scope plus the id, so it stays two rows.
            try await pilot.mergeServerHistory(HistoryPage(
                items: [serverItem(id: "77", cardId: pilotCardID, phrase: "пилот")],
                nextBefore: nil))
            try await beta.mergeServerHistory(HistoryPage(
                items: [serverItem(id: "77", cardId: betaCardID, phrase: "бета")],
                nextBefore: nil))

            let inPilot = try await pilot.serverHistory()
            #expect(inPilot.count == 1, "one scope's cache holds only its own rows")
            #expect(inPilot[0].cardId == pilotCardID)
            #expect(inPilot[0].phrase == "пилот")
            let inBeta = try await beta.serverHistory()
            #expect(inBeta.count == 1)
            #expect(inBeta[0].cardId == betaCardID)
            #expect(inBeta[0].phrase == "бета")

            let raw = try RawConnection(url: url)
            let serverHistoryRows = try raw.int64("SELECT COUNT(*) FROM server_history;")
            #expect(serverHistoryRows == 2, "the same server id is one row per scope")
        }
    }

    /// The store is reachable through the protocol for the new methods too:
    /// later tickets hold a `CardStore`, not a `SQLiteCardStore`.
    @Test("Server history is usable through the CardStore protocol")
    func serverHistoryUsableThroughTheCardStoreProtocol() async throws {
        try await withDatabaseURL { url in
            let store: CardStore = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let cardID = UUID()
            try await store.mergeServerHistory(HistoryPage(
                items: [serverItem(id: "3", cardId: cardID, phrase: "ЁЖ",
                                   lookedUpAt: instant(0))],
                nextBefore: nil))
            let history = try await store.serverHistory()
            #expect(history.count == 1)
            #expect(history[0].id == "3")
            #expect(history[0].cardId == cardID)
            let deviceHistory = try await store.deviceHistory()
            #expect(deviceHistory.isEmpty, "the device half is a separate collection")
        }
    }

    // MARK: - Where the file goes

    @Test("One container always resolves to the same database file")
    func locationIsStableForAContainer() throws {
        let container = newContainer()
        let resolved = try DatabaseLocation.databaseURL(containerURL: container)
        let again = try DatabaseLocation.databaseURL(containerURL: container)
        #expect(resolved == again, "the same container must resolve to the same file next launch")
        #expect(resolved.lastPathComponent == DatabaseLocation.databaseFileName)

        // A trailing slash or a "." step names the same directory, so it must not
        // move the cache to a new file.
        let spelledDifferently = URL(fileURLWithPath: "\(container.path)/./")
        let resolvedAgain = try DatabaseLocation.databaseURL(containerURL: spelledDifferently)
        #expect(resolved == resolvedAgain, "the same directory in another spelling")

        // A different container is a different database.
        let elsewhere = try DatabaseLocation.databaseURL(containerURL: newContainer())
        #expect(resolved != elsewhere)

        // Something that is not a path on disk cannot hold it.
        #expect(throws: CardStoreFailure.self) {
            _ = try DatabaseLocation.databaseURL(containerURL: URL(string: "https://pilot.example.org")!)
        }
    }

    /// The first launch into a container the system has not created yet still
    /// gets a working database.
    @Test("Opening a database whose container does not exist yet creates it")
    func openingCreatesAMissingContainer() async throws {
        let root = newContainer()
        let container = root.appending(path: "Support")
        let url = try DatabaseLocation.databaseURL(containerURL: container)
        #expect(!FileManager.default.fileExists(atPath: container.path))
        defer { try? FileManager.default.removeItem(at: root) }

        try await withStore(at: url) { store in
            try await store.upsert(cardEnvelope(id: UUID(), revision: 1, sourcePhrase: "ЁЖ"))
            #expect(FileManager.default.fileExists(atPath: container.path),
                    "the container was created on the way to the file")
            #expect(FileManager.default.fileExists(atPath: url.path))
        }
    }

    /// The view models in later tickets hold a `CardStore`, not a
    /// `SQLiteCardStore`, so the protocol has to carry everything this ticket
    /// promises — including through an actor behind the existential.
    @Test("The store is usable through the CardStore protocol")
    func usableThroughTheCardStoreProtocol() async throws {
        try await withDatabaseURL { url in
            let store: CardStore = try SQLiteCardStore(databaseURL: url, backendKey: pilotBackend)
            let cached = cardEnvelope(id: UUID(), revision: 1, sourcePhrase: "ЁЖ")

            try await store.upsert(cached)
            try await store.recordCompletion(card: cached, submittedPhrase: " ЁЖ ",
                                             completedAt: instant(0))

            let byPhrase = try await store.card(phrase: "ёж")
            #expect(byPhrase == cached)
            let byID = try await store.card(id: cached.id)
            #expect(byID == cached)
            let miss = try await store.card(phrase: "всё")
            #expect(miss == nil)
            let history = try await store.deviceHistory()
            #expect(history.count == 1)
            #expect(history[0].phrase.utf8.elementsEqual(" ЁЖ ".utf8))
            #expect(history[0].completedAt == instant(0))
        }
    }
}

// MARK: - Test scaffolding

/// The two scopes these tests use: one host, and the same host with a base path,
/// which ADR 0001 says are different backends.
private let pilotBackend = "https://pilot.example.org"
private let betaBackend = "https://pilot.example.org/pilot-b"

/// A card in the contract shape, with a timestamp derived from its revision.
///
/// The timestamp is microsecond-precise rather than a whole second on purpose:
/// a lookup backend stamps a generated card with its system clock and stores it
/// at microsecond precision, so this is the shape of `updatedAt` a real lookup
/// hands the cache — and a cache that quietly kept only milliseconds fails the
/// envelope comparisons here instead of passing them.
private func cardEnvelope(id: UUID, revision: Int, sourcePhrase: String,
                          meaning: String = "Значение по умолчанию.") -> CardEnvelope {
    CardEnvelope(
        id: id,
        revision: revision,
        updatedAt: microInstant(revision, 123_456),
        provenance: CardProvenance(origin: .generated, provider: "flash",
                                   model: "Flash Next", promptVersion: "v1"),
        content: CardContent(
            source: CardSource(phrase: sourcePhrase, language: "ru"),
            meaning: meaning,
            targets: [
                CardTarget(language: "de",
                           variants: [CardVariant(phrase: "die Affen steif machen",
                                                  register: "umgangssprachlich",
                                                  closenessNote: "nah dran",
                                                  example: "Beispiel.")],
                           warnings: []),
                CardTarget(language: "en",
                           variants: [CardVariant(phrase: "make a big fuss",
                                                  register: "informal",
                                                  closenessNote: "close",
                                                  example: "Example.")],
                           warnings: [CardWarning(phrase: "make an elephant out of a flea",
                                                  note: "Literal, but not idiomatic.")]),
            ],
            usageNotes: ["Used about small problems made large."],
            origin: CardOrigin(status: "imagery", note: "From the image of a flea made large.")))
}

/// One server-history page item in the wire shape: the id is the decimal
/// string the server sent, and the instant defaults to a whole second unless
/// a test names one.
private func serverItem(id: String, cardId: UUID, phrase: String,
                        sourceLanguage: String = "ru",
                        lookedUpAt: Date = instant(0)) -> HistoryItem {
    HistoryItem(id: id, cardId: cardId, phrase: phrase,
                sourceLanguage: sourceLanguage, lookedUpAt: lookedUpAt)
}

/// An instant a whole number of seconds after the epoch.
///
/// For the places a test wants an exact second — usually so that two submissions
/// share one instant and the `sequence` column is what separates them. Anywhere
/// a timestamp is one a clock really produced, use `microInstant(_:_:)`.
private func instant(_ offset: Int) -> Date {
    Date(timeIntervalSince1970: 1_770_000_000 + Double(offset))
}

/// The instant `offset` whole seconds and `microseconds` microseconds after the
/// epoch — the precision a clock actually produces.
///
/// A lookup backend stamps a generated card with its system clock and truncates
/// to microseconds before storing it, and the device stamps a completion
/// partway through a second, so neither a card's `updatedAt` nor a row's
/// `completedAt` lands on a millisecond boundary in real use. Keeping that in
/// the fixtures is what makes a store that lost the fraction fail here.
private func microInstant(_ offset: Int, _ microseconds: Int) -> Date {
    Date(timeIntervalSince1970:
            1_770_000_000 + Double(offset) + Double(microseconds) / 1_000_000)
}

/// A fresh container for one test's database.
private func newContainer() -> URL {
    FileManager.default.temporaryDirectory
        .appendingPathComponent("card-store-\(UUID().uuidString)", isDirectory: true)
}

/// Runs `body` against a database URL in a container created for this test and
/// deleted afterwards, so no two tests share a file and no test leaves one.
private func withDatabaseURL(_ body: (URL) async throws -> Void) async throws {
    let container = newContainer()
    defer { try? FileManager.default.removeItem(at: container) }
    try await body(try DatabaseLocation.databaseURL(containerURL: container))
}

/// Opens a store on `url` for `body`; the store is released when `body` returns.
private func withStore(at url: URL, backendKey: String = pilotBackend,
                       _ body: (SQLiteCardStore) async throws -> Void) async throws {
    try await body(try SQLiteCardStore(databaseURL: url, backendKey: backendKey))
}

/// Runs `body`, expecting it to fail, and hands the failure back to inspect. A
/// call that succeeds — or throws something else — fails the test here rather
/// than at the next assertion.
private func expectFailure(_ body: () async throws -> Void) async throws -> CardStoreFailure {
    var thrown: CardStoreFailure?
    do {
        try await body()
    } catch let failure as CardStoreFailure {
        thrown = failure
    } catch {
        Issue.record("expected a CardStoreFailure, got \(error)")
    }
    return try #require(thrown, "expected the call to fail and it returned normally")
}

/// The identities a list would render this collection by, read through
/// `Identifiable` rather than through the concrete type: the call site fails to
/// compile when a collection stops carrying its own identity, which is the
/// property the history view depends on the store to provide.
private func identityOf<Entry: Identifiable>(_ entries: [Entry]) -> [Entry.ID] {
    entries.map(\.id)
}

/// A plain second connection to the same file, for reading what SQLite really
/// holds, for causing a failure no store call can cause, and for holding a read
/// open so that a checkpoint has something to notice.
private final class RawConnection {
    private let handle: OpaquePointer
    private var readCursor: OpaquePointer?

    /// Opens the file directly, creating a container the store has not made yet
    /// so a test can set a file up before the first store ever opens it.
    init(url: URL) throws {
        let directory = url.deletingLastPathComponent()
        if !FileManager.default.fileExists(atPath: directory.path) {
            try FileManager.default.createDirectory(at: directory,
                                                    withIntermediateDirectories: true)
        }
        var opened: OpaquePointer?
        let result = url.path.withCString { path in
            sqlite3_open_v2(path, &opened, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE, nil)
        }
        guard result == SQLITE_OK, let opened else {
            if let opened { sqlite3_close_v2(opened) }
            throw CardStoreFailure.sql(operation: "test helper open \(url.path)",
                                       result: result, message: "could not open the test database")
        }
        self.handle = opened
    }

    deinit {
        if let readCursor { sqlite3_finalize(readCursor) }
        sqlite3_close(handle)
    }

    /// Runs one statement, stepping over any rows it returns. Autocommit, so it
    /// is committed the moment it finishes and the next connection sees it.
    func run(_ sql: String) throws {
        let statement = try prepare(sql)
        defer { sqlite3_finalize(statement) }
        var result = sqlite3_step(statement)
        while result == SQLITE_ROW { result = sqlite3_step(statement) }
        guard result == SQLITE_DONE else { throw failure("run \(sql)", result) }
    }

    /// The first column of the first row, as an integer.
    func int64(_ sql: String) throws -> Int64 {
        let statement = try prepare(sql)
        defer { sqlite3_finalize(statement) }
        guard sqlite3_step(statement) == SQLITE_ROW else { throw failure(sql, SQLITE_DONE) }
        return sqlite3_column_int64(statement, 0)
    }

    /// The first column of the first row, as text.
    func text(_ sql: String) throws -> String {
        let statement = try prepare(sql)
        defer { sqlite3_finalize(statement) }
        guard sqlite3_step(statement) == SQLITE_ROW else { throw failure(sql, SQLITE_DONE) }
        guard let text = sqlite3_column_text(statement, 0) else { throw failure(sql, SQLITE_ERROR) }
        return String(cString: text)
    }

    /// Checkpoints the write-ahead log and truncates it, answering with SQLite's
    /// own three numbers: how busy it was, how many pages the log held and how
    /// many of them it copied. SQLite will not truncate a log another connection
    /// is still reading or still has a transaction open on, so `(0, 0, 0)` says
    /// both that everything that was written is committed and that no reader is
    /// still standing in the way. A checkpoint SQLite refuses outright, instead
    /// of reporting as busy, throws.
    func checkpointAndTruncate() throws -> (busy: Int, log: Int, checkpointed: Int) {
        let statement = try prepare("PRAGMA wal_checkpoint(TRUNCATE);")
        defer { sqlite3_finalize(statement) }
        let result = sqlite3_step(statement)
        guard result == SQLITE_ROW else { throw failure("wal_checkpoint(TRUNCATE)", result) }
        return (busy: Int(sqlite3_column_int64(statement, 0)),
                log: Int(sqlite3_column_int64(statement, 1)),
                checkpointed: Int(sqlite3_column_int64(statement, 2)))
    }

    /// Starts a read transaction and leaves its cursor on the first row, which
    /// is what keeps this connection looking at an older copy of the database.
    /// `endRead` lets go of it.
    func beginRead(_ sql: String) throws {
        try run("BEGIN;")
        let statement = try prepare(sql)
        guard sqlite3_step(statement) == SQLITE_ROW else {
            sqlite3_finalize(statement)
            try run("COMMIT;")
            throw failure("begin read \(sql)", SQLITE_DONE)
        }
        readCursor = statement
    }

    /// Releases the cursor `beginRead` left open and commits the read.
    func endRead() throws {
        if let readCursor { sqlite3_finalize(readCursor) }
        readCursor = nil
        try run("COMMIT;")
    }

    private func prepare(_ sql: String) throws -> OpaquePointer {
        var statement: OpaquePointer?
        let result = sql.withCString { text in sqlite3_prepare_v2(handle, text, -1, &statement, nil) }
        if result != SQLITE_OK {
            if let statement { sqlite3_finalize(statement) }
            throw failure("prepare \(sql)", result)
        }
        guard let statement else { throw failure("prepare \(sql)", SQLITE_ERROR) }
        return statement
    }

    private func failure(_ operation: String, _ result: Int32) -> CardStoreFailure {
        CardStoreFailure.sql(operation: "test helper \(operation)", result: result,
                             message: sqlite3_errmsg(handle).map { String(cString: $0) } ?? "")
    }
}
