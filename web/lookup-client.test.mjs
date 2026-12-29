// Tests for web/lookup-client.mjs (T-021). Runs offline on Node 24:
//   node --test web/lookup-client.test.mjs
//
// The shared wire fixtures from contract/fixtures drive the client through a
// controlled ReadableStream and an injected fetchImpl. The tests cover the
// acceptance criteria: useful preview delivered while the fake response is
// still open (split Cyrillic bytes, a character split inside the preview
// frame itself, and split CRLF boundaries), stored hits skipping preview, and
// distinct typed handling for HTTP errors, terminal stream errors, EOF before
// terminal, abort and timeout — with at most one POST per lookup and the
// reader released on every exit. Review round 2 adds regressions for HTTP
// error body cleanup (locked after a normal rejection, open and uncancelled
// after a timeout, late-arriving bodies) and for malformed terminal payloads
// (a card {} and a lookup_error {} must reject before onEvent). Review
// round 3 adds regressions for the full card envelope: a non-UUID id, an
// invalid updatedAt, generated provenance without its provider fields, and
// empty or renderer-incomplete content must all reject before onEvent,
// while the servedFrom cases carry a valid card so each isolates its field.
// Round 4 adds: contract text bounds counted in Unicode code points (a valid
// 400-code-point meaning with supplementary characters), calendar validity
// for years 0000-0099 (0096-02-29 is a real leap day), the closed object
// shapes of the shared schemas (a seed card with an extra provider field
// must reject), and the empty-"data:" frame regression that must reject with
// ProtocolLookupError instead of vanishing behind a later complete.
// Round 5 adds: every contract event envelope (accepted, preview, complete,
// lookup_error) is validated against the schemas the contract tests compile
// — a complete with an extra field, a lookup_error with an empty message or
// the HTTP-only code invalid_request, an accepted requestId that is not a
// UUID and a malformed preview all reject before onEvent — and a
// blank-line-terminated terminal frame that omits its data: field rejects
// with ProtocolLookupError instead of letting a later complete resolve.
// Round 6 adds: events literally named constructor, toString or
// __proto__ are delivered as unknown events (the event-schema lookup is
// own-property only) and the lookup still reaches the stored fixture's
// complete frame.
// Round 7 adds: a successful response must be the contract's own 200 +
// text/event-stream (parameters and letter case free) or it rejects as a
// protocol error with the body cancelled and no callback — `201 text/plain`
// used to resolve the stored fixture; the known-event sequence is checked
// before onEvent, so a complete with no accepted, an event before accepted, a
// second accepted, a second preview and a stored complete after a preview all
// reject while unknown names still travel anywhere; and the deadline is
// rechecked on an injected monotonic clock after the fetch, after each body
// read and before each frame, because a timer callback cannot run while
// onEvent holds the loop (mocked and never ticked in that regression, so only
// the check can answer it). The empty-200 case is now an empty *event stream*:
// a 200 with no media type is the protocol error above. Round 8 adds: the
// deadline recheck also answers on the paths where the fetch or a body read
// rejects — a POST, a 200 stream read or a 503 error-body read that fails
// after the budget was spent rejects as a timeout rather than as transport or
// HTTP (the within-budget cases above keep their types) — and the parser
// reports each frame's event and data field counts, so a terminal frame that
// carries two event lines or splits its parseable payload across two data
// lines rejects as a protocol error instead of resolving the stored fixture.
// Round 9 adds: a frame the parser used to drop — a blank-line-terminated
// lookup_error followed by an empty event line — no longer vanishes behind the
// stored fixture's valid complete, and a one-event one-data frame whose event
// name is explicitly empty rejects as a protocol error instead of being
// delivered under the parser's invented "message" name.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import {
  lookup,
  LookupError,
  HttpLookupError,
  TransportLookupError,
  StreamLookupError,
  InterruptedLookupError,
  AbortLookupError,
  TimeoutLookupError,
  ProtocolLookupError,
  LOOKUP_PATH,
  JOBS_PATH,
  REQUEST_DEADLINE_MS,
} from "./lookup-client.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const fixturesDir = path.resolve(here, "..", "contract", "fixtures");
const encoder = new TextEncoder();
const decoder = new TextDecoder();

const PHRASE = "делать из мухи слона";

const readBytes = (rel) => new Uint8Array(readFileSync(path.join(fixturesDir, rel)));
const readJson = (rel) => JSON.parse(readFileSync(path.join(fixturesDir, rel), "utf8"));
const utf8 = (s) => new Uint8Array(encoder.encode(s));

function toCrlf(bytes) {
  return encoder.encode(decoder.decode(bytes).replaceAll("\n", "\r\n"));
}

function indexOfSequence(haystack, needle, from = 0) {
  for (let i = from; i <= haystack.length - needle.length; i += 1) {
    let hit = true;
    for (let j = 0; j < needle.length; j += 1) {
      if (haystack[i + j] !== needle[j]) {
        hit = false;
        break;
      }
    }
    if (hit) return i;
  }
  return -1;
}

// --- Controlled stream and fetch stub -------------------------------------------

// A ReadableStream the test feeds by hand, so frames can be delivered while
// the response is still open and cancellation can be observed. The cancel
// counter only increments when the client cancels an open stream (after a
// clean close() the source cancel is not invoked).
function controlledStream() {
  const state = { controller: null, cancelCount: 0, done: false };
  const stream = new ReadableStream({
    start(c) {
      state.controller = c;
    },
    cancel() {
      state.cancelCount += 1;
      state.done = true;
    },
  });
  return {
    stream,
    push(bytes) {
      if (state.done) return; // the reader was cancelled or the stream closed
      try {
        state.controller.enqueue(bytes);
      } catch {
        state.done = true;
      }
    },
    close() {
      if (state.done) return;
      state.done = true;
      state.controller.close();
    },
    error(err) {
      if (state.done) return;
      state.done = true;
      state.controller.error(err);
    },
    get cancelCount() {
      return state.cancelCount;
    },
    // Review round 1: the client must release the reader *lock* on every
    // exit, not just cancel the stream. cancel() leaves stream.locked true.
    get locked() {
      return stream.locked;
    },
  };
}

function fetchStub(makeResponse) {
  const calls = [];
  const fetchImpl = async (url, init) => {
    calls.push({ url, init });
    return makeResponse(url, init);
  };
  return { fetchImpl, calls };
}

const sseResponse = (stream) =>
  new Response(stream, { status: 200, headers: { "content-type": "text/event-stream" } });

const yieldToEventLoop = () => new Promise((resolve) => setImmediate(resolve));

// Let the client reach its pending body read after the test pushed bytes.
const settleRead = async () => {
  await yieldToEventLoop();
  await yieldToEventLoop();
};

function recordedEvents() {
  const events = [];
  return {
    events,
    onEvent: (name, data) => events.push([name, data]),
  };
}

function assertTyped(error, type, ExtraCheck) {
  assert.ok(error instanceof LookupError, "every failure is a LookupError");
  assert.equal(error.type, type, `failure type is ${type}`);
  if (ExtraCheck) ExtraCheck(error);
}

// A wire-valid Card envelope (contract/card.schema.json: {id, revision,
// updatedAt, provenance, content} with a UUID id, a valid RFC 3339 UTC
// updatedAt, fully-specified generated provenance and the full fixture
// content). Review round 3 requires the client to reject terminals whose
// card breaks any part of the contract, so the well-formed tests carry the
// full envelope and malformed variants override individual fields.
function cardEnvelope(overrides = {}) {
  return {
    id: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45",
    revision: 1,
    updatedAt: "2026-12-11T10:05:00.412377Z",
    provenance: {
      origin: "generated",
      provider: "fake",
      model: "fake-deterministic",
      promptVersion: "poc-1",
    },
    content: readJson("fake/make-mountain.json"),
    ...overrides,
  };
}

// --- Request shape and the happy generated path ------------------------------------

describe("lookup request and generated.sse", () => {
  it("sends exactly one fixed POST to /api/v1/lookups and resolves with the complete payload", async () => {
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    const bytes = readBytes("wire/generated.sse");
    push(bytes);
    close();
    const result = await done;

    assert.equal(calls.length, 1, "at most one POST per lookup");
    assert.equal(calls[0].url, LOOKUP_PATH);
    assert.equal(calls[0].url, "/api/v1/lookups", "the route is relative");
    assert.equal(calls[0].init.method, "POST");
    assert.equal(calls[0].init.headers["Content-Type"], "application/json");
    assert.equal(calls[0].init.headers.Accept, "text/event-stream");
    assert.equal(
      calls[0].init.redirect,
      "manual",
      "redirect following is disabled so a 307/308 cannot issue a second POST"
    );
    assert.deepEqual(JSON.parse(calls[0].init.body), {
      phrase: PHRASE,
      sourceLanguage: "ru",
      targetLanguages: ["de", "en"],
    });
    assert.deepEqual(JSON.parse(calls[0].init.body), readJson("wire/lookup-request.json"));

    assert.deepEqual(events.map(([name]) => name), ["accepted", "preview", "complete"]);
    assert.equal(result.servedFrom, "generated");
    assert.deepEqual(result.card.content, readJson("fake/make-mountain.json"));
    assert.equal(events[1][1].variant.phrase, "aus einer Mücke einen Elefanten machen");
    assert.equal(ctl.locked, false, "the reader lock is released on completion");
  });

  it("delivers the preview while the response is still open, across split UTF-8 and split CRLF", async () => {
    const crlf = toCrlf(readBytes("wire/generated.sse"));

    // Split inside the blank line that ends the preview frame, between its
    // CR and LF: the frame may only dispatch when the next chunk starts.
    const firstBreak = indexOfSequence(crlf, [0x0d, 0x0a, 0x0d, 0x0a]);
    const secondBreak = indexOfSequence(crlf, [0x0d, 0x0a, 0x0d, 0x0a], firstBreak + 1);
    assert.ok(secondBreak > 0, "the fixture has a second frame terminator");
    const splitCrlf = secondBreak + 3; // chunk ends with ...\r\n\r

    // Split between the two bytes of the Cyrillic "д" in the complete card.
    const splitUtf8 = indexOfSequence(crlf, utf8("д"));
    assert.ok(splitUtf8 > splitCrlf, "the Cyrillic split sits inside the last frame");

    const { stream, push, close } = controlledStream();
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });

    push(crlf.slice(0, splitCrlf));
    push(crlf.slice(splitCrlf, splitUtf8 + 1));
    await settleRead();

    // accepted and preview arrived; the response is still open (never closed).
    assert.deepEqual(events.map(([name]) => name), ["accepted", "preview"]);
    assert.ok(!events[1][1].variant.phrase.includes("\uFFFD"), "preview text is intact");

    push(crlf.slice(splitUtf8 + 1));
    close();
    const result = await done;

    assert.deepEqual(events.map(([name]) => name), ["accepted", "preview", "complete"]);
    assert.equal(result.servedFrom, "generated");
    assert.equal(
      result.card.content.source.phrase,
      PHRASE,
      "the Cyrillic phrase reassembled exactly across the split"
    );
    assert.deepEqual(result.card.content, readJson("fake/make-mountain.json"));
    assert.equal(calls.length, 1, "still exactly one POST");
  });

  it("reassembles a character split inside the preview frame itself", async () => {
    // Review round 2 (nice-to-have): the existing Cyrillic split exercises a
    // later `complete` frame. This splits a two-byte character inside the
    // preview's own data and asserts the full meaning, variant and example
    // arrive before the stream closes.
    const crlf = toCrlf(readBytes("wire/generated.sse"));
    const text = decoder.decode(crlf);
    const [, previewFrame] = text.split("\r\n\r\n");

    // Split between the two bytes of the first "ü" (in the preview's variant
    // phrase): chunk 1 must end with the lone leading byte 0xC3.
    const split = indexOfSequence(crlf, utf8("ü"));
    const firstBreak = indexOfSequence(crlf, [0x0d, 0x0a, 0x0d, 0x0a]);
    const secondBreak = indexOfSequence(crlf, [0x0d, 0x0a, 0x0d, 0x0a], firstBreak + 1);
    assert.ok(split > firstBreak && split < secondBreak, "the split sits inside the preview frame");

    const expectedPreview = JSON.parse(
      previewFrame
        .split("\r\n")
        .find((line) => line.startsWith("data:"))
        .slice("data:".length)
    );

    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(crlf.slice(0, split + 1)); // ends with the leading byte of "ü"
    push(crlf.slice(split + 1, secondBreak + 4)); // completes the preview frame; stream stays open
    await settleRead();

    assert.deepEqual(
      events.map(([name]) => name),
      ["accepted", "preview"],
      "the preview is delivered as soon as its frame completes, while the response is open"
    );
    const preview = events[1][1];
    assert.deepEqual(preview, expectedPreview, "the split character reassembled exactly");
    assert.ok(!JSON.stringify(preview).includes("\uFFFD"), "no replacement characters in the preview");
    assert.equal(preview.variant.phrase, "aus einer Mücke einen Elefanten machen");
    assert.equal(preview.variant.example, "Ständig machen sie aus einer Mücke einen Elefanten.");
    assert.equal(preview.language, "de");

    push(crlf.slice(secondBreak + 4)); // the complete frame follows
    close();
    const result = await done;

    assert.deepEqual(events.map(([name]) => name), ["accepted", "preview", "complete"]);
    assert.equal(result.servedFrom, "generated");
    assert.equal(calls.length, 1, "still exactly one POST");
  });

  it("resolves a stored hit from accepted straight to complete with no preview", async () => {
    const { stream, push, close } = controlledStream();
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(readBytes("wire/stored.sse"));
    close();
    const result = await done;

    assert.deepEqual(events.map(([name]) => name), ["accepted", "complete"], "stored hits skip preview");
    assert.equal(result.servedFrom, "stored");
    assert.deepEqual(result.card.content, readJson("fake/make-mountain.json"));
    assert.equal(calls.length, 1);
  });
});

