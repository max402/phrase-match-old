// Tests for the practical writer lookup page (T-022): the page wiring in
// web/app.mjs (bindLookupPage) and the Copy controls of web/card.mjs, plus
// the Sign in with Google account controls (#314), which the ticket's tests
// drive with an injected fetchImpl and a fake token function. Runs
// offline on Node 24:
//
//   node --test web/app.test.mjs        (or web/*.test.mjs)
//
// The real T-021 transport runs throughout: a minimal DOM double stands in
// for the page, and an injected fetchImpl answers with real Response bodies
// whose `Content-Type: text/event-stream` streams are assembled frame by
// frame. The shared wire fixture contract/fixtures/wire/generated.sse is
// read from disk and its terminal `complete` frame is held back until the
// test has asserted the visible preview (AC7), so the preview-to-completion
// replacement is proven, not hoped for. A stored completion is built from
// contract/fixtures/seed/tighten-screws.json wrapped in its seed envelope;
// the reviewed-only miss is defined inline with an accepted frame and the
// exact coverage error. Supersession (AC10) uses a controlled lookupImpl
// that delivers late events or settles after its abort, so the UI identity
// guard is tested directly instead of through a race.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import { AbortLookupError, InterruptedLookupError, StreamLookupError } from "./lookup-client.mjs";
import { bindLookupPage } from "./app.mjs";
import { renderCard } from "./card.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const fixturesDir = path.resolve(here, "..", "contract", "fixtures");

const readText = (rel) => readFileSync(path.join(fixturesDir, rel), "utf8");
const readJson = (rel) => JSON.parse(readText(rel));

/** The shared cold-miss fixture, exercised through the real transport. */
const GENERATED_SSE = readText("wire/generated.sse");

/** The two seed phrases the example buttons carry (AC1). */
const TIGHTEN_SCREWS = "Закручивание гаек";
const DIRTY_LAUNDRY = "копаться в грязном белье";

/** The reviewed-only miss, defined inline (the Interface fixture). */
const REVIEWED_ONLY_ERROR = {
  code: "unsupported_phrase",
  message: "No reviewed card is available for this phrase.",
  retryable: false,
};

const ACCEPTED = { requestId: "00000000-0000-4000-8000-00000000000a" };

// --- fixtures ------------------------------------------------------------------

/** Decode the poc-plan §4 frames of an SSE document ({event, data} pairs). */
function parseSse(text) {
  const events = [];
  let frame = {};
  const flush = () => {
    if (frame.event) events.push(frame);
    frame = {};
  };
  for (const line of text.split(/\r?\n/)) {
    if (line === "") {
      flush();
    } else if (line.startsWith(":")) {
      continue;
    } else if (line.startsWith("event:")) {
      frame.event = line.slice("event:".length).trim();
    } else if (line.startsWith("data:")) {
      frame.data = JSON.parse(line.slice("data:".length).trim());
    }
  }
  flush();
  return events;
}

const generatedEvents = parseSse(GENERATED_SSE);
const GENERATED_PREVIEW = generatedEvents.find((e) => e.event === "preview").data;
const GENERATED_COMPLETE = generatedEvents.find((e) => e.event === "complete").data;

/**
 * A stored completion built from the tighten-screws seed fixture and its
 * seed envelope: the card schema's seed provenance ({origin: "seed"}), as
 * stored.sse wraps a card.
 */
const SEED_CARD = {
  id: "00000000-0000-4000-8000-000000000001",
  revision: 1,
  updatedAt: "2026-12-11T10:00:00Z",
  provenance: { origin: "seed" },
  content: readJson("seed/tighten-screws.json"),
};
const STORED_COMPLETE = { card: SEED_CARD, servedFrom: "stored" };

/**
 * Split the fixture so its terminal frame can be held back (AC7). The match
 * is the `event: complete` line of the terminal frame itself — the fixture's
 * introductory comments also say "Terminal event: complete", and matching
 * that prose would hold back the accepted and preview frames too. The slices
 * are the original bytes, so the transport parses them unchanged.
 */
function gateAtComplete(text) {
  const at = text.search(/^event: complete\r?$/m);
  assert.ok(at > 0, "the fixture carries a complete frame");
  return [text.slice(0, at), text.slice(at)];
}

// --- async helpers ---------------------------------------------------------------

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function waitFor(predicate, { timeoutMs = 3000, intervalMs = 5 } = {}) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    if (predicate()) return;
    if (Date.now() >= deadline) throw new Error("waitFor: the condition never became true");
    await delay(intervalMs);
  }
}

// --- minimal DOM double ----------------------------------------------------------
// Only the DOM APIs app.mjs and card.mjs use: createElement, createTextNode,
// appendChild, removeChild, firstChild, the textContent setter, lang, plus
// getElementById, dataset, value, type, hidden, focus and an event listener,
// so the real page wiring is driven without a browser.

class DomText {
  constructor(data) {
    this.nodeType = 3;
    this._data = String(data);
    this.parentNode = null;
  }
  get textContent() {
    return this._data;
  }
}

class DomElement {
  constructor(tagName, doc) {
    this.nodeType = 1;
    this.tagName = tagName.toUpperCase();
    this.ownerDocument = doc;
    this.childNodes = [];
    this.parentNode = null;
    this.dataset = {};
    this.lang = "";
    this.value = "";
    this.type = "";
    this.hidden = false;
    this.id = "";
    this.listeners = new Map();
  }
  get firstChild() {
    return this.childNodes[0] ?? null;
  }
  appendChild(node) {
    node.parentNode = this;
    this.childNodes.push(node);
    return node;
  }
  removeChild(node) {
    const index = this.childNodes.indexOf(node);
    if (index === -1) throw new Error("removeChild: node is not a child");
    this.childNodes.splice(index, 1);
    node.parentNode = null;
    return node;
  }
  get textContent() {
    return this.childNodes.map((child) => child.textContent).join("");
  }
  set textContent(value) {
    this.childNodes = [];
    if (value !== "") this.appendChild(new DomText(value));
  }
  addEventListener(type, handler) {
    const handlers = this.listeners.get(type) ?? [];
    handlers.push(handler);
    this.listeners.set(type, handlers);
  }
  /** Fire the listeners for `type`; return the (preventable) event. */
  dispatch(type, extra = {}) {
    const event = {
      type,
      defaultPrevented: false,
      preventDefault: () => {
        event.defaultPrevented = true;
      },
      ...extra,
    };
    for (const handler of this.listeners.get(type) ?? []) handler(event);
    return event;
  }
  focus() {
    this.ownerDocument.activeElement = this;
  }
}

/** The page web/index.html provides, as far as app.mjs needs it. */
function makePage() {
  const elements = new Map();
  const doc = {
    activeElement: null,
    createElement: (tagName) => new DomElement(tagName, doc),
    createTextNode: (data) => new DomText(data),
    getElementById: (id) => elements.get(id) ?? null,
  };
  const add = (id, tagName, props = {}) => {
    const el = new DomElement(tagName, doc);
    el.id = id;
    Object.assign(el, props);
    elements.set(id, el);
    return el;
  };
  return {
    doc,
    elements,
    form: add("lookup-form", "form"),
    input: add("phrase", "input", { lang: "ru" }),
    status: add("status", "p"),
    result: add("result", "div"),
    retry: add("retry", "button", { hidden: true }),
    copyStatus: add("copy-status", "p"),
    exampleTighten: add("example-tighten-screws", "button", {
      lang: "ru",
      textContent: TIGHTEN_SCREWS,
    }),
    exampleLaundry: add("example-dirty-laundry", "button", {
      lang: "ru",
      textContent: DIRTY_LAUNDRY,
    }),
  };
}

/** Submit through the page's real form listener; assert it is driven in JS. */
function submitOnPage(page, phrase) {
  page.input.value = phrase;
  const event = page.form.dispatch("submit");
  assert.equal(event.defaultPrevented, true, "the page drives the lookup itself");
}

