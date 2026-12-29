// Phrase Match browser companion app module (T-015, extended by T-022).
//
// Wires the page (web/index.html) to the existing browser modules:
//
//   bindLookupPage(document, {lookupImpl, fetchImpl, writeText, tokenFn})
//                                                 — this module
//   lookup(phrase, {signal, onEvent, fetchImpl})   — web/lookup-client.mjs
//   renderPreview(container, preview)              — web/card.mjs
//   renderCard(container, card, {onCopy})          — web/card.mjs
//   createSessionStore(storage)                    — web/session.mjs
//
// Submission rules, per the ticket and poc-plan §4 ("The clients cancel
// superseded or dismissed lookups, ignore stale events, and allow explicit
// resubmission. No automatic replay."):
//
// - Every submission gets its own identity (a monotonic id) and its own
//   AbortController; the new request is set current before the previous
//   in-flight lookup is aborted, which cancels its POST through the proxy
//   and closes the upstream stream.
// - Every event callback and promise settlement is guarded by the active
//   identity: a superseded response — one whose frames are already in
//   flight or whose rejection or late settlement lands late — cannot
//   repaint the current result, because its id is no longer the active one.
// - `onEvent` drives the accepted and preview updates; the completed card
//   is rendered from the resolved promise, and terminal errors are handled
//   in the rejection path. Unknown event names are ignored (forward
//   compatibility).
// - A failure keeps its details in the page's one lookup status region:
//   the detailed message is the *last* thing written there, so the backend's
//   explanation, the reviewed-only coverage message, the unknown-phrase
//   explanation and the redirect guidance all stay on screen instead of
//   being overwritten by a bare "Lookup failed." #status is the only status
//   region; copy feedback has its own mounted polite live region.
// - A 307/308 from the backend reaches the caller as a redirect the lookup
//   client deliberately did not replay (the companion proxy forwards the
//   redirect as-is). Chrome's native fetch reports it as an opaqueredirect
//   response with status 0; other native fetch implementations report the
//   redirect status itself. Both are rendered as the same useful redirect
//   error instead of a bare "HTTP 0".
// - Typed failures offer an explicit recovery (T-022): a `Retry` button is
//   offered for a typed HTTP or stream error whose envelope says
//   `retryable === true`, and for eof, transport and timeout failures. It
//   submits the failed phrase once through the same submission path, is
//   shown only while the field still holds that phrase, is cleared at the
//   next submission, and moves focus to the field when activated. Nothing
//   replays a request automatically.
//
// Sign-in (#314): the account controls are wired by createSignInController,
// driven from bindLookupPage when the page carries them. The Google web
// client id comes from the page's #google-client-id meta tag; an empty one
// means sign-in is not configured and the button stays disabled. With a
// configured client id the control runs the session flow through the
// companion proxy's session routes: an anonymous session when the tab holds
// none, one sign-in nonce for it, the Google ID token for that nonce, and
// the exchange that answers the account credential, which web/session.mjs
// keeps in the page's storage under phrasematch.session. Only the exchange's 201
// body is stored with the `account: true` marker, and that marker is what
// makes a reload announce "Signed in." — an anonymous credential left by a
// cancelled or failed exchange does not. A 409 from the exchange is the
// pending-deletion restore offer; this page reports it in the account status
// region and confirms nothing on its own.
//
// The module is import-safe in Node: createSession(), createSignInController(),
// startFromDocument() and bindLookupPage() are exported for tests, and nothing
// touches the DOM until a document with the page's elements is handed in
// (browser startup binds the live document once, at the bottom of this
// module).

import {
  AbortLookupError,
  HttpLookupError,
  InterruptedLookupError,
  StreamLookupError,
  TimeoutLookupError,
  TransportLookupError,
  lookup,
} from "./lookup-client.mjs";
import { renderCard, renderPreview } from "./card.mjs";
import { accountCredential, createSessionStore, isExpired } from "./session.mjs";
import { getDeviceToken } from "./device-token.mjs";
import { createHistory, fetchHistoryPage, localOutcome } from "./history.mjs";

/** The session routes the sign-in flow calls, all proxied (#314). */
export const SESSION_ANONYMOUS_ROUTE = "/api/v1/sessions/anonymous";
export const SESSION_CURRENT_ROUTE = "/api/v1/sessions/current";
export const SESSION_GOOGLE_NONCE_ROUTE = "/api/v1/sessions/google/nonce";
export const SESSION_GOOGLE_ROUTE = "/api/v1/sessions/google";
export const SESSION_GOOGLE_RESTORE_ROUTE = "/api/v1/sessions/google/restore";

