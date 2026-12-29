package dev.phrasematch.android.network

import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.WireJson
import java.util.UUID
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

// The revision-aware JSON transport (GH-58/2, GH-126): the card read, the
// revisioned correction, and the cursor-paged history over the shared OkHttp
// client. Every operation ends as a [FetchedCard], a [HistoryPage], or a
// typed [ClientFailure] — OkHttp, Okio, and serialization exceptions never
// reach the caller.
//
// Delivery rules:
// - the operation runs under the configuration's request deadline; expiry is
//   [ClientFailure.Timeout], and an outer cancellation of the calling
//   coroutine propagates unchanged;
// - coroutine cancellation is tied to the OkHttp call: cancelling the
//   coroutine calls `Call.cancel`, which closes the connection and every
//   response body (ticket #126 AC5);
// - the PUT body is a [OneShotJsonBody]: a save is transmitted exactly once;
// - a success is verified, not trusted: the body must decode as the card
//   envelope, the card's id must be the requested one, and the ETag must be
//   exactly one strong quoted positive unpadded decimal matching the returned
//   revision (AC3).

/** A card read together with the strong ETag that belongs to it: the value a
 *  later save must echo as `If-Match: "<revision>"`. */
data class FetchedCard(val card: CardEnvelope, val etag: String)

/** The JSON half of the backend client: `GET /history`, `GET /cards/{id}`,
 *  and `PUT /cards/{id}` against [ClientConfiguration.endpoint], over the
 *  injected [httpClient] (built by [newHttpClient] in production; tests
 *  inject a MockWebServer-backed client). */
internal class JsonCardTransport(
    configuration: ClientConfiguration,
    httpClient: OkHttpClient,
) {

    // The deadline, cancellation tie, failure ladder and response
    // verification live in the shared exchange (GH-354).
    private val exchange = JsonExchange(configuration, httpClient)

    /** One page of lookup history: `GET <prefix>/api/v1/history?limit=<n>`
     *  with the exclusive decimal cursor [before] appended verbatim when
     *  present, carrying the account [credential] as
     *  `Authorization: Bearer` (feature 3). The limit must sit in 1…100
     *  (AC2); [before] travels exactly as given — the cursor is a decimal
     *  string end to end and never passes through a binary integer on the
     *  way out. */
    suspend fun history(credential: String, limit: Int, before: String?): HistoryPage {
        require(limit in MIN_HISTORY_LIMIT..MAX_HISTORY_LIMIT) {
            "history limit must be within $MIN_HISTORY_LIMIT..$MAX_HISTORY_LIMIT, was: $limit"
        }
        val builder = exchange.pathUrl(HISTORY_PATH).newBuilder()
            .addQueryParameter("limit", limit.toString())
        if (before != null) builder.addQueryParameter("before", before)
        val request = Request.Builder()
            .url(builder.build())
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $credential")
            .get()
            .build()
        return exchange.send(request) { response ->
            response.use {
                exchange.requireSuccess(it)
                WireJson.decodeHistory(it.body.string())
            }
        }
    }

    /** `GET <prefix>/api/v1/cards/{id}`: the card with its strong ETag. The
     *  returned card's identity and ETag are verified against the request
     *  (AC3); a violation is [ClientFailure.InvalidResponse]. */
    suspend fun fetchCard(id: UUID): FetchedCard {
        val request = Request.Builder()
            .url(exchange.pathUrl("$CARD_PATH/$id"))
            .header("Accept", "application/json")
            .get()
            .build()
        return exchange.send(request) { response ->
            response.use { cardFrom(it, id) }
        }
    }

    /** `PUT <prefix>/api/v1/cards/{id}` with the encoded [content] and the
     *  exact `If-Match: "<revision>"` precondition, sent once by a
     *  [OneShotJsonBody]. On a stale revision (412) the save ends as
     *  [ClientFailure.Conflict] after exactly that one PUT — no follow-up GET
     *  (AC4); the caller reloads the card deliberately. A successful save
     *  returns the stored card with its new ETag, verified as in
     *  [fetchCard]. Valid [content] is the caller's precondition:
     *  structurally invalid content throws [SerializationException] before
     *  any request is made. */
    suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard {
        val bytes = WireJson.encodeContent(content)
        val request = Request.Builder()
            .url(exchange.pathUrl("$CARD_PATH/$id"))
            .header("Accept", "application/json")
            .header("If-Match", quotedRevision(revision))
            .put(OneShotJsonBody(bytes))
            .build()
        return exchange.send(request) { response ->
            response.use {
                if (it.code == HTTP_PRECONDITION_FAILED) throw ClientFailure.Conflict
                cardFrom(it, id)
            }
        }
    }

    // ---- response verification ---------------------------------------------

    /** Decodes the card envelope, verifies its identity against [id], and
     *  extracts its ETag (AC3). */
    private fun cardFrom(response: Response, id: UUID): FetchedCard {
        exchange.requireSuccess(response)
        val card = WireJson.decodeCard(response.body.string())
        if (card.id != id.toString()) throw ClientFailure.InvalidResponse
        return FetchedCard(card, requireMatchingETag(response, card.revision))
    }

    /** Exactly one `ETag` header, one strong quoted positive unpadded
     *  decimal, equal to the returned revision's quoted form. `W/"3"`,
     *  `"03"`, a missing or duplicated header, and a tag that names a
     *  different revision are all [ClientFailure.InvalidResponse]. */
    private fun requireMatchingETag(response: Response, revision: Long): String {
        val tags = response.headers.values("ETag")
        if (tags.size != 1) throw ClientFailure.InvalidResponse
        val tag = tags.single()
        val match = STRONG_REVISION_ETAG.matchEntire(tag)
            ?: throw ClientFailure.InvalidResponse
        if (match.groupValues[1].toLongOrNull() != revision) {
            throw ClientFailure.InvalidResponse
        }
        return tag
    }

    // ---- request building ----------------------------------------------------

    private fun quotedRevision(revision: Long) = "\"$revision\""

    private companion object {
        const val HISTORY_PATH = "api/v1/history"
        const val CARD_PATH = "api/v1/cards"
        const val HTTP_PRECONDITION_FAILED = 412
        const val MIN_HISTORY_LIMIT = 1
        const val MAX_HISTORY_LIMIT = 100

        /** §4's strong ETag form: one quoted, unpadded, positive decimal. */
        val STRONG_REVISION_ETAG = Regex("\"([1-9][0-9]*)\"")
    }
}