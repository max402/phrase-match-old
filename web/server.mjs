// PhraseMatch browser companion server (T-015).
//
// A dependency-free Node 24 loopback server that serves the browser
// companion page and proxies the single lookup route to the PoC backend
// (docs/plan/poc-plan.md §2 "Browser companion", §4 API contract).
//
//   node web/server.mjs
//
// serves http://127.0.0.1:4173 and forwards POST /api/v1/lookups, the
// lookup-job routes (#398) and the session routes (#314) to the configured
// backend. PHRASEMATCH_BASE_URL
// overrides the backend origin (default http://127.0.0.1:8080); the override
// must be a loopback http URL, like the backend override it mirrors.
//
// Behaviour, per the ticket and poc-plan §2:
//
// - Static routes are an exact allowlist: /, /index.html, /styles.css,
//   /app.mjs, /card.mjs, /session.mjs, /lookup-client.mjs, /sse.mjs,
//   /contract-validate.mjs, /schemas.gen.mjs, /device-token.mjs and
//   /history.mjs,
//   served as GET/HEAD from this directory. The allowlist is matched by
//   exact pathname, so nothing outside it (and no traversal trick) ever
//   reaches a file or upstream.
// - Only the lookup route, the lookup-job routes (#398) and the session
//   routes (#314) are forwarded, and only to their fixed configured backend
//   routes: POST /api/v1/lookups, POST /api/v1/lookup-jobs and GET
//   /api/v1/lookup-jobs/{jobId}/events (a UUID job id only), POST
//   /api/v1/sessions/anonymous, GET /api/v1/sessions/current, POST
//   /api/v1/sessions/google/nonce, POST /api/v1/sessions/google and POST
//   /api/v1/sessions/google/restore. Every other route — including session
//   and lookup-job paths outside those lists — is answered here with the
//   contract's JSON envelope and never touches the upstream.
// - The browser request's Host must be this service's own loopback host and
//   port; an optional Origin, when present, must equal the origin formed
//   from that Host. 127.0.0.1 and localhost are different origins, so a
//   request that combines them — Host 127.0.0.1 with Origin
//   http://localhost, or the reverse — is refused like any other foreign
//   Origin. Requests without an Origin (native clients and this proxy send
//   none) are accepted, poc-plan §2. A refused Host or Origin is answered
//   403 without contacting the upstream.
// - The upstream request is rebuilt: its Host comes from the configured
//   backend URL, and the browser's Origin is left off. Only an allowlist of
//   headers is forwarded: Content-Type and Accept everywhere, additionally
//   Authorization and X-Device-Token on the session routes (#314), and on
//   the lookup-job routes additionally Authorization, Idempotency-Key and
//   X-Session-Credential (#398); the legacy lookup route forwards neither
//   of those, as before. The history route forwards only Authorization and
//   Accept, and its upstream path is rebuilt from the limit and before
//   parameters only (feature 3).
// - Response bytes are piped through as they arrive — no buffering — so an
//   SSE frame reaches the browser as soon as the backend flushes it.
// - Cancellation propagates both ways: when the browser disconnects or
//   aborts, the upstream request is destroyed, closing the upstream stream.
// - The upstream request is never redirected: a 307/308 from the backend is
//   forwarded as-is, so no second POST can be issued behind the proxy (the
//   browser's own single-POST policy is in web/lookup-client.mjs; the
//   companion app turns the resulting opaqueredirect/status-0 into a useful
//   error, web/app.mjs).
//
// The request body is buffered up to the contract's 32 KiB cap before
// forwarding (poc-plan §4 caps request bodies before decoding); only the
// response is streamed.

import { createServer, request as httpRequest } from "node:http";
import { readFile } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";

const WEB_DIR = path.dirname(fileURLToPath(import.meta.url));

/** Default backend origin (poc-plan §4); PHRASEMATCH_BASE_URL overrides it. */
export const DEFAULT_BACKEND_URL = "http://127.0.0.1:8080";

/** The one route forwarded upstream (poc-plan §4). */
export const LOOKUP_ROUTE = "/api/v1/lookups";

/** The lookup-job submit route forwarded upstream (#398); its events route is `${LOOKUP_JOBS_ROUTE}/{jobId}/events`. */
export const LOOKUP_JOBS_ROUTE = "/api/v1/lookup-jobs";

/** The history route forwarded upstream (feature 3). */
export const HISTORY_ROUTE = "/api/v1/history";

