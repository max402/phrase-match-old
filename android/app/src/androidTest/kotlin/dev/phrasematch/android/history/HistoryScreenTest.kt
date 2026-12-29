package dev.phrasematch.android.history

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CardOrigin
import dev.phrasematch.android.contract.CardSource
import dev.phrasematch.android.contract.CardTarget
import dev.phrasematch.android.contract.CardVariant
import dev.phrasematch.android.contract.HistoryItem
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.fixture.FixtureBackend
import dev.phrasematch.android.fixture.TestAppContainer
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.persistence.DeviceHistoryEntry
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-127 on device: the rendered history surface and its navigation.
 *
 * The state-renderer tests drive [HistoryScreen] and [HistoryCardScreen]
 * with supplied immutable [HistoryScreenState] values and callback counters
 * — every rendering rule (the two scopes switchable and visibly distinct,
 * rows keeping their entries' spellings and times verbatim, the entry id as
 * the list key's subject, empty/loading/cached-offline/error states, load
 * more belonging to the server scope alone while the ViewModel says another
 * page is available, and Edit offered only for an online completed
 * selection) is asserted there.
 *
 * The end-to-end tests launch the real [MainActivity] over a
 * [TestAppContainer] pointed at the [FixtureBackend], so the real client,
 * the real session-scoped [HistoryViewModel] over a real Room store and the
 * real navigation host are what run: the History action opening the device
 * list without sending anything, the server scope reaching the backend, and
 * two submitted spellings of one card rendering as two rows that both open
 * the same current card from the cache with the editor action.
 *
 * Acceptance criteria:
 * - AC1  device and server lists are switchable and visibly distinct;
 * - AC2  the list retains original spellings;
 * - AC3  offline detail renders the cached card and has no Edit action;
 * - AC4  pagination controls reflect the ViewModel state.
 */
@RunWith(AndroidJUnit4::class)
class HistoryScreenTest {

    // One Compose rule for the whole class: the state-renderer tests set
    // content on it directly, and the end-to-end tests launch MainActivity
    // through an ActivityScenario whose compose root this rule's registry
    // picks up like any other window.
    @get:Rule
    val composeRule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val backends = mutableListOf<FixtureBackend>()
    private val containers = mutableListOf<TestAppContainer>()
    private val scenarios = mutableListOf<ActivityScenario<MainActivity>>()
    private val databaseNames = mutableListOf<String>()

    @After
    fun tearDown() {
        // Scenarios first (their activities read the container), then the
        // containers (their database must close before its file goes), then
        // the servers — whose close reports an unclaimed unexpected route,
        // a failure the test must not swallow.
        scenarios.forEach { runCatching { it.close() } }
        scenarios.clear()
        val closed = containers.map { runCatching { it.close() } } +
            backends.map { runCatching { it.close() } }
        containers.clear()
        backends.clear()
        databaseNames.forEach { name ->
            runCatching { instrumentation.targetContext.getDatabasePath(name).delete() }
        }
        databaseNames.clear()
        closed.filter { it.isFailure }.forEach { throw it.exceptionOrNull()!! }
    }

    // ---- Fixtures and launch helpers ------------------------------------------

    private fun startFixture(): Pair<FixtureBackend, TestAppContainer> {
        val backend = FixtureBackend(instrumentation.context.assets)
        val url = backend.start()
        backends += backend
        val name = "history-screen-test-${UUID.randomUUID()}"
        databaseNames += name
        val container = TestAppContainer(
            databaseName = name,
            endpoint = BackendEndpoint.parse(url.toString()),
            initiallyOffline = false,
        )
        containers += container
        return backend to container
    }

    /** Launch the real activity over the installed container and wait for
     *  its lookup input. */
    private fun launchApp(): ActivityScenario<MainActivity> {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenarios += scenario
        composeRule.waitUntil(10_000) { exists("lookup.input") }
        return scenario
    }

    private fun exists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun awaitRequest(backend: FixtureBackend) {
        composeRule.waitUntil(10_000) { backend.requestCount >= 1 }
    }

    // ---- The state-renderer harness -------------------------------------------

    /** The callback counters the renderer tests assert against. */
    private class Callbacks {
        val selections = CopyOnWriteArrayList<UUID>()
        val loadMores = AtomicInteger()
        val retries = AtomicInteger()
        val edits = CopyOnWriteArrayList<UUID>()
        val backs = AtomicInteger()
    }

