// Contract tests for the MVP lookup job stream fixtures (#356): the three
// job streams and the queued status document under contract/fixtures/mvp/,
// plus the shared wire-shape changes those fixtures enforce
// (docs/plan/mvp-lookup-job-contract.md §3–§5, §9).
//
// Runs offline with `npm --prefix contract test` on Node 24: Ajv compiles
// the shared wire schemas of contract/wire-schemas.mjs synchronously — no
// network, no database, no provider. The job streams carry "id:" lines,
// which contract.test.mjs's checker rejects in fixtures/wire/; that is why
// the job fixtures live in their own folder and are parsed here with a
// parser that expects exactly one id: line per frame.
//
// What is enforced here:
// - AC1: each job stream carries exactly the event order and consecutive
//   ids (1, 2, 3 ... with no gap) the ticket's Interfaces section lists,
//   one terminal event last, LF line ends without a BOM, one blank line
//   after every frame, and the preview, complete and lookup_error data
//   lines are byte-identical to the fixtures/wire/ frames they mirror;
// - AC2: job-submit.json is the queued status document of the streamed
//   job — its jobId equals the accepted jobId of all three streams;
// - AC3: accepted validates with exactly one of requestId or jobId, and
//   is rejected with both or neither;
// - AC4: lookup_error validates with code provider_uncertain;
// - AC5: the error envelope validates with code lookup_in_progress with
//   and without a jobId, and stays closed.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import AjvModule from "ajv/dist/2020.js";
import addFormatsModule from "ajv-formats";

import { EVENT_SCHEMAS, WIRE_SCHEMAS } from "../wire-schemas.mjs";

const Ajv2020 = AjvModule.default ?? AjvModule;
const addFormats = addFormatsModule.default ?? addFormatsModule;

const here = path.dirname(fileURLToPath(import.meta.url));
const contractDir = path.resolve(here, "..");

const readBytes = (rel) => readFileSync(path.join(contractDir, rel));
const readJson = (rel) => JSON.parse(readBytes(rel).toString("utf8"));

// Synchronous Ajv: both published schema documents are registered by their
// $id before any wire schema is compiled, so the $ref targets inside the
// preview and complete envelopes resolve; an unresolvable $ref fails
// compilation outright instead of being silently ignored (as in
// contract.test.mjs).
const ajv = new Ajv2020({ strict: true });
addFormats(ajv);
ajv.addSchema(readJson("card-content.schema.json"));
ajv.addSchema(readJson("card.schema.json"));

const validateWire = Object.fromEntries(
  Object.entries(WIRE_SCHEMAS).map(([name, schema]) => [name, ajv.compile(schema)]),
);

const JOB_ID = "0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4";
const REQUEST_ID = "a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27";
const BOM_BYTES = Buffer.from([0xef, 0xbb, 0xbf]);
const TERMINAL_EVENTS = new Set(["complete", "lookup_error"]);

// The ticket's Interfaces section: the exact event sequence of each job
// stream, the progress phase of each progress frame (null elsewhere), and
// the wire-fixture frames whose data lines the job stream must reproduce
// byte for byte.
const JOB_STREAMS = {
  "fixtures/mvp/job-generated.sse": {
    events: [
      "accepted",
      "progress",
      "preview",
      "progress",
      "progress",
      "progress",
      "complete",
    ],
    phases: [null, "generating", null, "validating", "ranking", "persisting", null],
    mirrors: [
      ["fixtures/wire/generated.sse", "preview"],
      ["fixtures/wire/generated.sse", "complete"],
    ],
  },
  "fixtures/mvp/job-stored.sse": {
    events: ["accepted", "progress", "complete"],
    phases: [null, "stored_match", null],
    mirrors: [["fixtures/wire/stored.sse", "complete"]],
  },
  "fixtures/mvp/job-error.sse": {
    events: ["accepted", "progress", "lookup_error"],
    phases: [null, "generating", null],
    mirrors: [["fixtures/wire/error.sse", "lookup_error"]],
  },
};

// ---------------------------------------------------------------------------
// SSE framing for the job streams: one "id:" line, one "event:" line and
// one "data:" line, then a blank line. ": " lines are comments and never
// open a frame. Any other field name is recorded so the frame-shape check
// below fails on it.
// ---------------------------------------------------------------------------

