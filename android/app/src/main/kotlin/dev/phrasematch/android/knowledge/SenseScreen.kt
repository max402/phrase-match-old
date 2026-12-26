package dev.phrasematch.android.knowledge

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import dev.phrasematch.android.community.LikeState
import dev.phrasematch.android.ui.FailureMessage
import dev.phrasematch.android.ui.LocalizedFailure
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
 *  Two further facts the state can carry (#262) render beside those states:
 *  each counterpart row carries its like toggle, tagged with the directed
 *  variant's own id — `like.<variantId>` — showing the server's state for the
 *  current account, and every toggle is disabled while any like request runs,
 *  because the view model holds one write slot; an anonymous tap's
 *  `account.required` prompt with the way to Settings appears when the state
 *  says the account is required. A failed like says its own failure beside the
 *  rows; the like state itself never changes on a failure.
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
    onToggleLike: (variantId: String) -> Unit,
    onOpenSettings: () -> Unit,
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

        if (state.accountRequired) {
            // An anonymous like tap sent nothing: the screen says the account
            // is required and offers the way to sign in.
            AccountRequiredPrompt(onOpenSettings = onOpenSettings)
        }

        state.likeFailure?.let { failure ->
            // A like whose request failed says its own failure; the like state
            // beside it is the state the last successful answer gave it.
            Text(
                text = stringResource(LocalizedFailure.messageId(failure)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .testTag("like.failure")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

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
                    // way back, not another step away. The like toggle beside it
                    // is the other action the row carries (#262): it names the
                    // directed variant the like belongs to and sends nothing
                    // itself.
                    counterparts.forEachIndexed { index, counterpart ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                            LikeToggle(
                                variantId = counterpart.assertionId,
                                like = state.likeStates[counterpart.assertionId],
                                // One write slot: while a like request runs,
                                // every toggle is disabled, because a tap on
                                // another row would be discarded anyway. The
                                // counterpart's own navigation is a different
                                // action and stays available.
                                pending = state.likePendingId != null,
                                onToggle = { onToggleLike(counterpart.assertionId) },
                            )
                        }
                    }
                }
            }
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
            )
        }
    }
}

/** The like toggle of one counterpart (#262): a named button tagged with the
 *  directed variant's own id — `like.<variantId>` — whose label states the
 *  writer's own like on that variant and which is disabled while any like
 *  request runs: the view model holds one write slot, so a tap on another row
 *  mid-request would be discarded, and every toggle says so together. [like] is
 *  the server's last answer for this variant under the current account, or null
 *  when none has arrived and the toggle shows unliked; the total is shown only
 *  once the server has answered with one. The tap is the host's action — this
 *  composable decides nothing about accounts or failures. */
@Composable
private fun LikeToggle(
    variantId: String,
    like: LikeState?,
    pending: Boolean,
    onToggle: () -> Unit,
) {
    val liked = like?.liked == true
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Button(
            onClick = onToggle,
            enabled = !pending,
            // GH-58/13: the 48 × 48 dp minimum interactive target.
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("like.$variantId"),
        ) {
            Text(
                stringResource(if (liked) R.string.like_toggle_liked else R.string.like_toggle_label),
            )
        }
        if (like != null && like.count > 0) {
            Text(
                text = stringResource(R.string.like_count, like.count),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.testTag("like.count.$variantId"),
            )
        }
    }
}

/** The answer an anonymous like tap earns (#262): explicit text with a polite
 *  live region saying the account is required, and the one button that leads to
 *  Settings to sign in. It renders only because the state says so — the tap
 *  itself sent nothing. */
@Composable
private fun AccountRequiredPrompt(onOpenSettings: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("account.required"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.account_required),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Button(
            onClick = onOpenSettings,
            // GH-58/13: the 48 × 48 dp minimum interactive target.
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("account.required.settings"),
        ) { Text(stringResource(R.string.account_required_open_settings)) }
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