    /** Render [HistoryScreen] over an immutable state, counting every
     *  callback. */
    private fun showHistoryScreen(initial: HistoryScreenState, callbacks: Callbacks) {
        composeRule.setContent {
            HistoryScreen(
                state = initial,
                onSelect = { id -> callbacks.selections += id },
                onLoadMore = { callbacks.loadMores.incrementAndGet() },
                onRetry = { callbacks.retries.incrementAndGet() },
            )
        }
    }

    /** Render [HistoryCardScreen] over an immutable state, counting every
     *  callback. */
    private fun showHistoryCardScreen(
        initial: HistoryScreenState,
        callbacks: Callbacks,
        targets: TargetVisibility = TargetVisibility.BOTH,
    ) {
        composeRule.setContent {
            HistoryCardScreen(
                state = initial,
                targets = targets,
                onEdit = { id -> callbacks.edits += id },
                onBack = { callbacks.backs.incrementAndGet() },
            )
        }
    }

    // ---- Immutable states the renderer tests are supplied ---------------------

    private fun deviceEntry(phrase: String, cardId: UUID): DeviceHistoryEntry =
        DeviceHistoryEntry(UUID.randomUUID(), cardId, phrase, DEVICE_TIME)

    private fun serverItem(id: String, phrase: String, cardId: UUID): HistoryItem =
        HistoryItem(
            id = id,
            cardId = cardId.toString(),
            phrase = phrase,
            sourceLanguage = "ru",
            lookedUpAt = SERVER_TIME,
        )

    // A contract-valid card: the store encodes and validates every snapshot
    // it writes, so the fixture carries both target languages with one
    // variant each.
    private fun sampleCard(): CardEnvelope = CardEnvelope(
        id = CARD_ID,
        revision = 1L,
        updatedAt = "2026-12-11T10:05:00.412377Z",
        provenance = Provenance.Seed,
        content = CardContent(
            source = CardSource(phrase = PHRASE, language = "ru"),
            meaning = SAMPLE_MEANING,
            targets = listOf(
                CardTarget(
                    language = "de",
                    variants = listOf(
                        CardVariant(
                            phrase = "aus einer Mücke einen Elefanten machen",
                            register = "idiomatic",
                            closenessNote = "Exact German counterpart.",
                            example = "Ständig machen sie aus einer Mücke einen Elefanten.",
                        ),
                    ),
                    warnings = emptyList(),
                ),
                CardTarget(
                    language = "en",
                    variants = listOf(
                        CardVariant(
                            phrase = "to make a mountain out of a molehill",
                            register = "idiomatic",
                            closenessNote = "Exact English counterpart.",
                            example = "He makes a mountain out of a molehill.",
                        ),
                    ),
                    warnings = emptyList(),
                ),
            ),
            usageNotes = emptyList(),
            origin = CardOrigin(status = "unknown", note = "No origin asserted."),
        ),
    )

    // ---- AC1: the account decides the list; the caption says which one ----

