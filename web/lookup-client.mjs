// PhraseMatch browser lookup client (T-021).
//
// Delivers semantic lookup events to the browser as the backend sends them
// (docs/plan/poc-plan.md §4 SSE, §6 latency and failure handling).
//
//   lookup(phrase, {signal, onEvent, fetchImpl})
//
// POSTs the fixed Russian → German/English request to the relative
// /api/v1/lookups route with browser fetch (or an injected fetchImpl) and
// consumes the text/event-stream response:
//
// - onEvent(name, data) is called synchronously for every named frame as it
//   arrives, while the response is still open, with data parsed as JSON.
//   Unknown event names are delivered too, unvalidated (forward
//   compatibility). A frame is delivered only once its terminating blank
//   line has arrived; event data must be one JSON object, and a frame whose
//   data field is missing or empty rejects instead of vanishing (review
//   rounds 4–5), so an omitted `data:` on a terminal event cannot let a
//   later terminal resolve the lookup. The frame must also match §4's shape
//   of exactly one `event:` line and one `data:` line: the parser reports
//   both field counts and any other count rejects with ProtocolLookupError
//   before the payload is parsed, because a second `event:` line otherwise
//   overwrites the name and a second parseable `data:` line joins invisibly
//   (review round 8). Every contract event envelope is
//   validated against the schemas the contract tests compile before onEvent
//   sees it (review rounds 2–5), via validateEvent() of
//   web/contract-validate.mjs: `accepted` carries {requestId} as a UUID,
//   `preview` carries {meaning, language, variant} with the §3 field types,
//   `complete` is the closed shape {card, servedFrom} — the card passes
//   card.schema.json (UUID id, positive revision, RFC 3339 UTC updatedAt
//   with real calendar validity, seed or fully-specified generated
//   provenance, closed CardContent) and servedFrom is stored or generated,
//   with no extra field at the envelope level — and `lookup_error` is the
//   closed shape {code, message, retryable} with one of the contract's
//   stream-error codes (HTTP-only codes such as invalid_request are
//   rejected), a 1–500-character message and a boolean retryable (poc-plan
//   §4). Otherwise a ProtocolLookupError rejects.
// - Payload validation alone does not make a stream: the known-event sequence
//   is tracked and checked before onEvent is invoked (review round 7). §4's
//   order is exactly one `accepted`, first, and at most one `preview`, and a
//   `stored` complete — a stored hit sends no preview — may not follow one. A
//   known event before `accepted`, a second `accepted`, a second `preview` and
//   a stored completion after a preview each reject with ProtocolLookupError.
//   Unknown names take part in neither rule: they need no `accepted` before
//   them and do not count against the sequence around them, so forward
//   compatibility is untouched.
// - The first terminal event ends the lookup: `complete` resolves the
//   returned promise with the event payload ({card, servedFrom});
//   `lookup_error` rejects with a typed StreamLookupError. Frames after the
//   first terminal event are not delivered. A terminal frame truncated at
//   EOF (no blank line) is not a terminal event: the lookup is interrupted.
// - A successful response must be the response the SSE contract describes:
//   status 200 and media type text/event-stream, parameters such as
//   `charset=utf-8` allowed (review round 7). `response.ok` is not that test —
//   it is true for 201 and for a text/plain body, and a stored fixture served
//   as `201 text/plain` used to resolve — so any other 2xx or any other media
//   type cancels the body and rejects with ProtocolLookupError before any
//   event is delivered. A non-2xx response stays the typed HTTP error below.
// - Failures reject with distinct LookupError subtypes (see `type` below),
//   so callers can tell a typed HTTP error, a terminal stream error, EOF
//   before terminal, abort and timeout apart. Every exit path releases the
//   body reader and its lock and clears the deadline timer — including an
//   HTTP error body, which is read through the same registered reader so a
//   stalled or late 503 body is cancelled and released like any other (a
//   response that arrives after the lookup already settled is cancelled
//   too); each lookup performs at most one POST (no replay, no reconnect,
//   and fetch redirects are not followed, so a 307/308 cannot issue a
//   second POST).
// - The twelve-second request deadline (poc-plan §6) is enforced with a
//   timer across the whole exchange including body reads. The timer stays
//   ref'd so the deadline fires even when the event loop has nothing else
//   pending (an isolated stalled-body lookup must not exit early). The same
//   budget is rechecked on a monotonic clock after the fetch resolves, after
//   every body read, before every frame is delivered (review round 7), and on
//   the paths where the fetch or a body read rejects — before that failure
//   picks its fallback error, because a rejection that lands after the budget
//   was spent is the timeout it followed, not a transport or HTTP error
//   (review round 8): a timer callback runs only once the loop yields to it,
//   so a frame handed on by a busy onEvent handler, a read that completed or
//   failed just after the deadline, or a late `complete` would otherwise be
//   delivered past a budget §6 has already called spent.
//
// The durable job transport (#282, mvp-lookup-job-contract): with
// `transport: "jobs"` the same lookup runs as a durable job instead. One
// POST to JOBS_PATH carries the same request body plus the caller's device
// token (`Authorization: Bearer`), an `Idempotency-Key` and
// `Accept: application/json`; a 201 or 200 answer is the job's status
// document, of which only the UUID `jobId` is used, and any other answer —
// including a 409 lookup_in_progress refusal — is the typed HTTP error the
// envelope describes. The client then GETs JOBS_PATH/<jobId>/events with
// the same token and `Accept: text/event-stream` and consumes it exactly
// like the stream transport's response, with one shared deadline and
// AbortSignal across both requests, no retry and no reconnect. Two rules
// differ from the stream transport, both because a recovered job may send
// what a first run may not: a "stored" complete may follow a preview, and
// the attempt's Idempotency-Key is kept for a retry after a timeout, an
// abort, a transport failure or an EOF (owner decision "Q1 A": the retry
// re-attaches to the same job) and released after a terminal event, a
// non-2xx answer or a protocol error. The default transport stays
// "stream", so the page's POST /api/v1/lookups is untouched until a later
// ticket switches it over.
//
// This module is transport only: proxying, UI state and card rendering live
// elsewhere (T-015, T-020, T-022).

