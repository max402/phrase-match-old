// Tests for web/device-token.mjs (#398): one 64-hex device token kept
// under `phrasematch.deviceToken`, reused when stored, regenerated when
// the stored value is not a token, and kept in memory when storage is
// null or throws. Runs offline on Node 24:
//
//   node --test web/device-token.test.mjs       (or web/*.test.mjs)

import { describe, it } from "node:test";
import assert from "node:assert/strict";

import { DEVICE_TOKEN_STORAGE_KEY, getDeviceToken } from "./device-token.mjs";

/** An in-memory double of the Web Storage API. */
function memoryStorage(seed = {}) {
  const map = new Map(Object.entries(seed));
  return {
    getItem: (key) => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => {
      map.set(key, String(value));
    },
    removeItem: (key) => {
      map.delete(key);
    },
    map,
  };
}

describe("device token (#398)", () => {
  it("keeps one 64-hex device token in storage", () => {
    const storage = memoryStorage();
    const first = getDeviceToken(storage);
    const second = getDeviceToken(storage);

    assert.equal(first, second, "two calls return the one stored token");
    assert.match(first, /^[0-9a-f]{64}$/, "the token is 32 bytes as 64 lowercase hex");
    assert.equal(
      storage.getItem(DEVICE_TOKEN_STORAGE_KEY),
      first,
      "the token is stored under phrasematch.deviceToken"
    );
    assert.equal(DEVICE_TOKEN_STORAGE_KEY, "phrasematch.deviceToken");
  });

  it("reuses a stored token that already has the token shape", () => {
    const stored = "a".repeat(64);
    const storage = memoryStorage({ [DEVICE_TOKEN_STORAGE_KEY]: stored });
    assert.equal(getDeviceToken(storage), stored);
    assert.equal(storage.getItem(DEVICE_TOKEN_STORAGE_KEY), stored);
  });

  it("regenerates a stored value that is not a token", () => {
    for (const bad of ["", "not-a-token", "A".repeat(64), "a".repeat(63), "g".repeat(64)]) {
      const storage = memoryStorage({ [DEVICE_TOKEN_STORAGE_KEY]: bad });
      const token = getDeviceToken(storage);
      assert.match(token, /^[0-9a-f]{64}$/, `a stored ${JSON.stringify(bad)} is replaced`);
      assert.notEqual(token, bad);
      assert.equal(storage.getItem(DEVICE_TOKEN_STORAGE_KEY), token);
    }
  });

  it("keeps one in-memory token when storage is null", () => {
    const first = getDeviceToken(null);
    const second = getDeviceToken(undefined);
    assert.equal(first, second, "the page keeps one in-memory token");
    assert.match(first, /^[0-9a-f]{64}$/);
  });

  it("keeps one in-memory token when storage throws", () => {
    const throwing = {
      getItem() {
        throw new Error("storage disabled");
      },
      setItem() {
        throw new Error("storage disabled");
      },
    };
    const first = getDeviceToken(throwing);
    const second = getDeviceToken(throwing);
    assert.equal(first, second, "a throwing storage still yields the one page token");
    assert.match(first, /^[0-9a-f]{64}$/);
  });
});
