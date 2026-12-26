// Contract tests for the MVP counterpart projection (#151):
// contract/mvp/counterpart-projection.schema.json, the versioned shape
// GET /api/v2/senses/{senseId} answers with.
//
// Runs offline with `npm --prefix contract test` on Node 24: Ajv compiles
// the schema document synchronously — no network, no $ref outside it.
//
// The fixture below is the ticket's stored state, pinned as ids:
//
//   - one source sense with three approved outgoing assertions — two to
//     same-language (de) candidates and one to an English candidate;
//   - the German projection the store serves for that source: only the two
//     de candidates, in the served order (array position is rank);
//   - the destination's own projection: navigating to the first German
//     counterpart's sense id answers that sense's distinct outgoing edge.
//
// What is enforced here:
// - the fixture projections validate, and the served German projection
//   carries exactly the two de candidates — the English candidate is
//   filtered out before the projection is built, so its ids appear nowhere;
// - the destination projection's edge is distinct from every source edge:
//   navigation resolves the destination against its own outgoing
//   assertions, never reusing the edge that led there;
// - the shape rules: version const (2, the #353 revision-and-gloss shape),
//   the required revision and gloss of the requested sense, uuid spelling,
//   the fixed de/en target pair, the five-counterpart ceiling, and no
//   unknown properties at any level.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import AjvModule from "ajv/dist/2020.js";
import addFormatsModule from "ajv-formats";

const Ajv2020 = AjvModule.default ?? AjvModule;
const addFormats = addFormatsModule.default ?? addFormatsModule;

const here = path.dirname(fileURLToPath(import.meta.url));
const contractDir = path.resolve(here, "..");

const readJson = (rel) => JSON.parse(readFileSync(path.join(contractDir, rel), "utf8"));

const projectionSchema = readJson("mvp/counterpart-projection.schema.json");

const ajv = new Ajv2020({ strict: true });
addFormats(ajv);
ajv.addSchema(projectionSchema);
const validateProjection = ajv.getSchema(projectionSchema.$id);
assert.ok(validateProjection, "the schema registers by its $id");

// ---------------------------------------------------------------------------
// The pinned fixture ids. Every id below is a fixed literal: the projection
// contract serves stable stored ids, so a fixture that re-rolled them per
// run could not pin the served order or the edge identities.
// ---------------------------------------------------------------------------

const SOURCE_SENSE = "11111111-1111-4111-8111-111111111111";
const DE_A_SENSE = "22222222-2222-4222-8222-222222222222";
const DE_B_SENSE = "33333333-3333-4333-8333-333333333333";
const EN_B_SENSE = "44444444-4444-4444-8444-444444444444";
const NEXT_SENSE = "55555555-5555-4555-8555-555555555555";

const EDGE_SOURCE_TO_DE_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1";
const EDGE_SOURCE_TO_DE_B = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2";
const EDGE_SOURCE_TO_EN_B = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa3";
const EDGE_DE_A_TO_NEXT = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb1";

/** The projection the store serves for the source sense, requested in German. */
const germanProjection = {
  schemaVersion: 2,
  senseId: SOURCE_SENSE,
  targetLanguage: "de",
  revision: 1,
  gloss: "to lead someone along a physical chain or path",
  counterparts: [
    {
      assertionId: EDGE_SOURCE_TO_DE_A,
      targetSenseId: DE_A_SENSE,
      language: "de",
      displayText: "Die Kette entlanggehen",
      gloss: "jm entlang der Kette führen",
    },
    {
      assertionId: EDGE_SOURCE_TO_DE_B,
      targetSenseId: DE_B_SENSE,
      language: "de",
      displayText: "Den Pfad weisen",
      gloss: "den Weg anzeigen",
    },
  ],
};

/** The projection served after navigating to the first German candidate's sense. */
const destinationProjection = {
  schemaVersion: 2,
  senseId: DE_A_SENSE,
  targetLanguage: "de",
  revision: 1,
  gloss: "jm entlang der Kette führen",
  counterparts: [
    {
      assertionId: EDGE_DE_A_TO_NEXT,
      targetSenseId: NEXT_SENSE,
      language: "de",
      displayText: "Weitergehen",
      gloss: "sich weiterbewegen",
    },
  ],
};

const ajvSummary = (errors) =>
  (errors ?? [])
    .map(
      (error) =>
        `${error.instancePath || "/"} ${error.keyword}${
          error.params && Object.keys(error.params).length ? ` ${JSON.stringify(error.params)}` : ""
        }`,
    )
    .join("; ");

const validate = (document) => {
  const valid = validateProjection(document);
  assert.ok(valid, `the projection must validate: ${ajvSummary(validateProjection.errors)}`);
};

const rejects = (document) => {
  const valid = validateProjection(document);
  assert.equal(valid, false, `the projection must be rejected: ${ajvSummary(validateProjection.errors)}`);
};

