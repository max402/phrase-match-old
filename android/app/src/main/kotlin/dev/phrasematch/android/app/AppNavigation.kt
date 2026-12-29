package dev.phrasematch.android.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.phrasematch.android.R
import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.community.CommentThreadViewModel
import dev.phrasematch.android.community.OkHttpCommunityClient
import dev.phrasematch.android.community.OkHttpProposalClient
import dev.phrasematch.android.community.ProposalViewModel
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.configuration.NetworkMonitor
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.editor.CardEditPhase
import dev.phrasematch.android.editor.CardEditorScreen
import dev.phrasematch.android.editor.CardEditorViewModel
import dev.phrasematch.android.history.HistoryCardScreen
import dev.phrasematch.android.history.HistoryScreen
import dev.phrasematch.android.history.HistoryViewModel
import dev.phrasematch.android.knowledge.OkHttpSenseClient
import dev.phrasematch.android.knowledge.SenseScreen
import dev.phrasematch.android.knowledge.SenseViewModel
import dev.phrasematch.android.lookup.LookupScreen
import dev.phrasematch.android.lookup.LookupViewModel
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.settings.SettingsRoute
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.launch

/** The app's navigation routes (GH-58/8).
 *
 *  The lookup route is the start destination and carries no arguments. The
 *  history, history-card and editor routes are bound for real (GH-127,
 *  GH-128). `cardId` is a UUID string: a UUID travels only through these
 *  destination arguments, never through any other route (AC14). Settings is
 *  bound for real.
 *
 *  The **sense** route (GH-260) names one stored sense and the language to read
 *  it towards: the sense id is the `targetSenseId` a counterpart carried, and
 *  the language is the one of the input that led here — the direction the
 *  projection filters to, and the direction a further tap on one of its
 *  counterparts keeps going in. */
object AppRoutes {
    const val LOOKUP = "lookup"
    const val HISTORY = "history"
    const val HISTORY_CARD = "history/card/{cardId}"
    const val EDITOR = "editor/{cardId}"
    const val SETTINGS = "settings"
    const val SENSE = "sense/{senseId}/{targetLanguage}"

    /** The argument name every card route carries. */
    const val CARD_ID = "cardId"

    /** The argument names the sense route carries: the sense to read and the
     *  language to read it towards. */
    const val SENSE_ID = "senseId"
    const val TARGET_LANGUAGE = "targetLanguage"

    /** The editor route for one card. */
    fun editor(cardId: UUID): String = "editor/$cardId"

    /** The history-card route for one card. */
    fun historyCard(cardId: UUID): String = "history/card/$cardId"

    /** The `cardId` argument contract shared by both card routes. */
    val cardIdArgument = listOf(
        navArgument(CARD_ID) { type = NavType.StringType },
    )

    /** The route for one stored sense, read towards [targetLanguage] — the
     *  language of the input that led to it. */
    fun sense(senseId: String, targetLanguage: String): String =
        "sense/$senseId/$targetLanguage"

    /** The `senseId` and `targetLanguage` argument contract of the sense route. */
    val senseArguments = listOf(
        navArgument(SENSE_ID) { type = NavType.StringType },
        navArgument(TARGET_LANGUAGE) { type = NavType.StringType },
    )
}

/** Builds the [LookupViewModel] of one backend session: the session it looks
 *  up against, the device's connectivity, and the clock a completion is
 *  recorded at. One factory instance belongs to one session — the session
 *  identity is the ViewModel's key, so a replaced backend gets a fresh
 *  ViewModel and a target-only change keeps the running one. */
class LookupViewModelFactory(
    private val session: BackendSession?,
    private val networkMonitor: NetworkMonitor,
    private val clock: Clock,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        LookupViewModel(session, networkMonitor, clock) as T
}

/** Builds the [HistoryViewModel] of one backend session: the session whose
 *  history it shows and the device's connectivity. One factory instance
 *  belongs to one session — the session identity is the ViewModel's key, so
 *  a replaced backend gets a fresh ViewModel and everything the old session's
 *  history accumulated stays with it. */