import { validateEvent } from "./contract-validate.mjs";
import { SseParser } from "./sse.mjs";

/** Relative lookup route (poc-plan §4); the browser resolves it against the page. */
export const LOOKUP_PATH = "/api/v1/lookups";

/**
 * Relative durable job route (#282, mvp-lookup-job-contract §2): the submit
 * POST and the events GET both sit under it. The browser resolves it
 * against the page, like LOOKUP_PATH.
 */
export const JOBS_PATH = "/api/v1/lookup-jobs";

/** Client request deadline in milliseconds (poc-plan §6: "Give the client twelve seconds"). */
export const REQUEST_DEADLINE_MS = 12_000;

/** Fixed request body shape: ru source, de then en targets, in that order. */
function lookupRequest(phrase) {
  return JSON.stringify({
    phrase,
    sourceLanguage: "ru",
    targetLanguages: ["de", "en"],
  });
}

/**
 * Base class of every failure this client reports. Discriminate with
 * `instanceof` or with the stable `type` string:
 *
 * - "http"         HttpLookupError        — response was not ok; carries the
 *                                           {code, message, retryable} JSON
 *                                           envelope fields when present.
 * - "transport"    TransportLookupError   — fetch or a body read threw.
 * - "stream_error" StreamLookupError      — terminal `lookup_error` event;
 *                                           carries code, message, retryable.
 * - "eof"          InterruptedLookupError — the stream ended before any
 *                                           terminal event (interrupted lookup).
 * - "abort"        AbortLookupError       — the caller's signal aborted.
 * - "timeout"      TimeoutLookupError     — the request deadline elapsed,
 *                                           whether the timer fired or a check
 *                                           on the monotonic clock saw the
 *                                           budget spent.
 * - "protocol"     ProtocolLookupError    — a frame carried a field count
 *                                           outside the contract's one-event
 *                                           one-data frame shape or an empty
 *                                           event name, its data was missing,
 *                                           not one JSON object, or violated
 *                                           its contract event schema
 *                                           (validateEvent) or the known-event
 *                                           sequence, or a 2xx response was
 *                                           not the contract's 200
 *                                           text/event-stream, or onEvent
 *                                           threw.
 */
export class LookupError extends Error {
  constructor(type, message, options) {
    super(message, options);
    this.name = new.target.name;
    this.type = type;
  }
}

export class HttpLookupError extends LookupError {
  constructor({ status, code, message, retryable, cause }) {
    super(
      "http",
      typeof message === "string" && message !== ""
        ? message
        : `Lookup request failed with HTTP ${status}.`,
      cause === undefined ? undefined : { cause }
    );
    this.status = status;
    this.code = typeof code === "string" ? code : null;
    this.retryable = typeof retryable === "boolean" ? retryable : null;
  }
}

export class TransportLookupError extends LookupError {
  constructor(message, options) {
    super("transport", message, options);
  }
}

export class StreamLookupError extends LookupError {
  constructor({ code, message, retryable }) {
    super("stream_error", typeof message === "string" ? message : "Lookup failed.", undefined);
    this.code = typeof code === "string" ? code : null;
    this.retryable = typeof retryable === "boolean" ? retryable : null;
  }
}

export class InterruptedLookupError extends LookupError {
  constructor(message = "The lookup stream ended before a terminal event.", options) {
    super("eof", message, options);
  }
}

export class AbortLookupError extends LookupError {
  constructor(message = "The lookup was cancelled.", options) {
    super("abort", message, options);
  }
}

export class TimeoutLookupError extends LookupError {
  constructor(message = "The lookup request deadline elapsed.", options) {
    super("timeout", message, options);
  }
}

export class ProtocolLookupError extends LookupError {
  constructor(message, options) {
    super("protocol", message, options);
  }
}

const TERMINAL_EVENTS = new Set(["complete", "lookup_error"]);

/**
 * The contract's UUID shape for a job id (mvp-lookup-job-contract §2). The
 * submit's status document is only usable when its jobId has this shape;
 * anything else is a protocol error, because the events route is built
 * from the id.
 */
const UUID_PATTERN =
  /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;

/**
 * The module-level pending attempt for the jobs transport (owner decision
 * "Q1 A" on #152): the last submitted phrase and its Idempotency-Key, in
 * memory only — nothing here survives a page load, and a key that outlives
 * its job is simply spent server-side. A jobs lookup that omits
 * `options.pending` uses this; the key is reused when the same phrase
 * follows an unfinished attempt and released when the attempt finished or
 * was refused (see releasePendingKey below).
 */
