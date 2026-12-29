package dev.phrasematch.android.contract

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonDecoder
import java.math.BigDecimal

// The single strict JSON surface for the typed wire models (GH-58/2).
//
// Strictness comes from the configuration below plus WireValidation: unknown
// properties are rejected, a missing required property — including a required
// nullable one such as HistoryPage.nextBefore — is rejected, and every
// structural rule from contract/wire-schemas.mjs and the two card schema
// documents is enforced after decoding. encodeDefaults makes encoded requests
// carry all three lookup fields explicitly instead of relying on Kotlin
// defaults at the receiver. Timestamps are never parsed into instant types:
// they travel and are stored as the exact strings the contract sends.

/** Encode/decode boundary for the shared contract wire objects. */
object WireJson {

    private val json = Json {
        // Unknown properties are contract violations, not forward-compatible
        // extras inside known objects (forward compatibility is reserved for
        // unknown SSE event *names*, handled by decodeEvent).
        ignoreUnknownKeys = false
        // A required nullable property must be present; only an explicit null
        // satisfies it.
        explicitNulls = true
        // No quotes around numbers, no lenient escapes, no single quotes.
        isLenient = false
        // Every property is written, even when it equals its Kotlin default,
        // so encoded requests explicitly carry all three fields.
        encodeDefaults = true
    }

    // The accepted event is closed to exactly one of the two identifiers
    // (contract/wire-schemas.mjs `accepted.oneOf`): the request stream's
    // requestId and the durable job contract's jobId (mvp-lookup-job-contract
    // §5). Both absent or both present is a violation, never a default.
    @Serializable
    internal data class AcceptedPayload(val requestId: String? = null, val jobId: String? = null)

    // The job submit's 2xx status document (mvp-lookup-job-contract §3, §4):
    // the client uses jobId alone, so the decode is lenient about the document's
    // other members, where every other decode here is strict.
    @Serializable
    internal data class JobSubmitPayload(val jobId: String)

    // kotlinx.serialization's Json decoders accept string-quoted numbers and
    // booleans for primitive fields, and no Json {} flag disables that. The
    // contract types these fields strictly, so a quoted primitive is a type
    // error; the two serializers below restore that strictness.

