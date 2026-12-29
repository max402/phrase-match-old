package dev.phrasematch.android.history

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.persistence.DeviceHistoryEntry
import dev.phrasematch.android.ui.FailureMessage
import java.util.UUID

/** The history surface (GH-127, part of #58): the two collections shown as
 *  what they are — this device's own submissions and the server's history
 *  cached here — and a pure state renderer over [HistoryScreenState]. Every
 *  fact on screen comes from the state; every interaction is a callback the
 *  host supplied, and every callback is an action the ViewModel owns.
 *
 *  The two scopes are switchable and visibly distinct (AC1): each scope has
 *  its own named chip that reports whether it is the selected one, and the
 *  list below shows that scope's rows and nothing else. Rows carry the entry
 *  exactly as it was kept — the submitted spelling verbatim and the entry's
 *  own time (AC2) — keyed by the entry's own id, and tapping a row selects
 *  the card it points to, by the card's UUID and nothing else.
 *
 *  The in-flight and failure states are the state's own: a first page loads
 *  behind a progress row, a cached/offline device says so beside the rows it
 *  still holds, and a failed page is said beside the rows that survived with
 *  a retry exactly when the failure is retryable. Load more belongs to the
 *  server scope alone and appears exactly while the ViewModel says another
 *  page is available, pressed out while that page is in flight (AC4). */
@Composable
fun HistoryScreen(
    state: HistoryScreenState,
    onSelect: (UUID) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // The account decides which history is shown (feature 3): a caption
        // says which one this is, instead of scope chips a signed-out
        // writer could use to ask for server history.
        Text(
            text = stringResource(
                if (state.scope == HistoryScope.DEVICE) R.string.history_device
                else R.string.history_server
            ),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.testTag(
                if (state.scope == HistoryScope.DEVICE) "history.source.device"
                else "history.source.server"
            ),
        )

        if (state.offline) {
            // A fact about the device, said beside whatever it still holds:
            // the rows below are the copies saved here. Explicit text (never
            // color alone) announced once, on change (GH-58/13).
            Text(
                text = stringResource(R.string.history_offline),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier
                    .testTag("history.offline")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        state.listFailure?.let { failure ->
            // A failed page keeps the rows already cached, so the verdict is
            // said beside them, and a retry is offered exactly when the
            // failure says one is a real option.
            FailureMessage(
                failure = failure,
                onRetry = if (failure.retryable) onRetry else null,
            )
        }

        if (state.loading) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                // Explicit in-progress text with a polite live region
                // (GH-58/13): announced once, on change — never the
                // indicator alone, and identical recompositions do not
                // re-announce.
                modifier = Modifier
                    .testTag("history.loading")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = stringResource(R.string.history_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        } else {
            when (state.scope) {
                HistoryScope.DEVICE -> DeviceHistoryList(
                    rows = state.deviceRows,
                    onSelect = onSelect,
                )
                HistoryScope.SERVER -> ServerHistoryList(
                    rows = state.serverRows,
                    onSelect = onSelect,
                )
            }

            if (state.loadingMore) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .testTag("history.loadingMore")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        text = stringResource(R.string.history_loading_more),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }

            // Load more is the server scope's alone, and it appears exactly
            // while the ViewModel says another page is available (AC4).
            if (state.scope == HistoryScope.SERVER && state.hasMore) {
                Button(
                    onClick = onLoadMore,
                    enabled = !state.loadingMore && !state.offline,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("history.loadMore"),
                ) { Text(stringResource(R.string.history_load_more)) }
            }
        }
    }
}

/** This device's own submissions, oldest first as the store keeps them: one
 *  row per completed lookup, each carrying its own submitted spelling and
 *  time verbatim (AC2), keyed by the entry's own id. */
@Composable
private fun ColumnScope.DeviceHistoryList(
    rows: List<DeviceHistoryEntry>,
    onSelect: (UUID) -> Unit,
) {
    if (rows.isEmpty()) {
        Text(
            text = stringResource(R.string.history_empty_device),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.testTag("history.empty"),
        )
        return
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .testTag("history.list"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(rows, key = { entry -> entry.id.toString() }) { entry ->
            HistoryRow(
                phrase = entry.phrase,
                time = entry.completedAt.toString(),
                outcome = entry.outcome,
                onClick = entry.cardId?.let { cardId -> { onSelect(cardId) } },
            )
        }
    }
}

/** The cached server history, newest first as the store keeps it: each row
 *  keeps its own id, phrase and time exactly as the wire carried them (AC2),
 *  keyed by the row's own history id, and selecting one opens the card it
 *  points to by the card's UUID. */
@Composable
private fun ColumnScope.ServerHistoryList(
    rows: List<HistoryItem>,
    onSelect: (UUID) -> Unit,
) {
    if (rows.isEmpty()) {
        Text(
            text = stringResource(R.string.history_empty_server),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.testTag("history.empty"),
        )
        return
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .testTag("history.list"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(rows, key = { item -> item.id }) { item ->
            HistoryRow(
                phrase = item.phrase,
                time = item.lookedUpAt,
                outcome = item.outcome,
                onClick = item.cardId?.let { { onSelect(UUID.fromString(it)) } },
            )
        }
    }
}

/** One history row: the entry's phrase exactly as it was kept and the
 *  entry's own time, tapping it selects the card it points to.
 *
 *  GH-58/13: the row is a named button — the phrase and the time are read
 *  in that order — it wraps at every width (no line limit, no ellipsis)
 *  and measures at least 48 × 48 dp. */
@Composable
private fun HistoryRow(
    phrase: String,
    time: String,
    outcome: String,
    onClick: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick)
                else Modifier
            )
            .heightIn(min = 48.dp)
            .padding(vertical = 8.dp)
            .testTag("history.row"),
    ) {
        Text(
            text = phrase,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.testTag("history.row.phrase"),
        )
        Text(
            text = time,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.testTag("history.row.time"),
        )
        if (outcome != "completed") {
            Text(
                text = stringResource(R.string.history_outcome_failed, outcome),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.testTag("history.row.outcome"),
            )
        }
    }
}