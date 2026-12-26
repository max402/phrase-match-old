package dev.phrasematch.android.knowledge

import dev.phrasematch.android.contract.WireValidation
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive

// #259: the typed models of the #151 sense-navigation read — the projection
// document `GET /api/v2/senses/{senseId}` answers with, validated by
// contract/mvp/counterpart-projection.schema.json.
//
// The projection is a separate contract from the v1 card, deliberately:
//
// - the counterpart array carries only the requested target language, and
//   array position *is* the rank — the served order, decided by the
//   backend's ranking rule; nothing here reorders or re-derives it;
// - every counterpart carries the stable directed edge it was projected
//   through (assertionId) and the sense that edge points at
//   (targetSenseId): following a counterpart is a new request for that
//   sense id, resolved against that sense's own outgoing assertions;
// - schemaVersion is this contract's version (2 for the #353 shape, which
//   added the requested sense's own revision and gloss) and travels on the
//   wire so a client can tell shapes apart.
//
// Decoding is strict, on the WireJson convention: unknown properties are
// rejected, every key is required, a string-quoted number is a type error,
// and the schema's structural rules (UUID spelling, the fixed de/en target
// pair, the five-counterpart ceiling, the text bounds) are enforced after
// decoding through [WireValidation]. A violated rule throws
// SerializationException, which the client maps to
// [dev.phrasematch.android.network.ClientFailure.InvalidResponse].

/** One ranked counterpart of a [SenseProjection]. [assertionId] is the
 *  stable directed assertion (edge) the counterpart was projected through;
 *  [targetSenseId] is the sense that edge points at — the id a following
 *  navigation request names. */
@Serializable
data class Counterpart(
    val assertionId: String,
    val targetSenseId: String,
    val language: String,
    val displayText: String,
    val gloss: String,
)

/** The versioned projection document served by the #151 route. [revision]
 *  and [gloss] are the requested sense's stored facts (#353): the revision
 *  a proposal's baseRevision is filed against, and the sense's published
 *  one-sentence meaning. [counterparts] are in served rank order — array
 *  position is rank — and an empty array is a valid answer: the stored walk
 *  ran and found no approved counterpart in the requested language. */
@Serializable
data class SenseProjection(
    @Serializable(with = SenseProjectionJson.StrictIntSerializer::class)
    val schemaVersion: Int,
    val senseId: String,
    val targetLanguage: String,
    @Serializable(with = SenseProjectionJson.StrictIntSerializer::class)
    val revision: Int,
    val gloss: String,
    val counterparts: List<Counterpart>,
)

/** The strict JSON surface for the projection contract: decode plus the
 *  structural rules `contract/mvp/counterpart-projection.schema.json`
 *  enforces but kotlinx.serialization cannot express. */
object SenseProjectionJson {

    /** The version of the MVP counterpart-projection contract. Version 2 —
     *  the #353 shape carrying the sense's revision and gloss — is the only
     *  shape the schema admits. */
    const val SCHEMA_VERSION: Int = 2

    // The ranking rule's maximum-variants ceiling: the served list never
    // exceeds it.
    const val MAX_COUNTERPARTS: Int = 5

    // Standard JSON number syntax (no leading plus, no leading-zero
    // integers, at least one fraction or exponent digit when present), as
    // WireJson's strict number checks.
    private val JSON_NUMBER_REGEX =
        Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    private val json = Json {
        // Unknown properties are contract violations inside this document.
        ignoreUnknownKeys = false
        // A required property must be present; only an explicit null
        // satisfies it.
        explicitNulls = true
        // No quotes around numbers, no lenient escapes, no single quotes.
        isLenient = false
    }

    /** Decodes and validates one projection document. */
    fun decode(text: String): SenseProjection {
        val projection = json.decodeFromString(SenseProjection.serializer(), text)
        validate(projection)
        return projection
    }

    /** The schema's structural rules, enforced after decoding: the version
     *  const, UUID spelling on all three ids, the fixed de/en target pair,
     *  the sense revision's minimum, the sense gloss's bound, every
     *  counterpart in the projection's own language, the
     *  five-counterpart ceiling, and the display text and gloss bounds. A
     *  violated rule throws through [WireValidation.fail], the same
     *  SerializationException surface as a malformed document. */
    fun validate(projection: SenseProjection) {
        if (projection.schemaVersion != SCHEMA_VERSION) {
            WireValidation.fail(
                "schemaVersion must be $SCHEMA_VERSION for this contract, was: ${projection.schemaVersion}"
            )
        }
        WireValidation.requireUuid(projection.senseId, "senseId")
        requireTargetLanguage(projection.targetLanguage, "targetLanguage")
        if (projection.revision < 1) {
            WireValidation.fail("revision must be at least 1, was: ${projection.revision}")
        }
        WireValidation.requireNonBlank(projection.gloss, "gloss", WireValidation.NOTE_MAX_LENGTH)
        if (projection.counterparts.size > MAX_COUNTERPARTS) {
            WireValidation.fail(
                "counterparts must have at most $MAX_COUNTERPARTS entries, was: ${projection.counterparts.size}"
            )
        }
        projection.counterparts.forEachIndexed { index, counterpart ->
            val field = "counterparts[$index]"
            WireValidation.requireUuid(counterpart.assertionId, "$field.assertionId")
            WireValidation.requireUuid(counterpart.targetSenseId, "$field.targetSenseId")
            requireTargetLanguage(counterpart.language, "$field.language")
            if (counterpart.language != projection.targetLanguage) {
                WireValidation.fail(
                    "$field.language must equal the projection's targetLanguage " +
                        "\"${projection.targetLanguage}\", was: \"${counterpart.language}\""
                )
            }
            WireValidation.requireNonBlank(counterpart.displayText, "$field.displayText", WireValidation.PHRASE_MAX_LENGTH)
            WireValidation.requireNonBlank(counterpart.gloss, "$field.gloss", WireValidation.NOTE_MAX_LENGTH)
        }
    }

    private fun requireTargetLanguage(language: String, field: String) {
        WireValidation.requireOneOf(language, WireValidation.TARGET_LANGUAGES.toSet(), field)
    }

    /** An integer that must arrive as an unquoted JSON number: the schema
     *  types schemaVersion "integer", and kotlinx' Json decoders accept
     *  string-quoted numbers for primitive fields with no flag to disable
     *  it, so the strictness is restored here exactly as WireJson does for
     *  revision. */
    internal object StrictIntSerializer : KSerializer<Int> {
        override val descriptor: SerialDescriptor =
            PrimitiveSerialDescriptor("dev.phrasematch.android.knowledge.StrictInt", PrimitiveKind.INT)

        @OptIn(ExperimentalSerializationApi::class)
        override fun deserialize(decoder: Decoder): Int {
            val element = (decoder as? JsonDecoder ?: WireValidation.fail("expected a JSON decoder"))
                .decodeJsonElement()
            val primitive = element as? JsonPrimitive
                ?: WireValidation.fail("expected a JSON number, was: $element")
            if (primitive.isString) {
                WireValidation.fail("expected an unquoted JSON number, was the string \"${primitive.content}\"")
            }
            val content = primitive.content
            if (!JSON_NUMBER_REGEX.matches(content)) {
                WireValidation.fail("expected a JSON number, was: $content")
            }
            return content.toIntOrNull()
                ?: WireValidation.fail("JSON number outside the Int range, was: $content")
        }

        override fun serialize(encoder: Encoder, value: Int) {
            encoder.encodeInt(value)
        }
    }
}