/** Press Enter in the phrase field; `extra` carries repeat/isComposing. */
function pressEnter(page, extra = {}) {
  return page.input.dispatch("keydown", { key: "Enter", ...extra });
}

// --- sign-in page controls (#314) ------------------------------------------------

/** An in-memory double of the Web Storage API localStorage implements. */
function memoryStorage() {
  const map = new Map();
  return {
    getItem: (key) => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => {
      map.set(key, String(value));
    },
    removeItem: (key) => {
      map.delete(key);
    },
  };
}

/**
 * Bind `run` with `globalThis.localStorage` swapped for `storageDouble`,
 * which is what the page's storage resolution reads at bind time, and
 * restore the previous global afterwards.
 */
function withLocalStorage(storageDouble, run) {
  const had = Object.prototype.hasOwnProperty.call(globalThis, "localStorage");
  const previous = globalThis.localStorage;
  globalThis.localStorage = storageDouble;
  try {
    return run();
  } finally {
    if (had) globalThis.localStorage = previous;
    else delete globalThis.localStorage;
  }
}

/**
 * Add the account controls the page carries (#314): the Sign in button —
 * disabled in the markup until a client id is configured — its status
 * region, and the #google-client-id meta tag holding the web client id.
 */
function addAccountControls(page, { clientId = "" } = {}) {
  const button = new DomElement("button", page.doc);
  button.id = "sign-in";
  button.disabled = true; // the markup starts disabled until configured
  const status = new DomElement("p", page.doc);
  status.id = "account-status";
  const meta = new DomElement("meta", page.doc);
  meta.id = "google-client-id";
  meta.content = clientId;
  page.elements.set("sign-in", button);
  page.elements.set("account-status", status);
  page.elements.set("google-client-id", meta);
  page.signIn = button;
  page.accountStatus = status;
  page.clientIdMeta = meta;
  return page;
}

const SIGN_IN_CLIENT_ID = "test-client.apps.googleusercontent.com";

/** The backend's issued-session bodies, as both 201 routes answer them. */
const ANONYMOUS_SESSION = {
  principalId: "00000000-0000-4000-8000-00000000000a",
  credential: "opaque-anonymous-credential",
  expiresAt: "2027-01-01T00:00:00Z",
};
const ACCOUNT_SESSION = {
  principalId: "00000000-0000-4000-8000-00000000000b",
  credential: "opaque-account-credential",
  expiresAt: "2027-01-02T00:00:00Z",
};
const NONCE_BODY = { nonce: "nonce-1", expiresAt: "2027-01-01T00:05:00Z" };

/**
 * The injected fetch the sign-in flow runs against: it records every call
 * (url, method, headers, parsed body) and answers each session route the
 * way the backend does, unless `exchangeStatus` overrides the exchange's
 * answer or `nonceFirstStatus` refuses the first nonce with a 401.
 */
function signInFetch({ exchangeStatus = 201, nonceFirstStatus = null } = {}) {
  const calls = [];
  let nonceAttempts = 0;
  const fetchImpl = (url, init) => {
    const call = {
      url,
      method: init?.method,
      headers: init?.headers ?? {},
      body: init?.body !== undefined ? JSON.parse(init.body) : null,
    };
    calls.push(call);
    const json = (status, payload) => {
      call.status = status;
      return Promise.resolve(Response.json(payload, { status }));
    };
    if (url === "/api/v1/sessions/anonymous") return json(201, ANONYMOUS_SESSION);
    if (url === "/api/v1/sessions/google/nonce") {
      nonceAttempts += 1;
      if (nonceFirstStatus !== null && nonceAttempts === 1) return json(nonceFirstStatus, {});
      return json(201, NONCE_BODY);
    }
    if (url === "/api/v1/sessions/google/restore") return json(201, ACCOUNT_SESSION);
    if (url === "/api/v1/sessions/google") return json(exchangeStatus, ACCOUNT_SESSION);
    return Promise.resolve(new Response("", { status: 404 }));
  };
  return { calls, fetchImpl };
}

/** The fake token function: one ID token per (client id, nonce), recorded. */
function fakeTokenFn() {
  const requests = [];
  const tokenFn = (clientId, nonce) => {
    requests.push({ clientId, nonce });
    return Promise.resolve(`id-token-for:${nonce}`);
  };
  return { requests, tokenFn };
}

// --- tree helpers -------------------------------------------------------------------

function* walk(node) {
  yield node;
  for (const child of node.childNodes ?? []) yield* walk(child);
}

function findAll(root, predicate) {
  const out = [];
  for (const node of walk(root)) if (predicate(node)) out.push(node);
  return out;
}

const elementsWithTag = (root, tagName) =>
  findAll(root, (node) => node.nodeType === 1 && node.tagName === tagName);

const copyButtons = (page) =>
  elementsWithTag(page.result, "BUTTON").filter((node) =>
    node.textContent.startsWith("Copy ")
  );

// --- transport doubles ----------------------------------------------------------------

const frame = (event, data) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;

/**
 * A real Response body carrying Content-Type: text/event-stream whose frames
 * are enqueued on demand, so a test can hold a terminal frame back (AC7),
 * close a stream after a preview (the interruption case) or deliver a
 * reviewed-only miss inline.
 */
function sseStream() {
  let controller = null;
  const stream = new ReadableStream({
    start(c) {
      controller = c;
    },
  });
  const encoder = new TextEncoder();
  return {
    response: new Response(stream, {
      status: 200,
      headers: { "content-type": "text/event-stream" },
    }),
    push(text) {
      controller.enqueue(encoder.encode(text));
    },
    close() {
      controller.close();
    },
  };
}

/** The job id the jobs transport submits with in these tests (#398). */
const JOB_ID = readJson("mvp/job-submit.json").jobId;

/** True when a responder's answer is an SSE stream, i.e. the events body. */
function isEventStreamResponse(response) {
  if (response == null || response.status !== 200) return false;
  const type = typeof response.headers?.get === "function" ? response.headers.get("content-type") : null;
  return typeof type === "string" && type.split(";")[0].trim().toLowerCase() === "text/event-stream";
}

/**
 * Rename a stream's `accepted` frame to name the submitted job (#398): the
 * responders answer with the stream-transport frames, whose accepted
 * carries a requestId, but the jobs transport requires `{jobId}`. Frames
 * are buffered until their terminating blank line, so a split frame is
 * rewritten whole and an unterminated tail is left as-is.
 */
function withJobIdAccepted(response) {
  if (response.body == null || typeof response.body.getReader !== "function") return response;
  const decoder = new TextDecoder();
  const encoder = new TextEncoder();
  let buffered = "";
  // A frame may carry comment lines before its event line (the fixtures do).
  const rewrite = (text) =>
    /^event: accepted$/m.test(text)
      ? text.replace(/^data: .*$/m, `data: ${JSON.stringify({ jobId: JOB_ID })}`)
      : text;
  const piped = response.body.pipeThrough(
    new TransformStream({
      transform(chunk, controller) {
        buffered += decoder.decode(chunk, { stream: true });
        let index;
        while ((index = buffered.indexOf("\n\n")) !== -1) {
          controller.enqueue(encoder.encode(rewrite(buffered.slice(0, index + 2))));
          buffered = buffered.slice(index + 2);
        }
      },
      flush(controller) {
        const tail = buffered + decoder.decode();
        if (tail !== "") controller.enqueue(encoder.encode(rewrite(tail)));
      },
    })
  );
  return new Response(piped, { status: response.status, headers: response.headers });
}