/**
 * The supersession-safe submission controller.
 *
 * @param {object} [view] UI callbacks, all optional:
 *   setStatus(text), showPreview(preview), showCard(card), clearResult(),
 *   setRetry(phrase|null). Every message the user has to read — including
 *   each failure's detailed explanation — goes through setStatus, because
 *   the page has exactly one lookup status region.
 * @param {typeof lookup} [lookupImpl=lookup] Injected lookup (tests).
 * @param {typeof fetch} [fetchImpl] Injected fetch, forwarded to the
 *   lookup implementation when supplied.
 * @param {() => object} [lookupContext] Extra lookup options merged into
 *   every submission at submit time (#398: the jobs transport, device
 *   token and live account credential). Called fresh per submission, so a
 *   credential read here is always current.
 * @returns {{submit: (phrase: string) => Promise<void>}}
 */
export function createSession({
  lookupImpl = lookup,
  fetchImpl,
  setStatus = () => {},
  showPreview = () => {},
  showCard = () => {},
  clearResult = () => {},
  setRetry = () => {},
  lookupContext = () => ({}),
  onSettled = () => {},
} = {}) {
  let activeId = 0;
  let activeController = null;

  /** A failure keeps its details in the page's one status region. */
  const fail = (detail) => setStatus(`Lookup failed: ${detail}`);

  /**
   * Present a terminal failure: clear any provisional display, write the
   * detailed explanation last, and offer the explicit Retry recovery for
   * the failed phrase when this failure is retryable.
   */
  function failWithRetry(error, phrase, detail) {
    clearResult();
    fail(detail);
    if (retryableFailure(error)) setRetry(phrase);
  }

  async function submit(phrase) {
    // Each submission gets its own identity and its own AbortController.
    // The new request is made current *before* the previous in-flight
    // lookup is aborted, so the abort's rejection is already guarded out
    // by the new identity.
    const id = ++activeId;
    const controller = new AbortController();
    const previous = activeController;
    activeController = controller;
    previous?.abort();

    // Clear the prior display on submission; the field keeps its current
    // value, including edits made while the request is pending.
    clearResult();
    setStatus("Looking up…");

    try {
      const lookupOptions = {
        signal: controller.signal,
        onEvent: (name, data) => {
          // Guard every event update by the active identity: a superseded
          // response cannot repaint the current result.
          if (id !== activeId) return;
          switch (name) {
            case "accepted":
              setStatus("Looking up…");
              break;
            case "preview":
              setStatus("Provisional result — waiting for the completed card.");
              showPreview(data);
              break;
            // `complete` and `lookup_error` are settled from the promise
            // below (the resolved value and the typed rejection), and
            // unknown event names are ignored (forward compatibility).
            default:
              break;
          }
        },
      };
      if (fetchImpl !== undefined) lookupOptions.fetchImpl = fetchImpl;
      // Per-submission context (#398): the transport, device token and
      // live account credential are read fresh for each lookup.
      Object.assign(lookupOptions, lookupContext());
      const result = await lookupImpl(phrase, lookupOptions);

      // Guard the settlement by the active identity: the resolution of a
      // superseded lookup cannot repaint the current result. The completed
      // card is rendered from this resolved promise, not from the event.
      if (id !== activeId) return;
      onSettled(phrase, "completed");
      showCard(result?.card);
      setStatus(result?.servedFrom === "stored" ? "Lookup complete (stored card)." : "Lookup complete.");
    } catch (error) {
      // Guard every error update by the active identity too: the abort of a
      // superseded lookup rejects, and its rejection must not touch the UI
      // the newer submission owns.
      if (id !== activeId) return;
      if (error instanceof AbortLookupError) {
        setStatus("Lookup cancelled.");
        return;
      }
      if (error instanceof StreamLookupError) {
        // The terminal `lookup_error` event is this typed rejection: its
        // message is presented verbatim (with its code) in the status
        // region, the provisional display is cleared, and a retryable
        // envelope offers the Retry button.
        onSettled(phrase, localOutcome(error.code));
        failWithRetry(error, phrase, formatStreamError(error));
        return;
      }
      if (error instanceof HttpLookupError && REDIRECT_STATUSES.has(error.status)) {
        // A 307/308 the client refused to replay, seen at the caller: native
        // fetch reports it as an opaqueredirect response with status 0, or as
        // the redirect status itself. Both mean the same thing, and the POST
        // was not replayed either way. The redirect guidance is kept as-is
        // from T-015; a redirect carries no retry envelope, so no Retry.
        onSettled(phrase, localOutcome(error.code));
        clearResult();
        fail(redirectMessage(error.status));
        return;
      }
      if (error instanceof HttpLookupError) {
        // A typed HTTP failure: the envelope's message is presented in the
        // status region, and a retryable envelope offers the Retry button.
        onSettled(phrase, localOutcome(error.code));
        failWithRetry(error, phrase, formatStreamError(error));
        return;
      }
      if (
        error instanceof InterruptedLookupError ||
        error instanceof TransportLookupError ||
        error instanceof TimeoutLookupError
      ) {
        // eof / transport / timeout: the stream never delivered a terminal
        // event; the failure is always explicitly recoverable.
        onSettled(phrase, "no_response");
        failWithRetry(error, phrase, error.message);
        return;
      }
      onSettled(phrase, "no_response");
      clearResult();
      fail(error instanceof Error && error.message !== "" ? error.message : "The lookup failed.");
    }
  }

  return { submit };
}