// --- Typed failure handling ----------------------------------------------------------

describe("lookup failure typing", () => {
  it("rejects a typed HTTP error from the JSON envelope", async () => {
    const envelope = readJson("wire/error.json");
    const { fetchImpl, calls } = fetchStub(
      () => new Response(JSON.stringify(envelope), { status: 400 })
    );

    await assert.rejects(
      lookup(PHRASE, { fetchImpl }),
      (error) => {
        assertTyped(error, "http", (e) => {
          assert.ok(e instanceof HttpLookupError);
          assert.equal(e.status, 400);
          assert.equal(e.code, "invalid_request");
          assert.equal(e.retryable, false);
          assert.equal(e.message, envelope.message);
        });
        return true;
      }
    );
    assert.equal(calls.length, 1, "the failed request is still one POST");
  });

  it("rejects a typed HTTP error even without a parseable envelope body", async () => {
    const { fetchImpl } = fetchStub(() => new Response("upstream exploded", { status: 503 }));
    await assert.rejects(lookup(PHRASE, { fetchImpl }), (error) => {
      assertTyped(error, "http", (e) => {
        assert.equal(e.status, 503);
        assert.equal(e.code, null);
        assert.equal(e.retryable, null);
      });
      return true;
    });
  });

  it("treats a 307/308 redirect as a typed HTTP error without a second POST", async () => {
    // Review round 1: with redirect: "manual" a 307/308 is returned to the
    // client instead of being followed into another POST.
    const { fetchImpl, calls } = fetchStub(
      () => new Response("", { status: 308, headers: { Location: "/api/v1/lookups" } })
    );
    await assert.rejects(lookup(PHRASE, { fetchImpl }), (error) => {
      assertTyped(error, "http", (e) => {
        assert.ok(e instanceof HttpLookupError);
        assert.equal(e.status, 308);
      });
      return true;
    });
    assert.equal(calls.length, 1, "the redirect does not issue a second POST");
    assert.equal(calls[0].init.redirect, "manual");
  });

  it("delivers lookup_error as a typed terminal event and rejects", async () => {
    const { stream, push, close } = controlledStream();
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(readBytes("wire/error.sse"));
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "stream_error", (e) => {
        assert.ok(e instanceof StreamLookupError);
        assert.equal(e.code, "unsupported_phrase");
        assert.equal(e.retryable, false);
        assert.match(e.message, /not in the seed data/);
      });
      return true;
    });

    assert.deepEqual(events.map(([name]) => name), ["accepted", "lookup_error"]);
    assert.equal(events[1][1].code, "unsupported_phrase", "the terminal event was delivered typed");
    assert.equal(calls.length, 1);
  });

  it("rejects an interrupted lookup when the stream ends before a terminal event", async () => {
    const lf = readBytes("wire/generated.sse");
    // Keep only accepted + preview (up to the second blank line), then EOF.
    const firstBreak = indexOfSequence(lf, utf8("\n\n"));
    const secondBreak = indexOfSequence(lf, utf8("\n\n"), firstBreak + 1);
    const truncated = lf.slice(0, secondBreak + 2);

    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(truncated);
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "eof", (e) => assert.ok(e instanceof InterruptedLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted", "preview"]);
    assert.equal(calls.length, 1);
    assert.equal(ctl.locked, false, "the reader lock is released on EOF");
    // The stream was cleanly closed, so the client's reader.cancel() on exit
    // is a no-op at the source; release is observable on abort and timeout
    // below, where the stream is still open at the moment of cancellation.
  });

  it("rejects a complete frame truncated at EOF as an interrupted lookup", async () => {
    // Regression (review round 1): stored.sse minus its final newline. The
    // complete data line ends, but its blank line never arrives, so the
    // frame is not dispatched and the lookup must not resolve.
    const stored = readBytes("wire/stored.sse");
    const trimmed = stored.slice(0, stored.length - 1);

    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(trimmed);
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "eof", (e) => assert.ok(e instanceof InterruptedLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "no terminal callback is delivered");
    assert.equal(calls.length, 1);
    assert.equal(ctl.locked, false);
  });

  it("rejects a lookup_error frame truncated at EOF as an interrupted lookup", async () => {
    // The same truncation on error.sse: EOF during an unterminated
    // lookup_error is an interrupted lookup, not a typed stream error.
    const err = readBytes("wire/error.sse");
    const trimmed = err.slice(0, err.length - 1);

    const { stream, push, close } = controlledStream();
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(trimmed);
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "eof", (e) => assert.ok(e instanceof InterruptedLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "no terminal callback is delivered");
  });

  it("rejects an empty 200 event stream as an interrupted lookup", async () => {
    // Review round 7 split these two cases: a 200 that is not an event stream
    // (no media type, another media type, another status) is a protocol error
    // before the body is read at all, while this one — the contract's stream,
    // carrying no body — is the immediate EOF it always was.
    const { fetchImpl } = fetchStub(
      () => new Response(null, { status: 200, headers: { "content-type": "text/event-stream" } })
    );
    await assert.rejects(lookup(PHRASE, { fetchImpl }), (error) => {
      assertTyped(error, "eof", (e) => assert.ok(e instanceof InterruptedLookupError));
      return true;
    });
  });

  it("rejects a transport error when fetch itself fails", async () => {
    const cause = new TypeError("network down");
    const { fetchImpl, calls } = fetchStub(() => {
      throw cause;
    });
    await assert.rejects(lookup(PHRASE, { fetchImpl }), (error) => {
      assertTyped(error, "transport", (e) => {
        assert.ok(e instanceof TransportLookupError);
        assert.equal(e.cause, cause);
      });
      return true;
    });
    assert.equal(calls.length, 1);
  });

  it("rejects a stream that errors mid-read as a transport error", async () => {
    const ctl = controlledStream();
    const { stream, push, error: failStream } = ctl;
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const done = lookup(PHRASE, { fetchImpl });
    push(utf8("event: accepted\ndata: {\"requestId\":\"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f\"}\n\n"));
    await settleRead();
    failStream(new TypeError("connection reset"));
    await assert.rejects(done, (error) => {
      assertTyped(error, "transport", (e) => assert.ok(e instanceof TransportLookupError));
      return true;
    });
    assert.equal(ctl.locked, false, "the reader lock is released on stream error");
    await yieldToEventLoop();
  });

  it("rejects malformed JSON frame data as a protocol error", async () => {
    const { stream, push, close } = controlledStream();
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const done = lookup(PHRASE, { fetchImpl });
    push(utf8("event: preview\ndata: {not json}\n\n"));
    close();
    await assert.rejects(done, (error) => {
      assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
      return true;
    });
  });
});

// --- HTTP error body cleanup (review round 2) ------------------------------------------

describe("HTTP error body cleanup", () => {
  it("releases the error body's reader lock after a normal rejection", async () => {
    // Regression: the 503 body was read with response.text(), which the
    // shared cleanup knew nothing about; a controlled body stayed locked
    // after the lookup rejected normally.
    const envelope = { code: "busy", message: "Upstream is at capacity.", retryable: true };
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => new Response(stream, { status: 503 }));

    const done = lookup(PHRASE, { fetchImpl });
    push(utf8(JSON.stringify(envelope)));
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "http", (e) => {
        assert.ok(e instanceof HttpLookupError);
        assert.equal(e.status, 503);
        assert.equal(e.code, envelope.code, "the envelope was read through the registered reader");
        assert.equal(e.retryable, envelope.retryable);
        assert.equal(e.message, envelope.message);
      });
      return true;
    });
    assert.equal(ctl.locked, false, "the error body's reader lock is released after rejection");
    assert.equal(calls.length, 1);
  });

  it("cancels an open error body when the deadline fires mid-read", async (t) => {
    // Regression: a stalled 503 body stayed open and uncancelled after the
    // timeout, because response.text() did not go through the cleanup.
    t.mock.timers.enable({ apis: ["setTimeout"] });
    const ctl = controlledStream();
    const { stream } = ctl;
    const { fetchImpl, calls } = fetchStub(() => new Response(stream, { status: 503 }));

    const done = lookup(PHRASE, { fetchImpl, deadlineMs: 30 });
    await settleRead();
    t.mock.timers.tick(30);

    await assert.rejects(done, (error) => {
      assertTyped(error, "timeout", (e) => assert.ok(e instanceof TimeoutLookupError));
      return true;
    });
    assert.ok(ctl.cancelCount >= 1, "the stalled error body is cancelled on timeout");
    assert.equal(ctl.locked, false, "the reader lock is released on timeout");
    assert.equal(calls.length, 1);
  });

  it("cancels a response body that arrives after the lookup already settled", async () => {
    // Regression: a response resolving after an abort was dropped without
    // cancelling its body, leaving the stream open and uncancelled.
    const ac = new AbortController();
    const ctl = controlledStream();
    const { stream } = ctl;
    let releaseFetch;
    const gate = new Promise((resolve) => {
      releaseFetch = resolve;
    });
    const { fetchImpl, calls } = fetchStub(async () => {
      await gate;
      return sseResponse(stream);
    });
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { signal: ac.signal, onEvent, fetchImpl });
    await settleRead();
    ac.abort();
    await assert.rejects(done, (error) => {
      assertTyped(error, "abort", (e) => assert.ok(e instanceof AbortLookupError));
      return true;
    });

    releaseFetch();
    await settleRead();
    await settleRead();
    assert.ok(ctl.cancelCount >= 1, "the late response body is cancelled");
    assert.equal(ctl.locked, false, "the late response body is not left locked");
    assert.deepEqual(events, [], "a late response delivers no events");
    assert.equal(calls.length, 1, "still exactly one POST");
  });
});

// --- Payload validation (review round 1) ----------------------------------------------

