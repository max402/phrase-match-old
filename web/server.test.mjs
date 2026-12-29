// Tests for the browser companion (T-015): web/server.mjs, the proxy
// behaviour the ticket requires, and the supersession-safe submission
// session and page wiring in web/app.mjs. Runs offline on Node 24:
//
//   node --test web/server.test.mjs        (or web/*.test.mjs)
//
// Every proxy test runs against a controlled mock upstream started on an
// ephemeral port, which records the requests that reach it (method, path,
// headers, parsed phrase), holds chosen streams open, and reports when a
// held connection closes. Its redirect phrases answer 307/308 with
// Location set to the lookup route itself: that is the only path the proxy
// forwards, so a client that wrongly replayed the POST arrives back at this
// mock and is counted, in Node and in a browser alike.
//
// Cases that depend on a stream *not* closing are given a deadline
// (withDeadline): a buffering or cancellation regression must fail the suite
// quickly, not hang it, and must not hold withProxy's two servers open.
//
// The page wiring in web/app.mjs is tested against a minimal DOM double (the
// same DOM APIs web/card.mjs and web/app.mjs use) driven through
// startFromDocument and a real form submit, so the assertions are about the
// text a user would actually read in the live region.
//
// The standalone manual-browser mode is:
//
//   node web/server.test.mjs --serve-mock
//
// which serves the real companion on http://127.0.0.1:4173 against the mock
// upstream, printing every POST the upstream sees so a redirect check can be
// verified by its exact POST count in a real browser: the phrases "hold…"
// hold their stream open, and "redirect307"/"redirect308" answer with that
// redirect.

import { createServer, request as httpRequest } from "node:http";
import { connect } from "node:net";
import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import {
  LOOKUP_ROUTE,
  MAX_REQUEST_BYTES,
  STATIC_ROUTES,
  parseBackendUrl,
  startProxy,
} from "./server.mjs";
import { createSession, startFromDocument } from "./app.mjs";
import {
  AbortLookupError,
  HttpLookupError,
  StreamLookupError,
  TransportLookupError,
  lookup,
} from "./lookup-client.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));

/** The shared wire fixture the mock upstream replays for its default case. */
const GENERATED_SSE = readFileSync(
  path.resolve(here, "..", "contract", "fixtures", "wire", "generated.sse"),
  "utf8"
);

const lookupBody = (phrase) =>
  JSON.stringify({ phrase, sourceLanguage: "ru", targetLanguages: ["de", "en"] });

// --- helpers ------------------------------------------------------------------

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function waitFor(predicate, { timeoutMs = 3000, intervalMs = 5 } = {}) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    if (predicate()) return;
    if (Date.now() >= deadline) throw new Error("waitFor: the condition never became true");
    await delay(intervalMs);
  }
}

/**
 * How long a case may wait for a stream that is supposed to close: these
 * operations take milliseconds, so 4s is room to spare on a loaded machine
 * and far short of hanging the suite (or withProxy's two servers) when a
 * buffering or cancellation regression keeps the stream open.
 */
const HOLD_DEADLINE_MS = 4000;

/** Await `promise` under `label`, giving up after `ms` and naming the wait. */
async function withDeadline(promise, label, ms = HOLD_DEADLINE_MS) {
  // A promise that loses the race must not report its own late rejection as
  // an unhandled rejection on top of the timeout this call raises.
  promise.catch(() => {});
  let timer;
  try {
    return await Promise.race([
      promise,
      new Promise((_resolve, reject) => {
        timer = setTimeout(() => reject(new Error(`${label}: timed out after ${ms}ms`)), ms);
      }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}

function listen(server, port = 0) {
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(port, "127.0.0.1", () => {
      server.removeListener("error", reject);
      resolve(server.address().port);
    });
  });
}

function close(server) {
  return new Promise((resolve) => {
    server.close(() => resolve());
    server.closeAllConnections?.();
  });
}

function sseFrame(event, data) {
  return `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
}

/** The issued-session body the mock's session routes answer (#314). */
const MOCK_ISSUED_SESSION = {
  principalId: "00000000-0000-4000-8000-00000000000d",
  credential: "mock-session-credential",
  expiresAt: "2027-01-01T00:00:00Z",
  nonce: "mock-sign-in-nonce",
};

// --- durable job fixtures (#282) --------------------------------------------------

/** The job id the mvp job fixtures carry; the mock answers it verbatim. */
const JOB_ID = "0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4";

/** The status document the mock's job submit answers verbatim (#282). */
const MOCK_JOB_STATUS = JSON.parse(
  readFileSync(path.resolve(here, "..", "contract", "fixtures", "mvp", "job-submit.json"), "utf8")
);

/** The job events body the mock streams verbatim: the stored-hit fixture. */
const JOB_EVENTS_SSE = readFileSync(
  path.resolve(here, "..", "contract", "fixtures", "mvp", "job-stored.sse"),
  "utf8"
);

/** The mock's match for a forwarded job events pathname (#282). */
const MOCK_JOB_EVENTS_PATTERN = /^\/api\/v1\/lookup-jobs\/[0-9a-f-]{36}\/events$/;

/** An installation's device token shape: 32 random bytes as 64 hex chars. */
const DEVICE_TOKEN = "b1af4d9c0e7f4a2b8c3d5e6f70819293a4b5c6d7e8f90a1b2c3d4e5f60718293";

const HOLD_ACCEPTED = { requestId: "00000000-0000-4000-8000-00000000000a" };
const HOLD_PREVIEW = {
  meaning: "Held provisional meaning for the supersession checks.",
  language: "de",
  variant: {
    phrase: "ein gehaltener Probevariant",
    register: "mock",
    closenessNote: "Mock preview used by the held-stream cases.",
    example: "Eine hold, damit der Stream offen bleibt.",
  },
};

/**
 * A controlled mock backend.
 *
 * - GET /health answers the liveness body (the proxy must not forward it).
 * - Any /api/v1/sessions/… path answers the issued-session-shaped body
 *   (201, or 200 for GET), so a forwarded session request (#314) is visible
 *   in `requests` with its headers and body.
 * - POST /api/v1/lookup-jobs answers the fixture's status document and GET
 *   /api/v1/lookup-jobs/<uuid>/events streams the stored-hit job fixture
 *   (#282), so a forwarded job request is visible in `requests` too.
 * - POST /api/v1/lookups routes on the submitted phrase:
 *   - "hold…": accepted + preview, then held open until the client goes
 *     away; each held connection records `closed` and a promise that
 *     resolves when the upstream sees the connection close.
 *   - "redirect307"/"redirect308": a 307/308 whose Location is the lookup
 *     route itself. The proxy forwards that route and no other, so this is
 *     the one redirect destination at which a wrongly replayed POST would
 *     show up here as an extra request — in a browser as well as in Node.
 *   - "fail503": the contract's busy envelope.
 *   - anything else: the shared generated.sse fixture, frame by frame.
 *
 * Every arriving request is recorded in `requests` with its method, path,
 * headers and parsed phrase, so tests can assert what never reached here; the
 * `onRequest` hook lets the manual --serve-mock mode print the running POST
 * count, which is how a redirect check is verified in a browser.
 */
function createMockUpstream({ onRequest, onUpstreamClosed } = {}) {
  const requests = [];
  const heldConnections = [];
  let heldOpen = 0;
  let lookupPosts = 0;

  const server = createServer((req, res) => {
    const chunks = [];
    req.on("data", (chunk) => chunks.push(chunk));
    req.on("end", () => {
      const body = Buffer.concat(chunks).toString("utf8");
      const pathname = (req.url ?? "/").split("?", 1)[0];
      let phrase = null;
      try {
        phrase = JSON.parse(body).phrase ?? null;
      } catch {
        // A non-JSON body is recorded as null; routing falls through.
      }
      const isLookupPost = req.method === "POST" && pathname === LOOKUP_ROUTE;
      requests.push({ method: req.method, pathname, headers: req.headers, phrase, body });
      if (isLookupPost) lookupPosts += 1;
      onRequest?.({ method: req.method, pathname, phrase, lookupPosts });

      const json = (status, payload) => {
        const text = JSON.stringify(payload);
        res.writeHead(status, {
          "content-type": "application/json; charset=utf-8",
          "content-length": Buffer.byteLength(text),
        });
        res.end(text);
      };

      if (req.method === "GET" && pathname === "/health") {
        json(200, { status: "ok" });
        return;
      }
      // The session routes (#314): any listed session path answers an
      // issued-session-shaped 201 (200 for GET /current), so the test can
      // prove the proxy forwarded the request, its headers and its body, and
      // piped the response through. Which paths are listed is the proxy's
      // call and what the proxy test below asserts.
      if (pathname.startsWith("/api/v1/sessions/")) {
        json(req.method === "GET" ? 200 : 201, MOCK_ISSUED_SESSION);
        return;
      }
      // The durable job routes (#282): the submit answers the fixture's
      // status document and the events GET streams the stored-hit job
      // fixture, so a forwarded job request is visible here with its
      // headers, its path and its body, and the real lookup client can
      // consume the job stream end to end through the proxy. A submit
      // whose phrase starts with "reset" answers 201 and starts a partial
      // status body, then the socket dies before the body finishes — the
      // way a backend-to-proxy connection reset looks (review T1). The
      // response carries no content-length, so it is chunked and the
      // proxy's job of telling a clean end from a failed one is observable.
      if (req.method === "POST" && pathname === "/api/v1/lookup-jobs") {
        if (typeof phrase === "string" && phrase.startsWith("reset")) {
          res.writeHead(201, { "content-type": "application/json; charset=utf-8" });
          res.write(JSON.stringify(MOCK_JOB_STATUS).slice(0, 24));
          setTimeout(() => res.destroy(), 10);
          return;
        }
        json(201, MOCK_JOB_STATUS);
        return;
      }
      if (req.method === "GET" && MOCK_JOB_EVENTS_PATTERN.test(pathname)) {
        res.writeHead(200, {
          "content-type": "text/event-stream; charset=utf-8",
          "cache-control": "no-store",
        });
        res.end(JOB_EVENTS_SSE);
        return;
      }
      if (!isLookupPost) {
        json(404, { code: "not_found", message: "Mock: no such route.", retryable: false });
        return;
      }

      const phraseText = typeof phrase === "string" ? phrase : "";

      if (phraseText.startsWith("hold")) {
        res.writeHead(200, {
          "content-type": "text/event-stream; charset=utf-8",
          "cache-control": "no-store",
        });
        res.write(sseFrame("accepted", HOLD_ACCEPTED));
        res.write(sseFrame("preview", HOLD_PREVIEW));
        const connection = { closed: false };
        connection.closedPromise = new Promise((resolve) => {
          connection.resolveClosed = resolve;
        });
        heldConnections.push(connection);
        heldOpen += 1;
        res.on("close", () => {
          if (res.writableEnded) return;
          connection.closed = true;
          heldOpen -= 1;
          connection.resolveClosed();
          // The manual --serve-mock mode prints this, which is how the
          // supersession check (AC6) is visible at the upstream in a browser.
          onUpstreamClosed?.({ phrase: phraseText, heldOpen });
        });
        // Held open: no end() until the client (the proxy) goes away.
        return;
      }

      if (phraseText === "redirect307" || phraseText === "redirect308") {
        // The destination is the lookup route itself, because that is the only
        // path the companion forwards: a client that wrongly replayed the POST
        // comes back here and lands in `requests` / `lookupPosts`, which is
        // what makes "no second POST" a check rather than an assumption. A
        // relative Location resolves against the companion in a browser, so
        // the same holds there.
        res.writeHead(phraseText === "redirect307" ? 307 : 308, {
          location: LOOKUP_ROUTE,
          "content-type": "text/plain; charset=utf-8",
        });
        res.end("redirecting");
        return;
      }

      if (phraseText === "fail503") {
        json(503, { code: "busy", message: "The mock backend is busy.", retryable: true });
        return;
      }

      // Default: replay the shared generated fixture frame by frame, so the
      // real lookup client can consume a contract-valid stream end to end.
      res.writeHead(200, {
        "content-type": "text/event-stream; charset=utf-8",
        "cache-control": "no-store",
      });
      const blocks = GENERATED_SSE.split("\n\n");
      let index = 0;
      const writeNext = () => {
        if (res.writableEnded) return;
        if (index >= blocks.length) {
          res.end();
          return;
        }
        res.write(`${blocks[index]}\n\n`);
        index += 1;
        setTimeout(writeNext, 5);
      };
      writeNext();
      res.on("close", () => {
        if (!res.writableEnded) res.destroy();
      });
    });
  });

  return {
    server,
    requests,
    heldConnections,
    get heldOpen() {
      return heldOpen;
    },
    get lookupPosts() {
      return lookupPosts;
    },
    close: () => close(server),
  };
}

/** Start a mock upstream plus a proxy pointed at it; tear both down after. */
async function withProxy(run, { backendUrl } = {}) {
  const mock = createMockUpstream();
  const mockPort = await listen(mock.server);
  const proxy = await startProxy({
    backendUrl: backendUrl ?? `http://127.0.0.1:${mockPort}`,
    port: 0,
  });
  const context = { mock, mockPort, proxy, proxyPort: proxy.port };
  try {
    await run(context);
  } finally {
    await proxy.close();
    await mock.close();
  }
}