/**
 * True when a typed failure offers the explicit Retry recovery: a typed
 * HTTP or stream error whose envelope says retryable === true, plus eof,
 * transport and timeout failures, which are always recoverable.
 */
function retryableFailure(error) {
  return (
    ((error instanceof StreamLookupError || error instanceof HttpLookupError) &&
      error.retryable === true) ||
    error instanceof InterruptedLookupError ||
    error instanceof TransportLookupError ||
    error instanceof TimeoutLookupError
  );
}

/**
 * The HTTP statuses that mean "the backend redirected and the client did not
 * replay the POST": 307 and 308 as the response status, and 0 for the
 * opaqueredirect response a native fetch reports instead of either.
 */
const REDIRECT_STATUSES = new Set([0, 307, 308]);

/** The redirect explanation shown to the user for those statuses. */
function redirectMessage(status) {
  const seen = status === 0 ? "HTTP 307 or 308" : `HTTP ${status}`;
  return (
    `The backend answered the lookup with a redirect (${seen}). The browser ` +
    "did not resend the request — check that the backend (PHRASEMATCH_BASE_URL) " +
    "is running and not redirecting the lookup route."
  );
}

/** Present a terminal error payload ({code, message, retryable}). */
function formatStreamError(data) {
  const message =
    typeof data?.message === "string" && data.message !== "" ? data.message : "The lookup failed.";
  const code = typeof data?.code === "string" ? data.code : "lookup_error";
  const retry = data?.retryable === true ? " This can be retried." : "";
  return `${message} (${code}.${retry})`;
}

// --- Sign in with Google (#314) ------------------------------------------------

/**
 * The default Google ID token source: Google Identity Services' prompt flow
 * for one nonce. The GIS script on the page provides `google.accounts.id`;
 * tests inject a fake token function instead.
 */
function defaultTokenFn(clientId, nonce) {
  const gis = globalThis.google?.accounts?.id;
  if (gis == null || typeof gis.initialize !== "function") {
    return Promise.reject(new Error("Google Identity Services is unavailable."));
  }
  return new Promise((resolve, reject) => {
    gis.initialize({
      client_id: clientId,
      nonce,
      callback: (response) => {
        const credential = response?.credential;
        if (typeof credential === "string" && credential !== "") resolve(credential);
        else reject(new Error("Google did not return an ID token."));
      },
    });
    // The prompt moment listener settles the promise when the notification
    // is not displayed, skipped or dismissed: for those moments the
    // credential callback may never run, and without this settlement the
    // sign-in would hang on "Signing in…".
    gis.prompt((notification) => {
      if (
        notification != null &&
        (notification.isNotDisplayed?.() === true ||
          notification.isSkippedMoment?.() === true ||
          notification.isDismissedMoment?.() === true)
      ) {
        reject(new Error("the Google sign-in prompt was not displayed, skipped or dismissed."));
      }
    });
  });
}

