import Foundation
import PhraseMatchCore
import Testing

/// Resolve a shared wire fixture by name from `contract/fixtures/wire/`.
///
/// `#filePath` is `<repo>/macos/Tests/PhraseMatchCoreTests/<this file>`;
/// stripping four path components reaches the repository root.
private func wireFixtureURL(_ name: String) -> URL {
    var dir = (#filePath as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    return URL(fileURLWithPath: dir)
        .appendingPathComponent("contract/fixtures/wire")
        .appendingPathComponent(name)
}

private func fakeFixtureData() throws -> Data {
    var dir = (#filePath as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    return try Data(contentsOf: URL(fileURLWithPath: dir)
        .appendingPathComponent("contract/fixtures/fake/make-mountain.json"))
}

/// Resolve a shared durable-job fixture by name from
/// `contract/fixtures/mvp/` (ticket #283, added by #356).
private func jobFixtureData(_ name: String) throws -> Data {
    var dir = (#filePath as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    dir = (dir as NSString).deletingLastPathComponent
    return try Data(contentsOf: URL(fileURLWithPath: dir)
        .appendingPathComponent("contract/fixtures/mvp")
        .appendingPathComponent(name))
}

/// Feed every byte of `data` to `parser` one at a time, collecting frames.
/// Stops early as soon as `stopWhen` reports the collected-frame count, so a
/// test can prove a frame was parsed while later bytes were still unfed.
private func feedByteByByte(
    _ data: [UInt8],
    to parser: inout SSEParser,
    stopWhen: ((Int) -> Bool)? = nil
) -> [SSEFrame] {
    var frames: [SSEFrame] = []
    for byte in data {
        frames.append(contentsOf: parser.feed([byte]))
        if let stopWhen, stopWhen(frames.count) { break }
    }
    return frames
}

@Suite struct SSEParserTests {
    /// The generated fixture, fed one byte at a time, must yield
    /// `accepted -> preview -> complete`, with the multibyte Russian and
    /// German text intact, and the preview parsed before the stream closes.
    @Test func generatedFixtureByteByByte() throws {
        let data = try Data(contentsOf: wireFixtureURL("generated.sse"))
        var parser = SSEParser()
        var frames: [SSEFrame] = []

        // Feed until the preview frame has been parsed; the complete event's
        // bytes are still unfed, so the stream is demonstrably open.
        frames = feedByteByByte(Array(data), to: &parser) { $0 >= 2 }
        #expect(frames.count == 2)
        // Only the first two frames of the fixture have been fed; the rest of
        // the stream is still to come.
        #expect(parser.isIdle)
        let accepted = try ServerEvent(frame: frames[0])
        let preview = try ServerEvent(frame: frames[1])
        if case .accepted(let a) = accepted {
            #expect(a.requestId == UUID(uuidString: "a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"))
        } else {
            Issue.record("expected accepted, got \(accepted)")
        }
        if case .preview(let p) = preview {
            #expect(p.language == "de")
            #expect(p.variant.phrase == "aus einer Mücke einen Elefanten machen")
            #expect(p.variant.example.contains("Mücke"))
        } else {
            Issue.record("expected preview, got \(preview)")
        }
        #expect(!preview.isTerminal)

        // Re-feed the whole fixture into a fresh parser and confirm the full
        // ordered sequence ending in the terminal complete event.
        var whole = SSEParser()
        let all = feedByteByByte(Array(data), to: &whole)
        #expect(all.count == 3)
        let complete = try ServerEvent(frame: all[2])
        if case .complete(let c) = complete {
            #expect(c.servedFrom == .generated)
            #expect(c.card.revision == 1)
            #expect(c.card.provenance.origin == .generated)
            #expect(c.card.content.source.phrase == "делать из мухи слона")
            #expect(c.card.content.targets.count == 2)
            #expect(c.card.content.targets[0].language == "de")
            #expect(c.card.content.targets[1].language == "en")
        } else {
            Issue.record("expected complete, got \(complete)")
        }
        #expect(complete.isTerminal)
    }

    /// The complete card's content must equal the shared fake fixture
    /// byte-for-byte after decoding (seed-provenance shape check happens in
    /// the client tests; here we confirm the SSE payload matches the fixture).
    @Test func completeCardMatchesFakeFixture() throws {
        let data = try Data(contentsOf: wireFixtureURL("generated.sse"))
        var parser = SSEParser()
        let frames = feedByteByByte(Array(data), to: &parser)
        let completeFrame = frames.first { $0.event == "complete" }
        let frame = try #require(completeFrame)
        guard case .complete(let c) = try ServerEvent(frame: frame) else {
            Issue.record("expected complete"); return
        }
        let expected = try JSONDecoder().decode(CardContent.self, from: fakeFixtureData())
        #expect(c.card.content == expected)
    }

    /// The stored fixture, fed one byte at a time, yields
    /// `accepted -> complete` with no preview, and the stored card decodes.
    @Test func storedFixtureByteByByte() throws {
        let data = try Data(contentsOf: wireFixtureURL("stored.sse"))
        var parser = SSEParser()
        let frames = feedByteByByte(Array(data), to: &parser)
        #expect(frames.count == 2)
        #expect(frames[0].event == "accepted")
        #expect(frames[1].event == "complete")
        guard case .complete(let c) = try ServerEvent(frame: frames[1]) else {
            Issue.record("expected complete"); return
        }
        #expect(c.servedFrom == .stored)
        #expect(c.card.revision == 1)
        #expect(c.card.provenance.origin == .generated)
    }

    /// The error fixture yields `accepted -> lookup_error` with the typed,
    /// non-retryable `unsupported_phrase` code.
    @Test func errorFixtureByteByByte() throws {
        let data = try Data(contentsOf: wireFixtureURL("error.sse"))
        var parser = SSEParser()
        let frames = feedByteByByte(Array(data), to: &parser)
        #expect(frames.count == 2)
        guard case .lookupError(let e) = try ServerEvent(frame: frames[1]) else {
            Issue.record("expected lookup_error"); return
        }
        #expect(e.code == "unsupported_phrase")
        #expect(e.retryable == false)
    }

    /// A CRLF delimiter split across two feeds (a trailing CR with no LF)
    /// must parse the frame exactly once, with no duplication or loss.
    @Test func splitCRLFDelimiterAcrossFeeds() throws {
        let frame = "event: accepted\r\ndata: {\"requestId\":\"b7d3f2c8-5a91-4e6b-9c74-1f8d2a3b6e05\"}\r\n\r\n"
        let bytes = Array(frame.utf8)
        var parser = SSEParser()
        // Feed everything up to and including the first CR of the final CRLF
        // blank line, then the trailing LF separately.
        let splitIndex = bytes.count - 1
        var collected: [SSEFrame] = []
        collected.append(contentsOf: parser.feed(Array(bytes[..<splitIndex])))
        // The frame is only dispatched on the blank line; the CR is pending.
        #expect(collected.isEmpty)
        collected.append(contentsOf: parser.feed(Array(bytes[splitIndex...])))
        #expect(collected.count == 1)
        #expect(collected[0].event == "accepted")
    }

    /// Comments (`:` lines) are ignored anywhere and unknown event names are
    /// preserved as `.unknown` for forward compatibility.
    @Test func commentsAndUnknownEvents() throws {
        let stream = """
        : a leading comment
        event: accepted
        data: {"requestId":"c9a5e1f4-2b78-4c39-a6d1-8e5b0f2c7a94"}

        : an inline comment between events
        event: future_widget
        data: {"who":"knows"}

        event: complete
        data: {"card":{"id":"3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45","revision":1,"updatedAt":"2026-12-11T10:05:00Z","provenance":{"origin":"seed"},"content":{"source":{"phrase":"x","language":"ru"},"meaning":"m","targets":[{"language":"de","variants":[{"phrase":"p","register":"r","closenessNote":"c","example":"e"}],"warnings":[]},{"language":"en","variants":[{"phrase":"p","register":"r","closenessNote":"c","example":"e"}],"warnings":[]}],"usageNotes":[],"origin":{"status":"unknown","note":"n"}}},"servedFrom":"stored"}
        """
        // A multiline literal drops its final newline; every frame needs the
        // blank line that terminates it.
        let streamBytes = Array((stream + "\n\n").utf8)
        var parser = SSEParser()
        let frames = feedByteByByte(streamBytes, to: &parser)
        // Comments produce no frames; three real frames do.
        #expect(frames.count == 3)
        #expect(frames.map(\.event) == ["accepted", "future_widget", "complete"])

        let unknown = try ServerEvent(frame: frames[1])
        if case .unknown(let name) = unknown {
            #expect(name == "future_widget")
        } else {
            Issue.record("expected unknown, got \(unknown)")
        }
        #expect(!unknown.isTerminal)

        // The whole-second timestamp (no fractional part) still decodes.
        guard case .complete(let c) = try ServerEvent(frame: frames[2]) else {
            Issue.record("expected complete"); return
        }
        #expect(c.card.provenance.origin == .seed)
        #expect(c.card.updatedAt.timeIntervalSince1970 > 0)
    }

    /// AC5 (ticket #283): `accepted` decodes from either `jobId` — the
    /// durable job contract's spelling — or `requestId`, the request-stream
    /// contract's, into the single `AcceptedEvent.requestId`, and is
    /// rejected when both or neither member is present.
    @Test func acceptedDecodesJobIdOrRequestId() throws {
        let jobID = "0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"
        let requestID = "a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"

        // From `jobId`.
        let fromJobID = try ServerEvent(
            frame: SSEFrame(event: "accepted", data: "{\"jobId\":\"\(jobID)\"}"))
        guard case .accepted(let fromJob) = fromJobID else {
            Issue.record("expected accepted, got \(fromJobID)")
            return
        }
        #expect(fromJob.requestId == UUID(uuidString: jobID))

        // From `requestId`.
        let fromRequestID = try ServerEvent(
            frame: SSEFrame(event: "accepted", data: "{\"requestId\":\"\(requestID)\"}"))
        guard case .accepted(let fromRequest) = fromRequestID else {
            Issue.record("expected accepted, got \(fromRequestID)")
            return
        }
        #expect(fromRequest.requestId == UUID(uuidString: requestID))

        // Both members: rejected rather than guessed between.
        #expect(throws: ServerEventError.self) {
            _ = try ServerEvent(
                frame: SSEFrame(event: "accepted",
                                data: "{\"jobId\":\"\(jobID)\",\"requestId\":\"\(requestID)\"}"))
        }
        // A UUID paired with an explicit null in the other field: the null
        // member is present, so the frame still carries both members and is
        // rejected, in each field position.
        #expect(throws: ServerEventError.self) {
            _ = try ServerEvent(
                frame: SSEFrame(event: "accepted",
                                data: "{\"jobId\":\"\(jobID)\",\"requestId\":null}"))
        }
        #expect(throws: ServerEventError.self) {
            _ = try ServerEvent(
                frame: SSEFrame(event: "accepted",
                                data: "{\"requestId\":\"\(requestID)\",\"jobId\":null}"))
        }
        // Neither member: rejected.
        #expect(throws: ServerEventError.self) {
            _ = try ServerEvent(frame: SSEFrame(event: "accepted", data: "{}"))
        }
    }

    /// The durable job fixture (`contract/fixtures/mvp/job-generated.sse`,
    /// ticket #283) parses as its documented event order — accepted,
    /// progress frames, preview, progress frames, terminal complete — with
    /// the `id:` lines ignored by the parser and the `progress` events
    /// carried as unknown for the client to skip. The accepted frame's
    /// `jobId` equals the shared `job-submit.json` document's.
    @Test func jobGeneratedFixtureCarriesIdsAndProgress() throws {
        let data = try jobFixtureData("job-generated.sse")
        var parser = SSEParser()
        let frames = feedByteByByte(Array(data), to: &parser)
        // The header comment lines produce no frames; the seven real
        // frames do — the `id:` lines ride along inside them without
        // becoming fields.
        #expect(frames.count == 7)
        #expect(frames.map(\.event) == [
            "accepted", "progress", "preview",
            "progress", "progress", "progress", "complete",
        ])

        struct Submit: Decodable { let jobId: UUID }
        let submit = try JSONDecoder().decode(Submit.self, from: jobFixtureData("job-submit.json"))
        guard case .accepted(let accepted) = try ServerEvent(frame: frames[0]) else {
            Issue.record("expected accepted"); return
        }
        #expect(accepted.requestId == submit.jobId)

        // The progress frames are unknown events, which the client skips.
        for index in [1, 3, 4, 5] {
            guard case .unknown(let name) = try ServerEvent(frame: frames[index]) else {
                Issue.record("expected unknown at \(index), got \(frames[index])")
                return
            }
            #expect(name == "progress")
        }

        // The terminal complete frame decodes.
        let terminal = try ServerEvent(frame: frames[6])
        #expect(terminal.isTerminal)
        guard case .complete(let complete) = terminal else {
            Issue.record("expected complete"); return
        }
        #expect(complete.servedFrom == .generated)
    }

    /// A multibyte character split across two feeds must reassemble: the
    /// Cyrillic "делать" spans several bytes and is cut mid-character here.
    @Test func multibyteCharacterSplitAcrossFeeds() throws {
        let phrase = "делать из мухи слона"
        let frame = "event: preview\ndata: {\"meaning\":\"m\",\"language\":\"de\",\"variant\":{\"phrase\":\"\(phrase)\",\"register\":\"r\",\"closenessNote\":\"c\",\"example\":\"e\"}}\n\n"
        let bytes = Array(frame.utf8)
        var parser = SSEParser()
        // Feed one byte at a time to split every multibyte sequence.
        var frames: [SSEFrame] = []
        for b in bytes { frames.append(contentsOf: parser.feed([b])) }
        #expect(frames.count == 1)
        guard case .preview(let p) = try ServerEvent(frame: frames[0]) else {
            Issue.record("expected preview"); return
        }
        #expect(p.variant.phrase == phrase)
    }

    /// `finish()` (EOF) discards a pending frame per the SSE framing
    /// algorithm: a frame is dispatched only on the blank line that
    /// terminates it, so an unterminated trailing frame is not flushed.
    @Test func eofDiscardsPendingFrame() throws {
        var parser = SSEParser()
        // A complete frame terminated by its blank line.
        let complete = parser.feed(Array("event: accepted\ndata: {}\n\n".utf8))
        #expect(complete.count == 1)
        // Nothing pending after the blank line.
        #expect(!parser.hasPendingFrame)
        parser.finish()
        #expect(parser.isIdle)

        // A frame cut off before its blank line stays pending — then EOF
        // discards it instead of delivering it.
        var parser2 = SSEParser()
        let partial = parser2.feed(Array("event: complete\ndata: {}\n".utf8))
        #expect(partial.isEmpty)
        #expect(parser2.hasPendingFrame)
        parser2.finish()
        #expect(!parser2.hasPendingFrame)
        #expect(parser2.isIdle)

        // Feeding after EOF starts clean again.
        let afterEOF = parser2.feed(Array("event: accepted\ndata: {\"requestId\":\"a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27\"}\n\n".utf8))
        #expect(afterEOF.count == 1)
        #expect(afterEOF[0].event == "accepted")
    }
}