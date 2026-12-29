// Phrase Match browser device token (#398).
//
// One installation owns exactly one random device token, generated
// client-side and kept locally, sent as `Authorization: Bearer <token>`
// on the durable job calls (docs/plan/mvp-lookup-job-contract.md §4).
// The token is 32 secure random bytes rendered as 64 lowercase hex
// characters, stored under the key `phrasematch.deviceToken` in the
// page's storage — the same key the iOS app's
// `DefaultsDeviceTokenStorage` uses.
//
//   import { getDeviceToken } from "./device-token.mjs";
//
//   const token = getDeviceToken(globalThis.localStorage);
//
// A stored value is reused only when it already has the exact token
// shape; anything else (missing, corrupt, wrong alphabet) is replaced
// by a freshly generated token. When storage is null or throws —
// storage disabled, a refused write — the token is kept in memory for
// the page instead, so every call in the page still sees the one token.

/** The storage key holding the installation's device token, and nothing else. */
export const DEVICE_TOKEN_STORAGE_KEY = "phrasematch.deviceToken";

/** The exact shape of a device token: 32 bytes as 64 lowercase hex. */
const TOKEN_PATTERN = /^[0-9a-f]{64}$/;

/** The one in-memory token, used only when storage is null or throws. */
let memoryToken = null;

/**
 * The installation's device token: the stored one when it has the token
 * shape, otherwise a freshly generated one, written back to storage.
 * With null storage, or storage that throws, one in-memory token is
 * kept for the page and returned by every call.
 *
 * @param {{getItem: (key: string) => string|null,
 *   setItem: (key: string, value: string) => void} | null | undefined} storage
 *   Web Storage-shaped storage, or nullish for the in-memory fallback.
 * @returns {string} 64 lowercase hex characters.
 */
export function getDeviceToken(storage) {
  try {
    if (storage != null) {
      const stored = storage.getItem(DEVICE_TOKEN_STORAGE_KEY);
      if (typeof stored === "string" && TOKEN_PATTERN.test(stored)) return stored;
      const fresh = generateToken();
      storage.setItem(DEVICE_TOKEN_STORAGE_KEY, fresh);
      return fresh;
    }
  } catch {
    // Storage that throws is not a missing token: fall through to the
    // in-memory token rather than failing the lookup over it.
  }
  if (memoryToken === null) memoryToken = generateToken();
  return memoryToken;
}

/** One fresh device token: 32 secure random bytes as 64 lowercase hex. */
function generateToken() {
  const bytes = new Uint8Array(32);
  crypto.getRandomValues(bytes);
  return [...bytes].map((byte) => byte.toString(16).padStart(2, "0")).join("");
}
