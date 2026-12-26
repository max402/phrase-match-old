package dev.phrasematch.android.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.ui.FailureMessage

// The comment thread section of one sense (#263, part of #4): the discussion
// a writer reads and, signed in and after accepting the terms, comments on —
// a pure state renderer over [CommentThreadState], like every other screen in
// the app. Every fact on screen comes from the state; every interaction is a
// callback the host supplied.
//
// The five things this section can be showing are the five the state can be
// in:
//
//  - **loading** — an in-progress row with explicit text, in a polite live
//    region, and no comments beside it: the read has not answered yet;
//  - **empty** — a thread page whose items are empty is an answer the server
//    gave, so it is said as the answer it is (`comment.thread.empty`: no
//    comments yet) rather than as a failure or a hang;
//  - **list** — the page's own comments, in the server's newest-first order,
//    in a lazy list, each row one named line;
//  - **failure** — a read that brought no thread says what went wrong, and
//    Retry appears exactly when that failure said a retry is a real option,
//    as [FailureMessage] decides everywhere else in the app;
//  - **the writer's own row** — signed in, the kept draft in a text field
//    beside Send; anonymous, the `account.required` note stands in for the
//    input: anonymous writers may read, writing needs an account.
//
// A post that did not land says so beside the kept draft — the writer never
// retypes what the server refused — and a missing-terms refusal (HTTP 403)
// raises the terms dialog: the owner's development-terms placeholder
// (`terms.development.text`) with the `terms.accept` button that runs
// [onAcceptTerms], which accepts and sends the kept draft once. Cancelling
// the dialog answers nothing: the draft stays.
//
// Every comment carries its own report control (#265): `comment.report.<id>`
// opens a dialog with the three reasons the report route reads —
// `report.reason.spam`, `report.reason.abuse`, `report.reason.other` — and
// the dialog shows the attempt's verdict from the state, `report.sent` or
// `report.error`, where choosing a reason again is the retry. Opening a
// fresh dialog spends any verdict the state still carries, so the dialog
// shows only the verdict of an attempt made from it. An anonymous reader
// gets the `account.required` prompt inside the dialog with its three
// reasons disabled — the modal covers the underlying note, so the ask has
// to live in the active UI. The section sends nothing itself and requests
// nothing; the only thing it remembers is which comment's dialog is open.

/** The height cap of the thread's lazy list inside its section: the list
 *  scrolls on its own, and the writer's row below it stays on screen whatever
 *  the thread's length. */
private val COMMENT_LIST_MAX_HEIGHT = 320.dp

