// The feature-3 story journey: "A writer's lookup history follows their
// account". Drives the real `bindLookupPage` over a minimal DOM double
// (copied from web/app.test.mjs) through a real companion proxy into a real
// backend, as three devices with separate storage. Run by
// HistoryFollowsAccountEndToEndTest:
//
//   node ../web/e2e/story-journey.mjs http://127.0.0.1:<backend port>
//
// Prints `step N ok` for each step and exits 0; on any mismatch prints the
// step, what was expected and what was seen, and exits 1.

import { bindLookupPage } from "../app.mjs";
import { startProxy } from "../server.mjs";

const backendUrl = process.argv[2];
if (typeof backendUrl !== "string" || backendUrl === "") {
  console.error("usage: node story-journey.mjs <backend origin>");
  process.exit(2);
}

const STEP_TIMEOUT_MS = 30_000;

// --- minimal DOM double (copied from web/app.test.mjs) --------------------------

class DomText {
  constructor(data) {
    this.nodeType = 3;
    this._data = String(data);
    this.parentNode = null;
  }
  get textContent() {
    return this._data;
  }
}

class DomElement {
  constructor(tagName, doc) {
    this.nodeType = 1;
    this.tagName = tagName.toUpperCase();
    this.ownerDocument = doc;
    this.childNodes = [];
    this.parentNode = null;
    this.dataset = {};
    this.lang = "";
    this.value = "";
    this.type = "";
    this.hidden = false;
    this.id = "";
    this.listeners = new Map();
  }
  get firstChild() {
    return this.childNodes[0] ?? null;
  }
  appendChild(node) {
    node.parentNode = this;
    this.childNodes.push(node);
    return node;
  }
  removeChild(node) {
    const index = this.childNodes.indexOf(node);
    if (index === -1) throw new Error("removeChild: node is not a child");
    this.childNodes.splice(index, 1);
    node.parentNode = null;
    return node;
  }
  get textContent() {
    return this.childNodes.map((child) => child.textContent).join("");
  }
  set textContent(value) {
    this.childNodes = [];
    if (value !== "") this.appendChild(new DomText(value));
  }
  addEventListener(type, handler) {
    const handlers = this.listeners.get(type) ?? [];
    handlers.push(handler);
    this.listeners.set(type, handlers);
  }
  dispatch(type, extra = {}) {
    const event = {
      type,
      defaultPrevented: false,
      preventDefault: () => {
        event.defaultPrevented = true;
      },
      ...extra,
    };
    for (const handler of this.listeners.get(type) ?? []) handler(event);
    return event;
  }
  focus() {
    this.ownerDocument.activeElement = this;
  }
}

function makePage() {
  const elements = new Map();
  const doc = {
    activeElement: null,
    createElement: (tagName) => new DomElement(tagName, doc),
    createTextNode: (data) => new DomText(data),
    getElementById: (id) => elements.get(id) ?? null,
  };
  const add = (id, tagName, props = {}) => {
    const el = new DomElement(tagName, doc);
    el.id = id;
    Object.assign(el, props);
    elements.set(id, el);
    return el;
  };
  return {
    doc,
    elements,
    form: add("lookup-form", "form"),
    input: add("phrase", "input", { lang: "ru" }),
    status: add("status", "p"),
    result: add("result", "div"),
    retry: add("retry", "button", { hidden: true }),
    copyStatus: add("copy-status", "p"),
  };
}

function addAccountControls(page, { clientId = "story-client" } = {}) {
  const button = new DomElement("button", page.doc);
  button.id = "sign-in";
  button.disabled = true;
  const status = new DomElement("p", page.doc);
  status.id = "account-status";
  const meta = new DomElement("meta", page.doc);
  meta.id = "google-client-id";
  meta.content = clientId;
  page.elements.set("sign-in", button);
  page.elements.set("account-status", status);
  page.elements.set("google-client-id", meta);
  page.signIn = button;
  page.accountStatus = status;
  page.clientIdMeta = meta;
  return page;
}

function addHistoryControls(page) {
  const status = new DomElement("p", page.doc);
  status.id = "history-status";
  const list = new DomElement("ol", page.doc);
  list.id = "history-list";
  const more = new DomElement("button", page.doc);
  more.id = "history-more";
  more.hidden = true;
  more.textContent = "Load more";
  page.elements.set("history-status", status);
  page.elements.set("history-list", list);
  page.elements.set("history-more", more);
  page.historyStatus = status;
  page.historyList = list;
  page.historyMore = more;
  return page;
}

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

function* walk(node) {
  yield node;
  for (const child of node.childNodes ?? []) yield* walk(child);
}

