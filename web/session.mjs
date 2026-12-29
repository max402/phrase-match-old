// Phrase Match browser session storage (#314).
//
// The session routes answer a credential exactly once: POST
// /api/v1/sessions/anonymous and the Google exchange both answer 201 with
// {"principalId", "credential", "expiresAt"}, and that response is the
// credential's one and only appearance on the wire. This module keeps it for
// the page: the issued session is stored as JSON in the page's Web Storage
// (the page uses localStorage, or an in-memory fallback when it is
// unreachable) under the key `phrasematch.session`, and read back as the
// same object.
//
//   import { createSessionStore } from "./session.mjs";
//
//   const store = createSessionStore(globalThis.localStorage);
//   store.save(issuedSession);   // after a 201
//   store.get();                 // -> the issued session object, or null
//   store.clear();               // forget the session
//
// createSessionStore(storage) takes any Web Storage-shaped object
// (getItem/setItem/removeItem). When no storage is handed in — Node test
// runs and browsers with storage disabled — an in-memory fallback keeps the
// same interface for the lifetime of the process; nothing is persisted.
//
// Unreadable state is never an error: a missing key, an empty value and
// corrupt JSON all read back as `null`, so a damaged entry degrades to "not
// signed in" instead of breaking the page. `isExpired` answers whether a
// stored session's expiry has passed, so callers can treat an expired
// credential as absent.

/** The storage key holding the issued session, and nothing else. */
export const SESSION_STORAGE_KEY = "phrasematch.session";

/**
 * The session store over one storage.
 *
 * @param {{getItem: (key: string) => string|null,
 *   setItem: (key: string, value: string) => void,
 *   removeItem: (key: string) => void} | null | undefined} storage
 *   The page's Web Storage (localStorage on the page), or any object with
 *   the same three methods; nullish falls back to process-lifetime memory.
 * @returns {{
 *   get: () => object|null,          // the stored session, or null
 *   save: (session: object) => void, // store an issued-session body; a
 *                                    // refused write leaves no session
 *   clear: () => void,               // remove the stored session
 * }}
 */
export function createSessionStore(storage) {
  const backing = storage ?? memoryStorage();
  return {
    get() {
      let raw;
      try {
        raw = backing.getItem(SESSION_STORAGE_KEY);
      } catch {
        return null;
      }
      if (typeof raw !== "string" || raw === "") return null;
      try {
        const parsed = JSON.parse(raw);
        return parsed !== null && typeof parsed === "object" ? parsed : null;
      } catch {
        // Corrupt stored JSON reads as no session.
        return null;
      }
    },
    save(session) {
      try {
        backing.setItem(SESSION_STORAGE_KEY, JSON.stringify(session));
      } catch {
        // A storage that refuses writes holds nothing readable: a failed
        // save reads back as no stored session instead of surfacing as a
        // sign-in failure after the credential's only wire appearance.
      }
    },
    clear() {
      try {
        backing.removeItem(SESSION_STORAGE_KEY);
      } catch {
        // A storage that refuses removal holds nothing readable anyway.
      }
    },
  };
}

/**
 * The credential a signed-in writer's lookups are submitted with (#398),
 * read at submit time from the stored session: the credential only when
 * the stored session is a live account session — `account === true`, not
 * expired and a non-empty string credential — and `null` otherwise, so
 * anonymous, expired and unreadable sessions submit anonymously and no
 * request is made to find out. Reading makes no request and creates no
 * session: the store is the only source.
 *
 * @param {ReturnType<typeof createSessionStore>} store The session store.
 * @param {number} [now=Date.now()] The moment to compare expiry against.
 * @returns {string|null} The account credential, or null when none is live.
 */
export function accountCredential(store, now = Date.now()) {
  const stored = store.get();
  if (stored === null || stored === undefined || typeof stored !== "object") return null;
  if (stored.account !== true) return null;
  if (typeof stored.credential !== "string" || stored.credential === "") return null;
  if (isExpired(stored, now)) return null;
  return stored.credential;
}

/**
 * True when a stored session must be treated as absent: no object, no
 * expiry, an unparseable expiry, or a moment at or past it.
 *
 * @param {object|null|undefined} session A store.get() result.
 * @param {number} [now=Date.now()] The moment to compare against.
 */
export function isExpired(session, now = Date.now()) {
  if (session === null || session === undefined || typeof session !== "object") return true;
  if (typeof session.expiresAt !== "string") return true;
  const expiry = Date.parse(session.expiresAt);
  return Number.isNaN(expiry) || expiry <= now;
}

/** The in-memory fallback: a Storage-shaped object over a Map. */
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
