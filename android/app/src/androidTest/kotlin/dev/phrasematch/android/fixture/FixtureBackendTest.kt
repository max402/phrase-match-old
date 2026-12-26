package dev.phrasematch.android.fixture

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.PhraseMatchApplication
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.WireJson
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.OkHttpPhraseMatchClient
import dev.phrasematch.android.persistence.RoomCardStore
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-58 split (issue #130): the instrumentation fixture seam, exercised against
 * the real transport and the real database rather than against itself.
 *
 * The seam is three things — a gated loopback server, a test-owned container,
 * and a runner that makes that container the one a launched activity uses — and
 * every test here drives a real `OkHttpPhraseMatchClient` at a real socket and
 * reads the result out of a real Room file:
 *
 *  - AC1, "instrumentation uses real OkHttp and Room through the injected test
 *    container": [injectedContainerProvidesTheShippedClientAndStore] names the
 *    shipped classes and the application's own container property, and
 *    [fixtureLookupStreamsThroughTheRealClientIntoRoom] takes a card off the
 *    gated stream and gets it back out of Room, in the injected endpoint's
 *    scope, including the fixture's microsecond `updatedAt` — which survives
 *    only if the frames went out as the fixture's own bytes.
 *  - AC2, "preview and terminal can be released independently":
 *    [previewWaitsBehindItsOwnGateAfterTheTerminalGateIsOpen] holds the preview
 *    back across an already-open terminal gate, then releases the preview and
 *    lets the terminal frame follow, so neither stage can pass without its own
 *    release and neither can overtake the other, and
 *    [theNextExchangeIsGatedAgainAfterThePreviousOneReleasedBothGates] shows a
 *    second exchange queued behind that release starting gated too — the gates
 *    are the server's, and a queued exchange is stageable from scratch.
 *  - AC3, "teardown closes the HTTP server and DB handles":
 *    [teardownReleasesThePortAndTheDatabaseHandlesForTheNextTest] closes one
 *    test's world and then re-uses it — the same port binds again, the same
 *    database file opens again and still holds the card the closed container
 *    wrote — and [closingAnOlderContainerNeverEvictsTheNewerOne] and
 *    [aClosedContainerBuildsNoSessionOnItsReleasedDatabase] hold the teardown
 *    to what it owns: only the installed container publishes the application's
 *    own container back, and a closed container ends the settings collector it
 *    gave the container it built.
 *
 * Beyond the criteria: request counting and the refusal of an unmodelled route,
 * in both directions (claimed and unclaimed); a client that cancels and the
 * exchange it releases on the server; a disconnect that ends a real lookup as a
 * real interruption; controlled connectivity that leaves the session alone; and
 * two containers on two files seeing two different sets of rows.
 *
 * AC4 — "Release builds exclude the fixture server, runner and test
 * dependencies" — is a property of the build, not of a device: every class here
 * is in the `androidTest` source set and the runner is named by
 * `testInstrumentationRunner`, so it is verified by building and inspecting a
 * Release APK.
 *
 * Timing is wall-clock and polled, never virtual: gates are opened by the test
 * thread and the frames they release travel a real socket, so a wait is a
 * bounded poll and "nothing arrived" is a window that was watched the whole way
 * through rather than a timeout that was never given a chance.
 */
@RunWith(AndroidJUnit4::class)
class FixtureBackendTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** The instrumentation APK's own assets, where the build wires
     *  `contract/fixtures` verbatim — the same directory the JVM tests read as
     *  resources, and the only place this server takes its bytes from. */
    private val fixtures get() = instrumentation.context.assets

    private val backends = mutableListOf<FixtureBackend>()
    private val containers = mutableListOf<TestAppContainer>()
    private val databaseNames = mutableListOf<String>()
    private var databaseCounter = 0

    @After
    fun closeEverythingAndDeleteDatabases() {
        // Containers first: a test's database must be shut down before its file
        // goes. Then the servers, whose close is what reports an unclaimed
        // unexpected route — deliberately not swallowed, because that failure
        // is a test that asked the fixture for something it does not model.
        // It is rethrown only once everything else has been released.
        val closed = containers.map { runCatching { it.close() } } +
            backends.map { runCatching { it.close() } }
        containers.clear()
        backends.clear()
        databaseNames.forEach { name ->
            val path = instrumentation.targetContext.getDatabasePath(name)
            runCatching { path.delete() }
            runCatching { java.io.File(path.parentFile, "$name-wal").delete() }
            runCatching { java.io.File(path.parentFile, "$name-shm").delete() }
            runCatching { java.io.File(path.parentFile, "$name-journal").delete() }
        }
        databaseNames.clear()
        closed.forEach { it.getOrThrow() }
    }

    // ---- AC1: the shipped client and the shipped database ----------------------

    @Test
    fun injectedContainerProvidesTheShippedClientAndStore() {
        val backend = newBackend()
        val endpoint = endpointOf(backend)
        val container = newContainer(endpoint, initiallyOffline = true)

        val session = container.session
        assertEquals("the session must be the injected endpoint", endpoint, session.endpoint)
        assertTrue(
            "the client must be the shipped OkHttp client, was: ${session.client}",
            session.client is OkHttpPhraseMatchClient,
        )
        assertTrue(
            "the store must be the shipped Room store, was: ${session.store}",
            session.store is RoomCardStore,
        )

        // The application a launched activity would read is this container, not
        // the one the app built at startup: that is the seam the runner installs,
        // and without it a launched activity would drive another backend.
        val application = instrumentation.targetContext.applicationContext as PhraseMatchApplication
        assertSame(container.appContainer, application.container)

        assertTrue(container.isOffline)
        assertEquals("constructing a container must not ask the backend for anything", 0, backend.requestCount)
    }

    @Test
    fun fixtureLookupStreamsThroughTheRealClientIntoRoom() {
        runBlocking {
            val backend = newBackend()
            val endpoint = endpointOf(backend)
            val container = newContainer(endpoint)
            backend.enqueueFixture(GENERATED_FIXTURE)

            val run = LookupRun()
            val collector = run.collectOn(this, container.session.client.lookup(SOURCE_PHRASE))
            try {
                await("the accepted event") { run.events.isNotEmpty() }
                assertEquals("one lookup is one job exchange: a submit and an events call", 2, backend.requestCount)
                assertEquals(listOf("accepted"), run.events.stageNames())

                backend.releasePreview()
                await("the preview event") { run.events.size >= 2 }
                assertEquals(listOf("accepted", "preview"), run.events.stageNames())
                staysQuiet(run, 2, "releasing the preview must not release the terminal frame")

                backend.releaseTerminal()
                await("the complete event") { run.events.size >= 3 }
                await("the stream to end") { run.finished.get() }
            } finally {
                collector.cancel()
            }

            assertEquals("exactly one terminal event, and nothing after it", 3, run.events.size)
            assertNull("the exchange must have ended cleanly, got: ${run.outcome.get()}", run.outcome.get())
            val delivered = (run.events[2] as LookupEvent.Complete).result.card

            // The asset decoded here is the same file the server read, so
            // equality proves the fixture was served; the microsecond fraction
            // proves it was served *as its own bytes* — a codec round trip
            // would have shortened `2026-12-11T10:05:00.412377Z` to
            // milliseconds.
            val fixtureCard = fixtureCard()
            assertEquals(fixtureCard, delivered)
            assertEquals(
                "the served text must keep the fixture's microsecond fraction, was: ${delivered.updatedAt}",
                6,
                delivered.updatedAt.substringAfter('.', "").substringBefore('Z').length,
            )

            // And it lands in the real Room file, in the injected endpoint's
            // own scope, through the same session's store.
            val store = container.session.store
            val completedAt = Instant.parse("2026-12-11T10:05:01Z")
            store.recordCompletion(delivered, SOURCE_PHRASE, completedAt)

            assertEquals(delivered, store.card(UUID.fromString(delivered.id)))
            assertEquals(delivered, store.card(SOURCE_PHRASE))
            assertEquals(listOf(SOURCE_PHRASE), store.deviceHistory().first().map { it.phrase })
            assertEquals("a cache write asks the backend for nothing", 2, backend.requestCount)
        }
    }

    // ---- AC2: two gates, released separately ------------------------------------

    @Test
    fun previewWaitsBehindItsOwnGateAfterTheTerminalGateIsOpen() {
        runBlocking {
            val backend = newBackend()
            val endpoint = endpointOf(backend)
            val container = newContainer(endpoint)
            backend.enqueueFixture(GENERATED_FIXTURE)

            val run = LookupRun()
            val collector = run.collectOn(this, container.session.client.lookup(SOURCE_PHRASE))
            try {
                await("the accepted event, with both gates shut") { run.events.isNotEmpty() }
                staysQuiet(run, 1, "neither gated stage may arrive before its release")

                // Open the terminal gate first. It cannot pull a preview
                // through: the preview frame waits behind *its* gate. And it
                // cannot go out ahead of the preview either, because frames
                // leave in order — so releasing it changes nothing the client
                // can see.
                backend.releaseTerminal()
                staysQuiet(
                    run,
                    1,
                    "an open terminal gate must not deliver the preview, and must not overtake it",
                )

                backend.releasePreview()
                await("the preview and then the complete frame") { run.events.size >= 3 }
                assertEquals(listOf("accepted", "preview", "complete"), run.events.stageNames())
                await("the stream to end") { run.finished.get() || run.outcome.get() != null }
                assertNull("the exchange must have ended cleanly, got: ${run.outcome.get()}", run.outcome.get())
            } finally {
                collector.cancel()
            }
        }
    }

    /** The gates belong to the server and [FixtureBackend.enqueueFixture]
     *  re-arms them, which is what makes the exchange queued *after* a fully
     *  released one gated again: the enqueue contract is one staged exchange at
     *  a time, and this is that contract held to the server's behaviour. */
    @Test
    fun theNextExchangeIsGatedAgainAfterThePreviousOneReleasedBothGates() {
        runBlocking {
            val backend = newBackend()
            val endpoint = endpointOf(backend)
            val container = newContainer(endpoint)

            backend.enqueueFixture(GENERATED_FIXTURE)
            val first = LookupRun()
            val firstCollector = first.collectOn(this, container.session.client.lookup(SOURCE_PHRASE))
            try {
                await("the first accepted event") { first.events.isNotEmpty() }
                backend.releasePreview()
                backend.releaseTerminal()
                await("the first stream to end") { first.finished.get() }
                assertEquals(listOf("accepted", "preview", "complete"), first.events.stageNames())
            } finally {
                firstCollector.cancel()
            }

            // Both gates are open from that exchange, and only now is the next
            // fixture queued — after the exchange it followed had ended, as the
            // enqueue contract asks — so this exchange starts gated.
            backend.enqueueFixture(GENERATED_FIXTURE)
            val second = LookupRun()
            val secondCollector = second.collectOn(this, container.session.client.lookup(SOURCE_PHRASE))
            try {
                await("the second accepted event, with the gates re-armed") { second.events.isNotEmpty() }
                staysQuiet(
                    second,
                    1,
                    "a stage released for the previous exchange must not deliver this exchange's preview",
                )

                backend.releasePreview()
                await("the second preview") { second.events.size >= 2 }
                staysQuiet(second, 2, "the terminal frame keeps its own gate to its own release")

                backend.releaseTerminal()
                await("the second stream to end") { second.finished.get() }
                assertNull("neither exchange was broken: ${second.outcome.get()}", second.outcome.get())
                assertEquals(listOf("accepted", "preview", "complete"), second.events.stageNames())
                assertEquals("one job exchange per lookup", 4, backend.requestCount)
            } finally {
                secondCollector.cancel()
            }
        }
    }

    // ---- the harness exercised: a controlled disconnection ----------------------

    @Test
    fun disconnectBeforeTheTerminalEventEndsTheLookupAsAnInterruption() {
        runBlocking {
            val backend = newBackend()
            val endpoint = endpointOf(backend)
            val container = newContainer(endpoint)
            backend.enqueueFixture(GENERATED_FIXTURE)

            val run = LookupRun()
            val collector = run.collectOn(this, container.session.client.lookup(SOURCE_PHRASE))
            try {
                await("the accepted event") { run.events.isNotEmpty() }
                backend.releasePreview()
                await("the preview event") { run.events.size >= 2 }

                backend.disconnect()

                await("the lookup to end with a failure") { run.outcome.get() != null }
                val failure = run.outcome.get()
                assertTrue(
                    "a cut connection must be an interruption of the real exchange, got: $failure",
                    failure is ClientFailure.Interrupted || failure is ClientFailure.Disconnected,
                )
                assertFalse(
                    "the terminal frame never went out, so the lookup cannot claim one: ${run.events.stageNames()}",
                    run.events.any { it is LookupEvent.Complete },
                )
                assertEquals(2, backend.requestCount)
            } finally {
                collector.cancel()
            }

            // A disconnect is the connection dropping, not the backend dying:
            // the same server takes the next lookup.
            backend.enqueueFixture(GENERATED_FIXTURE)
            backend.releasePreview()
            backend.releaseTerminal()
            val again = LookupRun()
            val second = again.collectOn(this, container.session.client.lookup(SOURCE_PHRASE))
            try {
                await("the next lookup to be served") { again.events.isNotEmpty() }
                assertEquals("the server took the retry as a new job exchange", 4, backend.requestCount)
            } finally {
                second.cancel()
            }
        }
    }

    @Test
    fun aClientThatGoesAwayReleasesItsExchangeOnTheFixture() {
        runBlocking {
            val backend = newBackend()
            val endpoint = endpointOf(backend)
            val container = newContainer(endpoint)
            backend.enqueueFixture(GENERATED_FIXTURE)

            val run = LookupRun()
            val collector = run.collectOn(this, container.session.client.lookup(SOURCE_PHRASE))
            await("the accepted event") { run.events.isNotEmpty() }
            assertEquals("the exchange is live while its stream is parked", 1, backend.liveExchanges)

            collector.cancel()
            collector.join()

            assertTrue("a cancelled collector is cancellation, not a failure", run.cancelled.get())
            assertNull(run.outcome.get())
            assertFalse(run.events.any { it is LookupEvent.Complete })
            await("the fixture to notice the client has gone") { backend.liveExchanges == 0 }

            // Nothing is wedged: the same server serves the next lookup to its
            // terminal event, on its own request thread.
            backend.enqueueFixture(GENERATED_FIXTURE)
            backend.releasePreview()
            backend.releaseTerminal()
            val again = LookupRun()
            val second = again.collectOn(this, container.session.client.lookup(SOURCE_PHRASE))
            try {
                await("the second stream to complete") { again.finished.get() || again.outcome.get() != null }
                assertNull("the next exchange must not inherit the last one's break: ${again.outcome.get()}", again.outcome.get())
                assertEquals(listOf("accepted", "preview", "complete"), again.events.stageNames())
                assertEquals(4, backend.requestCount)
                assertEquals("the queued fixture was served, not left queued", 0, backend.pendingFixtures)
            } finally {
                second.cancel()
            }
        }
    }

    // ---- AC3: teardown, and the next test using the same world ------------------

    @Test
    fun teardownReleasesThePortAndTheDatabaseHandlesForTheNextTest() {
        // Read before anything this test installs: the container the app built
        // itself, which is what a closed container hands the app back to.
        val application = instrumentation.targetContext.applicationContext as PhraseMatchApplication
        val production = application.container
        val databaseName = nextDatabaseName()
        val firstBackend = newBackend()
        val url = firstBackend.start()
        val endpoint = BackendEndpoint.parse(url.toString())

        val writer = TestAppContainer(databaseName, endpoint, initiallyOffline = false).also { containers += it }
        runBlocking { writer.session.store.upsert(fixtureCard()) }
        assertTrue("writing through the store must really open the database", writer.database.isOpen)

        // A queued fixture nobody asked for is a producer with no consumer:
        // teardown drops it rather than carrying it into the next test.
        firstBackend.enqueueFixture(GENERATED_FIXTURE)
        assertEquals(1, firstBackend.pendingFixtures)

        writer.close()
        assertFalse("teardown must release the Room handles", writer.database.isOpen)
        firstBackend.close()
        assertEquals("teardown must drop queued fixtures", 0, firstBackend.pendingFixtures)
        assertEquals("teardown must leave no exchange behind", 0, firstBackend.liveExchanges)

        // The port is free: the next test can start in exactly this mode.
        assertTrue(
            "the closed listener must refuse connections on port ${url.port}",
            connectionRefusedAt(url.port),
        )
        val reborn = newBackend(port = url.port)
        val reboundEndpoint = BackendEndpoint.parse(reborn.start().toString())
        assertEquals("a released port binds again", url.port, reboundEndpoint.baseUrl.port)

        // And so is the file: a fresh container on the same name reopens it,
        // offline, and finds what the closed one wrote.
        val reader = TestAppContainer(databaseName, reboundEndpoint, initiallyOffline = true).also { containers += it }
        assertTrue(reader.isOffline)
        assertSame("the reopened container is the one a launch now gets", reader.appContainer, application.container)
        runBlocking {
            assertEquals(
                "the card must survive a close and a reopen, unchanged",
                fixtureCard(),
                reader.session.store.card(UUID.fromString(fixtureCard().id)),
            )
        }
        reader.close() // the installed container, so this is what hands the app back its own
        writer.close() // the older one, already closed: idempotent, and it publishes nothing
        assertSame(
            "an older closed container must not take back what the newer one restored",
            production,
            application.container,
        )
    }

    @Test
    fun closeDropsQueuedFixturesNobodyAskedFor() {
        val backend = newBackend()
        backend.start()
        backend.enqueueFixture(GENERATED_FIXTURE)
        backend.enqueueFixture(GENERATED_FIXTURE)
        assertEquals(2, backend.pendingFixtures)

        backend.close()

        assertEquals(0, backend.pendingFixtures)
        assertEquals("a server nobody asked anything of served nothing", 0, backend.requestCount)
        assertEquals(0, backend.liveExchanges)
    }

    // ---- who owns the application, and what a closed container owns -------------

    /** The seam hands the application back its own container only when the
     *  container closing *is* the one the seam holds: an older container —
     *  closed once already, and [TestAppContainer.close] may be called again —
     *  must leave a newer container's session in place, or an activity launched
     *  after it would drive the production backend with nothing to say so. */
    @Test
    fun closingAnOlderContainerNeverEvictsTheNewerOne() {
        val application = instrumentation.targetContext.applicationContext as PhraseMatchApplication
        val production = application.container
        val databaseName = nextDatabaseName()
        val endpoint = BackendEndpoint.parse("http://127.0.0.1:8080")

        val older = TestAppContainer(databaseName, endpoint, initiallyOffline = false).also { containers += it }
        older.close()
        assertSame("closing the installed container hands the app back its own", production, application.container)

        // The same file, reopened by a newer container: this is the container a
        // launch is for now, and the older one is only a closed handle.
        val newer = TestAppContainer(databaseName, endpoint, initiallyOffline = false).also { containers += it }
        assertSame("the newer container is the installed one", newer.appContainer, application.container)

        older.close()
        assertSame(
            "closing an older container must not evict the installed one",
            newer.appContainer,
            application.container,
        )
        older.close() // documented as idempotent, and still nothing to publish
        assertSame(
            "and not on a further close either, while the newer container is open",
            newer.appContainer,
            application.container,
        )

        newer.close()
        assertSame(
            "only the container the seam holds restores what the app built",
            production,
            application.container,
        )
    }

    /** [TestAppContainer.close] ends the scope it gave the container it built,
     *  not just the current session's: a collector left alive behind a closed
     *  container rebuilds a session — and a store over the database close just
     *  released — the moment a view model that outlived the test saves another
     *  endpoint. */
    @Test
    fun aClosedContainerBuildsNoSessionOnItsReleasedDatabase() {
        val backend = newBackend()
        val container = newContainer(endpointOf(backend), initiallyOffline = false)
        val session = container.session

        container.close()
        assertFalse("teardown must release the Room handles", container.database.isOpen)

        val saved = runBlocking { container.appContainer.apply(AppSettings(LATER_ENDPOINT)) }

        assertTrue("the save itself must have gone through, got: $saved", saved.isSuccess)
        assertSame(
            "a closed container builds no new session over its closed database",
            session,
            container.session,
        )
        assertEquals(
            "and the session it kept is still the injected endpoint's",
            session.endpoint.backendKey,
            container.session.endpoint.backendKey,
        )
        assertFalse("nothing reopened the released database", container.database.isOpen)
    }

    // ---- request counting and unmodelled routes ---------------------------------

    @Test
    fun aRouteTheFixtureDoesNotModelIsCountedRecordedAndRefused() {
        runBlocking {
            val backend = newBackend()
            val endpoint = endpointOf(backend)
            val container = newContainer(endpoint)

            var refusal: Exception? = null
            try {
                container.session.client.history(10)
            } catch (expected: Exception) {
                refusal = expected
            }

            assertTrue("expected the contract's own typed failure, got: $refusal", refusal is ClientFailure.Http)
            val http = refusal as ClientFailure.Http
            assertEquals(404, http.status)
            assertEquals("not_found", http.error?.code)
            assertEquals("a refused request is still a request", 1, backend.requestCount)
            assertEquals(listOf("GET /api/v1/history"), backend.unexpectedRoutes)

            // Claiming it is the test saying "that refusal was the point", and
            // teardown then has nothing to report.
            assertEquals(listOf("GET /api/v1/history"), backend.takeUnexpectedRoutes())
            assertTrue(backend.unexpectedRoutes.isEmpty())
            backend.close()
        }
    }

    @Test
    fun anUnclaimedUnmodelledRouteFailsTheTeardownThatSawIt() {
        runBlocking {
            val backend = newBackend()
            val endpoint = endpointOf(backend)
            val container = newContainer(endpoint)
            try {
                try {
                    container.session.client.history(10)
                } catch (refused: Exception) {
                    // The refusal is expected; the route is left unclaimed.
                }

                var reported: IllegalStateException? = null
                try {
                    backend.close()
                } catch (violation: IllegalStateException) {
                    reported = violation
                }
                assertNotNull("teardown must fail a test that asked for an unmodelled route", reported)
                assertTrue(
                    "and it must name the route: ${reported?.message}",
                    reported?.message?.contains("GET /api/v1/history") == true,
                )
                assertEquals("reporting clears it, so teardown does not fail twice", emptyList<String>(), backend.unexpectedRoutes)
            } finally {
                container.close()
            }
        }
    }

    // ---- controlled connectivity, and one file per container --------------------

    @Test
    fun offlineStatusIsControlledWithoutTouchingTheSession() {
        val backend = newBackend()
        val endpoint = endpointOf(backend)
        val container = newContainer(endpoint, initiallyOffline = true)
        val session = container.session

        assertTrue(container.isOffline)
        assertFalse(container.appContainer.networkMonitor.connected.value)

        container.setOffline(false)
        assertFalse(container.isOffline)
        assertTrue(container.appContainer.networkMonitor.connected.value)
        assertSame("connectivity is not a backend change: the session survives it", session, container.session)

        container.setOffline(true)
        assertTrue(container.isOffline)
        assertSame(session, container.session)
        assertEquals("reporting a state starts no request", 0, backend.requestCount)
    }

    @Test
    fun containersOnDifferentDatabaseNamesSeeDifferentRows() {
        // No server is needed: this test never asks the backend anything, it
        // only needs two containers on two files under one endpoint.
        val endpoint = BackendEndpoint.parse("http://127.0.0.1:8080")
        val card = fixtureCard()
        val cardId = UUID.fromString(card.id)

        val first = TestAppContainer(nextDatabaseName(), endpoint, initiallyOffline = false).also { containers += it }
        runBlocking { first.session.store.upsert(card) }

        val second = TestAppContainer(nextDatabaseName(), endpoint, initiallyOffline = false).also { containers += it }
        runBlocking {
            assertNull("a new file holds nothing", second.session.store.card(cardId))
            assertEquals(emptyList<Any>(), second.session.store.deviceHistory().first())
            assertEquals("the other file still holds its own card", card, first.session.store.card(cardId))
        }
    }

    // ---- the harness -------------------------------------------------------------

    private fun newBackend(port: Int = 0): FixtureBackend =
        FixtureBackend(fixtures, port).also { backends += it }

    private fun newContainer(endpoint: BackendEndpoint, initiallyOffline: Boolean = false): TestAppContainer =
        TestAppContainer(nextDatabaseName(), endpoint, initiallyOffline).also { containers += it }

    private fun nextDatabaseName(): String {
        databaseCounter += 1
        return "fixture-harness-$databaseCounter-${System.nanoTime()}.db".also { databaseNames += it }
    }

    /** Start a fixture server and parse its endpoint the way the app parses
     *  anything a user types. */
    private fun endpointOf(backend: FixtureBackend): BackendEndpoint =
        BackendEndpoint.parse(backend.start().toString())

    private fun fixtureCard(): CardEnvelope {
        val text = fixtures.open(GENERATED_FIXTURE).use { it.readBytes().toString(Charsets.UTF_8) }
        val event = WireJson.decodeEvent("complete", completeDataOf(text))
        return (event as? LookupEvent.Complete)?.result?.card
            ?: throw AssertionError("the fixture carries no complete event")
    }

    private fun completeDataOf(sse: String): String {
        var followingComplete = false
        for (raw in sse.lineSequence()) {
            val line = raw.trimEnd()
            if (line == "event: complete") {
                followingComplete = true
            } else if (followingComplete && line.startsWith("data: ")) {
                return line.substring("data: ".length)
            }
        }
        throw AssertionError("the fixture carries no complete frame")
    }

    private fun connectionRefusedAt(port: Int): Boolean =
        try {
            Socket().use { it.connect(InetSocketAddress(LOOPBACK_HOST, port), CONNECT_TIMEOUT_MILLIS) }
            false
        } catch (refused: ConnectException) {
            true
        }

    /** Poll [probe] until it is true, failing the test if it never is.
     *
     *  Wall-clock, because the thing being waited for is a byte arriving over a
     *  socket: virtual time would report "timed out" for a frame that was on
     *  its way, which is a pass for the wrong reason. */
    private fun await(description: String, timeoutMillis: Long = WAIT_TIMEOUT_MILLIS, probe: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (probe()) return
            Thread.sleep(POLL_MILLIS)
        }
        fail("timed out after $timeoutMillis ms waiting for $description")
    }

    /** Watch [probe] stay false for [QUIET_WINDOW_MILLIS]: an assertion that
     *  nothing arrived, checked the whole way rather than only at the end. */
    private fun staysQuiet(run: LookupRun, eventCount: Int, why: String) {
        val deadline = System.currentTimeMillis() + QUIET_WINDOW_MILLIS
        while (System.currentTimeMillis() < deadline) {
            assertTrue(
                "$why — the stream held ${run.events.stageNames()}",
                run.events.size <= eventCount,
            )
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun List<LookupEvent>.stageNames(): List<String> = map { event ->
        when (event) {
            is LookupEvent.Accepted -> "accepted"
            is LookupEvent.Preview -> "preview"
            is LookupEvent.Complete -> "complete"
            is LookupEvent.LookupError -> "lookup_error"
        }
    }

    /** One lookup under way, collected on its own thread so the test can watch
     *  the stages arrive instead of waiting for the exchange to finish.
     *
     *  Cancellation is recorded and rethrown rather than swallowed as a
     *  failure: a collector that went away is not an outcome of the exchange. */
    private class LookupRun {

        val events = CopyOnWriteArrayList<LookupEvent>()
        val outcome = AtomicReference<Throwable?>(null)
        val finished = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)

        fun collectOn(scope: CoroutineScope, flow: Flow<LookupEvent>): Job =
            scope.launch(Dispatchers.Default) {
                try {
                    flow.collect { event -> events.add(event) }
                    finished.set(true)
                } catch (wentAway: CancellationException) {
                    cancelled.set(true)
                    throw wentAway
                } catch (failure: Throwable) {
                    outcome.set(failure)
                }
            }
    }

    private companion object {
        const val GENERATED_FIXTURE = "mvp/job-generated.sse"
        const val SOURCE_PHRASE = "делать из мухи слона"
        const val LOOPBACK_HOST = "127.0.0.1"

        /** A second loopback backend, another one's key: enough to ask a closed
         *  container for a session it no longer owns. */
        const val LATER_ENDPOINT = "http://127.0.0.1:8081"

        const val WAIT_TIMEOUT_MILLIS = 20_000L
        const val POLL_MILLIS = 25L

        /** How long a stage must stay unseen before "it did not arrive" means
         *  something: long enough for a frame that was released to have crossed
         *  the loopback and been decoded. */
        const val QUIET_WINDOW_MILLIS = 1_500L
        const val CONNECT_TIMEOUT_MILLIS = 500
    }
}
