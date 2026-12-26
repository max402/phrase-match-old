package dev.phrasematch.android.network

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.HistoryPage
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.LookupRequest
import dev.phrasematch.android.contract.WireJson
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody

// The full Android client (GH-58/3, #77): [lookup] is one cancellable
// POST /api/v1/lookups exchange per collection, framed by [SseParser],
// order-guarded by [LookupSequence], and delivered as a cold Flow; [history],
// [fetchCard] and [saveCard] delegate verbatim to the prerequisite
// [JsonCardTransport].
//
// The streaming exchange, end to end:
//
// - one POST per collection, with the submitted phrase verbatim,
//   `Accept: text/event-stream`, and the shared [OneShotJsonBody], so nothing
//   this transport does can transmit the submission twice;
// - the same policy the JSON transport runs on: neither redirect mode, no
//   response cache, no connection retry. A 3xx is a verdict, not a second
//   request;
// - the whole exchange — connection, header block, body — bounded by
//   [ClientConfiguration.lookupDeadline], measured once for the whole
//   operation from the start of the collection and armed into the client as
//   connect, read, write and call timeout alike, so no idle timeout shortens
//   the budget and a body that keeps trickling bytes cannot outrun it;
// - consumption off the collecting thread: the header block arrives through
//   `Call.enqueue`, on OkHttp's dispatcher, and the body is read on
//   [Dispatchers.IO]; the thread that collects the Flow runs neither;
// - delivery as frames complete, stopping at the first valid terminal event: a
//   server that keeps the connection open after `complete` does not hold the
//   Flow open, and the response is closed and the call cancelled on every
//   exit — terminal event, typed failure, deadline, or cancelled collector.
//
// Failures are typed by one rule shared with the JSON half: the SSE layer's own
// outcomes keep their meaning (a bad frame or a forbidden order is a response
// that violated the contract; a stream that ended before its terminal event is
// an interrupted lookup), anything that broke the socket is classified exactly
// as [JsonCardTransport] classifies it, the deadline outranks whatever a
// cancelled call reports, and a cancelled collector is cancellation, never a
// failure.
//
// The durable-job exchange (GH-285, [LookupTransport.Jobs]) is the same
// streaming exchange with the submit and the events stream, where the events
// call is replayed from its `Last-Event-ID` cursor when a stream ends before
// its terminal event (#172) — all of it under one deadline, one collector
// cancellation and one failure typing, plus the idempotency-key rule the owner
// settled on #152; the request-stream path above is untouched and stays the
// default until #170.

/** The OkHttp-backed [PhraseMatchClient]: [configuration] decides the endpoint
 *  and the two operation budgets, [httpClient] is the transport they are
 *  applied to — re-armed per operation by [forOperation], so the caller's
 *  dispatcher, connection pool, listeners and interceptors are kept while a
 *  default client's own redirects, retries and 10 s timeouts are not — and
 *  [lookupTransport] decides how a lookup reaches the backend: the
 *  request-tied [LookupTransport.RequestStream] by default, or the durable
 *  [LookupTransport.Jobs] the app turns on with #170. */
