package dev.phrasematch.android.lookup

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.LookupRequest
import dev.phrasematch.android.contract.WireJson
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.OkHttpPhraseMatchClient
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

// GH-129; the durable-job switch (#360): the lookup surface's JVM integration
// cases — the *actual* [LookupViewModel] over the *actual*
// [OkHttpPhraseMatchClient] (built the way the application builds it), against
// a controlled loopback MockWebServer, with the harness's counted [FakeStore],
// [FakeNetwork] and [PinnedClock] reused as the store and connectivity seams.
// No backend, no emulator, no clock the test waits on: every response the
// loopback server sends is one the test queued.
//
// What this file proves, with operation counts and visible outcomes:
// - a plain submission submits exactly one job and records exactly one
//   completion, and the completed card is what the screen shows;
// - supersession over the real transport: a second submission retires the
//   first call underneath it, and the superseded lookup — whose `complete` the
//   server keeps sending at the retired connection — writes no completion and
//   repaints nothing;
// - backend switching: replacing the backend cancels the old session's scope,
//   the in-flight lookup stops without writing, and the new session serves the
//   next submission against the new address without touching the old one again;
// - an interrupted stream reaches the screen as the retryable interrupted
//   verdict, having shown and then cleared its preview.

class LookupIntegrationTest {

    // ---- harness -------------------------------------------------------------

    /** The installation's device token the client presents, standing in for
     *  the Keystore store the application injects. */
    private val deviceToken = "b1af4d0c9e5a4f7081d6c3b5a7e9f012"

    private inner class Harness(val server: MockWebServer) {
        val endpoint: BackendEndpoint = BackendEndpoint.parse(server.url("/pm").toString())
        val client = OkHttpPhraseMatchClient(ClientConfiguration(endpoint)) { deviceToken }
        val store = FakeStore()
        val network = FakeNetwork(connected = true)
        val clock = PinnedClock(Instant.parse("2026-12-22T10:00:00Z"))
        val log = LogRecorder()

        val session: BackendSession = BackendSession(
            id = UUID.randomUUID(),
            endpoint = endpoint,
            client = client,
            store = store,
            scope = CoroutineScope(EmptyCoroutineContext + SupervisorJob() + Dispatchers.Default),
        )

        val viewModel = LookupViewModel(session, network, clock, log::record)

        fun close() {
            viewModel.close()
            session.scope.cancel()
        }
    }