/**
 * An injected fetch that records every lookup (method, path, parsed phrase)
 * and answers each with what `respond` returns. The page submits jobs
 * (#398), so one recorded call is the submit; the events GET that follows
 * is recorded separately in `eventCalls`, answered with the responder's
 * event stream (its `accepted` renamed to the job), and a responder that
 * answers the submit with a non-stream response is a failed submit.
 */
function fetchRecorder(respond) {
  const calls = [];
  const eventCalls = [];
  let lastPhrase = null;
  // The event stream probed for the latest submit, handed to its events
  // GET: `respond` runs exactly once per submission, as it did for the
  // single POST, and a responder that pushes frames into its stream does
  // not push them twice.
  let probedStream = null;
  const fetchImpl = (url, init) => {
    if (init?.method === "GET" && /^\/api\/v1\/lookup-jobs\/[^/]+\/events$/.test(url)) {
      const eventCall = { url, method: "GET", phrase: lastPhrase, headers: init?.headers ?? {}, init };
      eventCalls.push(eventCall);
      eventCall.response = probedStream ?? respond(eventCall, eventCalls.length);
      probedStream = null;
      return withJobIdAccepted(eventCall.response);
    }
    const call = {
      url,
      method: init?.method,
      phrase: typeof init?.body === "string" ? JSON.parse(init.body).phrase : null,
      headers: init?.headers ?? {},
      init,
    };
    lastPhrase = call.phrase;
    calls.push(call);
    if (init?.method === "POST" && url === "/api/v1/lookup-jobs") {
      // The responder's stream belongs to the events GET; probe it and, when
      // it is a stream, answer the submit with the fixture's 201 instead.
      const probed = respond(call, calls.length);
      if (isEventStreamResponse(probed)) {
        probedStream = probed;
        return Response.json(readJson("mvp/job-submit.json"), { status: 201 });
      }
      call.response = probed;
      return probed;
    }
    call.response = respond(call, calls.length);
    return call.response;
  };
  return { calls, eventCalls, fetchImpl };
}

/** A clipboard double recording every phrase written to it. */
function clipboardDouble() {
  const written = [];
  const state = { mode: "ok" };
  const writeText = (phrase) => {
    written.push(phrase);
    return state.mode === "ok" ? Promise.resolve() : Promise.reject(new Error("Clipboard denied."));
  };
  return { written, writeText, state };
}

// --- tests --------------------------------------------------------------------------------

describe("example buttons (AC1)", () => {
  it("fill the field with the exact seed phrase and make zero requests", () => {
    const page = makePage();
    const recorder = fetchRecorder(() => new Response("", { status: 200 }));
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    for (const [button, phrase] of [
      [page.exampleTighten, TIGHTEN_SCREWS],
      [page.exampleLaundry, DIRTY_LAUNDRY],
    ]) {
      button.dispatch("click");
      assert.equal(page.input.value, phrase, "the exact seed phrase fills the field");
      assert.equal(page.doc.activeElement, page.input, "the field takes focus");
    }
    assert.equal(recorder.calls.length, 0, "an example activation makes no request");
  });

  it("Enter after an example starts exactly one lookup for that phrase", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    page.exampleTighten.dispatch("click");
    assert.equal(recorder.calls.length, 0);
    pressEnter(page);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(recorder.calls.length, 1, "Enter starts exactly one lookup");
    assert.deepEqual(
      recorder.calls.map((call) => [call.method, call.url, call.phrase]),
      [["POST", "/api/v1/lookup-jobs", TIGHTEN_SCREWS]]
    );
  });
});

describe("native form submission (AC2, AC6)", () => {
  it("Enter in the field and the Look up submit both run one submission", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    // Enter in the field routes through the same form submit handler.
    page.input.value = DIRTY_LAUNDRY;
    const keydown = pressEnter(page);
    assert.equal(keydown.defaultPrevented, true, "the page handles Enter itself");
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(recorder.calls.length, 1);
    assert.equal(recorder.calls[0].phrase, DIRTY_LAUNDRY);

    // The native form submit (the Look up button) runs the same handler.
    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => recorder.calls.length === 2);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(recorder.calls[1].phrase, TIGHTEN_SCREWS);
  });

  it("a held Enter auto-repeats without stacking lookups or aborting the running one", async () => {
    const page = makePage();
    // The lookup stays pending (no terminal frame yet), which is exactly when
    // a held key's auto-repeat keydowns arrive.
    const stream = sseStream();
    stream.push(frame("accepted", ACCEPTED));
    const recorder = fetchRecorder(() => stream.response);
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    page.input.value = DIRTY_LAUNDRY;
    pressEnter(page);
    await waitFor(() => recorder.calls.length === 1, { timeoutMs: 1000 });
    for (let i = 0; i < 3; i += 1) {
      const repeat = pressEnter(page, { repeat: true });
      assert.equal(repeat.defaultPrevented, true, "the page still swallows repeat Enters");
    }
    assert.equal(recorder.calls.length, 1, "auto-repeat adds no lookup and aborts none");

    // The original lookup is untouched: its terminal frame still completes it.
    stream.push(frame("complete", STORED_COMPLETE));
    stream.close();
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.deepEqual(
      recorder.calls.map((call) => call.phrase),
      [DIRTY_LAUNDRY],
      "only the first keypress of the hold submitted"
    );
  });

  it("Enter that confirms an IME composition does not submit", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    page.input.value = "закру";
    const composing = pressEnter(page, { isComposing: true });
    assert.equal(composing.defaultPrevented, false, "the composition keeps its Enter");
    assert.equal(recorder.calls.length, 0, "a composing Enter makes no request");

    // The genuine submission after the composition still works, once.
    page.input.value = TIGHTEN_SCREWS;
    pressEnter(page);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(recorder.calls.length, 1, "the real Enter submits exactly one lookup");
    assert.equal(recorder.calls[0].phrase, TIGHTEN_SCREWS);
  });

  it("a blank submission is refused without a request", () => {
    const page = makePage();
    const recorder = fetchRecorder(() => new Response("", { status: 200 }));
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    page.input.value = "   ";
    page.form.dispatch("submit");
    assert.equal(page.status.textContent, "Enter a Russian phrase first.");
    assert.equal(recorder.calls.length, 0);
  });

  it("the field stays editable and keeps its current value on settlement", async () => {
    const page = makePage();
    const calls = [];
    bindLookupPage(page.doc, {
      lookupImpl: (phrase, options) => {
        const call = { phrase, options };
        call.promise = new Promise((resolve, reject) => {
          call.resolve = resolve;
          call.reject = reject;
        });
        calls.push(call);
        return call.promise;
      },
    });

    submitOnPage(page, DIRTY_LAUNDRY);
    assert.equal(calls.length, 1);
    // The writer edits the field while the request is pending.
    page.input.value = "свежевыкатанная правда";
    page.input.dispatch("input");
    assert.equal(page.input.value, "свежевыкатанная правда", "the field stayed editable");

    calls[0].options.onEvent("accepted", ACCEPTED);
    calls[0].resolve({ card: SEED_CARD, servedFrom: "stored" });
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(
      page.input.value,
      "свежевыкатанная правда",
      "settlement preserves the field's current value, including the pending edit"
    );
  });
});

