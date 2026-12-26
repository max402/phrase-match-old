package dev.phrasematch.android.network

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.LookupRequest
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.contract.WireJson
import dev.phrasematch.android.lookup.FailureMapper
import dev.phrasematch.android.lookup.MobileFailure
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// GH-58/3 (#77); the durable-job switch (#360): the Android client's cancellable
// job lookup — POST /api/v1/lookup-jobs then GET …/{jobId}/events — and the
// JSON half it delegates, against MockWebServer.
//
// Each acceptance criterion is proved with exact call counts and recorded
// request bytes:
// - AC2 (#360) a default-constructed client submits to api/v1/lookup-jobs with
//   a Bearer token: defaultClientSubmitsToLookupJobs.
// - AC1 one collection submits exactly one job and streams its events, and an
//   uncollected Flow sends nothing:
//   collectOneLookupSubmitsOneJobThenStreamsItsEvents,
//   anUncollectedLookupSendsNothingAndEveryCollectionSubmitsOneJob.
// - AC2 consumer cancellation reaches the underlying Call:
//   aCollectorGoingAwayCancelsTheCallAndEndsTheLookupQuietly,
//   abandoningTheCollectorMidStreamCancelsTheCallUnderneath,
//   cancellingTheCollectorCancelsTheEventsCall.
// - AC3 the first valid terminal result completes the Flow without waiting for
//   EOF: theFirstTerminalEventEndsTheFlowWhileTheServerStillHasBytesToSend.
// - AC4 a stalled body expires under the configured lookup deadline, which is
//   one budget for the whole job exchange that a trickling stream cannot
//   outrun: aTricklingStreamExpiresUnderTheLookupDeadline,
//   aBodyThatGoesSilentExpiresUnderTheLookupDeadline,
//   aResponseThatNeverStartsExpiresUnderTheLookupDeadline.
// - AC5 the JSON requests keep the prerequisite transport's rules and its own
//   shorter budget: theJsonHalfSendsTheRequestsTheTransportBuilds, …,
//   aStreamSlowerThanTheRequestDeadlineStillSucceeds,
//   theJsonHalfKeepsTheRequestDeadlineWhenTheLookupDeadlineIsLonger.
//
// The idempotency key's lifecycle (GH-285, the owner's decision on #152 "Q1
// A") is proved by lookupInProgressIsATypedFailure and
// keyIsReusedOnlyAfterAnUnfinishedAttempt.
//
// The failure typing is proved exchange-side as well: pre-stream errors decode
// through WireJson, a malformed frame or a forbidden order is InvalidResponse,
// EOF before the terminal event is Interrupted, a connection that breaks or
// cannot be made is Disconnected or Unreachable, multibyte UTF-8 split across
// reads survives, a redirect and a `Retry-After: 0` refusal are followed and
// replayed by neither half, and a cancelled collector is never a failure.

class PhraseMatchClientTest {

    private lateinit var server: MockWebServer
    private lateinit var endpoint: BackendEndpoint