    /** Run [body] against a [Harness] on the started [server], with Main and the
     *  test body itself on the same single-thread dispatcher: the view model's
     *  work interleaves with the test's polls on that one thread, so a screen
     *  state the test observes on it always has its log line already recorded,
     *  and every wait is a poll on real elapsed time, never a virtual clock. */
    private fun integrationTest(body: suspend (Harness) -> Unit) {
        val server = MockWebServer()
        server.start()
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            dispatcher.use {
                runBlocking(dispatcher) {
                    val harness = Harness(server)
                    try {
                        withTimeout(90.seconds) { body(harness) }
                    } finally {
                        harness.close()
                    }
                }
            }
        } finally {
            Dispatchers.resetMain()
            server.shutdown()
        }
    }

    /** Poll until [predicate] holds for the screen state, or fail naming the
     *  last state seen. */
    private suspend fun Harness.awaitState(
        what: String,
        timeout: Duration = 30.seconds,
        predicate: (LookupScreenState) -> Boolean,
    ): LookupScreenState {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (true) {
            val current = viewModel.state.value
            if (predicate(current)) return current
            if (System.nanoTime() >= deadline) {
                throw AssertionError("timed out after $timeout waiting for $what; last screen state: $current")
            }
            delay(10)
        }
    }

    // ---- responses -------------------------------------------------------------

    private fun streamFrames(name: String): List<String> =
        FixtureLoader.text(name)
            .lines()
            .filterNot { it.startsWith(":") }
            .joinToString("\n")
            .split("\n\n")
            .filter { it.isNotEmpty() }
            .map { "$it\n\n" }

    private fun streamBody(name: String): String = streamFrames(name).joinToString("")

    /** The 201 a new-key submit answers with: the mvp fixture's status
     *  document, of which the client uses the jobId alone. */
    private fun jobSubmitCreated(): MockResponse = MockResponse()
        .setResponseCode(201)
        .setHeader("Content-Type", "application/json")
        .setBody(FixtureLoader.text("mvp/job-submit.json"))

    private fun eventStream(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody(Buffer().writeUtf8(body))

    private fun trickling(body: String, bytes: Long, every: Duration): MockResponse =
        eventStream(body).throttleBody(bytes, every.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    private fun RecordedRequest.bodyText(): String = body.readUtf8()

    // ---- the plain path, counted ------------------------------------------------

    /** One submission: exactly one job submit carrying the phrase as submitted,
     *  one completion write, and the stream's own card visible as the result. */
    @Test
    fun oneSubmissionSubmitsOneJobAndRecordsOneCompletionWithTheDeliveredCardVisible() = integrationTest { harness ->
        val server = harness.server
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))

        val delivered = completeCard(wireEvents("stored.sse"))!!
        harness.viewModel.submit(submittedPhrase)

        val state = harness.awaitState("the delivered card on screen") {
            it.lookup is LookupState.Complete
        }
        assertEquals(LookupState.Complete(completeEvent(wireEvents("stored.sse"))!!), state.lookup)
        // The transport decodes the stream's own bytes, so the card is compared
        // by value: an equal card, not the fixture's object.
        assertEquals("the screen shows the stream's own card", delivered, (state.lookup as LookupState.Complete).result.card)
        assertEquals("the snapshot beside it is the delivered card", delivered, state.cachedCard)
        assertNull(state.failure)
        assertFalse(state.isRefreshing)
        assertEquals("complete", state.lookup.scenarioName)

        assertEquals("one submission is one job exchange", 2, server.requestCount)
        val submit = server.takeRequest(10, TimeUnit.SECONDS)!!
        assertEquals("POST", submit.method)
        assertEquals("/pm/api/v1/lookup-jobs", submit.requestUrl?.encodedPath)
        assertEquals("Bearer $deviceToken", submit.getHeader("Authorization"))
        assertEquals(
            String(WireJson.encodeLookup(LookupRequest(submittedPhrase))),
            submit.bodyText(),
        )
        val events = server.takeRequest(10, TimeUnit.SECONDS)!!
        assertEquals("GET", events.method)

        assertEquals("the completion is recorded exactly once", 1, harness.store.completions.size)
        val completion = harness.store.completions.single()
        assertEquals(submittedPhrase, completion.submittedPhrase)
        assertEquals(harness.clock.fixedAt, completion.completedAt)
        assertEquals(delivered, completion.card)
        assertEquals(1, harness.store.cacheWrites)
        assertEquals(1, harness.store.historyWrites)
        assertEquals(listOf("submitting", "complete"), harness.log.stateNames())
    }

    // ---- supersession -----------------------------------------------------------

    /** The ticket's own example, over the real transport: the second
     *  submission retires the first call, and the superseded lookup — whose
     *  `complete` the server keeps streaming at the retired connection for
     *  seconds afterwards — writes no completion, adds no history row, and
     *  repaints nothing: the screen ends on the newer request's card. */
    @Test
    fun aSupersededLookupCannotWriteItsCompletion() = integrationTest { harness ->
        val server = harness.server
        // The first lookup answers slowly enough to still be in flight when the
        // second is submitted: 32 bytes every 100 ms puts its `complete` many
        // seconds after its request, well after the supersession below.
        val slowBody = streamBody("mvp/job-generated.sse")
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(slowBody, 32, 100.milliseconds))
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))

        harness.viewModel.submit(submittedPhrase)
        harness.awaitState("the first lookup's preview on screen") { it.lookup is LookupState.Provisional }

        // The superseding submission: it retires the first request first.
        harness.viewModel.submit(replacementPhrase)

        val newer = harness.awaitState("the newer request's completion") {
            it.lookup is LookupState.Complete
        }
        val newerCard = completeCard(wireEvents("stored.sse"))!!
        assertEquals(newerCard, (newer.lookup as LookupState.Complete).result.card)
        assertEquals(4, server.requestCount)

        // The two job submits, in order, each carrying its phrase as submitted;
        // the events calls between them carry no body.
        val firstSubmit = server.takeRequest(10, TimeUnit.SECONDS)!!
        assertEquals("POST", firstSubmit.method)
        assertEquals(
            String(WireJson.encodeLookup(LookupRequest(submittedPhrase))),
            firstSubmit.bodyText(),
        )
        assertEquals("GET", server.takeRequest(10, TimeUnit.SECONDS)!!.method)
        val secondSubmit = server.takeRequest(10, TimeUnit.SECONDS)!!
        assertEquals("POST", secondSubmit.method)
        assertEquals(
            String(WireJson.encodeLookup(LookupRequest(replacementPhrase))),
            secondSubmit.bodyText(),
        )

        // Wait out the superseded stream's whole delivery — its `complete`
        // arrives about ten seconds after its request — then check that none
        // of it wrote or painted anything.
        delay((slowBody.toByteArray(Charsets.UTF_8).size / 32 * 100).milliseconds + 2.seconds)

        assertEquals("the superseded lookup wrote a completion of its own", 1, harness.store.completions.size)
        assertEquals(replacementPhrase, harness.store.completions.single().submittedPhrase)
        assertEquals("the superseded lookup wrote a history row", 1, harness.store.historyWrites)
        assertEquals(1, harness.store.cacheWrites)
        assertEquals(
            "the superseded lookup's late completion repainted the screen",
            listOf("submitting", "provisional", "submitting", "complete"),
            harness.log.stateNames(),
        )
        assertEquals(4, server.requestCount)
    }

    // ---- backend switching --------------------------------------------------------

    /** Replacing the backend cancels the old session's scope: the in-flight
     *  lookup over the old transport stops without writing, and the new session
     *  serves the next submission against the new address. The old backend sees
     *  its one job exchange and nothing else; the screen that ends on the new
     *  backend's card was written once. */
    @Test
    fun switchingBackendsStopsTheOldLookupAndTheNewBackendServesTheNextSubmission() = integrationTest { harness ->
        val oldServer = harness.server
        val slowBody = streamBody("mvp/job-generated.sse")
        oldServer.enqueue(jobSubmitCreated())
        oldServer.enqueue(trickling(slowBody, 32, 100.milliseconds))

        harness.viewModel.submit(submittedPhrase)
        harness.awaitState("the in-flight lookup's preview") { it.lookup is LookupState.Provisional }

        // The backend is replaced: the app cancels the session's scope, and the
        // view model's work — the stream's collection underneath — hangs off it.
        harness.session.scope.cancel()
        // Wait out the old stream's whole delivery — its `complete` arrives
        // many seconds after its request — so a lookup whose cancellation
        // failed would have written a completion by now.
        delay((slowBody.toByteArray(Charsets.UTF_8).size / 32 * 100).milliseconds + 2.seconds)

        assertEquals("the switched-away backend's lookup wrote a completion", 0, harness.store.completions.size)
        assertEquals(0, harness.store.historyWrites)
        assertEquals(0, harness.store.cacheWrites)
        assertEquals(2, oldServer.requestCount)
        assertEquals(
            "a dead session repainted the screen: ${harness.log.lines}",
            listOf("submitting", "provisional"),
            harness.log.stateNames(),
        )

        // The new backend: a fresh session and view model over a fresh address,
        // sharing this scope's store — exactly what replacing the backend does.
        val newServer = MockWebServer()
        newServer.start()
        try {
            val newEndpoint = BackendEndpoint.parse(newServer.url("/pm").toString())
            val newClient = OkHttpPhraseMatchClient(ClientConfiguration(newEndpoint)) { deviceToken }
            newServer.enqueue(jobSubmitCreated())
            newServer.enqueue(eventStream(streamBody("mvp/job-stored.sse")))
            val newSession = BackendSession(
                id = UUID.randomUUID(),
                endpoint = newEndpoint,
                client = newClient,
                store = harness.store,
                scope = CoroutineScope(EmptyCoroutineContext + SupervisorJob() + Dispatchers.Default),
            )
            val newViewModel = LookupViewModel(newSession, harness.network, harness.clock, harness.log::record)
            try {
                newViewModel.submit(submittedPhrase)

                val deadline = System.nanoTime() + 30.seconds.inWholeNanoseconds
                var state = newViewModel.state.value
                while (state.lookup !is LookupState.Complete) {
                    if (System.nanoTime() >= deadline) {
                        throw AssertionError("the new backend's lookup never completed; screen: $state")
                    }
                    delay(10)
                    state = newViewModel.state.value
                }
                val delivered = completeCard(wireEvents("stored.sse"))!!
                assertEquals(delivered, (state.lookup as LookupState.Complete).result.card)

                assertEquals(2, newServer.requestCount)
                assertEquals("the switch re-sent the lookup to the old backend", 2, oldServer.requestCount)
                assertEquals("only the new backend's lookup wrote a completion", 1, harness.store.completions.size)
                assertEquals(submittedPhrase, harness.store.completions.single().submittedPhrase)
            } finally {
                newViewModel.close()
                newSession.scope.cancel()
            }
        } finally {
            newServer.shutdown()
        }
    }

    // ---- interruption ---------------------------------------------------------------

    /** A stream that ends before its terminal event reaches the screen as the
     *  retryable interrupted verdict: the preview it showed is cleared, the
     *  failure is the one the typed client's EOF earns, and nothing wrote. */
    @Test
    fun anInterruptedStreamEndsAtTheRetryableInterruptedVerdict() = integrationTest { harness ->
        val server = harness.server
        val truncated = streamFrames("mvp/job-generated.sse")
            .filterNot { it.contains("event: progress") }
            .take(2)
            .joinToString("")
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(truncated))

        harness.viewModel.submit(submittedPhrase)
        harness.awaitState("the interrupted verdict on screen") { it.lookup is LookupState.Failed }

        val state = harness.viewModel.state.value
        val failure = (state.lookup as LookupState.Failed).failure
        assertSame("an EOF before the terminal event is not another verdict", MobileFailure.Interrupted, failure)
        assertTrue("the interrupted lookup must be explicitly retryable", failure.retryable)
        assertSame(MobileFailure.Interrupted, state.failure)
        assertFalse(state.isRefreshing)
        assertEquals(listOf("submitting", "provisional", "failed"), harness.log.stateNames())
        assertEquals(0, harness.store.completions.size)
        assertEquals(0, harness.store.historyWrites)
        assertEquals(2, server.requestCount)
    }
}