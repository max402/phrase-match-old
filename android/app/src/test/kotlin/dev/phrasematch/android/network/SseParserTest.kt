package dev.phrasematch.android.network

import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.WireJson
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.CharacterCodingException
import java.util.Random

/** GH-58/5: incremental SSE framing for the Android client, extracted from
 *  #77 and mirroring the shared Swift `SSEParser`. Every acceptance
 *  criterion maps to a test here:
 *  - AC1 the three original wire fixtures parse to the same frames whatever
 *    the chunking — one shot, byte by byte (splitting every multibyte UTF-8
 *    character), and seeded random chunk sizes
 *    (fixtureFramesAreIndependentOfChunking,
 *    multibyteCharactersSplitAcrossFeedsStayIntact);
 *  - AC2 a frame is dispatched only on its blank line and an incomplete
 *    final frame is never dispatched — EOF discards it
 *    (frameDispatchesOnlyOnItsBlankLine,
 *    incompleteFinalFramesAreNeverDispatched);
 *  - the framing rules: LF and CRLF including a CRLF split across feeds,
 *    comments anywhere, one optional field space, unknown fields skipped,
 *    multiple data lines joined with LF, and a missing data line
 *    (crlf*, commentsAreIgnored*, *dataLine*, missingData*);
 *  - the `id:` line reaches its own frame and no other one, which is what the
 *    client's reconnect cursor is built from (#172: framesCarryTheirEventId,
 *    replayedOlderFramesStillCarryTheirOwnId). */
class SseParserTest {

    // ---- AC1: fixture output is independent of chunk sizes ------------------

    @Test
    fun fixtureFramesAreIndependentOfChunking() {
        // The contract-documented event order of each original fixture.
        val expected = mapOf(
            "wire/generated.sse" to listOf("accepted", "preview", "complete"),
            "wire/stored.sse" to listOf("accepted", "complete"),
            "wire/error.sse" to listOf("accepted", "lookup_error"),
        )

        for ((path, names) in expected) {
            val bytes = FixtureLoader.bytes(path)

            val whole = SseParser().feed(bytes)
            assertEquals("$path whole feed", names, whole.map { it.event })

            val byByte = ArrayList<SseFrame>()
            val byteParser = SseParser()
            for (byte in bytes) byByte.addAll(byteParser.feed(byteArrayOf(byte)))
            byteParser.finish()
            assertEquals("$path byte-by-byte feed", whole, byByte)

            // Seeded chunkings, including chunk size 1 (the same as
            // byte-by-byte) and chunks far larger than one frame, all
            // produce the identical frame list.
            for (seed in listOf(1L, 42L, 0xC0FFDEL)) {
                val chunked = feedInRandomChunks(bytes, seed)
                assertEquals("$path seeded chunking (seed $seed)", whole, chunked)
            }

            // Every frame's payload decodes through the frame-to-event
            // boundary that callers use (integration with WireJson).
            for (frame in whole) {
                val event = frame.decodeEvent()
                assertTrue(
                    "$path frame ${frame.event} must decode as a contract event",
                    event != null,
                )
            }
        }
    }

    @Test
    fun multibyteCharactersSplitAcrossFeedsStayIntact() {
        // generated.sse carries Cyrillic and German umlaut text in its data
        // lines; feeding it one byte at a time splits every multibyte
        // sequence, and the decoded payloads must survive byte for byte.
        val bytes = FixtureLoader.bytes("wire/generated.sse")
        val parser = SseParser()
        val frames = ArrayList<SseFrame>()
        for (byte in bytes) frames.addAll(parser.feed(byteArrayOf(byte)))
        parser.finish()

        assertEquals(listOf("accepted", "preview", "complete"), frames.map { it.event })

        val preview = requireNotNull(frames[1].decodeEvent())
        val complete = requireNotNull(frames[2].decodeEvent())
        val fake = WireJson.decodeContent(FixtureLoader.text("fake/make-mountain.json"))

        // The preview mirrors the fake fixture's first German variant,
        // umlauts included.
        val previewEvent = (preview as dev.phrasematch.android.contract.LookupEvent.Preview).preview
        assertEquals(fake.targets[0].variants[0].phrase, previewEvent.variant.phrase)
        assertEquals(fake.meaning, previewEvent.meaning)

        // The complete card's source phrase is the Cyrillic lookup key.
        val completeEvent = (complete as dev.phrasematch.android.contract.LookupEvent.Complete).result
        assertEquals(fake.source.phrase, completeEvent.card.content.source.phrase)
        assertEquals(fake, completeEvent.card.content)
    }