/** The UUID shape a job id in a forwarded events path must carry (#398). */
const JOB_ID_PATTERN = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;

/**
 * The session routes forwarded upstream (#314): pathname -> the one method
 * the route accepts. Every other /api/v1/sessions path stays here and is
 * refused with the contract's 404, never reaching the upstream.
 */
export const SESSION_ROUTES = Object.freeze({
  "/api/v1/sessions/anonymous": "POST",
  "/api/v1/sessions/current": "GET",
  "/api/v1/sessions/google/nonce": "POST",
  "/api/v1/sessions/google": "POST",
  "/api/v1/sessions/google/restore": "POST",
});

/** The contract caps lookup request bodies at 32 KiB before decoding. */
export const MAX_REQUEST_BYTES = 32 * 1024;

/** Default port the companion serves (the interface named by the ticket). */
export const DEFAULT_PORT = 4173;

/**
 * The static allowlist: pathname -> [file in web/, content type]. Exact
 * matches only; anything else is a 404 and never reaches the upstream.
 */
export const STATIC_ROUTES = Object.freeze({
  "/": Object.freeze(["index.html", "text/html; charset=utf-8"]),
  "/index.html": Object.freeze(["index.html", "text/html; charset=utf-8"]),
  "/styles.css": Object.freeze(["styles.css", "text/css; charset=utf-8"]),
  "/app.mjs": Object.freeze(["app.mjs", "text/javascript; charset=utf-8"]),
  "/card.mjs": Object.freeze(["card.mjs", "text/javascript; charset=utf-8"]),
  "/session.mjs": Object.freeze(["session.mjs", "text/javascript; charset=utf-8"]),
  "/lookup-client.mjs": Object.freeze(["lookup-client.mjs", "text/javascript; charset=utf-8"]),
  "/sse.mjs": Object.freeze(["sse.mjs", "text/javascript; charset=utf-8"]),
  "/contract-validate.mjs": Object.freeze(["contract-validate.mjs", "text/javascript; charset=utf-8"]),
  "/schemas.gen.mjs": Object.freeze(["schemas.gen.mjs", "text/javascript; charset=utf-8"]),
  "/device-token.mjs": Object.freeze(["device-token.mjs", "text/javascript; charset=utf-8"]),
  "/history.mjs": Object.freeze(["history.mjs", "text/javascript; charset=utf-8"]),
});

/** Browser request headers forwarded upstream; everything else stays here. */
export const FORWARDED_REQUEST_HEADERS = Object.freeze(["content-type", "accept"]);

/**
 * The session routes forward the caller's credential and device token too
 * (#314): the backend resolves the Bearer credential on /current, /google/
 * nonce, /google and /google/restore. X-Device-Token is forwarded as the
 * ticket requires; no backend route consumes it yet. The lookup route
 * keeps the narrower allowlist above.
 */
export const FORWARDED_SESSION_REQUEST_HEADERS = Object.freeze([
  "content-type",
  "accept",
  "authorization",
  "x-device-token",
]);

/**
 * The lookup-job routes forward the device token (the Bearer credential
 * both calls carry) plus the account credential and idempotency key
 * (#398). X-Device-Token is not forwarded here: the jobs routes never
 * read it. The allowlist is shared between submit and events, and the
 * client sends the account header and the idempotency key on the submit
 * only, so the events call carries neither. The lookup route keeps the
 * narrower allowlist above.
 */
export const FORWARDED_JOBS_REQUEST_HEADERS = Object.freeze([
  "content-type",
  "accept",
  "authorization",
  "idempotency-key",
  "x-session-credential",
]);

/** The history route forwards only the account credential and Accept (feature 3). */
export const FORWARDED_HISTORY_REQUEST_HEADERS = Object.freeze(["authorization", "accept"]);

/** Backend response headers forwarded to the browser. */
const FORWARDED_RESPONSE_HEADERS = Object.freeze(["content-type", "location", "cache-control"]);

const LOOPBACK_HOSTNAMES = new Set(["127.0.0.1", "localhost", "::1"]);

/** The contract's pre-stream error envelope (poc-plan §4). */
function envelope(code, message, retryable) {
  return { code, message, retryable };
}

/** Rebuild the history upstream path from the limit and before parameters only. */
export function historyUpstreamPath(rawUrl) {
  const query = rawUrl.split("?", 2)[1] ?? "";
  const params = new URLSearchParams(query);
  const parts = [];
  for (const name of ["limit", "before"]) {
    const value = params.get(name);
    if (value !== null) parts.push(`${name}=${encodeURIComponent(value)}`);
  }
  return parts.length === 0 ? HISTORY_ROUTE : `${HISTORY_ROUTE}?${parts.join("&")}`;
}

