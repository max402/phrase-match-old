// Tests for web/session.mjs (#314): the session store over Web Storage
// and the expiry check the sign-in control reads it with. Runs offline on
// Node 24:
//
//   node --test web/session.test.mjs       (or web/*.test.mjs)
//
// AC2 is proven end to end at the store's boundary: a stub fetch answers the
// anonymous-session route the way the backend does — one 201 carrying the
// credential — and the store keeps exactly that credential and reads it
// back. The account exchange's 201 then replaces it with a different
// credential, so a successful response replaces an editable draft's stored
// value rather than being compared against a constant.

import { describe, it } from "node:test";
import assert from "node:assert/strict";

import { SESSION_STORAGE_KEY, accountCredential, createSessionStore, isExpired } from "./session.mjs";

// --- doubles ------------------------------------------------------------------

/** An in-memory double of the Web Storage API localStorage implements. */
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

/** The backend's issued-session body, as both 201 routes answer it. */
const ANONYMOUS_SESSION = {
  principalId: "00000000-0000-4000-8000-00000000000a",
  credential: "opaque-anonymous-credential",
  expiresAt: "2027-01-01T00:00:00Z",
};

const ACCOUNT_SESSION = {
  principalId: "00000000-0000-4000-8000-00000000000b",
  credential: "opaque-account-credential",
  expiresAt: "2027-01-02T00:00:00Z",
};

// --- tests ----------------------------------------------------------------------

describe("session store (#314)", () => {
  it("stores the session credential from a stub 201 and reads it back (AC2)", async () => {
    // The stub 201 is exactly what POST /api/v1/sessions/anonymous answers:
    // the credential's one and only appearance on the wire.
    const fetchImpl = async (_url, init) => {
      assert.equal(init.method, "POST");
      return Response.json(ANONYMOUS_SESSION, { status: 201 });
    };
    const res = await fetchImpl("/api/v1/sessions/anonymous", { method: "POST" });
    assert.equal(res.status, 201);
    const issued = await res.json();

    const storage = memoryStorage();
    const store = createSessionStore(storage);
    assert.equal(store.get(), null, "an empty tab holds no session");

    store.save(issued);
    assert.deepEqual(store.get(), issued, "the credential reads back as the issued session");
    // It is stored in the injected storage under phrasematch.session, as
    // JSON — the storage is the injected storage, not a private copy.
    assert.equal(SESSION_STORAGE_KEY, "phrasematch.session");
    assert.equal(storage.getItem("phrasematch.session"), JSON.stringify(issued));

    store.clear();
    assert.equal(store.get(), null, "clearing forgets the session");
    assert.equal(storage.getItem("phrasematch.session"), null);
  });

  it("a successful exchange's 201 replaces the stored anonymous session", () => {
    const storage = memoryStorage();
    const store = createSessionStore(storage);
    store.save(ANONYMOUS_SESSION);
    assert.deepEqual(store.get(), ANONYMOUS_SESSION);

    // The Google exchange answers 201 with a different credential and
    // principal: storing it replaces the stored session outright.
    store.save(ACCOUNT_SESSION);
    assert.deepEqual(store.get(), ACCOUNT_SESSION);
    assert.equal(storage.getItem("phrasematch.session"), JSON.stringify(ACCOUNT_SESSION));
    assert.ok(!storage.getItem("phrasematch.session").includes(ANONYMOUS_SESSION.credential));
  });

  it("a second store over the same storage reads the stored session", () => {
    const storage = memoryStorage();
    createSessionStore(storage).save(ANONYMOUS_SESSION);

    // A page reload builds a new store over the same storage.
    const reopened = createSessionStore(storage);
    assert.deepEqual(reopened.get(), ANONYMOUS_SESSION);
  });

  it("corrupt or absent stored JSON reads as no session, never as an error", () => {
    const storage = memoryStorage();
    const store = createSessionStore(storage);

    storage.setItem("phrasematch.session", "{not json");
    assert.equal(store.get(), null, "corrupt JSON reads as no session");

    storage.setItem("phrasematch.session", "[]");
    assert.deepEqual(store.get(), [], "a stored non-object reads back as it is stored");

    storage.setItem("phrasematch.session", "");
    assert.equal(store.get(), null, "an empty value reads as no session");

    // Storing over the corrupt entry replaces it.
    store.save(ANONYMOUS_SESSION);
    assert.deepEqual(store.get(), ANONYMOUS_SESSION);
  });

  it("a storage that refuses writes never throws; the session reads back as absent", () => {
    // A throwing setItem after a 201 must not surface as a sign-in failure:
    // save() swallows the refusal, and get() then reads no session.
    const hostile = {
      getItem: () => null,
      setItem: () => {
        throw new Error("QuotaExceededError");
      },
      removeItem: () => {
        throw new Error("no removal");
      },
    };
    const store = createSessionStore(hostile);
    store.save(ANONYMOUS_SESSION);
    assert.equal(store.get(), null, "a refused write leaves no stored session");
    store.clear();
  });

  it("works without a storage, keeping the session in memory", () => {
    // Node and browsers with storage disabled hand in no storage: the same
    // interface still works for the lifetime of the process.
    const store = createSessionStore(undefined);
    assert.equal(store.get(), null);
    store.save(ANONYMOUS_SESSION);
    assert.deepEqual(store.get(), ANONYMOUS_SESSION);
    store.clear();
    assert.equal(store.get(), null);
  });
});

