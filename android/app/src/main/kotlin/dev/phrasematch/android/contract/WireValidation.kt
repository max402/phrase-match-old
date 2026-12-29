package dev.phrasematch.android.contract

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import kotlinx.serialization.SerializationException

// Structural wire validation for the typed models: shapes and enumerations the
// JSON schemas enforce but Kotlinx Serialization cannot express (UUID and
// decimal-string patterns, positive revision, calendar-valid UTC timestamps,
// const/enum values). Phrase normalization and the semantic card checks live
// in PhraseKey and CardContentValidator; WireJson runs them after the
// structural checks here on every content-bearing decode. Nothing else in
// this file interprets content.

/** Validation helpers and per-model checks shared by every WireJson decoder.
 *  A violated rule throws [SerializationException], so malformed metadata
 *  fails strict decoding through the same surface as a malformed document. */
object WireValidation {

    // contract/wire-schemas.mjs UUID_PATTERN, unchanged.
    private val UUID_REGEX =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    // contract/wire-schemas.mjs DECIMAL_PATTERN, unchanged.
    private val DECIMAL_REGEX = Regex("^[0-9]+$")

    // The $defs/utcDateTime pattern shared by wire-schemas.mjs and
    // card.schema.json: canonical RFC 3339 UTC — uppercase T, literal Z, an
    // optional fraction of 1 to 9 digits, no numeric offset.
    private val UTC_TIMESTAMP_REGEX =
        Regex(
            "^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])" +
                "T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\\.[0-9]{1,9})?Z$"
        )

    // Calendar validity on top of the pattern: the format keyword in the
    // schemas. STRICT resolution with a proleptic year rejects impossible
    // dates such as 2026-02-30 that the pattern alone lets through. The
    // fraction segment is optional exactly as the pattern's, so canonical
    // whole-second timestamps parse like the backend's CanonicalUtc does.
    private val UTC_TIMESTAMP_FORMATTER: DateTimeFormatter =
        DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd'T'HH:mm:ss")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .appendLiteral('Z')
            .toFormatter()
            .withResolverStyle(ResolverStyle.STRICT)

    // Length bounds from the two schema documents and wire-schemas.mjs.
    const val PHRASE_MAX_LENGTH = 160
    const val NOTE_MAX_LENGTH = 400
    const val REGISTER_MAX_LENGTH = 60
    const val PROVIDER_FIELD_MAX_LENGTH = 120
    const val PROMPT_VERSION_MAX_LENGTH = 60
    const val MESSAGE_MAX_LENGTH = 500
    const val USAGE_NOTES_MAX_ITEMS = 4
    const val TARGET_VARIANTS_MIN_ITEMS = 1
    const val TARGET_VARIANTS_MAX_ITEMS = 3
    const val TARGET_WARNINGS_MAX_ITEMS = 3

    // The lookupError and envelopeError code enums, verbatim.
    val LOOKUP_ERROR_CODES: Set<String> = setOf(
        "unsupported_phrase",
        "invalid_provider_output",
        "lookup_in_progress",
        "busy",
        "provider_timeout",
        "provider_unavailable",
        "storage_failure",
        // GH-285: the durable job contract's terminal failure for a provider
        // call whose outcome is unknown (mvp-lookup-job-contract §7 row 3).
        "provider_uncertain",
    )

    val ENVELOPE_ERROR_CODES: Set<String> = setOf(
        "invalid_request",
        "forbidden_origin",
        "not_found",
        "stale_revision",
        "payload_too_large",
        "unsupported_media_type",
        "precondition_required",
        "busy",
        "storage_failure",
        // GH-299: the exchange's restore offer for an account whose deletion
        // is still inside its recovery window.
        "account_deletion_pending",
        // GH-381: the community routes' missing-terms refusal — an
        // authenticated-surface code, like the entry above; `unauthorized`
        // deliberately stays outside this set.
        "terms_required",
        // GH-285: a submit refused because another job for the same canonical
        // lookup key is queued or running (mvp-lookup-job-contract §3, §8).
        "lookup_in_progress",
    )

    val SERVED_FROM_VALUES: Set<String> = setOf("stored", "generated")

    /** The 15 history outcomes of contract/wire-schemas.mjs' historyPage enum. */
    val HISTORY_OUTCOMES: Set<String> = setOf(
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
    )

    val TARGET_LANGUAGES: List<String> = listOf("de", "en")