    // Standard JSON number syntax (no leading plus, no leading-zero
    // integers, at least one fraction or exponent digit when present).
    private val JSON_NUMBER_REGEX =
        Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    private val LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE)
    private val LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE)

    /** Long that must arrive as an unquoted integral JSON number. card.schema.json
     *  types revision "integer", which accepts any number with a zero fractional
     *  part — 1.0 and 2e1 included — so the digit-only token check that would
     *  reject them is replaced by exact decimal-to-Long conversion, following
     *  the backend's contract decoder: the magnitude is compared against the
     *  Long bounds before conversion (a BigDecimal comparison reads the
     *  precision and scale without writing the digits out), and
     *  longValueExact() then refuses a nonzero fraction in one step. */
    internal object StrictLongSerializer : KSerializer<Long> {
        override val descriptor: SerialDescriptor =
            PrimitiveSerialDescriptor("dev.phrasematch.android.contract.StrictLong", PrimitiveKind.LONG)

        @OptIn(ExperimentalSerializationApi::class)
        override fun deserialize(decoder: Decoder): Long {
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
            val value = try {
                BigDecimal(content)
            } catch (e: NumberFormatException) {
                // A syntactically valid JSON number token whose exponent is
                // outside the range BigDecimal can represent (e.g.
                // 1e2147483649) is still far outside the Long range.
                WireValidation.fail("JSON number out of range, was: $content")
            }
            if (value < LONG_MIN || value > LONG_MAX) {
                WireValidation.fail("JSON number out of Long range, was: $content")
            }
            return try {
                value.longValueExact()
            } catch (e: ArithmeticException) {
                WireValidation.fail("$content is not an integer: the contract's integer type never truncates a fraction")
            }
        }

        override fun serialize(encoder: Encoder, value: Long) {
            encoder.encodeLong(value)
        }
    }

    /** Boolean that must arrive as an unquoted JSON true or false. */
    internal object StrictBooleanSerializer : KSerializer<Boolean> {
        override val descriptor: SerialDescriptor =
            PrimitiveSerialDescriptor("dev.phrasematch.android.contract.StrictBoolean", PrimitiveKind.BOOLEAN)

        @OptIn(ExperimentalSerializationApi::class)
        override fun deserialize(decoder: Decoder): Boolean {
            val element = (decoder as? JsonDecoder ?: WireValidation.fail("expected a JSON decoder"))
                .decodeJsonElement()
            val primitive = element as? JsonPrimitive
                ?: WireValidation.fail("expected a JSON boolean, was: $element")
            if (primitive.isString) {
                WireValidation.fail("expected an unquoted JSON boolean, was the string \"${primitive.content}\"")
            }
            return when (primitive.content) {
                "true" -> true
                "false" -> false
                else -> WireValidation.fail("expected a JSON boolean, was: ${primitive.content}")
            }
        }

        override fun serialize(encoder: Encoder, value: Boolean) {
            encoder.encodeBoolean(value)
        }
    }

    // ---- Encoding ----------------------------------------------------------

    /** Encodes a lookup request as UTF-8 JSON carrying phrase,
     *  sourceLanguage and targetLanguages explicitly. */
    fun encodeLookup(request: LookupRequest): ByteArray {
        WireValidation.validateLookupRequest(request)
        return json.encodeToString(LookupRequest.serializer(), request).toByteArray(Charsets.UTF_8)
    }

    fun encodeContent(content: CardContent): ByteArray {
        WireValidation.validateContent(content)
        return json.encodeToString(CardContent.serializer(), content).toByteArray(Charsets.UTF_8)
    }

    fun encodeCard(card: CardEnvelope): String {
        WireValidation.validateCard(card)
        return json.encodeToString(CardEnvelope.serializer(), card)
    }

    // ---- Decoding ----------------------------------------------------------

    fun decodeLookup(text: String): LookupRequest {
        val request = json.decodeFromString(LookupRequest.serializer(), text)
        WireValidation.validateLookupRequest(request)
        return request
    }

    fun decodeCard(text: String): CardEnvelope {
        val card = json.decodeFromString(CardEnvelope.serializer(), text)
        WireValidation.validateCard(card)
        requireValidContent(card.content)
        return card
    }

    fun decodeContent(text: String): CardContent {
        val content = json.decodeFromString(CardContent.serializer(), text)
        WireValidation.validateContent(content)
        requireValidContent(content)
        return content
    }

    /**
     * The semantic layer behind every content-bearing decode (GH-58/4): a
     * structurally sound document whose text carries control characters, is
     * blank after normalization, is too long in code points, names a wrong
     * language or origin, or holds duplicate and colliding phrases is
     * rejected here too, through the same SerializationException surface as
     * a malformed document. The failure names every offending path and its
     * stable code.
     */
    private fun requireValidContent(content: CardContent) {
        val issues = CardContentValidator.validate(content)
        if (issues.isNotEmpty()) {
            WireValidation.fail(
                "content is semantically invalid: " +
                    issues.joinToString("; ") { "${it.path} (${it.code})" }
            )
        }
    }

    private fun requireValidPreview(preview: PreviewEvent) {
        val issues = CardContentValidator.validatePreview(preview)
        if (issues.isNotEmpty()) {
            WireValidation.fail(
                "preview is semantically invalid: " +
                    issues.joinToString("; ") { "${it.path} (${it.code})" }
            )
        }
    }

    fun decodeHistory(text: String): HistoryPage {
        val page = json.decodeFromString(HistoryPage.serializer(), text)
        WireValidation.validateHistoryPage(page)
        return page
    }

    /** Decodes one SSE frame payload under its event name. Unknown event
     *  names yield null — forward compatibility for events this client does
     *  not know; a known name with a malformed payload still fails. */
    fun decodeEvent(name: String, data: String): LookupEvent? =
        when (name) {
            "accepted" -> {
                val payload = json.decodeFromString(AcceptedPayload.serializer(), data)
                val id = when {
                    payload.requestId != null && payload.jobId != null ->
                        WireValidation.fail("accepted must carry exactly one of requestId or jobId")

                    payload.requestId != null -> payload.requestId
                    payload.jobId != null -> payload.jobId
                    else -> WireValidation.fail("accepted must carry a requestId or a jobId")
                }
                WireValidation.validateRequestId(id)
                LookupEvent.Accepted(id)
            }

            "preview" -> {
                val preview = json.decodeFromString(PreviewEvent.serializer(), data)
                WireValidation.validatePreviewEvent(preview)
                requireValidPreview(preview)
                LookupEvent.Preview(preview)
            }

            "complete" -> {
                val complete = json.decodeFromString(CompleteEvent.serializer(), data)
                WireValidation.validateCompleteEvent(complete)
                requireValidContent(complete.card.content)
                LookupEvent.Complete(complete)
            }

            "lookup_error" -> {
                val error = json.decodeFromString(ApiError.serializer(), data)
                WireValidation.validateApiError(error, WireValidation.LOOKUP_ERROR_CODES)
                LookupEvent.LookupError(error)
            }

            else -> null
        }

    /** Decodes an HTTP API error object, validating its code against
     *  [allowedCodes] — the envelopeError code set by default. The optional
     *  `jobId` member of the envelope (contract/wire-schemas.mjs
     *  envelopeError) is accepted for code `lookup_in_progress` only — the
     *  active job's id, present when that job belongs to the caller's own
     *  device token — validated as a UUID and not carried further: [ApiError]
     *  stays the three-member shape. Any other code carrying `jobId` is a
     *  violation. A caller may widen [allowedCodes] to the history-outcome
     *  set when the route's refusals can carry codes the shared envelope
     *  set does not list (the job submit's `rate_limited`, `unauthorized`
     *  and `idempotency_conflict`). */
    fun decodeError(text: String, allowedCodes: Set<String> = WireValidation.ENVELOPE_ERROR_CODES): ApiError {
        val payload = json.decodeFromString(EnvelopeErrorPayload.serializer(), text)
        val error = ApiError(payload.code, payload.message, payload.retryable)
        WireValidation.validateApiError(error, allowedCodes)
        payload.jobId?.let { jobId ->
            WireValidation.requireOneOf(
                payload.code,
                setOf("lookup_in_progress"),
                "error code carrying a jobId",
            )
            WireValidation.requireUuid(jobId, "lookup_in_progress jobId")
        }
        return error
    }

    /** The payload shape of an HTTP error envelope: the three [ApiError]
     *  members plus the optional `jobId` member only `lookup_in_progress`
     *  may carry. */
    @Serializable
    internal data class EnvelopeErrorPayload(
        val code: String,
        val message: String,
        @Serializable(with = WireJson.StrictBooleanSerializer::class)
        val retryable: Boolean,
        val jobId: String? = null,
    )

    // The job submit's status document is the one document this surface reads
    // leniently: the client uses jobId alone and ignores every other member.
    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    /** Reads the `jobId` of a job submit's 2xx status document
     *  (mvp-lookup-job-contract §3, §4), validated as a UUID. The document's
     *  other members — status, attempt, timestamps, result, error — are the
     *  client's to ignore: a missing or malformed jobId is a violation. */
    fun decodeJobSubmit(text: String): String {
        val payload = lenientJson.decodeFromString(JobSubmitPayload.serializer(), text)
        WireValidation.requireUuid(payload.jobId, "job submit jobId")
        return payload.jobId
    }
}