package dev.phrasematch.android.network

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.contract.WireJson
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// The revision-aware JSON transport against MockWebServer (GH-126): every
// acceptance criterion is proved with exact call counts and recorded request
// bytes — AC1 prefix preservation on all three routes, AC2 the verbatim
// before cursor and the 1…100 limit rejection, AC3 identity and ETag
// verification, AC4 the stale save as exactly one PUT with no follow-up GET,
// AC5 coroutine cancellation reaching Call.cancel — plus the status mapping
// (412, redirect, retryable, error envelopes), the timeout, the shared
// client's no-redirect/no-cache/no-retry configuration, the one-shot PUT
// body, and the ClientConfiguration deadline rules.

class JsonCardTransportTest {

    private lateinit var server: MockWebServer
    private lateinit var endpoint: BackendEndpoint

    private val cardId: UUID = UUID.fromString("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45")
    private val otherId: UUID = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d")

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

    private fun transport(
        endpoint: BackendEndpoint = this.endpoint,
        requestDeadline: Duration = 15.seconds,
        eventListener: EventListener? = null,
    ): JsonCardTransport {
        val configuration = ClientConfiguration(endpoint, requestDeadline = requestDeadline)
        val client = newHttpClient(configuration)
        val observed = eventListener?.let { listener ->
            client.newBuilder().eventListenerFactory { listener }.build()
        } ?: client
        return JsonCardTransport(configuration, observed)
    }

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(10, TimeUnit.SECONDS)
            ?: throw AssertionError("no request reached the server within 10s")

    /** The recorded request's URL; a recorded request always carries one. */
    private val RecordedRequest.url: okhttp3.HttpUrl
        get() = requestUrl ?: throw AssertionError("the recorded request carries no URL")

    private fun seedContent(): CardContent =
        WireJson.decodeContent(FixtureLoader.text("seed/tighten-screws.json"))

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

    private fun errorResponse(status: Int, body: String): MockResponse = MockResponse()
        .setResponseCode(status)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun slowCardResponse(): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody("x".repeat(4000))
        .throttleBody(1, 5, TimeUnit.MILLISECONDS)

    // ---- AC1: the configured prefix is preserved on every route ----------------

    @Test
    fun historyRequestPreservesConfiguredPrefix() = runBlocking {
        server.enqueue(historyResponse())
        val page = transport().history("test-credential", 20, null)

        val recorded = takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/pm/api/v1/history", recorded.url.encodedPath)
        assertEquals("20", recorded.url.queryParameter("limit"))
        assertNull(recorded.url.queryParameter("before"))
        // The fixture page decodes and its decimal cursor survives verbatim.
        assertEquals(2, page.items.size)
        assertEquals("9007199254740993", page.nextBefore)
        assertEquals("9007199254740997", page.items.first().id)
    }

    // AC12 (feature 3): the account credential rides as a Bearer header.
    @Test
    fun historySendsTheAccountCredential() = runBlocking {
        server.enqueue(historyResponse())
        transport().history("acct-credential-42", 20, null)

        assertEquals(
            "Bearer acct-credential-42",
            takeRequest().getHeader("Authorization"),
        )
    }

    @Test
    fun fetchCardRequestPreservesConfiguredPrefix() = runBlocking {
        server.enqueue(cardResponse(3))
        val fetched = transport().fetchCard(cardId)

        val recorded = takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/pm/api/v1/cards/$cardId", recorded.url.encodedPath)
        assertEquals(3L, fetched.card.revision)
        assertEquals("\"3\"", fetched.etag)
    }

    @Test
    fun saveCardSendsTheExactPutUnderThePrefix() = runBlocking {
        server.enqueue(cardResponse(4))
        val content = seedContent()
        val fetched = transport().saveCard(cardId, content, 3)

        val recorded = takeRequest()
        assertEquals("PUT", recorded.method)
        assertEquals("/pm/api/v1/cards/$cardId", recorded.url.encodedPath)
        assertEquals("\"3\"", recorded.getHeader("If-Match"))
        assertEquals("application/json", recorded.getHeader("Content-Type"))
        assertEquals(String(WireJson.encodeContent(content)), recorded.body.readUtf8())
        assertEquals(4L, fetched.card.revision)
        assertEquals("\"4\"", fetched.etag)
    }

    @Test
    fun everyRouteWorksWithoutAPrefix() = runBlocking {
        val root = BackendEndpoint.parse(server.url("/").toString())
        server.enqueue(historyResponse())
        server.enqueue(cardResponse(3))

        transport(endpoint = root).history("test-credential", 20, null)
        assertEquals("/api/v1/history", takeRequest().url.encodedPath)

        transport(endpoint = root).fetchCard(cardId)
        assertEquals("/api/v1/cards/$cardId", takeRequest().url.encodedPath)
    }

    // ---- AC2: the cursor travels exactly; limits are bounded -------------------

