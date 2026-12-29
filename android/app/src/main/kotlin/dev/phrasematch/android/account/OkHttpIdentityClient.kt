package dev.phrasematch.android.account

import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.EmptyOneShotBody
import dev.phrasematch.android.network.JsonExchange
import dev.phrasematch.android.network.OneShotJsonBody
import dev.phrasematch.android.network.newHttpClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

// The OkHttp implementation of [IdentityClient] (GH-254; the four identity
// routes moved to /api/v1 in #288; the account deletion route of GH-258
// joined them), over the shared [JsonExchange] exchange (GH-354): the shared
// client built by [newHttpClient], path segments appended under the endpoint's
// path prefix (never `resolve`), a one-shot body for the exchange POST and
// the deletion confirmation, the operation under
// [ClientConfiguration.requestDeadline], and coroutine cancellation tied to
// `Call.cancel` — all in the exchange, not restated here.
//
// Verdicts:
// - a non-success status (4xx, 5xx, or a 3xx the shared client never follows)
//   is [ClientFailure.Http] with the status and the decoded envelope error
//   when the body carries one. The `unauthorized` code is not in the Android
//   envelopeError set, so a 401 is classified by its HTTP status, never by
//   the envelope code — its error decodes to null and the status is the
//   verdict either way;
// - a success that is not the route's exact status (201 for the four
//   creation routes, 200 for the current route), a body missing a required
//   field, an unknown extra field, or an undecodable body is
//   [ClientFailure.InvalidResponse] (AC5);
// - the operation runs under the configuration's request deadline; expiry is
//   [ClientFailure.Timeout], and an outer cancellation of the calling
//   coroutine propagates unchanged.

/** [IdentityClient] over the shared OkHttp client: the five
 *  `/api/v1/sessions` routes and the `/api/v1/account` deletion route
 *  (GH-258), decoded with kotlinx.serialization and [ignoreUnknownKeys] left
 *  off (unknown properties are refusals, not forward-compatible extras), and
 *  every failure typed as a [ClientFailure]. */