function parseFrames(text) {
  const lines = text.split("\n");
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
      continue;
    }
    if (line.startsWith(":")) {
      if (open) open.commentLines += 1;
      continue;
    }
    const colon = line.indexOf(":");
    const field = colon === -1 ? line : line.slice(0, colon);
    let value = colon === -1 ? "" : line.slice(colon + 1);
    if (value.startsWith(" ")) value = value.slice(1); // one optional leading space
    open ??= { ids: [], events: [], dataLines: [], rawDataLines: [], otherFieldNames: [], commentLines: 0, terminated: false };
    if (field === "id") open.ids.push(value);
    else if (field === "event") open.events.push(value);
    else if (field === "data") {
      open.dataLines.push(value); // the field value, for parsing
      open.rawDataLines.push(line); // the whole line, for byte comparisons
    } else open.otherFieldNames.push(field === "" ? line : field);
  }
  return frames; // a frame still open at EOF keeps terminated: false
}

/** The single data: line of the one frame of `rel` carrying `event`. */
function wireDataLine(rel, event) {
  const text = readBytes(rel).toString("utf8");
  let current = null;
  for (const line of text.split("\n")) {
    if (line.startsWith("event:")) current = line.slice("event:".length).trim();
    else if (line.startsWith("data:") && current === event) return line;
  }
  assert.fail(`${rel} carries a ${event} frame`);
}

function loadJobStream(rel, spec) {
  const bytes = readBytes(rel);
  const raw = new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  const frames = parseFrames(raw);
  return { rel, bytes, raw, frames, spec };
}

const streams = Object.fromEntries(
  Object.entries(JOB_STREAMS).map(([rel, spec]) => [rel, loadJobStream(rel, spec)]),
);
const jobSubmit = readJson("fixtures/mvp/job-submit.json");

function expectValid(validate, doc, label) {
  const ok = validate(doc);
  const errors = ok ? [] : [...validate.errors];
  assert.ok(ok, `${label}: expected valid, got ${JSON.stringify(errors, null, 2)}`);
}

function expectInvalid(validate, doc, label) {
  const ok = validate(doc);
  assert.ok(!ok, `${label}: expected validation to fail but it passed`);
  assert.ok([...validate.errors].length > 0, `${label}: expected at least one error`);
}

// ---------------------------------------------------------------------------
// AC1: event order, consecutive ids, frame rules, byte-identical mirrors.
// ---------------------------------------------------------------------------