/** One HTTP request with fully controlled headers (Host, Origin, …). */
function rawRequest(port, { method = "GET", pathname = "/", headers = {}, body } = {}) {
  return new Promise((resolve, reject) => {
    const req = httpRequest({ host: "127.0.0.1", port, method, path: pathname, headers }, (res) => {
      const chunks = [];
      res.on("data", (chunk) => chunks.push(chunk));
      res.on("end", () =>
        resolve({
          status: res.statusCode,
          headers: res.headers,
          body: Buffer.concat(chunks).toString("utf8"),
        })
      );
      res.on("error", reject);
    });
    req.on("error", reject);
    req.end(body);
  });
}

/**
 * A streaming POST whose first *complete* SSE frame (terminated by a blank
 * line) is delivered as soon as it arrives, and whose client side can be
 * destroyed mid-stream to simulate the browser going away.
 *
 * The whole response is buffered from the first byte: a second listener
 * attached after the response event can miss the chunks the socket already
 * emitted in that same tick, so `bodyPromise` is the way to read the full
 * body.
 */
function streamPost(port, { phrase, headers = {}, pathname = LOOKUP_ROUTE } = {}) {
  let resolveResponse;
  const responsePromise = new Promise((resolve) => {
    resolveResponse = resolve;
  });
  let resolveFrame;
  const firstFrame = new Promise((resolve) => {
    resolveFrame = resolve;
  });
  let resolveBody;
  let rejectBody;
  const bodyPromise = new Promise((resolve, reject) => {
    resolveBody = resolve;
    rejectBody = reject;
  });
  // A stream the test destroys mid-flight settles nobody; keep that
  // rejection from surfacing as unhandled.
  bodyPromise.catch(() => {});
  const chunks = [];
  let buffer = "";
  let frameDone = false;
  const req = httpRequest(
    {
      host: "127.0.0.1",
      port,
      method: "POST",
      path: pathname,
      headers: {
        "content-type": "application/json",
        accept: "text/event-stream",
        ...headers,
      },
    },
    (res) => {
      resolveResponse(res);
      res.on("data", (chunk) => {
        chunks.push(chunk);
        if (frameDone) return;
        buffer += chunk.toString("utf8");
        const blank = buffer.indexOf("\n\n");
        if (blank !== -1) {
          frameDone = true;
          resolveFrame(buffer.slice(0, blank + 2));
        }
      });
      res.on("end", () => resolveBody(Buffer.concat(chunks).toString("utf8")));
      res.on("error", rejectBody);
    }
  );
  req.on("error", rejectBody);
  req.end(lookupBody(phrase));
  return {
    responsePromise,
    firstFrame,
    bodyPromise,
    destroy: () => req.destroy(),
    req,
  };
}

/**
 * A POST over a bare socket with no Host header at all (http.request always
 * fills one in, even from an empty string), answered by the whole response
 * because the request asks for Connection: close.
 */
