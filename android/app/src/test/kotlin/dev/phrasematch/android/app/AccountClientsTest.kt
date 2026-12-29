package dev.phrasematch.android.app

import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.IdentityClient
import dev.phrasematch.android.account.IssuedNonce
import dev.phrasematch.android.account.IssuedSession
import dev.phrasematch.android.account.CurrentSession
import dev.phrasematch.android.account.SessionCredentialStore
import dev.phrasematch.android.account.StoredSession
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.DeviceTokenStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The production account clients (ticket #398): `lookupClient` over a
 *  stored live account session submits to `/api/v1/lookup-jobs` with the
 *  device-token Bearer and the account credential, and `identityClient`
 *  carries the device token on the Google routes. */
class AccountClientsTest {

    private lateinit var server: MockWebServer
    private lateinit var endpoint: BackendEndpoint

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

    @Test
    fun signedInLookupIsSubmittedAsAJobWithBothCredentials() = runBlocking {
        // AC20 (#398): the client built by `lookupClient` over a stored
        // live account session submits to /api/v1/lookup-jobs with the
        // device-token Bearer and that account credential.
        val store = InMemorySessionStore()
        store.write(
            endpoint.backendKey,
            StoredSession(
                principalId = "22222222-2222-2222-2222-222222222222",
                credential = "acct-1",
                expiresAt = "2027-06-01T00:00:00Z",
                isAccount = true,
            ),
        )
        val manager = AccountSessionManager(
            backendKey = endpoint.backendKey,
            client = UnusedIdentityClient,
            store = store,
        )
        val subject = lookupClient(
            ClientConfiguration(endpoint),
            manager,
            FakeDeviceTokenStore("dt"),
        )

        server.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setHeader("Content-Type", "application/json")
                .setBody(FixtureLoader.text("mvp/job-submit.json")),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(Buffer().writeUtf8(streamBody("mvp/job-generated.sse"))),
        )

        val events = mutableListOf<LookupEvent>()
        withTimeout(30_000) { subject.lookup("делать из мухи слона").collect { events.add(it) } }

        assertTrue(events.last() is LookupEvent.Complete)
        assertEquals(2, server.requestCount)
        val submit = server.takeRequest(10, TimeUnit.SECONDS)
            ?: throw AssertionError("no submit reached the server")
        assertEquals("POST", submit.method)
        assertEquals("/pm/api/v1/lookup-jobs", submit.requestUrl?.encodedPath)
        assertEquals("Bearer dt", submit.getHeader("Authorization"))
        assertEquals("acct-1", submit.getHeader("X-Session-Credential"))
        val eventsRequest = server.takeRequest(10, TimeUnit.SECONDS)
            ?: throw AssertionError("no events request reached the server")
        assertEquals("Bearer dt", eventsRequest.getHeader("Authorization"))
        assertNull(eventsRequest.getHeader("X-Session-Credential"))
    }

    /** The fixture's frames, comment lines dropped, every frame
     *  terminated by its blank line — the same bytes the client tests
     *  stream. */
    private fun streamBody(name: String): String =
        FixtureLoader.text(name)
            .lines()
            .filterNot { it.startsWith(":") }
            .joinToString("\n")
            .split("\n\n")
            .filter { it.isNotEmpty() }
            .map { "$it\n\n" }
            .joinToString("")

    private class InMemorySessionStore : SessionCredentialStore {
        private val sessions = HashMap<String, StoredSession>()

        override suspend fun read(backendKey: String): StoredSession? = sessions[backendKey]

        override suspend fun write(backendKey: String, session: StoredSession) {
            sessions[backendKey] = session
        }

        override suspend fun clear(backendKey: String) {
            sessions.remove(backendKey)
        }
    }

    private class FakeDeviceTokenStore(private val token: String) : DeviceTokenStore {
        override suspend fun token(): String = token
    }

    /** The account session's identity client is never called by the
     *  lookup under test: the credential comes from the store. */
    private object UnusedIdentityClient : IdentityClient {
        override suspend fun createAnonymous(): IssuedSession = error("unused")
        override suspend fun current(credential: String): CurrentSession = error("unused")
        override suspend fun googleNonce(credential: String): IssuedNonce = error("unused")
        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession =
            error("unused")

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession =
            error("unused")

        override suspend fun deleteAccount(credential: String): Unit = error("unused")
    }
}
