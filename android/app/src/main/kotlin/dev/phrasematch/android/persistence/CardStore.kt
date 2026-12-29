package dev.phrasematch.android.persistence

import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.Flow

/**
 * The device's own card cache and submission history for one backend scope
 * (ADR 0001 items 8–11): everything stored is partitioned by the store's
 * normalized backend key, never by a settings string, so switching backends
 * switches both collections and the two never merge.
 *
 * A snapshot is addressed by the id the backend gave the card, and the
 * normalized phrase is a second key onto the same rows: every spelling that
 * normalizes alike finds one snapshot, and reading adds nothing — only a
 * completed lookup appends a device-history entry (ADR 0001 item 10,
 * "Reading adds nothing").
 */
interface CardStore {

    /** The cached snapshot with this id in this scope, or null when this
     *  device has never cached that card — including a card cached under
     *  another backend key. */
    suspend fun card(id: UUID): CardEnvelope?

    /** The cached snapshot a lookup of [phrase] would use in this scope: the
     *  phrase is normalized with the shared [dev.phrasematch.android.contract.PhraseKey]
     *  rule, so every equivalent spelling finds the same snapshot, or null
     *  when nothing is cached for it. Reading writes nothing. */
    suspend fun card(phrase: String): CardEnvelope?

    /** The snapshot with this id as a flow: the current value on collection
     *  and every later change in this scope. A card cached under another
     *  backend key never appears here. */
    fun observeCard(id: UUID): Flow<CardEnvelope?>

    /** Persist one completed lookup: append exactly one device-history row
     *  for [submittedPhrase] exactly as typed at [completedAt], and update
     *  the card's cache snapshot, in one transaction (ADR 0001, "One local
     *  transaction per completion"). The cache write is revision-guarded
     *  (item 9): an arriving card older than the stored snapshot leaves the
     *  snapshot untouched, yet the row is still appended — the transaction
     *  commits the guard's outcome, not a forced write to both stores. A
     *  failure anywhere inside rolls both collections back.
     *
     *  The store does not police [submittedPhrase] — the lookup path admits
     *  it with `PhraseKey.isValid` first — because this is the layer that
     *  keeps the submitted text exactly as typed. */
    suspend fun recordCompletion(card: CardEnvelope, submittedPhrase: String, completedAt: Instant)

    /** Append exactly one device-history row for a failed lookup at [at],
     *  carrying [outcome]; touches no card (feature 3, rule 3). */
    suspend fun recordFailure(phrase: String, outcome: String, at: Instant) {}

    /** Delete this scope's cached server history (feature 3, rule 8). */
    suspend fun clearServerHistory() {}

    /** Store [card] as this scope's snapshot under the card's own id, guarded
     *  the same way [recordCompletion] guards it: an older arriving revision
     *  cannot replace a newer cached snapshot of the same card (ADR 0001
     *  item 9). A cache write on its own never appends device history and
     *  never touches another card's snapshot. */
    suspend fun upsert(card: CardEnvelope)

    /** This scope's device history as a flow: what this device submitted,
     *  oldest submission first, one row per completed lookup with repeats
     *  included and each row carrying its own submitted spelling (ADR 0001
     *  item 10). A display list may reverse this; the store keeps the order
     *  the submissions happened in, monotone across reopenings. */
    fun deviceHistory(): Flow<List<DeviceHistoryEntry>>

    /**
     * Merge one downloaded server-history page into this scope's independent
     * server-history cache (issue #132), in one transaction. The merge is
     * idempotent per (backend, history id): a repeated page or an overlapping
     * pagination window updates the rows it already holds and appends the new
     * ones, never duplicating. A server row is stored even when this device
     * has never cached its card snapshot — the row describes a backend
     * record, not a local lookup — and two rows may share one card id while
     * keeping their own submitted spellings.
     *
     * Device history is a separate collection: merging a page neither appends
     * to nor reorders it.
     */
    suspend fun mergeServerHistory(page: HistoryPage)

    /** This scope's cached server history as a flow: newest first, ordered
     *  numerically by the wire history id — significant length, then
     *  lexicographic value — with every row's id, phrase, source language and
     *  time exactly as the wire carried them. A row whose card snapshot is
     *  not cached appears here all the same. Device history never appears
     *  here, and this flow never reflects another backend scope. */
    fun serverHistory(): Flow<List<HistoryItem>>

    /** Remove every row this scope holds — the cached card snapshots, the
     *  device history, and the cached server history — in one transaction,
     *  leaving every other backend's rows untouched (GH-258). This is what an
     *  account deletion runs: nothing of the deleted account remains on the
     *  device, and the offline cards are lost with it. Calling it on an empty
     *  scope succeeds having removed nothing. */
    suspend fun clearAll()
}

/**
 * One lookup this device saw complete: the row the local device-history list
 * shows, mirroring a `lookup_history` row (ADR 0001 item 10).
 *
 * [phrase] is the text **as submitted** — display form, case and spelling
 * preserved, not the normalized key the cache is addressed by — because the
 * writer recognises what they typed, and because two submissions that
 * normalize alike are two separate lookups with two rows.
 *
 * [id] is the row's own identity, generated by the store when the completion
 * is recorded, so the list can be rendered and diffed from the entry alone.
 */
data class DeviceHistoryEntry(
    val id: UUID,
    val cardId: UUID?,
    val phrase: String,
    val completedAt: Instant,
    val outcome: String = "completed",
)
