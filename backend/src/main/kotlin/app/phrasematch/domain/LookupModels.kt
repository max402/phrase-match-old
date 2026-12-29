package app.phrasematch.domain

import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant
import java.util.UUID

/**
 * A `POST /lookups` body (§4): `{phrase, sourceLanguage:"ru",
 * targetLanguages:["de","en"]}`. The language fields are contract types, so
 * a wrong type or an unknown language label never reaches the validator as a
 * string; what [RequestValidator] still owns is phrase rules (length in code
 * points, control characters, normalization) and the fixed `de, en` order.
 */
data class LookupRequest(
    val phrase: String,
    val sourceLanguage: SourceLanguage,
    val targetLanguages: List<TargetLanguage>,
)

/**
 * The canonical key a card is stored and found under:
 * `(source_language, normalized_phrase)` (§3). Construction through [of]
 * normalizes, so a key cannot exist in a form the store would not match; the
 * display form lives in the card, the submitted spelling in history. The
 * phrase is [PhraseNormalization]'s fully canonical form, final NFC included:
 * spellings that differ only in composition or case — `J` + U+030C and U+01F0,
 * for example — derive one and the same key, and the [init] check is
 * satisfiable because that normalization is idempotent.
 */
data class LookupKey(val sourceLanguage: SourceLanguage, val normalizedPhrase: String) {
    init {
        require(normalizedPhrase.isNotEmpty()) { "normalized phrase must not be empty" }
        require(normalizedPhrase == PhraseNormalization.normalize(normalizedPhrase)) {
            "normalizedPhrase must already be normalized"
        }
    }

    companion object {
        /** Derives the key for [phrase] as submitted under [sourceLanguage]. */
        fun of(sourceLanguage: SourceLanguage, phrase: String): LookupKey =
            LookupKey(sourceLanguage, PhraseNormalization.normalize(phrase))
    }
}

/** First frame of a started stream: the lookup is in progress (§4). */
data class LookupAccepted(val requestId: UUID)

/**
 * The provisional first result of a miss (§4): the interpreted meaning and
 * one ranked target variant with its example, typed exactly like the §3
 * content fields so a client can render it with the same components as the
 * completed card.
 */
data class LookupPreview(
    val meaning: String,
    val language: TargetLanguage,
    val variant: Variant,
)

/** Terminal success frame: the persisted card and what served it (§4). */
data class LookupComplete(val card: Card, val servedFrom: ServedFrom)

/**
 * Terminal failure frame of an open stream (§4), with codes and retry
 * behavior from the plan's table. [retryable] is a wire field, so the type
 * pins it against the code: a `lookup_error` may not claim a retry behavior
 * its code does not carry.
 */
data class LookupStreamError(val code: LookupStreamErrorCode, val message: String, val retryable: Boolean) {
    init {
        require(retryable == code.retryable) {
            "code ${code.wireValue} is ${if (code.retryable) "retryable" else "not retryable"}, so retryable=$retryable contradicts it"
        }
        require(message.isNotBlank()) { "message must not be blank" }
        val length = PhraseNormalization.codePointLength(message)
        require(length in 1..MAX_MESSAGE_CODE_POINTS) {
            "message must be 1-$MAX_MESSAGE_CODE_POINTS characters, got $length"
        }
    }

    companion object {
        private const val MAX_MESSAGE_CODE_POINTS = 500
    }
}

/**
 * Event codes of an open stream (§4). Stream failures have no HTTP status —
 * the stream is already open — so only retry behavior is attached here.
 * `@JsonProperty` fixes the wire spelling, which is the lowercase code name
 * the contract pins.
 */
enum class LookupStreamErrorCode(val wireValue: String, val retryable: Boolean) {
    @JsonProperty("unsupported_phrase")
    UNSUPPORTED_PHRASE("unsupported_phrase", false),

    @JsonProperty("invalid_provider_output")
    INVALID_PROVIDER_OUTPUT("invalid_provider_output", false),

