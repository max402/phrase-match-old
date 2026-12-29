// Contract tests for the shared PhraseMatch wire contract (docs/plan/poc-plan.md §3–§4, §8).
//
// Runs offline with `npm --prefix contract test` on Node 24:
// - Ajv runs synchronously with both schemas registered by $id, so nothing is
//   resolved over the network; an unresolvable $ref fails compilation outright.
// - No database and no model API key are involved: only these files are read.
//
// Three rules are enforced here because they are the ones a lax reader gets wrong:
// - Timestamps are canonical UTC only: literal Z, no numeric offset, no lowercase t/z.
// - SSE fixtures are decoded with fatal UTF-8 validation, and a frame must carry
//   exactly one event: line plus exactly one data: line, then a blank line.
// - Normalization uses Unicode White_Space, not JavaScript \s, which misclassifies
//   U+FEFF (not whitespace) and U+0085 (NEL, whitespace). Invisible code points in
//   the expectations below are written as \uXXXX escapes so they are reviewable.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import AjvModule from "ajv/dist/2020.js";
import addFormatsModule from "ajv-formats";

import { CARD_ID, CONTENT_ID, EVENT_SCHEMAS, WIRE_SCHEMAS } from "../wire-schemas.mjs";

const Ajv2020 = AjvModule.default ?? AjvModule;
const addFormats = addFormatsModule.default ?? addFormatsModule;

const here = path.dirname(fileURLToPath(import.meta.url));
const contractDir = path.resolve(here, "..");

const readJson = (rel) => JSON.parse(readFileSync(path.join(contractDir, rel), "utf8"));
const readBytes = (rel) => readFileSync(path.join(contractDir, rel));

const contentSchema = readJson("card-content.schema.json");
const cardSchema = readJson("card.schema.json");

// Synchronous Ajv: no fetch, no $ref resolution over the network. Both schema
// documents are registered by their $id before any inline schema is compiled,
// so the relative $ref inside card.schema.json resolves to the registered copy.
const ajv = new Ajv2020({ strict: true });
addFormats(ajv);
ajv.addSchema(contentSchema);
ajv.addSchema(cardSchema);

// Ajv 8.20 removed getValidator(); getSchema(ref) returns the compiled
// validate function for a schema registered by $id.
const validateCardContent = ajv.getSchema(CONTENT_ID);
const validateCard = ajv.getSchema(CARD_ID);

// poc-plan §3: `updated_at` (UTC) and a UTC lookup time; §4: "IDs are UUID
// strings; times are RFC 3339 UTC". Canonical form only: uppercase T, a literal
// Z, and an optional fractional second of 1 to 9 digits. Nine is the ceiling by
// choice, not by RFC 3339: nine digits is nanosecond precision, the finest the
// JVM behind this API stores and emits exactly, so a fraction within the limit
// is accepted as written and a finer one is rejected here instead of being
// accepted and truncated into a different instant downstream. A whole second
// carries no fraction, and a lone dot is not one. A numeric offset is rejected
// even when it denotes UTC (+00:00 included) and lowercase t/z is rejected:
// RFC 3339 §5.6 lets a specification require uppercase T and Z, and fixing the
// form keeps times unambiguous and text-comparable. The format keyword adds
// calendar validity, which the pattern alone does not check. contract/wire-
// schemas.mjs carries the same rule for the history page's lookedUpAt, and the
// schema-document tests below pin the two to stay identical.
const UTC_DATE_TIME_PATTERN =
  "^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\\.[0-9]{1,9})?Z$";
const UTC_DATE_TIME_RE = new RegExp(UTC_DATE_TIME_PATTERN, "u");

// The wire event and one-shot payload schemas (accepted, preview, complete,
// lookup_error, the HTTP error envelope, the lookup request and the history
// page) and the event-name map are shared data in contract/wire-schemas.mjs:
// the same module web/generate-schemas.mjs imports for the browser client
// (T-003b). They are compiled here with Ajv exactly as an inline definition
// would be, so the fixtures below enforce the shared shapes.
const validateWire = Object.fromEntries(
  Object.entries(WIRE_SCHEMAS).map(([name, schema]) => [name, ajv.compile(schema)]),
);

const TERMINAL_EVENTS = new Set(["complete", "lookup_error"]);

const ajvSummary = (errors) =>
  (errors ?? [])
    .map(
      (error) =>
        `${error.instancePath || "/"} ${error.keyword}${
          error.params && Object.keys(error.params).length ? ` ${JSON.stringify(error.params)}` : ""
        }`,
    )
    .join("; ");

// ---------------------------------------------------------------------------
// SSE framing (§4): one "event:" line and one "data:" line, then a blank line.
// ": " lines are comments and must be ignorable anywhere; LF, CRLF and lone CR
// are all line terminators; one optional leading space after the colon is
// protocol, not content; unknown field names and unknown event names must not
// break a reader. Bytes are decoded with fatal UTF-8 validation, so a malformed
// sequence is a contract failure instead of a U+FFFD that slips into a payload.
// ---------------------------------------------------------------------------

const BOM_BYTES = Buffer.from([0xef, 0xbb, 0xbf]);
const NON_ASCII_RE = /[^\u0000-\u007f]/u;

const decodeUtf8Fatal = (bytes) => new TextDecoder("utf-8", { fatal: true }).decode(bytes);

/**
 * Splits one SSE stream into frames. `frames` holds every frame closed by a
 * blank line; `incomplete` is a frame left open by EOF (an interrupted lookup)
 * or null. Fields carry their counts so the contract check can require exactly
 * one event: and one data: line instead of silently keeping the last of several.
 */
function parseSse(text) {
  const lines = text.split(/\r\n|\r|\n/);
  if (lines.at(-1) === "") lines.pop(); // a terminator does not add an empty line

  const frames = [];
  let open = null;
  for (const line of lines) {
    if (line === "") {
      if (open) {
        open.terminated = true;
        frames.push(open);
        open = null;
      }
      continue; // a blank line with nothing pending dispatches no event
    }
    if (line.startsWith(":")) {
      if (open) open.commentLines += 1;
      continue; // an SSE comment is ignored anywhere and never opens a frame
    }
    const colon = line.indexOf(":");
    const field = colon === -1 ? line : line.slice(0, colon);
    let value = colon === -1 ? "" : line.slice(colon + 1);
    if (value.startsWith(" ")) value = value.slice(1); // one optional leading space
    open ??= { eventNames: [], dataLines: [], otherFieldNames: [], commentLines: 0, terminated: false };
    if (field === "event") open.eventNames.push(value);
    else if (field === "data") open.dataLines.push(value);
    else open.otherFieldNames.push(field === "" ? line : field);
  }

  const finish = (frame) => ({
    event: frame.eventNames.at(-1), // SSE takes the last event field of a frame
    eventNames: frame.eventNames,
    eventCount: frame.eventNames.length,
    dataLines: frame.dataLines,
    dataCount: frame.dataLines.length,
    data: frame.dataLines.join("\n"),
    otherFieldNames: frame.otherFieldNames,
    commentLines: frame.commentLines,
    terminated: frame.terminated,
  });
  return { lines, frames: frames.map(finish), incomplete: open ? finish(open) : null };
}

/** A data line must hold exactly one JSON object; insignificant spacing is fine. */
function analyzeDataPayload(text) {
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch (cause) {
    return { error: `data is not exactly one JSON document: ${cause.message}` };
  }
  if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
    const found = Array.isArray(parsed) ? "an array" : `a JSON ${typeof parsed}`;
    return { error: `data must be one JSON object, found ${found}` };
  }
  return { dataJson: parsed };
}

/**
 * Full contract check for one stream, starting from bytes. Returns the decoded
 * text, the parsed frames and every way the stream departs from the documented
 * contract: undecodable bytes, a byte-order mark, a frame that is not exactly
 * event: plus data: plus a blank line, payloads that are not one contract-shaped
 * JSON object, and event order or terminal-event mistakes.
 */
