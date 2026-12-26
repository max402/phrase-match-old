// Starts the real browser companion (web/server.mjs) against a loopback mock
// that replays contract SSE fixtures. Playwright drives the page; this process
// does not open a desktop browser. Ports: PM_E2E_PORT (default 4199) and
// PM_E2E_BACKEND_PORT (default 18099).
import { createServer } from "node:http";
import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { startProxy } from "../server.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const fixtures = path.resolve(here, "..", "..", "contract", "fixtures", "wire");
const generated = readFileSync(path.join(fixtures, "generated.sse"));
const stored = readFileSync(path.join(fixtures, "stored.sse"));
const errored = readFileSync(path.join(fixtures, "error.sse"));

const webPort = Number(process.env.PM_E2E_PORT || 4199);
const backendPort = Number(process.env.PM_E2E_BACKEND_PORT || 18099);

// The dedicated preview-to-error phrase (#368): accepted and lookup_error
// from error.sse, preview from generated.sse. Like generated responses, its
// terminal frame waits on the per-phrase gate.
const PREVIEW_TO_ERROR_PHRASE = "нет такой фразы после превью";

// Gates keyed by the exact submitted phrase (#368). A gated response
// registers its gate before writing any preview bytes and waits on it before
// writing the terminal frame. POST /__e2e/release settles and removes the
// matching pending gate; a response close settles and removes only that
// response's own gate, so an old response's cleanup cannot delete a newer
// gate for the same phrase.
const gates = new Map();

function frames(buf) {
  return buf
    .toString("utf8")
    .split(/\n\n+/)
    .filter((part) => part.includes("event:"))
    .map((part) => `${part.trim()}\n\n`);
}

function frameFor(parts, event) {
  // A fixture's leading comment lines are glued to the first frame, so match
  // the event line inside each frame instead of the frame's start.
  return parts.find((part) => part.includes(`event: ${event}\n`));
}

function bodyOf(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", reject);
  });
}

const backend = createServer(async (req, res) => {
  const route = (req.url || "").split("?")[0];
  if (req.method === "POST" && route === "/__e2e/release") {
    const phrase = new URL(req.url, "http://127.0.0.1").searchParams.get("phrase") ?? "";
    const gate = gates.get(phrase);
    if (gate === undefined) {
      res.writeHead(404, { "content-type": "application/json" });
      res.end('{"code":"not_found","message":"no pending gate for that phrase","retryable":false}');
      return;
    }
    gates.delete(phrase);
    gate.settle();
    res.writeHead(204);
    res.end();
    return;
  }
  if (req.method !== "POST" || route !== "/api/v1/lookups") {
    res.writeHead(404, { "content-type": "application/json" });
    res.end('{"code":"not_found","message":"not the lookup route","retryable":false}');
    return;
  }
  let phrase = "";
  try {
    phrase = JSON.parse(await bodyOf(req)).phrase || "";
  } catch {
    phrase = "";
  }
  // Compose this submission's frames. Only the generated response and the
  // dedicated preview-to-error phrase are gated; the ordinary unsupported
  // and stored responses stream ungated.
  let parts;
  let gated = false;
  if (phrase === PREVIEW_TO_ERROR_PHRASE) {
    parts = [
      frameFor(frames(errored), "accepted"),
      frameFor(frames(generated), "preview"),
      frameFor(frames(errored), "lookup_error"),
    ];
    gated = true;
  } else if (/unsupported|нет такой/i.test(phrase)) {
    parts = frames(errored);
  } else if (/stored/i.test(phrase)) {
    parts = frames(stored);
  } else {
    parts = frames(generated);
    gated = true;
  }
  res.writeHead(200, {
    "content-type": "text/event-stream; charset=utf-8",
    "cache-control": "no-store",
  });
  if (!gated) {
    for (const part of parts) res.write(part);
    res.end();
    return;
  }
  let settle;
  const settled = new Promise((resolve) => {
    settle = resolve;
  });
  const gate = { settle };
  // Registered before any preview byte is written, so a release can never
  // outrun the gate it settles.
  gates.set(phrase, gate);
  let closed = false;
  res.once("close", () => {
    closed = true;
    // Remove only this response's own gate: a newer response for the same
    // phrase keeps its gate.
    if (gates.get(phrase) === gate) gates.delete(phrase);
    settle();
  });
  for (const part of parts.slice(0, -1)) res.write(part);
  await settled;
  if (closed) return;
  res.write(parts[parts.length - 1]);
  res.end();
});

await new Promise((resolve, reject) => {
  backend.once("error", reject);
  backend.listen(backendPort, "127.0.0.1", resolve);
});

const proxy = await startProxy({
  backendUrl: `http://127.0.0.1:${backendPort}`,
  port: webPort,
  host: "127.0.0.1",
});

console.log(`phrase-match e2e companion http://127.0.0.1:${proxy.port}`);

async function shutdown() {
  await proxy.close();
  await new Promise((resolve) => backend.close(resolve));
  process.exit(0);
}
process.on("SIGINT", shutdown);
process.on("SIGTERM", shutdown);