describe("preview then completion of generated.sse (AC7)", () => {
  it("displays a Copy-free preview while the terminal frame is held, then the completed card", async () => {
    const page = makePage();
    const [head, tail] = gateAtComplete(GENERATED_SSE);
    const stream = sseStream();
    const recorder = fetchRecorder(() => {
      stream.push(head); // accepted + preview; the complete frame is held
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, "делать из мухи слона");

    // The provisional preview is visible while the terminal frame is held.
    await waitFor(() => page.result.dataset.state === "provisional");
    await waitFor(() =>
      page.status.textContent === "Provisional result — waiting for the completed card."
    );
    assert.ok(
      page.result.textContent.includes(GENERATED_PREVIEW.meaning),
      "the interpreted meaning is shown"
    );
    assert.ok(
      page.result.textContent.includes(GENERATED_PREVIEW.variant.phrase),
      "the provisional variant is shown"
    );
    assert.ok(
      page.result.textContent.includes("Provisional"),
      "the preview is marked provisional"
    );
    assert.equal(copyButtons(page).length, 0, "the preview supplies no Copy controls");
    assert.equal(recorder.calls.length, 1, "holding the terminal frame made no second request");

    // Release the terminal frame: the completed card replaces the preview.
    stream.push(tail);
    stream.close();
    await waitFor(() => page.status.textContent === "Lookup complete.");

    assert.equal(page.result.dataset.state, undefined, "the provisional state is gone");
    const text = page.result.textContent;
    assert.ok(text.includes(GENERATED_COMPLETE.card.content.source.phrase), "the source phrase");
    for (const target of GENERATED_COMPLETE.card.content.targets) {
      for (const variant of target.variants) {
        assert.ok(text.includes(variant.phrase), `variant ${variant.phrase} is displayed`);
        assert.ok(text.includes(variant.example), "the variant example is displayed");
      }
      for (const warning of target.warnings) {
        assert.ok(text.includes(warning.phrase), `warning ${warning.phrase} is displayed`);
      }
    }
    // Every completed variant carries one keyboard-operable Copy control
    // whose accessible name identifies its language and one-based rank.
    const buttons = copyButtons(page);
    const expectedLabels = GENERATED_COMPLETE.card.content.targets.flatMap((target) =>
      target.variants.map(
        (_variant, rank) =>
          `Copy ${target.language === "de" ? "German" : "English"} variant ${rank + 1}`
      )
    );
    assert.deepEqual(
      buttons.map((button) => button.textContent),
      expectedLabels,
      "one named Copy control per completed variant, in rank order"
    );
    for (const button of buttons) {
      assert.equal(button.type, "button", "the Copy control is a native button");
    }
  });
});

describe("reviewed-only miss (AC8)", () => {
  it("shows the exact coverage message, retains the input and hides Retry", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("lookup_error", REVIEWED_ONLY_ERROR));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, "зубров не пахать");
    await waitFor(() => page.status.textContent.startsWith("Lookup failed: "));

    assert.ok(
      page.status.textContent.includes(REVIEWED_ONLY_ERROR.message),
      `the coverage message appears verbatim, got:\n${page.status.textContent}`
    );
    assert.equal(page.input.value, "зубров не пахать", "the query stays in the field");
    assert.equal(page.retry.hidden, true, "a non-retryable miss offers no Retry");
    assert.equal(page.result.textContent, "", "no provisional or completed display remains");
  });
});

describe("interruption after preview and manual retry (AC9)", () => {
  it("clears the preview, keeps the input, and retries only on an explicit activation", async () => {
    const page = makePage();
    // The first stream delivers accepted + preview and is then held open, so
    // the test observes the visible preview before the stream closes without
    // a terminal event (the interruption).
    let first = null;
    const recorder = fetchRecorder((_call, n) => {
      if (n === 1) {
        first = sseStream();
        first.push(frame("accepted", ACCEPTED));
        first.push(frame("preview", GENERATED_PREVIEW));
        return first.response;
      }
      // The retry succeeds with the stored card.
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.result.dataset.state === "provisional");
    assert.ok(
      page.result.textContent.includes(GENERATED_PREVIEW.meaning),
      "the preview is visible before the interruption"
    );
    first.close();
    await waitFor(() => page.retry.hidden === false, { timeoutMs: 3000 });

    // The retryable (eof) failure cleared the preview and preserved the input.
    assert.equal(page.result.textContent, "", "the preview cleared on the failure");
    assert.equal(page.result.dataset.state, undefined);
    assert.equal(page.input.value, DIRTY_LAUNDRY, "the failed phrase stays in the field");
    assert.ok(page.status.textContent.startsWith("Lookup failed: "), "the status explains");
    assert.equal(recorder.calls.length, 1, "nothing replays the request automatically");
    await delay(25);
    assert.equal(recorder.calls.length, 1, "and nothing replays it after a beat");

    // Retry focuses the field and starts exactly one fresh lookup.
    page.retry.dispatch("click");
    assert.equal(page.doc.activeElement, page.input, "Retry moves focus to the field");
    assert.equal(page.retry.hidden, true, "Retry clears at the retry submission");
    await waitFor(() => recorder.calls.length === 2);
    assert.equal(recorder.calls[1].phrase, DIRTY_LAUNDRY, "the failed phrase is retried once");
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.ok(
      page.result.textContent.includes(SEED_CARD.content.source.phrase),
      "the retried lookup renders its card"
    );
  });

  it("offers Retry for a retryable typed HTTP failure and not for a non-retryable one", async () => {
    const page = makePage();
    const recorder = fetchRecorder((_call, n) =>
      n === 1
        ? Response.json(
            { code: "busy", message: "The backend is busy.", retryable: true },
            { status: 503 }
          )
        : Response.json(
            { code: "invalid_request", message: "Invalid phrase.", retryable: false },
            { status: 400 }
          )
    );
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.retry.hidden === false);
    assert.ok(page.status.textContent.includes("The backend is busy."));
    assert.equal(page.input.value, DIRTY_LAUNDRY);

    // The next submission clears Retry; a non-retryable failure keeps it hidden.
    submitOnPage(page, "зубров не пахать");
    assert.equal(page.retry.hidden, true, "the next submission clears Retry");
    await waitFor(() => page.status.textContent.includes("Invalid phrase."));
    assert.equal(page.retry.hidden, true, "a non-retryable HTTP failure offers no Retry");
  });

  it("hides a stale Retry once the field is edited away from the failed phrase", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("preview", GENERATED_PREVIEW));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.retry.hidden === false);
    page.input.value = TIGHTEN_SCREWS;
    page.input.dispatch("input");
    assert.equal(page.retry.hidden, true, "editing away from the phrase hides Retry");
  });

  it("hides a stale Retry when an example fills the field after the failure", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("preview", GENERATED_PREVIEW));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.retry.hidden === false);
    // Assigning the field's value fires no input event, so the example path
    // must invalidate Retry itself.
    page.exampleTighten.dispatch("click");
    assert.equal(page.input.value, TIGHTEN_SCREWS, "the example fills the field");
    assert.equal(page.retry.hidden, true, "the example hides Retry for the old phrase");

    page.retry.dispatch("click");
    await delay(25);
    assert.equal(recorder.calls.length, 1, "the stale Retry starts no request");
  });

  it("offers no Retry when an example replaces the phrase while the lookup is pending", async () => {
    const page = makePage();
    const calls = [];
    const lookupImpl = (phrase, options) => {
      const call = { phrase, options };
      call.promise = new Promise((resolve, reject) => {
        call.reject = reject;
      });
      calls.push(call);
      return call.promise;
    };
    bindLookupPage(page.doc, { lookupImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    calls[0].options.onEvent("preview", GENERATED_PREVIEW);
    await waitFor(() => page.result.dataset.state === "provisional");

    // The writer picks another example while the request is pending, and the
    // lookup then fails retryably: the field no longer shows the failed
    // phrase, so no Retry may be offered for it.
    page.exampleTighten.dispatch("click");
    calls[0].reject(new InterruptedLookupError());
    await delay(25);

    assert.ok(page.status.textContent.startsWith("Lookup failed: "), "the failure explains");
    assert.equal(page.input.value, TIGHTEN_SCREWS);
    assert.equal(page.retry.hidden, true, "the failure for another phrase offers no Retry");

    page.retry.dispatch("click");
    await delay(25);
    assert.equal(calls.length, 1, "and its activation starts no request");
  });
});