    @Test
    fun framesDispatchMidStreamWhileTheStreamIsStillOpen() {
        // Feeding generated.sse byte by byte, the first two frames (accepted,
        // preview) are dispatched while the complete event's bytes are still
        // unfed: framing does not wait for EOF.
        val bytes = FixtureLoader.bytes("wire/generated.sse")
        val parser = SseParser()
        val frames = ArrayList<SseFrame>()
        var fed = 0
        for (byte in bytes) {
            frames.addAll(parser.feed(byteArrayOf(byte)))
            fed++
            if (frames.size >= 2) break
        }
        assertEquals(2, frames.size)
        assertEquals(listOf("accepted", "preview"), frames.map { it.event })
        assertTrue(
            "the complete frame's bytes must still be unfed when preview dispatches",
            fed < bytes.size,
        )
    }

    // ---- AC2: incomplete final frames are never dispatched ------------------

    @Test
    fun frameDispatchesOnlyOnItsBlankLine() {
        val parser = SseParser()
        // A frame without its blank line dispatches nothing ...
        val partial = parser.feed(
            "event: accepted\ndata: {\"requestId\":\"a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27\"}\n\n"
                .toByteArray(Charsets.UTF_8),
        )
        assertEquals(1, partial.size)

        // The same frame cut before the blank line stays pending.
        val cut = SseParser()
        val full = "event: accepted\ndata: {\"requestId\":\"a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27\"}\n\n"
            .toByteArray(Charsets.UTF_8)
        val beforeBlank = cut.feed(full.copyOf(full.size - 1))
        assertTrue("no frame may dispatch before the blank line", beforeBlank.isEmpty())
        val blank = cut.feed(byteArrayOf(full[full.size - 1]))
        assertEquals(1, blank.size)
        assertEquals("accepted", blank[0].event)

        // A blank line outside any frame dispatches nothing.
        val stray = SseParser()
        assertTrue(stray.feed("\n\n\n".toByteArray(Charsets.UTF_8)).isEmpty())

        // An empty feed is a no-op.
        assertTrue(stray.feed(ByteArray(0)).isEmpty())
    }

    @Test
    fun incompleteFinalFramesAreNeverDispatched() {
        // A fixture truncated mid-frame: only the frames whose blank lines
        // arrived are dispatched; the partial tail yields nothing, and
        // finish() (EOF) discards it instead of flushing it.
        for (path in listOf("wire/generated.sse", "wire/stored.sse", "wire/error.sse")) {
            val bytes = FixtureLoader.bytes(path)
            // Every fixture starts accepted, so the first blank line
            // terminates exactly one frame. Cut five bytes past it — inside
            // the second frame's "event:" field: the first frame's blank
            // line has arrived, the second frame's has not.
            val text = String(bytes, Charsets.UTF_8)
            val cutAt = text.indexOf("\n\n") + 5
            val parser = SseParser()
            val frames = parser.feed(bytes.copyOf(cutAt))
            assertEquals("$path truncated frames", listOf("accepted"), frames.map { it.event })
            parser.finish() // EOF discards the partial frame; nothing more arrives.
        }

        // A trailing frame missing its blank line is discarded, not flushed:
        // after finish() the pending bytes are gone for good.
        val parser = SseParser()
        val dispatched = parser.feed("event: complete\ndata: {}\n".toByteArray(Charsets.UTF_8))
        assertTrue(dispatched.isEmpty())
        parser.finish()
        // Feeding after EOF starts clean again — the discarded frame is not
        // replayed.
        val afterEof = parser.feed(
            "event: accepted\ndata: {\"requestId\":\"a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27\"}\n\n"
                .toByteArray(Charsets.UTF_8),
        )
        assertEquals(listOf("accepted"), afterEof.map { it.event })

        // A lone CR at the end of the stream (a CRLF split whose LF never
        // arrived) stays pending and is discarded by EOF.
        val crParser = SseParser()
        val crFrames = crParser.feed("event: accepted\r".toByteArray(Charsets.UTF_8))
        assertTrue(crFrames.isEmpty())
        crParser.finish()
        val replay = crParser.feed("event: accepted\r\n\r\n".toByteArray(Charsets.UTF_8))
        assertEquals(1, replay.size)
    }

    // ---- framing rules ------------------------------------------------------