describe("job stream fixtures (AC1)", () => {
  it("progress is not a contract event name: clients skip unknown event names", () => {
    assert.ok(
      !Object.hasOwn(EVENT_SCHEMAS, "progress"),
      "progress must stay out of EVENT_SCHEMAS; the clients skip unknown event names",
    );
    assert.deepEqual(Object.keys(EVENT_SCHEMAS).sort(), [
      "accepted",
      "complete",
      "lookup_error",
      "preview",
    ]);
  });

  for (const [rel, stream] of Object.entries(streams)) {
    const { bytes, raw, frames, spec } = stream;

    it(`${rel}: bytes are BOM-free, LF-ended UTF-8 and end with a blank line`, () => {
      assert.ok(!bytes.subarray(0, BOM_BYTES.length).equals(BOM_BYTES), `${rel}: no byte-order mark`);
      assert.ok(!raw.includes("\r"), `${rel}: line ends must be plain LF`);
      assert.ok(raw.endsWith("\n\n"), `${rel}: the final frame must be closed by a blank line`);
      assert.ok(
        Buffer.from(raw, "utf8").equals(bytes),
        `${rel}: the decoded text must re-encode to the file's exact bytes`,
      );
    });

    it(`${rel}: carries exactly the event order and consecutive ids 1..${spec.events.length}`, () => {
      assert.equal(frames.length, spec.events.length, `${rel}: one frame per listed event`);
      frames.forEach((frame, index) => {
        const where = `${rel} frame ${index + 1}`;
        assert.equal(frame.ids.length, 1, `${where}: exactly one id: line`);
        assert.equal(frame.ids[0], String(index + 1), `${where}: id must be ${index + 1}, no gap`);
        assert.equal(frame.events.length, 1, `${where}: exactly one event: line`);
        assert.equal(frame.dataLines.length, 1, `${where}: exactly one data: line`);
        assert.deepEqual(frame.otherFieldNames, [], `${where}: no fields beyond id, event and data`);
        assert.equal(frame.terminated, true, `${where}: closed by a blank line`);
      });
      assert.deepEqual(
        frames.map((frame) => frame.events[0]),
        spec.events,
        `${rel}: event order`,
      );
    });

    it(`${rel}: has exactly one terminal event and it is last`, () => {
      const names = frames.map((frame) => frame.events[0]);
      const terminals = names.filter((name) => TERMINAL_EVENTS.has(name));
      assert.equal(terminals.length, 1, `${rel}: exactly one terminal event`);
      assert.equal(names.at(-1), terminals[0], `${rel}: the terminal event must be the last frame`);
      assert.equal(names[0], "accepted", `${rel}: accepted must open the stream`);
    });

    it(`${rel}: the accepted frame carries the job's jobId and validates`, () => {
      const frame = frames[0];
      assert.equal(
        frame.rawDataLines[0],
        `data: {"jobId":"${JOB_ID}"}`,
        `${rel}: the accepted data line is the ticket's exact payload`,
      );
      const payload = JSON.parse(frame.dataLines[0]);
      assert.deepEqual(payload, { jobId: JOB_ID }, `${rel}: accepted data`);
      expectValid(validateWire.accepted, payload, `${rel} accepted data`);
    });

    it(`${rel}: every progress frame carries the listed phase and attempt 1`, () => {
      frames.forEach((frame, index) => {
        if (frame.events[0] !== "progress") return;
        const payload = JSON.parse(frame.dataLines[0]);
        assert.deepEqual(
          payload,
          { phase: spec.phases[index], attempt: 1 },
          `${rel} frame ${index + 1}: the progress payload`,
        );
      });
    });

    it(`${rel}: every contract-event payload validates against the shared wire schema`, () => {
      for (const [index, frame] of frames.entries()) {
        const event = frame.events[0];
        if (!Object.hasOwn(EVENT_SCHEMAS, event)) continue; // progress: skipped by clients
        const payload = JSON.parse(frame.dataLines[0]);
        expectValid(
          validateWire[EVENT_SCHEMAS[event]],
          payload,
          `${rel} frame ${index + 1} (${event}) data`,
        );
      }
    });

    it(`${rel}: the mirrored data lines are byte-identical to the wire fixtures`, () => {
      spec.mirrors.forEach(([mirrorRel, event], mirrorIndex) => {
        const frameIndex = frames.findIndex((frame, index) => frame.events[0] === event);
        assert.ok(frameIndex >= 0, `${rel}: carries a ${event} frame`);
        assert.equal(
          frames[frameIndex].rawDataLines[0],
          wireDataLine(mirrorRel, event),
          `${rel} ${event} data line (mirror ${mirrorIndex + 1}): byte-identical to ${mirrorRel}`,
        );
      });
    });
  }

  it("the three streams share one jobId and it differs from the wire streams' requestIds", () => {
    for (const stream of Object.values(streams)) {
      const payload = JSON.parse(stream.frames[0].dataLines[0]);
      assert.equal(payload.jobId, JOB_ID, `${stream.rel}: the streamed job's id`);
      assert.ok(!("requestId" in payload), `${stream.rel}: a job stream never sends requestId`);
    }
  });
});

// ---------------------------------------------------------------------------
// AC2: job-submit.json is the queued status document of the streamed job.
// ---------------------------------------------------------------------------

