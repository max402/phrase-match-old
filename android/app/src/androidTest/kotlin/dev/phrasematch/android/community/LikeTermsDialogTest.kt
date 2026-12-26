package dev.phrasematch.android.community

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.CurrentSession
import dev.phrasematch.android.account.IdentityClient
import dev.phrasematch.android.account.IssuedNonce
import dev.phrasematch.android.account.IssuedSession
import dev.phrasematch.android.account.SessionCredentialStore
import dev.phrasematch.android.account.StoredSession
import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.newHttpClient
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #381 on device: a like refused for missing terms raises the shared
 * development-terms dialog, and accepting the terms accepts dev-1 and sends
 * the like the writer intended once.
 *
 * The host below is the app's own wiring: a Like button that starts
 * [LikeTermsFlow], the production [DevelopmentTermsDialog] bound to the
 * flow's state, and the production [OkHttpCommunityClient] over MockWebServer
 * on 127.0.0.1 — so the copy, the controls and the HTTP trace under test are
 * the ones the frozen Like button (#262) will use. The live-credential check
 * is the real one: the session manager's own [AccountSessionManager
 * .accountCredential] against a seeded, live account session.
 *
 * Acceptance criterion proved here:
 * - AC2: refusedLikeShowsTheSharedTermsDialogAndReplaysOnce — tapping Like
 *   (twice: a repeated start while the operation is pending sends nothing)
 *   finds the existing terms copy and the Accept action, and the recorded
 *   trace is PUT A, POST dev-1, PUT A with the same credential, followed by
 *   delivery of the server's returned liked state and count — and nothing
 *   else, within a bounded quiet window after the last expected request.
 */
