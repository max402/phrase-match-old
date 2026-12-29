package dev.phrasematch.android.fixture

import android.content.res.AssetManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

// The instrumentation fixture backend (GH-58 split, issue #130).
//
// It is a real loopback HTTP server, so an instrumentation test drives the
// production OkHttp client, the production SSE parser and the production wire
// codec over a real socket: nothing here is an OkHttp interceptor, a fake
// transport or an in-process stub. The bytes it serves are the repository's
// own contract fixtures, read straight out of the instrumentation APK's assets
// — cut on their blank-line boundaries and written as they arrived, never
// decoded and re-encoded, so a test sees the exact frames the contract ships.
//
// Streaming is gated: the `accepted` event and any comment preamble go out at
// once, the `preview` frame waits behind the preview gate and the `complete`
// or `lookup_error` frame waits behind the terminal gate — the same gate rule
// the iOS fixture transport settled on, which is why `stored.sse` (no preview)
// and `error.sse` (a terminal `lookup_error`) need no special case here
// either. The gates decide *when* a frame is written, so a test releases the
// stage it is asserting on and nothing else can run ahead of it. They are the
// server's own gates rather than one queued fixture's, which is what makes the
// server a one-staged-exchange-at-a-time server: see the `enqueueFixture`
// contract.
//
// The server is small on purpose. One accept thread, one worker thread per
// exchange, and one watcher thread per exchange that notices the client going
// away. HTTP/1.1 is implemented only as far as this contract needs it: the
// request line, the headers, a `Content-Length` body, and responses that end
// with the socket — `Connection: close` and no `Content-Length` on the stream,
// so the body's end is the close and a stream cut short by `disconnect()` is a
// truncated body rather than a lie about its length.

/**
 * A closeable loopback fixture server for instrumentation tests.
 *
 * [start] binds loopback and answers with the endpoint a test injects into its
 * [TestAppContainer]; [enqueueFixture] queues one contract fixture as the
 * answer to the next job's events request; [releasePreview] and [releaseTerminal] let the
 * two gated stages of a queued stream go out independently; [disconnect]
 * breaks every exchange in flight so a real client sees a real interruption;
 * [requestCount] reports how many requests arrived; and [close] shuts the
 * listener, the workers and the queued fixtures down.
 *
 * The two gates belong to the server rather than to a queued fixture, so it
 * stages **one exchange at a time**: enqueue the next fixture once the previous
 * exchange has ended, and release a stage only while the exchange that needs it
 * is the one the gate is holding (see [enqueueFixture]).
 *
 * ## What is modelled, and what happens to anything else
 *
 * The modelled routes are the contract's two job routes, each matched on the
 * tail of the path, so a deployment behind a prefix is the same route:
 * `POST` to `api/v1/lookup-jobs`, which answers `201` with the
 * `mvp/job-submit.json` fixture — the job the client will then follow — and
 * `GET` to `api/v1/lookup-jobs/{jobId}/events`, which answers with the next
 * queued fixture, streamed stage by stage exactly as the lookups route always
 * did. The submit's `Authorization` and `Idempotency-Key` headers are not
 * interpreted: this fixture is about what the backend sends back.
 *
 * A request on any other route, with any other method, or an events request
 * with nothing queued is answered `404 not_found` with the contract's error
 * envelope, so the client gets the typed verdict rather than a hang, and is
 * *recorded* in [unexpectedRoutes]. [close] refuses to finish quietly while
 * such a route is unclaimed: an unmodelled request is a test that asked the
 * wrong question, and it must fail, not pass silently. [takeUnexpectedRoutes]
 * claims them when the unexpected route *is* the thing under test.
 *
 * ## Teardown
 *
 * [close] stops accepting, drops queued fixtures, marks every live exchange
 * aborted, opens the gates so a producer parked mid-stream wakes and leaves,
 * and shuts each socket down in both directions before closing it — which is
 * what unblocks a worker parked on a socket read — and then joins its threads
 * under a bounded wait. Because the listening socket is closed and bound with
 * `SO_REUSEADDR`, the very next backend can bind the very same port: a fresh
 * test can use the same mode the previous one used.
 *
 * @param assets the instrumentation APK's assets, where the build wires
 *     `contract/fixtures` verbatim: `mvp/job-generated.sse` and its siblings,
 *     plus the submit fixture `mvp/job-submit.json`, are read from here, by
 *     relative path, on every [enqueueFixture] and every submit.
 * @param port the loopback port to bind, defaulting to `0` — an ephemeral
 *     port. A fixed port proves the previous teardown really released it.
 */