function postWithoutHost(port, body) {
  return new Promise((resolve, reject) => {
    const payload = Buffer.from(body);
    const raw =
      `POST ${LOOKUP_ROUTE} HTTP/1.0\r\n` +
      `Content-Type: application/json\r\n` +
      `Content-Length: ${payload.length}\r\n` +
      `Connection: close\r\n` +
      `\r\n`;
    const socket = connect(port, "127.0.0.1", () => socket.end(raw + payload));
    let data = "";
    socket.on("data", (chunk) => {
      data += chunk.toString("utf8");
    });
    socket.on("error", reject);
    socket.on("close", () => resolve(data));
  });
}


/** The real lookup client aimed at a running companion proxy. */
function proxiedLookup(proxyPort) {
  const fetchImpl = (url, init) => fetch(`http://127.0.0.1:${proxyPort}${url}`, init);
  return (phrase, options) => lookup(phrase, { ...options, fetchImpl });
}

/**
 * The real lookup client on the jobs transport (#282), aimed at a running
 * companion proxy: one device token and one fresh pending attempt per
 * lookup, as the page will use them once it switches over.
 */
function proxiedJobsLookup(proxyPort) {
  const fetchImpl = (url, init) => fetch(`http://127.0.0.1:${proxyPort}${url}`, init);
  return (phrase, options) =>
    lookup(phrase, {
      ...options,
      transport: "jobs",
      deviceToken: DEVICE_TOKEN,
      pending: { phrase: null, key: null },
      fetchImpl,
    });
}

// --- test doubles for the session and page-wiring tests ------------------------

// What the card the mock streams by default displays, taken from
// contract/fixtures/wire/generated.sse: the source phrase, the first ranked
// German variant and the first ranked English variant.
const FIXTURE_SOURCE_PHRASE = "делать из мухи слона";
const FIXTURE_GERMAN = "aus einer Mücke einen Elefanten machen";
const FIXTURE_ENGLISH = "to make a mountain out of a molehill";
const FIXTURE_WARNING = "aus einer Fliege einen Elefanten machen";

/**
 * Wrap a lookup so a test can see the events the page was handed, in order.
 * The page does not await its own submission, so this is how a test proves a
 * provisional frame arrived before the completed card instead of hoping a
 * poll happens to land between the two.
 */
function recordingLookup(inner, events) {
  return (phrase, options) =>
    inner(phrase, {
      ...options,
      onEvent: (name, data) => {
        events.push(name);
        options.onEvent?.(name, data);
      },
    });
}

/**
 * A DOM double for web/app.mjs's page wiring: only the DOM APIs app.mjs and
 * card.mjs use (createElement, createTextNode, appendChild, removeChild,
 * firstChild, textContent, lang — the set card.test.mjs relies on) plus
 * getElementById, dataset and an event listener, so the real
 * startFromDocument can be driven without a browser.
 */
class DomText {
  constructor(data) {
    this.nodeType = 3;
    this._data = String(data);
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
    this.dataset = {};
    this.lang = "";
    this.value = "";
    this.listeners = new Map();
  }
  get firstChild() {
    return this.childNodes[0] ?? null;
  }
  appendChild(node) {
    this.childNodes.push(node);
    return node;
  }
  removeChild(node) {
    const index = this.childNodes.indexOf(node);
    if (index === -1) throw new Error("removeChild: node is not a child");
    this.childNodes.splice(index, 1);
    return node;
  }
  get textContent() {
    return this.childNodes.map((child) => child.textContent).join("");
  }
  set textContent(value) {
    this.childNodes = [new DomText(value)];
  }
  addEventListener(type, handler) {
    const handlers = this.listeners.get(type) ?? [];
    handlers.push(handler);
    this.listeners.set(type, handlers);
  }
  /** Fire the listeners for `type` with a preventable event; return it. */
  dispatch(type) {
    const event = {
      type,
      defaultPrevented: false,
      preventDefault: () => {
        event.defaultPrevented = true;
      },
    };
    for (const handler of this.listeners.get(type) ?? []) handler(event);
    return event;
  }
}

/** The page web/index.html provides, as far as app.mjs needs it. */
function makePage() {
  const doc = {
    createElement: (tagName) => new DomElement(tagName, doc),
    createTextNode: (data) => new DomText(data),
    getElementById: (id) => page.elements.get(id) ?? null,
  };
  const elements = new Map();
  for (const [id, tagName] of [
    ["lookup-form", "form"],
    ["phrase", "input"],
    ["status", "p"],
    ["result", "div"],
  ]) {
    const el = new DomElement(tagName, doc);
    el.id = id;
    elements.set(id, el);
  }
  const page = {
    doc,
    elements,
    form: elements.get("lookup-form"),
    input: elements.get("phrase"),
    status: elements.get("status"),
    result: elements.get("result"),
  };
  return page;
}

/**
 * Wire a page double to a session and submit `phrase` through the real form
 * listener. The page does not await its own submission, so the caller waits
 * for the visible result with waitFor.
 */
function submitOnPage(page, phrase) {
  page.input.value = phrase;
  const event = page.form.dispatch("submit");
  assert.equal(event.defaultPrevented, true, "the page drives the lookup itself");
  return event;
}

function recordingView(log) {
  return {
    setStatus: (text) => log.push(["status", text]),
    showPreview: (preview) => log.push(["preview", preview.meaning]),
    showCard: (card) => log.push(["card", card.content.source.phrase]),
    clearResult: () => log.push(["clear"]),
  };
}

function previewPayload(meaning) {
  return {
    meaning,
    language: "de",
    variant: {
      phrase: `variante für ${meaning}`,
      register: "test",
      closenessNote: "Test variant.",
      example: "Ein Testbeispiel.",
    },
  };
}

function cardPayload(phrase) {
  return {
    content: {
      source: { phrase, language: "ru" },
      meaning: `Meaning of ${phrase}.`,
      targets: [],
      usageNotes: [],
      origin: { status: "unknown", note: "Test origin." },
    },
  };
}

// --- standalone --serve-mock mode ----------------------------------------------

async function serveMockMode() {
  const mock = createMockUpstream({
    // The two manual checks the ticket asks for are counted here, so a human
    // in a real browser can read the POST count and the upstream close off the
    // terminal instead of guessing: redirect307/308 must leave the count at 1,
    // and supersessioning a held phrase must print its close line.
    onRequest: ({ method, pathname, phrase, lookupPosts }) => {
      console.log(
        `[upstream] ${method} ${pathname} → POST #${lookupPosts} phrase=${JSON.stringify(phrase ?? "")}`
      );
    },
    onUpstreamClosed: ({ phrase, heldOpen }) => {
      console.log(`[upstream] stream for ${JSON.stringify(phrase)} closed, ${heldOpen} held open`);
    },
  });
  const mockPort = await listen(mock.server);
  let proxy;
  try {
    proxy = await startProxy({ backendUrl: `http://127.0.0.1:${mockPort}`, port: 4173 });
  } catch (cause) {
    console.error(`Could not start the companion on port 4173: ${cause?.message ?? cause}`);
    console.error("Is another copy of the companion already running?");
    await mock.close();
    process.exitCode = 1;
    return;
  }
  console.log(`Mock upstream on http://127.0.0.1:${mockPort}; companion on http://127.0.0.1:${proxy.port}`);
  console.log("Phrases:");
  console.log("  anything else   streams the shared generated.sse fixture (a full card)");
  console.log("  hold…           sends accepted + preview, then holds the stream open");
  console.log("                  (submit one held phrase, then another: the first");
  console.log("                  upstream stream must close and only the second can update)");
  console.log(`  redirect307     answers 307 with Location: ${LOOKUP_ROUTE} (one POST only)`);
  console.log(`  redirect308     answers 308 with Location: ${LOOKUP_ROUTE} (one POST only)`);
  console.log("                  the page must show the redirect explanation, and");
  console.log("                  [upstream] must stay at POST #1 — no replayed POST");
  console.log("  fail503         answers the busy envelope");
  const shutdown = () => {
    Promise.allSettled([proxy.close(), mock.close()]).then(() => process.exit(0));
  };
  process.on("SIGINT", shutdown);
  process.on("SIGTERM", shutdown);
}

// --- tests ----------------------------------------------------------------------

