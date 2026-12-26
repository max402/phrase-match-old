package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.lookup.LookupJobEvent
import app.phrasematch.lookup.LookupJobStatus
import app.phrasematch.lookup.LookupJobStore
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter

/**
 * The tail of one job's durable event log onto one `GET
 * /api/v1/lookup-jobs/{jobId}/events` exchange (#170, contract §5): it sends
 * every stored event after the caller's cursor as the frame §5 pins it —
 * `id: <sequence>`, `event: <kind>`, `data: <payload exactly as stored>`, and
 * the blank line — one `send` per frame, then keeps the exchange open and polls
 * [LookupJobStore.readEvents] every [POLL_MILLIS] for the frames the worker
 * appends while the caller is connected, closing after the log's one terminal
 * event.
 *
 * Replay and live delivery are the same loop over the same cursor read, which is
 * why a reconnect is a resubscription and not a lookup: the events were stored
 * before they were flushed (#153's append assigns the number in the transaction
 * that writes the event), so this class only ever reads numbers greater than the
 * one it last sent and frames what it finds unchanged. A cursor at or past a
 * terminal job's terminal event gets an empty body: the first poll finds nothing
 * past the cursor, the job is already `completed` or `failed`, and the log can
 * hold nothing more (§5), so the stream closes instead of waiting out its
 * timeout for a frame that can never arrive.
 *
 * **This loop is a subscriber, never a participant.** #169 gave the job to the
 * worker, and nothing here claims, appends, finalizes, or renews anything: the
 * only writes a subscriber can cause are reads. A client that goes away, an
 * emitter that times out, and a `send` that fails all end *this* loop and this
 * exchange, and the job runs on to its own terminal event whether anyone is
 * watching or not — the reason the AC's reconnect test can cut a stream mid-call
 * and still find the provider called exactly once.
 *
 * **The pool is this class's own**: [STREAM_WORKERS] threads, a
 * [SynchronousQueue] in front of them so a submission is either accepted by a
 * free worker or refused outright rather than queued, and an emitter timeout of
 * [STREAM_TIMEOUT_MILLIS] — the 120 seconds a client waits for a lookup, not the
 * 10 seconds §6 puts on the request-tied lookup stream, and not MVC's async pool
 * either. A submission the pool refuses because all [STREAM_WORKERS] tails are
 * running is §8's retryable `busy` and it is raised **before** the stream opens,
 * because `open` returns no emitter in that case and the controller has not yet
 * handed MVC a body to fail. That pool is deliberately a plain
 * [ThreadPoolExecutor] held in a field rather than a
 * [org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor] bean:
 * Spring's async support and Boot's task executor are chosen by bean, and a
 * second pool that is *visible as a bean* is a pool something else can be wired
 * onto. Being a plain field is also what makes [destroy] meaningful — the context
 * closing shuts this pool down, so no tail outlives the application that opened
 * it.
 *
 * Frames go through the plain [ResponseBodyEmitter] rather than `SseEmitter`,
 * exactly as [LookupController] does for its stream: `SseEmitter` treats its
 * argument as an event's *data*, so framing an `event:` line through it would
 * nest it inside a `data:` line. Payloads arrive as stored text and are sent as
 * stored text: §5 promises a replayed frame byte-identical to the frame the
 * client would have seen live, and re-serializing a payload would reorder
 * members and break that promise for no gain.
 */
@Component
class LookupJobEventStream(private val jobStore: LookupJobStore) : DisposableBean {

    /**
     * The tails currently running or arriving: [STREAM_WORKERS] threads and no
     * queue, so the ninth concurrent subscriber is refused rather than made to
     * wait behind eight open streams it would then have to wait on.
     */
    private val workers = ThreadPoolExecutor(
        STREAM_WORKERS,
        STREAM_WORKERS,
        KEEP_ALIVE_MILLIS,
        TimeUnit.MILLISECONDS,
        SynchronousQueue(),
        namedTailThreads(),
    )

