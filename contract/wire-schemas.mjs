// The shared PhraseMatch wire schemas (poc-plan §4) — a single source of
// truth that contract/tests/contract.test.mjs compiles with Ajv and
// web/generate-schemas.mjs embeds into web/schemas.gen.mjs for the browser
// client. Both import this module; neither parses declarations out of the
// other's files (T-003b).
//
// Data-only: no logic, no I/O. The $ref targets are the two published schema
// documents (card.schema.json, card-content.schema.json), which the consumers
// register by their $id, so a reference that does not resolve fails
// compilation outright instead of being silently ignored.

export const CONTENT_ID = "https://schema.phrasematch.local/contract/card-content.schema.json";
export const CARD_ID = "https://schema.phrasematch.local/contract/card.schema.json";

const UUID_PATTERN = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$";
const DECIMAL_PATTERN = "^[0-9]+$";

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
// calendar validity, which the pattern alone does not check. This is the same
// rule card.schema.json carries as its $defs/utcDateTime def, and the contract
// tests pin the two patterns to be identical.
const UTC_DATE_TIME_PATTERN =
  "^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\\.[0-9]{1,9})?Z$";

const utcDateTime = { type: "string", format: "date-time", pattern: UTC_DATE_TIME_PATTERN };

const noteRef = { $ref: `${CONTENT_ID}#/$defs/note` };
const variantRef = { $ref: `${CONTENT_ID}#/$defs/variant` };
const uuidString = { type: "string", pattern: UUID_PATTERN };
const decimalString = { type: "string", pattern: DECIMAL_PATTERN };

// The wire event and payload shapes. poc-plan §4 defines them in prose;
// card.schema.json and card-content.schema.json are the only published schema
// documents, so these live here as shared data rather than as extra schema
// files.
export const WIRE_SCHEMAS = {
  lookupRequest: {
    type: "object",
    additionalProperties: false,
    required: ["phrase", "sourceLanguage", "targetLanguages"],
    properties: {
      phrase: { type: "string", minLength: 1, maxLength: 160 },
      sourceLanguage: { type: "string", const: "ru" },
      targetLanguages: {
        type: "array",
        minItems: 2,
        prefixItems: [
          { type: "string", const: "de" },
          { type: "string", const: "en" },
        ],
        items: false,
      },
    },
  },
  // The lookup job contract (docs/plan/mvp-lookup-job-contract.md §5) replaces
  // the request-tied requestId with the durable jobId, but the old request
  // stream keeps sending requestId: accepted is closed to exactly one of the
  // two, so a stream can never carry both or neither.
  accepted: {
    oneOf: [
      {
        type: "object",
        additionalProperties: false,
        required: ["requestId"],
        properties: { requestId: uuidString },
      },
      {
        type: "object",
        additionalProperties: false,
        required: ["jobId"],
        properties: { jobId: uuidString },
      },
    ],
  },
  preview: {
    type: "object",
    additionalProperties: false,
    required: ["meaning", "language", "variant"],
    properties: {
      meaning: noteRef,
      language: { type: "string", enum: ["de", "en"] },
      variant: variantRef,
    },
  },
  complete: {
    type: "object",
    additionalProperties: false,
    required: ["card", "servedFrom"],
    properties: {
      card: { $ref: CARD_ID },
      servedFrom: { type: "string", enum: ["stored", "generated"] },
    },
  },
  lookupError: {
    type: "object",
    additionalProperties: false,
    required: ["code", "message", "retryable"],
    properties: {
      code: {
        type: "string",
        enum: [
          "unsupported_phrase",
          "invalid_provider_output",
          "lookup_in_progress",
          "busy",
          "provider_timeout",
          "provider_unavailable",
          "storage_failure",
          "provider_uncertain",
        ],
      },
      message: { type: "string", minLength: 1, maxLength: 500 },
      retryable: { type: "boolean" },
    },
  },
  envelopeError: {
    type: "object",
    additionalProperties: false,
    required: ["code", "message", "retryable"],
    properties: {
      code: {
        type: "string",
        enum: [
          "invalid_request",
          "forbidden_origin",
          "not_found",
          "stale_revision",
          "payload_too_large",
          "unsupported_media_type",
          "precondition_required",
          "busy",
          "storage_failure",
          "lookup_in_progress",
        ],
      },
      message: { type: "string", minLength: 1, maxLength: 500 },
      retryable: { type: "boolean" },
      // Optional, and only meaningful with code "lookup_in_progress": the
      // active job's id, present only when that job belongs to the caller's
      // own device token (mvp-lookup-job-contract §3, §8). The object stays
      // closed; jobId is optional, so the envelope validates with and
      // without it.
      jobId: uuidString,
    },
  },
  historyPage: {
    type: "object",
    additionalProperties: false,
    required: ["items", "nextBefore"],
    properties: {
      items: {
        type: "array",
        items: {
          type: "object",
          additionalProperties: false,
          required: ["id", "cardId", "phrase", "sourceLanguage", "lookedUpAt", "outcome"],
          properties: {
            id: decimalString,
            cardId: { type: ["string", "null"], pattern: UUID_PATTERN },
            phrase: { type: "string", minLength: 1, maxLength: 160 },
            sourceLanguage: { type: ["string", "null"] },
            lookedUpAt: utcDateTime,
            outcome: {
              type: "string",
              enum: [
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
              ],
            },
          },
        },
      },
      nextBefore: { type: ["string", "null"], pattern: DECIMAL_PATTERN },
    },
  },
};

// Maps an SSE event name to its wire schema key. Consumers must look names up
// with own-property checks only (Object.hasOwn): a plain `name in EVENT_SCHEMAS`
// or `EVENT_SCHEMAS[name]` answers for inherited Object.prototype members such
// as "constructor", "toString" and "__proto__", which are not contract events.
export const EVENT_SCHEMAS = {
  accepted: "accepted",
  preview: "preview",
  complete: "complete",
  lookup_error: "lookupError",
};
