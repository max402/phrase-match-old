package dev.phrasematch.android.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.contract.PhraseKey
import dev.phrasematch.android.ui.FailureMessage

// The proposal section of one opened sense (#264, part of #4): the
// `proposal.open` action that opens the correction form, and the form
// itself — a pure state renderer over [ProposalState], like every other
// screen in the app. Every fact on screen comes from the state; every
// interaction is a callback the host supplied. The section sends nothing
// itself and requests nothing; the only thing it remembers is nothing at
// all — the open fact and the drafts live in the state.
//
// The section can be showing exactly the two things the state says it is:
//
//  - **closed** — the `proposal.open` button, the only way into the form;
//  - **open** — the form: one input per editable field of the merged #161
//    request (the proposed label and the optional note, prefilled from the
//    shown sense by the host's opening), the submit button beside the
//    in-flight spinner, and the verdicts the state can be in:
//
//    - `proposal.pending` — a landed submit: the correction awaits a
//      moderator's review, and the shown content is unchanged. A live
//      region, announced once on change;
//    - the failure of a submit that brought no verdict — [FailureMessage]
//      beside the kept drafts, and the submit button itself is the retry;
//    - the `account.required` note — an anonymous writer's submit met the
//      account wall without any request being sent;
//    - the terms dialog — a missing-terms refusal (HTTP 403): the dialog shows
//      the owner's development-terms placeholder, and its accept button runs
//      the host's flow — accept the terms, then the kept drafts once.
//
// A proposal never changes the shown content, and this section says so
// where it matters: the pending note names the review, and the drafts stay
// on screen under a failure so the writer never retypes what the server
// refused.

/** The merged route's ceiling on a proposed label, in Unicode code points. */
private const val MAX_LABEL_CODE_POINTS = 200

/** Renders one sense's proposal section: the `proposal.open` action, and
 *  behind it the correction form over [state]. */
@Composable
fun ProposalSection(
    state: ProposalState,
    onOpen: () -> Unit,
    onLabelChange: (String) -> Unit,
    onNoteChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onAcceptTerms: () -> Unit,
    onDismissTerms: () -> Unit,
) {
    if (!state.formOpen) {
        Button(
            onClick = onOpen,
            // GH-58/13: the 48 × 48 dp minimum interactive target.
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("proposal.open"),
        ) { Text(stringResource(R.string.proposal_open)) }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Counted as the backend counts it: code points after trimming.
        val labelLength = PhraseKey.codePointLength(state.label.trim())

        OutlinedTextField(
            value = state.label,
            onValueChange = onLabelChange,
            label = { Text(stringResource(R.string.proposal_label)) },
            // The prefilled gloss can be longer than the route accepts, so
            // the field states the limit before a submit is refused.
            supportingText = { Text("$labelLength/$MAX_LABEL_CODE_POINTS") },
            isError = labelLength > MAX_LABEL_CODE_POINTS,
            singleLine = true,
            enabled = !state.submitting,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("proposal.label"),
        )
        OutlinedTextField(
            value = state.note,
            onValueChange = onNoteChange,
            label = { Text(stringResource(R.string.proposal_note)) },
            enabled = !state.submitting,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("proposal.note"),
        )

        if (state.accountRequired) {
            // The account-required note is the ask for an anonymous writer:
            // their submit met the wall without any request being sent.
            Text(
                text = stringResource(R.string.proposal_account_required),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.testTag("proposal.accountRequired"),
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onSubmit,
                enabled = !state.submitting,
                // GH-58/13: the 48 × 48 dp minimum interactive target.
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("proposal.submit"),
            ) { Text(stringResource(R.string.proposal_submit)) }

            if (state.submitting) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .testTag("proposal.submitting")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        text = stringResource(R.string.proposal_submitting),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
        }

        if (state.pending) {
            // The proposal is filed and awaits a moderator: the shown content
            // did not change, and the note says what happens next.
            Text(
                text = stringResource(R.string.proposal_pending),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier
                    .testTag("proposal.pending")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        state.failure?.let { failure ->
            // A submit that brought no verdict says so beside the kept
            // drafts, and the submit button itself is the retry.
            FailureMessage(failure = failure, onRetry = null)
        }
    }

    if (state.termsDialog) {
        // The backend refused the proposal for missing terms: the dialog
        // shows the owner's development-terms placeholder, and the accept
        // button runs the host's flow — accept the terms, then the kept
        // drafts once. Cancelling answers nothing and keeps the drafts.
        AlertDialog(
            onDismissRequest = onDismissTerms,
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.terms_development_text),
                        modifier = Modifier.testTag("proposal.terms.text"),
                    )
                    state.failure?.let { failure ->
                        FailureMessage(failure = failure, onRetry = null)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onAcceptTerms,
                    enabled = !state.submitting,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("proposal.terms.accept"),
                ) { Text(stringResource(R.string.terms_accept)) }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissTerms,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("proposal.terms.cancel"),
                ) { Text(stringResource(R.string.terms_cancel)) }
            },
            modifier = Modifier.testTag("proposal.terms.dialog"),
        )
    }
}