    // Shared with CardContentValidator so the semantic layer reports the same
    // status set the structural layer enforces.
    internal val ORIGIN_STATUSES: Set<String> = setOf("imagery", "unknown")

    fun fail(message: String): Nothing = throw SerializationException(message)

    fun requireUuid(value: String, field: String) {
        if (!UUID_REGEX.matches(value)) {
            fail("$field must be a UUID string, was: ${describe(value)}")
        }
    }

    fun requireDecimalString(value: String, field: String) {
        if (!DECIMAL_REGEX.matches(value)) {
            fail("$field must be a decimal string, was: ${describe(value)}")
        }
    }

    fun requirePositiveRevision(revision: Long, field: String) {
        if (revision < 1) {
            fail("$field must be a positive integer, was: $revision")
        }
    }

    fun requireUtcTimestamp(value: String, field: String) {
        if (!UTC_TIMESTAMP_REGEX.matches(value)) {
            fail(
                "$field must be a canonical UTC timestamp " +
                    "(RFC 3339 with uppercase T, Z and 0-9 fractional digits), was: ${describe(value)}"
            )
        }
        try {
            LocalDateTime.parse(value, UTC_TIMESTAMP_FORMATTER)
        } catch (e: java.time.DateTimeException) {
            fail("$field is not a calendar-valid UTC timestamp, was: ${describe(value)}")
        }
    }

    fun requireNonBlank(value: String, field: String, maxLength: Int) {
        if (value.isEmpty()) {
            fail("$field must contain at least one character")
        }
        // The schemas count Unicode code points (maxLength in their
        // definitions), not UTF-16 units: String.length would reject a
        // schema-valid value whose characters include supplementary ones.
        val codePoints = value.codePointCount(0, value.length)
        if (codePoints > maxLength) {
            fail("$field must be at most $maxLength characters, was $codePoints")
        }
    }

    fun requireOneOf(value: String, allowed: Set<String>, field: String) {
        if (value !in allowed) {
            fail("$field must be one of ${allowed.sorted()}, was: ${describe(value)}")
        }
    }

    private fun describe(value: String): String =
        if (value.length <= 60) "\"$value\"" else "\"${value.take(60)}…\""

    // ---- Per-model checks -------------------------------------------------

    fun validateLookupRequest(request: LookupRequest) {
        requireNonBlank(request.phrase, "phrase", PHRASE_MAX_LENGTH)
        if (request.sourceLanguage != "ru") {
            fail("sourceLanguage must be \"ru\", was: ${describe(request.sourceLanguage)}")
        }
        // The schema's prefixItems plus items:false: exactly ["de", "en"].
        if (request.targetLanguages != TARGET_LANGUAGES) {
            fail("targetLanguages must be exactly [\"de\", \"en\"], was: ${request.targetLanguages}")
        }
    }

    fun validateCard(card: CardEnvelope) {
        requireUuid(card.id, "card id")
        requirePositiveRevision(card.revision, "card revision")
        requireUtcTimestamp(card.updatedAt, "card updatedAt")
        validateProvenance(card.provenance)
        validateContent(card.content)
    }

    fun validateProvenance(provenance: Provenance) {
        when (provenance) {
            is Provenance.Seed -> Unit
            is Provenance.Generated -> {
                requireNonBlank(
                    provenance.provider,
                    "provenance provider",
                    PROVIDER_FIELD_MAX_LENGTH,
                )
                requireNonBlank(provenance.model, "provenance model", PROVIDER_FIELD_MAX_LENGTH)
                requireNonBlank(
                    provenance.promptVersion,
                    "provenance promptVersion",
                    PROMPT_VERSION_MAX_LENGTH,
                )
            }
        }
    }

    fun validateContent(content: CardContent) {
        requireNonBlank(content.source.phrase, "content source phrase", PHRASE_MAX_LENGTH)
        if (content.source.language != "ru") {
            fail("content source language must be \"ru\", was: ${describe(content.source.language)}")
        }
        requireNonBlank(content.meaning, "content meaning", NOTE_MAX_LENGTH)

        if (content.targets.size != TARGET_LANGUAGES.size ||
            content.targets.map { it.language } != TARGET_LANGUAGES
        ) {
            fail(
                "content targets must be exactly [de, en] in that order, was: " +
                    content.targets.map { it.language }
            )
        }
        content.targets.forEachIndexed { index, target -> validateTarget(target, "content targets[$index]") }

        if (content.usageNotes.size > USAGE_NOTES_MAX_ITEMS) {
            fail("content usageNotes must have at most $USAGE_NOTES_MAX_ITEMS entries")
        }
        content.usageNotes.forEachIndexed { index, note ->
            requireNonBlank(note, "content usageNotes[$index]", NOTE_MAX_LENGTH)
        }

        requireOneOf(content.origin.status, ORIGIN_STATUSES, "content origin status")
        requireNonBlank(content.origin.note, "content origin note", NOTE_MAX_LENGTH)
    }

