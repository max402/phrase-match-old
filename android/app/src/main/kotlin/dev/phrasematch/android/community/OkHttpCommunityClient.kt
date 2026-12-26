package dev.phrasematch.android.community

import dev.phrasematch.android.account.AccountSessionManager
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
import okhttp3.Response

// The OkHttp implementation of [CommunityClient] (GH-261; the #160 routes),
// over the shared [JsonExchange] exchange (GH-354): the shared client built
// by [newHttpClient], path segments appended under the endpoint's path prefix
// (never `resolve`), one-shot bodies for the two POST bodies, the operation
// under [ClientConfiguration.requestDeadline], and coroutine cancellation tied
// to `Call.cancel` — all in the exchange, not restated here.
//
// The writes authenticate as the caller's session: the credential comes from
// [AccountSessionManager.session], and a 401 answer invalidates exactly that
// credential through [AccountSessionManager.invalidate] — the backend no
// longer knows it — with no second request of any kind. The report (#265) and
// the counterpart-like read (#380) resolve their credential through
// [AccountSessionManager.accountCredential] instead: those routes are account-
// only, so an expired account fails locally as a 401 before any request is
// built, rather than minting an anonymous session the route refuses. The
// thread read carries no credential at all: the merged route takes none, and
// anonymous readers may read. The counterpart-like read (#380) is
// account-only like the report: it resolves the live account credential with
// no anonymous fallback, keeps the same invalidate-on-401 rule, and decodes
// the {items} document strictly into an ID-keyed map of [LikeState] values.
//
// Verdicts, on the identity client's ladder:
// - a non-success status (4xx, 5xx, or a 3xx the shared client never follows)
//   is [ClientFailure.Http] with the status and the decoded envelope error
//   when the body carries one. The `unauthorized` code is not in the Android
//   envelopeError set, so that refusal is classified by its HTTP status,
//   never by the envelope code; `terms_required` is in the set (GH-381), so
//   a terms refusal arrives with its decoded envelope beside the 403;
// - a success that is not the route's exact status (204 for the acceptance,
//   200 for the like and the thread read, 201 for the comment POST, and 200
//   or 201 for the report, whose new and repeat answers are both success), a
//   body missing a required field, an unknown extra field, or an undecodable
//   body is [ClientFailure.InvalidResponse];
// - the operation runs under the configuration's request deadline; expiry is
//   [ClientFailure.Timeout], and an outer cancellation of the calling
//   coroutine propagates unchanged.

/** The OkHttp-backed [CommunityClient]: [configuration] decides the endpoint
 *  and the request budget, [sessions] is the session the writes authenticate
 *  as and the owner of the 401 invalidation, and [httpClient] is the shared
 *  transport [newHttpClient] builds for this configuration. */