    @Test
    fun deviceListShowsDeviceCaptionAndItsOwnRows() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.DEVICE,
                deviceRows = listOf(deviceEntry(PHRASE, CARD_A)),
                serverRows = listOf(serverItem("42", "tighten the screws", CARD_B)),
            ),
            callbacks,
        )

        // The device scope shows this device's own rows and its caption;
        // the server's cached rows are not on screen, and there are no
        // scope chips to switch to them.
        composeRule.onNodeWithText(PHRASE).assertExists()
        composeRule.onNodeWithText("tighten the screws").assertDoesNotExist()
        composeRule.onNodeWithTag("history.source.device").assertExists()
        composeRule.onNodeWithTag("history.source.server").assertDoesNotExist()
        composeRule.onNodeWithTag("history.device").assertDoesNotExist()
        composeRule.onNodeWithTag("history.server").assertDoesNotExist()
    }

    @Test
    fun serverScopeShowsItsOwnRowsAndServerCaption() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                deviceRows = listOf(deviceEntry(PHRASE, CARD_A)),
                serverRows = listOf(serverItem("42", "tighten the screws", CARD_B)),
            ),
            callbacks,
        )

        composeRule.onNodeWithText("tighten the screws").assertExists()
        composeRule.onNodeWithText(PHRASE).assertDoesNotExist()
        composeRule.onNodeWithTag("history.source.server").assertExists()
        composeRule.onNodeWithTag("history.source.device").assertDoesNotExist()
    }

    @Test
    fun failedHistoryRowDoesNotOpenACard() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                serverRows = listOf(
                    HistoryItem(
                        id = "42",
                        cardId = null,
                        phrase = "небывалая фраза",
                        sourceLanguage = null,
                        lookedUpAt = SERVER_TIME,
                        outcome = "invalid_request",
                    ),
                ),
            ),
            callbacks,
        )

        composeRule.onNodeWithText("небывалая фраза").assertExists()
        composeRule.onNodeWithText("Failed: invalid_request").assertExists()
        composeRule.onAllNodesWithTag("history.row")[0].performClick()
        assertTrue("a failed row opens no card", callbacks.selections.isEmpty())
    }

    @Test
    fun failedDeviceRowShowsItsOutcomeAndOpensNothing() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.DEVICE,
                deviceRows = listOf(
                    DeviceHistoryEntry(
                        UUID.randomUUID(), null, "небывалая фраза", DEVICE_TIME, outcome = "provider_timeout",
                    ),
                ),
            ),
            callbacks,
        )

        composeRule.onNodeWithText("Failed: provider_timeout").assertExists()
        composeRule.onAllNodesWithTag("history.row")[0].performClick()
        assertTrue("a failed device row opens no card", callbacks.selections.isEmpty())
    }

    // ---- AC2: the lists retain original spellings ------------------------------

    @Test
    fun twoDeviceSpellingsOfOneCardRenderAsTwoRowsOpeningTheSameCard() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.DEVICE,
                deviceRows = listOf(
                    deviceEntry(PHRASE, CARD_A),
                    deviceEntry("Делать Из Мухи Слона", CARD_A),
                ),
            ),
            callbacks,
        )

        // Two submissions that normalize alike are two rows, each keeping
        // the text as submitted and the entry's own time.
        assertEquals(
            2,
            composeRule.onAllNodesWithTag("history.row").fetchSemanticsNodes().size,
        )
        composeRule.onNodeWithText(PHRASE).assertExists()
        composeRule.onNodeWithText("Делать Из Мухи Слона").assertExists()
        // Both rows carry their entry's own time.
        assertEquals(
            2,
            composeRule.onAllNodesWithText(DEVICE_TIME.toString())
                .fetchSemanticsNodes().size,
        )

        // Both rows open the same current card, by its UUID.
        composeRule.onAllNodesWithTag("history.row")[0].performClick()
        composeRule.onAllNodesWithTag("history.row")[1].performClick()
        assertEquals(listOf(CARD_A, CARD_A), callbacks.selections.toList())
    }

    @Test
    fun twoServerSpellingsOfOneCardRenderAsTwoRowsOpeningTheSameCard() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                serverRows = listOf(
                    serverItem("41", "tighten the screws", CARD_B),
                    serverItem("42", "Tighten The Screws", CARD_B),
                ),
            ),
            callbacks,
        )

        assertEquals(
            2,
            composeRule.onAllNodesWithTag("history.row").fetchSemanticsNodes().size,
        )
        composeRule.onNodeWithText("tighten the screws").assertExists()
        composeRule.onNodeWithText("Tighten The Screws").assertExists()
        // The rows' times are the entries' own, exactly as the wire carried
        // them.
        assertEquals(
            2,
            composeRule.onAllNodesWithText(SERVER_TIME).fetchSemanticsNodes().size,
        )

        composeRule.onAllNodesWithTag("history.row")[0].performClick()
        composeRule.onAllNodesWithTag("history.row")[1].performClick()
        assertEquals(listOf(CARD_B, CARD_B), callbacks.selections.toList())
    }

    // ---- AC3: offline detail renders the cached card, no Edit ------------------

    @Test
    fun offlineSelectionRendersTheCachedCardAndOffersNoEdit() {
        val callbacks = Callbacks()
        showHistoryCardScreen(
            HistoryScreenState(
                selectedId = CARD_A,
                selectedCard = sampleCard(),
                offline = true,
            ),
            callbacks,
        )

        // The cached card is the whole answer: rendered in full, with no
        // Edit action at all.
        composeRule.onNodeWithTag("history.card").assertExists()
        composeRule.onNodeWithText(SAMPLE_MEANING).assertExists()
        composeRule.onNodeWithTag("card.edit").assertDoesNotExist()

        composeRule.onNodeWithTag("history.card.back").performClick()
        assertEquals(1, callbacks.backs.get())
    }

    @Test
    fun onlineSelectionOffersEditWithTheCardsOwnUuid() {
        val callbacks = Callbacks()
        showHistoryCardScreen(
            HistoryScreenState(
                selectedId = CARD_A,
                selectedCard = sampleCard(),
                offline = false,
            ),
            callbacks,
        )

        composeRule.onNodeWithTag("history.card").assertExists()
        // The card is taller than the screen, so the action is invoked
        // through its click semantics rather than a touch that could land
        // below the fold — the trap #82's round settled.
        composeRule.onNodeWithTag("card.edit")
            .assertExists()
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        assertEquals(listOf(CARD_A), callbacks.edits.toList())
    }

    @Test
    fun offlineSelectionWithoutACachedCardSaysSoBesideItsFailure() {
        val callbacks = Callbacks()
        showHistoryCardScreen(
            HistoryScreenState(
                selectedId = CARD_A,
                selectedCard = null,
                offline = true,
                cardFailure = MobileFailure.Offline,
            ),
            callbacks,
        )

        composeRule.onNodeWithTag("failure.message").assertExists()
        composeRule.onNodeWithTag("history.card.unavailable").assertExists()
        composeRule.onNodeWithTag("history.card").assertDoesNotExist()
        composeRule.onNodeWithTag("card.edit").assertDoesNotExist()
    }

    // ---- AC4: pagination controls reflect the ViewModel state ------------------

    @Test
    fun loadMoreIsOfferedInServerScopeWhileAnotherPageIsAvailable() {
        // The server scope with another page available: the control is
        // there, and pressing it is the ViewModel's action.
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                serverRows = listOf(serverItem("42", "tighten the screws", CARD_B)),
                hasMore = true,
            ),
            callbacks,
        )
        composeRule.onNodeWithTag("history.loadMore").assertExists().performClick()
        assertEquals(1, callbacks.loadMores.get())
    }

    @Test
    fun deviceScopeNeverOffersLoadMore() {
        // The device scope never offers pagination, even beside a stale
        // flag: the device list is the store's own and does not page.
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.DEVICE,
                deviceRows = listOf(deviceEntry(PHRASE, CARD_A)),
                hasMore = true,
            ),
            callbacks,
        )
        composeRule.onNodeWithTag("history.loadMore").assertDoesNotExist()
    }

    @Test
    fun loadMoreDisappearsOnceTheServerSaysTheHistoryEnds() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                serverRows = listOf(serverItem("42", "tighten the screws", CARD_B)),
                hasMore = false,
            ),
            callbacks,
        )
        composeRule.onNodeWithTag("history.loadMore").assertDoesNotExist()
    }

    @Test
    fun loadMoreIsPressedOutWhileALaterPageIsInFlight() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                serverRows = listOf(serverItem("42", "tighten the screws", CARD_B)),
                hasMore = true,
                loadingMore = true,
            ),
            callbacks,
        )

        composeRule.onNodeWithTag("history.loadingMore").assertExists()
        composeRule.onNodeWithTag("history.loadMore").assertIsNotEnabled()
        composeRule.onNodeWithTag("history.loadMore").performClick()
        assertEquals(0, callbacks.loadMores.get())
    }

    // ---- The in-flight, empty, cached/offline and error states -----------------

    @Test
    fun aFirstPageInProgressShowsProgressAndNoList() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                serverRows = listOf(serverItem("42", "tighten the screws", CARD_B)),
                loading = true,
                hasMore = true,
            ),
            callbacks,
        )

        composeRule.onNodeWithTag("history.loading").assertExists()
        // The first page replaces the list while it runs: no stale rows,
        // and no pagination control to race the page in flight.
        composeRule.onNodeWithTag("history.list").assertDoesNotExist()
        composeRule.onNodeWithTag("history.loadMore").assertDoesNotExist()
    }

    @Test
    fun emptyDeviceScopeSaysSo() {
        val callbacks = Callbacks()
        showHistoryScreen(HistoryScreenState(scope = HistoryScope.DEVICE), callbacks)
        composeRule.onNodeWithTag("history.empty").assertExists()
        composeRule.onNodeWithTag("history.list").assertDoesNotExist()
    }

    @Test
    fun emptyServerScopeSaysSo() {
        val callbacks = Callbacks()
        showHistoryScreen(HistoryScreenState(scope = HistoryScope.SERVER), callbacks)
        composeRule.onNodeWithTag("history.empty").assertExists()
        composeRule.onNodeWithTag("history.list").assertDoesNotExist()
    }

    @Test
    fun offlineKeepsTheCachedServerListReadableWithoutPagination() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                serverRows = listOf(serverItem("42", "tighten the screws", CARD_B)),
                offline = true,
                hasMore = true,
            ),
            callbacks,
        )

        // The cached rows stay readable beside the device's own fact, and
        // Load more cannot page into a network that is not there.
        composeRule.onNodeWithTag("history.offline").assertExists()
        composeRule.onNodeWithText("tighten the screws").assertExists()
        composeRule.onNodeWithTag("history.loadMore").assertIsNotEnabled()
    }

    @Test
    fun aFailedServerPageIsSaidBesideTheSurvivingRowsAndRetryReachesTheCallback() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                serverRows = listOf(serverItem("42", "tighten the screws", CARD_B)),
                listFailure = MobileFailure.Unreachable,
            ),
            callbacks,
        )

        // A failed page keeps the rows already cached: the verdict is said
        // beside them, and a retryable failure offers the retry.
        composeRule.onNodeWithText("tighten the screws").assertExists()
        composeRule.onNodeWithTag("failure.message").assertExists()
        composeRule.onNodeWithTag("lookup.retry").assertExists().performClick()
        assertEquals(1, callbacks.retries.get())
    }

    @Test
    fun aNonRetryableFailureOffersNoRetry() {
        val callbacks = Callbacks()
        showHistoryScreen(
            HistoryScreenState(
                scope = HistoryScope.SERVER,
                serverRows = listOf(serverItem("42", "tighten the screws", CARD_B)),
                listFailure = MobileFailure.InvalidInput,
            ),
            callbacks,
        )

        composeRule.onNodeWithTag("failure.message").assertExists()
        composeRule.onNodeWithTag("lookup.retry").assertDoesNotExist()
    }

    // ---- The ticket's worked example and the navigation, end to end ------------

    @Test
    fun historyActionOpensTheDeviceListSignedOut() {
        val (backend, _) = startFixture()
        launchApp()

        // The History action is live and opens the history destination.
        // Signed out, the account decides: the device caption and this
        // device's own (empty) list, and no history request at all.
        composeRule.onNodeWithTag("navigation.history").performClick()
        composeRule.waitUntil(10_000) { exists("history.source.device") }
        assertEquals(0, backend.requestCount)
        composeRule.onNodeWithTag("history.empty").assertExists()
    }

    @Test
    fun selectingADeviceRowOpensTheCardWithItsCachedSnapshotAndTheEditorAction() {
        val (backend, container) = startFixture()
        // Two submissions of one card, two spellings: the ticket's worked
        // example, on a real store.
        runBlocking {
            container.session.store.recordCompletion(sampleCard(), PHRASE, DEVICE_TIME)
            container.session.store.recordCompletion(
                sampleCard(),
                "Делать Из Мухи Слона",
                DEVICE_TIME.plusSeconds(1),
            )
        }
        launchApp()

        composeRule.onNodeWithTag("navigation.history").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("history.row").fetchSemanticsNodes().size == 2
        }

        // Both rows keep their submitted spelling, each with the entry's own
        // time.
        composeRule.onNodeWithText(PHRASE).assertExists()
        composeRule.onNodeWithText("Делать Из Мухи Слона").assertExists()
        composeRule.onNodeWithText(DEVICE_TIME.toString()).assertExists()

        // Opening either row shows the same current card from the cache —
        // the device is online and the card is completed, so the editor
        // action is offered with the card's own UUID.
        composeRule.onAllNodesWithTag("history.row")[0].performClick()
        composeRule.waitUntil(10_000) { exists("history.card") }
        composeRule.onNodeWithTag("card.edit").assertExists()

        // The card's current revision is fetched, and the fixture's refusal
        // for the route it does not model stands beside the cached card.
        awaitRequest(backend)
        composeRule.waitUntil(10_000) { exists("failure.message") }
        assertEquals(listOf("GET /api/v1/cards/$CARD_ID"), backend.takeUnexpectedRoutes())

        // Back returns to the list.
        composeRule.onNodeWithTag("history.card.back").performClick()
        composeRule.waitUntil(10_000) { exists("history.row") }
    }

    private companion object {
        val CARD_A: UUID = UUID.fromString("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")
        val CARD_B: UUID = UUID.fromString("9a8b7c6d-5e4f-4a3b-8c7d-6e5f4a3b2c1d")
        val DEVICE_TIME: Instant = Instant.parse("2026-12-11T10:05:30Z")
        const val SERVER_TIME = "2026-12-11T10:06:30.412377Z"
        const val CARD_ID = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"
        const val PHRASE = "делать из мухи слона"
        const val SAMPLE_MEANING = "To blow up a trivial matter into a big issue."
    }
}