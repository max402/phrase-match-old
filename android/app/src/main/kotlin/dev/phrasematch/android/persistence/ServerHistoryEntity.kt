package dev.phrasematch.android.persistence

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * One server-history row inside one backend scope (schema version 2): a
 * lookup recorded by the backend, cached on this device so the server half of
 * the history stays visible offline independently of the device's own
 * submissions.
 *
 * The primary key is the backend column plus the row's own history id, so two
 * scopes in one file hold independent rows for the same id (ADR 0001 item 8)
 * and merging the same page twice updates the same row instead of appending —
 * the merge is idempotent per (backend, id). `card_id` is deliberately **not**
 * part of the key and carries no foreign key: the backend can record a lookup
 * for a card this device has never cached, and two lookups of the same card
 * under different spellings are two separate rows that keep their own
 * `phrase` text.
 *
 * `id` is the exact decimal string the backend's wire carries — never parsed
 * into a `Long`, so ids beyond the 64-bit range survive byte for byte and the
 * display order can be derived numerically from the text alone (significant
 * length, then lexicographic value). `phrase` is the submitted text exactly
 * as the backend recorded it, `looked_up_at` the exact wire timestamp text,
 * and `source_language` the lookup's source language: every field round-trips
 * the wire value unchanged.
 */
@Entity(
    tableName = "server_history",
    primaryKeys = ["backend", "id"],
)
data class ServerHistoryEntity(
    @ColumnInfo(name = "backend") val backend: String,
    val id: String,
    @ColumnInfo(name = "card_id") val cardId: String?,
    val phrase: String,
    @ColumnInfo(name = "source_language") val sourceLanguage: String?,
    @ColumnInfo(name = "looked_up_at") val lookedUpAt: String,
    val outcome: String,
)