class OkHttpPhraseMatchClient(
    private val configuration: ClientConfiguration,
    httpClient: OkHttpClient = OkHttpClient(),
    private val lookupTransport: LookupTransport = LookupTransport.RequestStream,
) : PhraseMatchClient {

    /** The JSON half, on the request budget. [JsonCardTransport] builds its own
     *  requests, so it needs only the client armed with `requestDeadline`. */
    private val jsonTransport =
        JsonCardTransport(configuration, httpClient.forOperation(configuration.requestDeadline))

    /** The streaming half, on the lookup budget. */
    private val streamClient = httpClient.forOperation(configuration.lookupDeadline)

    /** The durable job transport's in-memory idempotency keys, by the exact
     *  submitted phrase string (GH-285, owner decision on #152 "Q1 A"): a
     *  collection reuses the key an unfinished attempt for the same phrase
     *  left behind and re-attaches to the job that key names, while a finished
     *  attempt — a delivered terminal event or any non-2xx answer — discards
     *  it, so the next collection draws a new one. In memory and thread-safe
     *  only: a dropped events stream is resumed inside one collection (#172)
     *  from the cursor that collection keeps, not from this map, which decides
     *  nothing but the submit's key; persisting a job id or surviving process
     *  death is neither ticket's. */
    private val idempotencyKeys = ConcurrentHashMap<String, String>()

    override suspend fun history(limit: Int, before: String?): HistoryPage =
        jsonTransport.history(limit, before)

    override suspend fun fetchCard(id: UUID): FetchedCard = jsonTransport.fetchCard(id)

    override suspend fun saveCard(id: UUID, content: CardContent, revision: Long): FetchedCard =
        jsonTransport.saveCard(id, content, revision)

    override fun lookup(phrase: String): Flow<LookupEvent> =
        when (val transport = lookupTransport) {
            LookupTransport.RequestStream -> channelFlow { streamLookup(lookupRequest(phrase)) }
            is LookupTransport.Jobs -> channelFlow { streamJobLookup(phrase, transport) }
        }

    // ---- request building ----------------------------------------------------

    /** The POST for one submission: the contract path appended to the endpoint
     *  prefix (never resolved against it), the stream requested by name, and
     *  the encoded request carried by a body that refuses a second transmission.
     *
     *  The phrase travels exactly as submitted. An invalid phrase makes
     *  [WireJson.encodeLookup] throw `SerializationException` here — before the
     *  call exists, so nothing is sent — exactly as [saveCard] refuses invalid
     *  content. */
    private fun lookupRequest(phrase: String): Request {
        val url = configuration.endpoint.baseUrl.newBuilder()
            .addEncodedPathSegments(LOOKUPS_PATH)
            .build()
        return Request.Builder()
            .url(url)
            .header("Accept", EVENT_STREAM)
            .post(OneShotJsonBody(WireJson.encodeLookup(LookupRequest(phrase))))
            .build()
    }

    /** The durable job submit (GH-285): the same encoded request as
     *  [lookupRequest] on the job route, carrying the installation's device
     *  token as its Bearer credential and the collection's idempotency key.
     *  The body is pre-encoded, so an invalid phrase threw before this call
     *  existed, exactly as on the request-stream path. */
    private fun jobSubmitRequest(body: OneShotJsonBody, token: String, key: String): Request {
        val url = configuration.endpoint.baseUrl.newBuilder()
            .addEncodedPathSegments(LOOKUP_JOBS_PATH)
            .build()
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Idempotency-Key", key)
            .post(body)
            .build()
    }

    /** The events call of one job (GH-285): the same Bearer credential as the
     *  submit — ownership of the job is proved by the token that submitted it —
     *  and the stream requested by name.
     *
     *  #172 adds the cursor: [lastEventId] is everything the previous connection
     *  of this collection processed, so the answer starts one event later
     *  (contract §5: "I have everything through n; send n+1 onward"). A first
     *  connection — and a reconnect after a stream that carried no ids — sends
     *  no cursor, which §5 reads as the whole log. */
    private fun jobEventsRequest(jobId: String, token: String, lastEventId: String?): Request {
        val url = configuration.endpoint.baseUrl.newBuilder()
            .addEncodedPathSegments("$LOOKUP_JOBS_PATH/$jobId/events")
            .build()
        val builder = Request.Builder()
            .url(url)
            .header("Accept", EVENT_STREAM)
            .header("Authorization", "Bearer $token")
            .get()
        if (lastEventId != null) builder.header(LAST_EVENT_ID_HEADER, lastEventId)
        return builder.build()
    }

    // ---- the durable-job exchange -----------------------------------------------

    /** One collection of one durable-job lookup (GH-285): the submit and the
     *  events stream, one cancellable exchange under one [ClientConfiguration.
     *  lookupDeadline], with the same failure typing and the same no-redirect,
     *  no-cache and no-connection-retry policy the request-stream exchange runs
     *  on — plus #172's replay of the events call: a stream that ends before its
     *  terminal event, or a connection or read that breaks, is followed by
     *  another events GET for the same job from the cursor this collection
     *  keeps, at most [MAX_RECONNECTS] times and [RECONNECT_WAIT] apart, all
     *  inside this one deadline and this one collector cancellation.
     *
     *  The idempotency key's lifecycle is the owner's (decision on #152 "Q1
     *  A"): the collection draws a fresh random key unless an unfinished
     *  attempt for the same phrase string left one behind — a timeout, a
     *  cancelled collector, a disconnect or an interrupted stream keeps it, so
     *  the retry re-attaches to the job the key still names — while a terminal
     *  event or any non-2xx answer discards it, so a finished or refused
     *  attempt is followed by a new key and no second generation. */
    private suspend fun ProducerScope<LookupEvent>.streamJobLookup(
        phrase: String,
        jobs: LookupTransport.Jobs,
    ) {
        val started = TimeSource.Monotonic.markNow()
        // The phrase travels exactly as submitted; an invalid phrase makes
        // WireJson.encodeLookup throw here — before any call exists — exactly
        // as the request-stream path refuses it in lookupRequest.
        val body = OneShotJsonBody(WireJson.encodeLookup(LookupRequest(phrase)))
        val key = idempotencyKeys.computeIfAbsent(phrase) { UUID.randomUUID().toString() }
        // The call in flight — the submit, then the events call — so the
        // teardown cancels whichever one this collection is waiting on.
        val currentCall = AtomicReference<Call?>(null)
        val reader = launch(Dispatchers.IO) {
            // A cancelled collector throws out of here, so the key stays: the
            // job may still be running. Otherwise this is the last word of the
            // whole collection — [runJobExchange] reports only what its final
            // events connection ended as, not what the first one did (#172).
            val failure = typedOutcome(started) {
                runJobExchange(jobs, body, key, started, currentCall)
            }
            // The key's lifecycle, one rule: a finished attempt — a terminal
            // event delivered (failure == null) or a non-2xx answer — discards
            // it; everything else this exchange can end as keeps it for the
            // same phrase's next collection.
            if (failure == null || failure is ClientFailure.Http) {
                idempotencyKeys.remove(phrase, key)
            }
            close(failure)
        }
        awaitClose {
            reader.cancel()
            currentCall.get()?.cancel()
        }
    }

    /** Submit, then stream: both calls of one job under the one deadline.
     *
     *  Each call is armed with the budget that *remains* of
     *  [ClientConfiguration.lookupDeadline] — measured from this collection's
     *  start — so a submit that consumed most of the budget cannot hand the
     *  events call a fresh one, and the elapsed-time checks here and in
     *  [sendEvents] close the gaps between and inside the calls, the reconnect
     *  waits included. The submit answers 201 or 200 with the status document,
     *  of which only the UUID jobId is used; any other status is the typed
     *  refusal it is, and a 2xx whose document carries no UUID jobId violated
     *  the contract. The events call is the only call this exchange repeats
     *  (#172), and only ever from a cursor: see [streamOnce]. */
    private suspend fun ProducerScope<LookupEvent>.runJobExchange(
        jobs: LookupTransport.Jobs,
        body: OneShotJsonBody,
        key: String,
        started: TimeMark,
        currentCall: AtomicReference<Call?>,
    ) {
        val token = jobs.deviceToken()

        val submitRemaining = configuration.lookupDeadline - started.elapsedNow()
        if (submitRemaining <= Duration.ZERO) throw ClientFailure.Timeout
        val submitCall = streamClientFor(submitRemaining)
            .newCall(jobSubmitRequest(body, token, key))
        currentCall.set(submitCall)
        val jobId = awaitHeaderBlock(submitCall).use { response ->
            if (response.code != 200 && response.code != 201) {
                // A refusal is the JSON error the contract says it is; for a
                // 409 lookup_in_progress the envelope's optional jobId member
                // decodes through WireJson and is dropped with it.
                throw ClientFailure.Http(response.code, decodeError(response))
            }
            try {
                WireJson.decodeJobSubmit(response.body.string())
            } catch (failure: SerializationException) {
                throw ClientFailure.InvalidResponse
            }
        }

        // The events phase, with #172's reconnects: one order guard and one
        // cursor across every connection of this collection and a fresh parser
        // per connection, so resuming repeats nothing the collector already
        // saw and re-runs no order rule. At most [MAX_RECONNECTS] replays,
        // [RECONNECT_WAIT] apart, and only for a stream that stopped or a
        // connection that broke: a refusal, a contract violation, the deadline
        // or a collector that went away ends the collection here, and the
        // submit is never repeated.
        val sequence = LookupSequence()
        val cursor = ReplayCursor()
        var reconnects = 0
        while (true) {
            val attempt = runCatching {
                streamOnce(jobId, token, cursor, started, currentCall, sequence)
            }
            val failure = attempt.exceptionOrNull() ?: return
            // A collector that went away outranks whatever the last attempt
            // ended as, exactly as [typedOutcome] ranks it above the deadline.
            if (!coroutineContext.isActive) {
                throw CancellationException("the lookup was cancelled", failure)
            }
            // The deadline outranks the stream's own outcome too, and it is
            // never answered by another connection.
            if (started.elapsedNow() >= configuration.lookupDeadline) throw ClientFailure.Timeout
            val interrupted = failure is SseIncompleteException ||
                (failure is IOException && classify(failure) != ClientFailure.Timeout)
            if (!interrupted || reconnects == MAX_RECONNECTS) throw failure
            // The wait between connections is part of the same budget: one that
            // cannot finish inside what is left is not taken, and what is left
            // of the deadline is what this collection reports.
            if (configuration.lookupDeadline - started.elapsedNow() <= RECONNECT_WAIT) {
                throw ClientFailure.Timeout
            }
            reconnects += 1
            delay(RECONNECT_WAIT)
        }
    }

    /** One events connection of one job: its header block, the stream check, and
     *  its frames, delivered through the [sequence] this collection keeps and
     *  recorded in the [cursor] it keeps, so the next connection starts where
     *  this one stopped. A new parser per connection is the only state that
     *  ends with the connection.
     *
     *  Throws whatever this attempt ended as and leaves it to [runJobExchange]
     *  to say whether another connection may follow: [ClientFailure.Http] for a
     *  status that is not a success, [ClientFailure.InvalidResponse] for a
     *  success that is not this contract's stream or a status document that
     *  broke it, [SseProtocolException] for a frame or an order that broke the
     *  contract, [SseIncompleteException] for a stream that reached its end
     *  before its terminal event, an [IOException] for a connection or read
     *  that broke, and [ClientFailure.Timeout] when the budget is already
     *  spent. */
    private suspend fun ProducerScope<LookupEvent>.streamOnce(
        jobId: String,
        token: String,
        cursor: ReplayCursor,
        started: TimeMark,
        currentCall: AtomicReference<Call?>,
        sequence: LookupSequence,
    ) {
        val remaining = configuration.lookupDeadline - started.elapsedNow()
        if (remaining <= Duration.ZERO) throw ClientFailure.Timeout
        val eventsCall = streamClientFor(remaining)
            .newCall(jobEventsRequest(jobId, token, cursor.lastEventId))
        currentCall.set(eventsCall)
        awaitHeaderBlock(eventsCall).use { response ->
            requireEventStream(response)
            sendEvents(response.body, started, sequence, cursor)
        }
    }

    /** [streamClient] re-armed with what is left of one collection's budget,
     *  keeping the no-redirect, no-cache and no-retry policy it was built with.
     *  Every events connection of one collection is armed with the budget left
     *  when that connection starts (#172), so [ClientConfiguration.lookupDeadline]
     *  stays one budget for the submit, every connection and the waits between
     *  them. */
    private fun streamClientFor(remaining: Duration): OkHttpClient =
        streamClient.newBuilder()
            .callTimeout(remaining)
            .connectTimeout(remaining)
            .readTimeout(remaining)
            .writeTimeout(remaining)
            .build()

    // ---- the streaming exchange ------------------------------------------------

    /** One collection of one lookup.
     *
     *  Cold by construction: this block *is* the exchange, and the Flow builder
     *  runs it once per collection with its own request, its own call, its own
     *  parser and its own sequence guard. Two collections are two lookups; one
     *  collection sends exactly one POST; an uncollected Flow sends nothing.
     *
     *  The reading runs on [Dispatchers.IO] so the collecting thread performs no
     *  network I/O at all, and this coroutine parks in [awaitClose], whose
     *  handler is the teardown of the transfer. [awaitClose] runs its handler
     *  when the channel closes — the collector going away, the terminal event, a
     *  typed failure, a deadline — when the producer coroutine resumes, on the
     *  collector's dispatcher, which is what reaches a reader parked in a socket
     *  read once its collector is gone: cancelling the call closes the response
     *  body, and that read. */
    private suspend fun ProducerScope<LookupEvent>.streamLookup(request: Request) {
        val started = TimeSource.Monotonic.markNow()
        val call = streamClient.newCall(request)
        val producer = this
        val reader = launch(Dispatchers.IO) { producer.readExchange(call, started) }
        awaitClose {
            reader.cancel()
            call.cancel()
        }
    }

    /** Reads one exchange through to its outcome and closes the channel with
     *  the typed failure it ended as, or cleanly when its terminal event was
     *  delivered. */
    private suspend fun ProducerScope<LookupEvent>.readExchange(call: Call, started: TimeMark) {
        // This exchange is one connection that is never repeated, so its order
        // guard and its cursor live and die with it — and a stream this route
        // answers carries no event ids at all, so the cursor stays empty.
        val sequence = LookupSequence()
        val failure = typedOutcome(started) {
            awaitHeaderBlock(call).use { response ->
                requireEventStream(response)
                sendEvents(response.body, started, sequence, ReplayCursor())
            }
        }
        close(failure)
    }

    /** Runs [exchange] and answers the typed failure it ended as, or null when
     *  it completed. Cancellation of the collecting coroutine is rethrown,
     *  never typed as a failure. */
    private suspend fun typedOutcome(started: TimeMark, exchange: suspend () -> Unit): ClientFailure? =
        try {
            exchange()
            null
        } catch (cancellation: CancellationException) {
            // A caller that went away outranks anything the transport reported,
            // including the deadline cancelling the call reports as a timeout.
            if (coroutineContext.isActive) ClientFailure.Interrupted else throw cancellation
        } catch (failure: Exception) {
            when {
                !coroutineContext.isActive ->
                    throw CancellationException("the lookup was cancelled", failure)

                // The budget elapsed: a call this client's own timeout cancelled
                // surfaces as whatever that cancellation looked like on the wire,
                // and it is the deadline that the caller needs to hear about.
                started.elapsedNow() >= configuration.lookupDeadline -> ClientFailure.Timeout

                else -> typedStreamFailure(failure)
            }
        }

    /** The response header block of [call], awaited without occupying a thread:
     *  `enqueue` runs the connection on OkHttp's dispatcher, and cancelling this
     *  coroutine cancels the call exactly as in the JSON transport. */
    private suspend fun awaitHeaderBlock(call: Call): Response =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, failure: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.failure(failure))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (!continuation.isActive) {
                        response.close()
                        return
                    }
                    // Cancelling this call races the header block: whoever loses
                    // closes the response it is holding.
                    continuation.resume(response) { _, abandoned, _ -> abandoned.close() }
                }
            })
        }

    /** Reads [body] incrementally, [send]s every contract event in stream order,
     *  and returns after the first valid terminal event or at the stream's end.
     *
     *  The parser belongs to this stream alone: it holds state across reads, and
     *  two connections — or two collections of one Flow — must not share one.
     *  [sequence] and [cursor] are the opposite: the durable-job exchange hands
     *  the same pair to every connection of one collection (#172), so a stream
     *  that resumes where the last one stopped repeats no event and re-runs no
     *  order rule. [started] is when this collection began — the lookup deadline
     *  is measured from it for the whole exchange, connections and the waits
     *  between them included, so a server that keeps bytes arriving cannot reset
     *  the budget the way an idle timeout resets. */
    private suspend fun ProducerScope<LookupEvent>.sendEvents(
        body: ResponseBody,
        started: TimeMark,
        sequence: LookupSequence,
        cursor: ReplayCursor,
    ) {
        val parser = SseParser()
        val source = body.source()
        stream@ while (true) {
            if (started.elapsedNow() >= configuration.lookupDeadline) {
                throw ClientFailure.Timeout
            }
            // `request(1)` blocks until the stream's next byte and answers false
            // only at EOF, and the bytes it made available reach the parser in
            // bounded pieces: a frame is delivered as soon as the server has
            // dispatched it, not when the body ends.
            if (!source.request(1L)) break
            val chunk = source.buffer.readByteArray(minOf(source.buffer.size, CHUNK_BYTES))
            for (frame in parser.feed(chunk)) {
                // The cursor has the first word on every frame: a frame another
                // connection of this collection already processed is dropped
                // before it can reach the order guard, where its second copy
                // would look like a forbidden order.
                if (cursor.alreadyProcessed(frame.id)) continue
                // Unknown event names decode to null and are skipped — their ids
                // counted all the same, so a stream that dropped after one is
                // resumed past it. A known name that the frame or order rules
                // reject throws before any of that frame can reach the collector.
                val event = frame.decodeEvent() ?: continue
                sequence.accept(event)
                send(event)
                if (sequence.isTerminal) break@stream
            }
        }
        // The stream's end. A pending frame whose dispatching blank line never
        // arrived was discarded by the parser — its id was never processed, so
        // the cursor still stops at the last frame that arrived whole — and the
        // guard turns a stream that stopped before its terminal event into
        // SseIncompleteException.
        parser.finish()
        sequence.finish()
    }

    // ---- response verification and failure typing --------------------------------

    /** A non-success status is the JSON error the contract says it is — this
     *  route answers every pre-stream refusal with the envelope the JSON
     *  operations carry — and a success must be the stream this client reads. */
    private fun requireEventStream(response: Response) {
        if (!response.isSuccessful) {
            throw ClientFailure.Http(response.code, decodeError(response))
        }
        val contentTypes = response.headers.values("Content-Type")
        val isEventStream = contentTypes.size == 1 &&
            contentTypes.single().lowercase().contains(EVENT_STREAM)
        if (!isEventStream) throw ClientFailure.InvalidResponse
    }

    private fun decodeError(response: Response): ApiError? = try {
        WireJson.decodeError(response.body.string())
    } catch (failure: Exception) {
        // A redirect, an empty body, or a body that is not this envelope carries
        // no decodable API error; the status alone is the verdict.
        null
    }

    /** Types what went wrong once the exchange is under way. The SSE layer's
     *  outcomes are the ticket's two distinct stream failures; everything that
     *  broke the socket keeps the JSON transport's classification, so one client
     *  reports one network the same way on both halves. */
    private fun typedStreamFailure(failure: Exception): ClientFailure = when (failure) {
        is ClientFailure -> failure
        is SseProtocolException -> ClientFailure.InvalidResponse
        is SseIncompleteException -> ClientFailure.Interrupted
        is IOException -> classify(failure)

        // Nothing else is expected on this path; an exception this contract does
        // not classify is reported as the interrupted call it looks like.
        else -> ClientFailure.Interrupted
    }

    /** [JsonCardTransport]'s classification of an OkHttp I/O failure, kept
     *  identical: the call timeout and a socket read timeout are
     *  [ClientFailure.Timeout]; an unrelated interrupted read is
     *  [ClientFailure.Interrupted]; an unresolving host, a refused connection and
     *  a missing route are [ClientFailure.Unreachable]; anything else that broke
     *  the exchange mid-flight is [ClientFailure.Disconnected]. The transport
     *  keeps its own copy private, so the rule is restated here rather than put
     *  behind a new shared type. */
    private fun classify(failure: IOException): ClientFailure = when (failure) {
        is SocketTimeoutException -> ClientFailure.Timeout
        is InterruptedIOException ->
            if (failure.message?.contains("timeout", ignoreCase = true) == true) {
                ClientFailure.Timeout
            } else {
                ClientFailure.Interrupted
            }

        is UnknownHostException,
        is ConnectException,
        is NoRouteToHostException,
        is PortUnreachableException,
        -> ClientFailure.Unreachable

        else -> ClientFailure.Disconnected
    }

    private companion object {
        const val LOOKUPS_PATH = "api/v1/lookups"

        /** The durable job route (GH-285): the submit lives here and the
         *  events call at `<this>/{jobId}/events`. */
        const val LOOKUP_JOBS_PATH = "api/v1/lookup-jobs"

        /** Both spellings this client uses for the contract's stream: the `Accept`
         *  it asks for and the media type a success must carry. */
        const val EVENT_STREAM = "text/event-stream"

        /** The resume cursor of the events call (contract §5): everything the
         *  connection before this one processed, so the answer starts one event
         *  later. #172; absent on a first connection. */
        const val LAST_EVENT_ID_HEADER = "Last-Event-ID"

        const val CHUNK_BYTES = 8192L

        /** #172: how many times one collection may ask the same job for its
         *  events again after a connection ended without its terminal event. */
        const val MAX_RECONNECTS = 3

        /** #172: the pause between two events connections of one collection,
         *  paid out of the same lookup budget those connections run under. */
        val RECONNECT_WAIT = 1.seconds
    }
}

