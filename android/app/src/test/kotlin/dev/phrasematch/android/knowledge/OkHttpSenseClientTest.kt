package dev.phrasematch.android.knowledge

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.newHttpClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// #259's OkHttp sense client against MockWebServer: every acceptance
// criterion is proved with the #151 projection fixture body — the contract
// test's pinned German projection, embedded here with its fixed ids — plus
// the strictness rules that keep a non-conformant body from decoding:
//
// - AC1: the fixture body decodes into a SenseProjection whose counterparts
//   are in the fixture's order and carry their edge and target sense ids,
//   served as exactly one GET under the configured prefix with the requested
//   target language;
// - AC2: a body missing a target sense id ends as ClientFailure.InvalidResponse;
// - AC3: a 404 ends as ClientFailure.Http with status 404.
//
// The served order is the fixture's, not a re-sort: the order-preservation
// test serves the two counterparts target-sense-id-descending, which no
// content-derived ordering could produce.

class OkHttpSenseClientTest {

    private lateinit var server: MockWebServer
    private lateinit var endpoint: BackendEndpoint

    // The contract test's pinned #151 fixture ids: the source sense, its two
    // approved German candidates, and the directed edges that project them.
    private val sourceSense = "11111111-1111-4111-8111-111111111111"
    private val deASense = "22222222-2222-4222-8222-222222222222"
    private val deBSense = "33333333-3333-4333-8333-333333333333"
    private val edgeToDeA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1"
    private val edgeToDeB = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2"

    private val counterpartA = """
        {
          "assertionId": "$edgeToDeA",
          "targetSenseId": "$deASense",
          "language": "de",
          "displayText": "Die Kette entlanggehen",
          "gloss": "jm entlang der Kette führen"
        }
    """.trimIndent()

    private val counterpartB = """
        {
          "assertionId": "$edgeToDeB",
          "targetSenseId": "$deBSense",
          "language": "de",
          "displayText": "Den Pfad weisen",
          "gloss": "den Weg anzeigen"
        }
    """.trimIndent()

    /** The #353 version-2 fixture body: the German projection the store
     *  serves for the source sense, with the sense's stored revision and
     *  gloss and the two de candidates in the served order. */
    private val fixtureBody: String = """
        {
          "schemaVersion": 2,
          "senseId": "$sourceSense",
          "targetLanguage": "de",
          "revision": 1,
          "gloss": "to lead someone along a physical chain or path",
          "counterparts": [
            $counterpartA,
            $counterpartB
          ]
        }
    """.trimIndent()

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

    private fun client(endpoint: BackendEndpoint = this.endpoint): OkHttpSenseClient {
        val configuration = ClientConfiguration(endpoint)
        return OkHttpSenseClient(configuration, newHttpClient(configuration))
    }

    private fun projectionResponse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun takeRequest(): RecordedRequest =
        server.takeRequest(10, TimeUnit.SECONDS)
            ?: throw AssertionError("no request reached the server within 10s")

    /** The recorded request's URL; a recorded request always carries one. */
    private val RecordedRequest.url: okhttp3.HttpUrl
        get() = requestUrl ?: throw AssertionError("the recorded request carries no URL")

    // ---- AC1: the fixture decodes in the fixture's order ------------------------

    @Test
    fun fixtureDecodesInRankOrder() = runBlocking {
        server.enqueue(projectionResponse(fixtureBody))

        val projection = client().sense(sourceSense, "de")

        // One exact GET under the configured prefix, with the requested
        // target language.
        val recorded = takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/pm/api/v2/senses/$sourceSense", recorded.url.encodedPath)
        assertEquals("de", recorded.url.queryParameter("targetLanguage"))

        assertEquals(2, projection.schemaVersion)
        assertEquals(sourceSense, projection.senseId)
        assertEquals("de", projection.targetLanguage)

        // #353's version-2 additions: the requested sense's stored revision
        // and gloss decode into the projection.
        assertEquals(1, projection.revision)
        assertEquals("to lead someone along a physical chain or path", projection.gloss)

        // The counterparts arrive in the fixture's order — array position is
        // rank — each carrying its stable directed edge and target sense id.
        val counterparts = projection.counterparts
        assertEquals(2, counterparts.size)

        assertEquals(edgeToDeA, counterparts[0].assertionId)
        assertEquals(deASense, counterparts[0].targetSenseId)
        assertEquals("de", counterparts[0].language)
        assertEquals("Die Kette entlanggehen", counterparts[0].displayText)
        assertEquals("jm entlang der Kette führen", counterparts[0].gloss)

        assertEquals(edgeToDeB, counterparts[1].assertionId)
        assertEquals(deBSense, counterparts[1].targetSenseId)
        assertEquals("de", counterparts[1].language)
        assertEquals("Den Pfad weisen", counterparts[1].displayText)
        assertEquals("den Weg anzeigen", counterparts[1].gloss)
    }

    /** The served order is the array's, not a re-sort: the same two
     *  counterparts served target-sense-id-descending decode back in that
     *  descending order, which no content-derived ordering could produce. */
    @Test
    fun servedOrderIsPreservedEvenWhenNotIdAscending() = runBlocking {
        val descending = """
            {
              "schemaVersion": 2,
              "senseId": "$sourceSense",
              "targetLanguage": "de",
              "revision": 1,
              "gloss": "to lead someone along a physical chain or path",
              "counterparts": [
                $counterpartB,
                $counterpartA
              ]
            }
        """.trimIndent()
        server.enqueue(projectionResponse(descending))

        val projection = client().sense(sourceSense, "de")

        assertEquals(
            listOf(deBSense, deASense),
            projection.counterparts.map { it.targetSenseId },
        )
        assertNotNull(takeRequest())
    }

