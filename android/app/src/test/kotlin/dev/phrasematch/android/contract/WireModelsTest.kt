package dev.phrasematch.android.contract

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** GH-58/2: strict wire models and codecs for the Android client. Every
 *  acceptance criterion maps to a test here:
 *  - AC1 encoded requests explicitly carry all three fields in UTF-8
 *    (encodedLookupRequest* tests);
 *  - AC2 all original fixtures decode through the shared fixture loader
 *    (allWire* and seed/fake tests);
 *  - AC3 unknown properties, omitted required nullable fields and malformed
 *    metadata fail strict decoding (the *reject* tables);
 *  - AC4 numeric-looking IDs remain strings end to end
 *    (numericLookingIds* tests).
 */
class WireModelsTest {

    // ---- AC1: encoded requests carry all three fields, in UTF-8 -----------

    @Test
    fun encodedLookupRequestCarriesAllThreeFieldsInUtf8() {
        val request = LookupRequest(phrase = "закручивание гаек")
        val bytes = WireJson.encodeLookup(request)
        val text = bytes.toString(Charsets.UTF_8)

        // The phrase survives the UTF-8 round trip byte for byte.
        assertTrue(
            "encoded request must carry the phrase as UTF-8",
            String(bytes, Charsets.UTF_8).contains("закручивание гаек"),
        )

        // All three fields are present explicitly — Kotlin defaults are not
        // relied on at the receiver — and in contract order.
        val obj = Json.parseToJsonElement(text).jsonObject
        assertEquals(
            listOf("phrase", "sourceLanguage", "targetLanguages"),
            obj.keys.toList(),
        )
        assertEquals("закручивание гаек", obj.getValue("phrase").jsonPrimitive.content)
        assertEquals("ru", obj.getValue("sourceLanguage").jsonPrimitive.content)
        assertEquals(
            listOf("de", "en"),
            obj.getValue("targetLanguages").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(request, WireJson.decodeLookup(text))
    }

    @Test
    fun encodedContentAndCardRoundTripThroughTheirDecoders() {
        for (path in listOf("seed/dirty-laundry.json", "seed/tighten-screws.json", "fake/make-mountain.json")) {
            val content = WireJson.decodeContent(FixtureLoader.text(path))
            val encoded = WireJson.encodeContent(content).toString(Charsets.UTF_8)
            assertEquals("content round trip for $path", content, WireJson.decodeContent(encoded))
        }

        val card = WireJson.decodeCard(completeCardText("wire/generated.sse"))
        val encoded = WireJson.encodeCard(card)
        assertEquals("card round trip", card, WireJson.decodeCard(encoded))
    }

    // ---- AC2: every original fixture decodes through the loader ------------

    @Test
    fun wireLookupRequestFixtureDecodes() {
        val request = WireJson.decodeLookup(FixtureLoader.text("wire/lookup-request.json"))
        assertEquals(LookupRequest("делать из мухи слона", "ru", listOf("de", "en")), request)
        // The decoded fixture re-encodes to an equivalent object.
        assertEquals(request, WireJson.decodeLookup(WireJson.encodeLookup(request).toString(Charsets.UTF_8)))
    }

    @Test
    fun wireErrorFixtureDecodesAsApiError() {
        val error = WireJson.decodeError(FixtureLoader.text("wire/error.json"))
        assertEquals("invalid_request", error.code)
        assertEquals(
            "Phrase must contain 1-160 characters, sourceLanguage must be ru, " +
                "and targetLanguages must be de, en in that order.",
            error.message,
        )
        assertFalse(error.retryable)
    }

    @Test
    fun wireHistoryPageFixtureDecodes() {
        val page = WireJson.decodeHistory(FixtureLoader.text("wire/history-page.json"))
        assertEquals(2, page.items.size)
        assertEquals("9007199254740997", page.items[0].id)
        assertEquals("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45", page.items[0].cardId)
        assertEquals("делать из мухи слона", page.items[0].phrase)
        assertEquals("ru", page.items[0].sourceLanguage)
        assertEquals("2026-12-11T10:06:12.089154Z", page.items[0].lookedUpAt)
        assertEquals("9007199254740993", page.items[1].id)
        assertEquals("2026-12-11T10:05:00.412377Z", page.items[1].lookedUpAt)
        assertEquals("9007199254740993", page.nextBefore)
    }

    // AC11 (feature 3): a refused row decodes with no card and its outcome.
    @Test
    fun failedHistoryItemDecodesWithoutACard() {
        val page = WireJson.decodeHistory(FixtureLoader.text("wire/history-page-failed.json"))

        assertEquals(1, page.items.size)
        val item = page.items.single()
        assertEquals("9007199254740999", item.id)
        assertNull(item.cardId)
        assertNull(item.sourceLanguage)
        assertEquals("делать из мухи слона", item.phrase)
        assertEquals("2026-12-11T10:07:00.000001Z", item.lookedUpAt)
        assertEquals("invalid_request", item.outcome)
        assertNull(page.nextBefore)
    }

    @Test
    fun sseFixturesDecodeToTheEventSequencesTheContractDescribes() {
        // error.sse: accepted -> lookup_error, terminal lookup_error.
        val errorEvents = sseFrames("wire/error.sse").map { (name, data) ->
            requireNotNull(WireJson.decodeEvent(name, data))
        }
        assertEquals(
            listOf(LookupEvent.Accepted::class.java, LookupEvent.LookupError::class.java),
            errorEvents.map { it::class.java },
        )
        val errorAccepted = errorEvents[0] as LookupEvent.Accepted
        assertEquals("c9a5e1f4-2b78-4c39-a6d1-8e5b0f2c7a94", errorAccepted.requestId)
        val lookupError = errorEvents[1] as LookupEvent.LookupError
        assertEquals("unsupported_phrase", lookupError.error.code)
        assertEquals(false, lookupError.error.retryable)

        // generated.sse: accepted -> preview -> complete, terminal complete.
        val generated = sseFrames("wire/generated.sse").map { (name, data) ->
            requireNotNull(WireJson.decodeEvent(name, data))
        }
        assertEquals(
            listOf(
                LookupEvent.Accepted::class.java,
                LookupEvent.Preview::class.java,
                LookupEvent.Complete::class.java,
            ),
            generated.map { it::class.java },
        )
        assertEquals("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27", (generated[0] as LookupEvent.Accepted).requestId)

        val preview = (generated[1] as LookupEvent.Preview).preview
        val fake = WireJson.decodeContent(FixtureLoader.text("fake/make-mountain.json"))
        // The preview mirrors the first German variant of the fake fixture.
        assertEquals(fake.meaning, preview.meaning)
        assertEquals("de", preview.language)
        assertEquals(fake.targets[0].variants[0], preview.variant)

        val complete = (generated[2] as LookupEvent.Complete).result
        assertEquals("generated", complete.servedFrom)
        assertEquals("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45", complete.card.id)
        assertEquals(1L, complete.card.revision)
        assertEquals("2026-12-11T10:05:00.412377Z", complete.card.updatedAt)
        assertEquals(Provenance.Generated("fake", "fake-deterministic", "poc-1"), complete.card.provenance)
        // The complete card equals the fake fixture wrapped in the envelope.
        assertEquals(fake, complete.card.content)

        // stored.sse: accepted -> complete, no preview; the card envelope is
        // the same one generated.sse carries.
        val stored = sseFrames("wire/stored.sse").map { (name, data) ->
            requireNotNull(WireJson.decodeEvent(name, data))
        }
        assertEquals(
            listOf(LookupEvent.Accepted::class.java, LookupEvent.Complete::class.java),
            stored.map { it::class.java },
        )
        assertEquals("b7d3f2c8-5a91-4e6b-9c74-1f8d2a3b6e05", (stored[0] as LookupEvent.Accepted).requestId)
        val storedComplete = (stored[1] as LookupEvent.Complete).result
        assertEquals("stored", storedComplete.servedFrom)
        assertEquals(complete.card, storedComplete.card)
    }

    @Test
    fun seedAndFakeContentFixturesDecodeWithExactStructure() {
        val dirtyLaundry = WireJson.decodeContent(FixtureLoader.text("seed/dirty-laundry.json"))
        assertEquals("копаться в грязном белье", dirtyLaundry.source.phrase)
        assertEquals("ru", dirtyLaundry.source.language)
        assertEquals(listOf("de", "en"), dirtyLaundry.targets.map { it.language })
        assertEquals("unknown", dirtyLaundry.origin.status)
        assertEquals(3, dirtyLaundry.targets[0].variants.size)
        assertEquals(1, dirtyLaundry.targets[0].warnings.size)
        assertEquals(3, dirtyLaundry.usageNotes.size)

        val tightenScrews = WireJson.decodeContent(FixtureLoader.text("seed/tighten-screws.json"))
        assertEquals("Закручивание гаек", tightenScrews.source.phrase)
        assertEquals("imagery", tightenScrews.origin.status)
        assertEquals(listOf("de", "en"), tightenScrews.targets.map { it.language })

        val makeMountain = WireJson.decodeContent(FixtureLoader.text("fake/make-mountain.json"))
        assertEquals("делать из мухи слона", makeMountain.source.phrase)
        assertEquals("imagery", makeMountain.origin.status)
        assertEquals(0, makeMountain.targets[1].warnings.size)
    }

    // ---- AC3: strict decoding rejects unknown properties, missing required
    // ---- fields (including required nullables) and malformed metadata.

    @Test
    fun cardDecodingRejectsUnknownPropertiesAndMissingRequiredFields() {
        val cases = mapOf(
            "unknown top-level property" to
                cardJson().withExtra(emptyList(), "extra", JsonPrimitive(1)),
            "missing id" to cardJson().without(listOf("id")),
            "missing revision" to cardJson().without(listOf("revision")),
            "missing updatedAt" to cardJson().without(listOf("updatedAt")),
            "missing provenance" to cardJson().without(listOf("provenance")),
            "missing content" to cardJson().without(listOf("content")),
            "missing content usageNotes" to
                cardJson().without(listOf("content", "usageNotes")),
            "missing content origin" to cardJson().without(listOf("content", "origin")),
            "missing variant example" to
                cardJson().without(listOf("content", "targets", "0", "variants", "0", "example")),
        )
        for ((name, text) in cases) {
            assertRejected("card: $name", text.toString()) { WireJson.decodeCard(text.toString()) }
        }
    }

    @Test
    fun cardDecodingRejectsMalformedMetadata() {
        val cases = mapOf(
            "id too short" to Mutation(listOf("id"), JsonPrimitive("3f9b1c7d-2a64-4e5f")),
            "id not hex" to Mutation(listOf("id"), JsonPrimitive("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c4z")),
            "id as number" to Mutation(listOf("id"), JsonPrimitive(42)),
            "revision as string" to Mutation(listOf("revision"), JsonPrimitive("1")),
            "revision zero" to Mutation(listOf("revision"), JsonPrimitive(0)),
            "revision negative" to Mutation(listOf("revision"), JsonPrimitive(-1)),
            "revision fractional" to Mutation(listOf("revision"), JsonPrimitive(1.5)),
            "revision too wide for Long" to
                Mutation(listOf("revision"), Json.parseToJsonElement("9223372036854775808")),
            "revision exponent beyond BigDecimal range" to
                Mutation(listOf("revision"), Json.parseToJsonElement("1e2147483649")),
            "updatedAt month 13" to Mutation(listOf("updatedAt"), JsonPrimitive("2026-13-01T00:00:00Z")),
            "updatedAt February 30" to Mutation(listOf("updatedAt"), JsonPrimitive("2026-02-30T00:00:00Z")),
            "updatedAt lowercase t and z" to
                Mutation(listOf("updatedAt"), JsonPrimitive("2026-12-11t10:05:00.412377z")),
            "updatedAt numeric offset" to
                Mutation(listOf("updatedAt"), JsonPrimitive("2026-12-11T10:05:00.412377+00:00")),
            "updatedAt ten fractional digits" to
                Mutation(listOf("updatedAt"), JsonPrimitive("2026-12-11T10:05:00.4123778901Z")),
            "updatedAt lone dot" to Mutation(listOf("updatedAt"), JsonPrimitive("2026-12-11T10:05:00.Z")),
            "updatedAt as number" to Mutation(listOf("updatedAt"), JsonPrimitive(123)),
            "provenance generated without provider fields" to
                Mutation(
                    listOf("provenance"),
                    buildJsonObject { put("origin", "generated") },
                ),
            "provenance generated missing model and promptVersion" to
                Mutation(
                    listOf("provenance"),
                    buildJsonObject {
                        put("origin", "generated")
                        put("provider", "fake")
                    },
                ),
            "provenance seed with provider" to
                Mutation(
                    listOf("provenance"),
                    buildJsonObject {
                        put("origin", "seed")
                        put("provider", "fake")
                    },
                ),
            "provenance unknown origin" to
                Mutation(listOf("provenance"), buildJsonObject { put("origin", "other") }),
            "provenance without origin" to
                Mutation(
                    listOf("provenance"),
                    buildJsonObject {
                        put("provider", "fake")
                        put("model", "fake-deterministic")
                        put("promptVersion", "poc-1")
                    },
                ),
            "provenance unknown property" to
                Mutation(
                    listOf("provenance"),
                    buildJsonObject {
                        put("origin", "seed")
                        put("extra", true)
                    },
                ),
        )
        for ((name, mutation) in cases) {
            val applied = cardJson().replacing(mutation.path, mutation.value)
            assertRejected("card: $name", applied.toString()) { WireJson.decodeCard(applied.toString()) }
        }
    }

    @Test
    fun wholeSecondAndNineDigitFractionTimestampsDecodeAndStayExactStrings() {
        // CanonicalUtc emits whole-second values with no fraction, and the
        // schema's fraction is 1–9 digits; both are valid and must decode
        // while the exact wire strings are preserved.
        val wholeSecond = "2026-12-11T10:05:00Z"
        val cardWholeSecond = cardJson().replacing(listOf("updatedAt"), JsonPrimitive(wholeSecond))
        assertEquals(wholeSecond, WireJson.decodeCard(cardWholeSecond.toString()).updatedAt)

        val nineDigit = "2026-12-11T10:05:00.123456789Z"
        val cardNineDigit = cardJson().replacing(listOf("updatedAt"), JsonPrimitive(nineDigit))
        assertEquals(nineDigit, WireJson.decodeCard(cardNineDigit.toString()).updatedAt)

        val historyBase = Json.parseToJsonElement(FixtureLoader.text("wire/history-page.json"))
        val historyWholeSecond =
            historyBase.replacing(listOf("items", "0", "lookedUpAt"), JsonPrimitive(wholeSecond))
        assertEquals(wholeSecond, WireJson.decodeHistory(historyWholeSecond.toString()).items[0].lookedUpAt)

        val historyNineDigit =
            historyBase.replacing(listOf("items", "0", "lookedUpAt"), JsonPrimitive("2026-12-11T10:06:12.089154321Z"))
        assertEquals(
            "2026-12-11T10:06:12.089154321Z",
            WireJson.decodeHistory(historyNineDigit.toString()).items[0].lookedUpAt,
        )
    }

    @Test
    fun schemaLengthLimitsCountUnicodeCodePointsNotUtf16Units() {
        // 158 BMP characters plus two emoji: exactly 160 code points, which
        // occupy 162 UTF-16 units — a UTF-16 length check would reject this
        // schema-valid phrase at the 160-code-point limit.
        val phrase160 = "ф".repeat(158) + "😀😀"
        assertEquals(160, phrase160.codePointCount(0, phrase160.length))
        assertEquals(162, phrase160.length)

        // The lookup request accepts it and encodeLookup writes it.
        val lookupBase = Json.parseToJsonElement(FixtureLoader.text("wire/lookup-request.json"))
        val lookupOk = lookupBase.replacing(listOf("phrase"), JsonPrimitive(phrase160))
        assertEquals(phrase160, WireJson.decodeLookup(lookupOk.toString()).phrase)
        val reencoded = WireJson.encodeLookup(LookupRequest(phrase = phrase160))
        assertEquals(
            phrase160,
            WireJson.decodeLookup(reencoded.toString(Charsets.UTF_8)).phrase,
        )

        // The card fixture's variant phrase decodes at 160 code points and is
        // rejected at 161.
        val variantPhrasePath = listOf("content", "targets", "0", "variants", "0", "phrase")
        val cardOk = cardJson().replacing(variantPhrasePath, JsonPrimitive(phrase160))
        assertEquals(
            phrase160,
            WireJson.decodeCard(cardOk.toString()).content.targets[0].variants[0].phrase,
        )
        val cardTooLong =
            cardJson().replacing(variantPhrasePath, JsonPrimitive(phrase160 + "😀"))
        assertRejected("card: variant phrase at 161 code points", cardTooLong.toString()) {
            WireJson.decodeCard(it)
        }
    }

    @Test
    fun integralNumberSpellingsDecodeToTheSameLong() {
        // card.schema.json types revision "integer", which accepts any number
        // with a zero fractional part: 1.0 is the integer 1 and 2e1 is 20.
        val oneZero = cardJson().replacing(listOf("revision"), Json.parseToJsonElement("1.0"))
        assertEquals(1L, WireJson.decodeCard(oneZero.toString()).revision)
        val twoE1 = cardJson().replacing(listOf("revision"), Json.parseToJsonElement("2e1"))
        assertEquals(20L, WireJson.decodeCard(twoE1.toString()).revision)
    }

    @Test
    fun contentDecodingRejectsMalformedStructure() {
        val base = Json.parseToJsonElement(FixtureLoader.text("fake/make-mountain.json"))
        val cases = mapOf<String, JsonElement>(
            "unknown property" to JsonPrimitive(1),
            "source language not ru" to JsonPrimitive("en"),
            "source phrase as number" to JsonPrimitive(42),
            "empty meaning" to JsonPrimitive(""),
            "targets in wrong order" to (base.jsonObject.getValue("targets").jsonArray.let { arr ->
                buildJsonArray {
                    add(arr[1])
                    add(arr[0])
                }
            }),
            "target language fr" to JsonPrimitive("fr"),
            "empty variants" to buildJsonArray {},
            "four variants" to (base.jsonObject.getValue("targets").jsonArray[0].jsonObject
                .getValue("variants").jsonArray.let { arr ->
                    buildJsonArray {
                        repeat(4) { add(arr[0]) }
                    }
                }),
            "empty usage note" to JsonPrimitive(""),
            "five usage notes" to buildJsonArray { repeat(5) { add(JsonPrimitive("note $it")) } },
            "origin status literal" to JsonPrimitive("literal"),
        )
        val fieldOf = mapOf(
            "unknown property" to emptyList<String>(),
            "source language not ru" to listOf("source", "language"),
            "source phrase as number" to listOf("source", "phrase"),
            "empty meaning" to listOf("meaning"),
            "targets in wrong order" to listOf("targets"),
            "target language fr" to listOf("targets", "0", "language"),
            "empty variants" to listOf("targets", "0", "variants"),
            "four variants" to listOf("targets", "0", "variants"),
            "empty usage note" to listOf("usageNotes", "0"),
            "five usage notes" to listOf("usageNotes"),
            "origin status literal" to listOf("origin", "status"),
        )
        for ((name, value) in cases) {
            val mutated = if (fieldOf.getValue(name).isEmpty()) {
                base.withExtra(emptyList(), "extra", value)
            } else {
                base.replacing(fieldOf.getValue(name), value)
            }
            assertRejected("content: $name", mutated.toString()) { WireJson.decodeContent(mutated.toString()) }
        }

        // Missing required content fields.
        for (field in listOf("source", "meaning", "targets", "usageNotes", "origin")) {
            val mutated = base.without(listOf(field))
            assertRejected("content: missing $field", mutated.toString()) {
                WireJson.decodeContent(mutated.toString())
            }
        }
        // Missing required warning field.
        val missingWarningNote = base.without(listOf("targets", "0", "warnings", "0", "note"))
        assertRejected("content: warning without note", missingWarningNote.toString()) {
            WireJson.decodeContent(missingWarningNote.toString())
        }
    }

    @Test
    fun historyDecodingRejectsUnknownPropertiesMissingFieldsAndMalformedMetadata() {
        val base = Json.parseToJsonElement(FixtureLoader.text("wire/history-page.json"))
        val cases = mapOf<String, JsonElement>(
            "unknown top-level property" to JsonPrimitive(1),
            "nextBefore as number" to JsonPrimitive(9007199254740993L),
            "nextBefore empty" to JsonPrimitive(""),
            "nextBefore fractional" to JsonPrimitive("9007199254740993.0"),
            "item id as number" to JsonPrimitive(9007199254740997L),
            "item id negative" to JsonPrimitive("-1"),
            "item id empty" to JsonPrimitive(""),
            "item cardId not a UUID" to JsonPrimitive("not-a-uuid"),
            "completed item with null cardId" to JsonNull,
            "completed item with null sourceLanguage" to JsonNull,
            "item sourceLanguage not ru" to JsonPrimitive("en"),
            "item lookedUpAt February 30" to JsonPrimitive("2026-02-30T00:00:00Z"),
            "item lookedUpAt ten fractional digits" to JsonPrimitive("2026-12-11T10:06:12.0891543210Z"),
            "item lookedUpAt lowercase" to JsonPrimitive("2026-12-11t10:06:12.089154z"),
        )
        val fieldOf = mapOf(
            "unknown top-level property" to emptyList<String>(),
            "nextBefore as number" to listOf("nextBefore"),
            "nextBefore empty" to listOf("nextBefore"),
            "nextBefore fractional" to listOf("nextBefore"),
            "item id as number" to listOf("items", "0", "id"),
            "item id negative" to listOf("items", "0", "id"),
            "item id empty" to listOf("items", "0", "id"),
            "item cardId not a UUID" to listOf("items", "0", "cardId"),
            "completed item with null cardId" to listOf("items", "0", "cardId"),
            "completed item with null sourceLanguage" to listOf("items", "0", "sourceLanguage"),
            "item sourceLanguage not ru" to listOf("items", "0", "sourceLanguage"),
            "item lookedUpAt February 30" to listOf("items", "0", "lookedUpAt"),
            "item lookedUpAt ten fractional digits" to listOf("items", "0", "lookedUpAt"),
            "item lookedUpAt lowercase" to listOf("items", "0", "lookedUpAt"),
        )
        for ((name, value) in cases) {
            val mutated = if (fieldOf.getValue(name).isEmpty()) {
                base.withExtra(emptyList(), "extra", value)
            } else {
                base.replacing(fieldOf.getValue(name), value)
            }
            assertRejected("history: $name", mutated.toString()) { WireJson.decodeHistory(mutated.toString()) }
        }

        // Missing required fields, including the required nullable cursor:
        // history-page.json without nextBefore must be rejected (ticket example).
        val missingCursor = base.without(listOf("nextBefore"))
        assertRejected("history: missing nextBefore", missingCursor.toString()) {
            WireJson.decodeHistory(missingCursor.toString())
        }
        for (field in listOf(
            listOf("items"),
            listOf("items", "0", "id"),
            listOf("items", "0", "lookedUpAt"),
        )) {
            val mutated = base.without(field)
            assertRejected("history: missing $field", mutated.toString()) {
                WireJson.decodeHistory(mutated.toString())
            }
        }
        // Unknown property inside an item.
        val itemExtra = base.withExtra(listOf("items", "0"), "extra", JsonPrimitive(1))
        assertRejected("history: unknown item property", itemExtra.toString()) {
            WireJson.decodeHistory(itemExtra.toString())
        }

        // A refused row must not carry a card (feature 3).
        val failedWithCard = Json.parseToJsonElement(FixtureLoader.text("wire/history-page-failed.json"))
            .replacing(listOf("items", "0", "cardId"), JsonPrimitive("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"))
        assertRejected("history: failed item with a cardId", failedWithCard.toString()) {
            WireJson.decodeHistory(failedWithCard.toString())
        }

        // Accepted boundary values: explicit null cursor and an empty page.
        val nullCursor = base.replacing(listOf("nextBefore"), JsonNull)
        assertEquals(null, WireJson.decodeHistory(nullCursor.toString()).nextBefore)
        val emptyItems = base.replacing(listOf("items"), buildJsonArray {})
        assertEquals(emptyList<HistoryItem>(), WireJson.decodeHistory(emptyItems.toString()).items)
    }

    @Test
    fun apiErrorDecodingRejectsUnknownPropertiesMissingFieldsAndForeignCodes() {
        val base = Json.parseToJsonElement(FixtureLoader.text("wire/error.json"))
        val cases = mapOf(
            "retryable as string" to Mutation(listOf("retryable"), JsonPrimitive("false")),
            "message empty" to Mutation(listOf("message"), JsonPrimitive("")),
            "message too long" to Mutation(listOf("message"), JsonPrimitive("x".repeat(501))),
            "code from the lookupError set only" to Mutation(listOf("code"), JsonPrimitive("unsupported_phrase")),
            "unknown code" to Mutation(listOf("code"), JsonPrimitive("nope")),
        )
        for ((name, mutation) in cases) {
            val mutated = base.replacing(mutation.path, mutation.value)
            assertRejected("api error: $name", mutated.toString()) { WireJson.decodeError(mutated.toString()) }
        }
        val withExtra = base.withExtra(emptyList(), "extra", JsonPrimitive(1))
        assertRejected("api error: unknown property", withExtra.toString()) { WireJson.decodeError(withExtra.toString()) }

        val missingRetryable = base.without(listOf("retryable"))
        assertRejected("api error: missing retryable", missingRetryable.toString()) {
            WireJson.decodeError(missingRetryable.toString())
        }

        // "busy" appears in both code sets, so both decoders accept it.
        val busy = base.replacing(listOf("code"), JsonPrimitive("busy"))
        val decoded = WireJson.decodeError(busy.toString())
        assertEquals("busy", decoded.code)
        assertEquals(LookupEvent.LookupError(decoded), WireJson.decodeEvent("lookup_error", busy.toString()))
    }

    @Test
    fun lookupErrorDecodingPreservesRetryableProviderUncertain() {
        val message = "The lookup provider's outcome is unknown."
        val payload = """{"code":"provider_uncertain","message":"$message","retryable":true}"""

        assertEquals(
            LookupEvent.LookupError(ApiError(code = "provider_uncertain", message = message, retryable = true)),
            WireJson.decodeEvent("lookup_error", payload),
        )
        assertRejected("provider_uncertain is stream-only", payload) { WireJson.decodeError(it) }
    }

    @Test
    fun lookupEventDecodingRejectsMalformedPayloadsAndIgnoresUnknownNames() {
        // Unknown event names are ignored for forward compatibility.
        assertNull(WireJson.decodeEvent("frobnicate", "{}"))

        val acceptedData = """{"requestId":"a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"}"""
        assertRejected("accepted with unknown property", """{"requestId":"a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27","extra":1}""") {
            WireJson.decodeEvent("accepted", it)
        }
        assertRejected("accepted with non-UUID requestId", """{"requestId":"nope"}""") {
            WireJson.decodeEvent("accepted", it)
        }
        assertRejected("accepted missing requestId", """{}""") { WireJson.decodeEvent("accepted", it) }

        val previewData = Json.parseToJsonElement(dataOf("wire/generated.sse", "preview"))
        val previewWithFrench = previewData.replacing(listOf("language"), JsonPrimitive("fr"))
        assertRejected("preview with language fr", previewWithFrench.toString()) {
            WireJson.decodeEvent("preview", it)
        }
        val previewExtra = previewData.withExtra(emptyList(), "extra", JsonPrimitive(1))
        assertRejected("preview with unknown property", previewExtra.toString()) {
            WireJson.decodeEvent("preview", it)
        }

        // lookup_error codes are validated against the lookupError set: an
        // envelope-only code is rejected.
        assertRejected(
            "lookup_error with envelope-only code",
            """{"code":"not_found","message":"gone","retryable":false}""",
        ) { WireJson.decodeEvent("lookup_error", it) }

        // complete: servedFrom must be stored or generated.
        val completeText = completeDataText("wire/generated.sse")
        val badServedFrom = Json.parseToJsonElement(completeText).replacing(listOf("servedFrom"), JsonPrimitive("cached"))
        assertRejected("complete with servedFrom cached", badServedFrom.toString()) {
            WireJson.decodeEvent("complete", it)
        }
        val cardMissingRevision =
            Json.parseToJsonElement(completeText).replacing(listOf("card", "revision"), JsonNull)
        assertRejected("complete card missing revision", cardMissingRevision.toString()) {
            WireJson.decodeEvent("complete", it)
        }
    }

    @Test
    fun decodesJobAcceptedAndProviderUncertain() {
        // AC5: accepted decodes from jobId — the durable job stream's
        // spelling, carried by the mvp job fixtures — into the same
        // LookupEvent.Accepted as the request stream's requestId.
        assertEquals(
            LookupEvent.Accepted("0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"),
            WireJson.decodeEvent("accepted", """{"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}"""),
        )
        assertEquals(
            LookupEvent.Accepted("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"),
            WireJson.decodeEvent("accepted", """{"requestId":"a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"}"""),
        )
        // Exactly one of the two, a UUID either way (wire-schemas.mjs
        // accepted.oneOf), and the job fixtures' accepted frames decode.
        assertRejected("accepted carrying both ids", """{"requestId":"a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27","jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}""") {
            WireJson.decodeEvent("accepted", it)
        }
        assertRejected("accepted with non-UUID jobId", """{"jobId":"nope"}""") {
            WireJson.decodeEvent("accepted", it)
        }
        val jobAccepted = dataOf("mvp/job-generated.sse", "accepted")
        assertEquals(
            LookupEvent.Accepted("0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"),
            WireJson.decodeEvent("accepted", jobAccepted),
        )

        // provider_uncertain is a lookup_error code (job contract §7 row 3).
        val uncertain = WireJson.decodeEvent(
            "lookup_error",
            """{"code":"provider_uncertain","message":"The lookup provider's outcome is unknown. Resubmit the lookup with a new Idempotency-Key.","retryable":true}""",
        )
        assertEquals(
            LookupEvent.LookupError(
                ApiError(
                    "provider_uncertain",
                    "The lookup provider's outcome is unknown. Resubmit the lookup with a new Idempotency-Key.",
                    true,
                ),
            ),
            uncertain,
        )

        // decodeError accepts the envelope's optional jobId member for
        // lookup_in_progress only — with and without it — and validates it.
        val inProgressWithJobId = WireJson.decodeError(
            """{"code":"lookup_in_progress","message":"A lookup job for this phrase is already running.","retryable":true,"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}""",
        )
        assertEquals("lookup_in_progress", inProgressWithJobId.code)
        assertTrue(inProgressWithJobId.retryable)
        val inProgressWithoutJobId = WireJson.decodeError(
            """{"code":"lookup_in_progress","message":"A lookup job for this phrase is already running.","retryable":true}""",
        )
        assertEquals(inProgressWithJobId, inProgressWithoutJobId)
        assertRejected("jobId on another code", """{"code":"busy","message":"slow down","retryable":true,"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}""") {
            WireJson.decodeError(it)
        }
        assertRejected("non-UUID jobId on lookup_in_progress", """{"code":"lookup_in_progress","message":"running","retryable":true,"jobId":"nope"}""") {
            WireJson.decodeError(it)
        }
    }

    @Test
    fun lookupRequestDecodingRejectsMalformedRequests() {
        val base = Json.parseToJsonElement(FixtureLoader.text("wire/lookup-request.json"))
        assertRejected("lookup request: empty phrase", base.replacing(listOf("phrase"), JsonPrimitive("")).toString()) {
            WireJson.decodeLookup(it)
        }
        assertRejected("lookup request: phrase as number", base.replacing(listOf("phrase"), JsonPrimitive(42)).toString()) {
            WireJson.decodeLookup(it)
        }
        assertRejected("lookup request: sourceLanguage en", base.replacing(listOf("sourceLanguage"), JsonPrimitive("en")).toString()) {
            WireJson.decodeLookup(it)
        }
        assertRejected("lookup request: wrong target order", base.replacing(listOf("targetLanguages"), buildJsonArray { add(JsonPrimitive("en")); add(JsonPrimitive("de")) }).toString()) {
            WireJson.decodeLookup(it)
        }
        assertRejected("lookup request: single target", base.replacing(listOf("targetLanguages"), buildJsonArray { add(JsonPrimitive("de")) }).toString()) {
            WireJson.decodeLookup(it)
        }
        assertRejected("lookup request: unknown property", base.withExtra(emptyList(), "extra", JsonPrimitive(1)).toString()) {
            WireJson.decodeLookup(it)
        }
        // The authoritative lookupRequest schema requires both language keys
        // on the wire; the constructor defaults serve Kotlin construction
        // only, so omitting either key fails strict decoding.
        assertRejected("lookup request: missing sourceLanguage", base.without(listOf("sourceLanguage")).toString()) {
            WireJson.decodeLookup(it)
        }
        assertRejected("lookup request: missing targetLanguages", base.without(listOf("targetLanguages")).toString()) {
            WireJson.decodeLookup(it)
        }
    }

    @Test
    fun provenanceEncoderWritesExactlyThePublishedShapes() {
        // Generated provenance: the four published fields, no Kotlin class
        // discriminator (no "type" key).
        val generatedCard = WireJson.decodeCard(completeCardText("wire/generated.sse"))
        val generatedProvenance =
            Json.parseToJsonElement(WireJson.encodeCard(generatedCard)).jsonObject.getValue("provenance").jsonObject
        assertEquals(
            listOf("origin", "provider", "model", "promptVersion"),
            generatedProvenance.keys.toList(),
        )
        assertEquals("generated", generatedProvenance.getValue("origin").jsonPrimitive.content)

        // Seed provenance: exactly {"origin":"seed"}.
        val seedCard = generatedCard.copy(provenance = Provenance.Seed)
        val seedProvenance =
            Json.parseToJsonElement(WireJson.encodeCard(seedCard)).jsonObject.getValue("provenance").jsonObject
        assertEquals(listOf("origin"), seedProvenance.keys.toList())
        assertEquals("seed", seedProvenance.getValue("origin").jsonPrimitive.content)

        // Seed provenance decodes back.
        val seedText = WireJson.encodeCard(seedCard)
        assertEquals(Provenance.Seed, WireJson.decodeCard(seedText).provenance)
    }

    // ---- AC4: numeric-looking IDs and timestamps stay strings end to end --

    @Test
    fun numericLookingIdsRemainStringsEndToEnd() {
        // 9007199254740997 is 2^53 + 5: a Double would round it to ...996 and
        // a Long-typed model would hide the wire shape. Both must stay exact
        // strings.
        val page = WireJson.decodeHistory(FixtureLoader.text("wire/history-page.json"))
        assertEquals("9007199254740997", page.items[0].id)
        assertEquals("9007199254740993", page.items[1].id)
        assertEquals("9007199254740993", page.nextBefore)

        // The same strings survive a decode -> encode -> decode cycle of the
        // page object.
        val reencoded = Json.encodeToString(HistoryPage.serializer(), page)
        val reparsed = Json.parseToJsonElement(reencoded)
        assertEquals("9007199254740997", reparsed.jsonObject.getValue("items").jsonArray[0].jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals("9007199254740993", reparsed.jsonObject.getValue("nextBefore").jsonPrimitive.content)
    }

    @Test
    fun timestampsArePreservedAsTheExactWireStrings() {
        val card = WireJson.decodeCard(completeCardText("wire/generated.sse"))
        assertEquals("2026-12-11T10:05:00.412377Z", card.updatedAt)

        // Encoding keeps the string byte-for-byte; no fractional reformatting.
        assertTrue(
            WireJson.encodeCard(card).contains("\"updatedAt\":\"2026-12-11T10:05:00.412377Z\""),
        )
        val page = WireJson.decodeHistory(FixtureLoader.text("wire/history-page.json"))
        val lookedUpAt = page.items[0].lookedUpAt
        assertEquals("2026-12-11T10:06:12.089154Z", lookedUpAt)
        assertTrue(
            Json.encodeToString(HistoryPage.serializer(), page).contains("\"lookedUpAt\":\"2026-12-11T10:06:12.089154Z\""),
        )
    }

    // ---- helpers -----------------------------------------------------------

    /** One mutation applied to a parsed fixture: replace [value] at [path]. */
    private data class Mutation(val path: List<String>, val value: JsonElement)

    private fun assertRejected(name: String, text: String, decode: (String) -> Any?) {
        val failure = try {
            decode(text)
            null
        } catch (e: SerializationException) {
            e
        }
        if (failure == null) {
            throw AssertionError("$name: expected strict decoding to reject, but it succeeded")
        }
        assertTrue(
            "$name: the failure must name the offending shape, was: ${failure.message}",
            !failure.message.isNullOrBlank(),
        )
    }

    private fun cardJson(): JsonObject = Json.parseToJsonElement(completeCardText("wire/generated.sse")).jsonObject

    /** The "card" member of the complete event payload, as text. */
    private fun completeCardText(sseFixture: String): String =
        Json.parseToJsonElement(dataOf(sseFixture, "complete"))
            .jsonObject
            .getValue("card")
            .toString()

    /** The complete event payload, as text. */
    private fun completeDataText(sseFixture: String): String = dataOf(sseFixture, "complete")

    /** The data line of the first frame with [eventName] in an SSE fixture.
     *  This is deliberately minimal frame slicing: SSE framing itself belongs
     *  to the streaming ticket. */
    private fun dataOf(sseFixture: String, eventName: String): String {
        for ((name, data) in sseFrames(sseFixture)) {
            if (name == eventName) return data
        }
        error("no $eventName event in $sseFixture")
    }

    private fun sseFrames(path: String): List<Pair<String, String>> {
        val frames = mutableListOf<Pair<String, String>>()
        var name: String? = null
        for (raw in FixtureLoader.text(path).lines()) {
            val line = raw.trimEnd('\r')
            when {
                line.startsWith(":") -> Unit // SSE comment
                line.startsWith("event:") -> name = line.removePrefix("event:").trim()
                line.startsWith("data:") -> {
                    frames += (name ?: error("data line without an event line in $path")) to
                        line.removePrefix("data:").trim()
                    name = null
                }
            }
        }
        return frames
    }

    private fun JsonElement.child(key: String): JsonElement =
        when (this) {
            is JsonObject -> getValue(key)
            is JsonArray -> this[key.toInt()]
            else -> error("cannot descend into $this at \"$key\"")
        }

    private fun JsonElement.withChild(key: String, updated: JsonElement): JsonElement =
        when (this) {
            is JsonObject -> buildJsonObject {
                forEach { (k, v) -> put(k, if (k == key) updated else v) }
            }

            is JsonArray -> buildJsonArray {
                forEachIndexed { i, v -> add(if (i == key.toInt()) updated else v) }
            }

            else -> error("cannot descend into $this")
        }

    /** Replaces the element at [path] (digits index into arrays). */
    private fun JsonElement.replacing(path: List<String>, value: JsonElement): JsonElement {
        require(path.isNotEmpty())
        val child = child(path.first())
        val updated = if (path.size == 1) value else child.replacing(path.drop(1), value)
        return withChild(path.first(), updated)
    }

    /** Removes the key (or array element) at [path]. */
    private fun JsonElement.without(path: List<String>): JsonElement {
        require(path.isNotEmpty())
        if (path.size == 1) {
            return when (this) {
                is JsonObject -> buildJsonObject {
                    forEach { (k, v) -> if (k != path.first()) put(k, v) }
                }

                is JsonArray -> buildJsonArray {
                    forEachIndexed { i, v -> if (i != path.first().toInt()) add(v) }
                }

                else -> error("cannot remove from $this")
            }
        }
        return withChild(path.first(), child(path.first()).without(path.drop(1)))
    }

    /** Adds [key] = [value] to the object at [path]; an empty [path] adds to
     *  the receiver itself. */
    private fun JsonElement.withExtra(path: List<String>, key: String, value: JsonElement): JsonElement {
        if (path.isEmpty()) {
            val obj = this as? JsonObject ?: error("cannot add \"$key\" to $this")
            return buildJsonObject {
                obj.forEach { (k, v) -> put(k, v) }
                put(key, value)
            }
        }
        if (path.size == 1) {
            return when (this) {
                is JsonObject -> buildJsonObject {
                    forEach { (k, v) -> put(k, v) }
                    put(key, value)
                }

                is JsonArray -> buildJsonArray {
                    forEachIndexed { i, v ->
                        add(
                            if (i == path.first().toInt()) {
                                (v as? JsonObject ?: error("cannot add \"$key\" to array element $v"))
                                    .withExtra(emptyList(), key, value)
                            } else {
                                v
                            }
                        )
                    }
                }

                else -> error("cannot add \"$key\" to $this")
            }
        }
        return withChild(path.first(), child(path.first()).withExtra(path.drop(1), key, value))
    }
}
