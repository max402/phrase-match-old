package dev.phrasematch.android.network

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.LookupRequest
import dev.phrasematch.android.contract.WireJson
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// GH-129; the durable-job switch (#360): the streaming half of the JVM
// integration cases, driven end to end through the *actual* production
// transport — [OkHttpPhraseMatchClient] built the way
// [dev.phrasematch.android.PhraseMatchApplication] builds it, over a
// controlled loopback [MockWebServer] — against the real job fixture bytes.
//
// The behaviours this file proves, each against the shared mvp job fixtures:
// - byte splits and split UTF-8: a body arriving one byte at a time still
//   delivers every fixture event with its multibyte text intact;
// - CRLF: a stream framed with CRLF line endings delivers the same events as
//   the LF spelling of the same fixture;
// - comments: SSE comment lines interleaved with the frames never become
//   events and never break the order guard;
// - omitted preview: a delivery whose `preview` frame is simply absent is a
//   whole delivery from `accepted` to `complete`;
// - interruption: a stream that ends before its terminal event is
//   [ClientFailure.Interrupted] with the frames it did deliver;
// - repeated submission: two collections are two job submits, each carrying
//   the submitted phrase verbatim;
// - cancellation: a collector going away cancels the underlying call and
//   surfaces no failure.
//
// Everything runs offline: one loopback server, no backend, no emulator.

class StreamingIntegrationTest {

    private lateinit var server: MockWebServer
    private lateinit var endpoint: BackendEndpoint

    private val phrase = "делать из мухи слона"
    private val submittedPhrase = "  Сделать Из Мухи Слона  "

    /** The installation's device token the client presents, standing in for
     *  the Keystore store the application injects. */
    private val deviceToken = "b1af4d0c9e5a4f7081d6c3b5a7e9f012"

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

    // ---- harness -------------------------------------------------------------

    /** The production client: the same construction the application makes —
     *  the endpoint configuration and the installation's device token — on
     *  the loopback endpoint. */
    private fun client(eventListener: EventListener? = null): OkHttpPhraseMatchClient {
        val configuration = ClientConfiguration(endpoint)
        val http = if (eventListener == null) {
            newHttpClient(configuration)
        } else {
            newHttpClient(configuration).newBuilder().eventListenerFactory { eventListener }.build()
        }
        return OkHttpPhraseMatchClient(configuration, http) { deviceToken }
    }

    /** The 201 a new-key submit answers with: the mvp fixture's status
     *  document, which every job exchange's submit is answered by. */
    private fun jobSubmitCreated(): MockResponse = MockResponse()
        .setResponseCode(201)
        .setHeader("Content-Type", "application/json")
        .setBody(FixtureLoader.text("mvp/job-submit.json"))

    /** What one collection produced: the events in order and the throwable its
     *  collection ended with, if any. */
    private class Outcome(val events: List<LookupEvent>, val failure: Throwable?) {
        val typedFailure: ClientFailure? get() = failure as? ClientFailure
    }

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

    /** The shared fixture's frames as text, comment lines dropped, each frame
     *  terminated by its blank line — the same slicing the client's own tests
     *  use to talk about one frame. */
    private fun streamFrames(name: String): List<String> =
        FixtureLoader.text(name)
            .lines()
            .filterNot { it.startsWith(":") }
            .joinToString("\n")
            .split("\n\n")
            .filter { it.isNotEmpty() }
            .map { "$it\n\n" }

    private fun streamBody(name: String): String = streamFrames(name).joinToString("")

    /** The events the fixture carries, through the same frame surface the
     *  client decodes with, so expectation and transport read the same bytes. */
    private fun fixtureEvents(name: String): List<LookupEvent> {
        val parser = SseParser()
        val frames = parser.feed(streamBody(name).toByteArray(Charsets.UTF_8))
        parser.finish()
        return frames.mapNotNull { it.decodeEvent() }
    }