class FixtureBackend(
    private val assets: AssetManager,
    private val port: Int = 0,
) : Closeable {

    /** One gate a queued frame may wait behind. [open] is read and written only
     *  under [FixtureBackend.lock], and a writer held behind a gate polls it —
     *  so a release lands within one poll interval no matter what else is
     *  happening on the lock, and a shut-down server never strands a thread. */
    private class Gate {
        var open = false
    }

    /** One run of frames cut out of a queued fixture: [bytes] plus the frame's
     *  blank line go out together, and [gate] is the gate they wait behind
     *  together (null: write it as soon as the exchange is under way). */
    private class Segment(val bytes: ByteArray, val gate: Gate?)

    /** One queued fixture response: the frames it will serve, in order. */
    private class Fixture(val segments: List<Segment>)

    /** One exchange: its socket, and the flag that tells its writer to stop. */
    private inner class Connection(val socket: Socket) {
        @Volatile
        var aborted = false
    }

    /** The request line of a received request. */
    private class RequestLine(val method: String, val path: String) {
        override fun toString(): String = "$method $path"
    }

    private val lock = Any()
    private val previewGate = Gate()
    private val terminalGate = Gate()

    /** Queued fixtures not yet taken by a request: the pending producers. */
    private val queued = ArrayDeque<Fixture>()
    private val liveConnections = mutableListOf<Connection>()
    private val threads = mutableListOf<Thread>()
    private val seenUnexpectedRoutes = mutableListOf<String>()
    private val requests = AtomicInteger()

    private var listener: ServerSocket? = null
    private var started = false
    private var closed = false

    /** How many requests this server has received, including the one whose
     *  route it refused. */
    val requestCount: Int
        get() = requests.get()

    /** Queued fixtures no request has taken yet. [close] drops them. */
    val pendingFixtures: Int
        get() = synchronized(lock) { queued.size }

    /** Exchanges this server is still holding: a request read, a response
     *  under way or parked mid-stream, the socket still open.
     *
     *  A client that goes away releases its own exchange — the watcher sees the
     *  close, aborts the exchange and shuts the socket, and the writer leaves
     *  its gate at the next poll — so this returns to zero while the server is
     *  still running. A number that stays above zero says a producer is still
     *  parked on a client that has already gone. */
    val liveExchanges: Int
        get() = synchronized(lock) { liveConnections.size }

    /** The requests this server could not model, in arrival order, each as
     *  `METHOD PATH`. Claim them with [takeUnexpectedRoutes] when the refusal
     *  is the point; otherwise [close] fails the test that produced them. */
    val unexpectedRoutes: List<String>
        get() = synchronized(lock) { seenUnexpectedRoutes.toList() }

    /** Bind loopback, start accepting, and answer with the endpoint to inject.
     *
     *  With the default [port] the OS picks a free one, so concurrent runs
     *  never contend; passing the port a previous backend used asks the OS to
     *  prove it is free again. */
    fun start(): HttpUrl {
        val url = synchronized(lock) {
            check(!started) { "the fixture backend has already been started" }
            check(!closed) { "the fixture backend is closed" }
            started = true
            val socket = ServerSocket()
            // A just-closed exchange leaves its listening port in TIME_WAIT;
            // without this the next backend — the next test, or the next run in
            // the same mode — could not bind the same port at all.
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK_HOST), port))
            listener = socket
            "http://$LOOPBACK_HOST:${socket.localPort}".toHttpUrl()
        }
        spawn("fixture-accept") { acceptLoop() }
        return url
    }

    /** Queue the asset at [relativePath] (relative to the wired fixture root,
     *  e.g. `mvp/job-generated.sse`) as the answer to the next job's events
     *  request, and arm both of the server's gates closed.
     *
     *  The bytes are read here rather than when the request arrives: an
     *  unreadable fixture fails the test that queued it instead of leaving a
     *  client waiting on a stream that can never start.
     *
     *  The gates are the server's, not this fixture's, so one staged exchange
     *  at a time is all this server supports, and keeping that exchange
     *  stageable is the caller's rule: **enqueue only after the previous
     *  exchange has ended**, and release a stage while the exchange that wants
     *  it is under way. A release opens whichever exchange the gate is holding
     *  — the one in flight, or the next one served — so enqueueing while
     *  another exchange is parked re-arms a gate that release was meant for and
     *  can put that writer back to sleep before its next poll, and fixtures
     *  queued while the gates are already open are served with those stages
     *  already released. */
    fun enqueueFixture(relativePath: String) {
        val segments = cutFrames(relativePath, readAsset(relativePath))
        synchronized(lock) {
            check(!closed) { "the fixture backend is closed" }
            previewGate.open = false
            terminalGate.open = false
            queued += Fixture(segments)
        }
    }

    /** Open the preview gate, so the `preview` frame of the exchange that gate
     *  is holding — the one in flight, or the next one served — may go out.
     *
     *  It stays open until the next [enqueueFixture] re-arms it, which is what
     *  makes the next exchange stageable from scratch. */
    fun releasePreview() = release(previewGate)

    /** Open the terminal gate, so the terminal frame of the exchange that gate
     *  is holding may go out.
     *
     *  Releasing it does not release a preview — the terminal frame waits
     *  behind its own gate, and a preview that was never released never
     *  overtakes it, because frames go out in order. */
    fun releaseTerminal() = release(terminalGate)

    /** Break every exchange in flight.
     *
     *  Queued fixtures stay queued and the listener stays open — this is the
     *  network dropping, not the backend shutting down — but each open
     *  exchange is aborted and its socket shut down, so a client waiting for
     *  the next frame sees the connection end. A producer parked on a gate
     *  wakes and stops rather than writing into a dead socket. */
    fun disconnect() {
        val live: List<Connection>
        synchronized(lock) {
            // After teardown there is no exchange left to break: close already
            // aborted and shut every one of them down.
            if (closed) return
            live = liveConnections.toList()
        }
        // Abort before shutting the sockets: a producer parked mid-stream then
        // leaves on the abort flag at its next poll, instead of squeezing one
        // more frame into a socket that is on its way out.
        live.forEach { connection -> connection.aborted = true }
        live.forEach { connection -> closeSocket(connection.socket) }
    }

    /** Claim the recorded unexpected routes, clearing them so [close] stays
     *  silent about routes the test was aiming at. */
    fun takeUnexpectedRoutes(): List<String> =
        synchronized(lock) { seenUnexpectedRoutes.toList().also { seenUnexpectedRoutes.clear() } }

    /** Stop accepting, drop queued fixtures, abort and shut down every open
     *  exchange, and join the server's threads.
     *
     *  Idempotent, and it does the whole teardown before it reports: an
     *  unclaimed unexpected route fails the test that produced it, once the
     *  resources behind it are gone. */
    override fun close() {
        val unclaimed: List<String>
        val listenerToClose: ServerSocket?
        val live: List<Connection>
        val toJoin: List<Thread>
        synchronized(lock) {
            if (closed) return
            closed = true
            unclaimed = seenUnexpectedRoutes.toList()
            seenUnexpectedRoutes.clear()
            listenerToClose = listener
            live = liveConnections.toList()
            liveConnections.clear()
            queued.clear()
            toJoin = threads.toList()
        }
        listenerToClose?.let { closeListener(it) }
        live.forEach { connection ->
            connection.aborted = true
            closeSocket(connection.socket)
        }
        toJoin.forEach { thread -> thread.join(JOIN_TIMEOUT_MILLIS) }
        toJoin.filter { it.isAlive }.forEach { thread ->
            thread.interrupt()
            thread.join(JOIN_TIMEOUT_MILLIS)
        }
        if (unclaimed.isNotEmpty()) {
            throw IllegalStateException(
                "the fixture backend received unexpected routes and stopped: $unclaimed",
            )
        }
    }

    // ---- serving ---------------------------------------------------------------

    /** The accept loop: one worker thread per accepted exchange, so a stream
     *  parked behind a gate never holds the listener. */
    private fun acceptLoop() {
        while (true) {
            val socket = try {
                requireNotNull(listener).accept()
            } catch (stopped: IOException) {
                return // the listener was closed by close(), or died with it
            }
            val connection = Connection(socket)
            synchronized(lock) {
                if (closed) {
                    closeSocket(socket)
                    return
                }
                liveConnections += connection
            }
            spawn("fixture-request") { serve(connection) }
        }
    }

    /** One exchange: read the request, answer it on the route it names, and —
     *  for an events request — take the queued fixture and stream it stage by
     *  stage.
     *
     *  A job submit is answered `201` with the submit fixture and consumes
     *  nothing from the queue: the queued fixture answers the events request
     *  the client makes next. The stream response carries no `Content-Length`
     *  and says `Connection: close`, so the socket *is* the end of the body:
     *  writing every frame and then closing answers "the stream ended", and
     *  being cut off first answers "the stream stopped short", which is what
     *  the client reports as an interrupted lookup. */
    private fun serve(connection: Connection) {
        val socket = connection.socket
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val request = readRequest(input) ?: return
            requests.incrementAndGet()

            if (request.method == JOB_SUBMIT_METHOD && request.path.endsWith("/$LOOKUP_JOBS_PATH")) {
                writeJobSubmit(socket)
                return
            }

            val modelled = request.method == JOB_EVENTS_METHOD &&
                request.path.endsWith("/events") &&
                request.path.contains("/$LOOKUP_JOBS_PATH/")
            val fixture = if (modelled) synchronized(lock) { queued.removeFirstOrNull() } else null
            if (fixture == null) {
                synchronized(lock) { seenUnexpectedRoutes += request.toString() }
                writeNotFound(socket)
                return
            }

            writeStreamHeaders(socket)
            watchForCancellation(connection, input)
            val output = socket.getOutputStream()
            for (segment in fixture.segments) {
                if (segment.gate != null && !awaitGate(segment.gate, connection)) return
                if (connection.aborted || synchronized(lock) { closed }) return
                output.write(segment.bytes)
                output.write(FRAME_END)
                output.flush()
            }
        } catch (wentAway: IOException) {
            // The client, the listener or this socket went away mid-exchange:
            // the exchange is over, and there is nobody left to report to.
        } finally {
            synchronized(lock) { liveConnections.remove(connection) }
            closeSocket(socket)
        }
    }

    /** Wait for [gate], leaving early when the exchange or the server ends.
     *
     *  False means "stop this stream": the gate never opened for a live
     *  exchange. The gate is *polled*, not waited on: a parked producer then
     *  responds to an abort, a teardown or a release within one poll interval
     *  whatever happened to the notification that would otherwise carry it, and
     *  no thread has to be prodded out of a park to be shut down. */
    private fun awaitGate(gate: Gate, connection: Connection): Boolean {
        while (true) {
            val stopped: Boolean
            val opened: Boolean
            synchronized(lock) {
                stopped = closed || connection.aborted
                opened = !stopped && gate.open
            }
            if (stopped) return false
            if (opened) return true
            Thread.sleep(GATE_POLL_MILLIS)
        }
    }

    private fun release(gate: Gate) {
        synchronized(lock) {
            check(!closed) { "the fixture backend is closed" }
            gate.open = true
        }
    }

    /** Watch the request side of a served exchange for the client going away.
     *
     *  The request body is already consumed, so any further read is either
     *  more client bytes or the close. On the close the exchange is aborted and
     *  its socket shut down, which is how a cancelled collector releases its
     *  fixture producer — the writer is parked on a gate, and it leaves on the
     *  abort flag at its next poll rather than waiting for teardown to notice.
     *  The gates are left alone: only the test opens them, and one exchange
     *  ending must not advance another one's stage. */
    private fun watchForCancellation(connection: Connection, input: InputStream) {
        spawn("fixture-watch") {
            try {
                while (input.read() >= 0) {
                    // More client bytes on a request we have already read in
                    // full: nothing of this contract follows them.
                }
            } catch (wentAway: IOException) {
                // The socket is gone, which is the same verdict as EOF.
            }
            connection.aborted = true
            closeSocket(connection.socket)
        }
    }

    // ---- HTTP, as far as this contract needs it ----------------------------------

    /** The request line and headers, then exactly `Content-Length` body bytes.
     *
     *  The body is read in full and not interpreted: this fixture is about what
     *  the backend sends back. */
    private fun readRequest(input: InputStream): RequestLine? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(' ')
        val method = parts.getOrElse(0) { "" }
        val target = parts.getOrElse(1) { "" }
        val path = target.substringBefore('?')
        var contentLength = -1L
        while (true) {
            val header = readLine(input) ?: break
            if (header.isEmpty()) break
            val separator = header.indexOf(':')
            if (separator <= 0) continue
            val name = header.substring(0, separator).trim().lowercase()
            val value = header.substring(separator + 1).trim()
            if (name == "content-length") contentLength = value.toLongOrNull() ?: -1L
        }
        if (contentLength > 0) readFully(input, contentLength)
        return RequestLine(method, path)
    }

    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        var endedWithNewline = false
        while (true) {
            val next = input.read()
            if (next == -1) break
            if (next == LF) {
                endedWithNewline = true
                break
            }
            line.write(next)
        }
        if (line.size() == 0 && !endedWithNewline) return null
        val text = line.toByteArray().toString(Charsets.UTF_8)
        return if (text.endsWith("\r")) text.dropLast(1) else text
    }

    private fun readFully(input: InputStream, length: Long) {
        val buffer = ByteArray(8 * 1024)
        var remaining = length
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read <= 0) break
            remaining -= read
        }
    }

    private fun writeStreamHeaders(socket: Socket) {
        socket.getOutputStream().write(
            (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: $EVENT_STREAM\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
                ).toByteArray(Charsets.UTF_8),
        )
        socket.getOutputStream().flush()
    }

    /** A job submit's answer: `201` with the `mvp/job-submit.json` fixture,
     *  read here on every submit so the served bytes are the asset's own.
     *  The client uses the document's `jobId` alone, and follows it to the
     *  events route this server models. */
    private fun writeJobSubmit(socket: Socket) {
        val body = readAsset(JOB_SUBMIT_FIXTURE)
        socket.getOutputStream().write(
            (
                "HTTP/1.1 201 Created\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
                ).toByteArray(Charsets.UTF_8)
        )
        socket.getOutputStream().write(body)
        socket.getOutputStream().flush()
    }

    /** An unmodelled request gets the contract's own refusal: 404 `not_found`.
     *  A status the client already knows how to type, and a body it already
     *  knows how to decode, so the test sees a verdict rather than a hang. */
    private fun writeNotFound(socket: Socket) {
        val body = NOT_FOUND_BODY.toByteArray(Charsets.UTF_8)
        socket.getOutputStream().write(
            (
                "HTTP/1.1 404 Not Found\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
                ).toByteArray(Charsets.UTF_8)
        )
        socket.getOutputStream().write(body)
        socket.getOutputStream().flush()
    }

    // ---- fixture bytes ----------------------------------------------------------

    private fun readAsset(relativePath: String): ByteArray =
        try {
            assets.open(relativePath).use { it.readBytes() }
        } catch (missing: IOException) {
            throw IllegalStateException("fixture asset is not readable: $relativePath", missing)
        }

    /** Cut fixture bytes into frame runs and give each run its gate.
     *
     *  Frames are split on their `\n\n` byte pairs, and the delimiter is put
     *  back on write, so the served bytes are the fixture's own: nothing is
     *  re-encoded, and a microsecond `updatedAt` or an em dash leaves the
     *  socket exactly as the contract file carries it. A comment-only run —
     *  the `: generated.sse …` header a fixture starts with — is a preamble,
     *  not a stage: it is carried along with the frame that follows it, so
     *  comments can never be read as a delivered event, and the gate of the
     *  merged run is the gate of that frame. A fixture's *last* frame is never
     *  a preamble, so a carried run always has a frame to ride with and nothing
     *  is left over when the frames run out. */
    private fun cutFrames(relativePath: String, bytes: ByteArray): List<Segment> {
        val frames = splitOnBlankLines(bytes)
        check(frames.isNotEmpty()) { "fixture is empty: $relativePath" }
        val segments = mutableListOf<Segment>()
        var carried = byteArrayOf()
        for ((index, frame) in frames.withIndex()) {
            val gate = gateFor(frame)
            // Only a run that carries no event at all is a preamble. `accepted`
            // is ungated but it *is* a frame, and holding it back behind the
            // next frame's gate would delay the progress event a test waits on.
            val preamble = gate == null && isCommentOnly(frame) && index < frames.size - 1
            if (preamble) {
                carried = carried + frame + FRAME_END
                continue
            }
            segments += Segment(carried + frame, gate)
            carried = byteArrayOf()
        }
        return segments
    }

    /** The gate a frame run waits behind, chosen by the event it names: the
     *  preview stage and the terminal stage are the two the test can release,
     *  and everything else — comments, `accepted` — goes out at once. */
    private fun gateFor(frame: ByteArray): Gate? {
        val text = frame.toString(Charsets.UTF_8)
        for (line in text.lineSequence()) {
            val name = when {
                line.startsWith("event:") -> line.substring("event:".length).trim()
                else -> continue
            }
            when (name) {
                EVENT_PREVIEW -> return previewGate
                EVENT_COMPLETE, EVENT_LOOKUP_ERROR -> return terminalGate
            }
        }
        return null
    }

    /** Whether a frame run carries comments only — the fixture's own header
     *  lines, which are not a stage and must never be mistaken for a delivered
     *  event. */
    private fun isCommentOnly(frame: ByteArray): Boolean {
        for (line in frame.toString(Charsets.UTF_8).lineSequence()) {
            if (line.startsWith("event:") || line.startsWith("data:")) return false
        }
        return true
    }

    private fun splitOnBlankLines(bytes: ByteArray): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        var start = 0
        var index = 0
        while (index < bytes.size) {
            if (index + 1 < bytes.size && bytes[index] == LF_BYTE && bytes[index + 1] == LF_BYTE) {
                frames += bytes.copyOfRange(start, index)
                index += 2
                start = index
            } else {
                index++
            }
        }
        if (start < bytes.size) {
            val tail = bytes.copyOfRange(start, bytes.size)
            if (tail.any { it != CR_BYTE }) frames += tail
        }
        return frames
    }

    // ---- threads and sockets ----------------------------------------------------

    private fun spawn(namePrefix: String, body: () -> Unit) {
        val thread = Thread(body, "$namePrefix-${System.nanoTime()}")
        thread.isDaemon = true
        synchronized(lock) {
            if (closed) return
            threads += thread
        }
        thread.start()
    }

    /** Shut a socket down in both directions and then close it.
     *
     *  A plain `close` does not reliably wake a thread blocked in a read on
     *  that socket; `shutdownInput` does, and `shutdownOutput` lets the peer
     *  see the end instead of a reset. Both are best effort: the socket may
     *  already be gone, which is the state we wanted anyway. */
    private fun closeSocket(socket: Socket) {
        try {
            if (!socket.isClosed) socket.shutdownInput()
        } catch (alreadyGone: IOException) {
            // already half gone
        }
        try {
            if (!socket.isClosed) socket.shutdownOutput()
        } catch (alreadyGone: IOException) {
            // already half gone
        }
        runCatching { socket.close() }
    }

    /** Close the listening socket, which is what releases the port and wakes
     *  the acceptor. A listener has no peer to shut down, so a plain close is
     *  the whole of it; the accept loop treats the resulting exception as
     *  "stopped", and a second close is a no-op. */
    private fun closeListener(socket: ServerSocket) {
        runCatching { socket.close() }
    }

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"

        /** The contract's durable job route: the submit lives here and the
         *  events call at `<this>/{jobId}/events`. */
        const val LOOKUP_JOBS_PATH = "api/v1/lookup-jobs"
        const val JOB_SUBMIT_METHOD = "POST"
        const val JOB_EVENTS_METHOD = "GET"

        /** The submit fixture the `201` answers with, its own bytes. */
        const val JOB_SUBMIT_FIXTURE = "mvp/job-submit.json"

        const val EVENT_STREAM = "text/event-stream"

        const val EVENT_PREVIEW = "preview"
        const val EVENT_COMPLETE = "complete"
        const val EVENT_LOOKUP_ERROR = "lookup_error"

        /** The contract's own refusal for a route this fixture does not model,
         *  in the envelope shape `WireJson.decodeError` accepts. */
        const val NOT_FOUND_BODY =
            """{"code":"not_found","message":"the fixture backend does not model this route","retryable":false}"""

        val FRAME_END = "\n\n".toByteArray(Charsets.UTF_8)
        val LF = 0x0A
        val LF_BYTE = 0x0A.toByte()
        val CR_BYTE = 0x0D.toByte()

        const val GATE_POLL_MILLIS = 50L
        const val JOIN_TIMEOUT_MILLIS = 5_000L
    }
}
