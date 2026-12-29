package dev.phrasematch.android.network

import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.WireJson
import kotlinx.serialization.SerializationException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction

/** One completed SSE frame: an event name, its (joined) data lines, and the
 *  id its `id:` line carried — null when it carried none.
 *
 *  The contract frames every event as one `id:` line, one `event:` line and
 *  one `data:` line (a single UTF-8 JSON object on one line) followed by a
 *  blank line; the parser also tolerates the general SSE rule of multiple
 *  `data:` lines per frame, joined with newlines, and defaults a frame without
 *  an `event:` line to the SSE default event name `message`. The id travels
 *  exactly as the server wrote it, and belongs to its own frame alone:
 *  [SseParser] clears it for every frame, so a frame without an `id:` line
 *  reports null rather than inheriting an earlier frame's number. */
data class SseFrame(val event: String, val data: String, val id: String? = null) {

    /** Decodes this frame's payload under its event name through
     *  [WireJson.decodeEvent]. Unknown event names answer null — the
     *  caller skips them. A known name whose payload WireJson rejects
     *  surfaces as [SseProtocolException] carrying the original
     *  serialization failure as its cause, so every frame-level protocol
     *  problem reaches consumers as the one protocol exception type. */
    fun decodeEvent(): LookupEvent? =
        try {
            WireJson.decodeEvent(event, data)
        } catch (e: SerializationException) {
            throw SseProtocolException("the payload of event '$event' failed strict decoding", e)
        }
}

/** Incremental server-sent-events parser over raw response bytes
 *  (GH-58/5, extracted from #77; mirrors the shared Swift `SSEParser`).
 *
 *  Framing is independent of network chunk boundaries: bytes are buffered
 *  until a complete line arrives, then decoded as UTF-8, so a multibyte
 *  character split across feeds reassembles intact. Each fed byte is scanned
 *  for a line terminator at most once, so a long stream stays linear to
 *  parse whatever the chunking.
 *
 *  - LF and CRLF line endings are accepted; a lone CR at the end of the
 *    buffer (a CRLF delimiter split across feeds) stays pending until its
 *    LF arrives.
 *  - `:` comment lines are ignored anywhere.
 *  - A field value keeps everything after the first colon minus exactly one
 *    leading space; a field without a colon has an empty value. `id:` becomes
 *    the completed frame's [SseFrame.id] verbatim and per frame — a frame with
 *    no `id:` line has none, whatever an earlier frame carried — while `retry`
 *    and unknown fields are skipped (forward compatibility).
 *  - A frame is dispatched only on the blank line that terminates it.
 *    [finish] (EOF) discards a pending frame whose blank line never
 *    arrived; it does not flush one. The caller treats a stream that ends
 *    before its terminal event as interrupted via [LookupSequence]. */
class SseParser {

    private companion object {
        const val LINE_FEED: Byte = 0x0A
        const val CARRIAGE_RETURN: Byte = 0x0D

        /** Consumed-prefix length that triggers compaction of the buffer. */
        const val COMPACT_THRESHOLD = 8192
    }

