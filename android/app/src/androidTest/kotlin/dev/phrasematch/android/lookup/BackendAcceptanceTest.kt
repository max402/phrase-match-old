package dev.phrasematch.android.lookup

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CompleteEvent
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.fixture.TestAppContainer
import dev.phrasematch.android.network.PhraseMatchClient
import java.net.HttpURLConnection
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-157 on device; the durable-job switch (#360): the shipped transport against
 * a real disposable backend.
 *
 * Every other instrumentation suite here drives a fixture server that answers with
 * recorded frames. This one has no fixture: `scripts/android-backend-acceptance.py`
 * starts the disposable PoC stack (its own PostgreSQL volume, the Boot JAR, the
 * packaged fake provider), maps the emulator's loopback port to the host port the
 * backend is listening on with `adb reverse --no-rebind`, and runs this single case
 * with the backend's URL as the `phraseMatchBackendUrl` instrumentation argument.
 * So the case exercises what no fixture can: the endpoint parser accepting a real
 * host, the installed cleartext policy permitting it, OkHttp crossing a reverse
 * route, the job exchange — `POST /api/v1/lookup-jobs` and the events stream that
 * follows — reading frames a Spring Boot process is actually writing, and the card
 * a real lookup persists — cache miss, provider generation, storage — read back a
 * second time as a stored hit under the same card id.
 *
 * With no `phraseMatchBackendUrl` in the instrumentation arguments the case skips
 * itself: an ordinary `connectedDebugAndroidTest` run supplies none, has no backend
 * behind the emulator's loopback, and must neither contact one nor fail. A supplied
 * but unusable URL is not a skip — it is a failure, because a run that meant to
 * exercise the transport and was pointed at nothing is exactly what that run needs
 * to hear about.
 *
 * Acceptance criteria:
 * - AC1 `GET /health` on the supplied endpoint answers 200 with `{"status":"ok"}`,
 *   and the job route the lookup exchange runs on is live: a submit with no
 *   device token is refused `401 job_unauthorized`, the contract's own
 *   pre-admission refusal, creating no job;
 * - AC2 the curated seed phrase is served `stored`, with `die Daumenschrauben
 *   anziehen` and `to tighten the screws` leading their respective targets;
 * - AC3 the generatable phrase is served `generated` with `aus einer Mücke einen
 *   Elefanten machen` and `to make a mountain out of a molehill`, and the same
 *   phrase again is served `stored` with the identical card UUID.
 */
@RunWith(AndroidJUnit4::class)
class BackendAcceptanceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val containers = mutableListOf<TestAppContainer>()
    private val databaseNames = mutableListOf<String>()

    /** The disposable backend's base URL, as the scenario passed it. Null when this
     *  run is an ordinary suite with no backend behind the emulator's loopback. */
    private val backendUrl: String? = InstrumentationRegistry.getArguments().getString(BACKEND_URL_ARGUMENT)

    @Before
    fun requireBackendUrl() {
        val url = backendUrl
        assumeTrue(
            "no $BACKEND_URL_ARGUMENT instrumentation argument: this case needs the disposable backend the " +
                "PoC harness starts, so it skips itself in an ordinary suite run " +
                "(ANDROID_SERIAL=emulator-5554 ./scripts/poc-smoke.sh scripts/android-backend-acceptance.py)",
            url != null,
        )
    }

    @After
    fun tearDown() {
        // Containers first: closing one ends its session's scope and releases its
        // database handles, which is what lets its file be deleted at all. A failed
        // close is rethrown rather than swallowed, so a leaked scope cannot hide behind
        // the next test.
        val closed = containers.map { runCatching { it.close() } }
        containers.clear()
        databaseNames.forEach { name ->
            runCatching { instrumentation.targetContext.getDatabasePath(name).delete() }
        }
        databaseNames.clear()
        closed.filter { it.isFailure }.forEach { throw it.exceptionOrNull()!! }
    }

    @Test
    fun healthStoredAndGeneratedAgainstBackend() {
        val supplied = requireNotNull(backendUrl) { "$BACKEND_URL_ARGUMENT disappeared between the skip check and the case" }
        val endpoint = BackendEndpoint.parse(supplied)
        val databaseName = "backend-acceptance-test-${UUID.randomUUID()}"
        databaseNames += databaseName
        val container = TestAppContainer(
            databaseName = databaseName,
            endpoint = endpoint,
            initiallyOffline = false,
        )
        containers += container

        // AC1 — the route works, and what answers on it is this backend.
        val health = requestHealth(endpoint)
        assertEquals(
            "GET ${healthUrl(endpoint)} answered ${health.status} with ${health.body}",
            HttpURLConnection.HTTP_OK,
            health.status,
        )
        val document = parseHealthBody(health)
        assertEquals("GET /health body is not a one-key status document: ${health.body}", 1, document.length())
        assertTrue("GET /health body carries no status key: ${health.body}", document.has("status"))
        assertEquals("GET /health did not report status ok: ${health.body}", "ok", document.optString("status"))

        // AC1 — the lookup surface the app runs on is the job route, and the
        // backend serves it: a submit with no device token is refused with the
        // contract's own pre-admission 401 job_unauthorized, creating no job.
        val probe = postSubmitWithoutToken(endpoint)
        assertEquals(
            "POST ${jobsUrl(endpoint)} answered ${probe.status} with ${probe.body}",
            HttpURLConnection.HTTP_UNAUTHORIZED,
            probe.status,
        )
        val probeDocument = parseJsonBody(probe)
        assertEquals(
            "the job route did not refuse a tokenless submit with job_unauthorized: ${probe.body}",
            "job_unauthorized",
            probeDocument.optString("code"),
        )

        val client = container.session.client

        // AC2 — the curated seed is already stored: no preview, and the curated variants.
        val seed = completedLookup(client, SEED_PHRASE, listOf("accepted", "complete"))
        assertEquals("the seed lookup was served from ${seed.servedFrom}", "stored", seed.servedFrom)
        assertLeadingVariant(seed.card, "de", SEED_GERMAN)
        assertLeadingVariant(seed.card, "en", SEED_ENGLISH)

        // AC3 — the one generatable phrase is generated on a fresh database, then stored.
        val generated = completedLookup(client, GENERATED_PHRASE, listOf("accepted", "preview", "complete"))
        assertEquals("the cold lookup was served from ${generated.servedFrom}", "generated", generated.servedFrom)
        assertLeadingVariant(generated.card, "de", GENERATED_GERMAN)
        assertLeadingVariant(generated.card, "en", GENERATED_ENGLISH)
        val generatedCardId = cardUuid(generated.card, "the generated lookup")

        val repeated = completedLookup(client, GENERATED_PHRASE, listOf("accepted", "complete"))
        assertEquals("the repeat lookup was served from ${repeated.servedFrom}", "stored", repeated.servedFrom)
        assertEquals(
            "the repeat lookup served a different card than the generation did",
            generatedCardId,
            cardUuid(repeated.card, "the stored repeat of the generated phrase"),
        )
        assertLeadingVariant(repeated.card, "de", GENERATED_GERMAN)
        assertLeadingVariant(repeated.card, "en", GENERATED_ENGLISH)
    }

    // ---- helpers ------------------------------------------------------------------

    /** One `GET /health`, off the instrumentation thread: the platform refuses network
     *  I/O on the main thread, and the reverse route is real network. */
    private fun requestHealth(endpoint: BackendEndpoint): HealthReading =
        request(endpoint, HEALTH_PATH, "GET", null)

    /** One `POST /api/v1/lookup-jobs` with no Authorization header, the probe that
     *  the job route the app's lookups run on is live on this backend. */
    private fun postSubmitWithoutToken(endpoint: BackendEndpoint): HealthReading =
        request(endpoint, JOBS_PATH, "POST", """{"phrase":"probe"}""")

    private fun request(
        endpoint: BackendEndpoint,
        path: String,
        method: String,
        body: String?,
    ): HealthReading = runBlocking {
        withContext(Dispatchers.IO) {
            val url = endpoint.baseUrl.newBuilder().addEncodedPathSegments(path).build()
            val connection = url.toUrl().openConnection() as HttpURLConnection
            connection.apply {
                requestMethod = method
                connectTimeout = REQUEST_TIMEOUT_MS
                readTimeout = REQUEST_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                if (body != null) {
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                }
            }
            try {
                if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                val stream = if (status in HttpURLConnection.HTTP_OK..399) connection.inputStream else connection.errorStream
                HealthReading(status, stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty())
            } finally {
                connection.disconnect()
            }
        }
    }

    /** The health route appended to the endpoint prefix, the way the shipped transport
     *  builds every path. */
    private fun healthUrl(endpoint: BackendEndpoint) =
        endpoint.baseUrl.newBuilder().addEncodedPathSegments(HEALTH_PATH).build()

    /** The job submit route appended to the endpoint prefix. */
    private fun jobsUrl(endpoint: BackendEndpoint) =
        endpoint.baseUrl.newBuilder().addEncodedPathSegments(JOBS_PATH).build()

    private fun parseHealthBody(health: HealthReading): JSONObject = parseJsonBody(health, "GET /health")

    private fun parseJsonBody(reading: HealthReading, label: String = "the request"): JSONObject =
        try {
            JSONObject(reading.body)
        } catch (broken: JSONException) {
            throw AssertionError("$label answered ${reading.status} with a body that is not JSON: ${reading.body}", broken)
        }

    /** One collected lookup: every event it carried, in order, and its terminal
     *  `complete`. A stream that ends in a typed failure throws here, which is the
     *  loud outcome the case wants. */
    private fun completedLookup(client: PhraseMatchClient, phrase: String, expectedKinds: List<String>): CompleteEvent {
        val events = runBlocking(Dispatchers.IO) { client.lookup(phrase).toList() }
        val kinds = events.map { event ->
            when (event) {
                is LookupEvent.Accepted -> "accepted"
                is LookupEvent.Preview -> "preview"
                is LookupEvent.Complete -> "complete"
                is LookupEvent.LookupError -> "lookup_error"
            }
        }
        assertEquals("looking up \"$phrase\" carried $kinds, expected $expectedKinds", expectedKinds, kinds)
        assertEquals(
            "looking up \"$phrase\" ended without exactly one terminal event: $kinds",
            1,
            events.count { event -> event is LookupEvent.Complete },
        )
        return events.filterIsInstance<LookupEvent.Complete>().single().result
    }

    /** The card's identity as the UUID the contract says it is. */
    private fun cardUuid(card: CardEnvelope, label: String): UUID =
        try {
            UUID.fromString(card.id)
        } catch (notAUuid: IllegalArgumentException) {
            throw AssertionError("$label names the card id \"${card.id}\", which is not a UUID", notAUuid)
        }

    /** The variant a user is meant to lead with, per the curated fixtures: the first
     *  entry of the named target. */
    private fun assertLeadingVariant(card: CardEnvelope, language: String, phrase: String) {
        val target = card.content.targets.firstOrNull { entry -> entry.language == language }
        assertNotNull("card ${card.id} carries no $language target: ${card.content.targets.map { t -> t.language }}", target)
        val leading = requireNotNull(target?.variants?.firstOrNull()) {
            "the $language target of card ${card.id} carries no variant"
        }
        assertEquals(
            "the leading $language variant of card ${card.id} is ${leading.phrase}",
            phrase,
            leading.phrase,
        )
    }

    /** The status and body of one health probe. */
    private data class HealthReading(val status: Int, val body: String)

    private companion object {
        /** The instrumentation argument the scenario supplies; absent means skip. */
        private const val BACKEND_URL_ARGUMENT = "phraseMatchBackendUrl"

        private const val HEALTH_PATH = "health"

        /** The durable job submit route the app's lookups run on (#360). */
        private const val JOBS_PATH = "api/v1/lookup-jobs"

        /** The corpus the disposable backend seeds and the packaged fake provider can
         *  generate, with the leading variants the curated fixtures give them. */
        private const val SEED_PHRASE = "Закручивание гаек"
        private const val SEED_GERMAN = "die Daumenschrauben anziehen"
        private const val SEED_ENGLISH = "to tighten the screws"
        private const val GENERATED_PHRASE = "делать из мухи слона"
        private const val GENERATED_GERMAN = "aus einer Mücke einen Elefanten machen"
        private const val GENERATED_ENGLISH = "to make a mountain out of a molehill"

        /** One JSON request's budget, the same value [ClientConfiguration] gives it. */
        private const val REQUEST_TIMEOUT_MS = 15_000
    }
}