@RunWith(AndroidJUnit4::class)
class LikeTermsDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun refusedLikeShowsTheSharedTermsDialogAndReplaysOnce() {
        val server = MockWebServer()
        // Bound to the loopback literal, so the endpoint BackendEndpoint
        // parses is the 127.0.0.1 http the device's cleartext policy allows.
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            // The refused like, the acceptance, and the replay's answer.
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"code":"terms_required","message":"contributing to the community requires accepting the terms first","retryable":false}"""),
            )
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"liked":true,"count":3}"""),
            )

            val endpoint = BackendEndpoint.parse(server.url("/pm").toString())
            val configuration = ClientConfiguration(endpoint)
            val store = SeededSessionStore(StoredSession(ACCOUNT_PRINCIPAL, CREDENTIAL, EXPIRY, isAccount = true))
            val manager = AccountSessionManager(BACKEND_KEY, ThrowingIdentityClient, store)
            val client = OkHttpCommunityClient(configuration, manager, newHttpClient(configuration))

            val delivered = CopyOnWriteArrayList<Pair<String, LikeState>>()
            lateinit var hostedFlow: LikeTermsFlow

            composeRule.setContent {
                val scope = rememberCoroutineScope()
                val flow = remember(scope) {
                    LikeTermsFlow(
                        scope = scope,
                        client = client,
                        isCurrentCredential = { credential -> manager.accountCredential() == credential },
                        onResult = { variantId, likeState -> delivered += variantId to likeState },
                    )
                }
                hostedFlow = flow
                val state by flow.state.collectAsState()
                val terms = state as? LikeTermsState.AwaitingTerms
                Column(Modifier.padding(16.dp)) {
                    Button(
                        onClick = { flow.start(VARIANT_ID, CREDENTIAL) },
                        modifier = Modifier.testTag("like.button"),
                    ) { Text("Like") }
                    // The dialog stays up while the acceptance is in flight.
                    if (terms != null || state is LikeTermsState.Accepting) {
                        // The production dialog, bound to the flow exactly the
                        // way the Like button's host binds it.
                        DevelopmentTermsDialog(
                            sending = state is LikeTermsState.Accepting,
                            failure = terms?.failure,
                            onAccept = { flow.acceptTerms() },
                            onDismiss = { flow.dismissTerms() },
                        )
                    }
                    delivered.lastOrNull()?.second?.let { like ->
                        Text(
                            text = "liked=${like.liked} count=${like.count}",
                            modifier = Modifier.testTag("like.result"),
                        )
                    }
                }
            }

            // The refused like raises the shared dialog: the tap is the
            // host's only act, and a second tap while the operation is
            // pending sends nothing.
            composeRule.onNodeWithTag("like.button").performClick()
            composeRule.onNodeWithTag("like.button").performClick()

            composeRule.waitUntil(TIMEOUT_MS) {
                composeRule.onAllNodesWithTag("terms.dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("terms.dialog").assertIsDisplayed()
            composeRule.onNodeWithTag("terms.text").assertIsDisplayed()
            composeRule.onNodeWithText(DEVELOPMENT_TERMS_TEXT).assertIsDisplayed()
            composeRule.onNodeWithTag("terms.accept").assertIsDisplayed().assertIsEnabled()
            composeRule.onNodeWithTag("terms.cancel").assertIsDisplayed()

            // Accepting accepts dev-1 and replays the like once; the
            // acceptance is parked in flight only as long as the device
            // needs, so the delivery is awaited before any trace assertion.
            composeRule.onNodeWithTag("terms.accept").performClick()
            composeRule.waitUntil(TIMEOUT_MS) { delivered.size == 1 }

            // The complete HTTP trace: PUT A, POST dev-1, PUT A — every
            // request carrying the initiating credential.
            val firstPut = takeRequest(server)
            assertEquals("PUT", firstPut.method)
            assertEquals("/pm/api/v1/variants/$VARIANT_ID/like", firstPut.requestUrl!!.encodedPath)
            assertEquals("Bearer $CREDENTIAL", firstPut.getHeader("Authorization"))

            val acceptance = takeRequest(server)
            assertEquals("POST", acceptance.method)
            assertEquals("/pm/api/v1/terms/acceptance", acceptance.requestUrl!!.encodedPath)
            assertEquals("Bearer $CREDENTIAL", acceptance.getHeader("Authorization"))
            assertEquals("""{"termsId":"dev-1"}""", acceptance.body.readUtf8())
            assertEquals("application/json", acceptance.getHeader("Content-Type"))

            val replay = takeRequest(server)
            assertEquals("PUT", replay.method)
            assertEquals("/pm/api/v1/variants/$VARIANT_ID/like", replay.requestUrl!!.encodedPath)
            assertEquals("Bearer $CREDENTIAL", replay.getHeader("Authorization"))

            assertEquals("one PUT, one acceptance, one replay — and nothing more", 3, server.requestCount)

            // The delivered like is the server's returned state and count,
            // and it is on the host's screen.
            assertEquals(VARIANT_ID to LikeState(liked = true, count = 3), delivered[0])
            composeRule.onNodeWithTag("like.result").assertIsDisplayed()
            assertEquals("liked=true count=3", textOf("like.result"))

            // The flow is Idle again and the dialog is answered.
            composeRule.runOnIdle {
                assertEquals(LikeTermsState.Idle, hostedFlow.state.value)
            }

            // A bounded quiet window: no repeated or retired operation sent
            // anything after the replay.
            assertNull("nothing follows the replay", server.takeRequest(QUIET_WINDOW_SECONDS, TimeUnit.SECONDS))
        } finally {
            server.shutdown()
        }
    }

    // ---- harness -----------------------------------------------------------------

    /** The text the node carrying [tag] announces, read from the unmerged
     *  tree. */
    private fun textOf(tag: String): String {
        val config: SemanticsConfiguration =
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true)[0]
                .fetchSemanticsNode().config
        return config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
    }

    private fun takeRequest(server: MockWebServer): RecordedRequest =
        server.takeRequest(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            ?: throw AssertionError("no request reached the server within ${TIMEOUT_SECONDS}s")

    /** The session store holding the one live account session; the flow's
     *  live-credential check reads it through the real session manager. */
    private class SeededSessionStore(initial: StoredSession) : SessionCredentialStore {
        private var stored: StoredSession? = initial
        override suspend fun read(backendKey: String): StoredSession? = stored
        override suspend fun write(backendKey: String, session: StoredSession) {
            stored = session
        }

        override suspend fun clear(backendKey: String) {
            stored = null
        }
    }

    /** The identity routes the like flow never walks. */
    private object ThrowingIdentityClient : IdentityClient {
        override suspend fun createAnonymous(): IssuedSession =
            throw UnsupportedOperationException("the seeded session is never replaced")

        override suspend fun current(credential: String): CurrentSession =
            throw UnsupportedOperationException("the like flow walks no identity route")

        override suspend fun googleNonce(credential: String): IssuedNonce =
            throw UnsupportedOperationException("the like flow walks no identity route")

        override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession =
            throw UnsupportedOperationException("the like flow walks no identity route")

        override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession =
            throw UnsupportedOperationException("the like flow walks no identity route")

        override suspend fun deleteAccount(credential: String) {
            throw UnsupportedOperationException("the like flow deletes no account")
        }
    }

    private companion object {
        const val BACKEND_KEY = "https://pilot.example.org/pm"
        const val CREDENTIAL = "acct-1"
        const val ACCOUNT_PRINCIPAL = "22222222-2222-2222-2222-222222222222"
        const val VARIANT_ID = "33333333-3333-3333-3333-333333333333"

        /** An expiry far enough ahead that the seeded session is live on any
         *  device clock. */
        const val EXPIRY = "2030-01-31T00:00:00Z"

        const val TIMEOUT_MS = 10_000L
        const val TIMEOUT_SECONDS = 10L
        const val QUIET_WINDOW_SECONDS = 1L

        /** The `terms_development_text` resource's exact value, verbatim. */
        const val DEVELOPMENT_TERMS_TEXT =
            "Development terms (placeholder): post only content you have the " +
                "right to share. These terms will be replaced before any release."
    }
}