/** Renders one sense's comment thread section over [state]. */
@Composable
fun CommentThreadSection(
    state: CommentThreadState,
    onSend: (String) -> Unit,
    onAcceptTerms: () -> Unit,
    onRetry: () -> Unit,
    onDraftChange: (String) -> Unit = {},
    onDismissTerms: () -> Unit = {},
    onReport: (commentId: Long, reason: ReportReason) -> Unit = { _, _ -> },
    onDismissReport: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("comment.thread"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // The comment whose report dialog is open, held here because opening
        // and closing the dialog is this section's own UI fact; every verdict
        // the dialog shows comes from [state].
        var reportCommentId by remember { mutableStateOf<Long?>(null) }

        Text(
            text = stringResource(R.string.comment_thread_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag("comment.title"),
        )

        // A post that did not land says so beside the kept draft; the writer
        // resends with Send, so no second Retry control is offered here.
        if (!state.termsDialog && state.sendFailure != null) {
            FailureMessage(failure = state.sendFailure, onRetry = null)
        }

        val comments = state.thread?.items.orEmpty()
        when {
            state.loading -> CommentLoadingRow()
            state.failure != null -> FailureMessage(
                failure = state.failure,
                onRetry = if (state.failure.retryable) onRetry else null,
            )
            comments.isEmpty() -> Text(
                text = stringResource(R.string.comment_thread_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.testTag("comment.empty"),
            )
            else -> LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = COMMENT_LIST_MAX_HEIGHT)
                    .testTag("comment.list"),
            ) {
                // The page's own order — the server serves newest first, and
                // nothing here reorders it.
                items(comments) { comment ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = comment.body,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("comment.body"),
                        )
                        // Every comment carries its own report control (#265):
                        // tapping it is the host's action for this comment, and
                        // it opens the reason dialog below. Anonymous writers
                        // see it too — the dialog itself carries the
                        // account-required prompt with disabled reasons.
                        // Opening also spends any verdict the state still
                        // carries, so a dialog recreated without an explicit
                        // dismissal starts clean.
                        TextButton(
                            onClick = {
                                reportCommentId = comment.id
                                onDismissReport()
                            },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("comment.report.${comment.id}"),
                        ) { Text(stringResource(R.string.comment_report)) }
                    }
                }
            }
        }

        if (state.signedIn) {
            // The writer's own row: the kept draft in the field — the state
            // owns it, so a failure leaves the text where it was — and Send,
            // which posts exactly what the field holds.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = state.draft,
                    onValueChange = onDraftChange,
                    enabled = !state.sending,
                    singleLine = false,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("comment.input"),
                    label = { Text(stringResource(R.string.comment_thread_title)) },
                )
                Button(
                    onClick = { onSend(state.draft) },
                    enabled = state.thread != null && !state.sending && state.draft.isNotBlank(),
                    // GH-58/13: the 48 × 48 dp minimum interactive target.
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("comment.send"),
                ) { Text(stringResource(R.string.comment_send)) }
            }
        } else {
            // Anonymous writers may read; writing needs an account, and this
            // note stands in for the input rather than disabling it. While
            // the report dialog is up, the `account.required` tag belongs to
            // the prompt inside that dialog, so exactly one node carries it.
            Text(
                text = stringResource(R.string.comment_account_required),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .then(if (reportCommentId == null) Modifier.testTag("account.required") else Modifier),
            )
        }

        reportCommentId?.let { reportedCommentId ->
            // The report dialog (#265): the three reasons the #162 route
            // reads, and the verdict of the attempt this dialog shows —
            // `report.sent` for a landed report (a 200 repeat is the same
            // success), `report.error` for a failure, where choosing a reason
            // again is the retry. The dialog stays up across attempts; only
            // its dismissal spends the verdict. An anonymous reader gets the
            // `account.required` prompt inside the active UI — the modal
            // covers the note on the underlying screen — with the three
            // reasons disabled, so a selection submits nothing.
            AlertDialog(
                onDismissRequest = {
                    reportCommentId = null
                    onDismissReport()
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!state.signedIn) {
                            Text(
                                text = stringResource(R.string.comment_account_required),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.testTag("account.required"),
                            )
                        }
                        if (state.reportSent) {
                            Text(
                                text = stringResource(R.string.report_sent),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.testTag("report.sent"),
                            )
                        }
                        state.reportFailure?.let {
                            val errorText = if (state.signedIn) {
                                R.string.report_error
                            } else {
                                R.string.report_error_signed_out
                            }
                            Text(
                                text = stringResource(errorText),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.testTag("report.error"),
                            )
                        }
                        val reasonsEnabled = state.signedIn && !state.reporting
                        ReportChoice("report.reason.spam", R.string.report_reason_spam, reasonsEnabled) {
                            onReport(reportedCommentId, ReportReason.SPAM)
                        }
                        ReportChoice("report.reason.abuse", R.string.report_reason_abuse, reasonsEnabled) {
                            onReport(reportedCommentId, ReportReason.ABUSE)
                        }
                        ReportChoice("report.reason.other", R.string.report_reason_other, reasonsEnabled) {
                            onReport(reportedCommentId, ReportReason.OTHER)
                        }
                    }
                },
                confirmButton = {},
                modifier = Modifier.testTag("report.dialog"),
            )
        }

        if (state.termsDialog) {
            // The backend refused the post for missing terms: the dialog shows
            // the owner's development-terms placeholder, and the accept button
            // runs the host's flow — acceptTerms, then the kept draft once.
            // Cancelling answers nothing and keeps the draft.
            AlertDialog(
                onDismissRequest = onDismissTerms,
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.terms_development_text),
                            modifier = Modifier.testTag("terms.text"),
                        )
                        state.sendFailure?.let { failure ->
                            FailureMessage(failure = failure, onRetry = null)
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = onAcceptTerms,
                        enabled = !state.sending,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("terms.accept"),
                    ) { Text(stringResource(R.string.terms_accept)) }
                },
                dismissButton = {
                    TextButton(
                        onClick = onDismissTerms,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("terms.cancel"),
                    ) { Text(stringResource(R.string.terms_cancel)) }
                },
                modifier = Modifier.testTag("terms.dialog"),
            )
        }
    }
}

/** One reason choice of the report dialog (#265): a 48 × 48 dp minimum target
 *  whose press is the host's action — the report of the dialog's comment for
 *  this reason. Pressing it sends; the dialog stays up and shows the verdict
 *  the host puts into the state. Disabled while an anonymous reader is
 *  looking at the dialog or a report is in flight, so the press cannot fire. */
@Composable
private fun ReportChoice(tag: String, label: Int, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag(tag),
    ) { Text(stringResource(label)) }
}

/** The in-progress row of a thread read that has not answered yet: explicit
 *  text with a polite live region (GH-58/13), announced once on change, so a
 *  screen reader hears that the discussion is on its way rather than an
 *  unlabelled spinner — and no comments are on screen while it runs. */
@Composable
private fun CommentLoadingRow() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .testTag("comment.loading")
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
        )
        Text(
            text = stringResource(R.string.comment_thread_loading),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary,
        )
    }
}