class HistoryViewModelFactory(
    private val session: BackendSession,
    private val networkMonitor: NetworkMonitor,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        HistoryViewModel(session, networkMonitor) as T
}

/** Builds the [CardEditorViewModel] of one card of one backend session: the
 *  session whose backend it edits against, the device's connectivity, and the
 *  container's dirty-draft registry (GH-128) — the container-side half of the
 *  editor's dirty reporting, which holds a backend change while unsaved
 *  writing exists. One factory instance belongs to one session and one card. */
class CardEditorViewModelFactory(
    private val session: BackendSession,
    private val networkMonitor: NetworkMonitor,
    private val reportDirtyState: (UUID, Boolean) -> Unit,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        CardEditorViewModel(
            session = session,
            networkMonitor = networkMonitor,
            reportDirtyState = reportDirtyState,
        ) as T
}

/** Builds the [SenseViewModel] of one opened sense: the #151 projection route on
 *  one backend answers it, and the sense id and the language the route named *is*
 *  the request — [OkHttpSenseClient] over [endpoint], on the configuration's
 *  single-request deadline, since a projection read is one JSON GET and not a
 *  generated stream. One factory instance belongs to one backend and one opened
 *  sense, so the sense survives rotation and a re-created destination while a
 *  replaced backend gets a fresh one. */
class SenseViewModelFactory(
    private val endpoint: BackendEndpoint,
    private val senseId: String,
    private val targetLanguage: String,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        SenseViewModel(
            senseClient = OkHttpSenseClient(ClientConfiguration(endpoint)),
            senseId = senseId,
            targetLanguage = targetLanguage,
        ) as T
}

/** The app's Navigation Compose host, starting at lookup (GH-58/8).
 *
 *  The host is wired to the application-owned [container]: settings, the
 *  session and their loaded flags are collected lifecycle-awarely here, and
 *  every destination reads the same container the Settings screen writes.
 *
 *  - the **lookup** destination builds one [LookupViewModel] per session
 *    identity through [LookupViewModelFactory]: the instance survives
 *    rotation, navigation back to lookup and target-only changes (all of
 *    which keep the session), and a replaced backend gets a fresh one;
 *  - the **history** and **history-card** destinations share one
 *    session-scoped [HistoryViewModel] per session identity (GH-127), built
 *    here so both destinations render the same selection: the instance
 *    survives rotation, navigation between the two and target-only changes,
 *    and a replaced backend gets a fresh one;
 *  - the **settings** destination is the real Settings screen over the same
 *    container;
 *  - the **editor** destination (GH-128) builds one [CardEditorViewModel]
 *    per session identity and card through [CardEditorViewModelFactory] and
 *    opens it: the instance survives rotation and a re-created destination,
 *    the card's read starts exactly once per opened card, and a replaced
 *    backend gets a fresh one. A landed save dispatches its stored snapshot
 *    into the lookup and history ViewModels before popping back, so the
 *    surfaces that show the card move even when the device store refused the
 *    snapshot write;
 *  - the **sense** destination (GH-260) builds one [SenseViewModel] per session
 *    identity, sense and language through [SenseViewModelFactory] and reads that
 *    sense's stored projection: the instance survives rotation and a
 *    re-created destination — which re-runs its open effect, and finds the read
 *    already answered — and a replaced backend gets a fresh one. Tapping one of
 *    its counterparts navigates to the sense that counterpart names, in the
 *    language the writer reached this screen from; Back pops to the screen the
 *    counterpart was tapped on.
 *
 *  Replacing the backend clears the previous session's navigation state:
 *  the stack pops back to lookup whenever the session identity changes.
 *
 *  [unconfigured] and [onOpenSettings] are host overrides for the unconfigured
 *  banner and the Settings action; with neither, both are derived from the
 *  container itself. */