const elementsWithTag = (root, tagName) =>
  [...walk(root)].filter((node) => node.nodeType === 1 && node.tagName === tagName);

// --- helpers ---------------------------------------------------------------------

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

class StepFailure extends Error {
  constructor(step, expected, actual) {
    super(`step ${step} failed\nexpected: ${expected}\nactual:   ${actual}`);
    this.step = step;
    this.expected = expected;
    this.actual = actual;
  }
}

let currentStep = 0;

async function waitFor(predicate, expected) {
  const deadline = Date.now() + STEP_TIMEOUT_MS;
  for (;;) {
    if (predicate()) return;
    if (Date.now() >= deadline) {
      throw new StepFailure(currentStep, expected, describeCurrent());
    }
    await delay(25);
  }
}

function assert(condition, expected, actual) {
  if (!condition) throw new StepFailure(currentStep, expected, actual);
}

function submitOnPage(page, phrase) {
  page.input.value = phrase;
  page.form.dispatch("submit");
}

const historyRows = (page) => elementsWithTag(page.historyList, "LI");

/** One comparable description of a row: phrase, outcome, failure note. */
const rowSummary = (row) => ({
  outcome: row.dataset.outcome ?? null,
  text: row.textContent,
});

function describeCurrent() {
  if (currentDevice === null) return "no device bound";
  const { page, requests } = currentDevice;
  return JSON.stringify({
    status: page.status.textContent,
    accountStatus: page.accountStatus?.textContent ?? null,
    historyStatus: page.historyStatus?.textContent ?? null,
    rows: historyRows(page).map(rowSummary),
    historyRequests: requests.filter((r) => r.url.startsWith("/api/v1/history")).map((r) => r.url),
  });
}

let currentDevice = null;

/**
 * One device: a fresh page and fresh storage, bound against the proxy with a
 * recording fetchImpl and a token function that answers with the story
 * verifier's `story:<subject>:<nonce>` form.
 */
function makeDevice(proxyOrigin, subject) {
  const page = addHistoryControls(addAccountControls(makePage()));
  const requests = [];
  const fetchImpl = (url, init) => {
    requests.push({ url, method: init?.method ?? "GET" });
    return fetch(proxyOrigin + url, init);
  };
  const tokenFn = async (_clientId, nonce) => `story:${subject}:${nonce}`;
  bindLookupPage(page.doc, { fetchImpl, tokenFn, storage: memoryStorage() });
  const device = { page, requests, subject };
  currentDevice = device;
  return device;
}

const historyRequestCount = (device) =>
  device.requests.filter((r) => r.url.startsWith("/api/v1/history")).length;

function assertRows(page, expected) {
  const rows = historyRows(page);
  assert(
    rows.length === expected.length,
    `${expected.length} history rows: ${JSON.stringify(expected.map((e) => e.phrase))}`,
    `${rows.length} rows: ${JSON.stringify(rows.map(rowSummary))}`,
  );
  expected.forEach((want, index) => {
    const row = rows[index];
    assert(
      row.dataset.outcome === want.outcome,
      `row ${index} outcome ${want.outcome}`,
      `row ${index} outcome ${row.dataset.outcome ?? "(none)"}: ${row.textContent}`,
    );
    assert(
      row.textContent.includes(want.phrase),
      `row ${index} shows ${want.phrase}`,
      `row ${index}: ${row.textContent}`,
    );
    if (want.outcome !== "completed") {
      assert(
        row.textContent.includes(`Failed: ${want.outcome}`),
        `row ${index} shows Failed: ${want.outcome}`,
        `row ${index}: ${row.textContent}`,
      );
    } else {
      assert(
        !row.textContent.includes("Failed:"),
        `row ${index} shows no failure note`,
        `row ${index}: ${row.textContent}`,
      );
    }
  });
}

async function signIn(device) {
  device.page.signIn.dispatch("click");
  await waitFor(
    () => device.page.accountStatus.textContent === "Signed in.",
    "account status 'Signed in.'",
  );
}