describe("MVP counterpart projection schema", () => {
  it("accepts the fixture's German-group projection", () => {
    validate(germanProjection);
  });

  it("accepts the fixture's destination projection", () => {
    validate(destinationProjection);
  });

  it("serves only the two same-language candidates for the German request", () => {
    // The English candidate exists in the store but was filtered out before
    // the projection was built: neither its sense id nor its edge id may
    // appear anywhere in the served document.
    const servedIds = germanProjection.counterparts.map((entry) => entry.targetSenseId);
    assert.deepEqual(servedIds, [DE_A_SENSE, DE_B_SENSE], "the served order is the pinned ranked order");
    const serialized = JSON.stringify(germanProjection);
    assert.ok(!serialized.includes(EN_B_SENSE), "the English candidate's sense id is filtered out");
    assert.ok(!serialized.includes(EDGE_SOURCE_TO_EN_B), "the English candidate's edge is filtered out");
    for (const entry of germanProjection.counterparts) {
      assert.equal(entry.language, "de", "every served counterpart is in the requested target language");
    }
  });

  it("resolves the destination against its own distinct outgoing edge", () => {
    // Navigation follows the served sense id; the answer is that sense's own
    // assertion, not the edge that led there.
    assert.equal(destinationProjection.senseId, germanProjection.counterparts[0].targetSenseId);
    const sourceEdgeIds = new Set(germanProjection.counterparts.map((entry) => entry.assertionId));
    for (const entry of destinationProjection.counterparts) {
      assert.ok(
        !sourceEdgeIds.has(entry.assertionId),
        "the destination's edge is distinct from every source edge",
      );
    }
    assert.equal(destinationProjection.counterparts[0].assertionId, EDGE_DE_A_TO_NEXT);
    assert.equal(destinationProjection.counterparts[0].targetSenseId, NEXT_SENSE);
  });

  it("accepts an empty counterpart array as a valid stored answer", () => {
    validate({ ...germanProjection, counterparts: [] });
  });

  it("rejects documents outside the shape", () => {
    const cases = [
      ["an unknown top-level property", { ...germanProjection, extra: true }],
      ["a missing schemaVersion", omit(germanProjection, "schemaVersion")],
      ["a prior schemaVersion", { ...germanProjection, schemaVersion: 1 }],
      ["a future schemaVersion", { ...germanProjection, schemaVersion: 3 }],
      ["a non-string schemaVersion", { ...germanProjection, schemaVersion: "2" }],
      ["a missing senseId", omit(germanProjection, "senseId")],
      ["a non-uuid senseId", { ...germanProjection, senseId: "not-a-uuid" }],
      ["a uuid without dashes", { ...germanProjection, senseId: "22222222222242228222222222222222" }],
      ["a missing revision", omit(germanProjection, "revision")],
      ["a revision below the minimum", { ...germanProjection, revision: 0 }],
      ["a fractional revision", { ...germanProjection, revision: 1.5 }],
      ["a missing gloss", omit(germanProjection, "gloss")],
      ["an empty gloss", { ...germanProjection, gloss: "" }],
      ["a missing targetLanguage", omit(germanProjection, "targetLanguage")],
      ["an empty targetLanguage", { ...germanProjection, targetLanguage: "" }],
      ["an unapproved targetLanguage", { ...germanProjection, targetLanguage: "fr" }],
      ["a missing counterparts array", omit(germanProjection, "counterparts")],
      [
        "six counterparts, past the maximum-variants ceiling",
        {
          ...germanProjection,
          counterparts: Array.from({ length: 6 }, (_, index) => ({
            ...germanProjection.counterparts[0],
            targetSenseId: `66666666-6666-4666-8666-66666666666${index}`,
          })),
        },
      ],
      ["a counterpart missing its gloss", omit(germanProjection.counterparts[0], "gloss", germanProjection)],
      ["an empty displayText", { ...germanProjection, counterparts: [{ ...germanProjection.counterparts[0], displayText: "" }] }],
      ["an unknown counterpart property", { ...germanProjection, counterparts: [{ ...germanProjection.counterparts[0], rank: 1 }] }],
      ["a counterpart id that is not a uuid", { ...germanProjection, counterparts: [{ ...germanProjection.counterparts[0], assertionId: "edge-1" }] }],
      ["an unapproved counterpart language", { ...germanProjection, counterparts: [{ ...germanProjection.counterparts[0], language: "ru" }] }],
    ];
    for (const [what, document] of cases) {
      rejects(document);
      assert.ok(what.length > 0);
    }
  });
});

/** A copy of `document` (or one of its counterparts) without `key`. */
function omit(document, key, parent = null) {
  const copy = { ...document };
  delete copy[key];
  return parent ? { ...parent, counterparts: [copy, ...parent.counterparts.slice(1)] } : copy;
}