if (process.argv.includes("--serve-mock")) {
  await serveMockMode();
} else {
  describe("companion server: backend URL validation", () => {
    it("accepts loopback http origins", () => {
      assert.equal(parseBackendUrl("http://127.0.0.1:8080"), "http://127.0.0.1:8080");
      assert.equal(parseBackendUrl("http://localhost:9"), "http://localhost:9");
      assert.equal(parseBackendUrl("http://127.0.0.1:8080/"), "http://127.0.0.1:8080");
      assert.equal(parseBackendUrl("http://[::1]:8080"), "http://[::1]:8080");
    });

    it("refuses non-loopback, non-http and path-carrying URLs", () => {
      assert.throws(() => parseBackendUrl("http://example.com:8080"), /loopback/);
      assert.throws(() => parseBackendUrl("https://127.0.0.1:8080"), /http URL/);
      assert.throws(() => parseBackendUrl("http://127.0.0.1:8080/api"), /bare origin/);
      assert.throws(() => parseBackendUrl("not a url"), /not a URL/);
    });
  });

  describe("companion server: default listener binding", () => {
    it("binds the default companion listener to IPv4 loopback", async () => {
      // #195 AC1: the local boundary. Started with no host override, the
      // companion listens on the IPv4 loopback only — never a wildcard, an
      // IPv6-only address, or anything a remote caller could reach without
      // the account and sign-in work (docs/plan/hosting-deployment.md §1).
      const proxy = await startProxy({ port: 0 });
      try {
        const address = proxy.server.address();
        assert.notEqual(address, null, "the proxy is listening");
        assert.equal(address.address, "127.0.0.1");
        assert.equal(address.port, proxy.port);
      } finally {
        await proxy.close();
      }
    });
  });

  describe("companion proxy: routes", () => {
    it("serves every allowlisted static route and nothing else", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        for (const [pathname, [file, contentType]] of Object.entries(STATIC_ROUTES)) {
          const res = await rawRequest(proxyPort, { pathname });
          assert.equal(res.status, 200, `${pathname} should be served`);
          assert.equal(res.headers["content-type"], contentType, pathname);
          assert.ok(res.body.length > 0, `${pathname} should have a body`);
          assert.equal(
            res.body,
            readFileSync(path.join(here, file), "utf8"),
            `${pathname} should serve ${file}`
          );
        }
        // The proxy's own source is not a static route.
        assert.equal((await rawRequest(proxyPort, { pathname: "/server.mjs" })).status, 404);
        assert.equal((await rawRequest(proxyPort, { pathname: "/server.test.mjs" })).status, 404);
        // No traversal or query trick leaves the allowlist.
        assert.equal((await rawRequest(proxyPort, { pathname: "/../server.mjs" })).status, 404);
        assert.equal((await rawRequest(proxyPort, { pathname: "/index.html/../server.mjs" })).status, 404);
        assert.equal((await rawRequest(proxyPort, { pathname: "/?next=/server.mjs" })).status, 200);
        // Unknown routes are refused here with the contract envelope.
        const missing = await rawRequest(proxyPort, { pathname: "/nope" });
        assert.equal(missing.status, 404);
        assert.equal(JSON.parse(missing.body).code, "not_found");
        // Backend routes are not forwarded wholesale: /health stays here.
        assert.equal((await rawRequest(proxyPort, { pathname: "/health" })).status, 404);
        assert.equal((await rawRequest(proxyPort, { method: "POST", pathname: "/api/v1/cards", body: "{}" })).status, 404);
        // Methods: static routes are GET/HEAD only, the lookup route POST only.
        assert.equal((await rawRequest(proxyPort, { method: "POST", pathname: "/index.html", body: "" })).status, 405);
        assert.equal((await rawRequest(proxyPort, { pathname: LOOKUP_ROUTE })).status, 405);
        // None of the above ever reached the upstream.
        assert.deepEqual(mock.requests, []);
      });
    });

    it("serves /device-token.mjs", async () => {
      // AC7: the device-token module the page's jobs transport imports is
      // an exact static route, served as this directory's file.
      await withProxy(async ({ proxyPort }) => {
        const res = await rawRequest(proxyPort, { pathname: "/device-token.mjs" });
        assert.equal(res.status, 200, "/device-token.mjs should be served");
        assert.equal(res.headers["content-type"], "text/javascript; charset=utf-8");
        assert.equal(
          res.body,
          readFileSync(path.join(here, "device-token.mjs"), "utf8"),
          "/device-token.mjs should serve device-token.mjs"
        );
      });
    });

    it("serves a phrase input with no maxlength: the cap is in code points", async () => {
      // HTML maxlength counts UTF-16 code units while the contract caps the
      // phrase at 160 Unicode code points (web/contract-validate.mjs counts
      // code points, and its emoji cases are tested), so a maxlength here
      // would block a phrase of 100 emoji — 100 code points the backend
      // accepts, 200 UTF-16 units the attribute counts. The refusal belongs to
      // the contract's typed error path, not to the attribute.
      const html = readFileSync(path.join(here, "index.html"), "utf8");
      const input = html.match(/<input[\s\S]*?\/>/);
      assert.ok(input !== null, "the page has the phrase input");
      assert.ok(!/\bmaxlength=/i.test(input[0]), `length must stay the contract's call, got:\n${input[0]}`);
      assert.ok(/\bid="phrase"/.test(input[0]), "the input keeps its id");
      assert.ok(/\blang="ru"/.test(input[0]), "the input stays marked as Russian");
      assert.ok(/\brequired\b/.test(input[0]), "an empty submission stays refused");
    });

    it("refuses an oversized lookup body with the contract envelope", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const res = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ phrase: "x".repeat(MAX_REQUEST_BYTES) }),
        });
        assert.equal(res.status, 413);
        assert.equal(JSON.parse(res.body).code, "payload_too_large");
        assert.deepEqual(mock.requests, []);
      });
    });
  });

  describe("companion proxy: session routes (#314)", () => {
    it("forwards POST /api/v1/sessions/google with Authorization and refuses an unlisted session path (AC1)", async () => {
      await withProxy(async ({ mock, mockPort, proxyPort }) => {
        const idTokenBody = JSON.stringify({ idToken: "google-id-token" });
        const res = await rawRequest(proxyPort, {
          method: "POST",
          pathname: "/api/v1/sessions/google",
          headers: {
            "content-type": "application/json",
            authorization: "Bearer anon-credential",
            "x-device-token": "device-token-9",
            cookie: "session=abc",
          },
          body: idTokenBody,
        });
        // The mock's 201 is piped through untouched.
        assert.equal(res.status, 201);
        assert.equal(JSON.parse(res.body).credential, MOCK_ISSUED_SESSION.credential);

        // The request reached the upstream rebuilt: backend Host, no browser
        // Origin or cookie, and the session allowlist carries Authorization
        // and X-Device-Token plus the body verbatim.
        assert.equal(mock.requests.length, 1);
        const upstream = mock.requests[0];
        assert.equal(upstream.method, "POST");
        assert.equal(upstream.pathname, "/api/v1/sessions/google");
        assert.equal(upstream.headers.host, `127.0.0.1:${mockPort}`);
        assert.equal(upstream.headers.authorization, "Bearer anon-credential");
        assert.equal(upstream.headers["x-device-token"], "device-token-9");
        assert.equal(upstream.headers["content-type"], "application/json");
        assert.equal(upstream.headers.cookie, undefined);
        assert.equal(upstream.headers.origin, undefined);
        assert.equal(upstream.body, idTokenBody);

        // The other listed session routes forward with their own method.
        const anon = await rawRequest(proxyPort, {
          method: "POST",
          pathname: "/api/v1/sessions/anonymous",
        });
        assert.equal(anon.status, 201);
        const current = await rawRequest(proxyPort, {
          method: "GET",
          pathname: "/api/v1/sessions/current",
          headers: { authorization: "Bearer anon-credential" },
        });
        assert.equal(current.status, 200);
        const nonce = await rawRequest(proxyPort, {
          method: "POST",
          pathname: "/api/v1/sessions/google/nonce",
          headers: { authorization: "Bearer anon-credential" },
        });
        assert.equal(nonce.status, 201);
        const restore = await rawRequest(proxyPort, {
          method: "POST",
          pathname: "/api/v1/sessions/google/restore",
          headers: { "content-type": "application/json", authorization: "Bearer anon-credential" },
          body: idTokenBody,
        });
        assert.equal(restore.status, 201);

        assert.deepEqual(
          mock.requests.map((request) => [request.method, request.pathname, request.headers.authorization ?? null]),
          [
            ["POST", "/api/v1/sessions/google", "Bearer anon-credential"],
            ["POST", "/api/v1/sessions/anonymous", null],
            ["GET", "/api/v1/sessions/current", "Bearer anon-credential"],
            ["POST", "/api/v1/sessions/google/nonce", "Bearer anon-credential"],
            ["POST", "/api/v1/sessions/google/restore", "Bearer anon-credential"],
          ]
        );

        // An unlisted session path is refused here with the contract's 404
        // and never reaches the upstream.
        const unlisted = await rawRequest(proxyPort, {
          method: "POST",
          pathname: "/api/v1/sessions/profile",
          headers: { "content-type": "application/json" },
          body: "{}",
        });
        assert.equal(unlisted.status, 404);
        assert.equal(JSON.parse(unlisted.body).code, "not_found");
        assert.equal((await rawRequest(proxyPort, { pathname: "/api/v1/sessions" })).status, 404);
        // A listed route answered with another method is a 405, also local.
        assert.equal((await rawRequest(proxyPort, { method: "GET", pathname: "/api/v1/sessions/google" })).status, 405);
        assert.equal((await rawRequest(proxyPort, { method: "POST", pathname: "/api/v1/sessions/current", body: "" })).status, 405);
        // None of the refused requests reached the upstream.
        await delay(50);
        assert.equal(mock.requests.length, 5);
      });
    });

    it("keeps the lookup route's narrower header allowlist", async () => {
      // The session allowlist does not widen the lookup route: a Bearer
      // credential on a lookup POST still stays at the proxy.
      await withProxy(async ({ mock, proxyPort }) => {
        const res = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: {
            "content-type": "application/json",
            authorization: "Bearer anon-credential",
            "x-device-token": "device-token-9",
          },
          body: lookupBody("fail503"),
        });
        assert.equal(res.status, 503);
        assert.equal(mock.requests.length, 1);
        assert.equal(mock.requests[0].headers.authorization, undefined);
        assert.equal(mock.requests[0].headers["x-device-token"], undefined);
      });
    });
  });

  describe("companion proxy: durable job routes (#282)", () => {
    it("forwards the two lookup job routes with idempotency-key and authorization (AC5)", async () => {
      await withProxy(async ({ mock, mockPort, proxyPort }) => {
        // The submit: the proxy forwards the path, the device token, the
        // idempotency key and the body, rebuilt like every upstream
        // request, and pipes the 201 status document through.
        const submitBody = lookupBody("делать из мухи слона");
        const submit = await rawRequest(proxyPort, {
          method: "POST",
          pathname: "/api/v1/lookup-jobs",
          headers: {
            "content-type": "application/json",
            accept: "application/json",
            authorization: `Bearer ${DEVICE_TOKEN}`,
            "idempotency-key": "5c0e7c8c-1f19-4a02-9e0b-2b3c65d1e0f0",
            cookie: "session=abc",
          },
          body: submitBody,
        });
        assert.equal(submit.status, 201);
        assert.equal(JSON.parse(submit.body).jobId, JOB_ID);

        assert.equal(mock.requests.length, 1);
        const upstream = mock.requests[0];
        assert.equal(upstream.method, "POST");
        assert.equal(upstream.pathname, "/api/v1/lookup-jobs");
        assert.equal(upstream.headers.host, `127.0.0.1:${mockPort}`);
        assert.equal(upstream.headers.authorization, `Bearer ${DEVICE_TOKEN}`);
        assert.equal(upstream.headers["idempotency-key"], "5c0e7c8c-1f19-4a02-9e0b-2b3c65d1e0f0");
        assert.equal(upstream.headers["content-type"], "application/json");
        assert.equal(upstream.headers.accept, "application/json");
        assert.equal(upstream.headers.cookie, undefined);
        assert.equal(upstream.headers.origin, undefined);
        assert.equal(upstream.body, submitBody);

        // The events route forwards its path and the Bearer credential,
        // and streams the job's events through as they arrive.
        const events = await rawRequest(proxyPort, {
          method: "GET",
          pathname: `/api/v1/lookup-jobs/${JOB_ID}/events`,
          headers: { accept: "text/event-stream", authorization: `Bearer ${DEVICE_TOKEN}` },
        });
        assert.equal(events.status, 200);
        assert.equal(events.headers["content-type"], "text/event-stream; charset=utf-8");
        assert.ok(events.body.includes("event: complete"), "the job's events were piped through");
        assert.equal(mock.requests.length, 2);
        const eventsUpstream = mock.requests[1];
        assert.equal(eventsUpstream.method, "GET");
        assert.equal(eventsUpstream.pathname, `/api/v1/lookup-jobs/${JOB_ID}/events`);
        assert.equal(eventsUpstream.headers.authorization, `Bearer ${DEVICE_TOKEN}`);

        // The idempotency-key allowance stops at the job routes: a session
        // request carrying it keeps the session allowlist.
        const session = await rawRequest(proxyPort, {
          method: "POST",
          pathname: "/api/v1/sessions/anonymous",
          headers: { "idempotency-key": "stays-at-the-proxy" },
        });
        assert.equal(session.status, 201);
        assert.equal(mock.requests[2].headers["idempotency-key"], undefined);

        // Methods: another method on either job route is a 405, answered
        // here and never forwarded.
        assert.equal((await rawRequest(proxyPort, { pathname: "/api/v1/lookup-jobs" })).status, 405);
        assert.equal(
          (await rawRequest(proxyPort, { method: "DELETE", pathname: "/api/v1/lookup-jobs" })).status,
          405
        );
        assert.equal(
          (
            await rawRequest(proxyPort, {
              method: "POST",
              pathname: `/api/v1/lookup-jobs/${JOB_ID}/events`,
              body: "",
            })
          ).status,
          405
        );

        // Any other path under the job routes is a 404, also local — the
        // status route /api/v1/lookup-jobs/<uuid> is not forwarded by this
        // ticket, and a mistyped job id never reaches the upstream.
        assert.equal(
          (await rawRequest(proxyPort, { pathname: `/api/v1/lookup-jobs/${JOB_ID}` })).status,
          404
        );
        assert.equal(
          (await rawRequest(proxyPort, { pathname: "/api/v1/lookup-jobs/not-a-uuid/events" })).status,
          404
        );
        assert.equal((await rawRequest(proxyPort, { pathname: "/api/v1/lookup-jobs/" })).status, 404);

        await delay(50);
        assert.equal(
          mock.requests.length,
          3,
          "only the two job routes and the one session request reached the upstream"
        );
      });
    });

    it("propagates an upstream submit-body failure to the browser (review T1)", async () => {
      // The backend admits the job, sends 201 and starts its status body,
      // then the upstream socket dies before the body finishes. The proxy
      // must destroy the browser side rather than end it cleanly, so the
      // real client sees a rejected body read — a transport failure, which
      // keeps its Idempotency-Key — instead of an apparently clean end it
      // would parse as a protocol error and drop the key.
      await withProxy(async ({ mock, proxyPort }) => {
        const error = await proxiedJobsLookup(proxyPort)("reset-body").then(
          () => null,
          (cause) => cause
        );
        assert.ok(
          error instanceof TransportLookupError,
          `the failed status-body read is a transport failure, got ${error?.constructor?.name}: ${error?.message}`
        );
        // The submit reached the upstream and took its reset path; the
        // events GET never happened because the status document never
        // finished arriving.
        const jobRequests = mock.requests.filter((request) =>
          request.pathname.startsWith("/api/v1/lookup-jobs")
        );
        assert.equal(jobRequests.length, 1, "only the submit reached the upstream");
        assert.equal(jobRequests[0].method, "POST");
      });
    });

    it("the real lookup client consumes the proxied job stream end to end", async () => {
      // The jobs transport through the real proxy: one submit and one
      // events GET reach the upstream with the device token, and the
      // stored-hit job fixture resolves the lookup as a stored card.
      await withProxy(async ({ mock, proxyPort }) => {
        const events = [];
        const result = await proxiedJobsLookup(proxyPort)("делать из мухи слона", {
          onEvent: (name) => events.push(name),
        });
        assert.deepEqual(events, ["accepted", "progress", "complete"]);
        assert.equal(result.servedFrom, "stored");
        assert.equal(
          mock.requests
            .filter((request) => request.pathname.startsWith("/api/v1/lookup-jobs"))
            .map((request) => [request.method, request.pathname, request.headers.authorization])
            .length,
          2
        );
        for (const request of mock.requests) {
          if (!request.pathname.startsWith("/api/v1/lookup-jobs")) continue;
          assert.equal(request.headers.authorization, `Bearer ${DEVICE_TOKEN}`);
        }
        const submit = mock.requests.find((request) => request.method === "POST");
        assert.match(submit.headers["idempotency-key"] ?? "", /^[0-9a-f-]{36}$/, "the client keyed its submit");
      });
    });
  });

  describe("companion proxy: Host and Origin", () => {
    it("never forwards a request whose Host is refused", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const wrongHost = await rawRequest(proxyPort, {
          pathname: "/",
          headers: { Host: "evil.example:4173" },
        });
        assert.equal(wrongHost.status, 403);
        assert.equal(JSON.parse(wrongHost.body).code, "forbidden_origin");

        const wrongPort = await rawRequest(proxyPort, {
          pathname: "/",
          headers: { Host: `127.0.0.1:${proxyPort + 1}` },
        });
        assert.equal(wrongPort.status, 403);

        // A request with no Host header at all is refused too.
        const missingHost = await postWithoutHost(proxyPort, lookupBody("fail503"));
        assert.match(missingHost, /^HTTP\/1\.[01] 403/);

        // This service's own loopback names are accepted.
        assert.equal(
          (await rawRequest(proxyPort, { pathname: "/", headers: { Host: `localhost:${proxyPort}` } })).status,
          200
        );
        assert.deepEqual(mock.requests, []);
      });
    });

    it("never forwards a request whose Origin is refused", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const refused = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { origin: "http://evil.example" },
          body: lookupBody("hold"),
        });
        assert.equal(refused.status, 403);
        assert.equal(JSON.parse(refused.body).code, "forbidden_origin");

        const nullOrigin = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { origin: "null" },
          body: lookupBody("hold"),
        });
        assert.equal(nullOrigin.status, 403);

        // The service's own origin, and no Origin at all, are accepted.
        const own = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { origin: `http://127.0.0.1:${proxyPort}` },
          body: lookupBody("fail503"),
        });
        assert.equal(own.status, 503);
        const none = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          body: lookupBody("fail503"),
        });
        assert.equal(none.status, 503);

        // Only the two accepted POSTs reached the upstream.
        assert.equal(mock.requests.length, 2);
        assert.ok(mock.requests.every((request) => request.pathname === LOOKUP_ROUTE));
      });
    });

    it("refuses a Host and Origin that name different loopback origins", async () => {
      // The Host and Origin checks are not independent sets: 127.0.0.1 and
      // localhost are different origins, so a lookup addressed to one with
      // an Origin from the other is refused exactly like a foreign Origin,
      // and nothing of it reaches the upstream.
      await withProxy(async ({ mock, proxyPort }) => {
        for (const [host, origin] of [
          [`127.0.0.1:${proxyPort}`, `http://localhost:${proxyPort}`],
          [`localhost:${proxyPort}`, `http://127.0.0.1:${proxyPort}`],
        ]) {
          const res = await rawRequest(proxyPort, {
            method: "POST",
            pathname: LOOKUP_ROUTE,
            headers: { Host: host, origin, "content-type": "application/json" },
            body: lookupBody("hold-mismatch"),
          });
          assert.equal(res.status, 403, `${host} + ${origin}`);
          assert.equal(JSON.parse(res.body).code, "forbidden_origin", `${host} + ${origin}`);
          // Room for anything that (wrongly) forwarded the request anyway.
          await delay(50);
          assert.deepEqual(mock.requests, [], `${host} + ${origin} reached the upstream`);
        }

        // Matching pairs pass in both directions: Host and Origin naming
        // the same loopback origin is this service's own origin.
        const viaLocalhost = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: {
            Host: `localhost:${proxyPort}`,
            origin: `http://localhost:${proxyPort}`,
            "content-type": "application/json",
          },
          body: lookupBody("fail503"),
        });
        assert.equal(viaLocalhost.status, 503);
        assert.equal(mock.requests.length, 1, "only the matching pair reached the upstream");
      });
    });

    it("rebuilds the upstream request: backend Host, allowlisted headers, no browser Origin", async () => {
      await withProxy(async ({ mock, mockPort, proxyPort }) => {
        const res = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: {
            "content-type": "application/json",
            accept: "text/event-stream",
            origin: `http://127.0.0.1:${proxyPort}`,
            cookie: "session=abc",
            authorization: "Bearer secret",
            "x-forwarded-for": "203.0.113.9",
            "x-api-key": "do-not-forward",
          },
          body: lookupBody("shape check"),
        });
        assert.equal(res.status, 200);
        assert.equal(res.headers["content-type"], "text/event-stream; charset=utf-8");
        assert.ok(res.body.includes("event: complete"));

        assert.equal(mock.requests.length, 1);
        const upstream = mock.requests[0];
        assert.equal(upstream.method, "POST");
        assert.equal(upstream.pathname, LOOKUP_ROUTE);
        // The upstream Host is built from the configured backend URL.
        assert.equal(upstream.headers.host, `127.0.0.1:${mockPort}`);
        // The browser's Origin is left off the upstream request.
        assert.equal(upstream.headers.origin, undefined);
        // Only the allowlist is forwarded.
        assert.equal(upstream.headers["content-type"], "application/json");
        assert.equal(upstream.headers.accept, "text/event-stream");
        assert.equal(upstream.headers.cookie, undefined);
        assert.equal(upstream.headers.authorization, undefined);
        assert.equal(upstream.headers["x-forwarded-for"], undefined);
        assert.equal(upstream.headers["x-api-key"], undefined);
        assert.equal(upstream.phrase, "shape check");
      });
    });

    it("the real lookup client consumes the proxied stream end to end", async () => {
      await withProxy(async ({ proxyPort }) => {
        const fetchImpl = (url, init) => fetch(`http://127.0.0.1:${proxyPort}${url}`, init);
        const result = await lookup("делать из мухи слона", { fetchImpl });
        assert.equal(result.servedFrom, "generated");
        assert.equal(result.card.content.source.phrase, "делать из мухи слона");
        assert.deepEqual(
          result.card.content.targets.map((target) => target.language),
          ["de", "en"]
        );
      });
    });
  });

  describe("companion proxy: streaming, cancellation, supersession", () => {
    it("delivers one complete frame while the upstream stays open (AC4)", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const stream = streamPost(proxyPort, { phrase: "hold-one" });
        const res = await withDeadline(stream.responsePromise, "the proxy never answered the held stream");
        assert.equal(res.statusCode, 200);
        assert.equal(res.headers["content-type"], "text/event-stream; charset=utf-8");

        const frame = await withDeadline(stream.firstFrame, "no complete frame reached the client");
        // One complete frame (blank-line terminated) reached the client…
        assert.match(frame, /event: accepted\ndata: \{.+\}\n\n/);
        assert.ok(frame.includes("event: accepted"));
        // …while the upstream connection is still held open.
        assert.equal(mock.heldOpen, 1);
        assert.equal(mock.heldConnections[0].closed, false);

        stream.destroy();
      });
    });

    it("closing the client closes the upstream stream (AC6)", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const stream = streamPost(proxyPort, { phrase: "hold-two" });
        await withDeadline(stream.responsePromise, "the proxy never answered the held stream");
        await withDeadline(stream.firstFrame, "no complete frame reached the client");
        assert.equal(mock.heldOpen, 1);

        stream.destroy(); // the browser went away mid-stream
        await withDeadline(mock.heldConnections[0].closedPromise, "closing the client did not close upstream");
        assert.equal(mock.heldConnections[0].closed, true);
        assert.equal(mock.heldOpen, 0);
        assert.equal(mock.requests.length, 1); // no second POST, no replay
      });
    });

    it("an aborted lookup() closes the upstream stream (AC6)", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const controller = new AbortController();
        const pending = lookup("hold-three", {
          signal: controller.signal,
          fetchImpl: (url, init) => fetch(`http://127.0.0.1:${proxyPort}${url}`, init),
        });
        await waitFor(() => mock.heldOpen === 1);

        controller.abort();
        await withDeadline(
          assert.rejects(pending, (error) => error instanceof AbortLookupError),
          "the aborted lookup never settled"
        );
        await withDeadline(mock.heldConnections[0].closedPromise, "aborting did not close the upstream stream");
        assert.equal(mock.heldConnections[0].closed, true);
      });
    });

    it("supersessioning a held lookup closes its upstream (AC6, AC7)", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        // Both submissions go through the page wiring (createSession and the
        // real lookup client) against the real proxy: the only thing the test
        // does after submitting B is read what the page displays. If the app
        // stopped cancelling the superseded lookup, A's stream would stay
        // open and the deadline below would fail the test.
        const page = makePage();
        startFromDocument(page.doc, { lookupImpl: proxiedLookup(proxyPort) });

        // A: accepted + preview, then held open by the mock.
        submitOnPage(page, "hold-a");
        await waitFor(() => mock.heldOpen === 1 && page.result.dataset.state === "provisional");
        assert.ok(page.result.textContent.includes(HOLD_PREVIEW.meaning), "A painted its provisional preview");
        assert.equal(mock.requests.length, 1);

        // B: the full fixture stream. Nothing but this submission touches A.
        submitOnPage(page, "make-mountain");
        assert.equal(page.status.textContent, "Looking up…");
        assert.equal(page.result.textContent, "", "submitting B clears A's preview immediately");
        assert.equal(page.result.dataset.state, undefined, "submitting B removes the provisional state");
        await withDeadline(
          mock.heldConnections[0].closedPromise,
          "submitting the second lookup did not close the first upstream stream"
        );
        await waitFor(() => page.status.textContent === "Lookup complete.");

        assert.equal(mock.heldConnections[0].closed, true);
        assert.equal(mock.heldOpen, 0);
        // Exactly two POSTs upstream: A and B, no replays.
        assert.equal(mock.requests.length, 2);
        assert.deepEqual(
          mock.requests.map((request) => request.phrase),
          ["hold-a", "make-mountain"]
        );
        // What the user sees is B's card, not A's held provisional display, and
        // A's late frames (none are coming) could not have repainted it.
        const displayed = page.result.textContent;
        assert.ok(displayed.includes(FIXTURE_SOURCE_PHRASE), `B's card is displayed, got:\n${displayed}`);
        assert.ok(displayed.includes(FIXTURE_GERMAN), `B's German variant is displayed, got:\n${displayed}`);
        assert.ok(displayed.includes(FIXTURE_ENGLISH), `B's English variant is displayed, got:\n${displayed}`);
        assert.ok(
          !displayed.includes(HOLD_PREVIEW.meaning),
          `A's held provisional display is gone, got:\n${displayed}`
        );
        assert.equal(page.result.dataset.state, undefined, "the display is no longer provisional");
      });
    });

    it("forwards a backend 503 envelope untouched", async () => {
      await withProxy(async ({ proxyPort }) => {
        const res = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { "content-type": "application/json" },
          body: lookupBody("fail503"),
        });
        assert.equal(res.status, 503);
        assert.equal(res.headers["content-type"], "application/json; charset=utf-8");
        assert.deepEqual(JSON.parse(res.body), {
          code: "busy",
          message: "The mock backend is busy.",
          retryable: true,
        });
      });
    });

    it("answers a typed 502 when the backend is unreachable", async () => {
      const dead = createServer();
      const deadPort = await listen(dead);
      await close(dead);
      const proxy = await startProxy({ backendUrl: `http://127.0.0.1:${deadPort}`, port: 0 });
      try {
        const res = await rawRequest(proxy.port, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { "content-type": "application/json" },
          body: lookupBody("anything"),
        });
        assert.equal(res.status, 502);
        const envelope = JSON.parse(res.body);
        assert.equal(envelope.code, "backend_unavailable");
        assert.equal(envelope.retryable, true);
      } finally {
        await proxy.close();
      }
    });
  });

  describe("companion proxy: 307/308 without a second POST (AC8)", () => {
    // Both statuses redirect to the lookup route itself, the only path the
    // proxy forwards, so the POST counts below are the check: a client or
    // proxy that followed the redirect would double them.
    it("forwards the redirect as-is and never replays the POST", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        for (const [phrase, status] of [
          ["redirect307", 307],
          ["redirect308", 308],
        ]) {
          const postsBefore = mock.lookupPosts;
          const res = await rawRequest(proxyPort, {
            method: "POST",
            pathname: LOOKUP_ROUTE,
            headers: { "content-type": "application/json" },
            body: lookupBody(phrase),
          });
          assert.equal(res.status, status, phrase);
          assert.equal(res.headers.location, LOOKUP_ROUTE, phrase);
          // Give anything that (wrongly) follows the redirect time to arrive,
          // then check the destination saw no second POST.
          await delay(50);
          assert.equal(mock.lookupPosts, postsBefore + 1, `${phrase} was replayed`);
          assert.ok(
            mock.requests.every((request) => request.pathname === LOOKUP_ROUTE),
            `${phrase} reached a path outside the lookup route`
          );
        }
      });
    });

    it("native fetch through the proxy reports the redirect without a second POST", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        for (const [phrase, status] of [
          ["redirect307", 307],
          ["redirect308", 308],
        ]) {
          const postsBefore = mock.lookupPosts;
          // The real lookup client, native fetch, and the real proxy: the same
          // stack the page runs, without a browser.
          const error = await proxiedLookup(proxyPort)(phrase).then(
            (result) => assert.fail(`${phrase} resolved instead of rejecting: ${JSON.stringify(result)}`),
            (cause) => cause
          );
          assert.ok(error instanceof HttpLookupError, `${phrase}: got ${String(error)}`);
          // Native fetch reports a redirect either as the redirect status
          // itself or, in Chrome, as an opaqueredirect response with status 0.
          assert.ok(
            error.status === status || error.status === 0,
            `${phrase}: unexpected status ${error.status}`
          );
          await delay(50);
          assert.equal(mock.lookupPosts, postsBefore + 1, `${phrase}: native fetch replayed the POST`);
          assert.equal(
            mock.requests.filter((request) => request.phrase === phrase).length,
            1,
            `${phrase}: exactly one POST for it should have reached the upstream`
          );
        }
      });
    });

    it("the page shows the redirect explanation instead of a bare failure", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        for (const [phrase, status] of [
          ["redirect307", 307],
          ["redirect308", 308],
        ]) {
          const page = makePage();
          startFromDocument(page.doc, { lookupImpl: proxiedLookup(proxyPort) });
          submitOnPage(page, phrase);

          await waitFor(() => page.status.textContent.includes("redirect"));
          assert.match(page.status.textContent, /^Lookup failed: The backend answered the lookup with a redirect/);
          assert.match(page.status.textContent, /did not resend/);
          assert.match(page.status.textContent, new RegExp(String(status)));
          assert.equal(page.result.textContent, "", `${phrase}: the result is empty after the failure`);
          await delay(50);
          assert.equal(
            mock.requests.filter((request) => request.phrase === phrase).length,
            1,
            `${phrase}: the page must not replay the POST`
          );
        }
      });
    });

    it("an opaqueredirect (status 0) renders the same redirect explanation", async () => {
      // Chrome's native fetch reports a 307/308 as an opaqueredirect response:
      // status 0, no body, no replay, which the lookup client surfaces as an
      // HttpLookupError with status 0. Node's fetch reports the status instead,
      // so this flavour can only be injected.
      const log = [];
      const session = createSession({
        ...recordingView(log),
        lookupImpl: () => Promise.reject(new HttpLookupError({ status: 0 })),
      });
      await session.submit("redirect307");
      const last = log.at(-1);
      assert.equal(last[0], "status");
      assert.equal(
        last[1],
        "Lookup failed: The backend answered the lookup with a redirect (HTTP 307 or 308). " +
          "The browser did not resend the request — check that the backend " +
          "(PHRASEMATCH_BASE_URL) is running and not redirecting the lookup route."
      );
      assert.equal(
        log.filter((entry) => entry[0] === "status" && String(entry[1]).includes("redirect")).length,
        1,
        "the explanation is the final status, written once"
      );
      assert.deepEqual(log.at(-2), ["clear"], "the redirect failure clears the result before its status");
    });
  });

  describe("companion session: supersession and failure (AC7)", () => {
    it("a superseded response cannot repaint the current result", async () => {
      const log = [];
      const calls = [];
      const session = createSession({
        ...recordingView(log),
        lookupImpl: (phrase, { signal, onEvent }) => {
          const call = { phrase, signal, onEvent };
          call.promise = new Promise((resolve, reject) => {
            call.resolve = resolve;
            call.reject = reject;
          });
          calls.push(call);
          return call.promise;
        },
      });

      const first = session.submit("первый запрос");
      calls[0].onEvent("preview", previewPayload("first"));
      const second = session.submit("второй запрос");
      assert.deepEqual(log.slice(-2), [["clear"], ["status", "Looking up…"]]);
      assert.equal(calls.length, 2);
      // Supersession aborts the earlier submission's own controller.
      assert.equal(calls[0].signal.aborted, true);
      assert.equal(calls[1].signal.aborted, false);

      // The current submission streams to completion.
      calls[1].onEvent("accepted", { requestId: "00000000-0000-4000-8000-00000000000b" });
      calls[1].onEvent("preview", previewPayload("second"));
      calls[1].onEvent("complete", { card: cardPayload("второй запрос"), servedFrom: "generated" });
      calls[1].resolve({ card: cardPayload("второй запрос"), servedFrom: "generated" });
      await second;

      // Late frames and the late abort rejection of the superseded lookup
      // arrive now; none of them may touch the current result.
      calls[0].onEvent("accepted", { requestId: "00000000-0000-4000-8000-00000000000a" });
      calls[0].onEvent("preview", previewPayload("late"));
      calls[0].onEvent("complete", { card: cardPayload("первый запрос"), servedFrom: "stored" });
      calls[0].reject(new AbortLookupError());
      await first;

      const cards = log.filter((entry) => entry[0] === "card").map((entry) => entry[1]);
      assert.deepEqual(cards, ["второй запрос"]);
      assert.deepEqual(
        log.filter((entry) => entry[0] === "preview").map((entry) => entry[1]),
        ["first", "second"]
      );
      assert.ok(!log.some((entry) => String(entry[1] ?? "").includes("первый")));
      assert.equal(log.at(-1)[0], "status");
      assert.equal(log.at(-1)[1], "Lookup complete.");
    });

    it("a stream error clears the provisional display and presents the error", async () => {
      const log = [];
      let captured = null;
      const session = createSession({
        ...recordingView(log),
        lookupImpl: (phrase, { onEvent }) =>
          new Promise((resolve, reject) => {
            captured = { onEvent, resolve, reject };
          }),
      });
      const pending = session.submit("неизвестная фраза");
      captured.onEvent("preview", previewPayload("first"));
      captured.onEvent("lookup_error", {
        code: "unsupported_phrase",
        message: "Phrase is not in the seed data.",
        retryable: false,
      });
      captured.reject(
        new StreamLookupError({
          code: "unsupported_phrase",
          message: "Phrase is not in the seed data.",
          retryable: false,
        })
      );
      await pending;

      const kinds = log.map((entry) => entry[0]);
      assert.ok(kinds.includes("preview"), "the preview was shown first");
      assert.ok(kinds.lastIndexOf("clear") > kinds.indexOf("preview"), "the failure cleared the preview");
      // The explanation is the last thing written, and it is written once: the
      // rejection that follows the terminal event must not overwrite it with a
      // bare failure line.
      const statuses = log.filter((entry) => entry[0] === "status").map((entry) => entry[1]);
      assert.equal(
        statuses.at(-1),
        "Lookup failed: Phrase is not in the seed data. (unsupported_phrase.)",
        `the backend's explanation must be the final status, got:\n${statuses.join("\n")}`
      );
      assert.equal(
        statuses.filter((text) => text.includes("Phrase is not in the seed data")).length,
        1,
        "the explanation is written once, not overwritten"
      );
      assert.ok(!statuses.at(-1).includes("retried"), "a non-retryable error says so");
    });

    it("a transport failure clears the provisional display and keeps its message", async () => {
      const log = [];
      const session = createSession({
        ...recordingView(log),
        lookupImpl: (_phrase, { onEvent }) =>
          new Promise((_resolve, reject) => {
            onEvent("preview", previewPayload("first"));
            queueMicrotask(() => reject(new Error("The lookup stream failed.")));
          }),
      });
      await session.submit("break");
      const kinds = log.map((entry) => entry[0]);
      assert.ok(kinds.includes("preview") && kinds.includes("clear"));
      assert.ok(kinds.lastIndexOf("clear") > kinds.indexOf("preview"));
      assert.deepEqual(log.at(-1), ["status", "Lookup failed: The lookup stream failed."]);
    });
  });

  describe("companion page wiring: what the live region and the result show (AC1, AC2)", () => {
    it("sends each submitted phrase verbatim in a single POST", async () => {
      const page = makePage();
      const requests = [];
      const fetchImpl = async (_url, init) => {
        requests.push({ method: init.method, phrase: JSON.parse(init.body).phrase });
        return Response.json(
          { code: "invalid_request", message: "Invalid phrase.", retryable: false },
          { status: 400 }
        );
      };
      startFromDocument(page.doc, {
        lookupImpl: (phrase, options) => lookup(phrase, { ...options, fetchImpl }),
      });

      for (const phrase of [" " + "я".repeat(160), "\uFEFF" + FIXTURE_SOURCE_PHRASE]) {
        submitOnPage(page, phrase);
        await waitFor(() => page.status.textContent.startsWith("Lookup failed: "));
        assert.deepEqual(requests.splice(0), [{ method: "POST", phrase }]);
      }
    });

    it("an explicit submission shows a provisional display, then the full card", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const events = [];
        const page = makePage();
        startFromDocument(page.doc, { lookupImpl: recordingLookup(proxiedLookup(proxyPort), events) });

        submitOnPage(page, "делать из мухи слона");
        await waitFor(() => page.status.textContent === "Lookup complete.");

        // AC1: the preview frame reached the page before the completed card.
        assert.deepEqual(events, ["accepted", "preview", "complete"]);
        assert.ok(
          events.indexOf("preview") < events.indexOf("complete"),
          "a provisional frame arrived before completion"
        );
        const displayed = page.result.textContent;
        assert.ok(displayed.includes(FIXTURE_SOURCE_PHRASE), `card displayed, got:\n${displayed}`);
        assert.ok(displayed.includes(FIXTURE_GERMAN), `German variant displayed, got:\n${displayed}`);
        assert.ok(displayed.includes(FIXTURE_ENGLISH), `English variant displayed, got:\n${displayed}`);
        // AC2: warnings, usage notes and origin are all on screen too.
        assert.ok(displayed.includes(FIXTURE_WARNING), `warning displayed, got:\n${displayed}`);
        assert.ok(displayed.includes("Usage notes"), `usage notes displayed, got:\n${displayed}`);
        assert.ok(displayed.includes("Origin: imagery"), `origin displayed, got:\n${displayed}`);
        assert.equal(page.result.dataset.state, undefined, "the provisional display was replaced");
        assert.equal(mock.lookupPosts, 1, "one submission is one POST");
      });
    });

    it("a failed lookup leaves the backend's explanation in the live region and an empty result", async () => {
      const page = makePage();
      const failure = {
        code: "unsupported_phrase",
        message: "Phrase is not in the seed data.",
        retryable: false,
      };
      startFromDocument(page.doc, {
        lookupImpl: (phrase, { onEvent }) => {
          onEvent("accepted", { requestId: "00000000-0000-4000-8000-00000000000c" });
          onEvent("preview", previewPayload("provisional"));
          onEvent("lookup_error", failure);
          return Promise.reject(new StreamLookupError(failure));
        },
      });

      submitOnPage(page, "неизвестная фраза");
      await waitFor(() => page.status.textContent.startsWith("Lookup failed: "));

      // The live region's final text is the unknown-phrase explanation itself:
      // nothing writes a bare "Lookup failed." over it afterwards.
      assert.equal(
        page.status.textContent,
        "Lookup failed: Phrase is not in the seed data. (unsupported_phrase.)"
      );
      assert.equal(page.result.textContent, "", "the provisional preview was cleared");
      assert.equal(page.result.dataset.state, undefined);
    });
  });
}