    // ---- AC2: a missing target sense id is an invalid response -------------------

    @Test
    fun missingSenseIdIsInvalid() = runBlocking {
        // The first counterpart without its targetSenseId key.
        val withoutTargetSenseId = counterpartA.replace("\"targetSenseId\": \"$deASense\",", "")
        val body = fixtureBody.replace(counterpartA, withoutTargetSenseId)
        server.enqueue(projectionResponse(body))

        val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
        assertNotNull(takeRequest())
    }

    // ---- GH-354: a malformed sense id never reaches the server ----------------------

    /** The id the path rule guards against: unchecked, `../history` would
     *  change the route. The precondition refuses it before the request —
     *  SerializationException, and the server receives 0 requests. */
    @Test
    fun malformedSenseIdSendsNoRequest() = runBlocking {
        val failure = runCatching { client().sense("../history", "de") }.exceptionOrNull()
        assertTrue("expected a SerializationException, was: $failure", failure is SerializationException)
        assertEquals(0, server.requestCount)
    }

    // ---- AC3: a 404 is ClientFailure.Http with status 404 --------------------------

    @Test
    fun notFoundIsHttp404() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"code":"not_found","message":"no stored sense is filed under the id \"$sourceSense\"","retryable":false}"""
                )
        )

        val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
        assertEquals(
            ClientFailure.Http(404, ApiError("not_found", "no stored sense is filed under the id \"$sourceSense\"", false)),
            failure,
        )
        assertEquals(1, server.requestCount)
    }

    // ---- the strictness rules around the fixture -----------------------------------

    /** A property this contract does not publish is a violation, not a
     *  forward-compatible extra. */
    @Test
    fun unknownPropertyIsInvalid() = runBlocking {
        val body = fixtureBody.replace("\"schemaVersion\": 2,", "\"schemaVersion\": 2,\n  \"extra\": true,")
        server.enqueue(projectionResponse(body))

        val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    /** The echoed sense and target must be the requested ones. */
    @Test
    fun foreignEchoedIdentityIsInvalid() = runBlocking {
        val body = fixtureBody.replace("\"senseId\": \"$sourceSense\"", "\"senseId\": \"$deASense\"")
        server.enqueue(projectionResponse(body))

        val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    /** A shape this contract's version does not admit is refused — the
     *  version-1 shape and any future version alike. */
    @Test
    fun futureSchemaVersionIsInvalid() = runBlocking {
        for (version in listOf(1, 3)) {
            val body = fixtureBody.replace("\"schemaVersion\": 2,", "\"schemaVersion\": $version,")
            server.enqueue(projectionResponse(body))

            val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
            assertSame(ClientFailure.InvalidResponse, failure)
        }
    }

    /** A string-quoted schemaVersion is a type error: the contract types it
     *  an unquoted integer. */
    @Test
    fun quotedSchemaVersionIsInvalid() = runBlocking {
        val body = fixtureBody.replace("\"schemaVersion\": 2,", "\"schemaVersion\": \"2\",")
        server.enqueue(projectionResponse(body))

        val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    // ---- #353: the version-2 revision and gloss rules -----------------------------

    /** The revision and gloss keys are required: a body without either is a
     *  violation, not a defaulted document. */
    @Test
    fun missingRevisionOrGlossIsInvalid() = runBlocking {
        for (key in listOf("\"revision\": 1,", "\"gloss\": \"to lead someone along a physical chain or path\",")) {
            val body = fixtureBody.replace(key, "")
            server.enqueue(projectionResponse(body))

            val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
            assertSame(ClientFailure.InvalidResponse, failure)
        }
    }

    /** The revision is a strict unquoted integer with the schema's minimum:
     *  a quoted revision and revision 0 are both violations. */
    @Test
    fun badRevisionIsInvalid() = runBlocking {
        val cases = listOf(
            fixtureBody.replace("\"revision\": 1,", "\"revision\": \"1\","),
            fixtureBody.replace("\"revision\": 1,", "\"revision\": 0,"),
        )
        for (body in cases) {
            server.enqueue(projectionResponse(body))

            val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
            assertSame(ClientFailure.InvalidResponse, failure)
        }
    }

    /** The sense gloss is bound like every other note: an empty gloss is a
     *  violation. */
    @Test
    fun emptyGlossIsInvalid() = runBlocking {
        val body = fixtureBody.replace(
            "\"gloss\": \"to lead someone along a physical chain or path\",",
            "\"gloss\": \"\",",
        )
        server.enqueue(projectionResponse(body))

        val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    /** A non-UUID id is not a stored id this contract serves. */
    @Test
    fun nonUuidAssertionIdIsInvalid() = runBlocking {
        val body = fixtureBody.replace("\"assertionId\": \"$edgeToDeA\"", "\"assertionId\": \"not-a-uuid\"")
        server.enqueue(projectionResponse(body))

        val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    /** An undecodable success body violates the contract. */
    @Test
    fun undecodableBodyIsInvalid() = runBlocking {
        server.enqueue(projectionResponse("this is not one projection document"))

        val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
        assertSame(ClientFailure.InvalidResponse, failure)
    }

    /** A redirect is a verdict, never a second request: the client reports
     *  the 3xx and follows nothing. */
    @Test
    fun redirectIsReportedAndNeverFollowed() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "/pm/elsewhere")
        )

        val failure = runCatching { client().sense(sourceSense, "de") }.exceptionOrNull()
        assertEquals(ClientFailure.Http(302, null), failure)

        val recorded = takeRequest()
        assertEquals("GET", recorded.method)
        // The redirect target was never requested: exactly one call.
        assertEquals(1, server.requestCount)
    }
}
