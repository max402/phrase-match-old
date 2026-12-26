package dev.phrasematch.android.knowledge

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.community.CommentThreadSection
import dev.phrasematch.android.community.CommentThreadState
import dev.phrasematch.android.community.ProposalSection
import dev.phrasematch.android.community.ProposalState
import dev.phrasematch.android.community.ReportReason
import dev.phrasematch.android.ui.FailureMessage
import dev.phrasematch.android.ui.OpenableCounterpart
import dev.phrasematch.android.ui.VariantCard

/** The screen of one opened sense (#260, part of #4): the counterparts a stored
 *  sense answers with, read towards the language the writer came from, and a
 *  pure state renderer over [SenseScreenState]. Every fact on screen comes from
 *  the state; every interaction is a callback the host supplied.
 *
 *  The four things this screen can be showing are the four the state can be in:
 *
 *  - **loading** — an in-progress row with explicit text, in a polite live
 *    region, and no counterparts and no verdict beside it: the read has not
 *    answered yet;
 *  - **counterparts** — the projection's own array, in its served order, each
 *    rank derived from its array position plus one and each rendered by
 *    [VariantCard] as the clickable line it is, because every counterpart of a
 *    projection names the sense it was projected towards. Tapping one is the
 *    host's action for *that* sense, asked for in the language the writer
 *    reached this screen from — [SenseScreenState.targetLanguage] — which is
 *    what makes the next screen the way back rather than another step away;
 *  - **empty** — a projection whose counterpart array is empty is an answer the
 *    store gave, so it is said as the answer it is (`sense.empty`: nothing is
 *    stored for this expression yet) rather than as a failure or a hang;
 *  - **failure** — a read that brought no projection says what went wrong, and
 *    Retry appears exactly when that failure said a retry is a real option, as
 *    [FailureMessage] decides everywhere else in the app.
 *
 *  Below the counterparts sits the sense's comment thread (#263): a
 *  [CommentThreadSection] over [CommentThreadState] when the host supplies
 *  one, with its own loading, empty, list and failure states and the
 *  writer's row — and nothing at all when the host has no thread state, so a
 *  host that has not moved to the thread shows exactly the screen it showed
 *  before.
 *
 *  The proposal section (#264) sits with the thread: a [ProposalSection]
 *  over [ProposalState] when the host supplies one — the `proposal.open`
 *  action that opens the correction form, and the form's own pending,
 *  failure and account-required verdicts — and nothing at all when the host
 *  has no proposal state, so a host that has not moved to proposals shows
 *  exactly the screen it showed before.
 *
 *  The screen scrolls, so five wrapped counterparts and their glosses stay
 *  readable on a phone-sized viewport at a large font scale, and Back is the
 *  destination's own control rather than only the system gesture. Stateless: it
 *  sends nothing, requests nothing and remembers nothing. */
@Composable
fun SenseScreen(
    state: SenseScreenState,
    onOpen: (senseId: String, targetLanguage: String) -> Unit,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    thread: CommentThreadState? = null,
    onDraftChange: (String) -> Unit = {},
    onSendComment: (String) -> Unit = {},
    onAcceptTerms: () -> Unit = {},
    onDismissTerms: () -> Unit = {},
    onRetryThread: () -> Unit = {},
    onReport: (commentId: Long, reason: ReportReason) -> Unit = { _, _ -> },
    onDismissReport: () -> Unit = {},
    proposal: ProposalState? = null,
    onProposalOpen: () -> Unit = {},
    onProposalLabelChange: (String) -> Unit = {},
    onProposalNoteChange: (String) -> Unit = {},
    onProposalSubmit: () -> Unit = {},
    onProposalAcceptTerms: () -> Unit = {},
    onProposalDismissTerms: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Button(
            onClick = onBack,
            // GH-58/13: the 48 × 48 dp minimum interactive target.
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("sense.back"),
        ) { Text(stringResource(R.string.sense_back)) }

        state.failure?.let { failure ->
            // A read that brought nothing says so, and the retry it offered is
            // the retry the failure itself called a real option.
            FailureMessage(
                failure = failure,
                onRetry = if (failure.retryable) onRetry else null,
            )
        }

        if (state.loading) {
            LoadingRow()
        } else {
            state.projection?.let { projection ->
                val counterparts = projection.counterparts
                if (counterparts.isEmpty()) {
                    // The stored walk ran and found nothing approved in this
                    // language: a verdict about this expression, not a fault.
                    Text(
                        text = stringResource(R.string.sense_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.testTag("sense.empty"),
                    )
                } else {
                    // Every tap opens the sense this counterpart points at, asked
                    // for in the language the writer reached this screen from: the
                    // way back, not another step away.
                    counterparts.forEachIndexed { index, counterpart ->
                        VariantCard(
                            counterpart = OpenableCounterpart(
                                edgeId = counterpart.assertionId,
                                rank = index + 1,
                                language = counterpart.language,
                                displayText = counterpart.displayText,
                                gloss = counterpart.gloss,
                            ),
                            onOpen = {
                                onOpen(counterpart.targetSenseId, state.targetLanguage)
                            },
                        )
                    }
                }
            }
        }

        // The proposal section (#264): the correction form behind the
        // proposal.open action, rendered by the community section itself. A
        // host without proposal state shows no section at all.
        proposal?.let { proposalState ->
            ProposalSection(
                state = proposalState,
                onOpen = onProposalOpen,
                onLabelChange = onProposalLabelChange,
                onNoteChange = onProposalNoteChange,
                onSubmit = onProposalSubmit,
                onAcceptTerms = onProposalAcceptTerms,
                onDismissTerms = onProposalDismissTerms,
            )
        }

        // The sense's comment thread (#263): the discussion under the
        // counterparts, rendered by the community section itself. Its lazy
        // list is bounded so it scrolls on its own inside this scrolling
        // screen; a host without thread state shows no section at all.
        thread?.let { threadState ->
            CommentThreadSection(
                state = threadState,
                onSend = onSendComment,
                onAcceptTerms = onAcceptTerms,
                onRetry = onRetryThread,
                onDraftChange = onDraftChange,
                onDismissTerms = onDismissTerms,
                onReport = onReport,
                onDismissReport = onDismissReport,
            )
        }
    }
}

/** The in-progress row of a sense read that has not answered yet: explicit text
 *  with a polite live region (GH-58/13), announced once on change, so a screen
 *  reader hears that the projection is on its way rather than an unlabelled
 *  spinner — and nothing else is on screen while it runs. */
@Composable
private fun LoadingRow() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .testTag("sense.loading")
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
        )
        Text(
            text = stringResource(R.string.sense_loading),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary,
        )
    }
}