describe("supersession (AC10)", () => {
  /** A controlled lookupImpl: every call is held until the test settles it. */
  function controlledLookup() {
    const calls = [];
    const lookupImpl = (phrase, options) => {
      const call = { phrase, options };
      call.promise = new Promise((resolve, reject) => {
        call.resolve = resolve;
        call.reject = reject;
      });
      calls.push(call);
      return call.promise;
    };
    return { calls, lookupImpl };
  }

  it("late events and a late abort rejection from a superseded request change nothing", async () => {
    const page = makePage();
    const { calls, lookupImpl } = controlledLookup();
    bindLookupPage(page.doc, { lookupImpl });

    // A is pending with a visible preview …
    submitOnPage(page, DIRTY_LAUNDRY);
    calls[0].options.onEvent("accepted", ACCEPTED);
    calls[0].options.onEvent("preview", GENERATED_PREVIEW);
    await waitFor(() => page.result.dataset.state === "provisional");

    // … when B is submitted: A's own controller is aborted, B is current.
    submitOnPage(page, "делать из мухи слона");
    assert.equal(calls[0].options.signal.aborted, true, "A's signal is aborted");
    assert.equal(calls[1].options.signal.aborted, false, "B is live");
    assert.equal(page.result.textContent, "", "A's preview cleared on submission");
    assert.equal(page.status.textContent, "Looking up…");

    // B completes alone.
    calls[1].options.onEvent("accepted", ACCEPTED);
    calls[1].options.onEvent("preview", GENERATED_PREVIEW);
    calls[1].resolve({ card: SEED_CARD, servedFrom: "stored" });
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    const afterB = page.result.textContent;
    assert.ok(afterB.includes(SEED_CARD.content.source.phrase), "B's card is displayed");

    // A's late frames and its abort rejection land now; none may repaint.
    calls[0].options.onEvent("accepted", ACCEPTED);
    calls[0].options.onEvent("preview", {
      meaning: "A late provisional meaning.",
      language: "de",
      variant: {
        phrase: "eine späte Probe",
        register: "late",
        closenessNote: "Late.",
        example: "Spät.",
      },
    });
    calls[0].options.onEvent("complete", { card: SEED_CARD, servedFrom: "generated" });
    calls[0].options.onEvent("future_event", { anything: true });
    calls[0].reject(new Error("The lookup was cancelled."));
    await delay(25);

    assert.equal(page.status.textContent, "Lookup complete (stored card).", "B owns the status");
    assert.equal(page.result.textContent, afterB, "B owns the result");
    assert.ok(!page.result.textContent.includes("A late provisional meaning"));
  });

  it("a superseded request that settles late with a card cannot repaint", async () => {
    const page = makePage();
    const { calls, lookupImpl } = controlledLookup();
    bindLookupPage(page.doc, { lookupImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    submitOnPage(page, "делать из мухи слона");
    calls[1].resolve({ card: SEED_CARD, servedFrom: "stored" });
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    // A resolves late with a different card: the identity guard drops it.
    calls[0].resolve({
      card: { ...SEED_CARD, content: { ...SEED_CARD.content, meaning: "A late meaning." } },
      servedFrom: "generated",
    });
    await delay(25);

    assert.equal(page.status.textContent, "Lookup complete (stored card).");
    assert.ok(page.result.textContent.includes(SEED_CARD.content.meaning));
    assert.ok(!page.result.textContent.includes("A late meaning."));
  });
});

describe("Copy controls (AC4, AC5, AC6)", () => {
  /** Bind a page whose single lookup answers with the stored completion. */
  function pageWithStoredCard(writeText) {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    const options = { fetchImpl: recorder.fetchImpl };
    if (writeText !== undefined) options.writeText = writeText;
    bindLookupPage(page.doc, options);
    return { page, recorder };
  }

  it("copies a selected variant's exact phrase and announces success on the live region", async () => {
    const clipboard = clipboardDouble();
    const { page } = pageWithStoredCard(clipboard.writeText);

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    const buttons = copyButtons(page);
    assert.equal(buttons.length, 6, "one Copy control per completed variant");
    const firstGerman = buttons[0];
    assert.equal(firstGerman.textContent, "Copy German variant 1");
    firstGerman.focus();
    firstGerman.dispatch("click");

    await waitFor(() => page.copyStatus.textContent === "Copied to clipboard.");
    assert.deepEqual(clipboard.written, ["die Daumenschrauben anziehen"], "the exact phrase");
    assert.equal(
      page.doc.activeElement,
      firstGerman,
      "focus stays on the activated button while its card is displayed"
    );

    // A different variant sends its own exact phrase.
    const secondEnglish = buttons.find((button) => button.textContent === "Copy English variant 2");
    secondEnglish.dispatch("click");
    await waitFor(() => clipboard.written.length === 2);
    assert.deepEqual(clipboard.written, [
      "die Daumenschrauben anziehen",
      "to crack down",
    ]);
  });

  it("announces the failure when the clipboard write rejects", async () => {
    const clipboard = clipboardDouble();
    clipboard.state.mode = "fail";
    const { page } = pageWithStoredCard(clipboard.writeText);

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    copyButtons(page)[0].dispatch("click");
    await waitFor(() => page.copyStatus.textContent === "Could not copy to clipboard.");
    assert.deepEqual(clipboard.written, ["die Daumenschrauben anziehen"]);
  });

  it("announces the failure when the clipboard API is unavailable", async () => {
    // No writeText is injected and Node exposes no navigator.clipboard, so
    // the default clipboard write rejects as unavailable.
    assert.equal(globalThis.navigator?.clipboard, undefined, "no clipboard API in this runtime");
    const { page } = pageWithStoredCard(undefined);

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    copyButtons(page)[0].dispatch("click");
    await waitFor(() => page.copyStatus.textContent === "Could not copy to clipboard.");
  });

  it("ignores late clipboard feedback after the card has been replaced", async () => {
    const page = makePage();
    let resolveCopy = null;
    const writeText = () =>
      new Promise((resolve) => {
        resolveCopy = resolve;
      });
    // The first lookup renders the stored card; the second renders a newer
    // card, which replaces the first while its clipboard write is pending.
    const recorder = fetchRecorder((_call, n) => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(
        frame(
          "complete",
          n === 1
            ? STORED_COMPLETE
            : {
                card: {
                  ...SEED_CARD,
                  content: { ...SEED_CARD.content, meaning: "A newer card." },
                },
                servedFrom: "generated",
              }
        )
      );
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl, writeText });

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    copyButtons(page)[0].dispatch("click");
    assert.equal(resolveCopy !== null, true, "the clipboard write is pending");

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => recorder.calls.length === 2);
    await waitFor(() => page.status.textContent === "Lookup complete.");
    assert.ok(page.result.textContent.includes("A newer card."), "the newer card is displayed");

    resolveCopy();
    await delay(25);
    assert.equal(page.copyStatus.textContent, "", "the late feedback is ignored");
  });

  it("drops copy feedback that settled while its card was still displayed", async () => {
    const clipboard = clipboardDouble();
    const { page } = pageWithStoredCard(clipboard.writeText);

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    copyButtons(page)[0].dispatch("click");
    await waitFor(() => page.copyStatus.textContent === "Copied to clipboard.");

    // The card is replaced by the next lookup: the announcement it carried
    // must not appear to belong to the new display.
    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(
      page.copyStatus.textContent,
      "",
      "copy feedback does not survive the card it came from"
    );
  });
});

