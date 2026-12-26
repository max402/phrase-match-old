package dev.phrasematch.android.persistence

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.MainActivity
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.fixture.FixtureBackend
import dev.phrasematch.android.fixture.TestAppContainer
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-88: the offline persistence integration case (issue #88).
 *
 * One completed lookup lands in the device's own file-backed database, the
 * dependencies are closed, and the same database file is reopened offline:
 * everything the completed lookup kept — the device-history row with the
 * submitted phrase verbatim and the card snapshot with both expected final
 * variants — is still there, and the reopened app answers a resubmission from
 * the file with no new request. The named smoke in the lookup suite proves
 * this through the history screen; this suite proves the persistence itself
 * (the store's own rows and snapshot, read from the reopened container) and
 * that an offline resubmission is served from the same file with
 * [FixtureBackend.requestCount] unchanged (AC3).
 *
 * Acceptance criteria:
 * - the reopened container reads the completed lookup from the same file;
 * - the offline resubmission shows the device's own copy and sends nothing.
 */
@RunWith(AndroidJUnit4::class)
class OfflineRestartTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private val backends = mutableListOf<FixtureBackend>()
    private val containers = mutableListOf<TestAppContainer>()
    private val scenarios = mutableListOf<Closeable>()
    private var databaseName: String = ""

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
        if (databaseName.isNotEmpty()) {
            runCatching { instrumentation.targetContext.getDatabasePath(databaseName).delete() }
            databaseName = ""
        }
        closed.filter { it.isFailure }.forEach { throw it.exceptionOrNull()!! }
    }

    @Test
    fun theSameFileBackedDatabaseSurvivesARestartWithZeroNewRequests() {
        // ---- The completed lookup, online --------------------------------------

        val fixture = FixtureBackend(instrumentation.context.assets)
        val endpoint = fixture.start()
        backends += fixture
        databaseName = "offline-restart-test-${UUID.randomUUID()}"
        val container = TestAppContainer(
            databaseName = databaseName,
            endpoint = BackendEndpoint.parse(endpoint.toString()),
            initiallyOffline = false,
        )
        containers += container
        fixture.enqueueFixture("mvp/job-stored.sse")

        val main = ActivityScenario.launch(MainActivity::class.java)
        scenarios += main
        composeRule.waitUntil(10_000) { exists("lookup.input") }

        composeRule.onNodeWithTag("lookup.input").performTextInput(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        composeRule.waitUntil(10_000) { fixture.requestCount >= 2 }
        // The stored fixture carries no preview at all: releasing the terminal
        // gate is the whole exchange.
        fixture.releaseTerminal()
        composeRule.waitUntil(10_000) { exists("lookup.complete") }
        assertEquals(2, fixture.requestCount)

        // The completion's own write, landed: it and the card snapshot are
        // what the reopened container must still hold.
        composeRule.waitUntil(10_000) { deviceHistory(container).size == 1 }

        // ---- Close the dependencies; reopen the same file offline ---------------

        runCatching { main.close() }
        scenarios.clear()
        runCatching { container.close() }
        containers.clear()

        val reopened = TestAppContainer(
            databaseName = databaseName,
            endpoint = BackendEndpoint.parse(endpoint.toString()),
            initiallyOffline = true,
        )
        containers += reopened
        assertTrue("the reopened device does not report offline", reopened.isOffline)

        // The file-backed database still holds exactly what the completed
        // lookup kept: one history row with the submitted phrase verbatim,
        // pointing at the card, and the card snapshot at its own revision
        // with both expected final variants.
        val rows = runBlocking { reopened.session.store.deviceHistory().first() }
        assertEquals(1, rows.size)
        assertEquals(PHRASE, rows.single().phrase)
        assertEquals(CARD_ID, rows.single().cardId.toString())

        val card = runBlocking { reopened.session.store.card(UUID.fromString(CARD_ID)) }
        assertNotNull("the reopened store lost the card snapshot", card)
        assertEquals(1L, requireNotNull(card).revision)
        assertEquals(PHRASE, card!!.content.source.phrase)
        val variants = card.content.targets.flatMap { target -> target.variants.map { it.phrase } }
        assertTrue(
            "the reopened snapshot lost the German variant: $variants",
            variants.any { it.contains(GERMAN_VARIANT) },
        )
        assertTrue(
            "the reopened snapshot lost the English variant: $variants",
            variants.any { it.contains(ENGLISH_VARIANT) },
        )

        // ---- The reopened app answers a resubmission from the file -------------

        val second = ActivityScenario.launch(MainActivity::class.java)
        scenarios += second
        composeRule.waitUntil(10_000) { exists("lookup.input") }

        composeRule.onNodeWithTag("lookup.input").performTextInput(PHRASE)
        composeRule.onNodeWithTag("lookup.submit").performClick()
        // Only the offline resubmission produces these two together: the
        // device's own copy, labelled as such, beside the offline verdict.
        composeRule.waitUntil(10_000) { exists("lookup.cached") && exists("failure.message") }
        composeRule.onNodeWithTag("card.meaning").assertTextContains(MEANING)

        // The device answered itself: nothing left the device.
        assertEquals(2, fixture.requestCount)
    }

    // ---- Helpers -----------------------------------------------------------------

    private fun exists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun deviceHistory(container: TestAppContainer): List<String> = runBlocking {
        container.session.store.deviceHistory().first().map { entry -> entry.phrase }
    }

    private companion object {
        const val PHRASE = "делать из мухи слона"
        const val CARD_ID = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"
        const val MEANING =
            "To blow up a trivial matter into a big issue: treating a small problem as if it were huge."
        const val GERMAN_VARIANT = "aus einer Mücke einen Elefanten machen"
        const val ENGLISH_VARIANT = "to make a mountain out of a molehill"
    }
}