/** How [lookup] reaches the backend (GH-285): one sealed choice the app does
 *  not turn on until #170, so a default-constructed client keeps the
 *  request-tied stream that main runs today.
 *
 *  - [RequestStream] is the exchange this client has always run: one
 *    cancellable `POST /api/v1/lookups` per collection, framed by [SseParser].
 *  - [Jobs] is the durable job exchange of the lookup job contract
 *    (docs/plan/mvp-lookup-job-contract.md): `POST /api/v1/lookup-jobs` with
 *    the installation's device token and an idempotency key, then
 *    `GET /api/v1/lookup-jobs/{jobId}/events` with the same token, both under
 *    one lookup deadline and one collector cancellation. */
sealed interface LookupTransport {

    /** The request-tied `POST /api/v1/lookups` exchange, the default. */
    data object RequestStream : LookupTransport

    /** The durable job exchange. [deviceToken] supplies the installation's
     *  device token (contract §4), sent as `Authorization: Bearer` on the
     *  submit and on the events call alike; it is called once per collection,
     *  and its suspension is inside the collection's deadline and
     *  cancellation. */
    class Jobs(val deviceToken: suspend () -> String) : LookupTransport
}

/** Where one collection of the durable-job exchange has got to (#172): the id of
 *  the last frame it processed, kept both exactly as the backend wrote it — the
 *  cursor a reconnecting events call sends back as `Last-Event-ID`, which the
 *  contract reads as "I have everything through this number" (§5) — and as that
 *  number, so a frame arriving with a number this collection already passed can
 *  be recognised as the replay it is.
 *
 *  One per collection, not per connection, and every processed frame counts:
 *  including the `progress` frames the collector never saw, since a stream that
 *  dropped after one must resume past it. A frame with no `id:` line, or an id
 *  this client cannot read as a decimal number, leaves the cursor where it is —
 *  §5 answers a non-decimal cursor with `400 invalid_event_cursor`, and a
 *  reconnect after a stream that carried no ids belongs on the whole log anyway. */