/**
 * Validate a PHRASEMATCH_BASE_URL override and reduce it to its origin: an
 * http URL on a loopback host. The proxy rebuilds every upstream request
 * from this origin, so a non-loopback or non-http target is refused at
 * startup rather than silently forwarded to.
 */
export function parseBackendUrl(value) {
  let url;
  try {
    url = new URL(value);
  } catch {
    throw new Error(`PHRASEMATCH_BASE_URL is not a URL: ${value}`);
  }
  if (url.protocol !== "http:") {
    throw new Error(`PHRASEMATCH_BASE_URL must be an http URL, got ${value}`);
  }
  const hostname = url.hostname.replace(/^\[|\]$/g, "");
  if (!LOOPBACK_HOSTNAMES.has(hostname)) {
    throw new Error(`PHRASEMATCH_BASE_URL must name a loopback host, got ${url.hostname}`);
  }
  if (url.pathname !== "" && url.pathname !== "/") {
    throw new Error(`PHRASEMATCH_BASE_URL must be a bare origin, got a path ${url.pathname}`);
  }
  return url.origin;
}

function sendJson(res, status, body) {
  const text = JSON.stringify(body);
  res.writeHead(status, {
    "content-type": "application/json; charset=utf-8",
    "content-length": Buffer.byteLength(text),
    "cache-control": "no-store",
  });
  res.end(text);
}

/**
 * Start the companion proxy.
 *
 * @param {object} [options]
 * @param {string} [options.backendUrl=DEFAULT_BACKEND_URL] Backend origin
 *   override; must be a loopback http URL (validated by parseBackendUrl).
 * @param {number} [options.port=DEFAULT_PORT] Listen port; 0 picks any free
 *   port (tests).
 * @param {string} [options.host="127.0.0.1"] Bind address.
 * @returns {Promise<{server: import("node:http").Server, port: number,
 *   close: () => Promise<void>}>}
 */
