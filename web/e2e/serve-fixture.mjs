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

function frames(buf) {
  return buf
    .toString("utf8")
    .split(/\n\n+/)
    .filter((part) => part.includes("event:"))
    .map((part) => `${part.trim()}\n\n`);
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
  if (req.method !== "POST" || (req.url || "").split("?")[0] !== "/api/v1/lookups") {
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
  let parts = frames(generated);
  let pauseAfterPreview = true;
  if (/unsupported|нет такой/i.test(phrase)) {
    parts = frames(errored);
    pauseAfterPreview = false;
  } else if (/stored/i.test(phrase)) {
    parts = frames(stored);
    pauseAfterPreview = false;
  }
  res.writeHead(200, {
    "content-type": "text/event-stream; charset=utf-8",
    "cache-control": "no-store",
  });
  for (const part of parts) {
    if (pauseAfterPreview && part.startsWith("event: complete")) {
      await new Promise((resolve) => setTimeout(resolve, 400));
    }
    res.write(part);
  }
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