class OkHttpIdentityClient(
    configuration: ClientConfiguration,
    httpClient: OkHttpClient = newHttpClient(configuration),
    private val deviceToken: (suspend () -> String)? = null,
) : IdentityClient {

    // The deadline, cancellation tie, failure ladder and response
    // verification live in the shared exchange (GH-354).
    private val exchange = JsonExchange(configuration, httpClient)

    override suspend fun createAnonymous(): IssuedSession {
        val request = Request.Builder()
            .url(exchange.pathUrl(ANONYMOUS_PATH))
            .header("Accept", "application/json")
            .post(EmptyOneShotBody)
            .build()
        return exchange.send(request) { response ->
            response.use {
                val body = exchange.successBody(it, HTTP_CREATED)
                val wire = WIRE_JSON.decodeFromString(IssuedSessionWire.serializer(), body)
                IssuedSession(wire.principalId, wire.credential, wire.expiresAt)
            }
        }
    }

    override suspend fun current(credential: String): CurrentSession {
        val request = Request.Builder()
            .url(exchange.pathUrl(CURRENT_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .get()
            .build()
        return exchange.send(request) { response ->
            response.use {
                val body = exchange.successBody(it, HTTP_OK)
                val wire = WIRE_JSON.decodeFromString(CurrentSessionWire.serializer(), body)
                CurrentSession(wire.principalId, wire.expiresAt)
            }
        }
    }

    override suspend fun googleNonce(credential: String): IssuedNonce {
        val request = Request.Builder()
            .url(exchange.pathUrl(GOOGLE_NONCE_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .post(EmptyOneShotBody)
            .build()
        return exchange.send(request) { response ->
            response.use {
                val body = exchange.successBody(it, HTTP_CREATED)
                val wire = WIRE_JSON.decodeFromString(IssuedNonceWire.serializer(), body)
                IssuedNonce(wire.nonce, wire.expiresAt)
            }
        }
    }

    override suspend fun exchangeGoogle(credential: String, idToken: String): IssuedSession =
        googleExchange(GOOGLE_EXCHANGE_PATH, credential, idToken)

    override suspend fun restoreGoogle(credential: String, idToken: String): IssuedSession =
        googleExchange(GOOGLE_RESTORE_PATH, credential, idToken)

    /** The one request behind both Google routes (GH-299): the exchange and
     *  the confirmation of a pending deletion differ only in the path they
     *  post to, so they share the body, the headers and the response decoding
     *  rather than copying them. */
    private suspend fun googleExchange(path: String, credential: String, idToken: String): IssuedSession {
        // The body is exactly {"idToken": "…"} — one property, and a
        // [OneShotJsonBody] so the token travels once and carries the concrete
        // application/json content type the route requires.
        val bytes = WIRE_JSON
            .encodeToString(ExchangeBody.serializer(), ExchangeBody(idToken))
            .toByteArray(Charsets.UTF_8)
        // The device token rides the session routes only (ticket #398):
        // a provider that throws leaves the exchange without it, never
        // fails the sign-in over a token read; only cancellation propagates.
        val token = try {
            deviceToken?.invoke()
        } catch (cancellation: kotlin.coroutines.cancellation.CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
        val builder = Request.Builder()
            .url(exchange.pathUrl(path))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
        if (token != null) {
            builder.header("X-Device-Token", token)
        }
        val request = builder.post(OneShotJsonBody(bytes)).build()
        return exchange.send(request) { response ->
            response.use {
                val body = exchange.successBody(it, HTTP_CREATED)
                val wire = WIRE_JSON.decodeFromString(IssuedSessionWire.serializer(), body)
                IssuedSession(wire.principalId, wire.credential, wire.expiresAt)
            }
        }
    }

    override suspend fun deleteAccount(credential: String) {
        // The deletion confirmation is exactly {"confirm":"DELETE"} — one
        // property, sent once by a [OneShotJsonBody] so a retrying transport
        // layer can never duplicate a deletion the backend already applied.
        val bytes = WIRE_JSON
            .encodeToString(ConfirmBody.serializer(), ConfirmBody(CONFIRM_DELETE))
            .toByteArray(Charsets.UTF_8)
        val request = Request.Builder()
            .url(exchange.pathUrl(ACCOUNT_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .delete(OneShotJsonBody(bytes))
            .build()
        exchange.send(request) { response ->
            response.use {
                // The route answers 204 with no body; any other status — the
                // 401 of a credential the backend no longer knows included —
                // is a ClientFailure.Http verdict, and a 2xx that is not 204
                // is an invalid response.
                exchange.successBody(it, HTTP_NO_CONTENT)
            }
        }
    }

    // ---- request building ----------------------------------------------------

    private fun bearer(credential: String): String = "Bearer $credential"

    // ---- wire models ---------------------------------------------------------

    // Strict by configuration: ignoreUnknownKeys stays at its default false,
    // so an unknown extra property is a decode failure — the same reading the
    // shared WireJson applies to the card contract.

    @Serializable
    private data class IssuedSessionWire(
        val principalId: String,
        val credential: String,
        val expiresAt: String,
    )

    @Serializable
    private data class CurrentSessionWire(
        val principalId: String,
        val expiresAt: String,
    )

    @Serializable
    private data class IssuedNonceWire(
        val nonce: String,
        val expiresAt: String,
    )

    @Serializable
    private data class ExchangeBody(val idToken: String)

    @Serializable
    private data class ConfirmBody(val confirm: String)

    private companion object {
        const val ANONYMOUS_PATH = "api/v1/sessions/anonymous"
        const val CURRENT_PATH = "api/v1/sessions/current"
        const val GOOGLE_NONCE_PATH = "api/v1/sessions/google/nonce"
        const val GOOGLE_EXCHANGE_PATH = "api/v1/sessions/google"
        const val GOOGLE_RESTORE_PATH = "api/v1/sessions/google/restore"
        const val ACCOUNT_PATH = "api/v1/account"

        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_NO_CONTENT = 204

        const val CONFIRM_DELETE = "DELETE"

        val WIRE_JSON = Json { ignoreUnknownKeys = false }
    }
}