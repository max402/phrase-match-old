package dev.phrasematch.android.community

import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.network.JsonExchange
import dev.phrasematch.android.network.OneShotJsonBody
import dev.phrasematch.android.network.newHttpClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

// #264: the change-proposal client — the merged #161 routes of
// backend http/ProposalController.kt as one interface, part of #4:
//
// - POST /api/v1/proposals -> 201 the stored pending row, or 200 the stored
//   pending row a repeat submission answers with (Bearer)
// - GET  /api/v1/proposals -> 200 {"items":[proposal]}, the caller's own
//   proposals newest first (Bearer)
//
// A proposal never changes the shown content: it is a correction a moderator
// reviews before publication. Every method ends either as its decoded value
// or as a [dev.phrasematch.android.network.ClientFailure]: OkHttp, Okio, and
// serialization exceptions never reach the caller. Both routes are
// account-only in practice — the write resolves the credential through the
// session owner, and a 401 answer invalidates exactly that credential with
// no second request of any kind. Timestamps travel and are returned as the
// exact strings the backend sent — this client neither parses nor reformats
// them.

/** The change a proposal proposes: the sense's label the writer corrects to,
 *  plus the optional note for the moderator. These are the two editable
 *  fields of the merged #161 request — the sense id and the base revision
 *  travel beside it as [submit][ProposalClient.submit]'s own arguments, not
 *  as editable form fields. */
data class ProposalChange(val label: String, val note: String?)

/** One stored change proposal. [id] is the store's increasing numeric
 *  identity; [status] is `pending` while the proposal awaits a moderator's
 *  review; [createdAt] stays the exact canonical UTC string the backend
 *  sent. */
data class Proposal(
    val id: Long,
    val senseId: String,
    val baseRevision: Long,
    val label: String,
    val note: String?,
    val status: String,
    val createdAt: String,
)

/** Proposes corrections for moderator review over the #161 routes. Failures
 *  surface as [dev.phrasematch.android.network.ClientFailure] — a
 *  non-success status as [dev.phrasematch.android.network.ClientFailure.Http],
 *  a success that does not carry the route's exact shape as
 *  [dev.phrasematch.android.network.ClientFailure.InvalidResponse].
 *
 *  Precondition for both methods: the caller is signed in
 *  ([dev.phrasematch.android.account.AccountSessionManager.state] is
 *  [dev.phrasematch.android.account.AccountState.SignedIn], after
 *  [dev.phrasematch.android.account.AccountSessionManager.refresh]). Callers
 *  must offer sign-in instead of calling these methods while the state is
 *  [dev.phrasematch.android.account.AccountState.Anonymous], because
 *  [dev.phrasematch.android.account.AccountSessionManager.session] would
 *  otherwise create an anonymous session that the account-only route refuses
 *  with 401. */
interface ProposalClient {

    /** POST /api/v1/proposals: files [change] against [baseRevision] — the
     *  sense's current revision, from the projection the writer is reading —
     *  as the caller's proposal. A new proposal answers 201 with the stored
     *  pending row; the same proposer, sense, base revision, label and note
     *  while the earlier proposal is still pending answers 200 with the
     *  stored row it repeats. Both are success and both answer the stored
     *  row. */
    suspend fun submit(senseId: String, baseRevision: Long, change: ProposalChange): Proposal

    /** GET /api/v1/proposals: the caller's own proposals, newest first, as
     *  the server serves them. */
    suspend fun mine(): List<Proposal>
}

/** The OkHttp implementation of [ProposalClient] (GH-264; the #161 routes),
 *  following [OkHttpCommunityClient]: the shared client built by
 *  [newHttpClient], path segments appended under the endpoint's path prefix
 *  (never `resolve`), a one-shot body for the submit POST, the operation
 *  under [ClientConfiguration.requestDeadline], and coroutine cancellation
 *  tied to `Call.cancel` — all in the shared [JsonExchange], not restated
 *  here.
 *
 *  Both routes authenticate as the caller's session: the credential comes
 *  from [AccountSessionManager.session], and a 401 answer invalidates exactly
 *  that credential through [AccountSessionManager.invalidate] — the backend
 *  no longer knows it — with no second request of any kind.
 *
 *  Verdicts, on the community client's ladder:
 *  - a non-success status (4xx, 5xx, or a 3xx the shared client never
 *    follows) is [ClientFailure.Http] with the status and the decoded
 *    envelope error when the body carries one. `unauthorized`,
 *    `terms_required` and `stale_base` are not in the Android envelopeError
 *    set, so those refusals are classified by their HTTP status, never by
 *    the envelope code;
 *  - a success that is not the route's exact status (201 for a new proposal,
 *    200 for a repeat and for the list read), a body missing a required
 *    field, an unknown extra field, or an undecodable body is
 *    [ClientFailure.InvalidResponse];
 *  - the operation runs under the configuration's request deadline; expiry
 *    is [ClientFailure.Timeout], and an outer cancellation of the calling
 *    coroutine propagates unchanged. */