    /**
     * The stream for [jobId]'s events after [cursor]: an emitter carrying §5's
     * frames, already tailed by a loop on this class's own pool, with the §5
     * timeout on the exchange. Ownership and the cursor's shape are the route's
     * decision and are settled before this is called, which is why nothing here
     * can answer 400, 401 or 403 — the only refusal left is this pool's.
     *
     * @throws ApiException §8's `busy` when every tail is occupied: the caller
     * is asked to retry, and no stream, job work or storage read was started.
     */
    fun open(jobId: UUID, cursor: Long): ResponseBodyEmitter {
        val emitter = ResponseBodyEmitter(STREAM_TIMEOUT_MILLIS)
        val subscription = Subscription()
        // The exchange's three endings all mean "this subscriber has stopped
        // watching": MVC's timeout, a write error (the container's way of
        // reporting a client that went away), and the completion that follows
        // either, including the completion this loop causes itself. Each one
        // stops the loop and nothing else — no claim, no append, no lease, and
        // no part of the job.
        emitter.onTimeout { subscription.stop() }
        emitter.onError { subscription.stop() }
        emitter.onCompletion { subscription.stop() }
        try {
            workers.execute {
                subscription.attachCurrentThread()
                try {
                    tail(jobId, cursor, emitter, subscription)
                } finally {
                    // Drop the thread before anything later can interrupt through
                    // this subscription, and clear the flag this stream's own
                    // cancellation may have left: the thread goes back to the
                    // pool to run somebody else's tail.
                    subscription.finish()
                    Thread.interrupted()
                }
            }
        } catch (rejection: RejectedExecutionException) {
            throw ApiException(ApiErrorCode.BUSY, "all $STREAM_WORKERS job event streams are running — try again shortly")
        }
        return emitter
    }

