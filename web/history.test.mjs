// Tests for web/history.mjs. Runs offline on Node 24: node --test web/history.test.mjs

import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { HISTORY_KEY, createHistory, fetchHistoryPage, localOutcome } from "./history.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const readJson = (rel) => JSON.parse(readFileSync(path.resolve(here, "..", "contract", "fixtures", rel), "utf8"));

function memoryStorage(initial) {
  const map = new Map(Object.entries(initial ?? {}));
  return {
    map,
    getItem: (key) => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => map.set(key, String(value)),
    removeItem: (key) => map.delete(key),
  };
}

describe("localOutcome", () => {
  it("keeps known history outcomes and maps everything else to no_response", () => {
    assert.equal(localOutcome("completed"), "completed");
    assert.equal(localOutcome("provider_timeout"), "provider_timeout");
    assert.equal(localOutcome("invalid_request"), "invalid_request");
    assert.equal(localOutcome("unknown_code"), "no_response");
    assert.equal(localOutcome(null), "no_response");
    assert.equal(localOutcome(undefined), "no_response");
    assert.equal(localOutcome(""), "no_response");
  });
});

describe("createHistory", () => {
  it("keeps the 100 newest history entries", () => {
    const storage = memoryStorage();
    const history = createHistory(storage);
    for (let i = 1; i <= 101; i += 1) {
      history.add(`phrase ${i}`, `2026-12-28T10:00:${String(i % 60).padStart(2, "0")}.000Z`, "completed");
    }
    const list = history.list();
    assert.equal(list.length, 100);
    assert.equal(list[0].phrase, "phrase 101");
    assert.equal(list[99].phrase, "phrase 2");
  });

  it("treats invalid stored history as empty", () => {
    assert.deepEqual(createHistory(memoryStorage({ [HISTORY_KEY]: "{oops" })).list(), []);
    assert.deepEqual(createHistory(memoryStorage({ [HISTORY_KEY]: '{"not":"array"}' })).list(), []);
  });

  it("records a completed lookup and a provider_timeout failure", () => {
    const history = createHistory(memoryStorage());
    history.add("делать из мухи слона", "2026-12-28T10:00:00.000Z", "completed");
    history.add("небывалая фраза", "2026-12-28T10:01:00.000Z", "provider_timeout");
    assert.deepEqual(history.list(), [
      { phrase: "небывалая фраза", lookedUpAt: "2026-12-28T10:01:00.000Z", outcome: "provider_timeout" },
      { phrase: "делать из мухи слона", lookedUpAt: "2026-12-28T10:00:00.000Z", outcome: "completed" },
    ]);
  });

  it("ignores blank and over-long phrases and survives a throwing setItem", () => {
    const throwing = {
      getItem: () => null,
      setItem: () => { throw new Error("quota"); },
      removeItem: () => {},
    };
    const history = createHistory(throwing);
    history.add("", "2026-12-28T10:00:00.000Z", "completed");
    history.add("   ", "2026-12-28T10:00:00.000Z", "completed");
    history.add("x".repeat(161), "2026-12-28T10:00:00.000Z", "completed");
    history.add("😀".repeat(161), "2026-12-28T10:00:00.000Z", "completed");
    history.add("😀".repeat(160), "2026-12-28T10:00:00.000Z", "completed");
    assert.equal(history.list().length, 1);
    assert.deepEqual(createHistory(null).list(), []);
  });

  it("persists to storage and reads it back", () => {
    const storage = memoryStorage();
    createHistory(storage).add("делать из мухи слона", "2026-12-28T10:00:00.000Z", "completed");
    assert.equal(createHistory(storage).list().length, 1);
  });

  it("does not overwrite rows written through a second instance over one storage", () => {
    const storage = memoryStorage();
    const first = createHistory(storage);
    const second = createHistory(storage);
    first.add("делать из мухи слона", "2026-12-28T10:00:00.000Z", "completed");
    second.add("небывалая фраза", "2026-12-28T10:01:00.000Z", "unsupported_phrase");
    assert.deepEqual(first.list(), [
      { phrase: "небывалая фраза", lookedUpAt: "2026-12-28T10:01:00.000Z", outcome: "unsupported_phrase" },
      { phrase: "делать из мухи слона", lookedUpAt: "2026-12-28T10:00:00.000Z", outcome: "completed" },
    ]);
    assert.deepEqual(second.list(), first.list());
    first.add("Закручивание гаек", "2026-12-28T10:02:00.000Z", "completed");
    assert.equal(second.list().length, 3);
    assert.equal(second.list()[0].phrase, "Закручивание гаек");
  });
});

describe("fetchHistoryPage", () => {
  it("GETs the first page with the account credential", async () => {
    const calls = [];
    const fetchImpl = (url, init) => {
      calls.push({ url, init });
      return Promise.resolve(Response.json(readJson("wire/history-page.json")));
    };
    const page = await fetchHistoryPage({ fetchImpl, credential: "cred-1" });
    assert.equal(calls[0].url, "/api/v1/history?limit=20");
    assert.equal(calls[0].init.method, "GET");
    assert.equal(calls[0].init.headers.accept, "application/json");
    assert.equal(calls[0].init.headers.authorization, "Bearer cred-1");
    assert.equal(calls[0].init.redirect, "manual");
    assert.equal(page.items.length, 2);
    assert.equal(page.nextBefore, "9007199254740993");
  });

  it("adds before when a cursor is given", async () => {
    const urls = [];
    const fetchImpl = (url) => {
      urls.push(url);
      return Promise.resolve(Response.json(readJson("wire/history-page.json")));
    };
    await fetchHistoryPage({ fetchImpl, credential: "c", before: "7" });
    assert.equal(urls[0], "/api/v1/history?limit=20&before=7");
  });

  it("throws with a numeric status on non-2xx and on a schema-invalid 2xx", async () => {
    await assert.rejects(
      fetchHistoryPage({ fetchImpl: () => Promise.resolve(new Response("", { status: 401 })), credential: "c" }),
      (error) => error.status === 401
    );
    await assert.rejects(
      fetchHistoryPage({ fetchImpl: () => Promise.resolve(Response.json({ items: "nope" })), credential: "c" })
    );
  });
});
