// Phrase Match device token (#282, mvp-lookup-job-contract §4).
//
// The durable lookup job routes are owned per installation: the client
// generates one random token of at least 128 bits, keeps it locally and
// sends it as `Authorization: Bearer <token>` on every job call. The token
// lives in the page's localStorage under `phrasematch.deviceToken` — it
// has to outlive the tab, which is why it is not the sessionStorage the
// session credential uses (web/session.mjs).
//
//   import { getDeviceToken, DEVICE_TOKEN_KEY } from "./device-token.mjs";
//
//   const token = getDeviceToken(globalThis.localStorage);
//
// getDeviceToken(storage) returns the stored value unchanged when it is 64
// lowercase hex characters (32 bytes); otherwise it creates a new token
// from 32 random bytes via crypto.getRandomValues, stores it and returns
// it. With null storage — or a storage object that throws on access, as a
// browser with storage disabled or in a private window does — an
// in-memory value held for the lifetime of the process stands in, so the
// jobs transport always has a token to present even when nothing can be
// persisted.

/** The localStorage key holding the device token, and nothing else. */
export const DEVICE_TOKEN_KEY = "phrasematch.deviceToken";

/** 32 random bytes, hex-encoded: exactly 64 lowercase hex characters. */
const TOKEN_PATTERN = /^[0-9a-f]{64}$/;

// The process-lifetime fallback token, created on first use. One value
// per process: a page whose storage throws must still present the same
// token across its calls, or the jobs it submitted would look unowned.
let processToken = null;

/** 32 random bytes from crypto.getRandomValues, as 64 lowercase hex chars. */
function newToken() {
  const bytes = new Uint8Array(32);
  globalThis.crypto.getRandomValues(bytes);
  let hex = "";
  for (const byte of bytes) {
    hex += byte.toString(16).padStart(2, "0");
  }
  return hex;
}

/**
 * The installation's device token.
 *
 * @param {{getItem: (key: string) => string|null,
 *   setItem: (key: string, value: string) => void} | null | undefined} storage
 *   The page's localStorage, or any object with the same two methods;
 *   nullish falls back to a process-lifetime in-memory value.
 * @returns {string} 64 lowercase hex characters.
 */
export function getDeviceToken(storage) {
  if (storage !== null && storage !== undefined) {
    try {
      const stored = storage.getItem(DEVICE_TOKEN_KEY);
      if (typeof stored === "string" && TOKEN_PATTERN.test(stored)) {
        // A valid stored token is returned as-is: nothing is rewritten and
        // no new randomness is spent.
        return stored;
      }
      // Nothing stored, or a value that is not the token's shape (an old
      // entry, a truncated or upper-cased value): create, store, return.
      const token = newToken();
      storage.setItem(DEVICE_TOKEN_KEY, token);
      return token;
    } catch {
      // A storage that throws on read or write holds nothing trustworthy:
      // the process-lifetime token below stands in for this page.
    }
  }
  if (processToken === null) {
    processToken = newToken();
  }
  return processToken;
}