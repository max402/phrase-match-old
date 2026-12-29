package dev.phrasematch.android.contract

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Required
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

// Typed wire objects for the shared contract (contract/wire-schemas.mjs and
// the two card schema documents are authoritative for the wire fields). Every
// field is an immutable value; timestamps stay strings exactly as they travel
// on the wire — the client neither parses nor reformats them here, and
// WireJson validates their shape at the decode boundary instead.

/** POST /lookups body and the shared lookup shape: phrase plus the fixed
 *  ru -> de, en language pair. The defaults mirror the contract's const values
 *  for Kotlin construction, but the authoritative lookupRequest schema
 *  requires both keys on the wire — @Required makes their omission a decode
 *  error rather than silently filling the default. */
@Serializable
data class LookupRequest(
    val phrase: String,
    @Required val sourceLanguage: String = "ru",
    @Required val targetLanguages: List<String> = listOf("de", "en"),
)

/** Card wire envelope: GET /cards/{id}, a successful PUT /cards/{id}, and the
 *  card carried by the SSE complete event (card.schema.json). */
@Serializable
data class CardEnvelope(
    val id: String,
    @Serializable(with = WireJson.StrictLongSerializer::class)
    val revision: Long,
    val updatedAt: String,
    @Serializable(with = ProvenanceSerializer::class)
    val provenance: Provenance,
    val content: CardContent,
)

/** Where a card came from. Seed provenance is exactly {"origin":"seed"};
 *  generated provenance additionally carries the provider triple. The wire
 *  discriminator is the "origin" field written by [ProvenanceSerializer] —
 *  deliberately not kotlinx' @JsonClassDiscriminator, so the encoded object
 *  stays exactly the published shape with no extra "type" key. */
sealed interface Provenance {
    data object Seed : Provenance

    data class Generated(
        val provider: String,
        val model: String,
        val promptVersion: String,
    ) : Provenance
}

/** Card content shared by provider final output, persisted content and PUT
 *  bodies (card-content.schema.json). */
@Serializable
data class CardContent(
    val source: CardSource,
    val meaning: String,
    val targets: List<CardTarget>,
    val usageNotes: List<String>,
    val origin: CardOrigin,
)

@Serializable
data class CardSource(val phrase: String, val language: String)

@Serializable
data class CardTarget(
    val language: String,
    val variants: List<CardVariant>,
    val warnings: List<CardWarning>,
)

@Serializable
data class CardWarning(val phrase: String, val note: String)

@Serializable
data class CardVariant(
    val phrase: String,
    val register: String,
    val closenessNote: String,
    val example: String,
)

@Serializable
data class CardOrigin(val status: String, val note: String)

/** GET /history page. nextBefore is a required nullable decimal-string
 *  cursor: the key must be present, its value may be null on the last page. */
@Serializable
data class HistoryPage(val items: List<HistoryItem>, val nextBefore: String?)

@Serializable
data class HistoryItem(
    val id: String,
    val cardId: String?,
    val phrase: String,
    val sourceLanguage: String?,
    val lookedUpAt: String,
    val outcome: String = "completed",
)

/** Decoded SSE events. Unknown event names map to no event at all:
 *  WireJson.decodeEvent answers null for them (forward compatibility, as the
 *  wire fixtures require). */
sealed interface LookupEvent {
    data class Accepted(val requestId: String) : LookupEvent

    data class Preview(val preview: PreviewEvent) : LookupEvent

    data class Complete(val result: CompleteEvent) : LookupEvent

    data class LookupError(val error: ApiError) : LookupEvent
}

/** preview event payload. */
@Serializable
data class PreviewEvent(
    val meaning: String,
    val language: String,
    val variant: CardVariant,
)

/** complete event payload. */
@Serializable
data class CompleteEvent(val card: CardEnvelope, val servedFrom: String)

/** Accepted error payload (HTTP API errors and lookup_error events share
 *  this shape; WireJson validates the code against the matching set). */
@Serializable
data class ApiError(
    val code: String,
    val message: String,
    @Serializable(with = WireJson.StrictBooleanSerializer::class)
    val retryable: Boolean,
)

/** Explicit serializer for [Provenance]: the "origin" field alone selects
 *  the variant, exactly one of the two published shapes is accepted, and no
 *  Kotlin class discriminator appears on the wire. */
object ProvenanceSerializer : KSerializer<Provenance> {

    private const val INDEX_ORIGIN = 0
    private const val INDEX_PROVIDER = 1
    private const val INDEX_MODEL = 2
    private const val INDEX_PROMPT_VERSION = 3

    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.phrasematch.android.contract.Provenance") {
            element<String>("origin")
            element<String>("provider", isOptional = true)
            element<String>("model", isOptional = true)
            element<String>("promptVersion", isOptional = true)
        }

    override fun serialize(encoder: Encoder, value: Provenance) {
        val composite = encoder.beginStructure(descriptor)
        when (value) {
            is Provenance.Seed -> {
                composite.encodeStringElement(descriptor, INDEX_ORIGIN, "seed")
            }

            is Provenance.Generated -> {
                composite.encodeStringElement(descriptor, INDEX_ORIGIN, "generated")
                composite.encodeStringElement(descriptor, INDEX_PROVIDER, value.provider)
                composite.encodeStringElement(descriptor, INDEX_MODEL, value.model)
                composite.encodeStringElement(descriptor, INDEX_PROMPT_VERSION, value.promptVersion)
            }
        }
        composite.endStructure(descriptor)
    }

    override fun deserialize(decoder: Decoder): Provenance {
        val composite = decoder.beginStructure(descriptor)
        var origin: String? = null
        var provider: String? = null
        var model: String? = null
        var promptVersion: String? = null
        while (true) {
            when (val index = composite.decodeElementIndex(descriptor)) {
                CompositeDecoder.DECODE_DONE -> break

                INDEX_ORIGIN -> {
                    if (origin != null) throw SerializationException("Duplicate provenance field: origin")
                    origin = composite.decodeStringElement(descriptor, INDEX_ORIGIN)
                }

                INDEX_PROVIDER -> {
                    if (provider != null) throw SerializationException("Duplicate provenance field: provider")
                    provider = composite.decodeStringElement(descriptor, INDEX_PROVIDER)
                }

                INDEX_MODEL -> {
                    if (model != null) throw SerializationException("Duplicate provenance field: model")
                    model = composite.decodeStringElement(descriptor, INDEX_MODEL)
                }

                INDEX_PROMPT_VERSION -> {
                    if (promptVersion != null) {
                        throw SerializationException("Duplicate provenance field: promptVersion")
                    }
                    promptVersion = composite.decodeStringElement(descriptor, INDEX_PROMPT_VERSION)
                }

                else -> throw SerializationException("Unexpected provenance field index: $index")
            }
        }
        composite.endStructure(descriptor)

        return when (origin) {
            "seed" -> {
                if (provider != null || model != null || promptVersion != null) {
                    throw SerializationException("Seed provenance carries no provider fields")
                }
                Provenance.Seed
            }

            "generated" -> {
                if (provider == null || model == null || promptVersion == null) {
                    throw SerializationException(
                        "Generated provenance requires provider, model and promptVersion"
                    )
                }
                Provenance.Generated(provider, model, promptVersion)
            }

            null -> throw SerializationException("Provenance requires the origin field")
            else -> throw SerializationException("Provenance origin must be seed or generated, was: $origin")
        }
    }
}