describe("sign-in controls (#314)", () => {
  it("an empty Google client id leaves the sign-in button disabled (AC3)", async () => {
    const page = addAccountControls(makePage(), { clientId: "" });
    const { calls, fetchImpl } = signInFetch();
    const { tokenFn, requests } = fakeTokenFn();
    withLocalStorage(memoryStorage(), () => {
      bindLookupPage(page.doc, { fetchImpl, tokenFn });
    });

    assert.equal(page.signIn.disabled, true, "an empty client id disables sign-in");
    // Even a dispatched click on the disabled control starts nothing.
    page.signIn.dispatch("click");
    await delay(25);
    assert.equal(calls.length, 0, "a disabled control makes no session request");
    assert.equal(requests.length, 0, "and never asks for a token");
    assert.equal(page.accountStatus.textContent, "");
  });

  it("the page markup starts with the sign-in button disabled and an empty client id", () => {
    const html = readFileSync(path.join(here, "index.html"), "utf8");
    const button = html.match(/<button[^>]*id="sign-in"[^>]*>/);
    assert.ok(button !== null, "the page carries the sign-in button");
    assert.match(button[0], /\bdisabled\b/, "sign-in starts disabled until a client id is configured");
    const meta = html.match(/<meta[^>]*id="google-client-id"[^>]*>/);
    assert.ok(meta !== null, "the page carries the client id meta tag");
    assert.match(meta[0], /content=""/, "the client id starts empty: not configured");
  });

  it("a configured client id enables the control and completes the sign-in exchange", async () => {
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    const { calls, fetchImpl } = signInFetch();
    const { tokenFn, requests } = fakeTokenFn();

    withLocalStorage(storage, () => {
      bindLookupPage(page.doc, { fetchImpl, tokenFn });
    });
    assert.equal(page.signIn.disabled, false, "a configured client id enables sign-in");

    page.signIn.dispatch("click");
    await waitFor(() => page.accountStatus.textContent === "Signed in.");

    // The full trace through the proxied session routes: anonymous session,
    // nonce for it, the fake token's ID token, and the exchange.
    assert.deepEqual(
      calls.map((call) => [call.method, call.url]),
      [
        ["POST", "/api/v1/sessions/anonymous"],
        ["POST", "/api/v1/sessions/google/nonce"],
        ["POST", "/api/v1/sessions/google"],
      ]
    );
    // The nonce and the exchange present the anonymous credential.
    assert.equal(calls[1].headers.authorization, "Bearer opaque-anonymous-credential");
    assert.equal(calls[2].headers.authorization, "Bearer opaque-anonymous-credential");
    // The fake token function received the configured client id and the
    // minted nonce, and the exchange carries its ID token.
    assert.deepEqual(requests, [{ clientId: SIGN_IN_CLIENT_ID, nonce: "nonce-1" }]);
    assert.deepEqual(calls[2].body, { idToken: "id-token-for:nonce-1" });
    assert.equal(calls[2].headers["content-type"], "application/json");

    // The exchange's 201 credential replaced the stored session under
    // phrasematch.session, and a different credential proves the
    // replacement. Only the exchange's body carries the account marker.
    const stored = JSON.parse(storage.getItem("phrasematch.session"));
    assert.deepEqual(stored, { ...ACCOUNT_SESSION, account: true });
    assert.ok(!storage.getItem("phrasematch.session").includes(ANONYMOUS_SESSION.credential));
  });

  it("a stored anonymous session is not announced as signed in", () => {
    // A cancelled or failed Google exchange leaves the anonymous 201 behind;
    // a reload of that tab must not read "Signed in." for it.
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify(ANONYMOUS_SESSION));
    const { calls, fetchImpl } = signInFetch();

    withLocalStorage(storage, () => {
      bindLookupPage(page.doc, { fetchImpl, tokenFn: fakeTokenFn().tokenFn });
    });
    assert.notEqual(page.accountStatus.textContent, "Signed in.");
    assert.equal(page.signIn.disabled, false);
    assert.equal(calls.length, 0, "binding fetches nothing");
  });

  it("a stored account session is announced as signed in without a re-fetch", () => {
    // The exchange's 201, stored with its account marker, is the session a
    // reload announces.
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify({ ...ACCOUNT_SESSION, account: true }));
    const { calls, fetchImpl } = signInFetch();

    withLocalStorage(storage, () => {
      bindLookupPage(page.doc, { fetchImpl, tokenFn: fakeTokenFn().tokenFn });
    });
    assert.equal(page.accountStatus.textContent, "Signed in.");
    assert.equal(page.signIn.disabled, false);
    assert.equal(calls.length, 0, "a stored account session is announced, not re-fetched");
  });

  it("re-issues an anonymous session when the stored credential no longer resolves", async () => {
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify(ANONYMOUS_SESSION));
    // The first nonce refuses the stale credential with a 401; the fresh
    // anonymous session's nonce succeeds.
    const { calls, fetchImpl } = signInFetch({ nonceFirstStatus: 401 });
    const { tokenFn } = fakeTokenFn();

    withLocalStorage(storage, () => {
      bindLookupPage(page.doc, { fetchImpl, tokenFn });
    });
    // The stored credential is the anonymous one from a failed exchange, so
    // the tab is not announced as signed in before the click.
    assert.notEqual(page.accountStatus.textContent, "Signed in.");

    page.signIn.dispatch("click");
    // The completed exchange answers the account credential and "Signed in."
    await waitFor(() => page.accountStatus.textContent === "Signed in." && calls.length === 4);
    assert.deepEqual(
      calls.map((call) => [call.method, call.url, call.status]),
      [
        ["POST", "/api/v1/sessions/google/nonce", 401],
        ["POST", "/api/v1/sessions/anonymous", 201],
        ["POST", "/api/v1/sessions/google/nonce", 201],
        ["POST", "/api/v1/sessions/google", 201],
      ]
    );
    assert.equal(calls[3].headers.authorization, "Bearer opaque-anonymous-credential");
  });

  it("reports the pending-deletion restore offer without confirming it", async () => {
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    const { calls, fetchImpl } = signInFetch({ exchangeStatus: 409 });
    const { tokenFn } = fakeTokenFn();

    withLocalStorage(storage, () => {
      bindLookupPage(page.doc, { fetchImpl, tokenFn });
    });
    page.signIn.dispatch("click");
    await waitFor(() => page.accountStatus.textContent.includes("scheduled for deletion"));

    assert.equal(
      page.accountStatus.textContent,
      "This account is scheduled for deletion; sign-in was not completed."
    );
    // The confirmation is the user's: the control posts nothing to restore.
    assert.equal(calls.filter((call) => call.url === "/api/v1/sessions/google/restore").length, 0);
    // And the stored session is still the anonymous one.
    const stored = JSON.parse(storage.getItem("phrasematch.session"));
    assert.deepEqual(stored, ANONYMOUS_SESSION);
  });

  it("a sign-in transport failure is explained in the account status region", async () => {
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    const fetchImpl = (url) => {
      if (url === "/api/v1/sessions/anonymous") {
        return Promise.resolve(Response.json({ code: "storage_failure", message: "down.", retryable: true }, { status: 503 }));
      }
      return Promise.resolve(new Response("", { status: 404 }));
    };

    withLocalStorage(storage, () => {
      bindLookupPage(page.doc, { fetchImpl, tokenFn: fakeTokenFn().tokenFn });
    });
    page.signIn.dispatch("click");
    await waitFor(() => page.accountStatus.textContent.startsWith("Sign-in failed: "));
    assert.match(page.accountStatus.textContent, /HTTP 503/);
    assert.equal(page.result.textContent, "", "the lookup display is untouched");
  });

  it("a second click while a sign-in is running starts no overlapping flow", async () => {
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    const { calls, fetchImpl } = signInFetch();
    // The token function holds the flow open until the test releases it, so
    // the second click lands while the first sequence is in flight.
    let release = null;
    const gate = new Promise((resolve) => {
      release = resolve;
    });
    const tokenFn = () => gate.then(() => "id-token-for:nonce-1");

    withLocalStorage(storage, () => {
      bindLookupPage(page.doc, { fetchImpl, tokenFn });
    });
    page.signIn.dispatch("click");
    await waitFor(() => calls.some((call) => call.url === "/api/v1/sessions/google/nonce"));
    page.signIn.dispatch("click");
    release();
    await waitFor(() => page.accountStatus.textContent === "Signed in.");

    // One sequence only: the second click is ignored while the first runs.
    assert.deepEqual(
      calls.map((call) => [call.method, call.url]),
      [
        ["POST", "/api/v1/sessions/anonymous"],
        ["POST", "/api/v1/sessions/google/nonce"],
        ["POST", "/api/v1/sessions/google"],
      ]
    );
  });

  it("a dismissed Google prompt settles the sign-in as a failure", async () => {
    // With the real Google Identity Services token source, a dismissed,
    // skipped or not-displayed prompt never runs the credential callback;
    // the prompt moment listener must settle the sign-in so the control
    // does not hang on "Signing in…".
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    const { calls, fetchImpl } = signInFetch();
    let promptListener = null;
    const hadGoogle = Object.prototype.hasOwnProperty.call(globalThis, "google");
    const previousGoogle = globalThis.google;
    globalThis.google = {
      accounts: {
        id: {
          initialize: () => {},
          prompt: (listener) => {
            promptListener = listener;
          },
        },
      },
    };

    try {
      withLocalStorage(storage, () => {
        // No tokenFn: the control falls back to its Google Identity
        // Services default token source.
        bindLookupPage(page.doc, { fetchImpl });
      });
      page.signIn.dispatch("click");
      await waitFor(() => promptListener !== null && calls.length === 2);

      promptListener({
        isNotDisplayed: () => false,
        isSkippedMoment: () => false,
        isDismissedMoment: () => true,
      });
      await waitFor(() => page.accountStatus.textContent.startsWith("Sign-in failed: "));
      assert.match(page.accountStatus.textContent, /dismissed/);
    } finally {
      if (hadGoogle) globalThis.google = previousGoogle;
      else delete globalThis.google;
    }
  });
});

