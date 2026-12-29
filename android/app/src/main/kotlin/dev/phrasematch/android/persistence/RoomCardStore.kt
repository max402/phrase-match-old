package dev.phrasematch.android.persistence

import androidx.room.withTransaction
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.PhraseKey
import dev.phrasematch.android.contract.WireJson
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The Room-backed card cache and device history for one backend scope.
 *
 * The scope is the constructor's [backendKey] — the normalized backend key,
 * never a settings string (ADR 0001 item 8) — and it is a column value, so
 * stores for different backends can share one [database] without ever
 * reading into each other's partition: every statement binds it, and the
 * cache's primary key (backend + card id) and unique phrase key
 * (backend + normalized phrase) keep the same phrase and the same UUID
 * apart across scopes.
 *
 * A snapshot is the `WireJson`-encoded envelope text, decoded back through
 * the same codec on read. The contract keeps timestamps as strings the
 * client never rewrites, so the cached text round-trips the revision and
 * `updatedAt` — microsecond fractions included — exactly as the lookup
 * delivered them, and a snapshot reopened after a relaunch compares equal
 * to the card the lookup displayed.
 */
class RoomCardStore(
    private val database: PhraseMatchDatabase,
    private val backendKey: String,
) : CardStore {

    private val cardDao: CardDao = database.cardDao()
    private val historyDao: HistoryDao = database.historyDao()

    override suspend fun card(id: UUID): CardEnvelope? =
        cardDao.findByCardId(backendKey, id.toString())?.let { decodeSnapshot(it) }

    override suspend fun card(phrase: String): CardEnvelope? =
        cardDao.findByNormalizedPhrase(backendKey, PhraseKey.normalize(phrase))
            ?.let { decodeSnapshot(it) }

    override fun observeCard(id: UUID): Flow<CardEnvelope?> =
        cardDao.observeByCardId(backendKey, id.toString()).map { entity ->
            entity?.let { decodeSnapshot(it) }
        }

    /**
     * ADR 0001's "one local transaction per completion": exactly one
     * device-history row, then the revision-guarded cache write, inside one
     * Room transaction. The row is appended first because the cache write is
     * the guarded, skippable half of a completion — an arriving revision
     * that loses to the stored one commits the row and nothing else (item
     * 9) — and a cache write that fails outright takes the row it just
     * appended back with it, so a completion never leaves one half stored.
     */
    override suspend fun recordCompletion(
        card: CardEnvelope,
        submittedPhrase: String,
        completedAt: Instant,
    ) {
        val cardJson = WireJson.encodeCard(card)
        database.withTransaction {
            historyDao.insert(
                DeviceHistoryEntity(
                    backend = backendKey,
                    id = UUID.randomUUID().toString(),
                    cardId = card.id,
                    phrase = submittedPhrase,
                    completedAt = completedAt.toString(),
                    outcome = "completed",
                ),
            )
            upsertGuarded(card, cardJson)
        }
    }

    override suspend fun upsert(card: CardEnvelope) {
        val cardJson = WireJson.encodeCard(card)
        database.withTransaction { upsertGuarded(card, cardJson) }
    }

    override fun deviceHistory(): Flow<List<DeviceHistoryEntry>> =
        historyDao.observeByBackend(backendKey).map { entities ->
            entities.map { entity ->
                DeviceHistoryEntry(
                    id = UUID.fromString(entity.id),
                    cardId = entity.cardId?.let(UUID::fromString),
                    phrase = entity.phrase,
                    completedAt = Instant.parse(entity.completedAt),
                    outcome = entity.outcome,
                )
            }
        }

    override suspend fun recordFailure(phrase: String, outcome: String, at: Instant) {
        historyDao.insert(
            DeviceHistoryEntity(
                backend = backendKey,
                id = UUID.randomUUID().toString(),
                cardId = null,
                phrase = phrase,
                completedAt = at.toString(),
                outcome = outcome,
            ),
        )
    }

    override suspend fun clearServerHistory() {
        historyDao.deleteAllServerHistory(backendKey)
    }

    /**
     * The idempotent page merge of issue #132: every item is written under
     * its own (backend, history id) primary key inside one transaction, so a
     * repeated page or an overlapping window rewrites the rows it already
     * holds and appends the new ones — never a duplicate. The card cache and
     * the device history are not touched: a server row is stored with or
     * without a cached snapshot of its card, and rows sharing one card id
     * keep their own spellings.
     */
    override suspend fun mergeServerHistory(page: HistoryPage) {
        val entities = page.items.map { item ->
            ServerHistoryEntity(
                backend = backendKey,
                id = item.id,
                cardId = item.cardId,
                phrase = item.phrase,
                sourceLanguage = item.sourceLanguage,
                lookedUpAt = item.lookedUpAt,
                outcome = item.outcome,
            )
        }
        database.withTransaction { historyDao.upsertServerHistory(entities) }
    }

    override fun serverHistory(): Flow<List<HistoryItem>> =
        historyDao.observeServerHistory(backendKey).map { entities ->
            entities.map { entity ->
                HistoryItem(
                    id = entity.id,
                    cardId = entity.cardId,
                    phrase = entity.phrase,
                    sourceLanguage = entity.sourceLanguage,
                    lookedUpAt = entity.lookedUpAt,
                    outcome = entity.outcome,
                )
            }
        }

    /**
     * The account deletion's local wipe (GH-258): every statement binds
     * [backendKey], so the three collections of this scope go in one
     * transaction and no other backend's rows — in the shared database — are
     * touched. An empty scope commits having removed nothing.
     */
    override suspend fun clearAll() {
        database.withTransaction {
            cardDao.deleteAllInScope(backendKey)
            historyDao.deleteAllInScope(backendKey)
            historyDao.deleteAllServerHistory(backendKey)
        }
    }

    /**
     * The guarded cache write, in the order Room can promise it without a
     * dialect the platform parser might not reach: try the guarded update
     * first — `revision <= :revision` is the guard, in SQL, against the row
     * for this backend plus this card id — and insert only when no row
     * exists yet. A losing revision therefore changes no row (item 9), a
     * fresh card gets its row keyed by its own normalized source phrase. A
     * card with a new id for a phrase this scope already holds (the backend's
     * database was recreated at the same URL) replaces the old snapshot, so
     * the phrase key stays unique and the completion still commits.
     *
     * Runs inside the caller's transaction. The update list never carries
     * `normalized_phrase`, so nothing here can move a snapshot onto another
     * phrase: the contract forbids re-keying a card, and the key a snapshot
     * was cached under is the key it keeps.
     */
    private suspend fun upsertGuarded(card: CardEnvelope, cardJson: String) {
        val changed = cardDao.replaceIfNotStale(backendKey, card.id, card.revision, cardJson)
        if (changed > 0) return
        if (cardDao.findCardId(backendKey, card.id) != null) return
        val normalizedPhrase = PhraseKey.normalize(card.content.source.phrase)
        cardDao.deleteByNormalizedPhrase(backendKey, normalizedPhrase)
        cardDao.insert(
            CardEntity(
                backend = backendKey,
                cardId = card.id,
                normalizedPhrase = normalizedPhrase,
                revision = card.revision,
                cardJson = cardJson,
            ),
        )
    }

    private fun decodeSnapshot(entity: CardEntity): CardEnvelope = WireJson.decodeCard(entity.cardJson)
}