describe("job-submit.json (AC2)", () => {
  const UTC_RE =
    /^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\.[0-9]{1,9})?Z$/;

  it("is the queued status document whose jobId equals the accepted jobId of all three streams", () => {
    assert.deepEqual(Object.keys(jobSubmit).sort(), [
      "attempt",
      "createdAt",
      "error",
      "jobId",
      "result",
      "status",
      "terminalAt",
      "updatedAt",
    ]);
    assert.equal(jobSubmit.jobId, JOB_ID);
    for (const stream of Object.values(streams)) {
      const payload = JSON.parse(stream.frames[0].dataLines[0]);
      assert.equal(
        payload.jobId,
        jobSubmit.jobId,
        `${stream.rel}: the accepted jobId equals job-submit.json's jobId`,
      );
    }
  });

  it("is a queued, non-terminal document with canonical UTC timestamps", () => {
    assert.equal(jobSubmit.status, "queued");
    assert.ok(["queued", "running", "completed", "failed"].includes(jobSubmit.status));
    assert.equal(jobSubmit.attempt, 0, "a freshly submitted job has not been claimed yet");
    assert.match(jobSubmit.createdAt, UTC_RE, "createdAt is canonical UTC");
    assert.match(jobSubmit.updatedAt, UTC_RE, "updatedAt is canonical UTC");
    assert.equal(jobSubmit.terminalAt, null, "a queued job has no terminal instant");
    assert.equal(jobSubmit.result, null, "a queued job has no result yet");
    assert.equal(jobSubmit.error, null, "a queued job has no error yet");
  });
});

// ---------------------------------------------------------------------------
// AC3: accepted takes exactly one of requestId and jobId.
// ---------------------------------------------------------------------------

describe("accepted: exactly one of requestId and jobId (AC3)", () => {
  const validate = validateWire.accepted;

  it("validates with requestId alone (the old request stream) or jobId alone (a job stream)", () => {
    expectValid(validate, { requestId: REQUEST_ID }, "the old request stream's accepted payload");
    expectValid(validate, { jobId: JOB_ID }, "the job stream's accepted payload");
  });

  it("is rejected with both keys or with neither", () => {
    expectInvalid(validate, { requestId: REQUEST_ID, jobId: JOB_ID }, "both requestId and jobId");
    expectInvalid(validate, {}, "neither requestId nor jobId");
  });

  it("is rejected when the id is not a UUID or a key is unknown (both objects stay closed)", () => {
    expectInvalid(validate, { jobId: "0f6c1c2b" }, "a non-UUID jobId");
    expectInvalid(validate, { requestId: "requestId" }, "a non-UUID requestId");
    expectInvalid(validate, { jobId: JOB_ID, extra: 1 }, "an unknown property next to jobId");
  });
});

// ---------------------------------------------------------------------------
// AC4: lookup_error takes provider_uncertain.
// ---------------------------------------------------------------------------

describe("lookup_error takes provider_uncertain (AC4)", () => {
  it("validates with code provider_uncertain and retryable true", () => {
    expectValid(
      validateWire.lookupError,
      {
        code: "provider_uncertain",
        message: "The lookup provider's outcome is unknown. Resubmit the lookup with a new Idempotency-Key.",
        retryable: true,
      },
      "the §7 crash-matrix provider_uncertain envelope",
    );
    assert.ok(
      WIRE_SCHEMAS.lookupError.properties.code.enum.includes("provider_uncertain"),
      "provider_uncertain must sit in the lookupError code enum",
    );
  });

  it("rejects an unknown code, so the enum is the fixed vocabulary", () => {
    expectInvalid(
      validateWire.lookupError,
      { code: "provider_gone", message: "Unknown.", retryable: false },
      "a code outside the enum",
    );
  });
});

// ---------------------------------------------------------------------------
// AC5: the error envelope takes lookup_in_progress with an optional jobId.
// ---------------------------------------------------------------------------

describe("envelopeError takes lookup_in_progress with an optional jobId (AC5)", () => {
  const validate = validateWire.envelopeError;
  const base = {
    code: "lookup_in_progress",
    message: "A lookup job for this phrase is already running.",
    retryable: true,
  };

  it("validates with the ticket's example and without a jobId", () => {
    expectValid(validate, { ...base, jobId: JOB_ID }, "the ticket's §3 example with jobId");
    expectValid(validate, { ...base }, "the other-device-token §3 example without jobId");
  });

  it("rejects a non-UUID jobId and keeps the object closed", () => {
    expectInvalid(validate, { ...base, jobId: "not-a-uuid" }, "a non-UUID jobId");
    expectInvalid(validate, { ...base, jobId: JOB_ID, extra: 1 }, "an unknown property");
  });

  it("still rejects an unknown code, so the added code is not an open enum", () => {
    expectInvalid(validate, { ...base, code: "job_expired" }, "a code outside the enum");
  });
});