describe("signed-in lookups (#398)", () => {
  /** A page whose single lookup answers with the stored completion. */
  function storedCardRecorder() {
    return fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
  }

  it("a stored live account session submits with its credential, on the submit only (AC30)", async () => {
    const page = makePage();
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify({ ...ACCOUNT_SESSION, account: true }));
    const recorder = storedCardRecorder();
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl, storage });

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    const deviceToken = storage.getItem("phrasematch.deviceToken");
    assert.match(deviceToken, /^[0-9a-f]{64}$/, "the page kept one 64-hex device token");
    assert.equal(recorder.calls.length, 1);
    assert.equal(recorder.calls[0].url, "/api/v1/lookup-jobs");
    assert.equal(recorder.calls[0].headers["X-Session-Credential"], ACCOUNT_SESSION.credential);
    assert.equal(recorder.calls[0].headers.Authorization, `Bearer ${deviceToken}`);
    assert.equal(recorder.eventCalls.length, 1);
    assert.equal(recorder.eventCalls[0].url, `/api/v1/lookup-jobs/${JOB_ID}/events`);
    assert.equal(recorder.eventCalls[0].headers["X-Session-Credential"], undefined, "the account header never rides the events call");
    assert.equal(recorder.eventCalls[0].headers.Authorization, `Bearer ${deviceToken}`);
    assert.deepEqual(
      JSON.parse(storage.getItem("phrasematch.session")),
      { ...ACCOUNT_SESSION, account: true },
      "a successful signed-in lookup leaves the stored session intact"
    );
  });

  it("a stored anonymous session submits without an account credential (AC31)", async () => {
    const page = makePage();
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify(ANONYMOUS_SESSION));
    const recorder = storedCardRecorder();
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl, storage });

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    assert.equal(recorder.calls[0].headers["X-Session-Credential"], undefined, "anonymous is never sent");
    assert.equal(recorder.eventCalls[0].headers["X-Session-Credential"], undefined);
  });

  it("a 401 job submit clears the stored account session and reports the failure (AC32)", async () => {
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify({ ...ACCOUNT_SESSION, account: true }));
    const recorder = fetchRecorder(() =>
      Response.json({ code: "unauthorized", message: "The session is no longer valid.", retryable: false }, { status: 401 })
    );
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl, storage });
    assert.equal(page.accountStatus.textContent, "Signed in.", "the stored account session is announced first");

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent.startsWith("Lookup failed: "));

    assert.equal(recorder.calls.length, 1, "the rejected submit is not resubmitted");
    assert.equal(recorder.calls[0].headers["X-Session-Credential"], ACCOUNT_SESSION.credential);
    assert.equal(storage.getItem("phrasematch.session"), null, "the rejected credential is cleared");
    assert.equal(page.accountStatus.textContent, "", "the account status no longer announces the cleared session");
  });

  it("the Google exchange carries the device token, and no other session route does (AC33)", async () => {
    const page = addAccountControls(makePage(), { clientId: SIGN_IN_CLIENT_ID });
    const storage = memoryStorage();
    const { calls, fetchImpl } = signInFetch();
    const { tokenFn } = fakeTokenFn();

    bindLookupPage(page.doc, { fetchImpl, tokenFn, storage });
    page.signIn.dispatch("click");
    await waitFor(() => page.accountStatus.textContent === "Signed in.");

    const deviceToken = storage.getItem("phrasematch.deviceToken");
    assert.match(deviceToken, /^[0-9a-f]{64}$/);
    const exchange = calls.find((call) => call.url === "/api/v1/sessions/google");
    assert.equal(exchange.headers["x-device-token"], deviceToken, "the exchange carries the stored device token");
    for (const call of calls.filter((c) => c.url !== "/api/v1/sessions/google")) {
      assert.equal(call.headers["x-device-token"], undefined, `${call.url} carries no device token`);
    }
  });
});