/**
 * The Sign in control (#314). An empty client id means sign-in is not
 * configured: the button is disabled and no click runs anything. With a
 * configured client id the button is enabled, a stored *account* session is
 * announced as signed in, and each click runs the sign-in flow through the
 * companion proxy's session routes:
 *
 * 1. the tab's stored credential (web/session.mjs), or a fresh anonymous
 *    session from POST /api/v1/sessions/anonymous when it holds none;
 * 2. one sign-in nonce, POST /api/v1/sessions/google/nonce — a 401 there
 *    means the stored credential no longer resolves, so a fresh anonymous
 *    session is issued and the nonce is minted once more;
 * 3. the Google ID token for that nonce from the token function;
 * 4. the exchange, POST /api/v1/sessions/google, whose 201 credential
 *    replaces the stored session — with an `account: true` marker — and
 *    answers "Signed in." A 409 is the pending-deletion restore offer: the
 *    status region reports it and this control confirms nothing on its own
 *    (the restore route is proxied for the confirmation the user gives).
 *
 * A stored session is announced as "Signed in." only when it is usable and
 * carries that account marker: an anonymous credential saved before a
 * cancelled or failed Google exchange never completed the sign-in, so a tab
 * holding one is not signed in.
 *
 * @param {object} options
 * @param {{disabled: boolean, addEventListener: Function}} options.button
 *   The Sign in button.
 * @param {{textContent: string}|null} [options.statusRegion] The account
 *   status region; every message the control writes goes here.
 * @param {string} options.clientId The Google web client id; empty disables.
 * @param {typeof fetch} [options.fetchImpl] Injected fetch (tests).
 * @param {(clientId: string, nonce: string) => Promise<string>} [options.tokenFn]
 *   The Google ID token source (tests inject a fake).
 * @param {ReturnType<typeof createSessionStore>} [options.store] The
 *   session store (tests inject one over a storage double).
 * @param {() => string} [options.deviceToken] The 64-hex device token,
 *   read fresh for the exchange (#398). A non-empty value is sent as
 *   `x-device-token` on the Google exchange only — the one session route
 *   besides restore that the backend may read it on.
 * @returns {{signIn: () => Promise<void>}}
 */
export function createSignInController({
  button,
  statusRegion = null,
  clientId,
  fetchImpl = (url, init) => fetch(url, init),
  tokenFn,
  store = createSessionStore(resolvePageStorage()),
  deviceToken = () => "",
  onSignedIn = () => {},
} = {}) {
  const setStatus = (text) => {
    if (statusRegion !== null) statusRegion.textContent = text;
  };
  const resolveToken = tokenFn ?? ((id, nonce) => defaultTokenFn(id, nonce));

  const isUsable = (session) =>
    session !== null && session !== undefined && !isExpired(session) && typeof session.credential === "string";

  // Empty client id: not configured, so the control stays disabled and no
  // click can start a session flow.
  if (typeof clientId !== "string" || clientId.trim() === "") {
    button.disabled = true;
    return { signIn: () => Promise.resolve() };
  }
  button.disabled = false;

  async function createAnonymousSession() {
    const res = await fetchImpl(SESSION_ANONYMOUS_ROUTE, { method: "POST" });
    if (!res.ok) {
      throw new Error(`the anonymous session request failed (HTTP ${res.status}).`);
    }
    const issued = await res.json();
    store.save(issued);
    return issued;
  }

  async function currentSession() {
    const stored = store.get();
    if (isUsable(stored)) return stored;
    store.clear();
    return createAnonymousSession();
  }

  let signingIn = false;

  async function signIn() {
    // In-flight guard: clicks while a sign-in flow is running are ignored,
    // so repeated clicks never start overlapping anonymous/nonce/exchange
    // sequences.
    if (signingIn) return;
    signingIn = true;
    setStatus("Signing in…");
    try {
      let session = await currentSession();
      let bearer = { authorization: `Bearer ${session.credential}` };
      let nonceRes = await fetchImpl(SESSION_GOOGLE_NONCE_ROUTE, { method: "POST", headers: bearer });
      if (nonceRes.status === 401) {
        // The stored credential no longer resolves: issue a fresh anonymous
        // session and mint the nonce once more.
        session = await createAnonymousSession();
        bearer = { authorization: `Bearer ${session.credential}` };
        nonceRes = await fetchImpl(SESSION_GOOGLE_NONCE_ROUTE, { method: "POST", headers: bearer });
      }
      if (!nonceRes.ok) {
        throw new Error(`the sign-in nonce request failed (HTTP ${nonceRes.status}).`);
      }
      const { nonce } = await nonceRes.json();
      const idToken = await resolveToken(clientId, nonce);
      // The device token rides the exchange only (#398 decision 10); an
      // unreadable token sends the exchange without the header.
      let tokenHeader = {};
      try {
        const token = typeof deviceToken === "function" ? deviceToken() : deviceToken;
        if (typeof token === "string" && token !== "") tokenHeader = { "x-device-token": token };
      } catch {
        tokenHeader = {};
      }
      const exchangeRes = await fetchImpl(SESSION_GOOGLE_ROUTE, {
        method: "POST",
        headers: { "content-type": "application/json", ...bearer, ...tokenHeader },
        body: JSON.stringify({ idToken }),
      });
      if (exchangeRes.status === 409) {
        // The pending-deletion restore offer. Reporting it is this control's
        // whole job; the confirmation is the user's, on the restore route.
        setStatus("This account is scheduled for deletion; sign-in was not completed.");
        return;
      }
      if (!exchangeRes.ok) {
        throw new Error(`the Google sign-in exchange failed (HTTP ${exchangeRes.status}).`);
      }
      const issued = await exchangeRes.json();
      // The account marker is persisted with the exchange's 201 credential
      // only; the anonymous body saved before it carries no marker, so a
      // cancelled or failed exchange never leaves the tab announced as
      // signed in.
      store.save({ ...issued, account: true });
      onSignedIn();
      setStatus("Signed in.");
    } catch (error) {
      const detail =
        error instanceof Error && error.message !== "" ? error.message : "the sign-in failed.";
      setStatus(`Sign-in failed: ${detail}`);
    } finally {
      signingIn = false;
    }
  }

  button.addEventListener("click", () => {
    void signIn();
  });

  // A tab that already holds a usable *account* session is signed in. An
  // anonymous credential — saved before a cancelled or failed Google
  // exchange — does not announce: the writer never completed the exchange.
  const stored = store.get();
  if (isUsable(stored) && stored.account === true) setStatus("Signed in.");

  return { signIn };
}

