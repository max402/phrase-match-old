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
// This module is transport only: proxying, UI state and card rendering live
// elsewhere (T-015, T-020, T-022).

import { validateEvent } from "./contract-validate.mjs";
import { SseParser } from "./sse.mjs";

/** Relative lookup route (poc-plan §4); the browser resolves it against the page. */
export const LOOKUP_PATH = "/api/v1/lookups";

/** Relative lookup-job submit route (#398); the events route is `${LOOKUP_JOBS_PATH}/{jobId}/events`. */
export const LOOKUP_JOBS_PATH = "/api/v1/lookup-jobs";

/** The UUID shape a job id and a job `accepted` frame must carry (#398). */
const UUID_PATTERN = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;

/**
 * The default idempotency-key store for the jobs transport (#398), shared
 * across lookups so a retry of a phrase reuses the key of its unfinished
 * attempt. Callers may inject their own Map via the `pending` option.
 */
const defaultPending = new Map();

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
 */
function checkKnownEventSequence(seen, event, payload, { allowStoredAfterPreview = false } = {}) {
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
  // The jobs transport (#398) is the exception: a stored job previews before
  // its stored complete, so the rule does not apply there.
  if (event === "complete" && payload?.servedFrom === "stored" && seen.preview && !allowStoredAfterPreview) {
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
 * @param {"stream" | "jobs"} [options.transport="stream"] The wire shape.
 *   "stream" is the single POST to /api/v1/lookups above; "jobs" (#398)
 *   submits to POST /api/v1/lookup-jobs with an Idempotency-Key and a
 *   Bearer device token — plus the account credential on the submit only,
 *   when one is live — then consumes GET /api/v1/lookup-jobs/{jobId}/events
 *   under the same deadline. The jobs `accepted` frame carries `{jobId}`
 *   and a stored complete may follow a preview. A 401 on the submit while
 *   the account header was sent reports the credential to
 *   `onAccountRejected` once and is not resubmitted.
 * @param {string} [options.deviceToken] The 64-hex device token, required
 *   for the jobs transport; sent as `Authorization: Bearer` on both calls.
 * @param {string|null} [options.accountCredential] The live account
 *   credential read at submit time; a non-empty string is sent as
 *   `X-Session-Credential` on the submit only. Anything else — null,
 *   undefined, an empty string or a non-string — submits anonymously.
 * @param {(credential: string) => void} [options.onAccountRejected] Called
 *   once with the credential sent on a submit answered 401.
 * @param {Map<string, string>} [options.pending] Idempotency-key store for
 *   the jobs transport, keyed by phrase; defaults to a module-level Map.
 *   A key is retained while its attempt is unfinished and retired on a
 *   terminal event or any non-2xx response.
 * @param {number} [options.deadlineMs=REQUEST_DEADLINE_MS] Request deadline;
 *   the default is the contract's twelve seconds.
 * @param {() => number} [options.nowImpl=monotonicNow] Injected monotonic
 *   millisecond clock (tests, embedding). The deadline is measured on it as
 *   elapsed time, which is the same seam the backend service injects its
 *   monotonic reading through: an injected clock turns "the budget was spent"
 *   into a value a test sets rather than a race against a timer.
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
    accountCredential,
    onAccountRejected,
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
    return Promise.reject(new TypeError('transport must be "stream" or "jobs"'));
  }
  if (transport === "jobs" && (typeof deviceToken !== "string" || deviceToken === "")) {
    return Promise.reject(new TypeError("deviceToken must be a non-empty string for the jobs transport"));
  }
  if (!(pending instanceof Map)) {
    return Promise.reject(new TypeError("pending must be a Map"));
  }
  const jobs = transport === "jobs";

  // Already-cancelled work performs no POST at all ("at most one POST").
  if (signal?.aborted === true) {
    return Promise.reject(new AbortLookupError(undefined, { cause: signal.reason }));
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

  // The idempotency key of the in-flight jobs attempt, when any; set by the
  // submit and retired on a terminal event or any non-2xx response (#398).
  let pendingKey = null;

  const parser = new SseParser((frame) => handleFrame(frame));

  // Single exit path: stop the clock, detach the signal, abort the fetch,
  // release the body reader on every exit, and settle exactly once.
  function finish(error, value) {
    if (finished) return false;
    finished = true;
    clearTimeout(deadlineTimer);
    signal?.removeEventListener("abort", onExternalAbort);
    const pendingReader = reader;
    reader = null;
    if (pendingReader) {
      // cancel() closes the stream but leaves stream.locked true; release the
      // lock too so every exit frees the reader completely (review round 1).
      pendingReader.cancel().catch(() => {});
      try {
        pendingReader.releaseLock();
      } catch {
        // The lock was already released; nothing left to free.
      }
    }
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
    // A jobs stream's opening frame names the submitted job (#398), not a
    // request: exactly {jobId} as a UUID. The shared accepted schema also
    // accepts {requestId}, which is the stream transport's shape, so the
    // jobs shape is checked here rather than through validateEvent.
    if (jobs && event === "accepted") {
      const keys = Object.keys(payload);
      if (keys.length !== 1 || keys[0] !== "jobId" || typeof payload.jobId !== "string" || !UUID_PATTERN.test(payload.jobId)) {
        finish(
          new ProtocolLookupError('A jobs "accepted" event must carry exactly {jobId} as a UUID.')
        );
        return;
      }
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
    // against a frame this client already knew was impossible.
    const sequenceViolation = checkKnownEventSequence(seenEvents, event, payload, {
      allowStoredAfterPreview: jobs,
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
    // A terminal event retires this attempt's idempotency key (#398): the
    // lookup is finished, so the next submission starts a new attempt.
    if (pendingKey !== null && pending.get(phrase) === pendingKey) {
      pending.delete(phrase);
    }
    if (event === "complete") {
      finish(null, payload);
    } else {
      finish(
        new StreamLookupError({ code: payload?.code, message: payload?.message, retryable: payload?.retryable })
      );
    }
  }

  /**
   * One fetch attempt, shared by the stream POST, the jobs submit and the
   * jobs events GET. Returns the response, or undefined when the lookup
   * already settled while the fetch was in flight (abort/timeout: the late
   * response body is cancelled and dropped) or the fetch failed — by the
   * budget's answer, a timeout when the budget was spent and a transport
   * error otherwise (review round 8).
   */
  async function fetchOnce(url, init) {
    let response;
    try {
      response = await fetchImpl(url, init);
    } catch (cause) {
      // An abort/timeout that landed while the fetch was in flight already
      // settled; its fetch rejection is expected noise. A fetch that instead
      // fails after the budget was spent is the timeout that budget
      // represents, not a transport error: the deadline timer could not have
      // run, because this rejection is what woke the loop (review round 8).
      if (finished) return undefined;
      if (deadlineExpired()) {
        finish(new TimeoutLookupError());
        return undefined;
      }
      finish(new TransportLookupError("The lookup request could not be sent.", { cause }));
      return undefined;
    }
    if (finished) {
      // The lookup already settled (abort/timeout) while the fetch was in
      // flight: cancel the late response body so it is not left open
      // (review round 2), then drop the response on the floor.
      cancelResponseBody(response);
      return undefined;
    }
    // A response that arrives after the budget was spent is a timed-out
    // lookup, not a response to be interpreted: the timer could not have run
    // while the fetch was the thing holding the loop, so the budget is asked
    // of the monotonic clock here too (review round 7).
    if (deadlineExpired()) {
      cancelResponseBody(response);
      finish(new TimeoutLookupError());
      return undefined;
    }
    return response;
  }

  /**
   * Read a non-2xx response's {code, message, retryable} envelope (poc-plan
   * §4), incrementally through the registered reader so the shared cleanup
   * in finish() cancels and releases it on every exit — a stalled error body
   * cannot hold the lock or the stream open past the deadline (review round
   * 2). An unparseable or failed error body within budget still yields the
   * typed HTTP error; one that fails after the budget was spent is the
   * timeout it represents (review round 8). Returns the parsed envelope or
   * undefined, and leaves `finished` set when it settled instead.
   */
  async function readErrorEnvelope(response) {
    let text = "";
    const errorBody = response.body;
    if (errorBody != null && typeof errorBody.getReader === "function") {
      reader = errorBody.getReader();
      const errorDecoder = new TextDecoder();
      for (;;) {
        if (finished) break;
        let read;
        try {
          read = await reader.read();
        } catch {
          // A failing error body within budget still yields a typed HTTP
          // error; one that fails after the budget was spent is the
          // timeout it represents (review round 8), and the finished
          // check below keeps the HTTP fallback from settling over it.
          if (finished) break;
          if (deadlineExpired()) finish(new TimeoutLookupError());
          break;
        }
        // The budget covers the error body too: a 503 whose body trickles in
        // past the deadline is a lookup that timed out, not an HTTP error the
        // caller should still have to parse (review round 7). finish() has
        // already cancelled and released this reader by then.
        if (deadlineExpired()) {
          finish(new TimeoutLookupError());
          break;
        }
        if (read.done) break;
        text += errorDecoder.decode(read.value, { stream: true });
      }
      if (finished) return undefined;
      text += errorDecoder.decode();
    }
    try {
      return JSON.parse(text);
    } catch {
      return undefined;
    }
  }

  /** Retire this jobs attempt's idempotency key when it is still ours (#398). */
  function retirePendingKey() {
    if (pendingKey !== null && pending.get(phrase) === pendingKey) {
      pending.delete(phrase);
    }
    pendingKey = null;
  }

  /** Settle a non-2xx jobs response as a typed HTTP error, retiring the key. */
  async function failHttpJobs(response, { reportRejection } = {}) {
    const envelope = await readErrorEnvelope(response);
    if (finished) return;
    if (reportRejection) {
      // A submit answered 401 while the account header was sent reports the
      // rejected credential once and is never resubmitted (#398).
      try {
        onAccountRejected?.(reportRejection);
      } catch {
        // Reporting must not mask the HTTP failure.
      }
    }
    retirePendingKey();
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
   * Read a 2xx JSON body through the registered reader under the same
   * deadline rules as the error envelope (#398 job submit). Returns the
   * parsed body, or undefined when the lookup settled, the body failed
   * within budget (a transport failure), or the body was not JSON.
   */
  async function readJsonBody(response) {
    let text = "";
    const body = response.body;
    if (body != null && typeof body.getReader === "function") {
      reader = body.getReader();
      const decoder = new TextDecoder();
      for (;;) {
        if (finished) return undefined;
        let read;
        try {
          read = await reader.read();
        } catch (cause) {
          if (finished) return undefined;
          if (deadlineExpired()) finish(new TimeoutLookupError());
          else finish(new TransportLookupError("The lookup job response could not be read.", { cause }));
          return undefined;
        }
        if (deadlineExpired()) {
          finish(new TimeoutLookupError());
          return undefined;
        }
        if (read.done) break;
        text += decoder.decode(read.value, { stream: true });
      }
      if (finished) return undefined;
      text += decoder.decode();
    }
    try {
      return JSON.parse(text);
    } catch {
      return undefined;
    }
  }

  /**
   * Consume an SSE response body: the contract's own 200 + text/event-stream
   * check, then the read loop feeding handleFrame. Shared by the stream
   * transport's POST and the jobs transport's events GET, so both enforce
   * the same frame, sequence and deadline rules.
   */
  async function consumeStream(response) {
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
   * The jobs transport (#398): submit once with the phrase's idempotency
   * key, then consume the job's events stream. The account credential is
   * taken as the `accountCredential` value itself: only a non-empty string
   * is sent as the account header, on the submit only — never the events
   * call. One deadline covers both calls.
   */
  async function runJobs() {
    const credential = typeof accountCredential === "string" && accountCredential !== "" ? accountCredential : null;
    pendingKey = pending.get(phrase) ?? crypto.randomUUID();
    pending.set(phrase, pendingKey);
    const submitHeaders = {
      "Content-Type": "application/json",
      Accept: "application/json",
      Authorization: `Bearer ${deviceToken}`,
      "Idempotency-Key": pendingKey,
    };
    if (credential !== null) submitHeaders["X-Session-Credential"] = credential;
    const submit = await fetchOnce(LOOKUP_JOBS_PATH, {
      method: "POST",
      headers: submitHeaders,
      body: lookupRequest(phrase),
      // Never follow a redirect into a second submit, exactly as the stream
      // POST is not replayed (review round 1).
      redirect: "manual",
      signal: controller.signal,
    });
    if (submit === undefined) return;
    if (!submit.ok) {
      await failHttpJobs(submit, {
        reportRejection: submit.status === 401 && credential !== null ? credential : undefined,
      });
      return;
    }
    if (submit.status !== 200 && submit.status !== 201) {
      cancelResponseBody(submit);
      finish(
        new ProtocolLookupError(
          `The lookup job submit answered HTTP ${submit.status}; a new or replayed job answers 200 or 201.`
        )
      );
      return;
    }
    const submitted = await readJsonBody(submit);
    if (finished) return;
    if (!isJsonObject(submitted) || typeof submitted.jobId !== "string" || !UUID_PATTERN.test(submitted.jobId)) {
      finish(new ProtocolLookupError("The lookup job submit did not answer a {jobId} as a UUID."));
      return;
    }
    const events = await fetchOnce(`${LOOKUP_JOBS_PATH}/${submitted.jobId}/events`, {
      method: "GET",
      headers: { Accept: "text/event-stream", Authorization: `Bearer ${deviceToken}` },
      redirect: "manual",
      signal: controller.signal,
    });
    if (events === undefined) return;
    if (!events.ok) {
      await failHttpJobs(events);
      return;
    }
    await consumeStream(events);
  }

  (async () => {
    if (jobs) {
      await runJobs();
      return;
    }
    const response = await fetchOnce(LOOKUP_PATH, {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "text/event-stream" },
      body: lookupRequest(phrase),
      // Single-POST policy: never follow a 307/308 into a second POST
      // (review round 1). A redirect response is a typed HTTP error.
      redirect: "manual",
      signal: controller.signal,
    });
    if (response === undefined) return;
    if (!response.ok) {
      // Pre-stream errors use the {code, message, retryable} JSON envelope
      // (poc-plan §4). finish() cancels and releases the reader registered
      // by readErrorEnvelope on this exit, so the lock is freed even after
      // a clean end-of-body.
      const envelope = await readErrorEnvelope(response);
      if (finished) return;
      finish(
        new HttpLookupError({
          status: response.status,
          code: envelope?.code,
          message: envelope?.message,
          retryable: envelope?.retryable,
        })
      );
      return;
    }
    await consumeStream(response);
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