function analyzeStream(bytes, { expectedEvents } = {}) {
  let raw;
  try {
    raw = decodeUtf8Fatal(bytes);
  } catch (cause) {
    return {
      bytes,
      raw: undefined,
      frames: [],
      incomplete: null,
      violations: ["stream: bytes are not valid UTF-8, so nothing can be parsed"],
    };
  }

  const { frames, incomplete } = parseSse(raw);
  const withPayloads = frames.map((frame) =>
    frame.dataCount === 1
      ? { ...frame, ...analyzeDataPayload(frame.data) }
      : { ...frame, dataJson: undefined },
  );
  const violations = [];
  const push = (where, problem) => violations.push(`${where}: ${problem}`);

  if (bytes.subarray(0, BOM_BYTES.length).equals(BOM_BYTES)) {
    push("stream", "begins with a UTF-8 byte-order mark; canonical fixture bytes are BOM-free");
  }
  if (incomplete) {
    push(
      `frame at EOF (event: ${incomplete.event ?? "none"})`,
      "is not closed by a blank line, so the stream is interrupted rather than completed",
    );
  }

  const everyFrame = incomplete ? [...withPayloads, incomplete] : withPayloads;
  for (const [index, frame] of everyFrame.entries()) {
    const where = `frame ${index} (event: ${frame.event ?? "none"})`;
    if (frame.eventCount !== 1) {
      push(where, `must carry exactly one "event:" line, found ${frame.eventCount}`);
    }
    if (frame.dataCount !== 1) {
      push(where, `must carry exactly one "data:" line, found ${frame.dataCount}`);
    }
    if (!frame.terminated) push(where, "must be followed by a blank line");
    if (frame.otherFieldNames.length) {
      push(where, `carries field(s) outside the documented frame shape: ${frame.otherFieldNames.join(", ")}`);
    }
    // Own-property checks only: `frame.event in EVENT_SCHEMAS` or a direct
    // index answers for inherited Object.prototype members ("constructor",
    // "toString", "__proto__"), which are not contract event names.
    if (frame.eventCount === 1 && !Object.hasOwn(EVENT_SCHEMAS, frame.event)) {
      push(where, `"${frame.event}" is not a contract event name`);
    }
    if (frame.dataCount === 1) {
      const { dataJson, error } = analyzeDataPayload(frame.data);
      if (error) push(where, error);
      else if (Object.hasOwn(EVENT_SCHEMAS, frame.event)) {
        const validate = validateWire[EVENT_SCHEMAS[frame.event]];
        if (validate && !validate(dataJson)) {
          push(where, `payload violates the ${frame.event} shape: ${ajvSummary(validate.errors)}`);
        }
      }
    }
  }

  const dispatched = withPayloads.filter((frame) => frame.dataCount > 0);
  // §4 lets a reader ignore unknown event names for forward compatibility, so the
  // ordering rules judge only the contract events a reader would act on; the
  // per-frame rule above still reports the unknown name itself.
  const names = dispatched
    .filter((frame) => Object.hasOwn(EVENT_SCHEMAS, frame.event))
    .map((frame) => frame.event);
  if (expectedEvents && JSON.stringify(names) !== JSON.stringify(expectedEvents)) {
    push(
      "stream",
      `event order must be ${expectedEvents.join(" -> ")}, found ${names.join(" -> ") || "no events"}`,
    );
  }
  const terminals = names.filter((name) => TERMINAL_EVENTS.has(name));
  if (terminals.length !== 1) {
    push("stream", `a completed stream must carry exactly one terminal event, found ${terminals.length}`);
  } else if (names.at(-1) !== terminals[0]) {
    push("stream", "the terminal event must be the last frame");
  }
  if (names[0] !== "accepted") push("stream", "accepted must be the first frame of a started stream");
  if (names.filter((name) => name === "preview").length > 1) push("stream", "preview may appear at most once");

  // Non-ASCII text has to be carried by the payloads themselves: a stream whose
  // only non-ASCII bytes sit in a comment proves nothing about its JSON bodies.
  if (!dispatched.some((frame) => NON_ASCII_RE.test(frame.data))) {
    push(
      "stream",
      "no data payload carries non-ASCII UTF-8 text; comment lines alone do not prove the stream is UTF-8",
    );
  }
  for (const frame of dispatched) {
    if ((frame.event === "preview" || frame.event === "complete") && !NON_ASCII_RE.test(frame.data)) {
      push(`frame (event: ${frame.event})`, "the localized payload must carry non-ASCII text");
    }
  }

  return { bytes, raw, frames: withPayloads, incomplete, violations };
}

const loadStream = (rel, expectedEvents) => ({ rel, ...analyzeStream(readBytes(rel), { expectedEvents }) });

// ---------------------------------------------------------------------------
// Invariants beyond structural validation (§3, enforced here as the reference
// implementation the backend validator must match): normalized non-empty text,
// no control characters in single-line fields, no duplicate normalized phrases
// within a target's variants, and no warning duplicating a ranked variant.
// Normalization approximates the backend rule: NFC, Unicode whitespace collapsed
// to single U+0020, the resulting ASCII spaces trimmed, lowercased (locale-free
// JS lowercasing stands in for Locale.ROOT), then NFC again. The final NFC is
// what makes the rule idempotent: lowercasing can leave a combining sequence
// apart where composition exists only on the lowercase letters — uppercase J +
// U+030C caron has no composed uppercase form, so lowercasing yields
// j + U+030C — and only the last pass recomposes it (U+01F0), keeping one key
// per search regardless of the submitted spelling. \p{White_Space} rather than
// \s, which counts U+FEFF as whitespace and misses U+0085.
// ---------------------------------------------------------------------------

const WHITE_SPACE_RE = /\p{White_Space}+/gu;

const normalizePhrase = (value) =>
  value.normalize("NFC").replace(WHITE_SPACE_RE, " ").replace(/^ +| +$/gu, "").toLowerCase().normalize("NFC");

const CONTROL_RE = /[\p{Cc}]/u; // C0, DEL and C1, which includes U+0085 NEL

function collectSingleLineStrings(content) {
  const out = [
    ["source.phrase", content.source.phrase],
    ["meaning", content.meaning],
    ["origin.note", content.origin.note],
  ];
  content.usageNotes.forEach((note, i) => out.push([`usageNotes[${i}]`, note]));
  content.targets.forEach((target, ti) => {
    target.variants.forEach((variant, vi) => {
      for (const key of ["phrase", "register", "closenessNote", "example"]) {
        out.push([`targets[${ti}].variants[${vi}].${key}`, variant[key]]);
      }
    });
    target.warnings.forEach((warning, wi) => {
      for (const key of ["phrase", "note"]) {
        out.push([`targets[${ti}].warnings[${wi}].${key}`, warning[key]]);
      }
    });
  });
  return out;
}