/** The clipboard write used when no `writeText` is injected. */
function defaultWriteText(phrase) {
  const clipboard = globalThis.navigator?.clipboard;
  if (clipboard == null || typeof clipboard.writeText !== "function") {
    return Promise.reject(new Error("The clipboard API is unavailable."));
  }
  return clipboard.writeText(phrase);
}

/**
 * The page's storage (#398): localStorage when it is reachable, else null
 * so the session store and device token keep their in-memory fallbacks.
 * Merely reading a storage property can throw where storage is disabled,
 * so the access is guarded.
 */
function resolvePageStorage() {
  try {
    const local = globalThis.localStorage;
    if (local != null && typeof local.getItem === "function") return local;
  } catch {
    // localStorage is unreachable; use the in-memory fallbacks.
  }
  return null;
}

/**
 * Wire the page elements of web/index.html: the phrase form (Enter in the
 * field and the Look up button both run one submit handler), the example
 * buttons, the Retry recovery and the Copy controls of the completed card.
 * Exported so tests can bind an injected document; browser startup binds
 * the live document once.
 *
 * @param {Document} doc The document holding the page elements.
 * @param {object} [options]
 * @param {typeof lookup} [options.lookupImpl] Injected lookup, for tests;
 *   the page itself uses the real one.
 * @param {typeof fetch} [options.fetchImpl] Injected fetch, forwarded to
 *   the lookup implementation and the sign-in flow (tests).
 * @param {(phrase: string) => Promise<void>} [options.writeText] Clipboard
 *   write; defaults to calling the browser clipboard on activation.
 * @param {(clientId: string, nonce: string) => Promise<string>} [options.tokenFn]
 *   The Google ID token source for the sign-in control (tests inject a
 *   fake; the page defaults to Google Identity Services).
 * @param {object} [options.storage] The Web Storage holding the session
 *   and the device token (#398); defaults to the page's localStorage, or
 *   to in-memory storage when localStorage is unreachable.
 * @returns {void}
 */