private class ReplayCursor {

    /** The cursor to send on the next events call, as the backend wrote it, or
     *  null when this collection has processed no numbered frame yet. */
    var lastEventId: String? = null
        private set

    /** [lastEventId] read as a number, or null when no decimal id has arrived. */
    private var number: Long? = null

    /** Answers whether [id] names a frame this collection already processed —
     *  in which case the caller drops it — and otherwise moves the cursor to it,
     *  so a reconnect asks for what comes after it. Numbers decide the order
     *  (`10` is one past `9`, not below it), never the text. */
    fun alreadyProcessed(id: String?): Boolean {
        val seen = id?.numberOrNull() ?: return false
        val known = number
        if (known != null && seen <= known) return true
        lastEventId = id
        number = seen
        return false
    }

    /** This id text as a decimal number, or null when it is empty, signed, too
     *  long for a [Long], or holds anything but decimal digits. */
    private fun String.numberOrNull(): Long? =
        if (isNotEmpty() && all { it in '0'..'9' }) toLongOrNull() else null
}

/** [source] re-armed as one PhraseMatch operation's client.
 *
 *  Every setting that decides *how* the transport reaches the backend —
 *  dispatcher, connection pool, interceptors, listeners, protocols — comes from
 *  [source] and survives; every setting that decides *what this contract allows*
 *  is set here: neither redirect mode, no response cache (a cached card or
 *  stream could hand the caller a revision and a provider verdict that are no
 *  longer stored), no connection retry (the one-shot body must not be
 *  retransmitted behind the caller's back), and [deadline] as the call timeout
 *  and as the connect, read and write timeout alike, so OkHttp's 10 s defaults
 *  can neither cut an operation short of its budget nor idle past it. */
private fun OkHttpClient.forOperation(deadline: Duration): OkHttpClient = newBuilder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .cache(null)
    .callTimeout(deadline)
    .connectTimeout(deadline)
    .readTimeout(deadline)
    .writeTimeout(deadline)
    .build()