    // The phrase of the wire fixtures, so a streamed card is the card the
    // fixtures describe; and a submitted spelling whose case and spacing the
    // request body has to carry.
    private val phrase = "делать из мухи слона"
    private val submittedPhrase = "  Сделать Из Мухи Слона  "
    private val cardId: UUID = UUID.fromString("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        endpoint = BackendEndpoint.parse(server.url("/pm").toString())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- harness --------------------------------------------------------------

    /** A client on the job exchange — what production injects when it injects
     *  nothing but an HTTP client: the two operation deadlines and the
     *  no-redirect, no-cache, no-retry policy have to come from the client
     *  itself, not from a client the caller configured first. [token] stands in
     *  for the installation's device token; [defaultClientSubmitsToLookupJobs]
     *  is the one that supplies none. */
    private fun client(
        endpoint: BackendEndpoint = this.endpoint,
        lookupDeadline: Duration = 120.seconds,
        requestDeadline: Duration = 15.seconds,
        eventListener: EventListener? = null,
        token: suspend () -> String = { deviceToken },
    ): OkHttpPhraseMatchClient {
        val configuration = ClientConfiguration(endpoint, lookupDeadline, requestDeadline)
        val injected = if (eventListener == null) {
            OkHttpClient()
        } else {
            OkHttpClient.Builder().eventListenerFactory { eventListener }.build()
        }
        return OkHttpPhraseMatchClient(configuration, injected, token)
    }

    /** What one collection of a lookup Flow produced: the events it delivered in
     *  order, and the throwable its collection ended with (null when it finished
     *  on its terminal event). */
    private class Outcome(val events: List<LookupEvent>, val failure: Throwable?) {
        val typedFailure: ClientFailure?
            get() = failure as? ClientFailure
    }

    /** Collects [subject]'s lookup of [phrase] to its end, refusing to hang: a
     *  Flow that never finishes is a failure, not a slow test. */
    private fun drain(
        subject: OkHttpPhraseMatchClient,
        phrase: String = this.phrase,
        budget: Duration = 30.seconds,
    ): Outcome = runBlocking {
        val seen = ArrayList<LookupEvent>()
        val ended = try {
            withTimeout(budget) { subject.lookup(phrase).collect { seen.add(it) } }
            null
        } catch (timeout: TimeoutCancellationException) {
            throw AssertionError("the lookup Flow did not end within $budget: $timeout")
        } catch (failure: Throwable) {
            failure
        }
        Outcome(seen, ended)
    }

    /** Runs one suspend operation with a wall-clock bound, so a stalled JSON call
     *  fails its test instead of stalling the suite. */
    private fun <T> within(budget: Duration = 30.seconds, block: suspend () -> T): T =
        runBlocking { withTimeout(budget) { block() } }

    // ---- bodies and responses ---------------------------------------------------

    /** The shared fixture's frames, in stream order, as §4 writes them: its
     *  comment lines dropped, every frame terminated by its blank line. */
    private fun streamFrames(name: String): List<String> =
        FixtureLoader.text(name)
            .lines()
            .filterNot { it.startsWith(":") }
            .joinToString("\n")
            .split("\n\n")
            .filter { it.isNotEmpty() }
            .map { "$it\n\n" }

    private fun streamBody(name: String): String = streamFrames(name).joinToString("")

    /** The events a fixture carries, decoded through the same frame surface the
     *  client decodes through, so expectation and transport read the same bytes. */
    private fun fixtureEvents(name: String): List<LookupEvent> {
        val parser = SseParser()
        val frames = parser.feed(streamBody(name).toByteArray(Charsets.UTF_8))
        parser.finish()
        return frames.mapNotNull { it.decodeEvent() }
    }

    private fun fixtureRequestId(name: String): String {
        val accepted = fixtureEvents(name).firstOrNull { it is LookupEvent.Accepted }
            ?: throw AssertionError("the fixture carries no accepted event")
        return (accepted as LookupEvent.Accepted).requestId
    }

    /** Trailing SSE comments: bytes that hold the stream open without ever
     *  becoming a frame the order guard could object to. */
    private fun keepAlive(bytes: Int): String = buildString {
        while (length < bytes) append(": keep-alive\n")
    }

    /** The fixture's frames minus the `progress` frames the client skips: the
     *  delivered event sequence, one frame at a time. */
    private fun eventFrames(name: String): List<String> =
        streamFrames(name).filterNot { it.contains("event: progress") }

    private fun eventStream(body: String): MockResponse = eventStream(Buffer().writeUtf8(body))

    private fun eventStream(body: ByteArray): MockResponse = eventStream(Buffer().write(body))

    private fun eventStream(body: Buffer): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody(body)

    /** A stream whose bytes reach the wire [bytes] at a time, [every] apart, so
     *  frames arrive when the server writes them instead of when the body ends. */
    private fun trickling(body: String, bytes: Long, every: Duration): MockResponse =
        trickling(Buffer().writeUtf8(body), bytes, every)

    private fun trickling(body: ByteArray, bytes: Long, every: Duration): MockResponse =
        trickling(Buffer().write(body), bytes, every)

    private fun trickling(body: Buffer, bytes: Long, every: Duration): MockResponse =
        eventStream(body).throttleBody(bytes, every.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    private fun errorResponse(status: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(status)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(10, TimeUnit.SECONDS)
            ?: throw AssertionError("no request reached the server within 10s")

    /** The recorded request's URL; a recorded request always carries one. */
    private val RecordedRequest.url: okhttp3.HttpUrl
        get() = requestUrl ?: throw AssertionError("the recorded request carries no URL")

    private val RecordedRequest.bodyText: String
        get() = body.readUtf8()

    // ---- AC1: one POST per collection ---------------------------------------------

    @Test
    fun collectOneLookupSubmitsOneJobThenStreamsItsEvents() {
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-generated.sse")))

        val outcome = drain(client(), submittedPhrase)

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(fixtureEvents("mvp/job-generated.sse"), outcome.events)
        assertTrue(outcome.events[0] is LookupEvent.Accepted)
        assertTrue(outcome.events[1] is LookupEvent.Preview)
        assertTrue(outcome.events[2] is LookupEvent.Complete)

        // One collection is one job exchange: the submit, then the events
        // call, both under the /pm prefix.
        assertEquals(2, server.requestCount)
        val submit = takeRequest()
        assertEquals("POST", submit.method)
        assertEquals("/pm/api/v1/lookup-jobs", submit.url.encodedPath)
        assertEquals("application/json", submit.getHeader("Content-Type"))
        assertEquals("Bearer $deviceToken", submit.getHeader("Authorization"))
        // The collection's idempotency key: a fresh random UUID per attempt.
        val key = checkNotNull(submit.getHeader("Idempotency-Key")) {
            "the submit carried no Idempotency-Key"
        }
        assertEquals(key, UUID.fromString(key).toString())
        // The submitted phrase travels verbatim — case and spacing included —
        // beside the contract's fixed language pair: the body is the encoded
        // lookup request, never a normalized key.
        assertEquals(String(WireJson.encodeLookup(LookupRequest(submittedPhrase))), submit.bodyText)

        val events = takeRequest()
        assertEquals("GET", events.method)
        assertEquals("/pm/api/v1/lookup-jobs/$jobId/events", events.url.encodedPath)
        assertEquals("Bearer $deviceToken", events.getHeader("Authorization"))
        assertEquals("text/event-stream", events.getHeader("Accept"))
    }

    @Test
    fun anUncollectedLookupSendsNothingAndEveryCollectionSubmitsOneJob() {
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))
        val subject = client()

        subject.lookup(phrase)
        assertEquals("collecting nothing must not touch the network", 0, server.requestCount)

        val first = drain(subject)
        val second = drain(subject)

        assertEquals(fixtureEvents("mvp/job-stored.sse"), first.events)
        assertEquals(fixtureEvents("mvp/job-stored.sse"), second.events)
        val bodies = ArrayList<String>()
        repeat(2) {
            // The submit of each collection — the exchange's first request —
            // followed by that collection's events call.
            val submit = takeRequest()
            assertEquals("POST", submit.method)
            bodies.add(submit.bodyText)
            takeRequest()
        }
        assertEquals("two collections of one Flow submit the same request body", bodies[0], bodies[1])
        assertEquals(4, server.requestCount)
    }

    // ---- AC3: the terminal event ends the Flow ------------------------------------

    @Test
    fun theFirstTerminalEventEndsTheFlowWhileTheServerStillHasBytesToSend() {
        // job-stored.sse answers accepted and complete, and the stream then
        // holds open with comments. At 64 bytes every 100 ms the frames land
        // in a few seconds and the trailing 6 KB would need 9 s more — a
        // client that waited for EOF would still be reading when this one has
        // finished.
        val body = streamBody("mvp/job-stored.sse") + keepAlive(6000)
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(body, 64, 100.milliseconds))

        val seen = ArrayList<LookupEvent>()
        var terminalAt: TimeMark? = null
        runBlocking {
            withTimeout(30.seconds) {
                client().lookup(phrase).collect { event ->
                    seen.add(event)
                    if (event is LookupEvent.Complete) terminalAt = TimeSource.Monotonic.markNow()
                }
            }
        }

        assertEquals(fixtureEvents("mvp/job-stored.sse"), seen)
        val gap = checkNotNull(terminalAt) { "no terminal event was delivered" }.elapsedNow()
        assertTrue(
            "the Flow hung $gap after its terminal event instead of finishing at once",
            gap < 1.seconds,
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aLookupErrorEventEndsTheStreamAsTheOtherTerminalDoes() {
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-error.sse")))

        val outcome = drain(client())

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(fixtureEvents("mvp/job-error.sse"), outcome.events)
        val error = (outcome.events.last() as LookupEvent.LookupError).error
        assertEquals("unsupported_phrase", error.code)
        assertFalse(error.retryable)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun anUnknownEventNameIsSkippedAndTheStreamStillCompletes() {
        val frames = streamFrames("mvp/job-generated.sse")
        val heartbeat = "event: heartbeat\ndata: {\"seconds\":12}\n\n"
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(frames[0] + heartbeat + frames.drop(1).joinToString("")))

        val outcome = drain(client())

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(fixtureEvents("mvp/job-generated.sse"), outcome.events)
        assertEquals(2, server.requestCount)
    }

    // ---- AC2: cancellation reaches the Call ---------------------------------------

    @Test
    fun aCollectorGoingAwayCancelsTheCallAndEndsTheLookupQuietly() {
        val callCancelled = CountDownLatch(1)
        // The accepted frame is inside the first 64 bytes, so it arrives at
        // once; everything after it is 4 s of comments this collector leaves
        // unread, and only Call.cancel can release the server-side write.
        server.enqueue(jobSubmitCreated())
        server.enqueue(
            trickling(streamFrames("mvp/job-generated.sse")[0] + keepAlive(4000), 64, 100.milliseconds),
        )

        val seen = ArrayList<LookupEvent>()
        val surfaced = ArrayList<Throwable>()
        runBlocking {
            val job = launch(Dispatchers.Default) {
                runCatching {
                    client(eventListener = recordingCancellation(callCancelled))
                        .lookup(phrase)
                        .take(1)
                        .collect { seen.add(it) }
                }.onFailure { surfaced.add(it) }
            }
            job.join()
        }

        val accepted = LookupEvent.Accepted(fixtureRequestId("mvp/job-generated.sse"))
        assertEquals(listOf(accepted), seen)
        assertEquals("the abandoned lookup surfaced ${surfaced}", emptyList<Throwable>(), surfaced)
        assertTrue(
            "cancelling the collector never reached Call.cancel",
            callCancelled.await(5, TimeUnit.SECONDS),
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun abandoningTheCollectorMidStreamCancelsTheCallUnderneath() {
        val callCancelled = CountDownLatch(1)
        val firstEventArrived = CountDownLatch(1)
        server.enqueue(jobSubmitCreated())
        server.enqueue(
            trickling(streamFrames("mvp/job-error.sse")[0] + keepAlive(8000), 64, 100.milliseconds),
        )

        val surfaced = ArrayList<Throwable>()
        runBlocking {
            val job = launch(Dispatchers.Default) {
                runCatching {
                    client(eventListener = recordingCancellation(callCancelled))
                        .lookup(phrase)
                        .collect { firstEventArrived.countDown() }
                }.onFailure { surfaced.add(it) }
            }
            assertNotNull("the submit never reached the server", takeRequest())
            assertTrue("no event ever arrived", firstEventArrived.await(10, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue("the collecting job did not end cancelled", job.isCancelled)
        }

        assertTrue(
            "cancelling the collector never reached Call.cancel",
            callCancelled.await(5, TimeUnit.SECONDS),
        )
        // Cancellation is not a failure: no typed failure surfaced at all.
        assertEquals(emptyList<ClientFailure>(), surfaced.filterIsInstance<ClientFailure>())
        assertEquals(2, server.requestCount)
    }

    private fun recordingCancellation(callCancelled: CountDownLatch): EventListener =
        object : EventListener() {
            override fun canceled(call: Call) {
                callCancelled.countDown()
            }
        }

    // ---- the durable job exchange (GH-285, now the only path, #360) --------------

    /** The installation's device token the client presents, and the job id the
     *  mvp fixtures' status document and streams carry. */
    private val deviceToken = "b1af4d0c9e5a4f7081d6c3b5a7e9f012"
    private val jobId = "0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"

    /** The 201 a new-key submit answers with: the mvp fixture's status
     *  document, of which the client uses the jobId alone. */
    private fun jobSubmitCreated(): MockResponse = MockResponse()
        .setResponseCode(201)
        .setHeader("Content-Type", "application/json")
        .setBody(FixtureLoader.text("mvp/job-submit.json"))

    @Test
    fun defaultClientSubmitsToLookupJobs() {
        // AC2 (#360): a client constructed with nothing but its configuration —
        // no HTTP client, no token — submits to api/v1/lookup-jobs with a
        // Bearer token, its one random in-memory one, and streams the job's
        // events with the same token.
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))
        val subject = OkHttpPhraseMatchClient(ClientConfiguration(endpoint))

        val outcome = drain(subject)

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(fixtureEvents("mvp/job-stored.sse"), outcome.events)
        assertEquals(2, server.requestCount)
        val submit = takeRequest()
        assertEquals("POST", submit.method)
        assertEquals("/pm/api/v1/lookup-jobs", submit.url.encodedPath)
        val credential = checkNotNull(submit.getHeader("Authorization")) {
            "the default client submitted without a Bearer credential"
        }
        assertTrue("the credential is not a Bearer token: $credential", credential.startsWith("Bearer "))
        val token = credential.removePrefix("Bearer ")
        assertTrue("the in-memory token is not a random UUID: $token", UUID.fromString(token).toString() == token)

        val events = takeRequest()
        assertEquals("GET", events.method)
        assertEquals("/pm/api/v1/lookup-jobs/$jobId/events", events.url.encodedPath)
        assertEquals("Bearer $token", events.getHeader("Authorization"))
    }

    @Test
    fun lookupInProgressIsATypedFailure() {
        // AC2: a 409 lookup_in_progress submit — with the envelope's jobId
        // member — is the typed failure it is, makes no events request, and
        // maps to the same MobileFailure as the stream error with that code.
        val message = "A lookup job for this phrase is already running."
        repeat(2) {
            server.enqueue(
                errorResponse(
                    409,
                    """{"code":"lookup_in_progress","message":"$message","retryable":true,"jobId":"$jobId"}""",
                ),
            )
        }
        val subject = client()

        val outcome = drain(subject)

        val expected = ClientFailure.Http(409, ApiError("lookup_in_progress", message, true))
        assertEquals(expected, outcome.typedFailure)
        assertEquals(emptyList<LookupEvent>(), outcome.events)
        assertEquals("a refused submit makes no events request", 1, server.requestCount)
        val refused = takeRequest()
        assertEquals("POST", refused.method)

        // A refused attempt is finished: the same phrase draws a new key.
        drain(subject)
        assertEquals(2, server.requestCount)
        val retried = takeRequest()
        assertEquals("POST", retried.method)
        assertNotEquals(
            "a refused submit must be followed by a new key",
            refused.getHeader("Idempotency-Key"),
            retried.getHeader("Idempotency-Key"),
        )

        val mapped = FailureMapper.from(expected)
        assertEquals(
            "the 409 conflict maps differently than the stream error with the same code",
            FailureMapper.fromLookupError(ApiError("lookup_in_progress", message, true)),
            mapped,
        )
        assertEquals(MobileFailure.Generation("lookup_in_progress", true), mapped)
    }

    @Test
    fun cancellingTheCollectorCancelsTheEventsCall() {
        // AC3: cancelling the collector during the events stream cancels the
        // call underneath, and the cancellation is not a failure.
        val callCancelled = CountDownLatch(1)
        val firstEventArrived = CountDownLatch(1)
        server.enqueue(jobSubmitCreated())
        server.enqueue(
            trickling(streamFrames("mvp/job-generated.sse")[0] + keepAlive(8000), 64, 100.milliseconds),
        )

        val surfaced = ArrayList<Throwable>()
        runBlocking {
            val job = launch(Dispatchers.Default) {
                runCatching {
                    client(eventListener = recordingCancellation(callCancelled))
                        .lookup(phrase)
                        .collect { firstEventArrived.countDown() }
                }.onFailure { surfaced.add(it) }
            }
            assertEquals("POST", takeRequest().method)
            val events = takeRequest()
            assertEquals("GET", events.method)
            assertEquals("/pm/api/v1/lookup-jobs/$jobId/events", events.url.encodedPath)
            assertTrue("no event ever arrived", firstEventArrived.await(10, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue("the collecting job did not end cancelled", job.isCancelled)
        }

        assertTrue(
            "cancelling the collector never reached Call.cancel",
            callCancelled.await(5, TimeUnit.SECONDS),
        )
        // Cancellation is not a failure: no typed failure surfaced at all.
        assertEquals(emptyList<ClientFailure>(), surfaced.filterIsInstance<ClientFailure>())
    }

    @Test
    fun keyIsReusedOnlyAfterAnUnfinishedAttempt() {
        // AC4 and the owner's decision on #152 "Q1 A": the same phrase after
        // a timeout reuses the key and re-attaches to the same job, while a
        // completed lookup is followed by a new key.
        // 1. The first attempt times out mid-stream: the job may still be
        //    running, so its key must survive.
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(streamFrames("mvp/job-generated.sse")[0] + keepAlive(20000), 64, 100.milliseconds))
        // 2. The retry of the same phrase completes with a terminal event.
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))
        // 3. A third collection of the same phrase now starts a new attempt.
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))

        val subject = client(lookupDeadline = 2.seconds)

        val first = drain(subject, budget = 15.seconds)
        assertEquals(ClientFailure.Timeout, first.typedFailure)

        val second = drain(subject, budget = 15.seconds)
        assertNull("the retry ended as ${second.failure}", second.failure)
        assertEquals(fixtureEvents("mvp/job-stored.sse"), second.events)

        val third = drain(subject, budget = 15.seconds)
        assertNull("the third lookup ended as ${third.failure}", third.failure)

        val keys = ArrayList<String>()
        repeat(3) {
            val submit = takeRequest()
            assertEquals("POST", submit.method)
            keys.add(checkNotNull(submit.getHeader("Idempotency-Key")))
            takeRequest()
        }
        assertEquals(
            "the same phrase after a timeout must reuse the unfinished attempt's key",
            keys[0],
            keys[1],
        )
        assertNotEquals(
            "a completed lookup must be followed by a new key",
            keys[1],
            keys[2],
        )
        assertEquals(6, server.requestCount)
    }

    // ---- AC4: the whole-operation deadline ----------------------------------------

    @Test
    fun aTricklingStreamExpiresUnderTheLookupDeadline() {
        // 64 bytes every 100 ms is 640 B/s: this body would hold the stream open
        // for over 30 s, and only the 1 s budget may decide when the lookup ends.
        val body = streamFrames("mvp/job-generated.sse")[0] + keepAlive(20000)
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(body, 64, 100.milliseconds))

        val started = TimeSource.Monotonic.markNow()
        val outcome = drain(client(lookupDeadline = 1.seconds), budget = 20.seconds)
        val elapsed = started.elapsedNow()

        assertEquals(ClientFailure.Timeout, outcome.typedFailure)
        assertTrue(
            "the deadline let $elapsed pass although the budget was 1s and the body 30s of bytes",
            elapsed < 5.seconds,
        )
        assertTrue(
            "the events delivered before the deadline were lost: ${outcome.events}",
            outcome.events.firstOrNull() is LookupEvent.Accepted,
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aBodyThatGoesSilentExpiresUnderTheLookupDeadline() {
        // The first throttle period carries the accepted frame plus enough filler to
        // overflow okio's 8192-byte segment buffer, so those bytes really reach the
        // socket before the pause. Then nothing arrives for 4 s: no byte wakes the
        // reader, so only a timeout on the blocked read can end the lookup at its
        // 1 s budget.
        val accepted = streamFrames("mvp/job-generated.sse")[0]
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(accepted + keepAlive(20000), 16384L, 4.seconds))

        val started = TimeSource.Monotonic.markNow()
        val outcome = drain(client(lookupDeadline = 1.seconds), budget = 20.seconds)
        val elapsed = started.elapsedNow()

        assertEquals(ClientFailure.Timeout, outcome.typedFailure)
        assertEquals(listOf(LookupEvent.Accepted(fixtureRequestId("mvp/job-generated.sse"))), outcome.events)
        assertTrue("the silent body held the lookup for $elapsed on a 1s budget", elapsed < 3.seconds)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aResponseThatNeverStartsExpiresUnderTheLookupDeadline() {
        // The submit itself never answers: the exchange ends under its budget
        // before the first header block arrives.
        server.enqueue(MockResponse().setHeadersDelay(3, TimeUnit.SECONDS))

        val outcome = drain(client(lookupDeadline = 300.milliseconds), budget = 20.seconds)

        assertEquals(ClientFailure.Timeout, outcome.typedFailure)
        assertEquals(emptyList<LookupEvent>(), outcome.events)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aStreamSlowerThanTheRequestDeadlineStillSucceeds() {
        // Several seconds of throttled frame traffic against a 200 ms JSON
        // request budget: the job exchange answers on its own 30 s budget and
        // never inherits the JSON operation's shorter one.
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(streamBody("mvp/job-generated.sse"), 64, 100.milliseconds))

        val outcome = drain(
            client(lookupDeadline = 30.seconds, requestDeadline = 200.milliseconds),
            budget = 25.seconds,
        )

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(fixtureEvents("mvp/job-generated.sse"), outcome.events)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun theJsonHalfKeepsTheRequestDeadlineWhenTheLookupDeadlineIsLonger() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("x".repeat(2000))
                .throttleBody(1, 5, TimeUnit.MILLISECONDS),
        )

        val failure = runCatching {
            within(20.seconds) {
                client(lookupDeadline = 120.seconds, requestDeadline = 300.milliseconds).history(20, null)
            }
        }.exceptionOrNull()

        assertEquals(ClientFailure.Timeout, failure)
        assertEquals(1, server.requestCount)
    }

    // ---- AC5: the delegated JSON half keeps the transport's rules ------------------

    @Test
    fun theJsonHalfSendsTheRequestsTheTransportBuilds() {
        server.enqueue(historyResponse())
        server.enqueue(cardResponse(3))
        server.enqueue(cardResponse(4))
        val subject = client()

        within {
            subject.history(20, "00009007199254740997")
            subject.fetchCard(cardId)
            subject.saveCard(cardId, seedContent(), 3)
        }

        val history = takeRequest()
        assertEquals("GET", history.method)
        assertEquals("/pm/api/v1/history", history.url.encodedPath)
        assertEquals("limit=20&before=00009007199254740997", history.url.encodedQuery)
        assertEquals("application/json", history.getHeader("Accept"))

        val fetch = takeRequest()
        assertEquals("GET", fetch.method)
        assertEquals("/pm/api/v1/cards/$cardId", fetch.url.encodedPath)

        val save = takeRequest()
        assertEquals("PUT", save.method)
        assertEquals("/pm/api/v1/cards/$cardId", save.url.encodedPath)
        assertEquals("\"3\"", save.getHeader("If-Match"))
        assertEquals(String(WireJson.encodeContent(seedContent())), save.bodyText)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun theJsonHalfRefusesLimitsOutsideOneToHundredWithoutARequest() {
        val subject = client()

        assertThrows(IllegalArgumentException::class.java) { within { subject.history(0, null) } }
        assertThrows(IllegalArgumentException::class.java) { within { subject.history(101, null) } }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun theJsonHalfVerifiesIdentityAndStrongETag() {
        server.enqueue(cardResponse(3, id = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"))
        server.enqueue(cardResponse(3, etag = "W/\"3\""))
        server.enqueue(cardResponse(3))
        val subject = client()

        assertEquals(
            ClientFailure.InvalidResponse,
            runCatching { within { subject.fetchCard(cardId) } }.exceptionOrNull(),
        )
        assertEquals(
            ClientFailure.InvalidResponse,
            runCatching { within { subject.fetchCard(cardId) } }.exceptionOrNull(),
        )
        val fetched = within { subject.fetchCard(cardId) }
        assertEquals(cardId.toString(), fetched.card.id)
        assertEquals("\"3\"", fetched.etag)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun theJsonHalfAnswersAStaleSaveWithOnePutAndNoFollowUpGet() {
        server.enqueue(
            errorResponse(
                412,
                """{"code":"stale_revision","message":"the card is now at revision 7","retryable":false}""",
            )
        )

        val failure = runCatching {
            within { client().saveCard(cardId, seedContent(), 3) }
        }.exceptionOrNull()

        assertEquals(ClientFailure.Conflict, failure)
        val recorded = takeRequest()
        assertEquals("PUT", recorded.method)
        assertEquals("\"3\"", recorded.getHeader("If-Match"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun neitherHalfFollowsARedirect() {
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/pm/elsewhere"))
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/pm/elsewhere"))
        val subject = client()

        val json = runCatching { within { subject.fetchCard(cardId) } }.exceptionOrNull()
        val stream = drain(subject).typedFailure

        assertEquals(ClientFailure.Http(302, null), json)
        assertEquals(ClientFailure.Http(302, null), stream)
        assertEquals("neither half may follow a redirect", 2, server.requestCount)
        assertEquals("GET", takeRequest().method)
        assertEquals("POST", takeRequest().method)
    }

    @Test
    fun aRetryableRefusalIsTransmittedOnceOnBothHalves() {
        val busy = """{"code":"busy","message":"slow down","retryable":true}"""
        server.enqueue(errorResponse(503, busy).addHeader("Retry-After", "0"))
        server.enqueue(errorResponse(503, busy).addHeader("Retry-After", "0"))
        val subject = client()

        val save = runCatching { within { subject.saveCard(cardId, seedContent(), 3) } }.exceptionOrNull()
        val lookup = drain(subject).typedFailure

        assertEquals(ClientFailure.Http(503, ApiError("busy", "slow down", true)), save)
        assertEquals(ClientFailure.Http(503, ApiError("busy", "slow down", true)), lookup)
        val put = takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("\"3\"", put.getHeader("If-Match"))
        assertEquals("POST", takeRequest().method)
        // A `Retry-After: 0` refusal is answered as it is: two operations, two
        // requests, and the one-shot PUT body written exactly once between them.
        assertEquals(2, server.requestCount)
    }

    // ---- task 3: the typed outcomes of a stream ------------------------------------

    @Test
    fun aPreStreamJsonErrorDecodesThroughWireJson() {
        server.enqueue(
            errorResponse(400, """{"code":"invalid_request","message":"phrase is blank","retryable":false}"""),
        )
        server.enqueue(errorResponse(415, "<html>the gateway said no</html>"))
        // A code from the lookup_error set is not an envelope error: the status
        // stands alone, exactly as it does on the JSON routes.
        server.enqueue(errorResponse(400, """{"code":"unsupported_phrase","message":"x","retryable":false}"""))
        val subject = client()

        assertEquals(
            ClientFailure.Http(400, ApiError("invalid_request", "phrase is blank", false)),
            drain(subject).typedFailure,
        )
        assertEquals(ClientFailure.Http(415, null), drain(subject).typedFailure)
        assertEquals(ClientFailure.Http(400, null), drain(subject).typedFailure)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aSuccessThatIsNotAnEventStreamIsInvalidResponse() {
        server.enqueue(jobSubmitCreated())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(streamBody("mvp/job-stored.sse")),
        )

        val outcome = drain(client())

        assertEquals(ClientFailure.InvalidResponse, outcome.typedFailure)
        assertEquals(emptyList<LookupEvent>(), outcome.events)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aMalformedKnownEventIsInvalidResponseBeforeAnyTerminalIsDelivered() {
        val accepted = streamFrames("mvp/job-generated.sse")[0]
        val broken = "event: complete\ndata: {\"card\":\"not-an-envelope\",\"servedFrom\":\"stored\"}\n\n"
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(accepted + broken))

        val outcome = drain(client())

        assertEquals(ClientFailure.InvalidResponse, outcome.typedFailure)
        assertEquals(listOf(LookupEvent.Accepted(fixtureRequestId("mvp/job-generated.sse"))), outcome.events)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aForbiddenEventOrderIsInvalidResponse() {
        val frames = streamFrames("mvp/job-generated.sse")
        // accepted twice: the second accepted is where the order rule bites, and
        // the first one has already been delivered.
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(frames[0] + frames[0] + frames.last()))
        // preview before any accepted: nothing is deliverable at all.
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(frames[2] + frames.last()))
        val subject = client()

        val repeated = drain(subject)
        val early = drain(subject)

        assertEquals(ClientFailure.InvalidResponse, repeated.typedFailure)
        assertEquals(listOf(LookupEvent.Accepted(fixtureRequestId("mvp/job-generated.sse"))), repeated.events)
        assertEquals(ClientFailure.InvalidResponse, early.typedFailure)
        assertEquals(emptyList<LookupEvent>(), early.events)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun aStreamThatEndsBeforeItsTerminalEventIsInterrupted() {
        val frames = eventFrames("mvp/job-generated.sse")
        // accepted and preview, then EOF: the provisional result never became a
        // card.
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(frames.take(2).joinToString("")))
        // accepted alone, then EOF.
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(frames[0]))
        val subject = client()

        val previewed = drain(subject)
        val acceptedOnly = drain(subject)

        assertEquals(ClientFailure.Interrupted, previewed.typedFailure)
        assertEquals(fixtureEvents("mvp/job-generated.sse").take(2), previewed.events)
        assertEquals(ClientFailure.Interrupted, acceptedOnly.typedFailure)
        assertEquals(listOf(LookupEvent.Accepted(fixtureRequestId("mvp/job-generated.sse"))), acceptedOnly.events)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun aTrailingFrameWithoutItsBlankLineIsDiscardedNotFlushed() {
        val frames = eventFrames("mvp/job-generated.sse")
        // The complete frame arrives without the blank line that dispatches it.
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(frames.take(2).joinToString("") + frames[2].trimEnd('\n')))

        val outcome = drain(client())

        assertEquals(ClientFailure.Interrupted, outcome.typedFailure)
        assertEquals(fixtureEvents("mvp/job-generated.sse").take(2), outcome.events)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun malformedUtf8InAFrameIsInvalidResponseNotReplacementText() {
        val accepted = streamFrames("mvp/job-generated.sse")[0].toByteArray(Charsets.UTF_8)
        // 0xC3 begins a two-byte character and 0x28 does not continue it: the
        // data line is complete and its bytes are not UTF-8.
        val malformed = byteArrayOf(0xC3.toByte(), 0x28, 0x29)
        val body = accepted +
            "event: complete\ndata: ".toByteArray(Charsets.UTF_8) +
            malformed +
            "\n\n".toByteArray(Charsets.UTF_8)
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(body))
        // The same bytes one every 2 ms: here accepted is a whole frame before
        // the bad bytes arrive, so it reaches the collector first.
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(body, 1, 2.milliseconds))
        val subject = client()

        val inOneRead = drain(subject)
        val frameByFrame = drain(subject, budget = 25.seconds)

        assertEquals(ClientFailure.InvalidResponse, inOneRead.typedFailure)
        assertEquals(ClientFailure.InvalidResponse, frameByFrame.typedFailure)
        // A decoder that substituted U+FFFD would have completed the stream with
        // a card whose phrase carried replacement characters instead, and a
        // transport that decoded each read on its own could not have reassembled
        // the frame at all.
        assertEquals(emptyList<LookupEvent>(), inOneRead.events)
        assertEquals(listOf(LookupEvent.Accepted(fixtureRequestId("mvp/job-generated.sse"))), frameByFrame.events)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun splitMultibyteUtf8AcrossReadsReachesTheCollectorIntact() {
        // One byte every 2 ms puts every multibyte character of the fixture
        // across two reads: a transport that decoded bytes as they arrived would
        // have delivered replacement characters where this text has to be.
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(streamBody("mvp/job-generated.sse"), 1, 2.milliseconds))

        val outcome = drain(client(), budget = 25.seconds)

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(fixtureEvents("mvp/job-generated.sse"), outcome.events)
        val preview = (outcome.events[1] as LookupEvent.Preview).preview
        assertEquals("aus einer Mücke einen Elefanten machen", preview.variant.phrase)
        val complete = (outcome.events[2] as LookupEvent.Complete).result
        assertEquals("делать из мухи слона", complete.card.content.source.phrase)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aStreamThatBreaksMidBodyIsATypedNetworkFailureAndNotAnInterruptedStream() {
        val frames = streamFrames("mvp/job-generated.sse")
        // The server hangs up at half of the body it promised, well inside the
        // filler after accepted: only the accepted frame had arrived.
        server.enqueue(jobSubmitCreated())
        server.enqueue(
            trickling(frames[0] + keepAlive(3000) + frames.last(), 256, 20.milliseconds)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )

        val outcome = drain(client(), budget = 20.seconds)

        assertEquals(ClientFailure.Disconnected, outcome.typedFailure)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aBackendThatCannotBeReachedIsTypedAsUnreachable() {
        val closedPort = BackendEndpoint.parse("http://127.0.0.1:1/pm")

        val outcome = drain(client(endpoint = closedPort), budget = 20.seconds)

        assertEquals(ClientFailure.Unreachable, outcome.typedFailure)
        assertEquals(emptyList<LookupEvent>(), outcome.events)
    }

    @Test
    fun aPhraseTheContractRefusesIsRejectedBeforeAnyRequestIsMade() {
        val empty = drain(client(), phrase = "")
        val tooLong = drain(client(), phrase = "с".repeat(161))

        assertTrue(
            "an empty submission must be refused by the contract codec, got ${empty.failure}",
            empty.failure is SerializationException,
        )
        assertTrue(
            "a 161-code-point submission must be refused by the contract codec, got ${tooLong.failure}",
            tooLong.failure is SerializationException,
        )
        assertEquals("a refused submission never reaches the backend", 0, server.requestCount)
    }

    @Test
    fun aWhitespaceOnlySubmissionIsValidAndTravelsUnchanged() {
        // The contract's lookupRequest only requires one character, so the
        // client sends spacing and tabs exactly as submitted and lets the
        // backend answer for what they normalize to.
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))
        val submitted = "   \t  "

        val outcome = drain(client(), submitted)

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(fixtureEvents("mvp/job-stored.sse"), outcome.events)
        val submit = takeRequest()
        assertEquals("POST", submit.method)
        assertEquals(String(WireJson.encodeLookup(LookupRequest(submitted))), submit.bodyText)
        assertEquals(2, server.requestCount)
    }

    // ---- consuming off the collecting thread --------------------------------------

    @Test
    fun theExchangeRunsOffTheCollectingThread() {
        val collectorThreadName = "pm-lookup-collector"
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, collectorThreadName).apply { isDaemon = true }
        }
        val readingThreads = CopyOnWriteArrayList<String>()
        val listener = object : EventListener() {
            override fun responseBodyStart(call: Call) {
                readingThreads.add(Thread.currentThread().name)
            }
        }
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-generated.sse")))
        val subject = client(eventListener = listener)
        val seen = ArrayList<LookupEvent>()
        try {
            runBlocking {
                withContext(executor.asCoroutineDispatcher()) {
                    withTimeout(30.seconds) { subject.lookup(phrase).collect { seen.add(it) } }
                }
            }
        } finally {
            executor.shutdown()
        }

        assertEquals(fixtureEvents("mvp/job-generated.sse"), seen)
        assertFalse("no thread was seen reading the body", readingThreads.isEmpty())
        // By prefix: coroutine debug mode appends " @coroutine#N" to the name.
        assertFalse(
            "the body was read on the collecting thread: $readingThreads",
            readingThreads.any { it.startsWith(collectorThreadName) },
        )
        assertEquals(2, server.requestCount)
    }

    // ---- responses for the delegated JSON half -------------------------------------

    private fun seedContent() = WireJson.decodeContent(FixtureLoader.text("seed/tighten-screws.json"))

    private fun cardJson(id: String, revision: Long): String = WireJson.encodeCard(
        CardEnvelope(
            id = id,
            revision = revision,
            updatedAt = "2026-12-11T10:06:12.089154Z",
            provenance = Provenance.Seed,
            content = seedContent(),
        )
    )

    private fun cardResponse(
        revision: Long,
        etag: String? = "\"$revision\"",
        id: String = cardId.toString(),
    ): MockResponse {
        val response = MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(cardJson(id, revision))
        if (etag != null) response.addHeader("ETag", etag)
        return response
    }

    private fun historyResponse(): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(FixtureLoader.text("wire/history-page.json"))
}