export function bindLookupPage(doc, { lookupImpl = lookup, fetchImpl, writeText, tokenFn, storage } = {}) {
  const form = doc.getElementById("lookup-form");
  const input = doc.getElementById("phrase");
  const status = doc.getElementById("status");
  const result = doc.getElementById("result");
  if (form === null || input === null || status === null || result === null) return;

  const retryButton = doc.getElementById("retry");
  const copyStatus = doc.getElementById("copy-status");
  // Captured before the lookup session is built: a 401 job submit clears
  // the account status region through this element (#398).
  const accountStatusEl = doc.getElementById("account-status");

  // One storage for both the session store and the device token (#398), and
  // one session store shared by lookups and sign-in, so a credential
  // cleared by a rejected job submit is the same one the sign-in control
  // reads. localStorage survives reloads, which a saved lookup needs; when
  // it is unreachable the stores keep their in-memory fallbacks.
  const pageStorage = storage ?? resolvePageStorage();
  const sessionStore = createSessionStore(pageStorage);
  const deviceToken = getDeviceToken(pageStorage);

  // --- History (feature 3) ----------------------------------------------------
  // Optional elements: page doubles without them bind the rest of the page.
  const historyStatusEl = doc.getElementById("history-status");
  const historyListEl = doc.getElementById("history-list");
  const historyMoreEl = doc.getElementById("history-more");
  const historyHasElements = historyStatusEl !== null && historyListEl !== null && historyMoreEl !== null;
  const historyStore = createHistory(pageStorage);
  const historyFetchImpl = fetchImpl ?? ((url, init) => fetch(url, init));
  let historyGeneration = 0;
  let historyNextBefore = null;
  let historyLoadingMore = false;

  function clearHistoryList() {
    if (historyListEl === null) return;
    while (historyListEl.firstChild !== null) historyListEl.removeChild(historyListEl.firstChild);
  }

  function historyRowTime(lookedUpAt) {
    const date = new Date(lookedUpAt);
    return Number.isNaN(date.getTime()) ? String(lookedUpAt) : date.toLocaleString();
  }

  function appendHistoryRow(entry) {
    if (historyListEl === null) return;
    const item = doc.createElement("li");
    item.dataset.outcome = entry.outcome;
    const button = doc.createElement("button");
    button.type = "button";
    button.textContent = entry.phrase;
    button.addEventListener("click", () => {
      input.value = entry.phrase;
      if (entry.outcome === "completed") {
        runSubmit();
      } else {
        syncRetry();
        input.focus();
      }
    });
    const time = doc.createElement("span");
    time.textContent = historyRowTime(entry.lookedUpAt);
    item.appendChild(button);
    item.appendChild(time);
    if (entry.outcome !== "completed") {
      item.appendChild(doc.createTextNode(` · Failed: ${entry.outcome}`));
    }
    historyListEl.appendChild(item);
  }

  function renderLocalHistory() {
    if (!historyHasElements) return;
    clearHistoryList();
    const entries = historyStore.list();
    for (const entry of entries) appendHistoryRow(entry);
    historyNextBefore = null;
    historyMoreEl.hidden = true;
    historyStatusEl.textContent = entries.length === 0 ? "No lookups yet." : "";
  }

  function historyCredential() {
    try {
      return accountCredential(sessionStore);
    } catch {
      return null;
    }
  }

  function handleHistoryUnauthorized(sentCredential) {
    if (sessionStore.get()?.credential === sentCredential) {
      sessionStore.clear();
      if (accountStatusEl !== null) accountStatusEl.textContent = "";
    }
    renderLocalHistory();
  }

  async function renderHistory() {
    if (!historyHasElements) return;
    const generation = ++historyGeneration;
    const credential = historyCredential();
    if (credential === null) {
      renderLocalHistory();
      return;
    }
    let page;
    try {
      page = await fetchHistoryPage({ fetchImpl: historyFetchImpl, credential });
    } catch (error) {
      if (generation !== historyGeneration) return;
      if (error?.status === 401) {
        handleHistoryUnauthorized(credential);
        return;
      }
      clearHistoryList();
      historyNextBefore = null;
      historyMoreEl.hidden = true;
      historyStatusEl.textContent = "History could not be loaded.";
      return;
    }
    if (generation !== historyGeneration) return;
    clearHistoryList();
    for (const entry of page.items) appendHistoryRow(entry);
    historyNextBefore = page.nextBefore;
    historyMoreEl.hidden = page.nextBefore === null || page.nextBefore === undefined;
    historyStatusEl.textContent = page.items.length === 0 ? "No lookups yet." : "";
  }

  async function loadMoreHistory() {
    if (!historyHasElements || historyNextBefore === null || historyLoadingMore) return;
    const generation = historyGeneration;
    const credential = historyCredential();
    if (credential === null) {
      renderHistory();
      return;
    }
    const before = historyNextBefore;
    // In-flight guard: two quick clicks both read the same cursor, so a
    // page still being fetched is never fetched (and appended) twice. The
    // flag clears when the fetch settles, so a later click pages on.
    historyLoadingMore = true;
    let page;
    try {
      page = await fetchHistoryPage({ fetchImpl: historyFetchImpl, credential, before });
    } catch (error) {
      if (generation !== historyGeneration) return;
      if (error?.status === 401) {
        handleHistoryUnauthorized(credential);
        return;
      }
      historyMoreEl.hidden = true;
      historyStatusEl.textContent = "History could not be loaded.";
      return;
    } finally {
      historyLoadingMore = false;
    }
    if (generation !== historyGeneration) return;
    for (const entry of page.items) appendHistoryRow(entry);
    historyNextBefore = page.nextBefore;
    historyMoreEl.hidden = page.nextBefore === null || page.nextBefore === undefined;
  }

  // --- Retry state -----------------------------------------------------------
  // Retry is offered for the failed phrase and shown only while the field
  // still holds exactly that phrase. Every submission clears it, and anything
  // that moves the field off the failed phrase clears it too — typing *and*
  // example selection, because assigning input.value fires no input event.
  // A failure whose phrase the writer has already left behind is never stored
  // at all, so Retry can never submit a phrase the field does not display.
  let retryPhrase = null;

  /** Drop a Retry whose phrase is no longer the field's value. */
  function syncRetry() {
    if (retryPhrase !== null && input.value !== retryPhrase) retryPhrase = null;
    if (retryButton !== null) retryButton.hidden = retryPhrase === null;
  }

  const setRetry = (phrase) => {
    retryPhrase = phrase;
    syncRetry();
  };

  // --- Copy feedback ---------------------------------------------------------
  // A mounted polite live region carries copy feedback. Late clipboard
  // feedback is ignored once the card it was copied from has been replaced,
  // so a slow clipboard write cannot announce over a newer card. Focus is
  // never moved by a copy: the activated button keeps it.
  let displayGeneration = 0;
  const writeClipboard = writeText ?? defaultWriteText;

  function handleCopy(phrase) {
    const generation = displayGeneration;
    let feedback;
    try {
      feedback = Promise.resolve(writeClipboard(phrase));
    } catch (cause) {
      feedback = Promise.reject(cause);
    }
    feedback.then(
      () => {
        if (generation === displayGeneration && copyStatus !== null) {
          copyStatus.textContent = "Copied to clipboard.";
        }
      },
      () => {
        if (generation === displayGeneration && copyStatus !== null) {
          copyStatus.textContent = "Could not copy to clipboard.";
        }
      }
    );
  }

  const session = createSession({
    lookupImpl,
    fetchImpl,
    onSettled: (phrase, outcome) => {
      historyStore.add(phrase, new Date().toISOString(), outcome);
      renderHistory();
    },
    setRetry,
    // Signed-in lookups (#398): the page submits jobs with the device
    // token, and with the stored account credential when one is live at
    // submit time. A 401 reports the rejected credential back, and the
    // stored session is cleared only when it is still the one sent.
    lookupContext: () => {
      // Read the credential as a value for the lookup client (#398): a
      // failed read submits anonymously rather than failing the lookup.
      let credential = null;
      try {
        credential = accountCredential(sessionStore);
      } catch {
        credential = null;
      }
      return {
        transport: "jobs",
        deviceToken,
        accountCredential: credential,
        onAccountRejected: (sent) => {
          if (sessionStore.get()?.credential === sent) {
            sessionStore.clear();
            if (accountStatusEl !== null) accountStatusEl.textContent = "";
          }
          renderHistory();
        },
      };
    },
    setStatus: (text) => {
      status.textContent = text;
    },
    showPreview: (preview) => {
      result.dataset.state = "provisional";
      renderPreview(result, preview);
    },
    showCard: (card) => {
      displayGeneration += 1;
      delete result.dataset.state;
      renderCard(result, card, { onCopy: handleCopy });
    },
    clearResult: () => {
      displayGeneration += 1;
      delete result.dataset.state;
      while (result.firstChild !== null) result.removeChild(result.firstChild);
      // Copy feedback belongs to the card it was copied from: once that card
      // is gone the announcement goes with it, so it cannot appear to belong
      // to the next display. The generation guard above still drops the
      // clipboard writes that are still pending.
      if (copyStatus !== null) copyStatus.textContent = "";
    },
  });

  // --- One submission path ----------------------------------------------------
  // The form's submit event and Enter in the field both run this. The
  // original input string is passed for every nonblank submission; the
  // field stays editable during the lookup and keeps its current value.
  function runSubmit() {
    const phrase = input.value;
    if (phrase.trim() === "") {
      status.textContent = "Enter a Russian phrase first.";
      return;
    }
    setRetry(null);
    session.submit(phrase);
  }

  form.addEventListener("submit", (event) => {
    event.preventDefault();
    runSubmit();
  });

  // Enter in the field routes through the same handler; preventing the
  // default keeps the browser's implicit submission from running it twice.
  // Only a genuine submission keypress runs: an Enter that confirms an IME
  // composition belongs to the composition, and auto-repeat keydowns from a
  // held-down Enter must not stack lookups and abort the running one — the
  // first keydown of the hold submits, the repeats do nothing.
  input.addEventListener("keydown", (event) => {
    if (event.key !== "Enter") return;
    if (event.isComposing === true) return;
    event.preventDefault();
    if (event.repeat === true) return;
    runSubmit();
  });

  // Editing the field away from the failed phrase hides its stale Retry.
  input.addEventListener("input", syncRetry);

  // --- Retry recovery ----------------------------------------------------------
  if (retryButton !== null) {
    retryButton.addEventListener("click", () => {
      // Recheck the match before submitting: only a Retry whose phrase still
      // matches the field retries, and it goes through the one submission
      // path, so the focus moves to the field the phrase is looked up from.
      if (retryPhrase === null || input.value !== retryPhrase) {
        syncRetry();
        return;
      }
      input.focus();
      runSubmit();
    });
  }

  // --- Sign in with Google (#314) -------------------------------------------------
  // The account controls are optional: a page without them (the test doubles
  // that carry only the lookup elements) binds nothing here. The client id
  // is the page's own #google-client-id meta tag; empty means not
  // configured, and the control disables itself.
  const signInButton = doc.getElementById("sign-in");
  if (signInButton !== null) {
    const clientIdElement = doc.getElementById("google-client-id");
    const googleClientId =
      clientIdElement !== null && typeof clientIdElement.content === "string"
        ? clientIdElement.content.trim()
        : "";
    createSignInController({
      button: signInButton,
      statusRegion: accountStatusEl,
      clientId: googleClientId,
      fetchImpl: fetchImpl ?? ((url, init) => fetch(url, init)),
      tokenFn,
      store: sessionStore,
      deviceToken: () => deviceToken,
      onSignedIn: () => {
        renderHistory();
      },
    });
  }

  // --- Example phrases -----------------------------------------------------------
  // Each example button fills the field with its exact seed phrase (its own
  // visible label) and focuses the field. No lookup is made.
  for (const id of ["example-tighten-screws", "example-dirty-laundry"]) {
    const button = doc.getElementById(id);
    if (button === null) continue;
    button.addEventListener("click", () => {
      input.value = button.textContent;
      // Assigning value fires no input event, so the stale Retry is cleared
      // here: the example phrase is not the phrase Retry would submit.
      syncRetry();
      input.focus();
    });
  }

  if (historyMoreEl !== null) {
    historyMoreEl.addEventListener("click", () => {
      void loadMoreHistory();
    });
  }

  renderHistory();
}

/**
 * Wire the page elements of web/index.html. Kept as the T-015 entry point
 * (web/server.test.mjs drives it against a DOM double that carries only the
 * original four elements); the full T-022 wiring lives in bindLookupPage.
 */
export function startFromDocument(doc, { lookupImpl } = {}) {
  bindLookupPage(doc, { lookupImpl });
}

// Import-safe in Node: only wire the page when a document with the page's
// elements exists. Browser startup binds the live document once, here.
if (globalThis.document != null && typeof globalThis.document.getElementById === "function") {
  bindLookupPage(globalThis.document);
}