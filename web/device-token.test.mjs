// Tests for web/device-token.mjs (#282). Runs offline on Node 24:
//
//   node --test web/device-token.test.mjs        (or web/*.test.mjs)
//
// The acceptance criterion these prove (AC6): getDeviceToken creates one
// 64-lowercase-hex token, stores it under phrasematch.deviceToken and
// returns the same value on the next call. The surrounding rules the ticket
// states are covered too: a valid stored token is reused unchanged, a
// stored value that is not the token's shape is replaced, and null or
// throwing storage falls back to one in-memory value for the process.

import { describe, it } from "node:test";
import assert from "node:assert/strict";

import { getDeviceToken, DEVICE_TOKEN_KEY } from "./device-token.mjs";

const TOKEN_PATTERN = /^[0-9a-f]{64}$/;

/** An in-memory double of the Web Storage API localStorage implements. */
function memoryStorage(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    getItem: (key) => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => {
      map.set(key, String(value));
    },
  };
}

/** A storage whose every access throws, like a disabled or blocked one. */
function throwingStorage() {
  return {
    getItem() {
      throw new Error("storage blocked");
    },
    setItem() {
      throw new Error("storage blocked");
    },
  };
}

describe("device token (#282)", () => {
  it("creates one device token and reuses the stored one", () => {
    assert.equal(DEVICE_TOKEN_KEY, "phrasematch.deviceToken");
    const storage = memoryStorage();

    const first = getDeviceToken(storage);
    assert.match(first, TOKEN_PATTERN, "the created token is 64 lowercase hex characters");
    assert.equal(storage.getItem(DEVICE_TOKEN_KEY), first, "it is stored under the contract's key");

    // AC6: the next call returns the same stored value.
    const second = getDeviceToken(storage);
    assert.equal(second, first, "the stored token is reused unchanged");
    assert.equal(storage.getItem(DEVICE_TOKEN_KEY), first, "the stored token is not rewritten");
  });

  it("returns a valid stored token without spending new randomness", () => {
    // A stored value already in the token's shape — even one this process
    // did not create — is the installation's token: returned as-is.
    const stored = "ab".repeat(32);
    const storage = memoryStorage({ [DEVICE_TOKEN_KEY]: stored });
    assert.equal(getDeviceToken(storage), stored);
    assert.equal(storage.getItem(DEVICE_TOKEN_KEY), stored);
  });

  it("replaces a stored value that is not the token's shape", () => {
    for (const damaged of [
      "AB".repeat(32), // upper-case hex is not the token's shape
      "ab".repeat(31), // 62 characters
      "ab".repeat(32) + "cd", // 66 characters
      "", // an empty entry
      "not-a-token",
    ]) {
      const storage = memoryStorage({ [DEVICE_TOKEN_KEY]: damaged });
      const token = getDeviceToken(storage);
      assert.match(token, TOKEN_PATTERN, `a fresh token replaces ${JSON.stringify(damaged)}`);
      assert.equal(storage.getItem(DEVICE_TOKEN_KEY), token, "the fresh token is stored");
    }
  });

  it("gives two installations different tokens", () => {
    const one = getDeviceToken(memoryStorage());
    const two = getDeviceToken(memoryStorage());
    assert.match(one, TOKEN_PATTERN);
    assert.match(two, TOKEN_PATTERN);
    assert.notEqual(one, two, "each installation creates its own random token");
  });

  it("holds one in-memory value for the process when storage is null", () => {
    const first = getDeviceToken(null);
    assert.match(first, TOKEN_PATTERN, "the fallback is still a valid token");
    // The same value for every later call in this process, and for any
    // other nullish storage argument: one token per installation.
    assert.equal(getDeviceToken(null), first);
    assert.equal(getDeviceToken(undefined), first);
  });

  it("holds one in-memory value for the process when the storage throws", () => {
    const first = getDeviceToken(throwingStorage());
    assert.match(first, TOKEN_PATTERN);
    // A storage that refuses both reads and writes cannot hold a token, so
    // the process-lifetime value stands in — stably, across calls.
    assert.equal(getDeviceToken(throwingStorage()), first);
    assert.equal(getDeviceToken(null), first);
  });

  it("falls back to the process value when only the write throws", () => {
    // A read-only storage (private-mode quota): the created token cannot be
    // stored, so the caller gets the process-lifetime value instead of a
    // token the next page load would never find again.
    const map = new Map();
    const readOnly = {
      getItem: (key) => (map.has(key) ? map.get(key) : null),
      setItem() {
        throw new Error("quota exceeded");
      },
    };
    const token = getDeviceToken(readOnly);
    assert.match(token, TOKEN_PATTERN);
    assert.equal(getDeviceToken(readOnly), token, "the fallback is stable across calls");
    assert.equal(getDeviceToken(null), token);
  });
});