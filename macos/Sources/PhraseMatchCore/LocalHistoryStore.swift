import Foundation

/// The Mac-local lookup history (GH-293): completed submissions kept in one
/// JSON file on the user's machine, so an anonymous user's history stays on
/// their Mac instead of on a shared server.
///
/// Semantics (mirroring the `GET /history` contract the view model already
/// speaks):
/// - Entry ids are decimal strings — the highest stored id plus one,
///   starting at `"1"` — so bigint-style ordering and the exclusive
///   `before` cursor keep working unchanged.
/// - `page` returns newest first (highest id first); `before` is exclusive;
///   `nextBefore` is the id of the last returned item when older items
///   exist, nil at the end of history.
/// - A missing or undecodable file reads as empty: the store never fails to
///   *read*, and a corrupted file simply looks like no history yet.
/// - There is no entry limit (the ticket's out-of-scope list excludes a
///   clear-history control).
///
/// Writes are atomic (`Data.WritingOptions.atomic`), so an interrupted write
/// cannot leave a half-written history behind. The parent directory is
/// created on the first write.
public actor LocalHistoryStore {
    /// The default page size, matching the server's default for
    /// `GET /history` (`limit` nil).
    static let defaultPageLimit = 20

    private let fileURL: URL
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    /// Create a store backed by `fileURL`. The file and its parent directory
    /// need not exist yet; they are created on the first recorded entry.
    public init(fileURL: URL) {
        self.fileURL = fileURL
    }

    /// The default history file:
    /// `<Application Support>/dev.phrasematch.PhraseMatch/history.json`.
    public static func defaultFileURL() -> URL {
        let applicationSupport = FileManager.default
            .urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return applicationSupport
            .appendingPathComponent(AppDefaults.bundleIdentifier, isDirectory: true)
            .appendingPathComponent("history.json")
    }

    /// Record one completed lookup. The entry gets the next decimal id
    /// (highest stored id + 1, starting at `"1"`) and the file is rewritten
    /// atomically. Throws only when the file cannot be written.
    public func record(cardID: UUID, phrase: String, sourceLanguage: String,
                       lookedUpAt: Date) throws {
        var entries = loadEntries()
        let nextID = (entries.compactMap { Int($0.id) }.max() ?? 0) + 1
        entries.append(HistoryItem(id: String(nextID),
                                   cardId: cardID,
                                   phrase: phrase,
                                   sourceLanguage: sourceLanguage,
                                   lookedUpAt: lookedUpAt))
        try writeAtomically(entries)
    }

    /// Record one failed lookup. The entry gets the next decimal id and a
    /// nil card id and source language; `outcome` is the failure code.
    /// Phrases breaking the admission rule — blank, or over 160 code
    /// points — write nothing. Throws only when the file cannot be written.
    public func recordFailure(phrase: String, outcome: String, lookedUpAt: Date) throws {
        guard !phrase.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              phrase.unicodeScalars.count <= 160 else { return }
        var entries = loadEntries()
        let nextID = (entries.compactMap { Int($0.id) }.max() ?? 0) + 1
        entries.append(HistoryItem(id: String(nextID),
                                   cardId: nil,
                                   phrase: phrase,
                                   sourceLanguage: nil,
                                   lookedUpAt: lookedUpAt,
                                   outcome: outcome))
        try writeAtomically(entries)
    }

    /// One page of history, newest first. `before` is the exclusive
    /// decimal-string cursor from a previous page's `nextBefore`; nil
    /// requests the newest page. A nil `limit` reads as the default page
    /// size (20).
    public func page(limit: Int?, before: String?) -> HistoryPage {
        let entries = loadEntries()
        // Newest first by numeric id: ids are decimal strings, so ordering
        // must compare their values, not their text.
        let descending = entries.sorted { lhs, rhs in
            (Int(lhs.id) ?? 0) > (Int(rhs.id) ?? 0)
        }
        // `before` is exclusive: only entries strictly older than the
        // cursor. An undecodable cursor filters nothing out.
        let candidates: [HistoryItem]
        if let before, let cursor = Int(before) {
            candidates = descending.filter { (Int($0.id) ?? 0) < cursor }
        } else {
            candidates = descending
        }
        let items = Array(candidates.prefix(limit ?? Self.defaultPageLimit))
        // `nextBefore` continues only when older items remain past the
        // returned page.
        let nextBefore = items.count < candidates.count ? items.last?.id : nil
        return HistoryPage(items: items, nextBefore: nextBefore)
    }

    // MARK: - File access

    /// The stored entries; a missing file (or one that cannot be decoded)
    /// reads as empty — no history yet.
    private func loadEntries() -> [HistoryItem] {
        guard let data = try? Data(contentsOf: fileURL) else { return [] }
        return (try? decoder.decode([HistoryItem].self, from: data)) ?? []
    }

    /// Encode and replace the history file in one step, so a reader never
    /// observes a partially written history.
    private func writeAtomically(_ entries: [HistoryItem]) throws {
        let data = try encoder.encode(entries)
        let directory = fileURL.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: directory,
                                                withIntermediateDirectories: true)
        try data.write(to: fileURL, options: .atomic)
    }
}