    private fun eventStream(body: String): MockResponse = eventStream(Buffer().writeUtf8(body))

    private fun eventStream(body: Buffer): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody(body)

    /** A stream whose bytes reach the wire [bytes] at a time, [every] apart. */
    private fun trickling(body: String, bytes: Long, every: Duration): MockResponse =
        eventStream(body).throttleBody(bytes, every.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    private fun keepAlive(bytes: Int): String = buildString {
        while (length < bytes) append(": keep-alive\n")
    }

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(10, TimeUnit.SECONDS)
            ?: throw AssertionError("no request reached the server within 10s")

    // ---- byte splits and split UTF-8 ------------------------------------------

    /** One byte every 2 ms puts every frame split and every multibyte character
     *  of the fixture across two reads; the events must arrive intact, with
     *  their Russian and German text unchanged. */
    @Test
    fun byteSplitsAndSplitUtf8DeliverTheFixtureEventsIntact() {
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(streamBody("mvp/job-generated.sse"), 1, 2.milliseconds))

        val outcome = drain(client(), budget = 60.seconds)

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(fixtureEvents("mvp/job-generated.sse"), outcome.events)
        val preview = (outcome.events[1] as LookupEvent.Preview).preview
        assertEquals("aus einer Mücke einen Elefanten machen", preview.variant.phrase)
        val complete = (outcome.events[2] as LookupEvent.Complete).result
        assertEquals("делать из мухи слона", complete.card.content.source.phrase)
        assertEquals(2, server.requestCount)
    }

    // ---- CRLF ----------------------------------------------------------------

    /** The same fixture with every LF replaced by CRLF: the parser accepts
     *  both line endings, and the events are the ones the LF spelling carries.
     *  The CRLF pair itself is split across reads in the throttled run, so a
     *  delimiter that straddles a read boundary is reassembled too. */
    @Test
    fun crlfFramedStreamDeliversTheSameEventsAsTheLfFixture() {
        val crlf = streamBody("mvp/job-generated.sse").replace("\n", "\r\n")
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(crlf))
        server.enqueue(jobSubmitCreated())
        server.enqueue(trickling(crlf, 1, 2.milliseconds))
        val subject = client()

        val inOneRead = drain(subject)
        val splitAcrossReads = drain(subject, budget = 60.seconds)