describe("lookup payload validation", () => {
  const frame = (name, data) => `event: ${name}\ndata: ${data}\n\n`;

  async function runWith(framesText) {
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();
    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(utf8(framesText));
    close();
    return { done, events, calls };
  }

  it("rejects event data that is valid JSON but not one object", async () => {
    for (const data of ["null", "42", '"just a string"', "[1,2]", "true"]) {
      const { done, events, calls } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') + frame("preview", data)
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `onEvent never sees the non-object frame (data: ${data})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("rejects event: complete with data: null instead of resolving", async () => {
    const { done, events, calls } = await runWith(
      frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') + frame("complete", "null")
    );
    await assert.rejects(done, (error) => {
      assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "complete with null data is not delivered");
    assert.equal(calls.length, 1);
  });

  it("rejects a complete payload without a card or with an invalid servedFrom", async () => {
    // Review round 3 (nice-to-have): the servedFrom cases carry the full
    // valid card, so each rejection can only come from the field the case
    // isolates — the old minimal {"id":"c"} cards failed the card checks
    // first and proved nothing about servedFrom.
    const card = cardEnvelope();
    const badPayloads = [
      { servedFrom: "stored" }, // no card at all
      { card }, // no servedFrom
      { card, servedFrom: null },
      { card, servedFrom: "cached" }, // servedFrom outside the contract
      { card, servedFrom: "Stored" }, // servedFrom is case-sensitive
      { card: null, servedFrom: "generated" },
      { card: [1, 2], servedFrom: "stored" }, // card is not a JSON object
    ];
    for (const payload of badPayloads) {
      const data = JSON.stringify(payload);
      const { done, events } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') + frame("complete", data)
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `malformed complete is not delivered (${data})`
      );
    }
  });

  it("accepts a well-formed complete payload", async () => {
    const card = cardEnvelope();
    const { done, events } = await runWith(
      frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
        frame("complete", JSON.stringify({ card, servedFrom: "generated" }))
    );
    assert.deepEqual(await done, { card, servedFrom: "generated" });
    assert.deepEqual(events.map(([name]) => name), ["accepted", "complete"]);
  });

  it("rejects a complete whose card lacks the required envelope fields", async () => {
    // Review round 2: card {} used to resolve and render an empty result.
    const base = cardEnvelope();
    const { content, ...rest } = base;
    const malformedCards = [
      {}, // the review's empty card: nothing renders
      rest, // no content
      { ...base, id: "" }, // empty id
      { ...base, id: 42 }, // id is not a string
      { ...base, id: undefined }, // id missing
      { ...base, revision: undefined }, // revision missing
      { ...base, revision: "1" }, // revision is not an integer
      { ...base, revision: 0 }, // revision is not positive
      { ...base, updatedAt: undefined }, // updatedAt missing
      { ...base, updatedAt: 12345 }, // updatedAt is not a string
      { ...base, provenance: undefined }, // provenance missing
      { ...base, provenance: "seed" }, // provenance is not an object
      { ...base, provenance: { origin: "cached" } }, // origin outside the contract
      { ...base, content: undefined }, // content missing
      { ...base, content: [1, 2] }, // content is not a JSON object
    ];
    for (const card of malformedCards) {
      const { done, events, calls } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
          frame("complete", JSON.stringify({ card, servedFrom: "stored" }))
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `malformed card envelope is not delivered (${JSON.stringify(card)})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("rejects a complete whose card breaks contract details (review round 3)", async () => {
    // The round-3 fixture probe: the client accepted a non-UUID id, an
    // invalid updatedAt and generated provenance without provider, model or
    // promptVersion. Each case below must reject with ProtocolLookupError
    // and deliver no complete callback.
    const base = cardEnvelope();
    const malformedCards = [
      // id must be a UUID string (card.schema.json pattern)
      { ...base, id: "not-a-uuid" },
      { ...base, id: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c4" }, // one hex digit short
      { ...base, id: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45g" }, // non-hex character
      { ...base, id: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45 " }, // trailing space
      // updatedAt must be an RFC 3339 UTC instant (utcDateTime definition)
      { ...base, updatedAt: "2026-12-11" }, // date only, no time or zone
      { ...base, updatedAt: "2026-12-11T10:05:00" }, // no literal Z offset
      { ...base, updatedAt: "2026-12-11T10:05:00+00:00" }, // numeric offset rejected even for UTC
      { ...base, updatedAt: "2026-12-11t10:05:00z" }, // lowercase t and z rejected
      { ...base, updatedAt: "2026-02-30T00:00:00Z" }, // shape-valid but not a real calendar date
      { ...base, updatedAt: "2026-13-01T00:00:00Z" }, // month 13
      { ...base, updatedAt: "2026-12-11T25:05:00Z" }, // hour 25
      // generated provenance carries provider, model and promptVersion
      { ...base, provenance: { origin: "generated" } }, // all three provider fields missing
      {
        ...base,
        provenance: { origin: "generated", provider: "fake", model: "fake-deterministic" },
      }, // promptVersion missing
      {
        ...base,
        provenance: { origin: "generated", provider: "", model: "m", promptVersion: "p" },
      }, // empty provider
      {
        ...base,
        provenance: { origin: "generated", provider: "p".repeat(121), model: "m", promptVersion: "p" },
      }, // provider above the contract's maxLength
    ];
    for (const card of malformedCards) {
      const { done, events, calls } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
          frame("complete", JSON.stringify({ card, servedFrom: "stored" }))
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `malformed card detail is not delivered (${JSON.stringify(card)})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("rejects a complete whose card content lacks the fields the renderer reads", async () => {
    // Review round 3: content: {} used to resolve and render a blank card.
    // validateCard() checks the CardContent fields renderCard() reads
    // (card-content.schema.json): ru source, meaning, exactly two targets
    // (de then en) with 1–3 variants and ≤3 warnings each, ≤4 usage notes
    // and the origin block.
    const base = cardEnvelope();
    const content = base.content;
    const [deTarget, enTarget] = content.targets;
    const malformedCards = [
      { ...base, content: {} }, // the round-3 probe: empty content renders blank
      { ...base, content: { ...content, meaning: undefined } }, // meaning missing
      { ...base, content: { ...content, meaning: "" } }, // meaning empty
      { ...base, content: { ...content, meaning: "x".repeat(401) } }, // meaning above maxLength
      { ...base, content: { ...content, source: undefined } }, // source missing
      { ...base, content: { ...content, source: { phrase: "делать", language: "en" } } }, // source language not ru
      { ...base, content: { ...content, source: { phrase: "", language: "ru" } } }, // source phrase empty
      { ...base, content: { ...content, targets: [deTarget] } }, // only one target
      { ...base, content: { ...content, targets: [deTarget, deTarget] } }, // second target is not en
      { ...base, content: { ...content, targets: [enTarget, deTarget] } }, // targets reversed
      {
        ...base,
        content: { ...content, targets: [{ ...deTarget, variants: undefined }, enTarget] },
      }, // target variants missing
      {
        ...base,
        content: { ...content, targets: [{ ...deTarget, variants: [] }, enTarget] },
      }, // no ranked variant
      {
        ...base,
        content: {
          ...content,
          targets: [{ ...deTarget, variants: [{ ...deTarget.variants[0], example: undefined }] }, enTarget],
        },
      }, // variant missing example
      {
        ...base,
        content: {
          ...content,
          targets: [{ ...deTarget, variants: [{ ...deTarget.variants[0], register: "" }] }, enTarget],
        },
      }, // variant register empty
      {
        ...base,
        content: { ...content, targets: [{ ...deTarget, warnings: undefined }, enTarget] },
      }, // target warnings missing (absence is explicit in the contract)
      {
        ...base,
        content: {
          ...content,
          targets: [
            {
              ...deTarget,
              warnings: [1, 2, 3, 4].map((i) => ({ phrase: `w${i}`, note: "literal transfer" })),
            },
            enTarget,
          ],
        },
      }, // four warnings, above maxItems 3
      { ...base, content: { ...content, usageNotes: "none" } }, // usageNotes not an array
      { ...base, content: { ...content, usageNotes: ["a", "b", "c", "d", "e"] } }, // five usage notes
      { ...base, content: { ...content, usageNotes: [""] } }, // empty usage note
      { ...base, content: { ...content, origin: undefined } }, // origin missing
      { ...base, content: { ...content, origin: { status: "legend", note: "shared imagery" } } }, // status outside the enum
      { ...base, content: { ...content, origin: { status: "imagery" } } }, // origin note missing
    ];
    for (const card of malformedCards) {
      const { done, events, calls } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
          frame("complete", JSON.stringify({ card, servedFrom: "stored" }))
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `malformed card content is not delivered (${JSON.stringify(card.content)})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("accepts contract-valid card variants the pattern checks would miss", async () => {
    // The valid side of the round-3 checks: a seed card carries only its
    // origin, an uppercase UUID is hex-valid, a whole-second updatedAt has
    // no fraction, and a nine-digit fraction is the contract's ceiling.
    const validCards = [
      cardEnvelope({ provenance: { origin: "seed" } }),
      cardEnvelope({ id: "3F9B1C7D-2A64-4E5F-9C8B-7A0D1E2F3C45" }),
      cardEnvelope({ updatedAt: "2026-12-11T10:05:00Z" }), // no fraction at all
      cardEnvelope({ updatedAt: "2026-12-11T10:05:00.123456789Z" }), // nine-digit fraction
      cardEnvelope({ updatedAt: "2024-02-29T00:00:00Z" }), // a real leap day
      // Review round 4: years 0000-0099 are real years. The old hand-written
      // check normalized them through Date.UTC, which adds 1900, and wrongly
      // rejected these valid leap days.
      cardEnvelope({ updatedAt: "0096-02-29T00:00:00Z" }), // leap day, year < 100
      cardEnvelope({ updatedAt: "0004-02-29T00:00:00Z" }),
      cardEnvelope({ updatedAt: "0000-02-29T00:00:00Z" }), // year 0 is a leap year (divisible by 400)
    ];
    for (const card of validCards) {
      const { done, events } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
          frame("complete", JSON.stringify({ card, servedFrom: "stored" }))
      );
      assert.deepEqual(await done, { card, servedFrom: "stored" }, JSON.stringify(card.updatedAt));
      assert.deepEqual(events.map(([name]) => name), ["accepted", "complete"]);
    }
  });

  it("counts contract text bounds in Unicode code points, not UTF-16 units", async () => {
    // Review round 4: String.length counts UTF-16 code units, so a valid
    // 400-code-point meaning containing supplementary characters (emoji: two
    // units each) was wrongly rejected by the hand-written isText check. The
    // schema-driven validator counts code points, as JSON Schema does.
    const base = cardEnvelope();
    const content = base.content;
    const supplementary = "\u{1F600}\u{1F600}";
    const atLimit = "x".repeat(398) + supplementary; // 400 code points
    const aboveLimit = "x".repeat(399) + supplementary; // 401 code points
    assert.equal([...atLimit].length, 400, "the valid case is exactly 400 code points");
    assert.ok(atLimit.length > 400, "but more than 400 UTF-16 code units");
    assert.equal([...aboveLimit].length, 401);

    const valid = { ...base, content: { ...content, meaning: atLimit } };
    const { done } = await runWith(
      frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
        frame("complete", JSON.stringify({ card: valid, servedFrom: "stored" }))
    );
    assert.deepEqual(await done, { card: valid, servedFrom: "stored" });

    const { done: badDone, events } = await runWith(
      frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
        frame(
          "complete",
          JSON.stringify({
            card: { ...base, content: { ...content, meaning: aboveLimit } },
            servedFrom: "stored",
          })
        )
    );
    await assert.rejects(badDone, (error) => {
      assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted"]);
  });

  it("rejects calendar-impossible low years and century non-leap days", async () => {
    // Review round 4: the valid side (0096-02-29, 0000-02-29) is covered by
    // the valid-card variants above; these shapes are admitted by the pattern
    // but are not real calendar days.
    const base = cardEnvelope();
    const malformedCards = [
      { ...base, updatedAt: "0099-02-29T00:00:00Z" }, // not a leap year
      { ...base, updatedAt: "0100-02-29T00:00:00Z" }, // century non-leap year
      { ...base, updatedAt: "1900-02-29T00:00:00Z" },
      { ...base, updatedAt: "0096-02-30T00:00:00Z" }, // leap year, but no Feb 30
    ];
    for (const card of malformedCards) {
      const { done, events, calls } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
          frame("complete", JSON.stringify({ card, servedFrom: "stored" }))
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `impossible calendar day is not delivered (${card.updatedAt})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("enforces the closed object shapes of the shared schemas", async () => {
    // Review round 4: the client delivered a seed card carrying a `provider`
    // field, which contract/card.schema.json's additionalProperties:false
    // rejects. Every object in the two shared schemas is closed: an extra
    // field at any level must reject before onEvent.
    const base = cardEnvelope();
    const content = base.content;
    const [deTarget, enTarget] = content.targets;
    const generated = {
      origin: "generated",
      provider: "fake",
      model: "fake-deterministic",
      promptVersion: "poc-1",
    };
    const malformedCards = [
      // the round-4 probe: seed provenance with generated-card fields
      { ...base, provenance: { origin: "seed", provider: "fake" } },
      { ...base, provenance: { origin: "seed", model: "m", promptVersion: "p" } },
      { ...base, provenance: { ...generated, extra: true } },
      // closed shapes at every nested level
      { ...base, extra: "not part of the Card envelope" },
      { ...base, content: { ...content, extra: 1 } },
      { ...base, content: { ...content, source: { ...content.source, extra: 1 } } },
      { ...base, content: { ...content, targets: [{ ...deTarget, extra: 1 }, enTarget] } },
      {
        ...base,
        content: {
          ...content,
          targets: [{ ...deTarget, variants: [{ ...deTarget.variants[0], extra: 1 }] }, enTarget],
        },
      },
      {
        ...base,
        content: {
          ...content,
          targets: [{ ...deTarget, warnings: [{ ...deTarget.warnings[0], extra: 1 }] }, enTarget],
        },
      },
      { ...base, content: { ...content, origin: { ...content.origin, extra: 1 } } },
    ];
    for (const card of malformedCards) {
      const { done, events, calls } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
          frame("complete", JSON.stringify({ card, servedFrom: "stored" }))
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `extra property is not delivered (${JSON.stringify(card).slice(0, 120)})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("rejects a lookup_error frame whose data field is explicitly empty", async () => {
    // Review round 4: "event: lookup_error\ndata:\n\n" used to disappear —
    // the parser dispatched nothing for empty data — and the later complete
    // frame resolved the lookup. The frame reaches the client with data "",
    // which rejects with ProtocolLookupError before any terminal callback
    // is delivered; since review round 5 an omitted data: field takes the
    // same path (see the regression below).
    const card = cardEnvelope();
    const { done, events, calls } = await runWith(
      frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') +
        "event: lookup_error\ndata:\n\n" +
        frame("complete", JSON.stringify({ card, servedFrom: "generated" }))
    );
    await assert.rejects(done, (error) => {
      assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "no terminal callback is delivered");
    assert.equal(calls.length, 1);
  });

  it("rejects a malformed lookup_error before delivering it", async () => {
    // Review round 2: lookup_error {} used to reach onEvent and reject with
    // no code and no retryable flag.
    const malformedErrors = [
      {}, // the review's bare object
      { code: "busy" }, // no message, no retryable
      { code: "busy", retryable: true }, // no message
      { message: "Slow down.", retryable: true }, // no code
      { code: "", message: "Slow down.", retryable: true }, // empty code
      { code: 503, message: "Slow down.", retryable: true }, // code is not a string
      { code: "busy", message: "Slow down.", retryable: "yes" }, // retryable is not a boolean
      { code: "busy", message: null, retryable: true }, // message is not a string
      { code: "busy", message: "", retryable: true }, // empty message (round 5: minLength 1)
      { code: "invalid_request", message: "Slow down.", retryable: true }, // HTTP-only code (round 5)
      { code: "busy", message: "Slow down.", retryable: true, status: 503 }, // extra field (round 5)
    ];
    for (const payload of malformedErrors) {
      const { done, events, calls } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') + frame("lookup_error", JSON.stringify(payload))
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `malformed lookup_error is not delivered (${JSON.stringify(payload)})`
      );
      assert.equal(calls.length, 1);
    }
  });

  for (const [code, message] of [
    ["provider_timeout", "The provider took too long to answer."],
    ["provider_uncertain", "The lookup provider's outcome is unknown."],
  ]) {
    it(`delivers retryable lookup_error ${code} and rejects typed`, async () => {
      const payload = { code, message, retryable: true };
      const { done, events } = await runWith(
        frame("accepted", '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}') + frame("lookup_error", JSON.stringify(payload))
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "stream_error", (e) => {
          assert.ok(e instanceof StreamLookupError);
          assert.equal(e.code, code);
          assert.equal(e.retryable, true, "the contract's retryability flag survives");
          assert.equal(e.message, message);
        });
        return true;
      });
      assert.deepEqual(events.map(([name]) => name), ["accepted", "lookup_error"]);
      assert.deepEqual(events[1][1], payload);
    });
  }

  // --- Review round 5: full event-envelope validation ---------------------------

  const ACCEPTED = '{"requestId":"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f"}';

  it("rejects a complete payload with an extra field", async () => {
    // The complete envelope is a closed shape. The hand-written check
    // validated card and servedFrom but still resolved an envelope carrying
    // a third field; the contract's complete schema (additionalProperties:
    // false) rejects it.
    const card = cardEnvelope();
    const payloads = [
      { card, servedFrom: "stored", extra: true },
      { card, servedFrom: "stored", requestId: "0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f" },
    ];
    for (const payload of payloads) {
      const { done, events, calls } = await runWith(
        frame("accepted", ACCEPTED) + frame("complete", JSON.stringify(payload))
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `complete with an extra field is not delivered (${JSON.stringify(Object.keys(payload))})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("rejects a blank-line-terminated terminal frame that omits the data field", async () => {
    // Review round 5: the round-4 fix handled an explicit empty "data:"
    // field, but an omitted field disappeared entirely and a later
    // well-formed terminal resolved the lookup. Both terminals must surface
    // as ProtocolLookupError with no terminal callback, even when a valid
    // terminal frame follows in the same stream.
    const card = cardEnvelope();
    const goodComplete = frame("complete", JSON.stringify({ card, servedFrom: "generated" }));
    const cases = [
      ["complete", "event: complete\n\n"],
      ["lookup_error", "event: lookup_error\n\n"],
    ];
    for (const [label, dataless] of cases) {
      const { done, events, calls } = await runWith(frame("accepted", ACCEPTED) + dataless + goodComplete);
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `no terminal callback is delivered for a data-less ${label}`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("rejects an accepted frame whose requestId is not a UUID", async () => {
    // Review round 5: every contract event envelope is validated, so the
    // accepted frame's requestId must be a UUID (poc-plan §4).
    const badPayloads = [
      { requestId: "r" },
      { requestId: "" },
      { requestId: 42 },
      { requestId: null },
      { requestId: "0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6" }, // one hex digit short
      {}, // requestId missing
      { requestId: "0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f", extra: 1 },
    ];
    for (const payload of badPayloads) {
      const { done, events, calls } = await runWith(frame("accepted", JSON.stringify(payload)));
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events,
        [],
        `malformed accepted is not delivered (${JSON.stringify(payload)})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("rejects a preview frame that violates the preview shape", async () => {
    // Review round 5: preview carries {meaning, language, variant} with the
    // §3 field types — the envelope and the variant are closed shapes and
    // the meaning is a 1–400-code-point note.
    const content = readJson("fake/make-mountain.json");
    const validVariant = content.targets[0].variants[0];
    const base = { meaning: content.meaning, language: "de", variant: validVariant };
    const badPayloads = [
      { meaning: content.meaning }, // language and variant missing
      { ...base, language: "fr" }, // not one of the contract's targets
      { ...base, extra: 1 }, // closed envelope
      { ...base, meaning: "" }, // note minLength 1
      { ...base, variant: { phrase: validVariant.phrase, register: "neutral" } }, // variant missing closenessNote and example
      { ...base, variant: { ...validVariant, extra: 1 } }, // closed variant
    ];
    for (const payload of badPayloads) {
      const { done, events, calls } = await runWith(
        frame("accepted", ACCEPTED) + frame("preview", JSON.stringify(payload))
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `malformed preview is not delivered (${JSON.stringify(payload).slice(0, 90)})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("rejects a lookup_error message above the contract bound and delivers it at the bound", async () => {
    // The lookup_error schema bounds message at 1–500 characters; the
    // hand-written check only required "a string".
    const overBound = { code: "busy", message: "x".repeat(501), retryable: true };
    const atBound = { code: "busy", message: "x".repeat(500), retryable: true };

    const { done, events } = await runWith(
      frame("accepted", ACCEPTED) + frame("lookup_error", JSON.stringify(overBound))
    );
    await assert.rejects(done, (error) => {
      assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted"]);

    const { done: okDone, events: okEvents } = await runWith(
      frame("accepted", ACCEPTED) + frame("lookup_error", JSON.stringify(atBound))
    );
    await assert.rejects(okDone, (error) => {
      assertTyped(error, "stream_error", (e) => {
        assert.ok(e instanceof StreamLookupError);
        assert.equal(e.code, "busy");
        assert.equal(e.message, atBound.message);
      });
      return true;
    });
    assert.deepEqual(okEvents.map(([name]) => name), ["accepted", "lookup_error"]);
  });

  it("delivers events named constructor, toString or __proto__ and reaches complete", async () => {
    // Review round 6: validateEvent read EVENT_SCHEMAS[name] with a plain
    // property read, so an event literally named "constructor" (or
    // "toString", "__proto__") resolved to an inherited Object.prototype
    // member instead of undefined. The frame was then looked up as a
    // schema-backed name whose wire schema does not exist and rejected
    // with ProtocolLookupError — inserted before the stored fixture's
    // complete frame it killed the lookup. With the own-property lookup
    // these names are unknown events: delivered unvalidated, and the
    // lookup still resolves at complete.
    const stored = decoder.decode(readBytes("wire/stored.sse"));
    const [acceptedPart, completePart] = stored.split("\n\n");
    assert.ok(acceptedPart.includes("event: accepted"), "test premise: stored.sse shape");
    assert.ok(completePart.includes("event: complete"), "test premise: stored.sse shape");

    const oddFrames = ["constructor", "toString", "__proto__"]
      .map((name) => `event: ${name}\ndata: {"seen":true}\n\n`)
      .join("");
    const { done, events, calls } = await runWith(
      acceptedPart + "\n\n" + oddFrames + completePart + "\n\n"
    );

    const result = await done;
    assert.equal(result.servedFrom, "stored", "the lookup reaches the fixture's complete");
    assert.deepEqual(result.card.content, readJson("fake/make-mountain.json"));
    assert.deepEqual(
      events.map(([name]) => name),
      ["accepted", "constructor", "toString", "__proto__", "complete"],
      "the Object.prototype-named events are delivered in wire order"
    );
    for (const [, payload] of events.slice(1, 4)) {
      assert.deepEqual(payload, { seen: true });
    }
    assert.equal(calls.length, 1, "still exactly one POST");
  });

  it("delivers an unknown event name unvalidated and keeps looking up", async () => {
    // Forward compatibility (poc-plan §4): a name outside the contract has
    // no schema. Its JSON-object payload is delivered as-is — even one that
    // would violate a contract envelope shape — and the lookup continues to
    // its terminal event.
    const { done, events } = await runWith(
      frame("accepted", ACCEPTED) +
        "event: heartbeat\ndata: {\"anything\":[1,2]}\n\n" +
        frame("complete", JSON.stringify({ card: cardEnvelope(), servedFrom: "stored" }))
    );
    const result = await done;
    assert.equal(result.servedFrom, "stored");
    assert.deepEqual(events.map(([name]) => name), ["accepted", "heartbeat", "complete"]);
    assert.deepEqual(events[1][1], { anything: [1, 2] });
  });
});

// --- Cancellation and timeout ---------------------------------------------------------

describe("lookup cancellation and timeout", () => {
  it("stops delivering events on abort and releases the reader", async () => {
    const ac = new AbortController();
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { signal: ac.signal, onEvent, fetchImpl });
    push(utf8("event: accepted\ndata: {\"requestId\":\"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f\"}\n\n"));
    await settleRead();
    assert.deepEqual(events.map(([name]) => name), ["accepted"]);

    ac.abort();
    await assert.rejects(done, (error) => {
      assertTyped(error, "abort", (e) => assert.ok(e instanceof AbortLookupError));
      return true;
    });
    await settleRead();
    assert.ok(ctl.cancelCount >= 1, "the body reader is released on abort");
    assert.equal(ctl.locked, false, "the reader lock is released on abort");

    // Late frames must not repaint: delivery stopped at the abort.
    push(utf8("event: preview\ndata: {\"meaning\":\"late\"}\n\n"));
    push(readBytes("wire/generated.sse"));
    close();
    await settleRead();
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "aborted work stops delivering events");
    assert.equal(calls.length, 1, "the aborted lookup sent exactly one POST");
  });

  it("performs no POST at all when the signal is already aborted", async () => {
    const ac = new AbortController();
    ac.abort();
    const { fetchImpl, calls } = fetchStub(() => new Response(null, { status: 200 }));
    await assert.rejects(lookup(PHRASE, { signal: ac.signal, fetchImpl }), (error) => {
      assertTyped(error, "abort");
      return true;
    });
    assert.equal(calls.length, 0, "an already-cancelled lookup sends nothing");
  });

  it("enforces the twelve-second deadline through an open body", async (t) => {
    assert.equal(REQUEST_DEADLINE_MS, 12_000, "the contract deadline is twelve seconds");
    t.mock.timers.enable({ apis: ["setTimeout"] });

    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    await settleRead();
    push(utf8("event: accepted\ndata: {\"requestId\":\"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f\"}\n\n"));
    await settleRead();
    assert.deepEqual(events.map(([name]) => name), ["accepted"]);

    // One millisecond short of the deadline: the lookup is still open.
    t.mock.timers.tick(REQUEST_DEADLINE_MS - 1);
    await settleRead();
    let state = "pending";
    done.then(
      () => {
        state = "resolved";
      },
      () => {
        state = "rejected";
      }
    );
    await yieldToEventLoop();
    assert.equal(state, "pending", "the deadline has not elapsed");

    t.mock.timers.tick(1);
    await assert.rejects(done, (error) => {
      assertTyped(error, "timeout", (e) => assert.ok(e instanceof TimeoutLookupError));
      return true;
    });

    // The deadline fired mid-body-read; delivery stops and the reader is gone.
    push(utf8("event: preview\ndata: {\"meaning\":\"late\"}\n\n"));
    close();
    await settleRead();
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "timed-out work stops delivering events");
    assert.equal(calls.length, 1, "the timed-out lookup sent exactly one POST");
    assert.ok(ctl.cancelCount >= 1, "the body reader is released on timeout");
    assert.equal(ctl.locked, false, "the reader lock is released on timeout");
  });

  it("a short deadlineMs override also rejects mid-read", async (t) => {
    // Review round 1: mock time keeps deadline coverage deterministic, and
    // the deadline timer is no longer unref'd, so an otherwise-idle loop
    // still reaches the timeout instead of exiting early.
    t.mock.timers.enable({ apis: ["setTimeout"] });
    const ctl = controlledStream();
    const { stream, push } = ctl;
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const done = lookup(PHRASE, { fetchImpl, deadlineMs: 30 });
    await settleRead();
    push(utf8("event: accepted\ndata: {\"requestId\":\"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f\"}\n\n"));
    await settleRead();
    t.mock.timers.tick(30);
    await assert.rejects(done, (error) => {
      assertTyped(error, "timeout", (e) => assert.ok(e instanceof TimeoutLookupError));
      return true;
    });
    assert.equal(ctl.locked, false, "the reader lock is released on timeout");
    await yieldToEventLoop();
  });

  it("refuses a frame delivered after the budget was spent while the timer is still queued", async (t) => {
    // Regression (review round 7): the deadline timer is a macrotask, so it
    // cannot run while onEvent holds the event loop. The reproduction kept the
    // accepted handler busy for 40 ms against a 15 ms deadline and the lookup
    // resolved anyway, because the rest of the chunk was dispatched before the
    // queued timer ever ran. setTimeout is mocked here and never ticked, so the
    // timer provably never answers this lookup, and the clock the budget is
    // measured on is injected and advanced by what the busy handler burns — the
    // same seam T-007's service injects its monotonic reading through.
    t.mock.timers.enable({ apis: ["setTimeout"] });

    let nowMs = 1_000;
    const events = [];
    const ctl = controlledStream();
    const { stream, push } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));

    const done = lookup(PHRASE, {
      fetchImpl,
      onEvent: (name, data) => {
        events.push([name, data]);
        // Stands for the handler that held the loop for 40 ms: on the injected
        // monotonic clock that is 40 ms of elapsed time and nothing else.
        if (name === "accepted") nowMs += 40;
      },
      deadlineMs: 15,
      nowImpl: () => nowMs,
    });
    // accepted, preview and complete in one chunk: the parser dispatches all
    // three inside one synchronous push(), which is the shape that resolved.
    // The stream is left open so the cancellation below is observable.
    push(readBytes("wire/generated.sse"));

    await assert.rejects(done, (error) => {
      assertTyped(error, "timeout", (e) => assert.ok(e instanceof TimeoutLookupError));
      return true;
    });
    assert.deepEqual(
      events.map(([name]) => name),
      ["accepted"],
      "the preview and the late complete are refused, not delivered"
    );
    assert.ok(ctl.cancelCount >= 1, "the open body is cancelled");
    assert.equal(ctl.locked, false, "the reader is released");
    assert.equal(calls.length, 1, "still exactly one POST");
  });

  it("rejects an expired pending fetch as a timeout, not a transport error", async (t) => {
    // Regression (review round 8): the round-7 recheck asked the budget of
    // fetches that resolved after expiry, but a POST that rejected after the
    // budget was spent fell through to TransportLookupError — the timer is a
    // macrotask the rejection itself outruns, so only the clock can answer,
    // and it is mocked here and never ticked.
    t.mock.timers.enable({ apis: ["setTimeout"] });

    let nowMs = 1_000;
    let rejectFetch;
    const { fetchImpl, calls } = fetchStub(
      () => new Promise((_, reject) => { rejectFetch = reject; })
    );
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, {
      onEvent,
      fetchImpl,
      deadlineMs: 15,
      nowImpl: () => nowMs,
    });
    nowMs = 1_015; // the budget is spent; the mocked timer is never ticked
    rejectFetch(new TypeError("connection reset"));

    await assert.rejects(done, (error) => {
      assertTyped(error, "timeout", (e) => assert.ok(e instanceof TimeoutLookupError));
      return true;
    });
    assert.deepEqual(events, [], "nothing was delivered");
    assert.equal(calls.length, 1, "still exactly one POST");
  });

  it("rejects an expired 200 body read as a timeout, not a transport error", async (t) => {
    // The 200 half of the review's reproduction: the stream errors while the
    // client is parked on its first read, after the deadline has passed. The
    // within-budget transport case in "lookup failure typing" is untouched —
    // the difference is only the clock, and the mock timer never runs here.
    t.mock.timers.enable({ apis: ["setTimeout"] });

    let nowMs = 1_000;
    const ctl = controlledStream();
    const { stream, error: failStream } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, {
      onEvent,
      fetchImpl,
      deadlineMs: 15,
      nowImpl: () => nowMs,
    });
    await settleRead(); // the client is parked on its pending body read
    nowMs = 1_015; // the budget is spent; the mocked timer is never ticked
    failStream(new TypeError("connection reset"));

    await assert.rejects(done, (error) => {
      assertTyped(error, "timeout", (e) => assert.ok(e instanceof TimeoutLookupError));
      return true;
    });
    assert.deepEqual(events, [], "no event is delivered");
    assert.equal(ctl.locked, false, "the reader lock is released");
    assert.equal(calls.length, 1, "still exactly one POST");
  });

  it("rejects an expired 503 error-body read as a timeout, not an HTTP error", async (t) => {
    // The 503 half: a stalled error body whose read rejects after the budget
    // was spent reported HTTP 503, making the caller parse an error the
    // deadline had already retired. Within budget the HTTP fallback above
    // still stands; here the finished check keeps that fallback from
    // settling over the timeout.
    t.mock.timers.enable({ apis: ["setTimeout"] });

    let nowMs = 1_000;
    const ctl = controlledStream();
    const { stream, error: failStream } = ctl;
    const { fetchImpl, calls } = fetchStub(() => new Response(stream, { status: 503 }));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, {
      onEvent,
      fetchImpl,
      deadlineMs: 15,
      nowImpl: () => nowMs,
    });
    await settleRead(); // the client is parked reading the 503 error body
    nowMs = 1_015; // the budget is spent; the mocked timer is never ticked
    failStream(new TypeError("connection reset"));

    await assert.rejects(done, (error) => {
      assertTyped(error, "timeout", (e) => assert.ok(e instanceof TimeoutLookupError));
      return true;
    });
    assert.deepEqual(events, [], "no event is delivered");
    assert.equal(ctl.locked, false, "the error body's reader lock is released");
    assert.equal(calls.length, 1, "still exactly one POST");
  });
});

// --- SSE frame shape (review round 8) ----------------------------------------------------

describe("lookup event frame shape", () => {
  // The fixture checker reads every frame as exactly one `event:` line, one
  // `data:` line and a blank line (contract/tests/contract.test.mjs), and the
  // parser now reports both counts per frame because {event, data} alone
  // cannot show a violation: a second `event:` line overwrites the name and a
  // second `data:` line joins invisibly into the payload. Each case edits only
  // the stored fixture's terminal frame and pushes the stream in one chunk,
  // leaving the body open so the cleanup on rejection is observable.
  function storedFrameCase(mutate) {
    const stored = decoder.decode(readBytes("wire/stored.sse"));
    const [acceptedPart, completePart] = stored.split("\n\n");
    assert.ok(
      acceptedPart.includes("event: accepted") && completePart.includes("event: complete"),
      "test premise: stored.sse is accepted, then complete"
    );

    const ctl = controlledStream();
    const { stream, push } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();
    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(utf8(`${acceptedPart}\n\n${mutate(completePart)}\n\n`));
    return { done, events, calls, ctl };
  }

  async function assertsMalformedTerminal({ done, events, calls, ctl }) {
    await assert.rejects(done, (error) => {
      assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
      return true;
    });
    assert.deepEqual(
      events.map(([name]) => name),
      ["accepted"],
      "the malformed terminal is not delivered"
    );
    assert.ok(ctl.cancelCount >= 1, "the open body is cancelled");
    assert.equal(ctl.locked, false, "the reader lock is released");
    assert.equal(calls.length, 1, "still exactly one POST");
  }

  it("rejects a terminal frame carrying two event lines", async () => {
    // The review's probe: `event: lookup_error` arrives first and
    // `event: complete` overwrites it, so the frame dispatched as a clean
    // complete with contract-valid data and resolved the lookup under
    // whichever name the overwrite happened to leave. Only the event count
    // tells the frame is not §4's shape.
    const malformedTerminal = storedFrameCase(
      (complete) => `event: lookup_error\n${complete}`
    );
    await assertsMalformedTerminal(malformedTerminal);
  });

  it("rejects a terminal frame whose payload is split across two data lines", async () => {
    // Cutting the data line just before its `,"servedFrom"` tail and
    // rejoining with the parser's "\n" leaves the JSON parseable — the
    // premise below pins that — so a client without the data count would
    // parse the joined payload, validate it as the stored complete and
    // resolve the lookup on a two-data-line frame.
    const malformedTerminal = storedFrameCase((complete) => {
      const [eventLine, dataLine] = complete.split("\n");
      const servedFrom = dataLine.indexOf('"servedFrom"');
      assert.ok(servedFrom > 0, "test premise: the complete payload carries servedFrom");
      const comma = dataLine.lastIndexOf(",", servedFrom);
      const value = dataLine.slice("data: ".length);
      const firstValue = value.slice(0, comma - "data: ".length + 1);
      const secondValue = value.slice(comma - "data: ".length + 1);
      assert.deepEqual(
        JSON.parse(`${firstValue}\n${secondValue}`),
        JSON.parse(value),
        "test premise: the split payload still parses to the fixture complete"
      );
      return `${eventLine}\ndata: ${firstValue}\ndata: ${secondValue}`;
    });
    await assertsMalformedTerminal(malformedTerminal);
  });

  // Review round 9: a frame the parser drops is worse than a frame it rejects,
  // because the next frame then settles the lookup as though nothing went
  // wrong. Each case splices one malformed frame between the stored fixture's
  // accepted and its valid complete, and pushes the whole stream in one chunk
  // with the body left open, so "the complete after it never arrived" is
  // observable as exactly one delivered event plus the cleanup on rejection.
  function storedFrameInsideStream(frame) {
    const stored = decoder.decode(readBytes("wire/stored.sse"));
    const [acceptedPart, completePart] = stored.split("\n\n");
    assert.ok(
      acceptedPart.includes("event: accepted") && completePart.includes("event: complete"),
      "test premise: stored.sse is accepted, then complete"
    );

    const ctl = controlledStream();
    const { stream, push } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();
    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(utf8(`${acceptedPart}\n\n${frame}\n\n${completePart}\n\n`));
    return { done, events, calls, ctl };
  }

  async function assertsRejectedAtInsertedFrame({ done, events, calls, ctl }, messageCheck) {
    await assert.rejects(done, (error) => {
      assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
      if (messageCheck) messageCheck(error);
      return true;
    });
    assert.deepEqual(
      events.map(([name]) => name),
      ["accepted"],
      "the complete frame after the malformed one is not delivered"
    );
    assert.ok(ctl.cancelCount >= 1, "the open body is cancelled");
    assert.equal(ctl.locked, false, "the reader lock is released");
    assert.equal(calls.length, 1, "still exactly one POST");
  }

  it("rejects a lookup_error frame followed by an empty event line instead of resolving", async () => {
    // Used to be dispatched as nothing at all: two event lines left the name
    // "" once the empty one overwrote it, the frame looked event-less and
    // data-less, and the stored fixture's complete resolved the lookup. The
    // frame now reaches the client, where the two-event zero-data count is the
    // §4 violation the count guard reports.
    const inserted = storedFrameInsideStream("event: lookup_error\nevent:");
    await assertsRejectedAtInsertedFrame(inserted, (error) => {
      assert.ok(
        error.message.includes("2 event field(s) and 0 data field(s)"),
        `rejected by the frame-shape rule, not incidentally: ${error.message}`
      );
    });
  });

  it("rejects a frame whose event name is explicitly empty instead of delivering it", async () => {
    // The frame is §4's shape — one event line, one data line — so the count
    // guard passes it, and "" is neither a contract event nor a deliverable
    // unknown name. Used to reach onEvent as "message", a name the client had
    // invented for a frame whose own event field named nothing.
    const inserted = storedFrameInsideStream("event:\ndata: {}");
    await assertsRejectedAtInsertedFrame(inserted, (error) => {
      assert.ok(
        error.message.includes("non-empty event name"),
        `rejected for its empty event name: ${error.message}`
      );
    });
  });
});

// --- Terminal-event discipline -----------------------------------------------------------

describe("lookup terminal events", () => {
  it("ends at the first terminal event and ignores later frames", async () => {
    const { stream, push, close } = controlledStream();
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const frame = (name, data) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
    const firstCard = cardEnvelope({ id: "aaaaaaaa-0000-4000-8000-000000000001" });
    const secondCard = cardEnvelope({ id: "bbbbbbbb-0000-4000-8000-000000000002" });
    const firstComplete = frame("complete", { card: firstCard, servedFrom: "stored" });
    const secondComplete = frame("complete", { card: secondCard, servedFrom: "generated" });

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(utf8(frame("accepted", { requestId: "0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f" }) + firstComplete + secondComplete));
    close();

    const result = await done;
    assert.deepEqual(result, { card: firstCard, servedFrom: "stored" });
    assert.deepEqual(events.map(([name]) => name), ["accepted", "complete"]);
    assert.equal(calls.length, 1);
  });

  it("resolves without an onEvent handler", async () => {
    const card = cardEnvelope();
    const { stream, push, close } = controlledStream();
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const done = lookup(PHRASE, { fetchImpl });
    push(
      utf8(
        "event: accepted\ndata: {\"requestId\":\"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f\"}\n\n" +
          "event: complete\ndata: " +
          JSON.stringify({ card, servedFrom: "generated" }) +
          "\n\n"
      )
    );
    close();
    assert.deepEqual(await done, { card, servedFrom: "generated" });
  });
});

// --- Terminal payload isolation (ticket #48) ----------------------------------------------

describe("terminal callback payload isolation", () => {
  // The client hands a terminal event's callback an independent deep copy, so
  // a synchronous handler that mutates the payload cannot change what the
  // promise settles with. Each case below drives the wire fixture through
  // controlledStream + fetchStub, mutates the delivered callback payload in
  // the terminal callback, and compares the settlement against the fixture's
  // own terminal payload.

  // The fixture's terminal payload, read straight off the wire: the
  // `data:` line of the named frame in the fixture file.
  function fixtureTerminalPayload(rel, eventName) {
    const text = decoder.decode(readBytes(rel));
    const frame = text
      .split("\n\n")
      .find((candidate) => candidate.split("\n").includes(`event: ${eventName}`));
    assert.ok(frame, `test premise: ${rel} carries a ${eventName} frame`);
    const dataLine = frame.split("\n").find((line) => line.startsWith("data: "));
    return JSON.parse(dataLine.slice("data: ".length));
  }

  it("complete callback mutations cannot change the resolved payload", async () => {
    const fixtureComplete = fixtureTerminalPayload("wire/stored.sse", "complete");
    assert.equal(fixtureComplete.servedFrom, "stored", "test premise: stored.sse");
    assert.equal(fixtureComplete.card.revision, 1, "test premise: the fixture card");

    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));

    // The complete callback retains the delivered payload and mutates it:
    // the envelope's servedFrom, the card revision and a nested variant
    // phrase of the first target.
    let retained = null;
    const onEvent = (name, data) => {
      if (name !== "complete") return;
      retained = data;
      data.servedFrom = "generated";
      data.card.revision = 0;
      data.card.content.targets[0].variants[0].phrase = "callback-mutated phrase";
    };

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(readBytes("wire/stored.sse"));
    close();
    const result = await done;

    // The mutations stayed inside the callback's copy: the resolved value is
    // still the validated fixture terminal payload.
    assert.deepEqual(result, fixtureComplete);
    assert.equal(result.servedFrom, "stored");
    assert.equal(result.card.revision, 1);
    assert.equal(
      result.card.content.targets[0].variants[0].phrase,
      fixtureComplete.card.content.targets[0].variants[0].phrase
    );
    // The callback received a copy, not the resolved object itself.
    assert.notEqual(retained, result, "the callback got an independent copy");
    assert.notEqual(retained.card, result.card);

    // AC2: a retained callback payload cannot change the resolved result
    // after settlement either — mutate it again and re-compare.
    retained.servedFrom = "generated";
    retained.card.revision = 99;
    retained.card.content.targets[0].variants[0].phrase = "mutated after settlement";
    assert.deepEqual(result, fixtureComplete);
    assert.equal(calls.length, 1, "still exactly one POST");
  });

  it("lookup_error callback mutations cannot change the rejection", async () => {
    const fixtureError = fixtureTerminalPayload("wire/error.sse", "lookup_error");
    assert.equal(fixtureError.code, "unsupported_phrase", "test premise: error.sse");
    assert.equal(fixtureError.retryable, false, "test premise: error.sse");

    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));

    // Overwrite every field of the delivered lookup_error payload in the
    // callback; the rejection must still carry the fixture's originals.
    let retained = null;
    const onEvent = (name, data) => {
      if (name !== "lookup_error") return;
      retained = data;
      data.code = "busy";
      data.message = "Overwritten by the callback.";
      data.retryable = true;
    };

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(readBytes("wire/error.sse"));
    close();

    let rejection = null;
    await assert.rejects(done, (error) => {
      rejection = error;
      assertTyped(error, "stream_error", (e) => {
        assert.ok(e instanceof StreamLookupError);
        assert.equal(e.code, fixtureError.code, "the fixture's code survives the mutation");
        assert.equal(e.message, fixtureError.message, "the fixture's message survives");
        assert.equal(e.retryable, fixtureError.retryable, "the fixture's retryable survives");
      });
      return true;
    });

    // Mutating the retained copy after the rejection is settled changes
    // nothing already reported.
    retained.code = "storage_failure";
    retained.message = "Mutated after settlement.";
    retained.retryable = true;
    assert.equal(rejection.code, "unsupported_phrase");
    assert.equal(rejection.message, fixtureError.message);
    assert.equal(rejection.retryable, false);
    assert.equal(calls.length, 1, "still exactly one POST");
  });

  it("a throwing complete callback still rejects the lookup", async () => {
    // The existing callback exception mapping is untouched by the copy: a
    // plain Error thrown inside the terminal callback becomes a
    // ProtocolLookupError carrying the original error as its cause.
    const cause = new Error("the callback exploded");
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));

    const onEvent = (name) => {
      if (name === "complete") throw cause;
    };

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(readBytes("wire/stored.sse"));
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "protocol", (e) => {
        assert.ok(e instanceof ProtocolLookupError);
        assert.equal(e.cause, cause, "the original error is the cause");
      });
      return true;
    });
    assert.equal(ctl.locked, false, "the reader lock is released");
    assert.equal(calls.length, 1, "still exactly one POST");
  });
});

// --- The response contract (review round 7) -----------------------------------------------

describe("lookup response contract", () => {
  // Each case feeds the stored fixture's own SSE bytes through a response the
  // contract does not describe. This is the reproduction that resolved a stored
  // card from `201 text/plain`: `response.ok` is true for every 2xx whatever the
  // media type says, and the client asked nothing else about the response.
  const notAContractStream = [
    {
      label: "201 with text/plain",
      init: { status: 201, headers: { "content-type": "text/plain" } },
    },
    { label: "200 with no content-type at all", init: { status: 200 } },
    {
      label: "200 with application/json",
      init: { status: 200, headers: { "content-type": "application/json" } },
    },
    {
      label: "200 with text/plain;charset=UTF-8",
      init: { status: 200, headers: { "content-type": "text/plain;charset=UTF-8" } },
    },
    {
      label: "202 with text/event-stream",
      init: { status: 202, headers: { "content-type": "text/event-stream" } },
    },
    {
      label: "200 with text/event-streamx, a prefix rather than the type",
      init: { status: 200, headers: { "content-type": "text/event-streamx" } },
    },
    {
      label: "200 with parameters but no type",
      init: { status: 200, headers: { "content-type": ";charset=utf-8" } },
    },
  ];

  it("rejects a successful response that is not 200 text/event-stream and cancels the body", async () => {
    const bytes = readBytes("wire/stored.sse");
    for (const { label, init } of notAContractStream) {
      const ctl = controlledStream();
      const { stream, push } = ctl; // deliberately never closed: the cancel is the assertion
      const { fetchImpl, calls } = fetchStub(() => new Response(stream, init));
      const { events, onEvent } = recordedEvents();

      const done = lookup(PHRASE, { onEvent, fetchImpl });
      push(bytes);

      await assert.rejects(
        done,
        (error) => {
          assertTyped(error, "protocol", (e) => {
            assert.ok(e instanceof ProtocolLookupError);
            assert.match(e.message, /event stream/i, "the rejection names what the response was not");
          });
          return true;
        },
        `the ${label} response must not resolve`
      );
      assert.deepEqual(events, [], `no callback fires for the ${label} response`);
      assert.ok(ctl.cancelCount >= 1, `the ${label} body is cancelled rather than left open`);
      assert.equal(ctl.locked, false, `the ${label} reader lock is released`);
      assert.equal(calls.length, 1, `the ${label} response is still exactly one POST`);
    }
  });

  it("accepts 200 event-stream in any letter case and with parameters", async () => {
    // The rejection above is about the media type, not its spelling: media types
    // are case-insensitive and parameters after `;` are part of the header but
    // not of the type (RFC 9110 §8.3.1), so every spelling of the contract's
    // stream still has to resolve the stored fixture.
    for (const header of [
      "text/event-stream",
      "text/event-stream; charset=utf-8",
      "text/event-stream;charset=UTF-8",
      "TEXT/EVENT-STREAM;CHARSET=UTF-8",
    ]) {
      const { stream, push, close } = controlledStream();
      const { fetchImpl } = fetchStub(
        () => new Response(stream, { status: 200, headers: { "Content-Type": header } })
      );
      const done = lookup(PHRASE, { fetchImpl });
      push(readBytes("wire/stored.sse"));
      close();

      const result = await done;
      assert.equal(
        result.servedFrom,
        "stored",
        `the stored fixture resolves when content-type is ${JSON.stringify(header)}`
      );
      assert.deepEqual(result.card.content, readJson("fake/make-mountain.json"));
    }
  });
});

// --- The known-event sequence (review round 7) ---------------------------------------------

describe("lookup known-event sequence", () => {
  const frame = (name, data) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
  const ACCEPTED = { requestId: "0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f" };
  const fixtureContent = readJson("fake/make-mountain.json");
  // Every payload below is contract-valid on its own — the preview is the same
  // first variant the generated fixture previews — so a rejection here can only
  // come from where the frame arrived, never from what it carried.
  const PREVIEW = {
    meaning: fixtureContent.meaning,
    language: "de",
    variant: fixtureContent.targets[0].variants[0],
  };
  const COMPLETE_STORED = { card: cardEnvelope(), servedFrom: "stored" };
  const COMPLETE_GENERATED = { card: cardEnvelope(), servedFrom: "generated" };
  const LOOKUP_ERROR = {
    code: "provider_timeout",
    message: "Provider generation timed out.",
    retryable: true,
  };

  // One chunk, one push: the parser dispatches every frame in it synchronously,
  // so the sequence is decided as the wire would decide it. The stream is left
  // open, which is what makes the cancellation on rejection observable.
  function runSequence(frames) {
    const ctl = controlledStream();
    const { stream, push } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();
    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(utf8(frames.join("")));
    return { done, events, calls, ctl };
  }

  it("rejects known events that arrive in an order §4 does not send", async () => {
    const cases = [
      {
        label: "a complete with no accepted at all",
        frames: [frame("complete", COMPLETE_GENERATED)],
        delivered: [],
      },
      {
        label: "a preview before the accepted",
        frames: [
          frame("preview", PREVIEW),
          frame("accepted", ACCEPTED),
          frame("complete", COMPLETE_GENERATED),
        ],
        delivered: [],
      },
      {
        label: "a lookup_error before the accepted",
        frames: [frame("lookup_error", LOOKUP_ERROR)],
        delivered: [],
      },
      {
        label: "a second accepted",
        frames: [
          frame("accepted", ACCEPTED),
          frame("accepted", ACCEPTED),
          frame("complete", COMPLETE_GENERATED),
        ],
        delivered: ["accepted"],
      },
      {
        label: "a second preview on a generated lookup",
        frames: [
          frame("accepted", ACCEPTED),
          frame("preview", PREVIEW),
          frame("preview", PREVIEW),
          frame("complete", COMPLETE_GENERATED),
        ],
        delivered: ["accepted", "preview"],
      },
      {
        label: "a stored complete after a preview",
        frames: [
          frame("accepted", ACCEPTED),
          frame("preview", PREVIEW),
          frame("complete", COMPLETE_STORED),
        ],
        delivered: ["accepted", "preview"],
      },
    ];

    for (const { label, frames, delivered } of cases) {
      const { done, events, calls, ctl } = runSequence(frames);
      await assert.rejects(
        done,
        (error) => {
          assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
          return true;
        },
        `${label}: must reject as a protocol error`
      );
      assert.deepEqual(
        events.map(([name]) => name),
        delivered,
        `${label}: onEvent sees the frames up to the impossible one and no more`
      );
      assert.ok(ctl.cancelCount >= 1, `${label}: the body is cancelled`);
      assert.equal(ctl.locked, false, `${label}: the reader lock is released`);
      assert.equal(calls.length, 1, `${label}: still exactly one POST`);
    }
  });

  it("keeps the orders §4 does send working, and unknown events anywhere among them", async () => {
    // The other half of the rule: nothing the backend legitimately sends may now
    // be refused, and an unknown name must not become a sequence violation. §4
    // says a client must ignore unknown event names anywhere, so a heartbeat
    // before `accepted` neither needs one nor counts against the ones around it.
    const cases = [
      {
        label: "stored: accepted straight to complete",
        frames: [frame("accepted", ACCEPTED), frame("complete", COMPLETE_STORED)],
        names: ["accepted", "complete"],
        servedFrom: "stored",
      },
      {
        label: "generated: accepted, preview, complete",
        frames: [
          frame("accepted", ACCEPTED),
          frame("preview", PREVIEW),
          frame("complete", COMPLETE_GENERATED),
        ],
        names: ["accepted", "preview", "complete"],
        servedFrom: "generated",
      },
      {
        label: "a miss that previews and then fails: accepted, preview, lookup_error",
        frames: [frame("accepted", ACCEPTED), frame("preview", PREVIEW), frame("lookup_error", LOOKUP_ERROR)],
        names: ["accepted", "preview", "lookup_error"],
        failureType: "stream_error",
      },
      {
        label: "unknown events before accepted, between accepted and preview, and after the preview",
        frames: [
          frame("heartbeat", { seq: 1 }),
          frame("accepted", ACCEPTED),
          frame("heartbeat", { seq: 2 }),
          frame("preview", PREVIEW),
          frame("heartbeat", { seq: 3 }),
          frame("complete", COMPLETE_GENERATED),
        ],
        names: ["heartbeat", "accepted", "heartbeat", "preview", "heartbeat", "complete"],
        servedFrom: "generated",
      },
      {
        label: "the fixture's own generated stream, byte for byte",
        fixture: "wire/generated.sse",
        names: ["accepted", "preview", "complete"],
        servedFrom: "generated",
      },
      {
        label: "the fixture's own stored stream, byte for byte",
        fixture: "wire/stored.sse",
        names: ["accepted", "complete"],
        servedFrom: "stored",
      },
    ];

    for (const c of cases) {
      const ctl = controlledStream();
      const { stream, push } = ctl;
      const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
      const { events, onEvent } = recordedEvents();
      const done = lookup(PHRASE, { onEvent, fetchImpl });
      push(c.fixture ? readBytes(c.fixture) : utf8(c.frames.join("")));

      if (c.servedFrom) {
        const result = await done;
        assert.equal(result.servedFrom, c.servedFrom, `${c.label}: resolves`);
      } else {
        await assert.rejects(
          done,
          (error) => {
            assertTyped(error, c.failureType);
            return true;
          },
          `${c.label}: rejects with its own typed failure, not as a protocol error`
        );
      }
      assert.deepEqual(events.map(([name]) => name), c.names, `${c.label}: every frame is delivered`);
      assert.equal(ctl.locked, false, `${c.label}: the reader lock is released`);
      assert.equal(calls.length, 1, `${c.label}: still exactly one POST`);
    }
  });
});

// --- durable job transport (#282) ----------------------------------------------------

describe("durable job transport (#282)", () => {
  // The installation's device token: 32 random bytes as 64 lowercase hex
  // characters, exactly what web/device-token.mjs creates. The client only
  // requires a non-empty string; this is the realistic value.
  const DEVICE_TOKEN = "b1af4d9c0e7f4a2b8c3d5e6f70819293a4b5c6d7e8f90a1b2c3d4e5f60718293";
  const UUID_V4_PATTERN =
    /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

  const JOB_SUBMIT = readJson("mvp/job-submit.json");
  const JOB_ID = JOB_SUBMIT.jobId;

  // The contract's 409 refusal of a submit while the same lookup runs
  // (mvp-lookup-job-contract §8): retryable, and naming the active job.
  const CONFLICT_BODY = {
    code: "lookup_in_progress",
    message: "A lookup for this phrase is already running.",
    retryable: true,
    jobId: JOB_ID,
  };

  const conflictResponse = () =>
    Promise.resolve(Response.json(CONFLICT_BODY, { status: 409 }));
  const submittedResponse = () =>
    Promise.resolve(Response.json(JOB_SUBMIT, { status: 201 }));

  /** A 200 text/event-stream Response carrying whole bytes. */
  const sseBytesResponse = (bytes) =>
    new Response(bytes, { status: 200, headers: { "content-type": "text/event-stream" } });

  /** The options every jobs lookup in this suite runs with, minus fetchImpl. */
  const jobsOptions = (overrides = {}) => ({
    transport: "jobs",
    deviceToken: DEVICE_TOKEN,
    pending: { phrase: null, key: null },
    ...overrides,
  });

  const keyOf = (call) => call.init.headers["Idempotency-Key"];
  const postCalls = (calls) => calls.filter((call) => call.init.method === "POST");

  it("submits a job and streams its events to completion", async () => {
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub((url, init) =>
      init.method === "POST" ? submittedResponse() : Promise.resolve(sseResponse(stream))
    );
    const { events, onEvent } = recordedEvents();
    const pending = { phrase: null, key: null };

    const done = lookup(PHRASE, jobsOptions({ pending, fetchImpl, onEvent }));
    push(readBytes("mvp/job-generated.sse"));
    close();
    const result = await done;

    // AC1: exactly one submit POST with the device token and an idempotency
    // key, then exactly one events GET with the same token.
    assert.equal(calls.length, 2, "one submit and one events request");
    const [submit, eventsCall] = calls;
    assert.equal(submit.url, JOBS_PATH);
    assert.equal(submit.url, "/api/v1/lookup-jobs", "the route is relative");
    assert.equal(submit.init.method, "POST");
    assert.equal(submit.init.headers["Content-Type"], "application/json");
    assert.equal(submit.init.headers.Accept, "application/json");
    assert.equal(submit.init.headers.Authorization, `Bearer ${DEVICE_TOKEN}`);
    assert.match(keyOf(submit), UUID_V4_PATTERN, "a fresh key is a UUIDv4");
    assert.equal(submit.init.redirect, "manual");
    assert.deepEqual(JSON.parse(submit.init.body), {
      phrase: PHRASE,
      sourceLanguage: "ru",
      targetLanguages: ["de", "en"],
    });
    assert.deepEqual(JSON.parse(submit.init.body), readJson("wire/lookup-request.json"));

    assert.equal(eventsCall.url, `${JOBS_PATH}/${JOB_ID}/events`);
    assert.equal(eventsCall.init.method, "GET");
    assert.equal(eventsCall.init.headers.Accept, "text/event-stream");
    assert.equal(eventsCall.init.headers.Authorization, `Bearer ${DEVICE_TOKEN}`);
    assert.equal(eventsCall.init.redirect, "manual");

    // The complete payload of job-generated.sse resolves the lookup, with
    // every frame — progress included — delivered in order.
    assert.deepEqual(
      events.map(([name]) => name),
      ["accepted", "progress", "preview", "progress", "progress", "progress", "complete"]
    );
    assert.deepEqual(
      events.filter(([name]) => name === "progress").map(([, data]) => data.phase),
      ["generating", "validating", "ranking", "persisting"]
    );
    assert.equal(events[0][1].jobId, JOB_ID, "the accepted frame carries the job's id");
    assert.equal(result.servedFrom, "generated");
    assert.deepEqual(result.card.content, readJson("fake/make-mountain.json"));
    assert.deepEqual(result.card, events.at(-1)[1].card);

    // The finished attempt released its key from the pending object.
    assert.equal(pending.key, null, "a completed attempt leaves no pending key");
    assert.equal(pending.phrase, null);
  });

  it("accepts a 200 idempotent replay of the submit", async () => {
    // A key that already created a job answers 200 with the same status
    // document (mvp-lookup-job-contract §2): the client re-attaches to the
    // same job exactly as it does after a 201.
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub((url, init) =>
      init.method === "POST"
        ? Promise.resolve(Response.json(JOB_SUBMIT, { status: 200 }))
        : Promise.resolve(sseResponse(stream))
    );
    const done = lookup(PHRASE, jobsOptions({ fetchImpl }));
    push(readBytes("mvp/job-generated.sse"));
    close();
    const result = await done;
    assert.equal(calls.length, 2);
    assert.equal(result.servedFrom, "generated");
  });

  it("releases the submit body's reader before it reads the job's events", async () => {
    // Review T2: the events reader replaces the submit reader in the shared
    // cleanup slot. The handoff releases the submit reader first, so a
    // successful lookup leaves no submit body locked until it is collected —
    // observable here at the moment the events GET is issued.
    const submitCtl = controlledStream();
    const eventsCtl = controlledStream();
    let submitLockedAtEventsFetch = null;
    const { fetchImpl } = fetchStub((url, init) => {
      if (init.method === "POST") {
        submitCtl.push(utf8(JSON.stringify(JOB_SUBMIT)));
        submitCtl.close();
        return Promise.resolve(
          new Response(submitCtl.stream, {
            status: 201,
            headers: { "content-type": "application/json" },
          })
        );
      }
      submitLockedAtEventsFetch = submitCtl.locked;
      return Promise.resolve(sseResponse(eventsCtl.stream));
    });

    const done = lookup(PHRASE, jobsOptions({ fetchImpl }));
    eventsCtl.push(readBytes("mvp/job-generated.sse"));
    eventsCtl.close();
    const result = await done;

    assert.equal(result.servedFrom, "generated");
    assert.equal(
      submitLockedAtEventsFetch,
      false,
      "the submit body is released before the events GET is issued"
    );
    assert.equal(submitCtl.locked, false, "the submit body stays released");
    assert.equal(eventsCtl.locked, false, "the events body is released on completion");
  });

  it("rejects a lookup_in_progress submit without reading events", async () => {
    // AC2: the 409 refusal is the typed HTTP error carrying the envelope,
    // and no events request is ever made for a job that was not created.
    const ctl = controlledStream();
    let eventsRequests = 0;
    const { fetchImpl, calls } = fetchStub((url, init) => {
      if (init.method === "POST") return conflictResponse();
      eventsRequests += 1;
      return Promise.resolve(sseResponse(ctl.stream));
    });
    const pending = { phrase: null, key: null };

    await assert.rejects(
      lookup(PHRASE, jobsOptions({ pending, fetchImpl })),
      (error) => {
        assertTyped(error, "http", (e) => {
          assert.ok(e instanceof HttpLookupError);
          assert.equal(e.status, 409);
          assert.equal(e.code, "lookup_in_progress");
          assert.equal(e.retryable, true);
          assert.equal(e.message, CONFLICT_BODY.message);
        });
        return true;
      }
    );
    assert.equal(calls.length, 1, "the refused submit sent no events request");
    assert.equal(eventsRequests, 0);
    assert.equal(pending.key, null, "a refused attempt releases its key");
  });

  // One scenario of the retry rule: a first attempt of PHRASE whose submit
  // answers `submit` and whose events GET answers `events`, waited for to
  // settle, then the same phrase submitted again against the same stub —
  // whose second POST answers the contract's 409 — so the retry's
  // Idempotency-Key is readable from its recorded POST. Returns both
  // attempts' outcomes and every recorded call.
  async function firstAttemptThenConflict({ submit, events, deadlineMs, signal, onStarted }) {
    const pending = { phrase: null, key: null };
    const calls = [];
    let posts = 0;
    const fetchImpl = async (url, init) => {
      calls.push({ url, init });
      if (init.method === "POST") {
        posts += 1;
        if (posts === 1) return submit(posts);
        return conflictResponse();
      }
      return events(posts);
    };
    const done = lookup(
      PHRASE,
      jobsOptions({
        pending,
        fetchImpl,
        ...(deadlineMs === undefined ? {} : { deadlineMs }),
        ...(signal === undefined ? {} : { signal }),
      })
    );
    onStarted?.();
    const firstError = await done.then(
      () => null,
      (error) => error
    );
    const retryError = await lookup(PHRASE, jobsOptions({ pending, fetchImpl })).then(
      () => null,
      (error) => error
    );
    return { pending, calls, firstError, retryError };
  }

  it("reuses the Idempotency-Key only after an unfinished attempt", async () => {
    const assertHttp409 = (error) => {
      assertTyped(error, "http", (e) => {
        assert.equal(e.status, 409);
        assert.equal(e.code, "lookup_in_progress");
      });
    };

    // A timeout: the events stream stalls until the deadline fires. The job
    // keeps running server-side, so the retry re-attaches with the key.
    {
      const stalled = controlledStream();
      const { calls, firstError, retryError } = await firstAttemptThenConflict({
        submit: submittedResponse,
        events: () => Promise.resolve(sseResponse(stalled.stream)),
        deadlineMs: 30,
      });
      assertTyped(firstError, "timeout");
      assertHttp409(retryError);
      const keys = postCalls(calls).map(keyOf);
      assert.equal(keys.length, 2);
      assert.equal(keys[1], keys[0], "a retry after a timeout reuses the key");
    }

    // An abort of the caller's signal is an unfinished attempt too.
    {
      const never = controlledStream();
      const ac = new AbortController();
      const { calls, firstError, retryError } = await firstAttemptThenConflict({
        submit: submittedResponse,
        events: () => Promise.resolve(sseResponse(never.stream)),
        signal: ac.signal,
        onStarted: () => ac.abort(),
      });
      assertTyped(firstError, "abort");
      assertHttp409(retryError);
      const keys = postCalls(calls).map(keyOf);
      assert.equal(keys.length, 2);
      assert.equal(keys[1], keys[0], "a retry after an abort reuses the key");
    }

    // A transport failure: the submit never landed. Its key is still the
    // retry's, so the retry re-attaches to whatever the server did with it.
    {
      const { calls, firstError, retryError } = await firstAttemptThenConflict({
        submit: () => Promise.reject(new TypeError("network down")),
        events: () => Promise.resolve(sseBytesResponse(new Uint8Array())),
      });
      assertTyped(firstError, "transport");
      assertHttp409(retryError);
      const keys = postCalls(calls).map(keyOf);
      assert.equal(keys.length, 2, "the failed submit's retry stops at its 409");
      assert.equal(keys[1], keys[0], "a retry after a transport failure reuses the key");
    }

    // A submit whose status body never finished arriving (review T1): the
    // 201 headers landed and the job may already be admitted, so the failed
    // body read is a transport failure — not a protocol error over partial
    // JSON — and the retry re-attaches with the same key.
    {
      const { calls, firstError, retryError } = await firstAttemptThenConflict({
        submit: () => {
          const ctl = controlledStream();
          setTimeout(() => ctl.push(utf8(`{"jobId":"${JOB_ID}`)), 5);
          setTimeout(() => ctl.error(new TypeError("connection reset")), 10);
          return Promise.resolve(
            new Response(ctl.stream, {
              status: 201,
              headers: { "content-type": "application/json" },
            })
          );
        },
        events: () => Promise.resolve(sseBytesResponse(new Uint8Array())),
      });
      assertTyped(firstError, "transport");
      assertHttp409(retryError);
      const keys = postCalls(calls).map(keyOf);
      assert.equal(keys.length, 2);
      assert.equal(keys[1], keys[0], "a retry after a failed status-body read reuses the key");
    }

    // An EOF before a terminal event: the job may still be running, and the
    // retry re-attaches with the key.
    {
      const { calls, firstError, retryError } = await firstAttemptThenConflict({
        submit: submittedResponse,
        events: () =>
          Promise.resolve(
            sseBytesResponse(utf8(`event: accepted\ndata: {"jobId":"${JOB_ID}"}\n\n`))
          ),
      });
      assertTyped(firstError, "eof");
      assertHttp409(retryError);
      const keys = postCalls(calls).map(keyOf);
      assert.equal(keys.length, 2);
      assert.equal(keys[1], keys[0], "a retry after an EOF reuses the key");
    }

    // A terminal lookup_error: the job finished, so the next attempt is a
    // new job with a new key (owner decision "Q1 A").
    {
      const { calls, firstError, retryError } = await firstAttemptThenConflict({
        submit: submittedResponse,
        events: () => Promise.resolve(sseBytesResponse(readBytes("mvp/job-error.sse"))),
      });
      assertTyped(firstError, "stream_error", (e) =>
        assert.equal(e.code, "unsupported_phrase")
      );
      assertHttp409(retryError);
      const keys = postCalls(calls).map(keyOf);
      assert.equal(keys.length, 2);
      assert.notEqual(keys[1], keys[0], "a lookup_error finishes the attempt: the retry gets a new key");
    }

    // A non-2xx answer: a refused attempt starts a new job next time.
    {
      const { calls, firstError, retryError } = await firstAttemptThenConflict({
        submit: conflictResponse,
        events: () => Promise.resolve(sseBytesResponse(new Uint8Array())),
      });
      assertHttp409(firstError);
      assertHttp409(retryError);
      const keys = postCalls(calls).map(keyOf);
      assert.equal(keys.length, 2);
      assert.notEqual(keys[1], keys[0], "an HTTP error starts the next attempt with a new key");
    }

    // A completed attempt is finished too: its key is released.
    {
      const { calls, firstError, retryError } = await firstAttemptThenConflict({
        submit: submittedResponse,
        events: () => Promise.resolve(sseBytesResponse(readBytes("mvp/job-generated.sse"))),
      });
      assert.equal(firstError, null, "the first attempt completed");
      assertHttp409(retryError);
      const keys = postCalls(calls).map(keyOf);
      assert.equal(keys.length, 2);
      assert.notEqual(keys[1], keys[0], "a completed attempt leaves the retry a new key");
    }
  });

  it("starts a new key for a different phrase after an unfinished attempt", async () => {
    // The pending attempt remembers one phrase; a lookup of another phrase
    // never spends its key, however the previous attempt ended.
    const pending = { phrase: null, key: null };
    let phase = "first";
    const { fetchImpl, calls } = fetchStub((url, init) => {
      if (init.method !== "POST") return Promise.resolve(sseBytesResponse(new Uint8Array()));
      return phase === "first"
        ? Promise.reject(new TypeError("network down"))
        : conflictResponse();
    });

    await assert.rejects(
      lookup("первая фраза", jobsOptions({ pending, fetchImpl })),
      (error) => {
        assertTyped(error, "transport");
        return true;
      }
    );
    phase = "second";
    await assert.rejects(
      lookup("вторая фраза", jobsOptions({ pending, fetchImpl })),
      (error) => {
        assertTyped(error, "http", (e) => {
          assert.equal(e.status, 409);
          assert.equal(e.code, "lookup_in_progress");
        });
        return true;
      }
    );
    const keys = postCalls(calls).map(keyOf);
    assert.equal(keys.length, 2);
    assert.notEqual(keys[0], keys[1], "a different phrase never reuses the pending key");
    // The second attempt's 409 released its own key; the pending object is
    // empty again, and the first phrase's abandoned key went with it.
    assert.equal(pending.key, null);
    assert.equal(pending.phrase, null);
  });

  it("keeps the pending attempt in a module-level default when none is injected", async () => {
    // A phrase unique to this test: the module-level default is shared by
    // every call in this process, and this is its only claim on it. With no
    // `pending` option the retry rule still runs, in memory only.
    const phrase = "модульная память по умолчанию";
    let phase = "first";
    const { fetchImpl, calls } = fetchStub((url, init) => {
      if (init.method !== "POST") return Promise.resolve(sseBytesResponse(new Uint8Array()));
      return phase === "first"
        ? Promise.reject(new TypeError("network down"))
        : conflictResponse();
    });

    await assert.rejects(
      lookup(phrase, { transport: "jobs", deviceToken: DEVICE_TOKEN, fetchImpl }),
      (error) => {
        assertTyped(error, "transport");
        return true;
      }
    );
    phase = "second";
    await assert.rejects(
      lookup(phrase, { transport: "jobs", deviceToken: DEVICE_TOKEN, fetchImpl }),
      (error) => {
        assertTyped(error, "http", (e) => assert.equal(e.code, "lookup_in_progress"));
        return true;
      }
    );
    const keys = postCalls(calls).map(keyOf);
    assert.equal(keys.length, 2);
    assert.equal(keys[1], keys[0], "the module-level default carries the key across calls");
  });

  it("rejects a jobs lookup without a device token", async () => {
    const { fetchImpl, calls } = fetchStub(() => submittedResponse());
    // The token is required for the jobs transport: a missing one is a
    // TypeError before any request, and so is one that is not a string.
    await assert.rejects(
      lookup(PHRASE, { transport: "jobs", fetchImpl }),
      (error) => error instanceof TypeError
    );
    await assert.rejects(
      lookup(PHRASE, { transport: "jobs", deviceToken: "", fetchImpl }),
      (error) => error instanceof TypeError
    );
    await assert.rejects(
      lookup(PHRASE, { transport: "jobs", deviceToken: 42, fetchImpl }),
      (error) => error instanceof TypeError
    );
    assert.equal(calls.length, 0, "a rejected option performs no request");

    // An unknown transport name is refused the same way.
    await assert.rejects(
      lookup(PHRASE, { transport: "job", deviceToken: DEVICE_TOKEN, fetchImpl }),
      (error) => error instanceof TypeError
    );
  });

  it("rejects a submit answer that is not a status document with a UUID jobId", async () => {
    // The submit answers 201/200 with JSON holding a UUID jobId; anything
    // else is a protocol error, and no events request follows it. Each case
    // also releases the attempt's key.
    const cases = [
      () => new Response("not json", { status: 201, headers: { "content-type": "application/json" } }),
      () => Response.json({ status: "queued" }, { status: 201 }), // no jobId at all
      () => Response.json({ ...JOB_SUBMIT, jobId: "not-a-uuid" }, { status: 201 }),
      () => new Response(null, { status: 204 }), // a 2xx the contract does not answer with
    ];
    for (const answer of cases) {
      const pending = { phrase: null, key: null };
      const { fetchImpl, calls } = fetchStub((url, init) =>
        init.method === "POST"
          ? Promise.resolve(answer())
          : Promise.resolve(sseBytesResponse(new Uint8Array()))
      );
      await assert.rejects(
        lookup(PHRASE, jobsOptions({ pending, fetchImpl })),
        (error) => {
          assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
          return true;
        }
      );
      assert.equal(calls.length, 1, "a broken submit answer reads no events");
      assert.equal(pending.key, null, "a protocol error releases the key");
    }
  });

  it("rejects a non-2xx events answer as a typed HTTP error and releases the key", async () => {
    // The events GET is refused like the submit: 410 job_expired (a purged
    // job, mvp-lookup-job-contract §6) is the typed HTTP error carrying the
    // envelope, and the finished attempt leaves no pending key.
    const pending = { phrase: null, key: null };
    const { fetchImpl, calls } = fetchStub((url, init) =>
      init.method === "POST"
        ? submittedResponse()
        : Promise.resolve(
            Response.json(
              {
                code: "job_expired",
                message: "This job's replay data has been removed. Look up the phrase again.",
                retryable: false,
              },
              { status: 410 }
            )
          )
    );
    await assert.rejects(
      lookup(PHRASE, jobsOptions({ pending, fetchImpl })),
      (error) => {
        assertTyped(error, "http", (e) => {
          assert.equal(e.status, 410);
          assert.equal(e.code, "job_expired");
          assert.equal(e.retryable, false);
        });
        return true;
      }
    );
    assert.equal(calls.length, 2);
    assert.equal(pending.key, null);
  });

  it("rejects a provider_uncertain stream error", async () => {
    // AC4: the terminal lookup_error of a job whose provider outcome is
    // unknown rejects with a StreamLookupError of that code.
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub((url, init) =>
      init.method === "POST" ? submittedResponse() : Promise.resolve(sseResponse(stream))
    );
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, jobsOptions({ fetchImpl, onEvent }));
    push(
      utf8(
        `event: accepted\ndata: {"jobId":"${JOB_ID}"}\n\n` +
          `event: lookup_error\ndata: {"code":"provider_uncertain","message":"The provider's outcome is unknown; the job could not be confirmed.","retryable":true}\n\n`
      )
    );
    close();
    await assert.rejects(
      done,
      (error) => {
        assertTyped(error, "stream_error", (e) => {
          assert.ok(e instanceof StreamLookupError);
          assert.equal(e.code, "provider_uncertain");
          assert.equal(e.retryable, true);
        });
        return true;
      }
    );
    assert.deepEqual(
      events.map(([name]) => name),
      ["accepted", "lookup_error"]
    );
    assert.equal(calls.length, 2, "the refused stream performed one submit and one GET");
  });

  it("accepts a stored complete after a preview on a recovered job stream", async () => {
    // The stream transport's rule — a "stored" complete cannot follow a
    // preview — is the stream's alone (#282): a job a client re-attaches to
    // may replay a preview it already saw and then complete from storage.
    const content = readJson("fake/make-mountain.json");
    const frames =
      `event: accepted\ndata: {"jobId":"${JOB_ID}"}\n\n` +
      `event: preview\ndata: ${JSON.stringify({
        meaning: content.meaning,
        language: "de",
        variant: content.targets[0].variants[0],
      })}\n\n` +
      `event: complete\ndata: ${JSON.stringify({
        card: {
          id: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45",
          revision: 1,
          updatedAt: "2026-12-11T10:05:00.412377Z",
          provenance: {
            origin: "generated",
            provider: "fake",
            model: "fake-deterministic",
            promptVersion: "poc-1",
          },
          content,
        },
        servedFrom: "stored",
      })}\n\n`;

    // The jobs transport delivers it and resolves with the stored card.
    const jobsCtl = controlledStream();
    const { stream: jobsStream, push: jobsPush, close: jobsClose } = jobsCtl;
    const { fetchImpl: jobsFetchImpl } = fetchStub((url, init) =>
      init.method === "POST"
        ? submittedResponse()
        : Promise.resolve(sseResponse(jobsStream))
    );
    const done = lookup(PHRASE, jobsOptions({ fetchImpl: jobsFetchImpl }));
    jobsPush(utf8(frames));
    jobsClose();
    const result = await done;
    assert.equal(result.servedFrom, "stored");

    // The very same order on the stream transport is still the protocol
    // error the stream's rule states.
    const streamCtl = controlledStream();
    const streamFetch = fetchStub(() => sseResponse(streamCtl.stream));
    const streamDone = lookup(PHRASE, { fetchImpl: streamFetch.fetchImpl });
    streamCtl.push(utf8(frames));
    streamCtl.close();
    await assert.rejects(
      streamDone,
      (error) => {
        assertTyped(error, "protocol");
        return true;
      }
    );
  });
});