class OkHttpProposalClient(
    configuration: ClientConfiguration,
    private val sessions: AccountSessionManager,
    httpClient: OkHttpClient = newHttpClient(configuration),
) : ProposalClient {

    // The deadline, cancellation tie, failure ladder and response
    // verification live in the shared exchange (GH-354).
    private val exchange = JsonExchange(configuration, httpClient)

    override suspend fun submit(senseId: String, baseRevision: Long, change: ProposalChange): Proposal {
        val credential = sessions.session().credential
        // The body is exactly {"senseId":…,"baseRevision":…,"label":…,
        // "note":…} — the merged request's four fields, and the note is
        // omitted when there is none, the same reading the backend's own
        // optional field takes. Sent once, under the concrete application/json
        // content type.
        val bytes = REQUEST_JSON
            .encodeToString(
                ProposalRequestBody.serializer(),
                ProposalRequestBody(senseId, baseRevision, change.label, change.note),
            )
            .toByteArray(Charsets.UTF_8)
        val request = Request.Builder()
            .url(exchange.pathUrl(PROPOSALS_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .post(OneShotJsonBody(bytes))
            .build()
        return sendWithInvalidation(credential, request) { response ->
            response.use {
                if (!response.isSuccessful) {
                    throw ClientFailure.Http(response.code, exchange.readError(response))
                }
                // A new proposal answers 201 and the identical pending repeat
                // answers 200 with the stored row; both are success and both
                // carry the stored row's exact shape.
                if (response.code != HTTP_CREATED && response.code != HTTP_OK) {
                    throw ClientFailure.InvalidResponse
                }
                val wire = REQUEST_JSON.decodeFromString(ProposalWire.serializer(), response.body.string())
                Proposal(
                    id = wire.id,
                    senseId = wire.senseId,
                    baseRevision = wire.baseRevision,
                    label = wire.label,
                    note = wire.note,
                    status = wire.status,
                    createdAt = wire.createdAt,
                )
            }
        }
    }

    override suspend fun mine(): List<Proposal> {
        val credential = sessions.session().credential
        val request = Request.Builder()
            .url(exchange.pathUrl(PROPOSALS_PATH))
            .header("Accept", "application/json")
            .header("Authorization", bearer(credential))
            .get()
            .build()
        return sendWithInvalidation(credential, request) { response ->
            response.use {
                val body = exchange.successBody(it, HTTP_OK)
                val page = REQUEST_JSON.decodeFromString(ProposalPageWire.serializer(), body)
                page.items.map { item ->
                    Proposal(
                        id = item.id,
                        senseId = item.senseId,
                        baseRevision = item.baseRevision,
                        label = item.label,
                        note = item.note,
                        status = item.status,
                        createdAt = item.createdAt,
                    )
                }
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
    // community client applies to its routes. explicitNulls is off for the
    // request only, so a missing note is simply no note property.

    @Serializable
    private data class ProposalRequestBody(
        val senseId: String,
        val baseRevision: Long,
        val label: String,
        val note: String? = null,
    )

    @Serializable
    private data class ProposalWire(
        val id: Long,
        val senseId: String,
        val baseRevision: Long,
        val label: String,
        val note: String? = null,
        val status: String,
        val createdAt: String,
    )

    @Serializable
    private data class ProposalPageWire(val items: List<ProposalWire>)

    private companion object {
        const val PROPOSALS_PATH = "api/v1/proposals"

        const val HTTP_OK = 200
        const val HTTP_CREATED = 201

        /** The status that says the credential this app held is no longer
         *  known: the write invalidates it and is not retried. */
        const val HTTP_UNAUTHORIZED = 401

        /** Decodes the routes' answers strictly; encodes the submit body with
         *  a missing note left out. */
        val REQUEST_JSON = Json {
            ignoreUnknownKeys = false
            explicitNulls = false
        }
    }
}