class OkHttpCommunityClient(
    configuration: ClientConfiguration,
    private val sessions: AccountSessionManager,
    httpClient: OkHttpClient = newHttpClient(configuration),
) : CommunityClient,
    CounterpartLikeReader {

    // The deadline, cancellation tie, failure ladder and response
    // verification live in the shared exchange (GH-354).
    private val exchange = JsonExchange(configuration, httpClient)

    override suspend fun acceptTerms() {
        acceptTerms(sessions.session().credential)
    }

    /** The acceptance over a credential the caller already holds, instead of
     *  one resolved from [AccountSessionManager.session] at call time (GH-381
     *  's [LikeTermsFlow], which must accept as the credential that started
     *  the operation even if the live account has since changed). Everything
     *  below the credential — the one-shot body, the route, the 204 check and
     *  the 401 invalidation of exactly that credential — is the public
     *  method's, unchanged. */
    internal suspend fun acceptTerms(credential: String) {
        // The body is exactly {"termsId":"dev-1"} — the development terms id
        // the merged route offers, one property and a [OneShotJsonBody] so it
        // travels once under the concrete application/json content type.
        val bytes = WIRE_JSON
            .encodeToString(TermsAcceptanceBody.serializer(), TermsAcceptanceBody(DEVELOPMENT_TERMS_ID))
            .toByteArray(Charsets.UTF_8)
        val request = Request.Builder()
            .url(exchange.pathUrl(TERMS_ACCEPTANCE_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .post(OneShotJsonBody(bytes))
            .build()
        // 204 carries no body; any other verdict is typed below.
        sendWithInvalidation(credential, request) { response ->
            response.use { exchange.successBody(it, HTTP_NO_CONTENT) }
        }
    }

    override suspend fun setLike(variantId: String, liked: Boolean): LikeState =
        setLike(sessions.session().credential, variantId, liked)

    /** The like over a credential the caller already holds, for the same
     *  reason as [acceptTerms]: [LikeTermsFlow] replays the refused like as
     *  the credential that started it. The request, the status check and the
     *  401 invalidation are the public method's, unchanged. */
    internal suspend fun setLike(credential: String, variantId: String, liked: Boolean): LikeState {
        val builder = Request.Builder()
            .url(exchange.pathUrl("$VARIANTS_PATH/$variantId/like"))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
        // A like is the PUT and the unlike the DELETE of the same route; both
        // answer 200 with the stored {liked, count} document.
        if (liked) builder.put(EmptyOneShotBody) else builder.delete()
        return sendWithInvalidation(credential, builder.build()) { response ->
            response.use {
                val body = exchange.successBody(it, HTTP_OK)
                val wire = WIRE_JSON.decodeFromString(LikeStateWire.serializer(), body)
                LikeState(wire.liked, wire.count)
            }
        }
    }

    override suspend fun thread(senseId: String): CommentThread {
        // No credential and no session read: the merged thread route takes
        // none, and anonymous readers may read.
        val request = Request.Builder()
            .url(exchange.pathUrl("$SENSES_PATH/$senseId/comments"))
            .header("Accept", "application/json")
            .get()
            .build()
        return exchange.send(request) { response ->
            response.use {
                val body = exchange.successBody(it, HTTP_OK)
                val wire = WIRE_JSON.decodeFromString(CommentPageWire.serializer(), body)
                CommentThread(
                    wire.items.map { item ->
                        Comment(item.id, item.senseId, item.authorPrincipalId, item.body, item.createdAt)
                    },
                    wire.nextBefore,
                )
            }
        }
    }

    override suspend fun addComment(senseId: String, text: String): Comment {
        val credential = sessions.session().credential
        // The body is exactly {"body":"…"} — one property, sent once.
        val bytes = WIRE_JSON
            .encodeToString(CommentBody.serializer(), CommentBody(text))
            .toByteArray(Charsets.UTF_8)
        val request = Request.Builder()
            .url(exchange.pathUrl("$SENSES_PATH/$senseId/comments"))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .post(OneShotJsonBody(bytes))
            .build()
        return sendWithInvalidation(credential, request) { response ->
            response.use {
                val body = exchange.successBody(it, HTTP_CREATED)
                val wire = WIRE_JSON.decodeFromString(CommentWire.serializer(), body)
                Comment(wire.id, wire.senseId, wire.authorPrincipalId, wire.body, wire.createdAt)
            }
        }
    }

    override suspend fun report(target: ReportTarget, reason: ReportReason) {
        // The route is account-only, so this method resolves a live account
        // credential with no anonymous fallback: [sessions.session] would
        // mint an anonymous session for an expired account and submit a POST
        // the route refuses, and this way the manager has already republished
        // the anonymous state when the local failure is thrown — the same 401
        // verdict the route itself answers, before any request is built.
        val credential = sessions.accountCredential()
            ?: throw ClientFailure.Http(HTTP_UNAUTHORIZED, null)
        // The body is exactly {"targetType":…,"targetId":…,"reason":…} — the
        // three strings' worth of fields the #162 route reads, nothing else.
        val bytes = WIRE_JSON
            .encodeToString(
                ReportBody.serializer(),
                ReportBody(target.type.wire, target.id, reason.wire),
            )
            .toByteArray(Charsets.UTF_8)
        val request = Request.Builder()
            .url(exchange.pathUrl(REPORTS_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .post(OneShotJsonBody(bytes))
            .build()
        sendWithInvalidation(credential, request) { response ->
            response.use {
                // A new report answers 201 and a repeat by the same account
                // answers 200 with the stored row; both carry
                // {reportId, status} and both are success — the app acts on
                // the status alone, and the row is decoded only to verify the
                // route's exact shape.
                if (!response.isSuccessful) {
                    throw ClientFailure.Http(response.code, exchange.readError(response))
                }
                if (response.code != HTTP_OK && response.code != HTTP_CREATED) {
                    throw ClientFailure.InvalidResponse
                }
                WIRE_JSON.decodeFromString(ReportResponseWire.serializer(), response.body.string())
            }
        }
    }

    // ---- #380: the account's existing counterpart likes --------------------------

    override suspend fun readCounterpartLikes(senseId: String): Map<String, LikeState> {
        // The route is account-only and answers the caller's own like states,
        // so this read resolves a live account credential with no anonymous
        // fallback — the same rule the report above follows: an expired
        // account fails locally as a 401 before any request is built, rather
        // than minting an anonymous session the route refuses. A signed-in
        // caller has already refreshed its account state before calling.
        val credential = sessions.accountCredential()
            ?: throw ClientFailure.Http(HTTP_UNAUTHORIZED, null)
        val request = Request.Builder()
            .url(exchange.pathUrl("$SENSES_PATH/$senseId/counterpart-likes"))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .get()
            .build()
        return sendWithInvalidation(credential, request) { response ->
            response.use {
                val body = exchange.successBody(it, HTTP_OK)
                val page = WIRE_JSON.decodeFromString(CounterpartLikePageWire.serializer(), body)
                val states = LinkedHashMap<String, LikeState>(page.items.size)
                for (item in page.items) {
                    // A duplicate variant id cannot name two like states, and
                    // a count below zero is not a like count: both are bodies
                    // that do not carry the route's exact shape.
                    if (item.count < 0) throw ClientFailure.InvalidResponse
                    if (states.put(item.variantId, LikeState(item.liked, item.count)) != null) {
                        throw ClientFailure.InvalidResponse
                    }
                }
                states
            }
        }
    }

    // ---- the 401 rule ---------------------------------------------------------

    /** Runs one authenticated request and, when the backend answers 401,
     *  invalidates the credential the request used and rethrows the typed
     *  failure — the backend no longer knows that credential, and no second
     *  request is made on any verdict. */
    private suspend fun <T> sendWithInvalidation(credential: String, request: Request, handle: (Response) -> T): T =
        try {
            exchange.send(request, handle)
        } catch (failure: ClientFailure.Http) {
            if (failure.status == HTTP_UNAUTHORIZED) {
                sessions.invalidate(credential)
            }
            throw failure
        }

    // ---- request building ----------------------------------------------------

    private fun bearer(credential: String): String = "Bearer $credential"

    // ---- wire models ---------------------------------------------------------

    // Strict by configuration: ignoreUnknownKeys stays at its default false,
    // so an unknown extra property is a decode failure — the same reading the
    // identity client applies to the session routes.

    @Serializable
    private data class TermsAcceptanceBody(val termsId: String)

    @Serializable
    private data class CommentBody(val body: String)

    @Serializable
    private data class ReportBody(val targetType: String, val targetId: String, val reason: String)

    @Serializable
    private data class ReportResponseWire(val reportId: Long, val status: String)

    @Serializable
    private data class LikeStateWire(val liked: Boolean, val count: Long)

    // #380's counterpart-like read: `liked` has no default, so a missing
    // value is a decode failure like any other strict miss, and a negative
    // count or a duplicate variant id is refused by the read itself.
    @Serializable
    private data class CounterpartLikeWire(val variantId: String, val liked: Boolean, val count: Long)

    @Serializable
    private data class CounterpartLikePageWire(val items: List<CounterpartLikeWire>)

    @Serializable
    private data class CommentWire(
        val id: Long,
        val senseId: String,
        val authorPrincipalId: String,
        val body: String,
        val createdAt: String,
    )

    @Serializable
    private data class CommentPageWire(val items: List<CommentWire>, val nextBefore: Long?)

    private companion object {
        const val TERMS_ACCEPTANCE_PATH = "api/v1/terms/acceptance"
        const val VARIANTS_PATH = "api/v1/variants"
        const val SENSES_PATH = "api/v1/senses"
        const val REPORTS_PATH = "api/v1/reports"

        /** The development terms id the merged acceptance route offers. */
        const val DEVELOPMENT_TERMS_ID = "dev-1"

        const val HTTP_OK = 200
        const val HTTP_NO_CONTENT = 204
        const val HTTP_CREATED = 201

        /** The status that says the credential this app held is no longer
         *  known: the write invalidates it and is not retried. */
        const val HTTP_UNAUTHORIZED = 401

        val WIRE_JSON = Json { ignoreUnknownKeys = false }
    }
}