    /** §6's contract for a bean that owns threads: shut the pool down as the context closes. */
    override fun destroy() {
        workers.shutdown()
        if (!workers.awaitTermination(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
            workers.shutdownNow()
        }
    }

    /**
     * One subscriber's whole read: [cursor]'s successor onward, the stored
     * frames first, then the log's later arrivals at every [POLL_MILLIS] until
     * the log closes, the job stops being there, or this subscriber stops being
     * one.
     *
     * Everything an ending looks like from here is an ending of *this* exchange,
     * and is treated as one: a failed write is the client going away
     * ([ResponseBodyEmitter] reports it as `IOException`), an interrupt is this
     * subscriber's cancellation arriving at its own sleep or write, and a
     * storage read that fails is the same failure any other read of this job
     * would have met — the job is unaffected by any of them, so nothing here
     * retries, records, or compensates. The only thing every ending has in
     * common is that the response is closed, which the [finally] does whatever
     * happened.
     */
    private fun tail(jobId: UUID, cursor: Long, emitter: ResponseBodyEmitter, subscription: Subscription) {
        var lastSent = cursor
        var lastWrite = System.nanoTime()
        try {
            while (!subscription.isStopped) {
                // The status is read first because §7 commits a job's terminal
                // event and its terminal status in one transaction: a log that
                // already reads as closed has its terminal frame in the rows the
                // event read below can still find. Asking the other way round
                // could answer an empty read with "closed" — the commit landing
                // between the two queries — and end the exchange without ever
                // sending that frame.
                val closed = isLogClosed(jobId)
                val events = jobStore.readEvents(jobId, lastSent)
                if (events.isEmpty()) {
                    // Nothing past the cursor. Either the job is still running
                    // and its next frame has not been written yet — poll again —
                    // or the log was already closed before this read: §5 keeps a
                    // terminal job's log closed and a purged job has no log at
                    // all, and both answer this cursor with no frames and a
                    // closed body.
                    if (closed) {
                        break
                    }
                    // §5 allows comment lines, and this one is how a subscriber
                    // that went away mid-call is noticed: nothing is written to
                    // an idle stream otherwise, so a client whose socket is gone
                    // shows up as a failed write here, within HEARTBEAT_SECONDS
                    // of the last frame, instead of holding a pool thread until
                    // the exchange times out.
                    if (System.nanoTime() - lastWrite >= TimeUnit.SECONDS.toNanos(HEARTBEAT_SECONDS)) {
                        emitter.send(":\n\n", SSE_MEDIA_TYPE)
                        lastWrite = System.nanoTime()
                    }
                } else {
                    var reachedTerminal = false
                    for (event in events) {
                        emitter.send(frameOf(event), SSE_MEDIA_TYPE)
                        lastWrite = System.nanoTime()
                        lastSent = event.sequence
                        if (event.kind.terminal) {
                            reachedTerminal = true
                            break
                        }
                    }
                    if (reachedTerminal) {
                        break
                    }
                }
                Thread.sleep(POLL_MILLIS)
            }
            Thread.interrupted()
        } catch (@Suppress("TooGenericExceptionCaught") unexpected: RuntimeException) {
            // A stopped subscriber's own cancellation can surface as a failed
            // read or send, so only a failure of a watched stream is reported.
            if (!subscription.isStopped) {
                LOGGER.warn("job event stream for job {} ended by a failure", jobId, unexpected)
            }
        } catch (@Suppress("SwallowedException") clientGone: IOException) {
        } catch (@Suppress("SwallowedException") canceled: InterruptedException) {
        } finally {
            Thread.interrupted()
            closeQuietly(emitter)
        }
    }

    /**
     * Whether [jobId]'s log can hold no further event: the job is terminal, or
     * its row and log are gone (§6's purge, whose `410 job_expired` answer is
     * #281's and belongs to the route, not to this loop — here it only says
     * "there is nothing left to tail").
     */
    private fun isLogClosed(jobId: UUID): Boolean {
        val job = jobStore.findJob(jobId) ?: return true
        return job.status == LookupJobStatus.COMPLETED || job.status == LookupJobStatus.FAILED
    }

    /**
     * Ends the exchange. A completion that fails means the response is over
     * already — timed out, cancelled, or the client went away — and there is
     * nothing left to close.
     */
    private fun closeQuietly(emitter: ResponseBodyEmitter) {
        try {
            emitter.complete()
        } catch (@Suppress("TooGenericExceptionCaught") alreadyOver: RuntimeException) {
        } catch (@Suppress("SwallowedException") alreadyOver: IOException) {
        }
    }

    /**
     * One subscriber as the exchange sees it: whether it is still watching, and
     * the one thread that is doing the watching — [stop] interrupts that thread
     * so a subscriber cancelled mid-write or mid-sleep stops promptly rather
     * than at its next poll. The thread reference is cleared as the loop leaves,
     * so a completion that arrives late can only ever interrupt the loop it
     * belongs to and never the next one the pooled thread picks up.
     */
    private class Subscription {

        private val stopped = AtomicBoolean(false)

        @Volatile
        private var loopThread: Thread? = null

        /** Whether this subscriber has stopped watching. */
        val isStopped: Boolean
            get() = stopped.get()

        fun attachCurrentThread() {
            loopThread = Thread.currentThread()
        }

        fun finish() {
            loopThread = null
        }

        fun stop() {
            stopped.set(true)
            loopThread?.interrupt()
        }
    }

    companion object {
        /** §5's/§6's bound on one job event stream: the 120 seconds a client waits for a lookup. */
        const val STREAM_TIMEOUT_MILLIS: Long = 120_000L

        /** The tails this pool runs at once; a ninth concurrent subscriber is §8's `busy`. */
        const val STREAM_WORKERS: Int = 8

        /** How often the tail looks at the log again while its subscriber is still watching. */
        const val POLL_MILLIS: Long = 100L

        /** How long one subscriber may hold the stream without a write before a §5 comment line probes whether it is still there. */
        const val HEARTBEAT_SECONDS: Long = 15L

        /** A pool of core-sized size never idles a thread down, so the keep-alive is nothing's. */
        const val KEEP_ALIVE_MILLIS: Long = 0L

        /** How long [destroy] waits for tails to end on their own before interrupting them. */
        const val SHUTDOWN_GRACE_SECONDS: Long = 2L

        /**
         * The media type every frame is written as, so the response's own type
         * comes out §5's UTF-8 event stream however the container arrives at it.
         */
        val SSE_MEDIA_TYPE: MediaType = MediaType("text", "event-stream", StandardCharsets.UTF_8)

        private val LOGGER: Logger = LoggerFactory.getLogger(LookupJobEventStream::class.java)

        /** The tail threads, named for what they are tails of and daemons so a stray one cannot hold the process. */
        fun namedTailThreads(): ThreadFactory {
            val count = AtomicLong(1)
            return ThreadFactory { runnable ->
                Thread(runnable, "job-event-stream-${count.getAndIncrement()}").apply { isDaemon = true }
            }
        }

        /** §5's frame for one stored event: its number, its name, its payload as stored, and the dispatching blank line. */
        fun frameOf(event: LookupJobEvent): String =
            "id: ${event.sequence}\nevent: ${event.kind.wireValue}\ndata: ${event.payload}\n\n"
    }
}
