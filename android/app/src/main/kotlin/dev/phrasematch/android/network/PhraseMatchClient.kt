package dev.phrasematch.android.network

import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.LookupEvent
import java.util.UUID
import kotlinx.coroutines.flow.Flow

// The whole client the Android app talks to (GH-58/3, #77; durable jobs since
// #360): one cancellable durable-job lookup per submission plus the three
// revision-aware JSON operations the prerequisite transport already performs.
// The two halves share one validated endpoint and one OkHttp client, and keep
// the two deadlines [ClientConfiguration] declares independent — a slow stream
// never inherits the budget of a JSON request, and a JSON request never
// inherits the stream's.
//
// Every operation ends as its typed result or as a typed [ClientFailure]:
// an HTTP status with the envelope error this contract recognizes, a conflict,
// a deadline expiry, an unreachable or broken connection, an interrupted
// stream, or a response that violated the contract. Cancellation of the
// calling coroutine is not a failure at all: it is cancellation, and it reaches
// the underlying OkHttp call so an abandoned lookup stops consuming a provider
// slot (ticket #126 AC5, here AC2).

/** The backend client surface: [lookup] streams one submission's events, and
 *  [history], [fetchCard] and [saveCard] are the JSON half. */
interface PhraseMatchClient {

    /** One submission's lookup as a cold [Flow] of the contract's events.
     *
     * Nothing is sent when this is called: the returned Flow performs its
     * exchange when it is collected, and one submission per collection —
     * collecting the same Flow twice looks the phrase up twice, and collecting
     * a superseded Flow not at all sends nothing. Each collection:
     *
     * - POSTs `<prefix>/api/v1/lookup-jobs` with the installation's device
     *   token as `Authorization: Bearer`, a fresh `Idempotency-Key` and the
     *   submitted [phrase] verbatim — normalization is the backend's job, and
     *   the device history keeps the text the user typed — in a UTF-8 body
     *   that can be transmitted only once, so a redirect or a `Retry-After: 0`
     *   refusal can never duplicate a provider call;
     * - then GETs `<prefix>/api/v1/lookup-jobs/{jobId}/events` with the same
     *   token and `Accept: text/event-stream`, and delivers `accepted`, at
     *   most one `preview`, then exactly one terminal event (`complete` or
     *   `lookup_error`) as the frames complete, finishing at that terminal
     *   event without waiting for the response to end, since a server with
     *   keep-alive has no reason to close;
     * - ends under [ClientConfiguration.lookupDeadline], which covers the
     *   connection, the header block and the body together, and runs the whole
     *   exchange off the collecting thread;
     * - follows no redirect and replays no request, and cancels the underlying
     *   call when the collector goes away or the terminal event is delivered.
     *
     * How a stream ends without events is typed: a non-success status is
     * [ClientFailure.Http] carrying the decoded envelope error (or null), a
     * malformed frame or a forbidden event order is
     * [ClientFailure.InvalidResponse], a stream that reaches EOF before its
     * terminal event is [ClientFailure.Interrupted], a deadline expiry is
     * [ClientFailure.Timeout], and a connection that could not be made or
     * broke is [ClientFailure.Unreachable] or [ClientFailure.Disconnected]. A
     * phrase this contract refuses — the schema's one-character minimum or its
     * 160-code-point maximum — throws `SerializationException` before any
     * request is sent: valid input is the caller's precondition, exactly as in
     * [saveCard]. Spacing-only input is contract-valid and travels verbatim. */
    fun lookup(phrase: String): Flow<LookupEvent>

    /** One page of lookup history, newest first: `limit` within 1…100 and the
     *  exclusive decimal [before] cursor travelled verbatim. */
    suspend fun history(limit: Int = 20, before: String? = null): HistoryPage

    /** The card with [id] together with the strong ETag a later save must echo. */
    suspend fun fetchCard(id: UUID): FetchedCard

    /** Saves [content] over the card with [id] only if it is still at
     *  [revision], in exactly one PUT; a stale revision is
     *  [ClientFailure.Conflict] with no follow-up read. */
    suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard
}