const defaultPending = { phrase: null, key: null };

/** The event names this client knows, i.e. the ones §4 orders (poc-plan §4). */
const KNOWN_EVENTS = new Set(["accepted", "preview", "complete", "lookup_error"]);

/** The one media type the lookup response is specified to carry (poc-plan §4). */
const SSE_MEDIA_TYPE = "text/event-stream";

function isJsonObject(value) {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/**
 * True when a `content-type` value names the SSE media type. Parameters are
 * part of the header but not part of the type, so `text/event-stream;
 * charset=utf-8` is the contract's stream and a value with no parameters is
 * one too; a media type comparison is case-insensitive (RFC 9110 §8.3.1), so
 * only the type/subtype before the first `;` is compared. Anything else is
 * not an event stream: another type, a value that names no type at all, a
 * missing header, a non-string.
 */
function isEventStreamMediaType(headerValue) {
  if (typeof headerValue !== "string") return false;
  const [mediaType] = headerValue.split(";");
  return mediaType.trim().toLowerCase() === SSE_MEDIA_TYPE;
}

/**
 * The monotonic millisecond clock the request deadline is measured on:
 * `performance.now()` wherever the Performance API exists (every browser page
 * and extension context, every supported Node), `Date.now()` where it does not.
 * §6's deadline is a budget of elapsed time, which is exactly what a monotonic
 * clock measures and what a wall clock only approximates: an NTP correction can
 * make the same exchange read as expired or unexpired depending on which clock
 * timed it.
 */
function monotonicNow() {
  const performance = globalThis.performance;
  return typeof performance?.now === "function" ? performance.now() : Date.now();
}

/**
 * The §4 rules for the order of known events, applied to the frame about to be
 * delivered: `accepted` exactly once and before every other known event,
 * `preview` at most once, and no stored completion after a preview, because a
 * stored hit goes straight from `accepted` to `complete` and never previews
 * (contract/fixtures/wire/stored.sse). A violation returns the message it is
 * rejected with; a frame that passes is recorded here, which is what makes the
 * check and the tracking one decision rather than two that can drift apart.
 *
 * Unknown names take part in neither rule. They need no `accepted` before them
 * and they do not count against the sequence around them, so forward
 * compatibility (§4: a name outside the contract must not break a lookup) does
 * not depend on this client recognising every name it may meet.
 *
 * The stored-after-preview rule applies to the stream transport only
 * (#282): a job that a client re-attaches to may replay a preview it had
 * already seen and then a stored completion, so a recovered job's stream is
 * checked with `storedAfterPreviewAllowed` and keeps the rest of the order.
 */
function checkKnownEventSequence(seen, event, payload, { storedAfterPreviewAllowed = false } = {}) {
  if (!KNOWN_EVENTS.has(event)) return null;
  if (event === "accepted") {
    if (seen.accepted) {
      return 'The "accepted" event arrived twice; a lookup stream sends it once, first.';
    }
    seen.accepted = true;
    return null;
  }
  if (!seen.accepted) {
    return `The "${event}" event arrived before the "accepted" event that opens the stream.`;
  }
  if (event === "preview") {
    if (seen.preview) {
      return 'The "preview" event arrived twice; a lookup stream sends at most one preview.';
    }
    seen.preview = true;
    return null;
  }
  if (
    event === "complete" &&
    payload?.servedFrom === "stored" &&
    seen.preview &&
    !storedAfterPreviewAllowed
  ) {
    return 'A "stored" complete cannot follow a preview: a stored hit sends no preview.';
  }
  return null;
}

/**
 * Cancel a response body whose lookup already settled (review round 2), so
 * a late 200/503 body is not left open. A response with no cancellable body
 * is already gone; cancel() failures on an already-closed stream are noise.
 */
function cancelResponseBody(response) {
  try {
    const body = response?.body;
    if (body != null && typeof body.cancel === "function") {
      Promise.resolve(body.cancel()).catch(() => {});
    }
  } catch {
    // Nothing cancellable left on this response.
  }
}

/**
 * Run one lookup and resolve with the `complete` event payload
 * ({card, servedFrom}); reject with a LookupError subtype on any failure.
 *
 * @param {string} phrase Russian source phrase (1–160 characters per contract).
 * @param {object} [options]
 * @param {AbortSignal} [options.signal] Cancels the request; aborted work
 *   stops delivering events and releases the body reader.
 * @param {(name: string, data: any) => void} [options.onEvent] Receives every
 *   named event synchronously as it arrives, including unknown names. The
 *   terminal payloads (`complete`'s {card, servedFrom} and `lookup_error`'s
 *   {code, message, retryable}) are mutable deep copies. Callers can mutate
 *   these copies during the callback or later without affecting settlement.
 *   All other frames deliver the payload as parsed.
 * @param {typeof fetch} [options.fetchImpl=globalThis.fetch] Injected fetch
 *   (tests, proxy). Exactly one POST is performed per lookup.
 * @param {number} [options.deadlineMs=REQUEST_DEADLINE_MS] Request deadline;
 *   the default is the contract's twelve seconds.
 * @param {() => number} [options.nowImpl=monotonicNow] Injected monotonic
 *   millisecond clock (tests, embedding). The deadline is measured on it as
 *   elapsed time, which is the same seam the backend service injects its
 *   monotonic reading through: an injected clock turns "the budget was spent"
 *   into a value a test sets rather than a race against a timer.
 * @param {"stream" | "jobs"} [options.transport="stream"] Which transport
 *   carries the lookup (#282). "stream" is the request-tied POST to
 *   LOOKUP_PATH; "jobs" submits a durable job to JOBS_PATH and reads its
 *   events, as the module header describes.
 * @param {string} [options.deviceToken] The installation's device token,
 *   sent as a Bearer credential on every job call. Required for the jobs
 *   transport; a jobs lookup without one rejects with a TypeError.
 * @param {{phrase: string|null, key: string|null}} [options.pending]
 *   The mutable pending attempt the jobs transport keeps its
 *   Idempotency-Key in. Omitting it uses the module-level default, which
 *   is memory only. The stream transport never reads or writes it.
 * @returns {Promise<{card: object, servedFrom: "stored" | "generated"}>}
 */
export function lookup(phrase, options = {}) {
  const {
    signal,
    onEvent,
    fetchImpl = globalThis.fetch,
    deadlineMs = REQUEST_DEADLINE_MS,
    nowImpl = monotonicNow,
    transport = "stream",
    deviceToken,
    pending = defaultPending,
  } = options;

  if (typeof phrase !== "string" || phrase.trim() === "") {
    return Promise.reject(new TypeError("phrase must be a non-empty string"));
  }
  if (typeof fetchImpl !== "function") {
    return Promise.reject(new TypeError("fetchImpl must be a function"));
  }
  if (typeof nowImpl !== "function") {
    return Promise.reject(new TypeError("nowImpl must be a function"));
  }
  if (transport !== "stream" && transport !== "jobs") {
    return Promise.reject(new TypeError(`transport must be "stream" or "jobs", not ${String(transport)}`));
  }
  if (transport === "jobs" && (typeof deviceToken !== "string" || deviceToken === "")) {
    return Promise.reject(new TypeError("deviceToken is required for the jobs transport"));
  }

  // Already-cancelled work performs no POST at all ("at most one POST").
  if (signal?.aborted === true) {
    return Promise.reject(new AbortLookupError(undefined, { cause: signal.reason }));
  }

  // The jobs transport's Idempotency-Key (owner decision "Q1 A"): the last
  // attempt's key is reused when the same phrase follows an unfinished
  // attempt — a timeout, an abort, a transport failure or an EOF — so the
  // retry re-attaches to the same job instead of starting a second
  // generation; any other start generates a fresh key. The attempt is
  // recorded before its POST goes out, so even a request that never landed
  // leaves its key for the retry. The stream transport does not use it.
  const jobsTransport = transport === "jobs";
  let attemptKey = null;
  if (jobsTransport) {
    if (
      isJsonObject(pending) &&
      pending.phrase === phrase &&
      typeof pending.key === "string" &&
      pending.key !== ""
    ) {
      attemptKey = pending.key;
    } else {
      attemptKey = globalThis.crypto.randomUUID();
      if (isJsonObject(pending)) {
        pending.phrase = phrase;
        pending.key = attemptKey;
      }
    }
  }

  /**
   * Release this attempt's key from `pending`, but only while `pending`
   * still holds this attempt's key — a later attempt may already have
   * replaced it. Called when the attempt finished or was refused: the
   * `complete` terminal (error === null), a terminal `lookup_error`, a
   * non-2xx answer or a protocol error. Those are finished or refused
   * attempts, and the next lookup of the phrase starts a new job with a
   * new key. Unfinished attempts — timeout, abort, transport failure, EOF —
   * keep their key for the retry that re-attaches to the job.
   */
  function releasePendingKey(error) {
    if (!jobsTransport || !isJsonObject(pending) || pending.key !== attemptKey) return;
    if (
      error === null ||
      error instanceof HttpLookupError ||
      error instanceof ProtocolLookupError ||
      error instanceof StreamLookupError
    ) {
      pending.key = null;
      pending.phrase = null;
    }
  }

  const controller = new AbortController();
  let reader = null;
  let finished = false;
  let settle = null;
  const done = new Promise((resolve, reject) => {
    settle = { resolve, reject };
  });
  // Prevent an unused floating rejection if the caller never attaches a
  // handler before the promise settles (the caller still sees the rejection).
  done.catch(() => {});

  // The §4 known-event sequence as it has arrived so far. Checked and updated
  // in handleFrame, before onEvent is invoked, so a caller never sees a frame
  // the sequence had already made impossible (review round 7).
  const seenEvents = { accepted: false, preview: false };

  const parser = new SseParser((frame) => handleFrame(frame));

  // Release the reader held in the shared cleanup slot: cancel() closes the
  // stream but leaves stream.locked true, so the lock is released too and
  // every exit frees the reader completely (review round 1). The jobs
  // transport's submit → events handoff releases the same way (review T2),
  // before the events reader takes the slot.
  function releaseRegisteredReader() {
    const pendingReader = reader;
    reader = null;
    if (!pendingReader) return;
    pendingReader.cancel().catch(() => {});
    try {
      pendingReader.releaseLock();
    } catch {
      // The lock was already released; nothing left to free.
    }
  }

  // Single exit path: stop the clock, detach the signal, abort the fetch,
  // release the body reader on every exit, and settle exactly once.
  function finish(error, value) {
    if (finished) return false;
    finished = true;
    // The jobs transport's key policy rides the single exit: a finished or
    // refused attempt releases its key, an unfinished one keeps it.
    releasePendingKey(error);
    clearTimeout(deadlineTimer);
    signal?.removeEventListener("abort", onExternalAbort);
    releaseRegisteredReader();
    controller.abort();
    if (error) settle.reject(error);
    else settle.resolve(value);
    return true;
  }

  // §6's budget, measured as elapsed time from this monotonic reading. The
  // timer below and deadlineExpired() count from one start on one clock, so the
  // two ways the deadline is enforced cannot disagree about when it passed, and
  // measuring the difference from the start keeps the check independent of where
  // that clock happened to start.
  const deadlineStartedAtMs = nowImpl();

  /** True once this lookup has spent its budget, whether or not the timer ran. */
  function deadlineExpired() {
    return nowImpl() - deadlineStartedAtMs >= deadlineMs;
  }

  // The timer stays ref'd (no unref): a stalled-body lookup with an otherwise
  // idle event loop must still reach its deadline instead of exiting early
  // (review round 1). finish() clears it on every exit, so nothing lingers.
  //
  // The timer covers a stream that stops delivering; it cannot cover one that
  // keeps delivering, because a timer callback runs only once the current task
  // yields. A frame handed on by an onEvent handler that held the loop, or a
  // read that completed a moment after the deadline, is therefore checked
  // against deadlineExpired() where it is met — after the fetch, after each
  // body read, and before each frame is delivered (review round 7).
  const deadlineTimer = setTimeout(() => {
    finish(new TimeoutLookupError());
  }, deadlineMs);

  function onExternalAbort() {
    finish(new AbortLookupError(undefined, { cause: signal.reason }));
  }
  signal?.addEventListener("abort", onExternalAbort, { once: true });

  function handleFrame({ event, data, eventCount, dataCount }) {
    // Aborted, timed-out or already-terminalled lookups stop delivering.
    if (finished) return;
    // A frame is delivered only while the lookup still has budget. The timer
    // could not have run to reach this point — the code that produced this
    // frame is what has been running instead — so the deadline is asked here,
    // on the monotonic clock it was set from (review round 7). A `complete`
    // delivered after the budget was spent would resolve a lookup §6 has
    // already called timed out.
    if (deadlineExpired()) {
      finish(new TimeoutLookupError());
      return;
    }
    // The §4 frame rule is exactly one `event:` line and one `data:` line,
    // as the fixture checker reads it. The parser's {event, data} pair alone
    // cannot show a violation — a second `event:` line overwrites the name
    // and a second `data:` line joins invisibly into the payload — so the
    // parser reports the counts and they are enforced before the frame is
    // parsed or delivered: a terminal frame with two event names must not
    // resolve the lookup under whichever name the overwrite happened to
    // leave (review round 8).
    if (eventCount !== 1 || dataCount !== 1) {
      finish(
        new ProtocolLookupError(
          `A "${event}" event frame must carry exactly one event field and one data field; ` +
            `it carried ${eventCount} event field(s) and ${dataCount} data field(s).`
        )
      );
      return;
    }
    // An `event:` line with an empty value names no event (review round 9):
    // the frame cannot be matched to a contract event or a forward-compatible
    // unknown one, and delivering it under the parser's default name would let
    // a malformed frame reach onEvent. Reject it before the payload is parsed,
    // so an explicitly empty event name on a terminal frame ends the lookup
    // instead of leaving it open for a later terminal to resolve. A data-only
    // frame already failed the count guard above, so this name is only ever
    // seen with an `event:` line present.
    if (event === "") {
      finish(new ProtocolLookupError("A lookup event frame must have a non-empty event name."));
      return;
    }
    // A frame closed by a blank line whose data field is missing or empty
    // (review rounds 4–5) carries no payload: reject it here instead of
    // letting the frame disappear, so an omitted `data:` on a terminal
    // event cannot let a later terminal resolve the lookup.
    if (data === "") {
      finish(new ProtocolLookupError(`The "${event}" event frame carried no data.`));
      return;
    }
    let payload;
    try {
      payload = JSON.parse(data);
    } catch (cause) {
      finish(new ProtocolLookupError("A lookup event carried malformed JSON data.", { cause }));
      return;
    }
    // Validate the payload before onEvent sees it and before a terminal event
    // can resolve or reject (review rounds 1–5): every frame carries one
    // JSON object, and every contract event envelope (accepted, preview,
    // complete, lookup_error) is validated against the schemas the contract
    // tests compile — the closed complete shape rejects extra fields, and
    // the closed lookup_error shape rejects an empty message and the
    // HTTP-only codes such as invalid_request. Unknown event names have no
    // schema and pass through unvalidated (forward compatibility).
    if (!isJsonObject(payload)) {
      finish(new ProtocolLookupError("A lookup event carried JSON data that was not one object."));
      return;
    }
    if (!validateEvent(event, payload)) {
      finish(
        new ProtocolLookupError(
          `The "${event}" event carried a payload that violates the contract.`
        )
      );
      return;
    }
    // A contract-shaped payload in an order the contract does not send is still
    // a broken stream (review round 7): a `complete` without its `accepted`
    // would resolve a lookup whose request the client never saw accepted, and a
    // second preview would leave a caller holding two candidate renderings. The
    // sequence is checked here, before onEvent, so no caller has to defend
    // against a frame this client already knew was impossible. The
    // stored-after-preview rule is the stream transport's alone (#282): a
    // recovered job may replay a preview and then complete from storage.
    const sequenceViolation = checkKnownEventSequence(seenEvents, event, payload, {
      storedAfterPreviewAllowed: jobsTransport,
    });
    if (sequenceViolation !== null) {
      finish(new ProtocolLookupError(sequenceViolation));
      return;
    }
    // The budget is asked once more, after validation and immediately before
    // the frame reaches onEvent or the terminal settle: parsing and schema
    // validation cost time, and a frame this lookup cannot afford to deliver
    // must not be delivered just because its clock check happened before the
    // validation burned the rest (review round 8).
    if (deadlineExpired()) {
      finish(new TimeoutLookupError());
      return;
    }
    // Settle from the validated terminal payload by giving onEvent a copy.
    const terminal = TERMINAL_EVENTS.has(event);
    if (typeof onEvent === "function") {
      try {
        onEvent(event, terminal ? structuredClone(payload) : payload);
      } catch (cause) {
        finish(
          cause instanceof LookupError
            ? cause
            : new ProtocolLookupError("The onEvent handler failed.", { cause })
        );
        return;
      }
    }
    if (!terminal) return;
    if (event === "complete") {
      finish(null, payload);
    } else {
      finish(
        new StreamLookupError({ code: payload?.code, message: payload?.message, retryable: payload?.retryable })
      );
    }
  }

  /**
   * Read a whole non-stream response body through the registered reader, so
   * the shared cleanup in finish() cancels and releases it on every exit —
   * a stalled or late body cannot hold the lock or the stream open past the
   * deadline (review round 2). Returns the decoded text; whatever was read
   * by the time the lookup settled. The budget covers the body too: a body
   * that trickles in past the deadline is a lookup that timed out (review
   * round 7), and one that fails after it is the timeout it represents
   * (review round 8).
   *
   * Returns `{text, failed}`: a body read that rejects within budget reports
   * `failed: true` alongside whatever text arrived, so the caller decides
   * what the failure means — an HTTP error body keeps its status-alone
   * fallback, while a 200/201 submit body that never finished arriving is a
   * transport failure, not a malformed document (review T1).
   */
  async function readBodyText(response) {
    let text = "";
    let failed = false;
    const body = response.body;
    if (body != null && typeof body.getReader === "function") {
      reader = body.getReader();
      const bodyDecoder = new TextDecoder();
      for (;;) {
        if (finished) break;
        let read;
        try {
          read = await reader.read();
        } catch {
          // The caller's typed fallback (an HTTP error or a protocol error)
          // still answers within budget; the finished check below keeps it
          // from settling over a timeout that landed first. A read that
          // fails within budget is reported to the caller as `failed`
          // instead of being silently reduced to partial text.
          if (finished) break;
          if (deadlineExpired()) finish(new TimeoutLookupError());
          else failed = true;
          break;
        }
        if (deadlineExpired()) {
          finish(new TimeoutLookupError());
          break;
        }
        if (read.done) break;
        text += bodyDecoder.decode(read.value, { stream: true });
      }
      if (!finished) text += bodyDecoder.decode();
    }
    return { text, failed };
  }

  /**
   * Settle a non-2xx answer as the typed HTTP error it is: the
   * {code, message, retryable} JSON envelope (poc-plan §4) when the body
   * parses, and the status alone otherwise. Both transports use this for
   * every request they make — the stream's single POST and the jobs
   * transport's submit and events GET alike.
   */
  async function rejectWithHttpError(response) {
    // A failed read here leaves the status-alone fallback below: the HTTP
    // error is the answer either way, envelope or not.
    const { text } = await readBodyText(response);
    if (finished) return;
    let envelope;
    try {
      envelope = JSON.parse(text);
    } catch {
      envelope = undefined;
    }
    // finish() cancels and releases the reader readBodyText registered, so
    // the lock is freed even after a clean end-of-body.
    finish(
      new HttpLookupError({
        status: response.status,
        code: envelope?.code,
        message: envelope?.message,
        retryable: envelope?.retryable,
      })
    );
  }

  /**
   * Consume an event-stream body: the read loop both transports share. The
   * caller has already checked its response and installed `reader`; every
   * exit path releases it through finish() as always.
   */
  async function consumeEventFrames() {
    for (;;) {
      if (finished) break;
      let read;
      try {
        read = await reader.read();
      } catch (cause) {
        // A rejected read picks its error by the budget, not by reflex: a
        // read that fails after the deadline was spent is a timed-out
        // lookup, exactly like a read that completes after it (review
        // round 8). The timer could not have run — this rejection is what
        // woke the loop — so the monotonic clock answers here too.
        if (finished) break;
        if (deadlineExpired()) finish(new TimeoutLookupError());
        else finish(new TransportLookupError("The lookup stream failed.", { cause }));
        break;
      }
      // The read that a stalled stream finally answered is checked the same
      // way: bytes that arrive after the budget was spent cannot complete a
      // lookup §6 has already timed out (review round 7).
      if (deadlineExpired()) {
        finish(new TimeoutLookupError());
        break;
      }
      if (read.done) {
        // Let the parser flush its decoder tail and process a final
        // unterminated line. A frame whose blank line never arrived is
        // dropped, so a terminal event truncated at EOF leaves the lookup
        // interrupted rather than resolving.
        try {
          parser.end();
        } catch (cause) {
          finish(
            cause instanceof LookupError
              ? cause
              : new TransportLookupError("The lookup stream ended unexpectedly.", { cause })
          );
          break;
        }
        if (!finished) finish(new InterruptedLookupError());
        break;
      }
      try {
        parser.push(read.value);
      } catch (cause) {
        finish(
          cause instanceof LookupError
            ? cause
            : new ProtocolLookupError("A lookup event could not be decoded.", { cause })
        );
        break;
      }
      // A terminal event, abort or timeout inside handleFrame ends the loop.
    }
  }

  /**
   * The jobs transport (#282): submit the same request body to JOBS_PATH
   * with the device token and this attempt's Idempotency-Key, keep the
   * accepted job's UUID, then read its events. One deadline and one
   * AbortSignal cover both requests; there is no retry and no reconnect.
   */
  async function runJobsExchange() {
    // Submit. The answer is the job's status document, of which only the
    // UUID jobId is used; a 201 creates the job and a 200 is the
    // idempotent replay of one this key already created.
    let submitResponse;
    try {
      submitResponse = await fetchImpl(JOBS_PATH, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Accept: "application/json",
          Authorization: `Bearer ${deviceToken}`,
          "Idempotency-Key": attemptKey,
        },
        body: lookupRequest(phrase),
        // The same single-request policy as the stream transport: never
        // follow a 307/308 into a second request.
        redirect: "manual",
        signal: controller.signal,
      });
    } catch (cause) {
      if (finished) return;
      if (deadlineExpired()) {
        finish(new TimeoutLookupError());
        return;
      }
      // A submit that never landed leaves its key in pending: the retry of
      // the same phrase re-attaches to whatever the server did with it.
      finish(new TransportLookupError("The job submission could not be sent.", { cause }));
      return;
    }
    if (finished) {
      // The lookup already settled (abort/timeout) while the submit was in
      // flight: cancel the late response body so it is not left open.
      cancelResponseBody(submitResponse);
      return;
    }
    if (deadlineExpired()) {
      cancelResponseBody(submitResponse);
      finish(new TimeoutLookupError());
      return;
    }

    if (!submitResponse.ok) {
      // A refusal before admission (409 lookup_in_progress, 401, 403, 409
      // idempotency_conflict, 429, 503 …): the typed HTTP error carrying
      // the envelope, and no events request is ever made.
      await rejectWithHttpError(submitResponse);
      return;
    }
    if (submitResponse.status !== 200 && submitResponse.status !== 201) {
      // A 2xx the contract does not answer a submit with is a protocol
      // failure: the lookup never began.
      cancelResponseBody(submitResponse);
      finish(
        new ProtocolLookupError(
          `The job submission answered HTTP ${submitResponse.status} instead of 200 or 201.`
        )
      );
      return;
    }

    const { text: submitText, failed: submitReadFailed } = await readBodyText(submitResponse);
    if (finished) return;
    if (submitReadFailed) {
      // The 201/200 headers landed but the status body never finished
      // arriving (review T1): the job may already be admitted and running,
      // so this is a transport failure, not a malformed document. The
      // attempt is unfinished and its key stays for the retry that
      // re-attaches to the same job.
      finish(
        new TransportLookupError(
          "The job submission's status document could not be read."
        )
      );
      return;
    }
    let statusDocument;
    try {
      statusDocument = JSON.parse(submitText);
    } catch {
      statusDocument = undefined;
    }
    if (
      !isJsonObject(statusDocument) ||
      typeof statusDocument.jobId !== "string" ||
      !UUID_PATTERN.test(statusDocument.jobId)
    ) {
      finish(
        new ProtocolLookupError(
          "The job submission did not answer with a JSON status document carrying a UUID jobId."
        )
      );
      return;
    }
    const jobId = statusDocument.jobId;

    // The submit body was read to completion, but its reader still holds
    // the shared cleanup slot and its lock (review T2): release it here so
    // every successful handoff leaves the submit body fully released,
    // rather than locked until the events reader overwrites the slot.
    releaseRegisteredReader();

    // Replay: one GET of the job's events with the same device token. No
    // Last-Event-ID and no reconnect are in this ticket's scope; a stream
    // that ends before its terminal is the interrupted-lookup case, and
    // the retry re-attaches through the same idempotency key.
    let eventsResponse;
    try {
      eventsResponse = await fetchImpl(`${JOBS_PATH}/${jobId}/events`, {
        method: "GET",
        headers: {
          Accept: "text/event-stream",
          Authorization: `Bearer ${deviceToken}`,
        },
        redirect: "manual",
        signal: controller.signal,
      });
    } catch (cause) {
      if (finished) return;
      if (deadlineExpired()) {
        finish(new TimeoutLookupError());
        return;
      }
      finish(new TransportLookupError("The job's events could not be read.", { cause }));
      return;
    }
    if (finished) {
      cancelResponseBody(eventsResponse);
      return;
    }
    if (deadlineExpired()) {
      cancelResponseBody(eventsResponse);
      finish(new TimeoutLookupError());
      return;
    }

    if (!eventsResponse.ok) {
      await rejectWithHttpError(eventsResponse);
      return;
    }

    // The events answer is the same response the SSE contract describes:
    // status 200 and media type text/event-stream, parameters allowed, as
    // in the stream transport (review round 7).
    const contentType =
      typeof eventsResponse.headers?.get === "function"
        ? eventsResponse.headers.get("content-type")
        : null;
    if (eventsResponse.status !== 200 || !isEventStreamMediaType(contentType)) {
      cancelResponseBody(eventsResponse);
      finish(
        new ProtocolLookupError(
          `The job event stream was not an event stream: HTTP ${eventsResponse.status} ` +
            `with content-type ${contentType ?? "missing"}.`
        )
      );
      return;
    }

    const body = eventsResponse.body;
    if (body == null || typeof body.getReader !== "function") {
      // A 200 event stream with no body is an immediate EOF: interrupted
      // before terminal.
      finish(new InterruptedLookupError());
      return;
    }
    reader = body.getReader();
    await consumeEventFrames();
  }

  (async () => {
    if (jobsTransport) {
      await runJobsExchange();
      // The async wrapper must NOT return `done`: an async function adopts
      // a returned promise, so a rejection would surface twice.
      return;
    }
    let response;
    try {
      response = await fetchImpl(LOOKUP_PATH, {
        method: "POST",
        headers: { "Content-Type": "application/json", Accept: "text/event-stream" },
        body: lookupRequest(phrase),
        // Single-POST policy: never follow a 307/308 into a second POST
        // (review round 1). A redirect response is a typed HTTP error.
        redirect: "manual",
        signal: controller.signal,
      });
    } catch (cause) {
      // An abort/timeout that landed while the POST was in flight already
      // settled; its fetch rejection is expected noise. A POST that instead
      // fails after the budget was spent is the timeout that budget
      // represents, not a transport error: the deadline timer could not have
      // run, because this rejection is what woke the loop (review round 8).
      if (finished) return;
      if (deadlineExpired()) {
        finish(new TimeoutLookupError());
        return;
      }
      finish(
        new TransportLookupError("The lookup request could not be sent.", { cause })
      );
      return;
    }
    if (finished) {
      // The lookup already settled (abort/timeout) while the POST was in
      // flight: cancel the late response body so it is not left open
      // (review round 2), then drop the response on the floor.
      cancelResponseBody(response);
      return;
    }
    // A response that arrives after the budget was spent is a timed-out
    // lookup, not a response to be interpreted: the timer could not have run
    // while the fetch was the thing holding the loop, so the budget is asked
    // of the monotonic clock here too (review round 7).
    if (deadlineExpired()) {
      cancelResponseBody(response);
      finish(new TimeoutLookupError());
      return;
    }

    if (!response.ok) {
      // Pre-stream errors use the {code, message, retryable} JSON envelope
      // (poc-plan §4), read through the registered reader so the shared
      // cleanup in finish() cancels and releases the body on every exit;
      // an unparseable or failed error body still yields a typed HTTP error.
      await rejectWithHttpError(response);
      return;
    }

    // An ok response is only this contract's response if it is the response the
    // SSE contract describes: status 200 and media type text/event-stream,
    // parameters such as `charset=utf-8` allowed (review round 7). `response.ok`
    // is not that test — it is true for 201, and true for a text/plain body — so
    // a stored fixture served as `201 text/plain` used to resolve as though it
    // had streamed a card. A mismatch cancels the body and rejects with
    // ProtocolLookupError without parsing it or delivering an event: the lookup
    // never began, so this is a protocol failure and not a lookup failure. A
    // non-2xx response is the typed HTTP error above, which this does not touch.
    const contentType =
      typeof response.headers?.get === "function" ? response.headers.get("content-type") : null;
    if (response.status !== 200 || !isEventStreamMediaType(contentType)) {
      cancelResponseBody(response);
      finish(
        new ProtocolLookupError(
          `The lookup response was not an event stream: HTTP ${response.status} ` +
            `with content-type ${contentType ?? "missing"}.`
        )
      );
      return;
    }

    const body = response.body;
    if (body == null || typeof body.getReader !== "function") {
      // A 200 event stream with no body is an immediate EOF: interrupted
      // before terminal.
      finish(new InterruptedLookupError());
      return;
    }
    reader = body.getReader();
    await consumeEventFrames();
    // The async wrapper must NOT return `done`: an async function adopts a
    // returned promise, so a rejection would surface twice and the wrapper's
    // own promise would float unhandled.
  })().catch((cause) => {
    // An unexpected throw still settles the lookup instead of hanging it;
    // finish() ignores the error if another path already settled.
    finish(new TransportLookupError("The lookup request failed unexpectedly.", { cause }));
  });

  return done;
}