    /** Strict UTF-8 decoder: malformed or unmappable bytes raise
     *  [CharacterCodingException] instead of being replaced with U+FFFD.
     *  Not thread-safe, so each parser owns one; a parser instance is fed
     *  from one stream at a time. */
    private val strictUtf8: CharsetDecoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)

    private var buffer = ByteArray(0)
    private var size = 0

    /** Start of the current (possibly partial) line within [buffer]. */
    private var lineStart = 0

    /** Index into [buffer] where the next line-terminator scan resumes.
     *  Bytes before it were already scanned, so every fed byte is examined
     *  at most once, whatever the chunking. */
    private var scanFrom = 0

    private var eventName: String? = null

    /** The pending frame's own id line, verbatim, or null when it carried
     *  none. Cleared for every frame — including by [finish] and by a frame
     *  that dispatches without an `id:` line — so an id never carries over. */
    private var frameId: String? = null
    private val dataLines = ArrayList<String>()
    private var frameOpen = false

    /** Feeds raw bytes from the response body. Returns every frame completed
     *  by a blank line during this feed. Safe to call with any chunking,
     *  including one-byte feeds and feeds that split a CRLF or a multibyte
     *  UTF-8 character. */
    fun feed(bytes: ByteArray): List<SseFrame> {
        ensureCapacity(bytes.size)
        System.arraycopy(bytes, 0, buffer, size, bytes.size)
        size += bytes.size

        val frames = ArrayList<SseFrame>()
        while (scanFrom < size) {
            val lineEnd = indexOfLineFeed(scanFrom)
            if (lineEnd < 0) {
                // No terminator yet. Remember how far the scan reached so
                // the next feed examines only the newly appended bytes.
                scanFrom = size
                break
            }
            // Strip the CR of a CRLF terminator. A lone CR at the end of the
            // buffer (CRLF split across feeds) stays buffered: it is only
            // ever stripped once its LF has arrived.
            val contentEnd =
                if (lineEnd > lineStart && buffer[lineEnd - 1] == CARRIAGE_RETURN) lineEnd - 1 else lineEnd
            val line = decodeLine(lineStart, contentEnd)
            lineStart = lineEnd + 1
            scanFrom = lineEnd + 1
            consumeLine(line)?.let { frames.add(it) }
            // Drop the consumed prefix so a long stream does not grow the
            // buffer without bound.
            if (lineStart >= COMPACT_THRESHOLD) {
                System.arraycopy(buffer, lineStart, buffer, 0, size - lineStart)
                size -= lineStart
                scanFrom -= lineStart
                lineStart = 0
            }
        }
        return frames
    }

    /** Signals EOF. Per the SSE framing algorithm a frame is dispatched only
     *  on the blank line that terminates it, so a trailing frame missing
     *  that blank line is discarded, not flushed. The parser returns to its
     *  initial state afterwards. */
    fun finish() {
        buffer = ByteArray(0)
        size = 0
        lineStart = 0
        scanFrom = 0
        eventName = null
        frameId = null
        dataLines.clear()
        frameOpen = false
    }

    // ---- private ----------------------------------------------------------

    private fun ensureCapacity(extra: Int) {
        val required = size + extra
        if (required <= buffer.size) return
        // Grow geometrically: repeated small feeds then copy the buffered
        // prefix only when capacity runs out, not on every feed.
        buffer = buffer.copyOf(maxOf(required, buffer.size * 2))
    }

    /** Decodes one complete line's bytes as strict UTF-8. A line is decoded
     *  only once its LF has arrived (an unterminated tail stays buffered and
     *  is discarded by [finish]), so malformed bytes surface as a protocol
     *  failure at the line boundary, never as a replaced U+FFFD. */
    private fun decodeLine(start: Int, end: Int): String {
        return try {
            strictUtf8.decode(ByteBuffer.wrap(buffer, start, end - start)).toString()
        } catch (e: CharacterCodingException) {
            throw SseProtocolException("an SSE line contains malformed UTF-8", e)
        }
    }

    /** Index of the first LF at or after [from], or -1. */
    private fun indexOfLineFeed(from: Int): Int {
        for (i in from until size) {
            if (buffer[i] == LINE_FEED) return i
        }
        return -1
    }

    private fun consumeLine(line: String): SseFrame? {
        if (line.isEmpty()) {
            // The blank line that terminates the frame; a blank line outside
            // a frame (including at the very start of the stream) dispatches
            // nothing.
            if (!frameOpen) return null
            return takePendingFrame()
        }
        // SSE comment: a line starting with a colon. Ignored anywhere.
        if (line[0] == ':') return null

        val colon = line.indexOf(':')
        val name: String
        val value: String
        if (colon >= 0) {
            name = line.substring(0, colon)
            // Per the SSE specification, strip exactly one leading space
            // from the field value ("event: accepted" -> "accepted"). A
            // colon at the end of the line leaves an empty value.
            value = if (colon + 1 < line.length && line[colon + 1] == ' ') {
                line.substring(colon + 2)
            } else {
                line.substring(colon + 1)
            }
        } else {
            // A field with no colon has an empty value.
            name = line
            value = ""
        }

        frameOpen = true
        when (name) {
            "event" -> eventName = value
            "data" -> dataLines.add(value)
            // The frame's cursor, carried to [SseFrame.id] verbatim. `retry`
            // and unknown fields are not part of the contract; ignoring them
            // keeps the parser forward compatible.
            "id" -> frameId = value
        }
        return null
    }

    private fun takePendingFrame(): SseFrame {
        val frame = SseFrame(
            event = eventName ?: "message",
            data = dataLines.joinToString("\n"),
            id = frameId,
        )
        eventName = null
        frameId = null
        dataLines.clear()
        frameOpen = false
        return frame
    }
}