describe("history (feature 3)", () => {
  function addHistoryControls(page) {
    const status = new DomElement("p", page.doc);
    status.id = "history-status";
    const list = new DomElement("ol", page.doc);
    list.id = "history-list";
    const more = new DomElement("button", page.doc);
    more.id = "history-more";
    more.hidden = true;
    more.textContent = "Load more";
    page.elements.set("history-status", status);
    page.elements.set("history-list", list);
    page.elements.set("history-more", more);
    page.historyStatus = status;
    page.historyList = list;
    page.historyMore = more;
    return page;
  }

  function controlledLookup() {
    const calls = [];
    const lookupImpl = (phrase, options) => {
      const call = { phrase, options };
      call.promise = new Promise((resolve, reject) => {
        call.resolve = resolve;
        call.reject = reject;
      });
      calls.push(call);
      return call.promise;
    };
    return { calls, lookupImpl };
  }

  const historyRows = (page) => elementsWithTag(page.historyList, "LI");

  it("records a completed lookup and a provider_timeout failure", async () => {
    const page = addHistoryControls(makePage());
    const { calls, lookupImpl } = controlledLookup();
    bindLookupPage(page.doc, { lookupImpl, storage: memoryStorage() });
    await waitFor(() => page.historyStatus.textContent === "No lookups yet.");

    submitOnPage(page, "делать из мухи слона");
    calls[0].resolve({ card: SEED_CARD, servedFrom: "stored" });
    await waitFor(() => historyRows(page).length === 1);

    submitOnPage(page, "небывалая фраза");
    calls[1].reject(new StreamLookupError({ code: "provider_timeout", message: "Provider timed out.", retryable: true }));
    await waitFor(() => historyRows(page).length === 2);

    const rows = historyRows(page);
    assert.equal(rows[0].dataset.outcome, "provider_timeout");
    assert.ok(rows[0].textContent.includes("небывалая фраза"));
    assert.ok(rows[0].textContent.includes("Failed: provider_timeout"));
    assert.equal(rows[1].dataset.outcome, "completed");
    assert.ok(rows[1].textContent.includes("делать из мухи слона"));
    assert.ok(!rows[1].textContent.includes("Failed:"));
  });

  it("records nothing for a superseded lookup", async () => {
    const page = addHistoryControls(makePage());
    const { calls, lookupImpl } = controlledLookup();
    bindLookupPage(page.doc, { lookupImpl, storage: memoryStorage() });
    submitOnPage(page, "первая фраза");
    submitOnPage(page, "вторая фраза");
    calls[1].resolve({ card: SEED_CARD, servedFrom: "stored" });
    await waitFor(() => historyRows(page).length === 1);
    calls[0].reject(new AbortLookupError("cancelled"));
    await delay(25);
    assert.equal(historyRows(page).length, 1);
    assert.ok(historyRows(page)[0].textContent.includes("вторая фраза"));
  });

  it("signed out history stays local and makes no history GET", async () => {
    const page = addHistoryControls(makePage());
    const calls = [];
    const fetchImpl = (url) => {
      calls.push(url);
      return Promise.resolve(new Response("", { status: 404 }));
    };
    const { calls: lookupCalls, lookupImpl } = controlledLookup();
    bindLookupPage(page.doc, { lookupImpl, fetchImpl, storage: memoryStorage() });
    await waitFor(() => page.historyStatus.textContent === "No lookups yet.");
    submitOnPage(page, "делать из мухи слона");
    lookupCalls[0].resolve({ card: SEED_CARD, servedFrom: "stored" });
    await waitFor(() => historyRows(page).length === 1);
    assert.deepEqual(calls, [], "no history request while signed out");
  });

  it("signed in history renders the server page", async () => {
    const page = addHistoryControls(makePage());
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify({ ...ACCOUNT_SESSION, account: true }));
    storage.setItem("phrasematch.history", JSON.stringify([{ phrase: "local only", lookedUpAt: "2026-12-28T10:00:00.000Z", outcome: "completed" }]));
    const fetchImpl = (url) => {
      assert.equal(url, "/api/v1/history?limit=20");
      return Promise.resolve(Response.json(readJson("wire/history-page.json")));
    };
    bindLookupPage(page.doc, { fetchImpl, storage });
    await waitFor(() => historyRows(page).length === 2);
    const rows = historyRows(page);
    assert.ok(rows[0].textContent.includes("делать из мухи слона"));
    assert.ok(rows[1].textContent.includes("Делать из мухи слона"));
    assert.ok(!page.historyList.textContent.includes("local only"), "local rows are not shown signed in");
    assert.equal(page.historyMore.hidden, false, "nextBefore is non-null");
  });

  it("a failed history row fills the field without submitting", async () => {
    const page = addHistoryControls(makePage());
    const storage = memoryStorage();
    storage.setItem("phrasematch.history", JSON.stringify([{ phrase: "небывалая фраза", lookedUpAt: "2026-12-28T10:00:00.000Z", outcome: "unsupported_phrase" }]));
    const { calls, lookupImpl } = controlledLookup();
    bindLookupPage(page.doc, { lookupImpl, storage });
    await waitFor(() => historyRows(page).length === 1);
    const button = elementsWithTag(page.historyList, "BUTTON")[0];
    button.dispatch("click");
    assert.equal(page.input.value, "небывалая фраза");
    assert.equal(page.doc.activeElement, page.input);
    assert.equal(calls.length, 0, "a failed row makes no lookup");
  });

  it("a completed history row fills the field and submits", async () => {
    const page = addHistoryControls(makePage());
    const storage = memoryStorage();
    storage.setItem("phrasematch.history", JSON.stringify([{ phrase: "делать из мухи слона", lookedUpAt: "2026-12-28T10:00:00.000Z", outcome: "completed" }]));
    const { calls, lookupImpl } = controlledLookup();
    bindLookupPage(page.doc, { lookupImpl, storage });
    await waitFor(() => historyRows(page).length === 1);
    elementsWithTag(page.historyList, "BUTTON")[0].dispatch("click");
    assert.equal(page.input.value, "делать из мухи слона");
    assert.equal(calls.length, 1);
    assert.equal(calls[0].phrase, "делать из мухи слона");
  });

  it("a rejected history credential falls back to the local list", async () => {
    const page = addHistoryControls(makePage());
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify({ ...ACCOUNT_SESSION, account: true }));
    storage.setItem("phrasematch.history", JSON.stringify([{ phrase: "local phrase", lookedUpAt: "2026-12-28T10:00:00.000Z", outcome: "completed" }]));
    const fetchImpl = () => Promise.resolve(new Response("", { status: 401 }));
    bindLookupPage(page.doc, { fetchImpl, storage });
    await waitFor(() => historyRows(page).length === 1 && storage.getItem("phrasematch.session") === null);
    assert.ok(page.historyList.textContent.includes("local phrase"));
  });

  it("Load more appends the next server page", async () => {
    const page = addHistoryControls(makePage());
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify({ ...ACCOUNT_SESSION, account: true }));
    const pageOne = readJson("wire/history-page.json");
    const pageTwo = { items: [pageOne.items[0]], nextBefore: null };
    const fetchImpl = (url) =>
      Promise.resolve(Response.json(url.includes("before=") ? pageTwo : pageOne));
    bindLookupPage(page.doc, { fetchImpl, storage });
    await waitFor(() => historyRows(page).length === 2 && page.historyMore.hidden === false);
    page.historyMore.dispatch("click");
    await waitFor(() => historyRows(page).length === 3 && page.historyMore.hidden === true);
  });

  it("Load more ignores a second click while a page is in flight", async () => {
    const page = addHistoryControls(makePage());
    const storage = memoryStorage();
    storage.setItem("phrasematch.session", JSON.stringify({ ...ACCOUNT_SESSION, account: true }));
    const pageOne = readJson("wire/history-page.json");
    const pageTwo = { items: [pageOne.items[0]], nextBefore: "42" };
    const pageThree = { items: [pageOne.items[1]], nextBefore: null };
    const beforeCalls = [];
    const pendingResolves = [];
    const fetchImpl = (url) => {
      if (!url.includes("before=")) return Promise.resolve(Response.json(pageOne));
      beforeCalls.push(url);
      return new Promise((resolve) => pendingResolves.push(resolve));
    };
    bindLookupPage(page.doc, { fetchImpl, storage });
    await waitFor(() => historyRows(page).length === 2 && page.historyMore.hidden === false);

    // Two quick clicks both read the same cursor; only the first may fetch,
    // so the page is appended once instead of twice.
    page.historyMore.dispatch("click");
    page.historyMore.dispatch("click");
    assert.equal(beforeCalls.length, 1, "two quick clicks fetch the cursor only once");
    assert.equal(beforeCalls[0], "/api/v1/history?limit=20&before=9007199254740993");

    pendingResolves.shift()(Response.json(pageTwo));
    await waitFor(() => historyRows(page).length === 3 && page.historyMore.hidden === false);

    // The guard resets once the page lands: the next click pages on from the
    // new cursor.
    page.historyMore.dispatch("click");
    assert.equal(beforeCalls.length, 2, "a click after the page lands fetches again");
    assert.equal(beforeCalls[1], "/api/v1/history?limit=20&before=42");
    pendingResolves.shift()(Response.json(pageThree));
    await waitFor(() => historyRows(page).length === 4 && page.historyMore.hidden === true);
  });
});

describe("renderCard copy contract (card.mjs)", () => {
  it("renders without Copy controls for two-argument callers", () => {
    const doc = {
      createElement: (tagName) => new DomElement(tagName, doc),
      createTextNode: (data) => new DomText(data),
    };
    const container = doc.createElement("div");
    renderCard(container, SEED_CARD);
    assert.equal(elementsWithTag(container, "BUTTON").length, 0, "no Copy controls");
    assert.ok(container.textContent.includes(SEED_CARD.content.source.phrase));
  });
});