    @JsonProperty("lookup_in_progress")
    LOOKUP_IN_PROGRESS("lookup_in_progress", true),

    @JsonProperty("busy")
    BUSY("busy", true),

    @JsonProperty("provider_timeout")
    PROVIDER_TIMEOUT("provider_timeout", true),

    @JsonProperty("provider_unavailable")
    PROVIDER_UNAVAILABLE("provider_unavailable", true),

    @JsonProperty("storage_failure")
    STORAGE_FAILURE("storage_failure", true),

    /** §7 row 3: a provider call whose outcome is unknown after worker death. */
    @JsonProperty("provider_uncertain")
    PROVIDER_UNCERTAIN("provider_uncertain", true),
    ;
}

/**
 * One history row as it appears on `GET /history` (§4). [id] is the decimal
 * string of a bigint, kept as a string because values above 2^53-1 must not
 * pass through a binary float on their way to a client; [phrase] is the text
 * exactly as submitted, including case and spacing (§3).
 *
 * #399: a refused attempt has no card, so [cardId] is `null` unless
 * [outcome] is `completed`; and [sourceLanguage] is the submitted string
 * when the body carried one — even an unsupported one — and `null` when it
 * was missing or not a string, so the field is a plain string rather than a
 * [SourceLanguage]. Both fields are required on the wire
 * ([JsonProperty] `required`): an explicit `null` is a refusal's shape, a
 * missing field is a partial document.
 */
data class HistoryItem(
    val id: String,
    @param:JsonProperty(required = true)
    val cardId: String?,
    val phrase: String,
    @param:JsonProperty(required = true)
    val sourceLanguage: String?,
    val lookedUpAt: Instant,
    val outcome: String,
) {
    init {
        require(id.matches(DECIMAL)) { "history id must be a decimal string, got $id" }
        require(cardId == null || cardId.matches(UUID_PATTERN)) { "cardId must be a UUID string or null, got $cardId" }
        val length = PhraseNormalization.codePointLength(phrase)
        require(length in 1..MAX_PHRASE_CODE_POINTS) {
            "phrase must be 1-$MAX_PHRASE_CODE_POINTS characters, got $length"
        }
        require(outcome in OUTCOMES) { "outcome must be one of the contract's vocabulary, got $outcome" }
        require((outcome == "completed") == (cardId != null)) {
            "cardId is present exactly when outcome is completed, got outcome $outcome with cardId $cardId"
        }
    }

    companion object {
        private val DECIMAL = Regex("^[0-9]+$")
        private val UUID_PATTERN =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private const val MAX_PHRASE_CODE_POINTS = 160

        /** §3's fixed outcome vocabulary — the V12 CHECK's list. */
        private val OUTCOMES = setOf(
            "completed",
            "invalid_request", "missing_idempotency_key", "unauthorized", "job_unauthorized",
            "lookup_in_progress", "idempotency_conflict", "rate_limited", "busy", "storage_failure",
            "unsupported_phrase", "invalid_provider_output", "provider_timeout",
            "provider_unavailable", "provider_uncertain",
        )
    }
}

/**
 * A page of history (§4): [items] sorted id descending, and [nextBefore] —
 * the last returned id as an exclusive cursor, or `null` at the end. Decimal
 * strings for the same bigint reason as [HistoryItem.id]. `nextBefore` is
 * *always on the wire*: §4 ends history with an explicit `nextBefore: null`,
 * so the field is required on this side too ([JsonProperty] `required`) even
 * though its value may be null — a page that omits it is a partial document,
 * not a page at the end.
 */
data class HistoryPage(
    val items: List<HistoryItem>,
    @param:JsonProperty(required = true)
    val nextBefore: String?,
) {
    init {
        require(nextBefore == null || nextBefore.matches(Regex("^[0-9]+$"))) {
            "nextBefore must be a decimal string or null, got $nextBefore"
        }
    }
}