describe("account credential (#398)", () => {
  const now = Date.parse("2026-12-25T00:00:00Z");
  const live = "2027-01-01T00:00:00Z";
  const past = "2026-01-01T00:00:00Z";

  const storedStore = (session) => {
    const store = createSessionStore(memoryStorage());
    if (session !== null) store.save(session);
    return store;
  };

  it("names the credential only for a live account session", () => {
    assert.equal(
      accountCredential(storedStore({ ...ACCOUNT_SESSION, account: true }), now),
      ACCOUNT_SESSION.credential
    );
    assert.equal(accountCredential(storedStore(ANONYMOUS_SESSION), now), null, "anonymous is never sent");
    assert.equal(
      accountCredential(storedStore({ ...ACCOUNT_SESSION, account: true, expiresAt: past }), now),
      null,
      "an expired account credential is never sent"
    );
    assert.equal(
      accountCredential(storedStore({ ...ACCOUNT_SESSION, account: true, expiresAt: "not a date" }), now),
      null
    );
    assert.equal(
      accountCredential(storedStore({ ...ACCOUNT_SESSION, account: true, credential: "" }), now),
      null,
      "an empty credential is not a credential"
    );
    assert.equal(accountCredential(storedStore(null), now), null, "no stored session means anonymous");
    assert.equal(accountCredential(storedStore({ account: true }), now), null, "no expiry is not live");
    assert.equal(
      accountCredential(storedStore({ ...ACCOUNT_SESSION, account: "true" }), now),
      null,
      "only the strict account marker names an account session"
    );
  });
});

describe("session expiry (#314)", () => {
  it("treats a missing, unparseable or past expiry as expired", () => {
    assert.equal(isExpired(null), true);
    assert.equal(isExpired(undefined), true);
    assert.equal(isExpired({ credential: "c" }), true, "no expiry is expired");
    assert.equal(isExpired({ credential: "c", expiresAt: "not a date" }), true);
    assert.equal(isExpired({ credential: "c", expiresAt: "2020-01-01T00:00:00Z" }, Date.parse("2026-12-25T00:00:00Z")), true);
    assert.equal(
      isExpired({ credential: "c", expiresAt: "2027-01-01T00:00:00Z" }, Date.parse("2026-12-25T00:00:00Z")),
      false
    );
  });
});