export async function startProxy({
  backendUrl = DEFAULT_BACKEND_URL,
  port = DEFAULT_PORT,
  host = "127.0.0.1",
} = {}) {
  const backendOrigin = parseBackendUrl(backendUrl);
  const backend = new URL(backendOrigin);

  const server = createServer((req, res) => {
    handleRequest(req, res).catch((cause) => {
      // A failure inside the proxy itself: answer once if the response has
      // not started, otherwise drop the connection.
      if (!res.headersSent) {
        sendJson(res, 502, envelope("backend_unavailable", "The companion proxy failed.", true));
      } else if (!res.writableEnded) {
        res.end();
      }
      console.error("companion proxy error:", cause);
    });
  });

  /**
   * The service's own allowed Host values, from the port it actually
   * listens on (so port 0 test instances check themselves). An Origin is
   * checked against the origin formed from the accepted Host, not against
   * these, because 127.0.0.1 and localhost are different origins.
   */
  function selfIdentity() {
    const address = server.address();
    const actualPort = typeof address === "object" && address !== null ? address.port : port;
    return {
      port: actualPort,
      hosts: new Set([`127.0.0.1:${actualPort}`, `localhost:${actualPort}`]),
    };
  }

  async function handleRequest(req, res) {
    const { hosts } = selfIdentity();

    // Require the service's own loopback Host and port (poc-plan §2).
    const hostHeader = typeof req.headers.host === "string" ? req.headers.host.toLowerCase() : "";
    if (!hosts.has(hostHeader)) {
      sendJson(res, 403, envelope("forbidden_origin", `The request Host "${hostHeader}" is not this service.`, false));
      return;
    }

    // An optional browser Origin: accepted when absent (native clients and
    // this proxy send none), otherwise it must equal the origin formed from
    // the Host accepted above. Host 127.0.0.1 with Origin http://localhost,
    // or the reverse, pair two different origins and are refused like any
    // other foreign Origin.
    const origin = req.headers.origin;
    if (origin !== undefined && origin !== `http://${hostHeader}`) {
      sendJson(res, 403, envelope("forbidden_origin", `The request Origin "${origin}" is not this service.`, false));
      return;
    }

    // Exact-pathname routing; the allowlist admits no traversal or query
    // tricks because nothing but the listed strings match.
    const url = req.url ?? "/";
    const pathname = url.split("?", 1)[0];

    const staticRoute = STATIC_ROUTES[pathname];
    if (staticRoute !== undefined) {
      if (req.method !== "GET" && req.method !== "HEAD") {
        sendJson(res, 405, envelope("invalid_request", `${req.method} ${pathname} is not a static route method.`, false));
        return;
      }
      let body;
      try {
        body = await readFile(path.join(WEB_DIR, staticRoute[0]));
      } catch {
        sendJson(res, 404, envelope("not_found", `No static file for ${pathname}.`, false));
        return;
      }
      res.writeHead(200, {
        "content-type": staticRoute[1],
        "content-length": body.length,
        "cache-control": "no-store",
      });
      res.end(req.method === "HEAD" ? undefined : body);
      return;
    }

    if (pathname === LOOKUP_ROUTE) {
      if (req.method !== "POST") {
        sendJson(res, 405, envelope("invalid_request", `The lookup route accepts POST only, not ${req.method}.`, false));
        return;
      }
      await proxyUpstreamRequest(req, res, LOOKUP_ROUTE, FORWARDED_REQUEST_HEADERS, "POST");
      return;
    }

    // The session routes (#314): the listed pathnames only, each with its
    // one method. A listed path answered with another method is a 405; every
    // other /api/v1/sessions path falls through to the 404 below and never
    // reaches the upstream.
    const sessionMethod = SESSION_ROUTES[pathname];
    if (sessionMethod !== undefined) {
      if (req.method !== sessionMethod) {
        sendJson(
          res,
          405,
          envelope("invalid_request", `The session route ${pathname} accepts ${sessionMethod} only, not ${req.method}.`, false)
        );
        return;
      }
      await proxyUpstreamRequest(req, res, pathname, FORWARDED_SESSION_REQUEST_HEADERS, sessionMethod);
      return;
    }

    // The lookup-job routes (#398): POST the submit path, GET an events
    // path naming a UUID job id. A wrong method on either shape is a 405;
    // every other path under /api/v1/lookup-jobs (a bare status fetch, a
    // non-UUID id, a deeper path) falls through to the 404 below and never
    // reaches the upstream.
    if (pathname === LOOKUP_JOBS_ROUTE) {
      if (req.method !== "POST") {
        sendJson(
          res,
          405,
          envelope("invalid_request", `The lookup-job submit route accepts POST only, not ${req.method}.`, false)
        );
        return;
      }
      await proxyUpstreamRequest(req, res, LOOKUP_JOBS_ROUTE, FORWARDED_JOBS_REQUEST_HEADERS, "POST");
      return;
    }
    const eventsMatch = /^\/api\/v1\/lookup-jobs\/([^/]+)\/events$/.exec(pathname);
    if (eventsMatch !== null && JOB_ID_PATTERN.test(eventsMatch[1])) {
      if (req.method !== "GET") {
        sendJson(
          res,
          405,
          envelope("invalid_request", `The lookup-job events route accepts GET only, not ${req.method}.`, false)
        );
        return;
      }
      await proxyUpstreamRequest(req, res, pathname, FORWARDED_JOBS_REQUEST_HEADERS, "GET");
      return;
    }

    // The history route (feature 3): GET only, forwarding only
    // authorization and accept, with the upstream path rebuilt from the
    // limit and before parameters only.
    if (pathname === HISTORY_ROUTE) {
      if (req.method !== "GET") {
        sendJson(
          res,
          405,
          envelope("invalid_request", `The history route accepts GET only, not ${req.method}.`, false)
        );
        return;
      }
      await proxyUpstreamRequest(req, res, HISTORY_ROUTE, FORWARDED_HISTORY_REQUEST_HEADERS, "GET", historyUpstreamPath(url));
      return;
    }

    // Everything else is refused here and never reaches the upstream.
    sendJson(res, 404, envelope("not_found", `No route for ${req.method} ${pathname}.`, false));
  }

  /** Forward one buffered request on `routePath` and pipe the response through. */
  async function proxyUpstreamRequest(req, res, routePath, forwardedHeaders, method, upstreamPath = routePath) {
    // Buffer the request body up to the contract's 32 KiB cap (poc-plan §4).
    // An oversized body keeps being drained (so the socket is not left
    // hanging) but is not buffered; the answer is the contract's 413.
    const chunks = [];
    let size = 0;
    let tooLarge = false;
    for await (const chunk of req) {
      size += chunk.length;
      if (size > MAX_REQUEST_BYTES) {
        tooLarge = true;
        continue;
      }
      if (!tooLarge) chunks.push(chunk);
    }
    if (tooLarge) {
      sendJson(res, 413, envelope("payload_too_large", "The request body exceeds 32 KiB.", false));
      return;
    }
    const body = Buffer.concat(chunks);

    // Cancellation propagates to the upstream: when the browser disconnects
    // or aborts before the response completed, destroy the upstream request,
    // which closes the upstream stream.
    const controller = new AbortController();
    res.on("close", () => {
      if (!res.writableEnded) controller.abort();
    });

    let upstreamRes;
    try {
      upstreamRes = await requestUpstream(backend, controller.signal, req.headers, body, upstreamPath, forwardedHeaders, method);
    } catch (cause) {
      if (res.destroyed || controller.signal.aborted) return;
      if (cause?.code === "aborted" || controller.signal.aborted) return;
      sendJson(
        res,
        502,
        envelope("backend_unavailable", `The backend at ${backendOrigin} could not be reached.`, true)
      );
      return;
    }

    const headers = {};
    for (const name of FORWARDED_RESPONSE_HEADERS) {
      const value = upstreamRes.headers[name];
      if (typeof value === "string" && value !== "") headers[name] = value;
    }
    res.writeHead(upstreamRes.statusCode, headers);

    // Pipe the response bytes as they arrive: no buffering, every flushed
    // frame reaches the browser as soon as it lands here.
    upstreamRes.pipe(res);
    upstreamRes.on("error", () => {
      // The upstream socket died (including the abort above): close the
      // browser side too unless it already ended.
      if (!res.writableEnded) res.end();
    });
    res.on("close", () => {
      if (!res.writableEnded) upstreamRes.destroy();
    });
  }

  /**
   * One request to the fixed backend route `routePath`, rebuilt from the
   * configured origin: the upstream Host comes from the backend URL, the
   * browser's Origin stays off, and only the headers in `forwardedHeaders`
   * are forwarded. No redirect is followed — a 307/308 is the caller's to
   * see, so no second POST exists.
   */
  function requestUpstream(target, signal, browserHeaders, body, routePath, forwardedHeaders, method) {
    return new Promise((resolve, reject) => {
      const headers = { host: target.host };
      for (const name of forwardedHeaders) {
        const value = browserHeaders[name];
        if (typeof value === "string" && value !== "") headers[name] = value;
      }
      const upstreamReq = httpRequest({
        hostname: target.hostname.replace(/^\[|\]$/g, ""),
        port: target.port,
        method,
        path: routePath,
        headers,
      });
      const onAbort = () => upstreamReq.destroy(Object.assign(new Error("The lookup was cancelled."), { code: "aborted" }));
      if (signal.aborted) onAbort();
      else signal.addEventListener("abort", onAbort, { once: true });
      upstreamReq.on("response", (upstreamRes) => {
        signal.removeEventListener("abort", onAbort);
        resolve(upstreamRes);
      });
      upstreamReq.on("error", (cause) => {
        signal.removeEventListener("abort", onAbort);
        reject(cause);
      });
      upstreamReq.end(body);
    });
  }

  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(port, host, () => {
      server.removeListener("error", reject);
      resolve();
    });
  });

  const address = server.address();
  const actualPort = typeof address === "object" && address !== null ? address.port : port;

  return {
    server,
    port: actualPort,
    close: () =>
      new Promise((resolve, reject) => {
        server.close((cause) => (cause ? reject(cause) : resolve()));
        // Drop keep-alive connections so close() settles even while a
        // streamed response is open.
        server.closeAllConnections?.();
      }),
  };
}

// --- standalone entry ---------------------------------------------------------

const invokedDirectly =
  process.argv[1] !== undefined && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);

if (invokedDirectly) {
  const backendUrl = process.env.PHRASEMATCH_BASE_URL ?? DEFAULT_BACKEND_URL;
  startProxy({ backendUrl, port: DEFAULT_PORT })
    .then(({ port }) => {
      console.log(`Phrase Match browser companion serving http://127.0.0.1:${port}`);
      console.log(
        `Forwarding POST ${LOOKUP_ROUTE}, the /api/v1/lookup-jobs routes, the /api/v1/sessions routes and GET ${HISTORY_ROUTE} to ${parseBackendUrl(backendUrl)}`
      );
    })
    .catch((cause) => {
      console.error(`The browser companion could not start: ${cause?.message ?? cause}`);
      process.exitCode = 1;
    });
}