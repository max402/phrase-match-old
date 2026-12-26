package dev.phrasematch.android.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.ui.FailureMessage

// The shared development-terms dialog (#381): the owner's development-terms
// placeholder (`terms.development.text`) with the `terms.accept` button that
// runs the host's acceptance and the `terms.cancel` control that answers
// nothing, extracted verbatim from [CommentThreadSection] so the comment
// thread's terms flow (#263) and the like's terms flow (LikeTermsFlow, #381)
// open the same dialog with the same copy, tags and touch targets.
//
// A pure renderer like every other composable here: every fact on screen —
// the in-flight flag that disables the accept control and the failure shown
// beside the terms — comes from the arguments, and every interaction is a
// callback the host supplied. Cancelling answers nothing; the host decides
// what a dismissal keeps.

/** The backend's missing-terms refusal dialog: the owner's development-terms
 *  placeholder with the accept control that runs [onAccept] and the cancel
 *  control that runs [onDismiss]. The accept control is disabled while
 *  [sending], so an acceptance in flight cannot be filed twice, and a
 *  refused acceptance is shown by [failure] beside the terms. */
@Composable
internal fun DevelopmentTermsDialog(
    sending: Boolean,
    failure: MobileFailure?,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.terms_development_text),
                    modifier = Modifier.testTag("terms.text"),
                )
                failure?.let {
                    FailureMessage(failure = it, onRetry = null)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onAccept,
                enabled = !sending,
                // GH-58/13: the 48 × 48 dp minimum interactive target.
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("terms.accept"),
            ) { Text(stringResource(R.string.terms_accept)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("terms.cancel"),
            ) { Text(stringResource(R.string.terms_cancel)) }
        },
        modifier = Modifier.testTag("terms.dialog"),
    )
}