    @Test
    fun crlfStreamProducesTheSameFramesAsLf() {
        for (path in listOf("wire/generated.sse", "wire/stored.sse", "wire/error.sse")) {
            val text = FixtureLoader.text(path)
            assertTrue("$path must be LF-only", !text.contains('\r'))
            val crlfBytes = text.replace("\n", "\r\n").toByteArray(Charsets.UTF_8)

            val lfFrames = SseParser().feed(FixtureLoader.bytes(path))
            val crlfFrames = ArrayList<SseFrame>()
            val parser = SseParser()
            for (byte in crlfBytes) crlfFrames.addAll(parser.feed(byteArrayOf(byte)))
            parser.finish()

            assertEquals("$path CRLF byte-by-byte", lfFrames, crlfFrames)
            assertEquals("$path CRLF whole feed", lfFrames, SseParser().feed(crlfBytes))
            assertEquals("$path CRLF seeded chunking", lfFrames, feedInRandomChunks(crlfBytes, 7L))
        }
    }

    @Test
    fun crlfDelimiterSplitAcrossFeedsParsesTheFrameExactlyOnce() {
        val frame =
            "event: accepted\r\ndata: {\"requestId\":\"b7d3f2c8-5a91-4e6b-9c74-1f8d2a3b6e05\"}\r\n\r\n"
                .toByteArray(Charsets.UTF_8)
        val parser = SseParser()
        // Feed everything up to and including the first CR of the final CRLF
        // blank line: the frame is only dispatched on the blank line, so the
        // trailing CR stays pending and nothing dispatches yet.
        val first = parser.feed(frame.copyOf(frame.size - 1))
        assertTrue(first.isEmpty())
        // The trailing LF completes the CRLF; the frame dispatches exactly
        // once, with no duplication or loss.
        val second = parser.feed(frame.copyOfRange(frame.size - 1, frame.size))
        assertEquals(1, second.size)
        assertEquals("accepted", second[0].event)
        assertEquals(
            "{\"requestId\":\"b7d3f2c8-5a91-4e6b-9c74-1f8d2a3b6e05\"}",
            second[0].data,
        )
    }

    @Test
    fun commentsAreIgnoredAnywhere() {
        val stream = buildString {
            append(": a leading comment\n")
            append("event: accepted\n")
            append("data: {\"requestId\":\"c9a5e1f4-2b78-4c39-a6d1-8e5b0f2c7a94\"}\n")
            append("\n")
            append(": an inline comment between events\n")
            append(":another:comment:shape\n")
            append("id: 5\n") // this frame's own id, carried to SseFrame.id
            append("event: complete\n")
            append("data: {}\n")
            append("\n")
        }.toByteArray(Charsets.UTF_8)

        val whole = SseParser().feed(stream)
        assertEquals(listOf("accepted", "complete"), whole.map { it.event })

        // Byte by byte, comments must not shift any dispatch.
        val parser = SseParser()
        val byByte = ArrayList<SseFrame>()
        for (byte in stream) byByte.addAll(parser.feed(byteArrayOf(byte)))
        parser.finish()
        assertEquals(whole, byByte)
    }

    @Test
    fun exactlyOneOptionalFieldSpaceIsStrippedAndUnknownFieldsSkipped() {
        val stream = buildString {
            // "data:" without a space, "data: " with exactly one space, and
            // "data:  " with two spaces: exactly one leading space is
            // stripped, the second is part of the value.
            append("event:accepted\n")
            append("data:{\"a\":1}\n")
            append("\n")
            append("event: accepted\n")
            append("data: {\"a\":1}\n")
            append("\n")
            append("event: accepted\n")
            append("data:  {\"a\":1}\n")
            append("\n")
            // A frame carrying only a colon-less "data" field: the field has
            // an empty value, and a frame with no event: line takes the SSE
            // default event name "message".
            append("data\n")
            append("\n")
            // retry and unknown fields are skipped without disturbing the
            // frame.
            append("event: complete\n")
            append("retry: 1000\n")
            append("custom: ignored\n")
            append("data: {\"b\":2}\n")
            append("\n")
        }.toByteArray(Charsets.UTF_8)

        val frames = SseParser().feed(stream)
        assertEquals(
            listOf("accepted", "accepted", "accepted", "message", "complete"),
            frames.map { it.event },
        )
        assertEquals("{\"a\":1}", frames[0].data) // no space to strip
        assertEquals("{\"a\":1}", frames[1].data) // one space stripped
        assertEquals(" {\"a\":1}", frames[2].data) // only one space stripped
        assertEquals("", frames[3].data) // colon-less data field: empty value
        assertEquals("{\"b\":2}", frames[4].data) // retry/custom skipped
    }