/// The `HistoryClient` behind the Mac's history surface (GH-293): signed
/// out, pages of lookup history come from the local store and never reach
/// the server, so users sharing an anonymous server never see each other's
/// history; signed in, they come from the server. Cards are still fetched
/// from the server by id (that route stays public, and the card page always
/// shows the current revision).
///
/// The first page picks the source: remote when signed in, local otherwise.
/// A remote 401 on the first page returns the local first page and switches
/// the source to local. Later pages use the source of the last first page;
/// a later-page 401, or a signed-out state, likewise switches the source
/// to local and returns the local first page (the list restarts from the
/// device's newest row, not appended to the server page), while other
/// remote errors on later pages propagate.
public actor LocalHistoryClient: HistoryClient {
    private enum Source {
        case local
        case remote
    }

    private let store: LocalHistoryStore
    private let remote: any HistoryClient
    private let isSignedIn: @Sendable () async -> Bool
    private var source: Source?

    public init(store: LocalHistoryStore,
                remote: any HistoryClient,
                isSignedIn: @escaping @Sendable () async -> Bool = { false }) {
        self.store = store
        self.remote = remote
        self.isSignedIn = isSignedIn
    }

    public func fetchHistory(limit: Int?, before: String?) async throws -> HistoryPage {
        if before == nil || source == nil {
            let signedIn = await isSignedIn()
            if signedIn {
                do {
                    let page = try await remote.fetchHistory(limit: limit, before: before)
                    source = .remote
                    return page
                } catch {
                    if before == nil,
                       case .http(let status, _) = error as? PhraseMatchClientError,
                       status == 401 {
                        source = .local
                        return await store.page(limit: limit, before: before)
                    }
                    throw error
                }
            }
            source = .local
            return await store.page(limit: limit, before: before)
        }
        guard let currentSource = source else {
            return await store.page(limit: limit, before: before)
        }
        switch currentSource {
        case .remote:
            // The session may have been revoked or expired between pages:
            // stay signed out of the server, and restart the list from the
            // local first page rather than paging the server with no
            // credential or appending local rows to the server page.
            guard await isSignedIn() else {
                source = .local
                return await store.page(limit: limit, before: nil)
            }
            do {
                return try await remote.fetchHistory(limit: limit, before: before)
            } catch {
                if case .http(let status, _) = error as? PhraseMatchClientError,
                   status == 401 {
                    source = .local
                    return await store.page(limit: limit, before: nil)
                }
                throw error
            }
        case .local:
            return await store.page(limit: limit, before: before)
        }
    }

    public func fetchCard(id: UUID) async throws -> FetchedCard {
        try await remote.fetchCard(id: id)
    }
}