async function run() {
  const proxy = await startProxy({ backendUrl, port: 0 });
  try {
    const proxyOrigin = `http://127.0.0.1:${proxy.port}`;

    // Step 1: device A binds, empty and signed out — no history request.
    currentStep = 1;
    const deviceA = makeDevice(proxyOrigin, "writer-1");
    await waitFor(
      () => deviceA.page.historyStatus.textContent === "No lookups yet.",
      "history status 'No lookups yet.'",
    );
    assert(historyRows(deviceA.page).length === 0, "an empty history list", describeCurrent());
    assert(
      historyRequestCount(deviceA) === 0,
      "zero history requests while signed out",
      `${historyRequestCount(deviceA)} history requests`,
    );
    console.log("step 1 ok");

    // Step 2: a generated lookup completes.
    currentStep = 2;
    submitOnPage(deviceA.page, "делать из мухи слона");
    await waitFor(
      () => deviceA.page.status.textContent === "Lookup complete.",
      "status 'Lookup complete.'",
    );
    console.log("step 2 ok");

    // Step 3: an unsupported phrase fails with its code in the status.
    currentStep = 3;
    submitOnPage(deviceA.page, "небывалая фраза");
    await waitFor(
      () => deviceA.page.status.textContent.includes("unsupported_phrase"),
      "status containing 'unsupported_phrase'",
    );
    console.log("step 3 ok");

    // Step 4: both rows, newest first, still with zero history requests.
    currentStep = 4;
    await waitFor(
      () => historyRows(deviceA.page).length === 2,
      "two local history rows",
    );
    assertRows(deviceA.page, [
      { phrase: "небывалая фраза", outcome: "unsupported_phrase" },
      { phrase: "делать из мухи слона", outcome: "completed" },
    ]);
    assert(
      historyRequestCount(deviceA) === 0,
      "zero history requests while signed out",
      `${historyRequestCount(deviceA)} history requests`,
    );
    console.log("step 4 ok");

    // Step 5: device A signs in as writer-1; the account's history shows the
    // same two rows and outcomes, fetched from the server.
    currentStep = 5;
    const historyBeforeSignIn = historyRequestCount(deviceA);
    await signIn(deviceA);
    await waitFor(
      () => historyRows(deviceA.page).length === 2,
      "two server history rows after sign-in",
    );
    assertRows(deviceA.page, [
      { phrase: "небывалая фраза", outcome: "unsupported_phrase" },
      { phrase: "делать из мухи слона", outcome: "completed" },
    ]);
    assert(
      historyRequestCount(deviceA) > historyBeforeSignIn,
      "history requested after sign-in",
      "no history request after sign-in",
    );
    console.log("step 5 ok");

    // Step 6: a stored seed lookup joins the account's list on top.
    currentStep = 6;
    submitOnPage(deviceA.page, "Закручивание гаек");
    await waitFor(
      () => deviceA.page.status.textContent === "Lookup complete (stored card).",
      "status 'Lookup complete (stored card).'",
    );
    await waitFor(
      () => historyRows(deviceA.page).length === 3,
      "three server history rows",
    );
    assertRows(deviceA.page, [
      { phrase: "Закручивание гаек", outcome: "completed" },
      { phrase: "небывалая фраза", outcome: "unsupported_phrase" },
      { phrase: "делать из мухи слона", outcome: "completed" },
    ]);
    console.log("step 6 ok");

    // Step 7: device B, fresh storage, signs in as writer-1 and sees the
    // same three rows from the account.
    currentStep = 7;
    const deviceB = makeDevice(proxyOrigin, "writer-1");
    await waitFor(
      () => deviceB.page.historyStatus.textContent === "No lookups yet.",
      "device B history status 'No lookups yet.' before sign-in",
    );
    assert(historyRows(deviceB.page).length === 0, "device B starts empty", describeCurrent());
    assert(
      historyRequestCount(deviceB) === 0,
      "device B makes no history request while signed out",
      `${historyRequestCount(deviceB)} history requests`,
    );
    await signIn(deviceB);
    await waitFor(
      () => historyRows(deviceB.page).length === 3,
      "device B sees three server history rows",
    );
    assertRows(deviceB.page, [
      { phrase: "Закручивание гаек", outcome: "completed" },
      { phrase: "небывалая фраза", outcome: "unsupported_phrase" },
      { phrase: "делать из мухи слона", outcome: "completed" },
    ]);
    console.log("step 7 ok");

    // Step 8: device C signs in as a different writer and sees an empty list.
    currentStep = 8;
    const deviceC = makeDevice(proxyOrigin, "writer-2");
    await signIn(deviceC);
    await waitFor(
      () => deviceC.page.historyStatus.textContent === "No lookups yet.",
      "device C history status 'No lookups yet.'",
    );
    assert(historyRows(deviceC.page).length === 0, "device C sees an empty history", describeCurrent());
    console.log("step 8 ok");
  } finally {
    await proxy.close();
  }
}

try {
  await run();
} catch (error) {
  if (error instanceof StepFailure) {
    console.error(error.message);
  } else {
    console.error(error);
  }
  process.exit(1);
}
