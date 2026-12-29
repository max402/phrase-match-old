package dev.phrasematch.android.persistence

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One completed lookup this device made inside one backend scope (schema
 * version 1), the row behind a [DeviceHistoryEntry].
 *
 * `insertion_order` is the table's own row counter — Room's auto-generated
 * integer primary key — so the list order survives reopenings and is not
 * derived from timestamps: submissions with decreasing completion times
 * still read back oldest-submission-first, and a scope's rows keep their
 * relative positions after a close and reopen.
 *
 * `id` is the entry UUID the store generates when the completion is recorded;
 * the unique index makes it this scope's row identity on top of the physical
 * row counter. `phrase` is the submitted text exactly as typed and
 * `completed_at` the exact `Instant.toString()` text of the completion time,
 * so a displayed entry repeats what the lookup was, not a normalized
 * paraphrase of it (ADR 0001 item 10). */
@Entity(
    tableName = "device_history",
    indices = [
        Index(name = "device_history_backend_id", unique = true, value = ["backend", "id"]),
        Index(name = "device_history_backend_order", value = ["backend", "insertion_order"]),
    ],
)
data class DeviceHistoryEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "insertion_order")
    val insertionOrder: Long = 0,
    @ColumnInfo(name = "backend") val backend: String,
    val id: String,
    @ColumnInfo(name = "card_id") val cardId: String?,
    val phrase: String,
    @ColumnInfo(name = "completed_at") val completedAt: String,
    val outcome: String,
)