    @Test
    fun multipleDataLinesJoinWithNewline() {
        val stream = buildString {
            append("event: preview\n")
            append("data: {\"meaning\":\n")
            append("data: \"m\"}\n")
            append("\n")
        }.toByteArray(Charsets.UTF_8)

        val frames = SseParser().feed(stream)
        assertEquals(1, frames.size)
        assertEquals("preview", frames[0].event)
        assertEquals("{\"meaning\":\n\"m\"}", frames[0].data)
    }

    // ---- the id line: one frame's cursor, and that frame's only ---------------

    @Test
    fun framesCarryTheirEventId() {
        // AC1: the durable-job fixtures number every frame, the request-tied
        // fixtures carry no ids at all, and a frame with no `id:` line is null
        // whatever an earlier frame carried.
        val jobIds = mapOf(
            "mvp/job-generated.sse" to listOf("1", "2", "3", "4", "5", "6", "7"),
            "mvp/job-stored.sse" to listOf("1", "2", "3"),
            "mvp/job-error.sse" to listOf("1", "2", "3"),
        )
        for ((path, ids) in jobIds) {
            assertEquals(
                "$path frame ids",
                ids,
                SseParser().feed(FixtureLoader.bytes(path)).map { it.id },
            )
        }
        assertEquals(
            "the request-tied wire fixtures carry no ids",
            listOf<String?>(null, null, null),
            SseParser().feed(FixtureLoader.bytes("wire/generated.sse")).map { it.id },
        )

        // The shapes around the id line: the contract's own field order, an id
        // with no field space, a frame with no id line after one that has it, an
        // id line whose value is empty, an id line arriving after the data line,
        // and CRLF endings.
        val accepted =
            "event: accepted\ndata: {\"jobId\":\"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4\"}"
        val stream = buildString {
            append("id: 1\n").append(accepted).append("\n\n")
            append("id:2\n").append(accepted).append("\n\n")
            append(": a comment between frames\n")
            append(accepted).append("\n\n")
            append("id:\n").append("event: heartbeat\ndata: {\"seconds\":1}\n\n")
            append(accepted).append("\n\n")
            append("data: {\"a\":1}\r\nid: 7\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)

        val frames = SseParser().feed(stream)
        assertEquals(
            "an id line never splits or merges a frame",
            listOf("accepted", "accepted", "accepted", "heartbeat", "accepted", "message"),
            frames.map { it.event },
        )
        assertEquals(
            "each frame carries its own id verbatim, and null when it carried none",
            listOf<String?>("1", "2", null, "", null, "7"),
            frames.map { it.id },
        )

        // Feeding one byte at a time — every id line split into single bytes —
        // dispatches the identical frames with the identical ids.
        val byByte = ArrayList<SseFrame>()
        val parser = SseParser()
        for (byte in stream) byByte.addAll(parser.feed(byteArrayOf(byte)))
        parser.finish()
        assertEquals("byte-by-byte ids", frames, byByte)

        // EOF discards a frame whose blank line never arrived, its id with it:
        // what dispatches afterwards carries no cursor from before the cut.
        val cut = SseParser()
        assertTrue(cut.feed("id: 9\n$accepted\n".toByteArray(Charsets.UTF_8)).isEmpty())
        cut.finish()
        val afterEof = cut.feed("$accepted\n\n".toByteArray(Charsets.UTF_8))
        assertEquals(1, afterEof.size)
        assertNull("EOF discards an unfinished frame's id with the frame", afterEof[0].id)
    }

    @Test
    fun replayedOlderFramesStillCarryTheirOwnId() {
        // The resume rule compares ids, so every frame the client is handed
        // needs its own — including the ones a backend replays with numbers it
        // already sent. The same transcript twice: the second copy arrives with
        // the same numbers, each frame still dispatches once with its own id,
        // and a replayed `accepted` still decodes through the caller's own
        // boundary. Whether it is a replay stays the caller's comparison, not
        // the parser's.
        val text = FixtureLoader.text("mvp/job-generated.sse")
        val events = listOf("accepted", "progress", "preview", "progress", "progress", "progress", "complete")
        val ids = listOf("1", "2", "3", "4", "5", "6", "7")

        val frames = SseParser().feed((text + text).toByteArray(Charsets.UTF_8))
        assertEquals("the replayed transcript dispatches frame for frame", events + events, frames.map { it.event })
        assertEquals("and keeps every frame's number", ids + ids, frames.map { it.id })
        assertNotNull("a replayed accepted still decodes", frames[7].decodeEvent())
        assertNotNull("and so does the replayed terminal frame", frames[13].decodeEvent())
    }

    @Test
    fun missingDataLineDispatchesEmptyDataThatStrictDecodingRejects() {
        // An event frame whose data: line never arrived dispatches on its
        // blank line with an empty data value (the SSE join of zero lines),
        // and the frame-to-event decoding boundary then rejects the empty
        // payload as a protocol failure, preserving the wire cause.
        val parser = SseParser()
        val frames = parser.feed("event: accepted\n\n".toByteArray(Charsets.UTF_8))
        assertEquals(1, frames.size)
        assertEquals("accepted", frames[0].event)
        assertEquals("", frames[0].data)

        try {
            frames[0].decodeEvent()
            fail("an empty data payload must fail strict decoding")
        } catch (expected: SseProtocolException) {
            // The contract requires exactly one JSON object as data; the
            // SerializationException from the wire stays the cause.
            assertTrue(
                "the serialization failure must be preserved as the cause",
                expected.cause is SerializationException,
            )
        }

        // A data: line with an empty value is the same empty string.
        val empty = SseParser().feed("event: accepted\ndata:\n\n".toByteArray(Charsets.UTF_8))
        assertEquals("", empty[0].data)

        // A known terminal event whose payload shape changed fails the same
        // way: a protocol exception at the decoding boundary, never a raw
        // serialization error escaping to consumers.
        val brokenTerminal = SseParser().feed(
            "event: complete\ndata: {\"card\": not-json}\n\n".toByteArray(Charsets.UTF_8),
        )
        assertEquals(1, brokenTerminal.size)
        assertEquals("complete", brokenTerminal[0].event)
        try {
            brokenTerminal[0].decodeEvent()
            fail("a malformed known terminal payload must fail strict decoding")
        } catch (expected: SseProtocolException) {
            assertTrue(
                "the serialization failure must be preserved as the cause",
                expected.cause is SerializationException,
            )
        }
    }

    @Test
    fun malformedUtf8SplitAcrossFeedsFailsAsProtocolException() {
        // A proxy that mistakenly transcoded the stream can deliver a
        // complete data line whose otherwise valid JSON carries a Latin-1
        // "é" (byte 0xE9) — invalid UTF-8 on its own. The bad byte is
        // split across feeds: the line is decoded only once its LF has
        // arrived, so the failure surfaces from the feed that completes
        // the line, as a protocol exception — not a silently repaired
        // U+FFFD inside the lookup content.
        val frame = ("event: accepted\ndata: {\"phrase\":\"café\"}\n\n")
            .toByteArray(Charsets.ISO_8859_1)
        val badByte = frame.indexOf(0xE9.toByte())
        assertTrue("the fixture must carry the invalid byte", badByte >= 0)

        val parser = SseParser()
        // First feed ends inside the invalid byte, before any LF: nothing
        // is decoded yet and nothing dispatches.
        val first = parser.feed(frame.copyOfRange(0, badByte + 1))
        assertTrue("a line decodes only once its LF arrives", first.isEmpty())

        // The second feed completes the data line; the strict decoder
        // rejects the malformed UTF-8 at the line boundary.
        try {
            parser.feed(frame.copyOfRange(badByte + 1, frame.size))
            fail("malformed UTF-8 in a complete line must fail as a protocol exception")
        } catch (expected: SseProtocolException) {
            assertTrue(
                "the decoder failure must be preserved as the cause",
                expected.cause is CharacterCodingException,
            )
        }
    }

    // ---- helpers -------------------------------------------------------------

    private fun feedInRandomChunks(bytes: ByteArray, seed: Long): List<SseFrame> {
        val random = Random(seed)
        val parser = SseParser()
        val frames = ArrayList<SseFrame>()
        var offset = 0
        while (offset < bytes.size) {
            val chunkSize = 1 + random.nextInt(700)
            val end = minOf(offset + chunkSize, bytes.size)
            frames.addAll(parser.feed(bytes.copyOfRange(offset, end)))
            offset = end
        }
        parser.finish()
        return frames
    }
}