function invariantViolations(content) {
  const violations = [];
  for (const [where, value] of collectSingleLineStrings(content)) {
    if (typeof value !== "string") continue;
    if (CONTROL_RE.test(value)) violations.push(`${where}: contains control characters`);
    if (normalizePhrase(value) === "") violations.push(`${where}: empty after normalization`);
  }
  content.targets.forEach((target, ti) => {
    const seen = new Map();
    target.variants.forEach((variant, vi) => {
      const key = normalizePhrase(variant.phrase);
      if (seen.has(key)) {
        violations.push(
          `targets[${ti}]: variants[${vi}] duplicates the normalized phrase of variants[${seen.get(key)}]`,
        );
      }
      seen.set(key, vi);
    });
    target.warnings.forEach((warning, wi) => {
      const key = normalizePhrase(warning.phrase);
      if (seen.has(key)) {
        violations.push(
          `targets[${ti}]: warnings[${wi}] duplicates the normalized phrase of ranked variants[${seen.get(key)}]`,
        );
      }
    });
  });
  return violations;
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function expectValid(validate, doc, label) {
  const ok = validate(doc);
  const errors = ok ? [] : [...validate.errors];
  assert.ok(ok, `${label}: expected valid, got ${JSON.stringify(errors, null, 2)}`);
}

function expectInvalid(validate, doc, label, { path: expectedPath, keyword, missingProperty } = {}) {
  const ok = validate(doc);
  const errors = ok ? [] : [...validate.errors];
  assert.ok(!ok, `${label}: expected validation to fail but it passed`);
  assert.ok(errors.length > 0, `${label}: expected at least one error`);
  if (expectedPath !== undefined || keyword !== undefined || missingProperty !== undefined) {
    assert.ok(
      errors.some(
        (error) =>
          (expectedPath === undefined || error.instancePath === expectedPath) &&
          (keyword === undefined || error.keyword === keyword) &&
          (missingProperty === undefined || error.params?.missingProperty === missingProperty),
      ),
      `${label}: expected an error at ${JSON.stringify({ path: expectedPath, keyword, missingProperty })}, got ${JSON.stringify(errors.map(({ instancePath, keyword: kw, params }) => ({ instancePath, keyword: kw, params })), null, 2)}`,
    );
  }
  return errors;
}

function collectRefs(node, found = []) {
  if (Array.isArray(node)) {
    for (const child of node) collectRefs(child, found);
  } else if (node && typeof node === "object") {
    for (const [key, value] of Object.entries(node)) {
      if (key === "$ref" && typeof value === "string") found.push(value);
      else collectRefs(value, found);
    }
  }
  return found;
}

/** Inserts `addition` right after the first occurrence of `needle`. */
function insertAfter(text, needle, addition) {
  const at = text.indexOf(needle);
  assert.ok(at >= 0, `test premise failed, needle not found: ${JSON.stringify(needle)}`);
  const end = at + needle.length;
  return text.slice(0, end) + addition + text.slice(end);
}

/** Replaces the first occurrence of `needle` literally, with no $-pattern handling. */
function replaceLiteral(text, needle, replacement) {
  assert.ok(text.includes(needle), `test premise failed, needle not found: ${JSON.stringify(needle)}`);
  return text.replace(needle, () => replacement);
}

/**
 * Cursor rules for GET /history (§4): ids sort descending and `before` is
 * exclusive, so the cursor for the next page is exactly the last id on this
 * one. A smaller cursor silently drops the records in between, a larger one
 * re-serves the page.
 */
function historyCursorViolations(page) {
  const violations = [];
  const ids = page.items.map((item) => BigInt(item.id));
  for (let i = 1; i < ids.length; i += 1) {
    if (ids[i - 1] <= ids[i]) {
      violations.push(
        `items[${i}] id ${page.items[i].id} must sort strictly below items[${i - 1}] id ${page.items[i - 1].id}`,
      );
    }
  }
  if (page.nextBefore === null) return violations; // the end of history
  if (ids.length === 0) {
    violations.push("an empty page must report nextBefore null");
    return violations;
  }
  const cursor = BigInt(page.nextBefore);
  const last = ids.at(-1);
  if (cursor !== last) {
    violations.push(
      `nextBefore ${page.nextBefore} must equal the last returned id ${page.items.at(-1).id}: with an exclusive before, a lower cursor skips the records in between and a higher one re-serves this page`,
    );
  }
  for (let i = 0; i < ids.length - 1; i += 1) {
    if (ids[i] <= cursor) {
      violations.push(`items[${i}] id ${page.items[i].id} must sit above the exclusive cursor ${page.nextBefore}`);
    }
  }
  return violations;
}

const seedEnvelope = (id, content, updatedAt = "2026-12-11T09:00:00Z") => ({
  id,
  revision: 1,
  updatedAt,
  provenance: { origin: "seed" },
  content,
});

const expectedEventOrder = {
  "fixtures/wire/generated.sse": ["accepted", "preview", "complete"],
  "fixtures/wire/stored.sse": ["accepted", "complete"],
  "fixtures/wire/error.sse": ["accepted", "lookup_error"],
};
const streams = Object.fromEntries(
  Object.entries(expectedEventOrder).map(([file, order]) => [file, loadStream(file, order)]),
);
const GENERATED = streams["fixtures/wire/generated.sse"];
const STORED = streams["fixtures/wire/stored.sse"];
const ERROR = streams["fixtures/wire/error.sse"];

const request = readJson("fixtures/wire/lookup-request.json");
const historyPage = readJson("fixtures/wire/history-page.json");
const historyPageFailed = readJson("fixtures/wire/history-page-failed.json");
const envelopeError = readJson("fixtures/wire/error.json");

const fixtures = {
  tighten: readJson("fixtures/seed/tighten-screws.json"),
  dirty: readJson("fixtures/seed/dirty-laundry.json"),
  fake: readJson("fixtures/fake/make-mountain.json"),
};

const generatedComplete = GENERATED.frames.find((f) => f.event === "complete").dataJson;
const storedComplete = STORED.frames.find((f) => f.event === "complete").dataJson;
const generatedPreview = GENERATED.frames.find((f) => f.event === "preview").dataJson;

describe("environment", () => {
  it("runs on Node 24 or newer, offline, with no database or provider credential", () => {
    assert.ok(
      Number(process.versions.node.split(".")[0]) >= 24,
      `expected Node >= 24, got ${process.versions.node}`,
    );
  });
});

describe("schema documents", () => {
  it("both schemas declare Draft 2020-12 and register stable $ids", () => {
    for (const [name, schema] of [
      ["card-content.schema.json", contentSchema],
      ["card.schema.json", cardSchema],
    ]) {
      assert.equal(
        schema.$schema,
        "https://json-schema.org/draft/2020-12/schema",
        `${name} must declare Draft 2020-12`,
      );
      assert.ok(
        typeof schema.$id === "string" && schema.$id.startsWith("https://schema.phrasematch.local/"),
        `${name} must carry a .local $id that tests register without network resolution`,
      );
    }
    assert.notEqual(contentSchema.$id, cardSchema.$id);
  });

  it("every $ref resolves locally: an internal pointer or the sibling schema file", () => {
    for (const [name, schema] of [
      ["card-content.schema.json", contentSchema],
      ["card.schema.json", cardSchema],
    ]) {
      for (const ref of collectRefs(schema)) {
        assert.ok(
          ref.startsWith("#/") || ref === "card-content.schema.json",
          `${name} has a non-local $ref: ${ref}`,
        );
      }
    }
  });

  it("card.schema.json wraps card-content.schema.json", () => {
    assert.equal(cardSchema.properties.content.$ref, "card-content.schema.json");
    const card = seedEnvelope("5b1e8a4c-7d2f-4e96-8a3b-0c1d2a3e4f5b", fixtures.tighten);
    expectValid(validateCard, card, "seed envelope over the tighten-screws fixture");
  });

  it("the card's UTC rule is one reusable def, and the shared wire history schema reuses it exactly", () => {
    assert.equal(cardSchema.properties.updatedAt.$ref, "#/$defs/utcDateTime");
    const utc = cardSchema.$defs?.utcDateTime;
    assert.ok(utc, "card.schema.json must define a reusable canonical-UTC date-time def");
    assert.equal(utc.format, "date-time");
    assert.equal(
      utc.pattern,
      UTC_DATE_TIME_PATTERN,
      "the lookedUpAt rule enforced in this file must stay identical to the card's updatedAt rule",
    );
    // lookedUpAt now lives in the shared wire-schemas module (T-003b): its
    // rule must stay identical to the card's def as well.
    const wireLookedUpAt =
      WIRE_SCHEMAS.historyPage.properties.items.items.properties.lookedUpAt;
    assert.equal(wireLookedUpAt.format, "date-time");
    assert.equal(
      wireLookedUpAt.pattern,
      utc.pattern,
      "the shared wire history rule must stay identical to the card's updatedAt rule",
    );
    assert.ok(
      !UTC_DATE_TIME_PATTERN.includes("[+-]"),
      "the shared pattern must not admit a numeric offset, so no timestamp can arrive in a non-UTC form",
    );
    // The fraction bound is part of the def, not a habit of the tests: nine digits
    // is the precision the JVM holds exactly, so one more digit must be the
    // def's own rejection.
    const utcRule = new RegExp(utc.pattern, "u");
    assert.ok(utcRule.test("2026-12-11T09:00:00.123456789Z"), "nine fraction digits must stay valid");
    assert.ok(!utcRule.test("2026-12-11T09:00:00.1234567890Z"), "ten fraction digits must be rejected by the def");
  });
});

describe("curated fixtures", () => {
  for (const [name, content] of Object.entries(fixtures)) {
    it(`${name}: validates against card-content.schema.json`, () => {
      expectValid(validateCardContent, content, `fixtures: ${name}`);
    });

    it(`${name}: satisfies the invariants beyond structural validation`, () => {
      assert.deepEqual(invariantViolations(content), [], `fixtures: ${name}`);
    });
  }

  it("seed cards wrap in the Card envelope with seed provenance", () => {
    const envelopes = [
      seedEnvelope("5b1e8a4c-7d2f-4e96-8a3b-0c1d2a3e4f5b", fixtures.tighten),
      seedEnvelope("6c2d9b5a-8e1f-4d70-9b4c-1e2f3a4b5c6d", fixtures.dirty),
    ];
    for (const envelope of envelopes) {
      expectValid(validateCard, envelope, `seed envelope ${envelope.id}`);
    }
    expectValid(validateCardContent, fixtures.fake, "fake fixture re-checked");
  });

  it("match the §8 reference-card observations", () => {
    const [deTighten, enTighten] = fixtures.tighten.targets;
    assert.equal(fixtures.tighten.source.phrase, "Закручивание гаек");
    assert.deepEqual(
      deTighten.variants.map((v) => v.phrase),
      ["die Daumenschrauben anziehen", "die Zügel straffer ziehen", "Verschärfung"],
    );
    assert.deepEqual(
      enTighten.variants.map((v) => v.phrase),
      ["to tighten the screws", "to crack down", "to tighten the reins"],
    );
    assert.match(fixtures.tighten.usageNotes.join(" "), /opposite/i);
    assert.equal(fixtures.tighten.origin.status, "imagery");

    const [deDirty, enDirty] = fixtures.dirty.targets;
    assert.equal(fixtures.dirty.source.phrase, "копаться в грязном белье");
    assert.equal(deDirty.variants[0].phrase, "in fremder schmutziger Wäsche wühlen");
    assert.equal(enDirty.variants[0].phrase, "dig into someone's dirty laundry");

    // A ranked variant has to be an equivalent, not a different-situation idiom:
    // airing grievances is what aggrieved parties do, not meddling by outsiders.
    assert.ok(
      enDirty.variants.some((v) => /^to dig up dirt on someone$/i.test(v.phrase)),
      "the English target must rank a genuine equivalent such as to dig up dirt on someone",
    );
    for (const variant of enDirty.variants) {
      assert.ok(
        !/air grievance/i.test(variant.phrase),
        `ranked variant "${variant.phrase}" describes self-exposure, not prying by outsiders`,
      );
      assert.ok(variant.example.length > 0, `ranked variant "${variant.phrase}" needs an example`);
    }

    // Both warnings must say plainly what airing dirty laundry means: making
    // private problems or disputes public, by the people involved in them.
    assert.equal(deDirty.warnings[0].phrase, "schmutzige Wäsche in der Öffentlichkeit waschen");
    assert.match(
      deDirty.warnings[0].note,
      /private problems or disputes public/i,
      "the German warning must explain that the idiom means making private problems public",
    );
    const aired = enDirty.warnings.find((w) => w.phrase === "to air one's dirty laundry");
    assert.ok(aired, "the English target must warn about airing one's own dirty laundry");
    assert.match(aired.note, /private problems or disputes public/i);
    assert.match(aired.note, /\bown\b/, "the warning must name the self-exposure direction");
    assert.match(aired.note, /different situation/, "the warning must say the idiom fits another situation");
    assert.ok(
      fixtures.dirty.usageNotes.some((note) => /private problems or disputes public/i.test(note)),
      "the usage notes must state what airing dirty laundry actually means",
    );
    assert.ok(
      fixtures.dirty.usageNotes.some((note) => note.includes("schmutzige Wäsche in der Öffentlichkeit waschen")),
      "the usage notes must name the German public-exposure idiom alongside the English one",
    );

    assert.ok(
      fixtures.fake.targets[0].variants.some((v) => v.phrase === "aus einer Mücke einen Elefanten machen"),
    );
    assert.ok(fixtures.fake.targets[1].variants.some((v) => v.phrase === "to make a mountain out of a molehill"));
  });
});

describe("timestamps: canonical UTC", () => {
  const baseCard = () => seedEnvelope("7d3a9c2e-5b18-4f60-a9c7-2e3f4a5b6c7d", fixtures.tighten);

  const assertStampInvalid = (stamp) => {
    expectInvalid(validateCard, { ...baseCard(), updatedAt: stamp }, `card updatedAt ${JSON.stringify(stamp)}`, {
      path: "/updatedAt",
      keyword: "pattern",
    });
    const page = structuredClone(historyPage);
    page.items[0].lookedUpAt = stamp;
    expectInvalid(validateWire.historyPage, page, `history lookedUpAt ${JSON.stringify(stamp)}`, {
      path: "/items/0/lookedUpAt",
      keyword: "pattern",
    });
  };

  it("accepts whole-second and fractional-second UTC on both time fields", () => {
    // The whole accepted range, on both fields: no fraction at all, then every
    // digit count the def admits. None of these fractions ends in a zero, so each
    // one is a genuinely different precision rather than a repeat of a shorter one.
    const digits = "123456789";
    const stamps = ["2026-12-11T09:00:00Z", ...[1, 2, 3, 4, 5, 6, 7, 8, 9].map((n) => `2026-12-11T09:00:00.${digits.slice(0, n)}Z`)];
    for (const updatedAt of stamps) {
      expectValid(validateCard, { ...baseCard(), updatedAt }, `card updatedAt ${updatedAt}`);
    }
    for (const lookedUpAt of stamps) {
      const page = structuredClone(historyPage);
      page.items[0].lookedUpAt = lookedUpAt;
      expectValid(validateWire.historyPage, page, `history lookedUpAt ${lookedUpAt}`);
      assert.deepEqual(historyCursorViolations(page), [], "mutating a timestamp must not disturb the cursor rules");
    }
    // trailing zeros are inside the digit bound and add no precision, so they stay
    // valid: both of these are an instant the sweep above already accepted, written
    // with padding that means nothing
    for (const stamp of ["2026-12-11T09:00:00.500000000Z", "2026-12-11T09:00:00.000000000Z"]) {
      expectValid(validateCard, { ...baseCard(), updatedAt: stamp }, `card updatedAt ${stamp}`);
      const page = structuredClone(historyPage);
      page.items[0].lookedUpAt = stamp;
      expectValid(validateWire.historyPage, page, `history lookedUpAt ${stamp}`);
    }
  });

  it("rejects a fraction finer than a nanosecond on both time fields", () => {
    // Ten digits or more name a precision below the nanosecond the JVM stores and
    // emits exactly. The shared def caps the fraction at nine so that this is a
    // contract rejection here, not a downstream truncation into another instant —
    // Ajv reports `pattern`, because RFC 3339's own date-time format allows any
    // digit count and so the pattern is what enforces the bound.
    for (const stamp of [
      "2026-12-11T09:00:00.1234567890Z",
      "2026-12-11T09:00:00.0000000000Z",
      "2026-12-11T09:00:00.50000000000Z",
      "2026-12-11T09:00:00.1234567890123456789Z",
    ]) {
      assertStampInvalid(stamp);
    }
  });

  it("rejects a numeric offset on updatedAt and lookedUpAt, +00:00 included", () => {
    for (const stamp of [
      "2026-12-11T09:00:00+01:00",
      "2026-12-11T09:00:00-07:00",
      "2026-12-11T09:00:00+00:00",
      "2026-12-11T09:00:00.250+01:00",
      "2026-12-11T09:00:00.250-07:00",
      "2026-12-11T09:00:00.250+00:00",
    ]) {
      assertStampInvalid(stamp);
    }
  });

  it("rejects non-canonical UTC forms: lowercase t/z, a space separator, no zone", () => {
    for (const stamp of [
      "2026-12-11T09:00:00z",
      "2026-12-11T09:00:00.25z",
      "2026-12-11t09:00:00Z",
      "2026-12-11 09:00:00Z",
      "2026-12-11T09:00:00",
      "2026-12-11T09:00:00.Z",
      "2026-12-11",
    ]) {
      assertStampInvalid(stamp);
    }
  });

  it("rejects dates that match the UTC shape but do not exist on a calendar", () => {
    // Only day-of-month overflow reaches the format keyword: the pattern already
    // rejects bad months, hours and minutes, and Ajv reports the first failure.
    for (const stamp of [
      "2026-02-30T00:00:00Z",
      "2026-02-31T00:00:00Z",
      "2026-04-31T00:00:00Z",
      "2026-11-31T00:00:00Z",
      "2027-02-29T00:00:00Z",
    ]) {
      expectInvalid(validateCard, { ...baseCard(), updatedAt: stamp }, `card updatedAt ${stamp}`, {
        path: "/updatedAt",
        keyword: "format",
      });
      const page = structuredClone(historyPage);
      page.items[0].lookedUpAt = stamp;
      expectInvalid(validateWire.historyPage, page, `history lookedUpAt ${stamp}`, {
        path: "/items/0/lookedUpAt",
        keyword: "format",
      });
    }
    expectValid(
      validateCard,
      { ...baseCard(), updatedAt: "2028-02-29T00:00:00.5Z" },
      "2028 is a leap year, so this instant is real and must stay valid",
    );
  });

  it("rejects impossible months, hours, minutes and seconds even with a Z suffix", () => {
    for (const stamp of [
      "2026-13-01T00:00:00Z",
      "2026-00-10T00:00:00Z",
      "2026-12-11T24:00:00Z",
      "2026-12-11T09:60:00Z",
      "2026-12-11T09:00:61Z",
    ]) {
      assertStampInvalid(stamp);
    }
  });

  it("the wire fixtures carry canonical UTC, including a fractional-second instant", () => {
    let fractional = 0;
    for (const [file, stream] of Object.entries(streams)) {
      for (const frame of stream.frames) {
        if (frame.event !== "complete") continue;
        const { updatedAt } = frame.dataJson.card;
        assert.match(updatedAt, UTC_DATE_TIME_RE, `${file} card updatedAt`);
        if (/\.\d+Z$/.test(updatedAt)) fractional += 1;
      }
    }
    assert.equal(fractional, 2, "both complete fixtures should show fractional-second precision");
    for (const item of historyPage.items) {
      assert.match(item.lookedUpAt, UTC_DATE_TIME_RE, `history row ${item.id}`);
      if (/\.\d+Z$/.test(item.lookedUpAt)) fractional += 1;
    }
    assert.equal(fractional, 4, "the fixtures must show fractional-second UTC on both time fields");
  });
});

describe("normalization reference", () => {
  const cp = (...codes) => String.fromCodePoint(...codes);
  const VT = cp(0x000b);
  const FF = cp(0x000c);
  const NEL = cp(0x0085);
  const NBSP = cp(0x00a0);
  const EM_SPACE = cp(0x2003);
  const FIGURE_SPACE = cp(0x2007);
  const NARROW_NBSP = cp(0x202f);
  const MATH_SPACE = cp(0x205f);
  const IDEOGRAPHIC_SPACE = cp(0x3000);
  const FEFF = cp(0xfeff);
  const ZWSP = cp(0x200b);
  const COMBINING_DIAERESIS = cp(0x0308);
  const NON_ASCII_WHITESPACE = `${NBSP}${FIGURE_SPACE}${NARROW_NBSP}${MATH_SPACE}${IDEOGRAPHIC_SPACE}${EM_SPACE}${VT}${FF}`;

  it("collapses Unicode White_Space, not the JavaScript whitespace class", () => {
    assert.equal(normalizePhrase(`a${NEL}b`), "a b", "U+0085 NEL is White_Space and must collapse like a space");
    assert.equal(
      normalizePhrase(`a${NON_ASCII_WHITESPACE}b`),
      "a b",
      "NBSP, VT, FF, figure, narrow-no-break, medium-mathematical, em and ideographic spaces must collapse to one U+0020",
    );
    assert.equal(
      normalizePhrase(`${EM_SPACE}Hochspielen${NBSP}`),
      "hochspielen",
      "leading and trailing White_Space is trimmed away and the phrase is lowercased",
    );
    assert.equal(
      normalizePhrase(`${IDEOGRAPHIC_SPACE}${NEL}`),
      "",
      "whitespace-only text normalizes to empty, so it cannot key a card",
    );
    assert.notEqual(
      normalizePhrase(`a${FEFF}b`),
      normalizePhrase("ab"),
      "U+FEFF is not White_Space, so it must not be folded into a space",
    );
    assert.notEqual(
      normalizePhrase(`a${ZWSP}b`),
      normalizePhrase("ab"),
      "U+200B ZWSP is not White_Space either",
    );
  });

  it("follows Unicode White_Space where JavaScript's own class is wrong", () => {
    assert.equal(FEFF.trim(), "", "JavaScript trim counts U+FEFF as whitespace");
    assert.equal(NEL.trim(), NEL, "JavaScript trim misses U+0085");
    assert.ok(
      WHITE_SPACE_RE.test(NEL) && !WHITE_SPACE_RE.test(FEFF),
      "\\p{White_Space} classifies both of those the other way round",
    );
    assert.equal(normalizePhrase(FEFF), FEFF, "this reference keeps U+FEFF because it is not whitespace");
    assert.equal(normalizePhrase(NEL), "", "and it drops U+0085 because it is whitespace");
  });

  it("trims the ASCII spaces that the collapse produces", () => {
    assert.equal(
      normalizePhrase(`${NEL}a${NEL}b${NBSP}`),
      "a b",
      "collapsed leading and trailing whitespace must not survive as spaces",
    );
    assert.equal(
      normalizePhrase(`${EM_SPACE}übertrieben reagieren${NBSP}`),
      "übertrieben reagieren",
      "an em space before and an NBSP after a phrase must not survive as spaces",
    );
  });

  it("folds NFC and case without case-folding the German sharp s into ss", () => {
    const precomposed = "Mücke";
    const decomposed = `Mu${COMBINING_DIAERESIS}cke`;
    assert.notEqual(precomposed, decomposed, "test premise: the two spellings must differ code-point-wise");
    assert.equal(
      normalizePhrase(precomposed),
      normalizePhrase(decomposed),
      "NFC must fold a combining diaeresis onto its base letter",
    );
    assert.equal(normalizePhrase("HOCHSPIELEN"), normalizePhrase("hochspielen"));
    assert.notEqual(
      normalizePhrase("Straße"),
      normalizePhrase("Strasse"),
      "lowercasing is not case-folding: ss must not merge with the sharp s",
    );
  });

  it("recomposes after lowercasing so one search has one key", () => {
    const COMBINING_CARON = cp(0x030c);
    const decomposed = `J${COMBINING_CARON}ager`; // uppercase J + caron has no composed uppercase form
    const composed = "ǰager"; // what lowercasing plus the final NFC must produce
    assert.notEqual(decomposed, composed, "test premise: the two spellings differ code-point-wise");
    assert.equal(normalizePhrase(decomposed), composed, "the NFC after lowercasing recomposes the lowercased caron sequence");
    assert.equal(normalizePhrase(decomposed), normalizePhrase(composed), "composed and decomposed spellings key alike");
    assert.equal(
      normalizePhrase(normalizePhrase(decomposed)),
      normalizePhrase(decomposed),
      "normalization is idempotent only because of that last pass",
    );
  });
});

describe("wire fixtures: one-shot payloads", () => {
  it("lookup-request.json is a valid POST /lookups body", () => {
    expectValid(validateWire.lookupRequest, request, "lookup-request.json");
    assert.equal(request.phrase, fixtures.fake.source.phrase);
  });

  it("history-page.json is a valid GET /history page with bigint-safe decimal ids", () => {
    expectValid(validateWire.historyPage, historyPage, "history-page.json");
    assert.deepEqual(historyCursorViolations(historyPage), [], "history-page.json cursor rules");

    for (const item of historyPage.items) {
      const exact = BigInt(item.id);
      assert.ok(
        exact > BigInt(Number.MAX_SAFE_INTEGER),
        `id ${item.id} must sit above 2^53-1 so the fixture proves decimal strings survive JavaScript`,
      );
      assert.notEqual(
        BigInt(Number(item.id)),
        exact,
        `id ${item.id} must lose precision when read as a Number: clients may not do arithmetic on ids`,
      );
      assert.equal(
        item.cardId,
        generatedComplete.card.id,
        "fixture history must point at the card the SSE fixtures serve",
      );
      assert.match(item.lookedUpAt, UTC_DATE_TIME_RE);
    }

    const phrases = historyPage.items.map((item) => item.phrase);
    assert.ok(
      phrases.includes("делать из мухи слона") && phrases.includes("Делать из мухи слона"),
      "history preserves the phrase exactly as submitted, including case",
    );
    const [newest, oldest] = historyPage.items;
    assert.equal(
      normalizePhrase(oldest.phrase),
      normalizePhrase(newest.phrase),
      "the two rows differ only by submitted case, so they key to the same card",
    );
    assert.equal(normalizePhrase(oldest.phrase), normalizePhrase(fixtures.fake.source.phrase));
    assert.equal(
      oldest.lookedUpAt,
      generatedComplete.card.updatedAt,
      "the cold lookup that generated the card is the oldest row here, and the card's updatedAt is that transaction's instant",
    );
  });

  it("history-page-failed.json is a valid GET /history page with a null cardId", () => {
    expectValid(validateWire.historyPage, historyPageFailed, "history-page-failed.json");
    assert.deepEqual(historyCursorViolations(historyPageFailed), [], "history-page-failed.json cursor rules");

    assert.equal(historyPageFailed.items.length, 1, "one refused attempt");
    const [item] = historyPageFailed.items;
    assert.equal(item.cardId, null, "a refused attempt resolved no card");
    assert.equal(item.sourceLanguage, null, "an invalid body carried no usable source language");
    assert.equal(item.outcome, "invalid_request", "the refusal's error code is the outcome");
    assert.match(item.lookedUpAt, UTC_DATE_TIME_RE);
    assert.equal(historyPageFailed.nextBefore, null, "the page ends");
  });

  it("a cursor that is not the last returned id is shape-valid but skips or repeats records", () => {
    const lastId = BigInt(historyPage.items.at(-1).id);
    for (const [label, cursor] of [
      ["lower", lastId - 2n],
      ["higher", lastId + 1n],
    ]) {
      const mutated = structuredClone(historyPage);
      mutated.nextBefore = String(cursor);
      expectValid(validateWire.historyPage, mutated, `a ${label} cursor still passes the shape check`);
      assert.ok(
        historyCursorViolations(mutated).some((violation) => /nextBefore/.test(violation)),
        `a ${label} cursor must be caught: ${JSON.stringify(historyCursorViolations(mutated))}`,
      );
    }
  });

  it("nextBefore null marks the end of history", () => {
    const lastPage = structuredClone(historyPage);
    lastPage.nextBefore = null;
    expectValid(validateWire.historyPage, lastPage, "nextBefore null");
    assert.deepEqual(historyCursorViolations(lastPage), []);

    const empty = structuredClone(historyPage);
    empty.items = [];
    empty.nextBefore = "42";
    expectValid(validateWire.historyPage, empty, "an empty page with a cursor is still shape-valid");
    assert.ok(
      historyCursorViolations(empty).some((violation) => /nextBefore null/.test(violation)),
      "an empty page must report nextBefore null",
    );
  });

  it("error.json is a valid pre-stream error envelope", () => {
    expectValid(validateWire.envelopeError, envelopeError, "error.json");
    assert.equal(typeof envelopeError.retryable, "boolean");
  });
});

describe("wire fixtures: SSE streams", () => {
  for (const [file, expected] of Object.entries(expectedEventOrder)) {
    const stream = streams[file];
    const { raw, frames } = stream;

    it(`${file}: documented event names, order and frame rules are stated in comments`, () => {
      assert.match(raw, /Event order:/, "stream must document its event order in a comment");
      assert.match(raw, /Terminal event:/, "stream must document its terminal event");
      assert.match(raw, /followed by a blank line/, "stream must document blank-line framing");
    });

    it(`${file}: satisfies every framing, payload and event-order rule`, () => {
      assert.deepEqual(stream.violations, [], `${file} contract violations:\n${stream.violations.join("\n")}`);
      assert.equal(stream.incomplete, null, `${file}: no frame may be open at EOF`);
      assert.deepEqual(frames.map((frame) => frame.event), expected, `${file}: event names and order`);
      assert.ok(raw.endsWith("\n\n"), `${file}: the final frame must be closed by a blank line`);
      const terminals = frames.filter((frame) => TERMINAL_EVENTS.has(frame.event));
      assert.equal(terminals.length, 1, `${file}: exactly one terminal event per completed stream`);
      assert.equal(frames.at(-1).event, terminals[0].event, `${file}: the terminal event must be last`);
      assert.equal(frames[0].event, "accepted", `${file}: accepted must open the stream`);
    });

    it(`${file}: each frame is exactly one event: line and one data: line`, () => {
      for (const frame of frames) {
        const where = `${file} frame (event: ${frame.event})`;
        assert.equal(frame.eventCount, 1, `${where}: exactly one event: line, found ${frame.eventCount}`);
        assert.equal(frame.dataCount, 1, `${where}: exactly one data: line, found ${frame.dataCount}`);
        assert.deepEqual(frame.otherFieldNames, [], `${where}: no fields beyond event and data`);
        assert.equal(frame.terminated, true, `${where}: closed by a blank line`);
        assert.ok(Object.hasOwn(EVENT_SCHEMAS, frame.event), `${where}: unknown event name`);
        assert.equal(frame.dataError, undefined, `${where}: ${frame.dataError}`);
        assert.ok(frame.dataJson !== undefined, `${where}: a contract event must carry a data payload`);
        expectValid(validateWire[EVENT_SCHEMAS[frame.event]], frame.dataJson, `${file} ${frame.event} data`);
      }
    });

    it(`${file}: bytes are BOM-free canonical UTF-8 and decode identically in chunks`, () => {
      assert.ok(!stream.bytes.subarray(0, 3).equals(BOM_BYTES), `${file}: must not start with a byte-order mark`);
      assert.ok(
        Buffer.from(raw, "utf8").equals(stream.bytes),
        `${file}: the decoded text must re-encode to the file's exact bytes`,
      );
      const decoder = new TextDecoder("utf-8", { fatal: true });
      let out = "";
      for (let i = 0; i < stream.bytes.length; i += 7) {
        const last = i + 7 >= stream.bytes.length;
        out += decoder.decode(stream.bytes.subarray(i, i + 7), last ? undefined : { stream: true });
      }
      assert.equal(out, raw, `${file}: chunked decoding must not corrupt or drop characters`);
      assert.deepEqual(
        analyzeStream(Buffer.from(out, "utf8"), { expectedEvents: expected }).violations,
        [],
        `${file}: the reassembled stream must still satisfy the contract`,
      );
    });

    it(`${file}: parses to the same frames and stays contract-clean with CRLF and with lone CR endings`, () => {
      const base = frames.map((frame) => ({ ...frame, dataJson: undefined }));
      for (const [label, text] of [
        ["CRLF", raw.replace(/\n/g, "\r\n")],
        ["CR", raw.replace(/\n/g, "\r")],
      ]) {
        const result = analyzeStream(Buffer.from(text, "utf8"), { expectedEvents: expected });
        assert.deepEqual(result.violations, [], `${file} with ${label} endings:\n${result.violations.join("\n")}`);
        assert.deepEqual(
          result.frames.map((frame) => ({ ...frame, dataJson: undefined })),
          base,
          `${file}: ${label} must parse to the same frames`,
        );
      }
    });

    it(`${file}: non-ASCII text sits in the JSON payloads, and spacing there is allowed`, () => {
      assert.ok(
        frames.some((frame) => NON_ASCII_RE.test(frame.data)),
        `${file}: at least one data payload must carry non-ASCII UTF-8 text`,
      );
      for (const frame of frames) {
        if (frame.event === "preview" || frame.event === "complete") {
          assert.ok(NON_ASCII_RE.test(frame.data), `${file} ${frame.event}: the payload must carry the authored text`);
        }
        const spaced = JSON.stringify(frame.dataJson, null, 2).replace(/\n[ \t]*/g, " ");
        assert.notEqual(spaced, frame.data, `${frame.event}: the payload must actually have gained spacing`);
        assert.ok(!spaced.includes("\n"), `${frame.event}: spaced JSON must stay on one line`);
        const rewritten = replaceLiteral(raw, `data: ${frame.data}`, `data: ${spaced}`);
        const result = analyzeStream(Buffer.from(rewritten, "utf8"), { expectedEvents: expected });
        assert.deepEqual(
          result.violations,
          [],
          `${file} ${frame.event} with spaced JSON:\n${result.violations.join("\n")}`,
        );
        assert.deepEqual(
          result.frames.find((f) => f.event === frame.event).dataJson,
          frame.dataJson,
          `${file} ${frame.event}: insignificant whitespace must not change the payload`,
        );
      }
    });
  }

  it("invalid UTF-8 bytes anywhere in the stream are a contract failure", () => {
    const base = STORED.bytes;
    const inside = base.indexOf(Buffer.from("requestId")) + 4;
    assert.ok(inside > 0, "test premise: stored.sse must contain requestId");
    const cases = [
      [
        "a stray 0xFF byte inside a payload",
        Buffer.concat([base.subarray(0, inside), Buffer.from([0xff]), base.subarray(inside)]),
      ],
      [
        "a lone surrogate written as ED A0 80",
        Buffer.concat([base.subarray(0, inside), Buffer.from([0xed, 0xa0, 0x80]), base.subarray(inside)]),
      ],
      ["a multi-byte character cut off at EOF", base.subarray(0, base.indexOf(0xd0) + 1)],
      [
        "a stray 0xFF byte inside a comment line",
        Buffer.concat([base.subarray(0, 5), Buffer.from([0xff]), base.subarray(5)]),
      ],
    ];
    for (const [label, bytes] of cases) {
      const result = analyzeStream(bytes, { expectedEvents: expectedEventOrder["fixtures/wire/stored.sse"] });
      assert.match(
        result.violations.join("\n"),
        /not valid UTF-8/,
        `${label}: fatal decoding must reject these bytes instead of substituting U+FFFD`,
      );
      assert.equal(result.raw, undefined, `${label}: no text view may exist when the bytes do not decode`);
      assert.equal(result.frames.length, 0, `${label}: an undecodable stream has no frames to inspect`);
    }
  });

  it("a byte-order mark at the start of a stream is rejected", () => {
    const result = analyzeStream(Buffer.concat([BOM_BYTES, STORED.bytes]), {
      expectedEvents: expectedEventOrder["fixtures/wire/stored.sse"],
    });
    assert.ok(
      result.violations.some((violation) => /byte-order mark/.test(violation)),
      `expected a byte-order mark violation, got ${JSON.stringify(result.violations)}`,
    );
  });

  it("a frame with a duplicate field line, a missing data line or no blank line fails the contract", () => {
    const raw = STORED.raw;
    const acceptedData = `data: ${STORED.frames[0].data}`;
    const acceptedAt = raw.indexOf(acceptedData) + acceptedData.length;
    const cases = [
      ["a second event: line in one frame", insertAfter(raw, "event: accepted\n", "event: accepted\n"), /exactly one "event:" line/],
      ["a second data: line in one frame", insertAfter(raw, `${acceptedData}\n`, 'data: {"tick":1}\n'), /exactly one "data:" line/],
      ["no data: line at all", replaceLiteral(raw, `${acceptedData}\n`, ""), /exactly one "data:" line/],
      ["frames run together without a blank line", replaceLiteral(raw, "}\n\nevent: complete", "}\nevent: complete"), /exactly one "event:" line/],
      ["the last frame is not followed by a blank line", raw.slice(0, -1), /not closed by a blank line/],
      ["an id: field inside a frame", insertAfter(raw, "event: accepted\n", "id: 1\n"), /outside the documented frame shape/],
      ["two JSON documents on one data line", `${raw.slice(0, acceptedAt)} {"tick":1}${raw.slice(acceptedAt)}`, /exactly one JSON document/],
      ["an array instead of an object payload", replaceLiteral(raw, acceptedData, `data: [${acceptedData.slice(6)}]`), /one JSON object/],
    ];
    for (const [label, text, pattern] of cases) {
      const result = analyzeStream(Buffer.from(text, "utf8"), { expectedEvents: expectedEventOrder["fixtures/wire/stored.sse"] });
      assert.notDeepEqual(result.violations, [], `${label}: expected at least one contract violation`);
      assert.ok(
        result.violations.some((violation) => pattern.test(violation)),
        `${label}: expected a violation matching ${pattern}, got ${JSON.stringify(result.violations, null, 2)}`,
      );
    }
  });

  it("comments and extra blank lines are tolerated, but a comment-only stream is not UTF-8 proof", () => {
    const raw = STORED.raw;
    const acceptedData = `data: ${STORED.frames[0].data}`;
    const tolerated = [
      ["an extra blank line between frames", insertAfter(raw, `${acceptedData}\n`, "\n")],
      ["a comment between the event and data lines", insertAfter(raw, "event: accepted\n", ": keep-alive\n")],
      ["a comment after the last frame's blank line", `${raw}: trailing note\n`],
    ];
    for (const [label, text] of tolerated) {
      const result = analyzeStream(Buffer.from(text, "utf8"), {
        expectedEvents: expectedEventOrder["fixtures/wire/stored.sse"],
      });
      assert.deepEqual(result.violations, [], `${label}: ${result.violations.join("\n")}`);
    }

    const emDash = "Phrase is not in the seed data — no provider output was available for it.";
    const commentOnly = replaceLiteral(ERROR.raw, emDash, emDash.replace("—", "-"));
    assert.ok(NON_ASCII_RE.test(commentOnly), "test premise: the comment lines still carry an em dash");
    const result = analyzeStream(Buffer.from(commentOnly, "utf8"), {
      expectedEvents: expectedEventOrder["fixtures/wire/error.sse"],
    });
    assert.ok(
      result.violations.some((violation) => /no data payload carries non-ASCII/.test(violation)),
      `a stream whose only non-ASCII text sits in a comment must fail the payload check, got ${JSON.stringify(result.violations)}`,
    );
  });

  it("unknown event names parse without disturbing the terminal event", () => {
    const synthetic = [
      "event: heartbeat",
      "data: {\"tick\":1}",
      "",
      "event: accepted",
      "data: {\"requestId\":\"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f\"}",
      "",
      "event: lookup_error",
      "data: {\"code\":\"unsupported_phrase\",\"message\":\"Phrase is not in the seed data — no provider output was available for it.\",\"retryable\":false}",
      "",
    ].join("\n") + "\n"; // the final blank line that closes the terminal frame
    const { frames, incomplete } = parseSse(synthetic);
    assert.deepEqual(frames.map((frame) => frame.event), ["heartbeat", "accepted", "lookup_error"]);
    assert.equal(incomplete, null, "the trailing blank line closes the last frame");
    assert.deepEqual(
      analyzeStream(Buffer.from(synthetic, "utf8")).violations,
      ["frame 0 (event: heartbeat): \"heartbeat\" is not a contract event name"],
      "a reader tolerates an unknown name for forward compatibility, but a contract fixture may not use one",
    );
  });

  it("event names Object.prototype would answer for are not contract events", () => {
    // `name in EVENT_SCHEMAS` and `EVENT_SCHEMAS[name]` answer true / a value
    // for the inherited members "constructor", "toString" and "__proto__", so
    // the fixture checker looks names up with Object.hasOwn only (T-003b).
    // Without that, these frames would pass the event-name check and then
    // resolve to an inherited member instead of a wire schema. The accepted and
    // lookup_error frames around them show the stream still satisfies every
    // other rule: only the three prototype-named frames are violations.
    const synthetic = [
      "event: constructor",
      "data: {}",
      "",
      "event: toString",
      "data: {}",
      "",
      "event: __proto__",
      "data: {}",
      "",
      "event: accepted",
      "data: {\"requestId\":\"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f\"}",
      "",
      "event: lookup_error",
      "data: {\"code\":\"unsupported_phrase\",\"message\":\"Phrase is not in the seed data — no provider output was available for it.\",\"retryable\":false}",
      "",
    ].join("\n") + "\n"; // the final blank line that closes the terminal frame
    const result = analyzeStream(Buffer.from(synthetic, "utf8"));
    assert.deepEqual(result.violations, [
      'frame 0 (event: constructor): "constructor" is not a contract event name',
      'frame 1 (event: toString): "toString" is not a contract event name',
      'frame 2 (event: __proto__): "__proto__" is not a contract event name',
    ]);
  });
});

describe("wire fixtures: cross-file consistency", () => {
  it("complete events carry a full Card envelope equal to the fake fixture", () => {
    expectValid(validateWire.complete, generatedComplete, "generated complete event data");
    expectValid(validateWire.complete, storedComplete, "stored complete event data");
    expectValid(validateCard, generatedComplete.card, "generated.sse card envelope");
    expectValid(validateCard, storedComplete.card, "stored.sse card envelope");
    assert.deepEqual(invariantViolations(generatedComplete.card.content), []);
    assert.equal(generatedComplete.servedFrom, "generated");
    assert.equal(storedComplete.servedFrom, "stored");
    assert.deepEqual(generatedComplete.card.content, fixtures.fake);
    assert.deepEqual(storedComplete.card, generatedComplete.card, "same card, both streams");
    assert.deepEqual(generatedComplete.card.provenance, {
      origin: "generated",
      provider: "fake",
      model: "fake-deterministic",
      promptVersion: "poc-1",
    });
  });

  it("the preview event is a real provisional variant from the fake fixture", () => {
    expectValid(validateWire.preview, generatedPreview, "generated preview data");
    assert.equal(generatedPreview.language, "de");
    assert.equal(generatedPreview.meaning, fixtures.fake.meaning);
    assert.deepEqual(generatedPreview.variant, fixtures.fake.targets[0].variants[0]);
  });

  it("stored.sse has no preview: stored hits go accepted -> complete", () => {
    assert.deepEqual(
      STORED.frames.map((frame) => frame.event),
      ["accepted", "complete"],
    );
  });

  it("error.sse ends in a non-retryable lookup_error; requestIds are unique UUIDs", () => {
    const last = ERROR.frames.at(-1);
    assert.equal(last.event, "lookup_error");
    assert.equal(last.dataJson.code, "unsupported_phrase");
    assert.equal(last.dataJson.retryable, false);
    const requestIds = Object.values(streams)
      .flatMap(({ frames }) => frames.filter((f) => f.event === "accepted"))
      .map((f) => f.dataJson.requestId);
    assert.equal(requestIds.length, 3);
    assert.equal(new Set(requestIds).size, 3, "requestIds must be unique per stream");
  });
});

describe("negative cases", () => {
  it("rejects the wrong target language order", () => {
    const swapped = structuredClone(fixtures.tighten);
    swapped.targets.reverse();
    expectInvalid(validateCardContent, swapped, "en before de", {
      path: "/targets/0/language",
      keyword: "const",
    });
  });

  it("rejects a variant without an example", () => {
    const missing = structuredClone(fixtures.fake);
    delete missing.targets[1].variants[1].example;
    expectInvalid(validateCardContent, missing, "missing example", {
      path: "/targets/1/variants/1",
      keyword: "required",
      missingProperty: "example",
    });
  });

  it("rejects a warning with a missing note", () => {
    const malformed = structuredClone(fixtures.dirty);
    delete malformed.targets[1].warnings[0].note;
    expectInvalid(validateCardContent, malformed, "warning without note", {
      path: "/targets/1/warnings/0",
      keyword: "required",
      missingProperty: "note",
    });
  });

  it("rejects a warning with an unknown property", () => {
    const malformed = structuredClone(fixtures.dirty);
    malformed.targets[0].warnings[0].hint = "extra";
    expectInvalid(validateCardContent, malformed, "warning with extra key", {
      path: "/targets/0/warnings/0",
      keyword: "additionalProperties",
    });
  });

  it("rejects a third target beyond de and en", () => {
    const extra = structuredClone(fixtures.tighten);
    extra.targets.push(structuredClone(fixtures.tighten.targets[0]));
    expectInvalid(validateCardContent, extra, "third target", {
      path: "/targets",
      keyword: "items",
    });
  });

  it("rejects usageNotes beyond four entries", () => {
    const many = structuredClone(fixtures.tighten);
    many.usageNotes.push("Another note.", "Yet another note.");
    expectInvalid(validateCardContent, many, "five usage notes", {
      path: "/usageNotes",
      keyword: "maxItems",
    });
  });

  it("rejects invalid provenance alternatives", () => {
    const base = seedEnvelope("7d3a9c2e-5b18-4f60-a9c7-2e3f4a5b6c7d", fixtures.tighten);

    const seedWithProvider = structuredClone(base);
    seedWithProvider.provenance.provider = "fake";
    expectInvalid(validateCard, seedWithProvider, "seed origin with provider fields", {
      path: "/provenance",
      keyword: "oneOf",
    });

    const generatedMissingModel = structuredClone(base);
    generatedMissingModel.provenance = {
      origin: "generated",
      provider: "fake",
      promptVersion: "poc-1",
    };
    expectInvalid(validateCard, generatedMissingModel, "generated without model", {
      path: "/provenance",
      keyword: "oneOf",
    });

    const unknownOrigin = structuredClone(base);
    unknownOrigin.provenance = { origin: "human" };
    expectInvalid(validateCard, unknownOrigin, "unknown origin", {
      path: "/provenance",
      keyword: "oneOf",
    });
  });

  it("rejects a fractional revision: the integer type tests the value, not the spelling", () => {
    const base = seedEnvelope("7d3a9c2e-5b18-4f60-a9c7-2e3f4a5b6c7d", fixtures.tighten);

    // Draft 2020-12 §6.1.1: a number is an instance of "integer" when its
    // mathematical value is integer — so 2e1 and 20 are one and the same revision,
    // and 2^53-1, the largest integer a JavaScript number holds exactly, is a whole
    // number too. Past 2^53 a JS number cannot carry a revision at all, which is
    // why §3 keeps history ids as decimal strings; the JVM test pins
    // 9007199254740993 instead, where raw JSON text makes it exact.
    for (const revision of [1, 3, 2e1, Number.MAX_SAFE_INTEGER]) {
      expectValid(validateCard, { ...base, revision }, `revision ${revision} is a whole number`);
    }
    // 1.5 is not: the JVM must reject it too rather than truncate it to 1, which
    // is what its stock long reader did. (Its CardValidationTest also pins
    // 1.0000000000000001, which only exact decimal text can tell apart from 1.0 —
    // a JavaScript number cannot even hold the difference.)
    for (const revision of [1.5, 0.5, 2.5, -1.5, "1", "", true, null]) {
      expectInvalid(validateCard, { ...base, revision }, `revision ${JSON.stringify(revision)}`, {
        path: "/revision",
        keyword: "type",
      });
    }
    expectInvalid(validateCard, { ...base, revision: 0 }, "revision 0 is below the minimum", {
      path: "/revision",
      keyword: "minimum",
    });
    expectInvalid(validateCard, { ...base, revision: -1 }, "a negative revision is below the minimum", {
      path: "/revision",
      keyword: "minimum",
    });
  });

  it("rejects unknown properties, wrong order, and bad ids on one-shot payloads", () => {
    const requestExtra = structuredClone(request);
    requestExtra.sense = "literal";
    expectInvalid(validateWire.lookupRequest, requestExtra, "unknown request property", {
      path: "",
      keyword: "additionalProperties",
    });

    const requestOrder = structuredClone(request);
    requestOrder.targetLanguages = ["en", "de"];
    expectInvalid(validateWire.lookupRequest, requestOrder, "request target order", {
      path: "/targetLanguages/0",
      keyword: "const",
    });

    const historyNumberId = structuredClone(historyPage);
    historyNumberId.items[0].id = 9007199254740997; // the same id as a JSON number, and not even exact
    expectInvalid(validateWire.historyPage, historyNumberId, "numeric history id", {
      path: "/items/0/id",
      keyword: "type",
    });

    const errorUnknownCode = structuredClone(envelopeError);
    errorUnknownCode.code = "internal_error";
    expectInvalid(validateWire.envelopeError, errorUnknownCode, "unknown envelope code", {
      path: "/code",
      keyword: "enum",
    });

    const generatedWrongServedFrom = structuredClone(generatedComplete);
    generatedWrongServedFrom.servedFrom = "cache";
    expectInvalid(validateWire.complete, generatedWrongServedFrom, "unknown servedFrom", {
      path: "/servedFrom",
      keyword: "enum",
    });
  });

  it("flags invariants beyond structural validation that the schema alone misses", () => {
    const blank = structuredClone(fixtures.fake);
    blank.meaning = "   ";
    expectValid(validateCardContent, blank, "schema alone accepts a whitespace-only meaning");
    assert.ok(
      invariantViolations(blank).some((v) => v.startsWith("meaning:")),
      "normalized-empty invariant must reject a whitespace-only meaning",
    );

    const cp = (...codes) => String.fromCodePoint(...codes);
    const control = structuredClone(fixtures.fake);
    control.targets[0].variants[0].example = `Zeile eins${cp(0x0001)}Zeile zwei`;
    expectValid(validateCardContent, control, "schema alone accepts a control character");
    assert.ok(
      invariantViolations(control).some((v) => v.includes("control characters")),
      "control-character invariant must reject a C0 control character inside a single-line field",
    );

    const c1 = structuredClone(fixtures.fake);
    c1.meaning = `To blow up${cp(0x009f)}a trivial matter.`;
    assert.ok(
      invariantViolations(c1).some((v) => v.startsWith("meaning:") && v.includes("control characters")),
      "a C1 control character such as U+009F must be rejected too",
    );

    const nel = structuredClone(fixtures.fake);
    nel.meaning = `To blow up${cp(0x0085)}a trivial matter.`;
    assert.ok(
      invariantViolations(nel).some((v) => v.startsWith("meaning:") && v.includes("control characters")),
      "U+0085 NEL is a C1 control character and must be rejected even though it is also White_Space",
    );
  });

  it("catches duplicate variants that differ only by case, whitespace or combining marks", () => {
    const cp = (...codes) => String.fromCodePoint(...codes);
    const cases = [
      ["case", 1, 1, (variants) => variants[0].phrase.toUpperCase()],
      ["NBSP between words", 1, 2, (variants) => variants[0].phrase.replace(/ /gu, cp(0x00a0))],
      ["combining marks", 0, 2, (variants) => variants[0].phrase.normalize("NFD")],
      ["U+0085 NEL between words", 0, 1, (variants) => variants[0].phrase.replace(/ /gu, cp(0x0085))],
    ];

    for (const [label, targetIndex, dupIndex, makeDuplicate] of cases) {
      const mutated = structuredClone(fixtures.fake);
      const target = mutated.targets[targetIndex];
      target.variants[dupIndex].phrase = makeDuplicate(target.variants);
      expectValid(validateCardContent, mutated, `${label}: the schema shape is unchanged`);
      assert.notEqual(
        target.variants[dupIndex].phrase,
        target.variants[0].phrase,
        `${label}: the duplicate must not be a byte-identical copy, or this case proves nothing`,
      );
      const expected = new RegExp(
        `variants\\[${dupIndex}\\] duplicates the normalized phrase of variants\\[0\\]`,
      );
      const violations = invariantViolations(mutated);
      assert.ok(
        violations.some((v) => expected.test(v)),
        `${label}: must flag variants[${dupIndex}] as a normalized duplicate of variants[0], got ${JSON.stringify(violations, null, 2)}`,
      );
    }

    const warningDup = structuredClone(fixtures.dirty);
    warningDup.targets[0].warnings[0].phrase = warningDup.targets[0].variants[0].phrase.normalize("NFD");
    assert.notEqual(
      warningDup.targets[0].warnings[0].phrase,
      warningDup.targets[0].variants[0].phrase,
      "the warning duplicate must differ byte-wise from the ranked variant it repeats",
    );
    assert.ok(
      invariantViolations(warningDup).some((v) => /warnings\[0\] duplicates/.test(v)),
      "a warning may not duplicate a ranked variant phrase",
    );
  });
});