        assertEquals(fixtureEvents("mvp/job-generated.sse"), inOneRead.events)
        assertNull("the split run ended as ${splitAcrossReads.failure}", splitAcrossReads.failure)
        assertEquals(inOneRead.events, splitAcrossReads.events)
        assertEquals(4, server.requestCount)
    }

    // ---- comments --------------------------------------------------------------

    /** Comment lines — before the first frame, between frames and after the
     *  terminal event — hold the stream open without ever becoming a frame the
     *  order guard could object to. */
    @Test
    fun commentLinesBetweenFramesAreNotEventsAndBreakNothing() {
        val frames = streamFrames("mvp/job-generated.sse")
        val commented = ": hold the line open\n" +
            frames[0] +
            ": still here\n" +
            frames[1] +
            ": after the blank line\n" +
            frames.drop(2).joinToString("") +
            keepAlive(2000)
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(commented))

        val outcome = drain(client())

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(fixtureEvents("mvp/job-generated.sse"), outcome.events)
        assertEquals(2, server.requestCount)
    }

    // ---- omitted preview ---------------------------------------------------------

    /** A provider may answer `complete` without ever sending `preview`: the
     *  delivery is whole from `accepted` to `complete`, and the collector sees
     *  no provisional event at all. */
    @Test
    fun aDeliveryWithoutAPreviewFrameIsAWholeDelivery() {
        val withoutPreview = streamFrames("mvp/job-generated.sse")
            .filterNot { it.contains("event: preview") }
            .joinToString("")
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(withoutPreview))

        val outcome = drain(client())

        assertNull("the stream ended as ${outcome.failure}", outcome.failure)
        assertEquals(listOf("accepted", "complete"), outcome.events.map { it.eventName() })
        val complete = (outcome.events[1] as LookupEvent.Complete).result
        assertEquals("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45", complete.card.id)
        assertEquals(2, server.requestCount)
    }

    private fun LookupEvent.eventName(): String = when (this) {
        is LookupEvent.Accepted -> "accepted"
        is LookupEvent.Preview -> "preview"
        is LookupEvent.Complete -> "complete"
        is LookupEvent.LookupError -> "lookupError"
    }

    // ---- interruption -------------------------------------------------------------

    /** `accepted` and `preview`, then EOF where a terminal event belongs: the
     *  collector keeps what it got and the exchange ends as
     *  [ClientFailure.Interrupted] — one submit, nothing re-sent. */
    @Test
    fun aStreamThatEndsBeforeItsTerminalEventIsInterrupted() {
        val frames = streamFrames("mvp/job-generated.sse")
            .filterNot { it.contains("event: progress") }
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(frames.take(2).joinToString("")))

        val outcome = drain(client())

        assertEquals(ClientFailure.Interrupted, outcome.typedFailure)
        assertEquals(fixtureEvents("mvp/job-generated.sse").take(2), outcome.events)
        assertEquals(2, server.requestCount)
        assertEquals("POST", takeRequest().method)
    }

    // ---- repeated submission ---------------------------------------------------------

    /** Two collections of the lookup are two submissions: two job submits,
     *  each carrying the submitted phrase verbatim in its own one-shot body,
     *  and each answered by its own events stream. */
    @Test
    fun aRepeatedSubmissionSubmitsOneJobPerSubmission() {
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))
        server.enqueue(jobSubmitCreated())
        server.enqueue(eventStream(streamBody("mvp/job-stored.sse")))
        val subject = client()

        val first = drain(subject, submittedPhrase)
        val second = drain(subject, submittedPhrase)

        assertNull("the first stream ended as ${first.failure}", first.failure)
        assertNull("the second stream ended as ${second.failure}", second.failure)
        assertEquals(fixtureEvents("mvp/job-stored.sse"), first.events)
        assertEquals(first.events, second.events)
        assertEquals(4, server.requestCount)

        val expectedBody = String(WireJson.encodeLookup(LookupRequest(submittedPhrase)))
        for (index in 0 until 2) {
            val submit = takeRequest()
            assertEquals("POST", submit.method)
            assertEquals("/pm/api/v1/lookup-jobs", submit.requestUrl?.encodedPath)
            assertEquals("submission $index did not carry the phrase as submitted", expectedBody, submit.body.readUtf8())
            assertEquals("GET", takeRequest().method)
        }
    }

    // ---- cancellation --------------------------------------------------------------

    /** A collector that goes away cancels the underlying call: the events it
     *  already took are all it gets, no failure surfaces for the abandonment,
     *  and the server sees its stream released mid-flight. */
    @Test
    fun cancellingTheCollectorCancelsTheCallAndSurfacesNoFailure() {
        val callCancelled = CountDownLatch(1)
        // accepted lands inside the first 64 bytes; the 4 s of trailing comments
        // are what only Call.cancel can release.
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

        val accepted = fixtureEvents("mvp/job-generated.sse")[0]
        assertEquals(listOf(accepted), seen)
        assertEquals("the abandoned lookup surfaced ${surfaced}", emptyList<Throwable>(), surfaced)
        assertTrue(
            "cancelling the collector never reached Call.cancel",
            callCancelled.await(5, TimeUnit.SECONDS),
        )
        assertEquals(2, server.requestCount)
    }

    private fun recordingCancellation(callCancelled: CountDownLatch): EventListener =
        object : EventListener() {
            override fun canceled(call: Call) {
                callCancelled.countDown()
            }
        }
}