@Composable
fun AppNavigation(
    container: AppContainer,
    unconfigured: Boolean? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    val navController = rememberNavController()
    val settings by container.settings.collectAsStateWithLifecycle()
    val settingsLoaded by container.settingsLoaded.collectAsStateWithLifecycle()
    val session by container.session.collectAsStateWithLifecycle()

    // A replaced backend clears the previous session's navigation state:
    // wherever the stack has wandered, it comes back to lookup. A recreation
    // keeps the current destination — rememberSaveable carries the last seen
    // backend key, which unlike the session id is the same in a new process,
    // and only a *changed* key pops the stack back to lookup. A session that
    // is merely not built yet (settings still loading) changes nothing.
    var seenBackendKey by rememberSaveable { mutableStateOf<String?>(null) }
    val backendKey = session?.endpoint?.backendKey
    val sessionPending = session == null && (!settingsLoaded || settings.baseUrl != null)
    LaunchedEffect(backendKey, sessionPending) {
        if (sessionPending) return@LaunchedEffect
        if (seenBackendKey != null && seenBackendKey != backendKey) {
            navController.popBackStack(AppRoutes.LOOKUP, inclusive = false)
        }
        seenBackendKey = backendKey
    }

    // One session-scoped history ViewModel per backend (GH-127), owned by
    // the activity's store so the history list and the opened history card
    // render the same selection. The session identity is the key, so
    // rotation, navigation and target-only changes keep the running instance
    // and a replaced backend gets a fresh one. Null only while unconfigured:
    // the history destinations say so instead of rendering a list.
    val historyViewModel: HistoryViewModel? = session?.let { active ->
        viewModel(
            key = "history-${active.id}",
            factory = HistoryViewModelFactory(active, container.networkMonitor),
        )
    }

    // One lookup ViewModel per backend (GH-80/82), owned by the activity's
    // store — the same reason the history ViewModel is built here: the editor
    // destination (GH-128) dispatches a landed save's stored snapshot into it
    // before popping back. The session identity is the key, so rotation,
    // navigation and target-only changes keep the running instance and a
    // replaced backend gets a fresh one.
    val lookupViewModel: LookupViewModel = viewModel(
        key = "lookup-${session?.id}",
        factory = LookupViewModelFactory(
            session = session,
            networkMonitor = container.networkMonitor,
            clock = Clock.systemUTC(),
        ),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
    ) {
        AppTopBar(navController = navController, onOpenSettings = onOpenSettings)

        NavHost(
            navController = navController,
            startDestination = AppRoutes.LOOKUP,
        ) {
            composable(AppRoutes.LOOKUP) {
                LookupDestination(
                    container = container,
                    navController = navController,
                    lookupViewModel = lookupViewModel,
                    unconfiguredOverride = unconfigured,
                )
            }

            composable(AppRoutes.HISTORY) {
                HistoryDestination(
                    historyViewModel = historyViewModel,
                    navController = navController,
                )
            }
            composable(AppRoutes.HISTORY_CARD, arguments = AppRoutes.cardIdArgument) { entry ->
                HistoryCardDestination(
                    container = container,
                    historyViewModel = historyViewModel,
                    navController = navController,
                    cardId = entry.cardId(),
                )
            }
            composable(AppRoutes.EDITOR, arguments = AppRoutes.cardIdArgument) { entry ->
                EditorDestination(
                    container = container,
                    navController = navController,
                    lookupViewModel = lookupViewModel,
                    historyViewModel = historyViewModel,
                    cardId = entry.cardId(),
                )
            }

            composable(AppRoutes.SENSE, arguments = AppRoutes.senseArguments) { entry ->
                SenseDestination(
                    container = container,
                    navController = navController,
                    senseId = entry.senseId(),
                    targetLanguage = entry.targetLanguage(),
                )
            }

            composable(AppRoutes.SETTINGS) {
                SettingsRoute(
                    viewModel = viewModel { AppViewModel(container) },
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
}

/** The app's standing actions: History and Settings, which the host may
 *  redirect. */
@Composable
private fun AppTopBar(
    navController: NavController,
    onOpenSettings: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // GH-58/13: the 48 × 48 dp minimum interactive target on both
        // standing navigation actions.
        Button(
            onClick = { navController.navigate(AppRoutes.HISTORY) { launchSingleTop = true } },
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("navigation.history"),
        ) { Text(stringResource(R.string.navigation_history)) }

        Button(
            onClick = onOpenSettings ?: {
                navController.navigate(AppRoutes.SETTINGS) { launchSingleTop = true }
            },
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("settings.open"),
        ) { Text(stringResource(R.string.settings_open)) }
    }
}

/** The lookup destination: the activity-held [LookupViewModel] — one per
 *  session identity, built in [AppNavigation] so the editor destination can
 *  dispatch a landed save's snapshot into it — rendered by [LookupScreen].
 *
 *  The ViewModel's key *is* the session identity, which is what makes the
 *  preservation rules fall out of the framework instead of hand-rolled
 *  state: rotation, navigation back to lookup and a target-only change all
 *  keep the session — and with it the key, the instance, and the request
 *  running on it — while a replaced backend mints a new key and therefore a
 *  fresh ViewModel whose state starts empty.
 *
 *  The typed phrase is the one piece of the field that survives that
 *  replacement: a replaced backend clears what the previous session
 *  *produced* — results, progress, failures — not what the user typed, and
 *  the field also keeps its text across rotation and navigation for free
 *  through [rememberSaveable]. The container's session can arrive after the
 *  first composition (the settings store reads asynchronously), so the text
 *  is deliberately not read back from a ViewModel that a late session
 *  replacement would discard. */
@Composable
private fun LookupDestination(
    container: AppContainer,
    navController: NavController,
    lookupViewModel: LookupViewModel,
    unconfiguredOverride: Boolean?,
) {
    val settings by container.settings.collectAsStateWithLifecycle()
    val settingsLoaded by container.settingsLoaded.collectAsStateWithLifecycle()
    val session by container.session.collectAsStateWithLifecycle()

    val state by lookupViewModel.state.collectAsStateWithLifecycle()

    // The field's text, owned here so no ViewModel replacement can take it
    // away; every change still reaches the active ViewModel through
    // setPhrase, and submission sends exactly what is on screen.
    var phrase by rememberSaveable { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize()) {
        val showUnconfigured = unconfiguredOverride
            ?: (settingsLoaded && session == null)
        if (showUnconfigured) {
            Text(
                text = stringResource(R.string.settings_unconfigured),
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .testTag("settings.unconfigured"),
            )
        }

        LookupScreen(
            state = state.copy(phrase = phrase),
            targets = settings.targets,
            onPhraseChange = { value ->
                phrase = value
                lookupViewModel.setPhrase(value)
            },
            onSubmit = { lookupViewModel.submit(phrase) },
            onCancel = lookupViewModel::cancel,
            onRetry = lookupViewModel::retry,
            onEdit = { cardId -> navController.navigate(AppRoutes.editor(cardId)) },
            onSettings = {
                navController.navigate(AppRoutes.SETTINGS) { launchSingleTop = true }
            },
            onTargetsChange = applyTargetsChange(container),
        )
    }
}

/** The history destination (GH-127): the session-scoped [HistoryViewModel]
 *  rendered by [HistoryScreen]. Every interaction is an action the ViewModel
 *  owns — `open()` selects the list from the account state, a row tap selects
 *  the card and opens the card route that carries its UUID, load more and retry
 *  are the ViewModel's own. Unconfigured, there is no history to show. */
@Composable
private fun HistoryDestination(
    historyViewModel: HistoryViewModel?,
    navController: NavController,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        val viewModel = historyViewModel
        if (viewModel == null) {
            Text(
                text = stringResource(R.string.settings_unconfigured),
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .testTag("history.unconfigured"),
            )
        } else {
            // Back on the list, no card is open: a selection left behind would
            // let its card failure take the list's Retry.
            LaunchedEffect(viewModel) {
                viewModel.clearSelection()
                viewModel.open()
            }
            val state by viewModel.state.collectAsStateWithLifecycle()
            HistoryScreen(
                state = state,
                onSelect = { cardId ->
                    viewModel.select(cardId)
                    navController.navigate(AppRoutes.historyCard(cardId))
                },
                onLoadMore = viewModel::loadMore,
                onRetry = viewModel::retry,
            )
        }
    }
}

/** The opened history card destination (GH-127): the same session-scoped
 *  [HistoryViewModel] the list selected from, rendered by [HistoryCardScreen].
 *
 *  A selection restored from a dead process carries no selection on the fresh
 *  ViewModel, so the card route's own argument re-selects its card. The guard
 *  compares the argument with the live selection first: an activity
 *  recreation — which re-runs this effect — is a no-op while the ViewModel is
 *  already showing this card, and a live selection is never restarted. */
@Composable
private fun HistoryCardDestination(
    container: AppContainer,
    historyViewModel: HistoryViewModel?,
    navController: NavController,
    cardId: String,
) {
    val settings by container.settings.collectAsStateWithLifecycle()

    Column(modifier = Modifier.fillMaxSize()) {
        val viewModel = historyViewModel
        if (viewModel == null) {
            Text(
                text = stringResource(R.string.settings_unconfigured),
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .testTag("history.card.unconfigured"),
            )
        } else {
            LaunchedEffect(cardId) {
                if (viewModel.state.value.selectedId?.toString() != cardId) {
                    viewModel.select(UUID.fromString(cardId))
                }
            }
            val state by viewModel.state.collectAsStateWithLifecycle()
            HistoryCardScreen(
                state = state,
                targets = settings.targets,
                onEdit = { id -> navController.navigate(AppRoutes.editor(id)) },
                onBack = { navController.popBackStack() },
                onTargetsChange = applyTargetsChange(container),
            )
        }
    }
}

/** The card destinations' target-switch callback (GH-251): a target-only
 *  change through the container's [AppContainer.apply] — the session, any
 *  running lookup and the cached cards are all kept, because a target-only
 *  change never replaces the session. */
@Composable
private fun applyTargetsChange(container: AppContainer): (TargetVisibility) -> Unit {
    val scope = rememberCoroutineScope()
    return { value ->
        scope.launch {
            container.apply(container.settings.value.copy(targets = value))
        }
    }
}

/** The card-correction destination (GH-128): one [CardEditorViewModel] per
 *  session identity and card, opened on the card the route carries, rendered
 *  by [CardEditorScreen].
 *
 *  The ViewModel's key *is* the session identity plus the card, so rotation
 *  and a re-created destination keep the running editor — draft and all —
 *  while a replaced backend gets a fresh one. The open itself runs exactly
 *  once per opened card: an activity recreation re-runs the effect, and it is
 *  a no-op while the ViewModel already holds this card in a phase past the
 *  idle one, because re-opening would drop the retained draft.
 *
 *  A landed save dispatches its stored snapshot before popping back to the
 *  screen the editor was opened from: the snapshot replaces the shown card on
 *  the lookup and history ViewModels through their own `applyCorrection`,
 *  because store observation alone would miss the one save the device store
 *  refused (the [MobileFailure.Storage][dev.phrasematch.android.lookup.MobileFailure.Storage]
 *  path) and both surfaces would keep the pre-save card. Unconfigured, there
 *  is no session to edit against and the destination says so. */
@Composable
private fun EditorDestination(
    container: AppContainer,
    navController: NavController,
    lookupViewModel: LookupViewModel,
    historyViewModel: HistoryViewModel?,
    cardId: String,
) {
    val session by container.session.collectAsStateWithLifecycle()

    Column(modifier = Modifier.fillMaxSize()) {
        val active = session
        if (active == null) {
            Text(
                text = stringResource(R.string.settings_unconfigured),
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .testTag("editor.unconfigured"),
            )
        } else {
            val viewModel: CardEditorViewModel = viewModel(
                key = "editor-${active.id}-$cardId",
                factory = CardEditorViewModelFactory(
                    session = active,
                    networkMonitor = container.networkMonitor,
                    reportDirtyState = container::registerDirtyDraft,
                ),
            )

            LaunchedEffect(viewModel, cardId) {
                val current = viewModel.state.value
                if (current.phase == CardEditPhase.IDLE || current.cardId?.toString() != cardId) {
                    viewModel.open(UUID.fromString(cardId))
                }
            }

            CardEditorScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
                onSaved = { card ->
                    // The saved snapshot reaches the two surfaces that show
                    // the card — the lookup result and the opened history
                    // card — through the ViewModels' own dispatch, and only
                    // then does the writer go back. Each ignores a card it
                    // does not show or an older revision than one it shows.
                    lookupViewModel.applyCorrection(card)
                    historyViewModel?.applyCorrection(card)
                    navController.popBackStack()
                },
            )
        }
    }
}

/** The opened-sense destination (GH-260): one [SenseViewModel] per session
 *  identity, sense and language, opened on the pair the route carried and
 *  rendered by [SenseScreen].
 *
 *  The key is the session plus the pair, so rotation and a re-created
 *  destination keep the sense the writer is reading — and its open effect,
 *  which the ViewModel answers with nothing once it has an answer, so the
 *  re-run sends no second request — while a replaced backend gets a fresh one
 *  over the new session's endpoint.
 *
 *  A tapped counterpart navigates to the sense it names, asked for in the
 *  language this screen was reading towards: the counterpart's own sense seen
 *  from the side the writer came in on. Every action is the ViewModel's or the
 *  host's — the screen sends nothing itself. Unconfigured, there is no backend
 *  to read a projection from and the destination says so. */
@Composable
private fun SenseDestination(
    container: AppContainer,
    navController: NavController,
    senseId: String,
    targetLanguage: String,
) {
    val session by container.session.collectAsStateWithLifecycle()

    Column(modifier = Modifier.fillMaxSize()) {
        val active = session
        if (active == null) {
            Text(
                text = stringResource(R.string.settings_unconfigured),
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .testTag("sense.unconfigured"),
            )
        } else {
            val viewModel: SenseViewModel = viewModel(
                key = "sense-${active.id}-$senseId-$targetLanguage",
                factory = SenseViewModelFactory(
                    endpoint = active.endpoint,
                    senseId = senseId,
                    targetLanguage = targetLanguage,
                ),
            )

            LaunchedEffect(viewModel) { viewModel.open() }

            val state by viewModel.state.collectAsStateWithLifecycle()

            // The sense's comment thread (#263): one thread view model per
            // session and sense, over the session's own community routes and
            // the session owner that decides who may write. A session without
            // an owner (a container built with no account factory) carries no
            // thread section.
            val account = active.account
            if (account == null) {
                SenseScreen(
                    state = state,
                    onOpen = { openedSenseId, openedLanguage ->
                        navController.navigate(AppRoutes.sense(openedSenseId, openedLanguage))
                    },
                    onRetry = viewModel::retry,
                    onBack = { navController.popBackStack() },
                )
            } else {
                val threadViewModel: CommentThreadViewModel = viewModel(
                    key = "comments-${active.id}-$senseId",
                    factory = CommentThreadViewModelFactory(
                        endpoint = active.endpoint,
                        account = account,
                        senseId = senseId,
                    ),
                )

                LaunchedEffect(threadViewModel) { threadViewModel.open() }

                val threadState by threadViewModel.state.collectAsStateWithLifecycle()

                // The proposal section (#264): one proposal view model per
                // session and sense, over the session's own proposal routes
                // and the session owner that decides who may submit. The
                // section is offered only once the sense has an answer — the
                // form's prefill and the proposal's base revision are the
                // shown sense's own facts, and there are none before the
                // read lands.
                val proposalViewModel: ProposalViewModel = viewModel(
                    key = "proposal-${active.id}-$senseId",
                    factory = ProposalViewModelFactory(
                        endpoint = active.endpoint,
                        account = account,
                        senseId = senseId,
                    ),
                )

                val proposalState by proposalViewModel.state.collectAsStateWithLifecycle()
                val shown = state.projection
                SenseScreen(
                    state = state,
                    onOpen = { openedSenseId, openedLanguage ->
                        navController.navigate(AppRoutes.sense(openedSenseId, openedLanguage))
                    },
                    onRetry = viewModel::retry,
                    onBack = { navController.popBackStack() },
                    thread = threadState,
                    onDraftChange = threadViewModel::draftChanged,
                    onSendComment = threadViewModel::send,
                    onAcceptTerms = threadViewModel::acceptTerms,
                    onDismissTerms = threadViewModel::dismissTerms,
                    onRetryThread = threadViewModel::retry,
                    onReport = threadViewModel::report,
                    onDismissReport = threadViewModel::dismissReport,
                    proposal = shown?.let { proposalState },
                    onProposalOpen = {
                        // Prefilled from the shown sense: the label is the
                        // sense's published gloss, and the base revision is
                        // the revision the proposal is filed against.
                        proposalViewModel.openForm(
                            prefillLabel = shown?.gloss.orEmpty(),
                            baseRevision = shown?.revision?.toLong() ?: 0L,
                        )
                    },
                    onProposalLabelChange = proposalViewModel::labelChanged,
                    onProposalNoteChange = proposalViewModel::noteChanged,
                    onProposalSubmit = proposalViewModel::submit,
                    onProposalAcceptTerms = proposalViewModel::acceptTerms,
                    onProposalDismissTerms = proposalViewModel::dismissTerms,
                )
            }
        }
    }
}

/** Builds the [CommentThreadViewModel] of one opened sense (#263): the #160
 *  community routes on one backend answer it, over the session's own
 *  [AccountSessionManager] that decides who may write. One factory instance
 *  belongs to one backend, one session and one opened sense, so the thread
 *  survives rotation and a re-created destination while a replaced backend
 *  gets a fresh one. */
class CommentThreadViewModelFactory(
    private val endpoint: BackendEndpoint,
    private val account: AccountSessionManager,
    private val senseId: String,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        CommentThreadViewModel(
            senseId = senseId,
            client = OkHttpCommunityClient(ClientConfiguration(endpoint), account),
            account = account,
        ) as T
}

/** Builds the [ProposalViewModel] of one opened sense (#264): the #161
 *  proposal routes on one backend answer it, over the session's own
 *  [AccountSessionManager] that decides who may submit, and over the session's
 *  community routes so a missing-terms refusal can be accepted through the
 *  same route the comment thread accepts the terms through. One factory
 *  instance belongs to one backend, one session and one opened sense, so the
 *  form survives rotation and a re-created destination while a replaced
 *  backend gets a fresh one. */
class ProposalViewModelFactory(
    private val endpoint: BackendEndpoint,
    private val account: AccountSessionManager,
    private val senseId: String,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        ProposalViewModel(
            senseId = senseId,
            client = OkHttpProposalClient(ClientConfiguration(endpoint), account),
            community = OkHttpCommunityClient(ClientConfiguration(endpoint), account),
            account = account,
        ) as T
}

/** The `cardId` destination argument, as a string. */
private fun NavBackStackEntry.cardId(): String =
    arguments?.getString(AppRoutes.CARD_ID).orEmpty()

/** The sense route's `senseId` argument, as a string. */
private fun NavBackStackEntry.senseId(): String =
    arguments?.getString(AppRoutes.SENSE_ID).orEmpty()

/** The sense route's `targetLanguage` argument, as a string. */
private fun NavBackStackEntry.targetLanguage(): String =
    arguments?.getString(AppRoutes.TARGET_LANGUAGE).orEmpty()