    private fun validateTarget(target: CardTarget, field: String) {
        if (target.variants.size !in TARGET_VARIANTS_MIN_ITEMS..TARGET_VARIANTS_MAX_ITEMS) {
            fail(
                "$field.variants must have between $TARGET_VARIANTS_MIN_ITEMS and " +
                    "$TARGET_VARIANTS_MAX_ITEMS entries"
            )
        }
        target.variants.forEachIndexed { index, variant ->
            validateVariant(variant, "$field.variants[$index]")
        }
        if (target.warnings.size > TARGET_WARNINGS_MAX_ITEMS) {
            fail("$field.warnings must have at most $TARGET_WARNINGS_MAX_ITEMS entries")
        }
        target.warnings.forEachIndexed { index, warning ->
            requireNonBlank(warning.phrase, "$field.warnings[$index] phrase", PHRASE_MAX_LENGTH)
            requireNonBlank(warning.note, "$field.warnings[$index] note", NOTE_MAX_LENGTH)
        }
    }

    private fun validateVariant(variant: CardVariant, field: String) {
        requireNonBlank(variant.phrase, "$field phrase", PHRASE_MAX_LENGTH)
        requireNonBlank(variant.register, "$field register", REGISTER_MAX_LENGTH)
        requireNonBlank(variant.closenessNote, "$field closenessNote", NOTE_MAX_LENGTH)
        requireNonBlank(variant.example, "$field example", NOTE_MAX_LENGTH)
    }

    fun validateHistoryPage(page: HistoryPage) {
        page.items.forEachIndexed { index, item -> validateHistoryItem(item, "history items[$index]") }
        page.nextBefore?.let { requireDecimalString(it, "nextBefore") }
    }

    fun validateHistoryItem(item: HistoryItem, field: String) {
        requireDecimalString(item.id, "$field id")
        requireOneOf(item.outcome, HISTORY_OUTCOMES, "$field outcome")
        if (item.outcome == "completed") {
            if (item.cardId == null) fail("$field cardId must be a UUID for a completed item")
            requireUuid(item.cardId, "$field cardId")
            if (item.sourceLanguage != "ru") {
                fail("$field sourceLanguage must be \"ru\" for a completed item, was: ${describe(item.sourceLanguage ?: "")}")
            }
        } else if (item.cardId != null) {
            fail("$field cardId must be null when outcome is ${item.outcome}")
        }
        // Phrase: 1 to 160 code points; blank (spaces only) is allowed.
        if (item.phrase.isEmpty()) {
            fail("$field phrase must contain at least one character")
        }
        val codePoints = item.phrase.codePointCount(0, item.phrase.length)
        if (codePoints > PHRASE_MAX_LENGTH) {
            fail("$field phrase must be at most $PHRASE_MAX_LENGTH characters, was $codePoints")
        }
        requireUtcTimestamp(item.lookedUpAt, "$field lookedUpAt")
    }

    fun validateRequestId(requestId: String) {
        requireUuid(requestId, "accepted requestId")
    }

    fun validatePreviewEvent(event: PreviewEvent) {
        requireNonBlank(event.meaning, "preview meaning", NOTE_MAX_LENGTH)
        requireOneOf(event.language, setOf("de", "en"), "preview language")
        validateVariant(event.variant, "preview variant")
    }

    fun validateCompleteEvent(event: CompleteEvent) {
        validateCard(event.card)
        requireOneOf(event.servedFrom, SERVED_FROM_VALUES, "servedFrom")
    }

    /** Validates an error payload whose code must belong to [codes] — the
     *  lookupError set for SSE lookup_error events, the envelopeError set for
     *  HTTP API errors. */
    fun validateApiError(error: ApiError, codes: Set<String>) {
        requireOneOf(error.code, codes, "error code")
        requireNonBlank(error.message, "error message", MESSAGE_MAX_LENGTH)
    }
}
