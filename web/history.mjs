// Phrase Match lookup history (feature 3).
//
// The device-local list shown while signed out, and the server page
// fetched while signed in. Signed-in history is never persisted here: it
// is fetched fresh on each render. Local rows are written for every
// finished lookup, signed in or not, and keep the 100 newest entries.

import { validateSchema } from "./contract-validate.mjs";
import { WIRE_SCHEMAS } from "./schemas.gen.mjs";

/** The storage key holding the device-local history list. */
export const HISTORY_KEY = "phrasematch.history";

/** The outcomes the wire contract's history page can carry (15 values). */
export const HISTORY_OUTCOMES = new Set([
  "completed",
  "invalid_request",
  "missing_idempotency_key",
  "unauthorized",
  "job_unauthorized",
  "lookup_in_progress",
  "idempotency_conflict",
  "rate_limited",
  "busy",
  "storage_failure",
  "unsupported_phrase",
  "invalid_provider_output",
  "provider_timeout",
  "provider_unavailable",
  "provider_uncertain",
]);

const MAX_ENTRIES = 100;
const MAX_PHRASE_CODE_POINTS = 160;

/**
 * Map a server error code to a history outcome (rule 4): the code itself
 * when it is one of the 15 history outcomes, else the local-only
 * `no_response` for timeouts, transport failures, offline, interrupted
 * and unreadable answers and unknown codes.
 */
export function localOutcome(code) {
  return typeof code === "string" && HISTORY_OUTCOMES.has(code) ? code : "no_response";
}

/**
 * The device-local history list over one storage.
 *
 * @param {{getItem: Function, setItem: Function, removeItem: Function} | null | undefined} [storage]
 *   Web Storage-shaped storage, or nullish for in-memory only. A `setItem`
 *   that throws keeps the list in memory without throwing.
 * @returns {{add: (phrase: string, lookedUpAt: string, outcome: string) => void,
 *   list: () => Array<{phrase: string, lookedUpAt: string, outcome: string}>}}
 */
export function createHistory(storage) {
  // The stored list, when storage is readable and holds a usable snapshot.
  // Null means no snapshot to adopt — storage unreadable, nothing stored,
  // or a value that is not a well-formed history array — so callers keep
  // their in-memory list (the fallback when `setItem` throws).
  function readStored() {
    if (storage == null) return null;
    try {
      const raw = storage.getItem(HISTORY_KEY);
      if (typeof raw !== "string" || raw === "") return null;
      const parsed = JSON.parse(raw);
      if (!Array.isArray(parsed)) return null;
      return parsed.filter(
        (entry) =>
          entry !== null &&
          typeof entry === "object" &&
          typeof entry.phrase === "string" &&
          typeof entry.lookedUpAt === "string" &&
          typeof entry.outcome === "string"
      );
    } catch {
      return null;
    }
  }

  // Re-read at the start of every operation, so a second tab's writes are
  // never overwritten from a stale in-memory copy.
  let memory = readStored() ?? [];

  function refreshFromStorage() {
    const stored = readStored();
    if (stored !== null) memory = stored;
  }

  function persist() {
    if (storage == null) return;
    try {
      storage.setItem(HISTORY_KEY, JSON.stringify(memory));
    } catch {
      // Keep the list in memory without throwing.
    }
  }

  return {
    add(phrase, lookedUpAt, outcome) {
      if (typeof phrase !== "string" || phrase.trim() === "") return;
      if ([...phrase].length > MAX_PHRASE_CODE_POINTS) return;
      refreshFromStorage();
      memory.unshift({ phrase, lookedUpAt, outcome });
      if (memory.length > MAX_ENTRIES) memory.length = MAX_ENTRIES;
      persist();
    },
    list() {
      refreshFromStorage();
      return memory.map((entry) => ({ ...entry }));
    },
  };
}

/**
 * Fetch one page of the signed-in writer's server history.
 *
 * @param {object} options
 * @param {Function} options.fetchImpl fetch implementation.
 * @param {string} options.credential The account session credential.
 * @param {string|null} [options.before=null] Decimal id cursor.
 * @returns {Promise<{items: Array, nextBefore: string|null}>}
 */
export async function fetchHistoryPage({ fetchImpl, credential, before = null }) {
  let url = "/api/v1/history?limit=20";
  if (before !== null && before !== undefined) url += `&before=${encodeURIComponent(String(before))}`;
  const res = await fetchImpl(url, {
    method: "GET",
    headers: {
      accept: "application/json",
      authorization: `Bearer ${credential}`,
    },
    redirect: "manual",
  });
  if (typeof res.status !== "number" || res.status < 200 || res.status >= 300) {
    const error = new Error(`History request failed with HTTP ${res.status}.`);
    error.status = res.status;
    throw error;
  }
  const body = await res.json();
  if (!validateSchema(WIRE_SCHEMAS.historyPage, body)) {
    throw new Error("The history response did not match the contract.");
  }
  return { items: body.items, nextBefore: body.nextBefore };
}