    @Test
    fun beforeCursorTravelsExactly() = runBlocking {
        server.enqueue(historyResponse())
        transport().history("test-credential", 20, "00009007199254740997")

        val recorded = takeRequest()
        // The decimal cursor is never round-tripped through a binary integer:
        // leading zeros and precision past 2^53 survive the transport verbatim.
        assertEquals("limit=20&before=00009007199254740997", recorded.url.encodedQuery)
    }

    @Test
    fun limitsOutsideOneToHundredAreRejectedWithoutARequest() {
        val subject = transport()
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { subject.history("test-credential", 0, null) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { subject.history("test-credential", 101, null) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { subject.history("test-credential", -1, null) }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun limitBoundsOneAndHundredAreAccepted() = runBlocking {
        server.enqueue(historyResponse())
        server.enqueue(historyResponse())
        val subject = transport()

        subject.history("test-credential", 1, null)
        assertEquals("1", takeRequest().url.queryParameter("limit"))

        subject.history("test-credential", 100, null)
        assertEquals("100", takeRequest().url.queryParameter("limit"))
    }

    // ---- AC3: identity and ETag are verified -----------------------------------

    @Test
    fun fetchCardRejectsAForeignCardIdentity() = runBlocking {
        server.enqueue(cardResponse(3, id = otherId.toString()))
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    @Test
    fun saveCardVerifiesTheReturnedIdentity() = runBlocking {
        server.enqueue(cardResponse(4, id = otherId.toString()))
        val failure = runCatching {
            transport().saveCard(cardId, seedContent(), 3)
        }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    @Test
    fun weakETagIsRejected() = runBlocking {
        server.enqueue(cardResponse(3, etag = "W/\"3\""))
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    @Test
    fun missingETagIsRejected() = runBlocking {
        server.enqueue(cardResponse(3, etag = null))
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    @Test
    fun etagNamingADifferentRevisionIsRejected() = runBlocking {
        server.enqueue(cardResponse(3, etag = "\"4\""))
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    @Test
    fun paddedETagIsRejected() = runBlocking {
        server.enqueue(cardResponse(3, etag = "\"03\""))
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    @Test
    fun undecodableSuccessBodyIsInvalidResponse() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("this is not one card envelope")
        )
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    // ---- AC4: a stale save is exactly one PUT, no follow-up GET -----------------

    @Test
    fun staleSavePerformsExactlyOnePutAndNoSubsequentGet() = runBlocking {
        server.enqueue(
            errorResponse(
                412,
                """{"code":"stale_revision","message":"the card is now at revision 7","retryable":false}""",
            )
        )
        val failure = runCatching {
            transport().saveCard(cardId, seedContent(), 3)
        }.exceptionOrNull()

        assertSame(ClientFailure.Conflict, failure)
        val recorded = takeRequest()
        assertEquals("PUT", recorded.method)
        assertEquals("\"3\"", recorded.getHeader("If-Match"))
        // saveCard has already returned: no second request can be in flight,
        // and none arrives.
        assertEquals(1, server.requestCount)
    }

    // ---- status mapping ----------------------------------------------------------

    @Test
    fun notFoundMapsToHttpWithTheDecodedEnvelopeError() = runBlocking {
        server.enqueue(
            errorResponse(404, """{"code":"not_found","message":"no card is stored","retryable":false}""")
        )
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertEquals(
            ClientFailure.Http(404, ApiError("not_found", "no card is stored", false)),
            failure,
        )
    }

    @Test
    fun nonConformantErrorBodyYieldsANullError() = runBlocking {
        server.enqueue(errorResponse(400, "<html>not the envelope</html>"))
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertEquals(ClientFailure.Http(400, null), failure)
    }

    @Test
    fun unrecognizedErrorCodeYieldsANullError() = runBlocking {
        server.enqueue(
            errorResponse(400, """{"code":"not_a_contract_code","message":"x","retryable":false}""")
        )
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertEquals(ClientFailure.Http(400, null), failure)
    }

    @Test
    fun redirectIsReportedAndNeverFollowed() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "/pm/elsewhere")
        )
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()

        assertEquals(ClientFailure.Http(302, null), failure)
        val recorded = takeRequest()
        assertEquals("GET", recorded.method)
        // The redirect target was never requested: exactly one call.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun connectionClosedBeforeAnyResponseIsDisconnected() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()
        assertSame(ClientFailure.Disconnected, failure)
    }

    @Test
    fun retryableStatusIsNotRetried() = runBlocking {
        server.enqueue(
            errorResponse(503, """{"code":"busy","message":"slow down","retryable":true}""")
        )
        val failure = runCatching { transport().fetchCard(cardId) }.exceptionOrNull()

        assertEquals(ClientFailure.Http(503, ApiError("busy", "slow down", true)), failure)
        takeRequest()
        // retryable is a hint for the caller, not a reason for the transport
        // to transmit twice.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun saveIsNotRetransmittedOnAnImmediateRetryAfter() = runBlocking {
        server.enqueue(
            errorResponse(503, """{"code":"busy","message":"slow down","retryable":true}""")
                .addHeader("Retry-After", "0")
        )
        val failure = runCatching {
            transport().saveCard(cardId, seedContent(), 3)
        }.exceptionOrNull()

        assertEquals(ClientFailure.Http(503, ApiError("busy", "slow down", true)), failure)
        assertEquals(1, server.requestCount)
    }

    // ---- the deadline ---------------------------------------------------------------

    @Test
    fun slowResponseTimesOut() = runBlocking {
        // 4000 bytes at one byte per 5 ms is ~20 s; the deadline is 300 ms.
        server.enqueue(slowCardResponse())
        val failure = runCatching {
            transport(requestDeadline = 300.milliseconds).fetchCard(cardId)
        }.exceptionOrNull()

        assertSame(ClientFailure.Timeout, failure)
        assertNotNull(takeRequest())
        assertEquals(1, server.requestCount)
    }

    // ---- AC5: cancellation closes the active operation -------------------------------

    @Test
    fun cancellationReachesCallCancelAndEndsTheOperation() = runBlocking {
        val callCancelled = CountDownLatch(1)
        val listener = object : EventListener() {
            override fun canceled(call: Call) {
                callCancelled.countDown()
            }
        }
        server.enqueue(slowCardResponse())
        // Dispatchers.Default so the job actually starts while this thread
        // blocks on takeRequest(): runBlocking's confined loop cannot run it.
        val job = launch(Dispatchers.Default) {
            transport(requestDeadline = 30.seconds, eventListener = listener).fetchCard(cardId)
        }

        // The request reached the server and the response body is streaming.
        assertNotNull(takeRequest())
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertTrue(
            "cancelling the coroutine never reached Call.cancel",
            callCancelled.await(5, TimeUnit.SECONDS),
        )
        // The cancelled operation sent nothing further.
        assertEquals(1, server.requestCount)
    }

    // ---- the shared client and the one-shot body --------------------------------------

    @Test
    fun sharedClientDisablesRedirectsCacheAndRetries() {
        val configuration = ClientConfiguration(endpoint)
        val client = newHttpClient(configuration)

        assertEquals(false, client.followRedirects)
        assertEquals(false, client.followSslRedirects)
        assertEquals(false, client.retryOnConnectionFailure)
        assertNull(client.cache)
        // The JSON client's call timeout is its request deadline …
        assertEquals(15_000, client.callTimeoutMillis)
        assertEquals(15_000, client.connectTimeoutMillis)
        assertEquals(15_000, client.readTimeoutMillis)
        assertEquals(15_000, client.writeTimeoutMillis)
        // … and the streaming client built from the same configuration takes
        // the independent lookup deadline instead.
        val streaming = newHttpClient(configuration, configuration.lookupDeadline)
        assertEquals(120_000, streaming.callTimeoutMillis)
        assertEquals(120_000, streaming.connectTimeoutMillis)
        assertEquals(120_000, streaming.readTimeoutMillis)
        assertEquals(120_000, streaming.writeTimeoutMillis)
    }

    @Test
    fun oneShotBodyWritesExactlyOnce() {
        val bytes = WireJson.encodeContent(seedContent())
        val body = OneShotJsonBody(bytes)

        assertEquals(bytes.size.toLong(), body.contentLength())
        assertEquals("application/json", body.contentType().toString())

        val transmitted = Buffer()
        body.writeTo(transmitted)
        assertEquals(bytes.size.toLong(), transmitted.size)
        assertEquals(String(bytes), transmitted.readUtf8())

        // A follow-up transmission is refused, not resent.
        assertThrows(IOException::class.java) { body.writeTo(Buffer()) }
    }

    // ---- ClientConfiguration deadlines --------------------------------------------------

    @Test
    fun defaultDeadlinesAreTheMobileValues() {
        val configuration = ClientConfiguration(endpoint)
        assertEquals(120.seconds, configuration.lookupDeadline)
        assertEquals(15.seconds, configuration.requestDeadline)
    }

    @Test
    fun deadlinesAreIndependentBudgets() {
        val configuration = ClientConfiguration(endpoint, lookupDeadline = 1.seconds)
        assertEquals(1.seconds, configuration.lookupDeadline)
        assertEquals(15.seconds, configuration.requestDeadline)
    }

    @Test
    fun deadlinesMustBeFiniteAndPositive() {
        // A kotlin.time.Duration value cannot be NaN, so the non-finite and
        // non-positive rejections are zero, a negative, and both infinities.
        val invalid = listOf(
            Duration.ZERO,
            (-1).seconds,
            Duration.INFINITE,
            -Duration.INFINITE,
        )
        for (deadline in invalid) {
            assertThrows(IllegalArgumentException::class.java) {
                ClientConfiguration(endpoint, lookupDeadline = deadline)
            }
            assertThrows(IllegalArgumentException::class.java) {
                ClientConfiguration(endpoint, requestDeadline = deadline)
            }
        }
    }
}