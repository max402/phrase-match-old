package app.phrasematch.domain

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.DecimalNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.exc.ValueInstantiationException
import com.fasterxml.jackson.databind.node.NullNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import java.math.BigDecimal
import java.text.Normalizer
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * T-004's pinned suite: the JVM must accept every authored fixture, reject
 * the structural and semantic mismatches the shared contract rejects, and
 * fail alike with it on normalization, source-equality, timestamp, and
 * length semantics.
 *
 * The mutations mirror `contract/tests/contract.test.mjs` case for case —
 * same fixtures, same target/variant indices, same invisible code points
 * (NBSP, NEL, NFD decomposition, case flip), written here as explicit
 * `\uXXXX` escapes so the code points are visible in the source —
 * so the Node and JVM implementations are checked against the same list of
 * near-misses, not each against its own habits. Structural expectations are
 * written as JSON pointers (`/targets/0/language`; the empty pointer is the
 * document root) because that is how [CardContentSchema] reports every
 * schema complaint.
 *
 * Everything here reads the packaged classpath copy of `contract/` (see
 * `backend/build.gradle.kts`), so the tests also prove the schema and every
 * fixture are actually on the runtime classpath.
 */
class CardValidationTest {
    private val mapper = DomainJson.mapper

    // ── fixtures and node helpers ───────────────────────────────────────────

    private fun fixtureText(path: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream("contract/fixtures/$path")) {
            "contract/fixtures/$path is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun fixture(path: String): JsonNode = DomainJson.readDocument(fixtureText(path))

    private fun JsonNode.target(index: Int): ObjectNode = get("targets").get(index) as ObjectNode

    private fun JsonNode.variant(targetIndex: Int, variantIndex: Int): ObjectNode =
        target(targetIndex).get("variants").get(variantIndex) as ObjectNode

    private fun JsonNode.warning(targetIndex: Int, warningIndex: Int): ObjectNode =
        target(targetIndex).get("warnings").get(warningIndex) as ObjectNode

    /**
     * Decode through real wire text — the path an HTTP body actually takes.
     * (`mapper.convertValue` wraps any mapping failure in an
     * [IllegalArgumentException], which would blur the distinction between
     * "the contract rejected this document" and "the tool failed".)
     */
    private fun decodeCard(envelope: JsonNode): Card =
        mapper.readValue(mapper.writeValueAsString(envelope), Card::class.java)

    /** Every message in the thrown exception's cause chain, so a refusal can be read by name. */
    private fun causeChain(thrown: Throwable): String =
        generateSequence<Throwable>(thrown) { it.cause }.joinToString("; ") { it.message ?: it.javaClass.simpleName }

    /** One (target index, duplicate index, mutation) triple, as the contract test numbers them. */
    private data class DuplicateCase(val label: String, val targetIndex: Int, val dupIndex: Int, val makeDuplicate: (String) -> String)

    /** The four duplicate mutations `contract.test.mjs` applies to the fake fixture. */
    private val duplicateCases = listOf(
        DuplicateCase("case", 1, 1) { it.uppercase() },
        DuplicateCase("nbsp", 1, 2) { it.replace(' ', '\u00A0') },
        DuplicateCase("nfd", 0, 2) { Normalizer.normalize(it, Normalizer.Form.NFD) },
        DuplicateCase("nel", 0, 1) { it.replace(' ', '\u0085') },
    )

    private fun mutateDuplicate(tree: JsonNode, case: DuplicateCase): ObjectNode {
        val mutated = tree.deepCopy<ObjectNode>()
        val first = mutated.variant(case.targetIndex, 0).get("phrase").asText()
        val duplicate = case.makeDuplicate(first)
        assertTrue(duplicate != first, "${case.label}: the duplicate must not be a byte-identical copy, or the case proves nothing")
        mutated.variant(case.targetIndex, case.dupIndex).put("phrase", duplicate)
        return mutated
    }

    // ── authored fixtures: accepted, decodable, lossless ────────────────────

    @Test
    fun authoredContentFixturesPassSharedValidationAndDecodeLosslessly() {
        for (path in listOf("seed/tighten-screws.json", "seed/dirty-laundry.json", "fake/make-mountain.json")) {
            val tree = fixture(path)
            assertEquals(emptyList<String>(), CardContentSchema.validateContent(tree), "$path: schema violations")
            assertEquals(emptyList<String>(), CardContentValidator.validateContent(tree), "$path: invariant violations")
            val typed = mapper.convertValue(tree, CardContent::class.java)
            assertEquals(emptyList<String>(), CardContentValidator.validateContent(typed), "$path: violations via typed overload")
            assertEquals(tree, mapper.valueToTree<JsonNode>(typed), "$path: decode/re-encode must be lossless")
        }
    }

    @Test
    fun cardEnvelopeRoundTripsBothProvenanceFormsAndKeepsTimestampsCanonical() {
        val contentJson = mapper.writeValueAsString(fixture("fake/make-mountain.json"))

        val seedEnvelope =
            """{"id":"6f7a2b1c-9d8e-4f0a-8b6c-2d1e0f9a8b7c","revision":3,""" +
                """"updatedAt":"2026-12-11T09:00:00Z","provenance":{"origin":"seed"},"content":$contentJson}"""
        val seed = mapper.readValue(seedEnvelope, Card::class.java)
        assertEquals(UUID.fromString("6f7a2b1c-9d8e-4f0a-8b6c-2d1e0f9a8b7c"), seed.id)
        assertEquals(3L, seed.revision)
        assertEquals(SeedProvenance, seed.provenance)
        assertEquals(CanonicalUtc.parse("2026-12-11T09:00:00Z"), seed.updatedAt)
        val seedWire = mapper.writeValueAsString(seed)
        assertTrue(
            "\"updatedAt\":\"2026-12-11T09:00:00Z\"" in seedWire,
            "a whole-second updatedAt must print without a fraction: $seedWire",
        )
        // compare like parses: JsonNode.equals is type-exact, and a Long revision
        // serializes as a number that reads back as an IntNode
        assertEquals(DomainJson.readDocument(seedEnvelope), DomainJson.readDocument(seedWire), "the seed envelope must round-trip")

        val generated = Card(
            id = UUID.fromString("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"),
            revision = 1L,
            updatedAt = CanonicalUtc.parse("2026-12-11T10:05:00.412377Z"),
            provenance = GeneratedProvenance("fake", "fake-deterministic", "poc-1"),
            content = mapper.convertValue(fixture("fake/make-mountain.json"), CardContent::class.java),
        )
        val generatedEnvelope =
            """{"id":"3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45","revision":1,""" +
                """"updatedAt":"2026-12-11T10:05:00.412377Z",""" +
                """"provenance":{"origin":"generated","provider":"fake","model":"fake-deterministic","promptVersion":"poc-1"},""" +
                """"content":$contentJson}"""
        assertEquals(
            DomainJson.readDocument(generatedEnvelope),
            DomainJson.readDocument(mapper.writeValueAsString(generated)),
            "the generated envelope must round-trip",
        )

        // provenance is the discriminator: missing fields, extra fields, or an
        // unknown origin label must fail to decode rather than half-decode
        for (label in listOf("seed", "generated")) {
            val envelope = DomainJson.readDocument(if (label == "seed") seedEnvelope else generatedEnvelope).deepCopy<ObjectNode>()
            val provenance = mapper.createObjectNode()
            envelope.set<JsonNode>("provenance", provenance)
            provenance.put("origin", if (label == "seed") "seed" else "generated")
            if (label == "seed") {
                provenance.put("provider", "fake") // seed provenance carries no provider fields
                assertThrows(JsonMappingException::class.java, {
                    decodeCard(envelope)
                }, "seed provenance with a provider field must not decode")
            } else {
                assertThrows(JsonMappingException::class.java, {
                    decodeCard(envelope)
                }, "generated provenance missing provider fields must not decode")
                provenance.put("provider", "fake").put("model", "fake-deterministic").put("promptVersion", "poc-1")
                provenance.put("origin", "user")
                assertThrows(JsonMappingException::class.java, {
                    decodeCard(envelope)
                }, "an unknown provenance origin label must not decode")
            }
        }

        val lowercaseStamp = DomainJson.readDocument(seedEnvelope).deepCopy<ObjectNode>()
        lowercaseStamp.put("updatedAt", "2026-12-11t09:00:00z")
        assertThrows(JacksonException::class.java, {
            decodeCard(lowercaseStamp)
        }, "a lowercase timestamp must not decode into a card")

        assertThrows(IllegalArgumentException::class.java, {
            generated.copy(revision = 0L)
        }, "revision 0 is not a card revision")
        assertThrows(IllegalArgumentException::class.java, {
            GeneratedProvenance("p".repeat(121), "fake-deterministic", "poc-1")
        }, "provider must be 1-120 characters")
        assertThrows(IllegalArgumentException::class.java, {
            GeneratedProvenance("fake", "fake-deterministic", " ")
        }, "promptVersion must not be blank")
    }

    /**
     * `card.schema.json` types `revision` as `{"type":"integer","minimum":1}`, and
     * a JSON Schema integer is "a number with no fractional part" — not "a token
     * that looked like an integer": `1`, `1.0` and `2e1` are valid revisions
     * there, `1.5` is not. Jackson's stock `long` reader accepted `1.5` and
     * truncated it to `1`, so the JVM took a document the shared contract
     * rejected *and* changed its value while reading it. These cases go in as raw
     * wire text because that is the path a request body takes straight into [Card]
     * — and the submitted spelling is what decides here: the same documents run
     * through the tree path below, where [DomainJson] has already made every
     * number the exact decimal its text spelled rather than the nearest double,
     * so both paths are held to the same answers.
     */
    @Test
    fun revisionMustBeAWholeNumberAndIsNeverTruncatedFromAFraction() {
        val contentJson = mapper.writeValueAsString(fixture("fake/make-mountain.json"))
        fun envelope(revisionJson: String) =
            """{"id":"6f7a2b1c-9d8e-4f0a-8b6c-2d1e0f9a8b7c","revision":$revisionJson,""" +
                """"updatedAt":"2026-12-11T09:00:00Z","provenance":{"origin":"seed"},"content":$contentJson}"""
        fun cardWithRevision(revisionJson: String): Card = mapper.readValue(envelope(revisionJson), Card::class.java)

        for ((text, expected) in listOf(
            "1" to 1L,
            "1.0" to 1L, // the integer type is about the value, not the spelling
            "1.000" to 1L,
            "2e1" to 20L,
            "2E+1" to 20L,
            "1e18" to 1000000000000000000L, // an exponent inside the Long range converts exactly as well
            "9007199254740993" to 9007199254740993L, // above 2^53: reading it as a double would have dropped the last digit
            "9223372036854775807" to Long.MAX_VALUE,
        )) {
            assertEquals(expected, cardWithRevision(text).revision, "revision $text must decode as $expected")
        }

        // 1.0000000000000001 is the truncation the fix removes read at its
        // finest: as a double it *is* 1.0, so only the submitted decimal text can
        // tell it apart from 1.0. Each is refused by name as a fraction — a
        // revision that is merely too wide for a `Long` is a different complaint,
        // and the two must not be confused for one another.
        for (text in listOf("1.5", "1.9", "0.5", "-0.5", "1.0000000000000001", "1.5e0", "0.0000000001")) {
            val thrown = assertThrows(JacksonException::class.java, {
                cardWithRevision(text)
            }, "a fractional revision ($text) must be rejected, not truncated")
            assertTrue(
                "is not an integer" in causeChain(thrown),
                "$text must be refused by name as a fraction, got ${causeChain(thrown)}",
            )
        }

        // wrong JSON types are rejections too, and so is a whole number the JVM
        // cannot hold: truncation would have answered with a different long
        for (text in listOf("\"1\"", "true", "null", "[1]", "{}", "9223372036854775808", "1e19", "-1e19")) {
            assertThrows(JacksonException::class.java, {
                cardWithRevision(text)
            }, "revision $text is not a contract integer the JVM can represent")
        }

        // An exponent is a spelling, not a licence to write the number out.
        // `1e1000000000` names a whole number of a billion digits, and `BigDecimal`
        // holds it as the digit `1` at scale `-1000000000`; a reader that asked the
        // value for its fraction or its digits before its magnitude would expand
        // those digits to learn the revision cannot be a `Long` — measured on this
        // Mac, asking `1e10000` for its fraction takes 41 ms, `1e100000` takes 3 s,
        // and `1e1000000` takes nearly 5 min. So the magnitude is compared, and the
        // budget for these refusals is a *hard* timeout (architect note on T-004):
        // a reader that expanded the digits instead of comparing their magnitude
        // must fail this test — and a reader that hangs on them must fail it too,
        // which measuring elapsed time only after decoding returns cannot do. The
        // per-case message checks run inside the timed block, so a refusal that
        // arrives in time for the wrong reason still fails.
        assertTimeoutPreemptively(
            Duration.ofMillis(2_000),
            ThrowingSupplier {
                for (text in listOf("1e1000000", "1e1000000000", "-1e1000000000")) {
                    val thrown = assertThrows(JacksonException::class.java, {
                        cardWithRevision(text)
                    }, "revision $text is a whole number past the range a Long revision can hold")
                    // the reader's own wording, wherever Jackson wrapped it: the refusal came
                    // from the magnitude comparison, not from a parser refusing the token
                    val chain = causeChain(thrown)
                    assertTrue(
                        "too wide for a Long revision" in chain,
                        "$text must be refused by name as a number too wide for a Long, got $chain",
                    )
                }
            },
            "refusing three whole numbers no Long can hold must compare magnitudes, not expand digits — " +
                "spending 2 seconds here means the digits were written out",
        )

        // the range rule stays the type's own, not this reader's: a whole 0 is a
        // contract integer, so it reaches [Card] and is refused there — Jackson
        // reports that as a failed instantiation whose cause is Card's complaint
        val belowMinimum = assertThrows(ValueInstantiationException::class.java, {
            cardWithRevision("0")
        }, "revision 0 is integral but below the contract minimum, so the card itself refuses it")
        val refusal = belowMinimum.cause
        assertTrue(
            refusal is IllegalArgumentException && "revision must be at least 1" in (refusal.message ?: ""),
            "the cause must be Card's own revision rule, got $refusal",
        )
    }

    /**
     * A tree is what a request body becomes: [DomainJson.readDocument] builds it
     * for schema validation and mutation, and the card is decoded from it
     * afterwards — so a tree is only as exact as the number nodes its parser
     * chose. Jackson's default tree factory read a float token as the nearest
     * `double`, which made `1.0000000000000001` the double `1.0` (a fractional
     * revision that then passed the integer rule as `1`) and
     * `9007199254740993.0` the double `9007199254740992.0` (a revision one less
     * than the document's), while reading the same text straight into [Card] kept
     * both exact. These are the same documents the test above uses, run through
     * the tree path, because that disagreement is the silent value change
     * [DomainJson] has to refuse on every path and not only the direct one. The
     * last entry is a range refusal instead of a rounding one: a tree may hold a
     * whole number no `Long` can, and both decodes from it must answer as the
     * direct read does — by comparing the magnitude, not by expanding the digits
     * the number stands for.
     */
    @Test
    fun readDocumentTreesCarryTheNumbersTheirTextSpelled() {
        val contentJson = mapper.writeValueAsString(fixture("fake/make-mountain.json"))
        fun envelope(revisionJson: String) =
            """{"id":"6f7a2b1c-9d8e-4f0a-8b6c-2d1e0f9a8b7c","revision":$revisionJson,""" +
                """"updatedAt":"2026-12-11T09:00:00Z","provenance":{"origin":"seed"},"content":$contentJson}"""

        // a null expectation is the contract's own answer: refuse it
        for ((text, expected) in listOf<Pair<String, Long?>>(
            "9007199254740993.0" to 9007199254740993L, // above 2^53: the nearest double is 9007199254740992, one less than the document said
            "1.0000000000000001" to null, // as a double this *is* 1.0, which is how the tree path read a fraction as revision 1
            "1.0" to 1L,
            "1.000" to 1L,
            "2e1" to 20L,
            "1e1000000000" to null, // a billion digits in ten characters of text: the tree holds it exactly, no Long can hold it, and neither decode expands it
        )) {
            val tree = DomainJson.readDocument(envelope(text))
            val node = tree.get("revision")
            // stripTrailingZeros() on both sides: the value must match, and the
            // scale the submitted text happened to spell need not
            val exact = BigDecimal(text).stripTrailingZeros()
            assertTrue(
                node is DecimalNode && node.decimalValue().stripTrailingZeros() == exact,
                "$text must reach the tree as $exact, got ${node.javaClass.simpleName} $node",
            )
            // and both decodes from that tree keep it: the token-buffer conversion
            // a typed read uses, and the re-serialize round trip a body's tree
            // takes on its way to [Card]
            if (expected == null) {
                assertThrows(JacksonException::class.java, {
                    mapper.treeToValue(tree, Card::class.java)
                }, "$text must stay fractional when a card is converted from its tree, not round into 1")
                assertThrows(JacksonException::class.java, {
                    decodeCard(tree)
                }, "$text must stay fractional when a card is decoded from its tree's own wire text, not round into 1")
            } else {
                assertEquals(expected, mapper.treeToValue(tree, Card::class.java).revision, "$text must decode from its tree as $expected")
                assertEquals(expected, decodeCard(tree).revision, "$text must decode from its tree's own wire text as $expected")
            }
        }
    }

    // ── structural layer: rejections at pinned JSON-pointer locations ───────

    @Test
    fun structuralViolationsAreReportedAtJsonPointerLocations() {
        val tighten = fixture("seed/tighten-screws.json")

        // reversed targets: each language label now sits where the other's belongs
        val swapped = tighten.deepCopy<ObjectNode>()
        val swappedTargets = swapped.get("targets") as ArrayNode
        swappedTargets.add(swappedTargets.remove(0))
        val swappedExpected = listOf(
            "/targets/0/language: must be the constant value 'de'",
            "/targets/1/language: must be the constant value 'en'",
        )
        assertEquals(swappedExpected, CardContentSchema.validateContent(swapped), "reversed targets")
        assertEquals(swappedExpected, CardContentValidator.validateContent(swapped), "reversed targets, full validator")

        val mutations: List<Pair<String, (ObjectNode) -> Unit>> = listOf(
            "missing example" to { it.variant(1, 1).remove("example") },
            "extra root property" to { it.put("sense", "literal") },
            "third target" to { t -> (t.get("targets") as ArrayNode).add(t.target(0).deepCopy()) },
            "fifth usage note" to { t -> (t.get("usageNotes") as ArrayNode).add("a").add("b") },
            "empty meaning" to { it.put("meaning", "") },
            "null usageNotes" to { it.set<JsonNode>("usageNotes", NullNode.getInstance()) },
        )
        val expected = listOf(
            listOf("/targets/1/variants/1: required property 'example' not found"),
            listOf(": property 'sense' is not defined in the schema and the schema does not allow additional properties"),
            listOf("/targets: index '2' is not defined in the schema and the schema does not allow additional items"),
            listOf("/usageNotes: must have at most 4 items but found 5"),
            listOf("/meaning: must be at least 1 characters long"),
            listOf("/usageNotes: null found, array expected"),
        )
        for (index in mutations.indices) {
            val (label, mutate) = mutations[index]
            val want = expected[index]
            val mutated = tighten.deepCopy<ObjectNode>()
            mutate(mutated)
            assertEquals(want, CardContentSchema.validateContent(mutated), "$label: schema")
            assertEquals(want, CardContentValidator.validateContent(mutated), "$label: full validator")
        }

        // wrong JSON type at a string field: location pinned, wording is the library's
        val numericMeaning = tighten.deepCopy<ObjectNode>()
        numericMeaning.put("meaning", 42)
        val numeric = CardContentSchema.validateContent(numericMeaning)
        assertEquals(1, numeric.size, "a number where meaning belongs must fail")
        assertTrue(numeric[0].startsWith("/meaning: ") && "string" in numeric[0], "the wrong type must be reported at /meaning, got $numeric")
    }

    @Test
    fun fullValidatorSuppressesSemanticComplaintsOnAMalformedDocument() {
        // reversed targets *plus* a case-different duplicate of en variants[0]: the
        // const violations are the answer, and the duplicate the schema cannot see stays unsaid
        val mutated = mutateDuplicate(tightenFixture(), duplicateCases.first { it.label == "case" })
        val targets = mutated.get("targets") as ArrayNode
        targets.add(targets.remove(0))
        assertEquals(
            listOf(
                "/targets/0/language: must be the constant value 'de'",
                "/targets/1/language: must be the constant value 'en'",
            ),
            CardContentValidator.validateContent(mutated),
            "a malformed document gets only its structural complaints",
        )
    }

    private fun tightenFixture(): JsonNode = fixture("seed/tighten-screws.json")

    @Test
    fun lengthLimitsCountUnicodeCodePointsNotUtf16Units() {
        val emoji = "🙂"
        val phrase160 = "a".repeat(100) + emoji.repeat(60)
        assertEquals(220, phrase160.length, "160 code points of this phrase are 220 UTF-16 units")
        assertEquals(160, PhraseNormalization.codePointLength(phrase160))

        val ok = fixture("fake/make-mountain.json").deepCopy<ObjectNode>()
        ok.variant(1, 1).put("phrase", phrase160)
        assertEquals(emptyList<String>(), CardContentSchema.validateContent(ok), "160 characters must be accepted")
        assertEquals(emptyList<String>(), CardContentValidator.validateContent(ok), "160 characters must be accepted")

        val over = fixture("fake/make-mountain.json").deepCopy<ObjectNode>()
        over.variant(1, 1).put("phrase", "a".repeat(100) + emoji.repeat(61))
        assertEquals(
            listOf("/targets/1/variants/1/phrase: must be at most 160 characters long"),
            CardContentSchema.validateContent(over),
            "161 characters must be rejected",
        )
    }

    // ── semantic layer: what the schema cannot see ──────────────────────────

    @Test
    fun controlCharactersAreRejectedWhereTheSchemaAcceptsThem() {
        // mirrors contract.test.mjs's control-character cases on the fake fixture
        data class Case(val label: String, val expected: String, val mutate: (ObjectNode) -> Unit)
        val cases = listOf(
            Case("C0 in example", "targets[0].variants[0].example: contains control characters") {
                it.variant(0, 0).put("example", "Zeile eins\u0001Zeile zwei")
            },
            Case("C1 U+009F in meaning", "meaning: contains control characters") {
                it.put("meaning", "To blow up\u009Fa trivial matter.")
            },
            Case("U+0085 NEL in meaning", "meaning: contains control characters") {
                it.put("meaning", "To blow up\u0085a trivial matter.")
            },
        )
        for (case in cases) {
            val mutated = fixture("fake/make-mountain.json").deepCopy<ObjectNode>()
            case.mutate(mutated)
            assertEquals(emptyList<String>(), CardContentSchema.validateContent(mutated), "${case.label}: the schema alone accepts it")
            assertEquals(listOf(case.expected), CardContentValidator.validateContent(mutated), case.label)
        }
    }

    @Test
    fun whitespaceOnlyTextIsRejectedAsEmptyAfterNormalization() {
        val mutated = fixture("fake/make-mountain.json").deepCopy<ObjectNode>()
        mutated.put("meaning", " \u00A0\u00A0 ")
        assertEquals(emptyList<String>(), CardContentSchema.validateContent(mutated), "the schema counts characters, not meaning")
        assertEquals(
            listOf("meaning: empty after normalization"),
            CardContentValidator.validateContent(mutated),
            "NBSP and spaces must count as empty",
        )
    }

    @Test
    fun duplicateNormalizedVariantsAreRejectedAtTheContractIndices() {
        for (case in duplicateCases) {
            val mutated = mutateDuplicate(fixture("fake/make-mountain.json"), case)
            assertEquals(emptyList<String>(), CardContentSchema.validateContent(mutated), "${case.label}: the schema shape is unchanged")
            val violations = CardContentValidator.validateContent(mutated)
            val expected = "targets[${case.targetIndex}]: variants[${case.dupIndex}] duplicates the normalized phrase of variants[0]"
            assertTrue(expected in violations, "${case.label}: must flag variants[${case.dupIndex}] as a normalized duplicate, got $violations")
            if (case.label == "nel") {
                // NEL is White_Space *and* Cc: it collapses into the duplicate *and*
                // fails the control rule, which stays a separate check on purpose
                assertTrue(
                    "targets[${case.targetIndex}].variants[${case.dupIndex}].phrase: contains control characters" in violations,
                    "${case.label}: the control rule must fire independently of the duplicate rule, got $violations",
                )
            }
        }

        // a warning may not restate a ranked variant phrase (the contract uses dirty-laundry)
        val warningDup = fixture("seed/dirty-laundry.json").deepCopy<ObjectNode>()
        val firstVariant = warningDup.variant(0, 0).get("phrase").asText()
        val decomposed = Normalizer.normalize(firstVariant, Normalizer.Form.NFD)
        assertTrue(decomposed != firstVariant, "the warning duplicate must differ byte-wise from the ranked variant it repeats")
        warningDup.warning(0, 0).put("phrase", decomposed)
        assertEquals(emptyList<String>(), CardContentSchema.validateContent(warningDup), "the schema cannot see the warning duplicate")
        assertEquals(
            listOf("targets[0]: warnings[0] duplicates the normalized phrase of ranked variants[0]"),
            CardContentValidator.validateContent(warningDup),
        )

        // The same normalized phrase spelled two ways: a capital J plus the
        // combining caron, and the composed U+01F0 the caron lowercases into.
        // Before the normalization's final NFC pass these two spellings
        // produced *different* keys, so this pair passed validation even though
        // a reader sees one phrase; with the last pass they collide, as they
        // must.
        val jcaronDup = fixture("fake/make-mountain.json").deepCopy<ObjectNode>()
        jcaronDup.variant(1, 0).put("phrase", "J̌ager")
        jcaronDup.variant(1, 1).put("phrase", "ǰager")
        assertTrue(
            jcaronDup.variant(1, 0).get("phrase").asText() != jcaronDup.variant(1, 1).get("phrase").asText(),
            "the two spellings must differ code-point-wise, or the case proves nothing",
        )
        assertEquals(emptyList<String>(), CardContentSchema.validateContent(jcaronDup), "the schema cannot see the normalized duplicate")
        assertEquals(
            listOf("targets[1]: variants[1] duplicates the normalized phrase of variants[0]"),
            CardContentValidator.validateContent(jcaronDup),
            "the decomposed spelling and the composed one are the same variant phrase",
        )
    }

    // ── the preview and the card share one set of field rules ───────────────

    /**
     * The packaged content schema document, read from the same classpath copy
     * [CardContentSchema] compiles, so a test can ask it for the limits it pins
     * instead of repeating them and drifting.
     */
    private fun schemaDocument(): JsonNode {
        val text = checkNotNull(javaClass.classLoader.getResourceAsStream(CardContentSchema.CONTENT_CLASSPATH)) {
            "${CardContentSchema.CONTENT_CLASSPATH} is not on the test classpath"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
        return DomainJson.readDocument(text)
    }

    /** A valid §4 preview: the fake fixture's meaning and its first German variant. */
    private fun validPreview(): LookupPreview {
        val content = mapper.convertValue(fixture("fake/make-mountain.json"), CardContent::class.java)
        return LookupPreview(content.meaning, TargetLanguage.DE, content.targets[0].variants[0])
    }

    /**
     * One §3 text field a preview and a card carry in common, with the schema
     * definition that bounds it and the three paths its complaints travel under:
     * the JSON pointer in a preview (`/variant/register`), the JSON pointer in a
     * content document (`/targets/0/variants/0/register`), and the dotted path
     * the invariant layer uses for the rules the schema cannot express.
     */
    private data class SharedField(
        val label: String,
        val definition: String,
        val previewPointer: String,
        val cardPointer: String,
        val cardInvariantPath: String,
        val inPreview: (String) -> LookupPreview,
        val inCard: (ObjectNode, String) -> Unit,
    )

    /** The five text fields of a `preview` frame, each mapped back to its definition and its place in the fixture card. */
    private fun sharedFields(): List<SharedField> {
        val base = validPreview()
        return listOf(
            SharedField(
                "meaning",
                "/\$defs/note",
                "/meaning",
                "/meaning",
                "meaning",
                { text -> base.copy(meaning = text) },
                { tree, text -> tree.put("meaning", text) },
            ),
            SharedField(
                "variant.phrase",
                "/\$defs/phrase",
                "/variant/phrase",
                "/targets/0/variants/0/phrase",
                "targets[0].variants[0].phrase",
                { text -> base.copy(variant = base.variant.copy(phrase = text)) },
                { tree, text -> tree.variant(0, 0).put("phrase", text) },
            ),
            SharedField(
                "variant.register",
                "/\$defs/variant/properties/register",
                "/variant/register",
                "/targets/0/variants/0/register",
                "targets[0].variants[0].register",
                { text -> base.copy(variant = base.variant.copy(register = text)) },
                { tree, text -> tree.variant(0, 0).put("register", text) },
            ),
            SharedField(
                "variant.closenessNote",
                "/\$defs/note",
                "/variant/closenessNote",
                "/targets/0/variants/0/closenessNote",
                "targets[0].variants[0].closenessNote",
                { text -> base.copy(variant = base.variant.copy(closenessNote = text)) },
                { tree, text -> tree.variant(0, 0).put("closenessNote", text) },
            ),
            SharedField(
                "variant.example",
                "/\$defs/note",
                "/variant/example",
                "/targets/0/variants/0/example",
                "targets[0].variants[0].example",
                { text -> base.copy(variant = base.variant.copy(example = text)) },
                { tree, text -> tree.variant(0, 0).put("example", text) },
            ),
        )
    }

    /** The fixture card with [field]'s value replaced by [text], in the place a finished card carries it. */
    private fun cardWith(field: SharedField, text: String): JsonNode {
        val tree = fixture("fake/make-mountain.json").deepCopy<ObjectNode>()
        field.inCard(tree, text)
        return tree
    }

    /**
     * The preview and the completed card are bounded by the same numbers because
     * they are the same numbers: the `note` and `variant` definitions of the
     * packaged content schema, read from that document here rather than repeated
     * in the test, so the expectations move when the contract does (§3, §4; the
     * P2 follow-up from the PR 24 review asks for exactly this).
     *
     * Every row puts one value into a preview *and* into the meaning or first
     * German variant of a valid fixture card, and requires both validators to
     * agree — on the accept side and on the reject side, where the complaint must
     * be the same words at each validator's own location. The maximums are spelled
     * in supplementary characters, which are two UTF-16 units apiece: a validator
     * counting units instead of code points would refuse the accepted maximum and
     * the test would say so. After the boundaries come the two rules JSON length
     * keywords cannot express, and their rule text is asserted identical on both
     * sides because both validators run the same helper on the field. The last
     * block is the one rule a preview has and a card has no use for: the target
     * must be one the request selected.
     */
    @Test
    fun previewAndCardShareTheSchemaDerivedFieldRules() {
        val targets = listOf(TargetLanguage.DE, TargetLanguage.EN)
        val document = schemaDocument()
        val supplementary = "😀" // U+1F600: outside the BMP, one code point and two UTF-16 units

        fun limitsOf(definition: String): Pair<Int, Int> {
            val node = document.at(definition)
            return node.get("minLength").asInt() to node.get("maxLength").asInt()
        }

        val german = validPreview()
        assertEquals(emptyList<String>(), CardContentSchema.validatePreviewFields(german), "the card's own definitions accept the contract's own preview")

        for (field in sharedFields()) {
            val (min, max) = limitsOf(field.definition)
            assertTrue(min >= 1 && max > min, "${field.label}: the schema window at ${field.definition} is not a length window")

            // label, text, and the schema's own complaint when the length is what fails
            val lengthRows: List<Triple<String, String, String?>> = listOf(
                Triple("one code point below minLength", "a".repeat(min - 1), "must be at least $min characters long"),
                Triple("at minLength", "a".repeat(min), null),
                Triple("at maxLength in ASCII", "a".repeat(max), null),
                Triple("at maxLength in supplementary characters", supplementary.repeat(max), null),
                Triple("one code point above maxLength in supplementary characters", supplementary.repeat(max + 1), "must be at most $max characters long"),
                Triple("one code point above maxLength in ASCII", "a".repeat(max + 1), "must be at most $max characters long"),
            )
            for ((label, text, reason) in lengthRows) {
                val previewViolations = CardContentValidator.validatePreview(field.inPreview(text), targets)
                val cardViolations = CardContentValidator.validateContent(cardWith(field, text))
                if (reason == null) {
                    assertTrue(
                        previewViolations.isEmpty(),
                        "${field.label}: $label (${PhraseNormalization.codePointLength(text)} code points, ${text.length} UTF-16 units) must be accepted by the preview, got $previewViolations",
                    )
                    assertTrue(
                        cardViolations.isEmpty(),
                        "${field.label}: $label (${PhraseNormalization.codePointLength(text)} code points, ${text.length} UTF-16 units) must be accepted by the card, got $cardViolations",
                    )
                    continue
                }
                assertTrue(
                    previewViolations.isNotEmpty(),
                    "${field.label}: $label (${PhraseNormalization.codePointLength(text)} code points, ${text.length} UTF-16 units) must be refused by the preview",
                )
                assertTrue(
                    cardViolations.isNotEmpty(),
                    "${field.label}: $label must be refused by the card too, got $cardViolations",
                )
                assertTrue(
                    "${field.previewPointer}: $reason" in previewViolations,
                    "${field.label}: $label must be refused by the preview at ${field.previewPointer}, got $previewViolations",
                )
                assertTrue(
                    "${field.cardPointer}: $reason" in cardViolations,
                    "${field.label}: $label must be refused by the card at ${field.cardPointer}, got $cardViolations",
                )
            }
            assertEquals(
                max * 2,
                supplementary.repeat(max).length,
                "${field.label}: $max supplementary code points must be ${max * 2} UTF-16 units, or the boundary rows prove nothing about counting",
            )

            // The two rules the schema's keywords cannot express, worded alike on both
            // sides because both validators run them through the same helper.
            for ((label, text, reason) in listOf(
                Triple("whitespace-only text", "   ", "empty after normalization"),
                Triple("a control character", "a\u0001b", "contains control characters"),
            )) {
                assertEquals(
                    listOf("${field.previewPointer}: $reason"),
                    CardContentValidator.validatePreview(field.inPreview(text), targets),
                    "${field.label}: $label must fail the preview",
                )
                assertEquals(
                    listOf("${field.cardInvariantPath}: $reason"),
                    CardContentValidator.validateContent(cardWith(field, text)),
                    "${field.label}: $label must fail the final card through the same rule",
                )
            }
        }

        // The rule a preview has and a card does not: its target is one of the
        // languages the request selected (§4). The content is untouched, so only
        // the selection can be what fails.
        assertEquals(emptyList<String>(), CardContentValidator.validatePreview(german, targets), "both targets selected")
        assertEquals(emptyList<String>(), CardContentValidator.validatePreview(german, listOf(TargetLanguage.DE)), "German alone")
        assertEquals(
            listOf("language: must be one of the target languages the request selected"),
            CardContentValidator.validatePreview(german, listOf(TargetLanguage.EN)),
            "a German preview is not an answer to an English-only request",
        )
    }

    @Test
    fun previewAndCardReportBothMeaningViolationsInOrder() {
        val meaning = "\u0085" // NEXT LINE is both a control character and Unicode whitespace.
        val preview = validPreview().copy(meaning = meaning)
        val card = fixture("fake/make-mountain.json").deepCopy<ObjectNode>().put("meaning", meaning)

        assertEquals(
            listOf("/meaning: contains control characters", "/meaning: empty after normalization"),
            CardContentValidator.validatePreview(preview, listOf(TargetLanguage.DE)),
        )
        assertEquals(
            listOf("meaning: contains control characters", "meaning: empty after normalization"),
            CardContentValidator.validateContent(card),
        )
    }

    // ── normalization ───────────────────────────────────────────────────────

    @Test
    fun normalizationCollapsesUnicodeWhitespaceAndFoldsCaseButKeepsMeaningfulText() {
        // mirrors contract.test.mjs's normalizePhrase code points, spelled out
        assertEquals(
            "a b c d e f g",
            PhraseNormalization.normalize("a\u00A0b\u2007c\u2009d\u202Fe\u3000f\u2003g"),
            "NBSP, FIGURE, THIN, NARROW NBSP, IDEOGRAPHIC and EM spaces must collapse to one U+0020",
        )
        assertEquals("j k l", PhraseNormalization.normalize("j\u000Bk\u000Cl"), "VT and FF are whitespace too and must collapse")
        assertEquals("a b", PhraseNormalization.normalize("a\u0085b"), "U+0085 NEL is White_Space and must collapse like a space")
        assertEquals("a b", PhraseNormalization.normalize("\u0085a\u0085b\u00A0"), "NEL runs and a trailing NBSP must not survive")
        assertEquals("", PhraseNormalization.normalize("\u3000\u0085"), "whitespace-only text normalizes to empty")
        assertEquals("hochspielen", PhraseNormalization.normalize("\u2003Hochspielen\u00A0"), "em space before and NBSP after must not survive as spaces")
        assertEquals("übertrieben reagieren", PhraseNormalization.normalize("\u2003übertrieben reagieren\u00A0"))

        assertEquals("a\uFEFFb", PhraseNormalization.normalize("a\uFEFFb"), "U+FEFF is not whitespace and must stay")
        assertEquals("a\u200Bb", PhraseNormalization.normalize("a\u200Bb"), "U+200B ZWSP is not whitespace and must stay")

        assertEquals("mücke", PhraseNormalization.normalize("Mu\u0308cke"), "NFD combining marks must fold into NFC")
        assertEquals(PhraseNormalization.normalize("Mücke"), PhraseNormalization.normalize("Mu\u0308cke"), "composed and decomposed spellings must normalize alike")

        // Lowercasing can leave apart a sequence that composes only for
        // lowercase letters: uppercase J + U+030C caron has no composed
        // uppercase form, so the first NFC leaves it two code points long and
        // lowercasing yields `j` + U+030C. Only the final NFC composes it into
        // U+01F0 — without that last pass normalization is not idempotent and
        // the two spellings key differently.
        assertEquals("ǰopiti", PhraseNormalization.normalize("J̌opiti"), "lowercasing that decomposes must be followed by recomposition")
        assertEquals(
            PhraseNormalization.normalize("ǰopiti"),
            PhraseNormalization.normalize("J̌opiti"),
            "composed and decomposed j-with-caron spellings must normalize alike",
        )
        assertEquals("übertrieben reagieren", PhraseNormalization.normalize("Übertrieben Reagieren"), "case folding uses Locale.ROOT")
        assertEquals("strasse", PhraseNormalization.normalize("STRASSE"))
        assertEquals("straße", PhraseNormalization.normalize("Straße"), "ß is not folded to ss")
        assertTrue(PhraseNormalization.normalize("Straße") != PhraseNormalization.normalize("Strasse"), "ß and ss stay distinct")

        assertEquals("её", PhraseNormalization.normalize("ЕЁ"), "Е and Ё must lowercase to their lowercase forms, not to е")
        assertTrue(PhraseNormalization.normalize("ЁЛКА") != PhraseNormalization.normalize("ЕЛКА"), "ё and е stay distinct")
        assertEquals("копаться в грязном белье!", PhraseNormalization.normalize("Копаться в Грязном Белье!"), "punctuation is preserved")
        assertEquals("«преуменьшать»", PhraseNormalization.normalize("«преуменьшать»"), "quotation marks are preserved")

        val idempotent = listOf("J̌opiti", "ǰopiti","Mu\u0308cke", "\u0085a\u00A0b", "  Übertrieben Reagieren\u00A0", "«преуменьшать»", "a\uFEFFb\u200Bc", "9007199254740993")
        for (value in idempotent) {
            assertEquals(
                PhraseNormalization.normalize(value),
                PhraseNormalization.normalize(PhraseNormalization.normalize(value)),
                "normalization must be idempotent for ${value.replace(' ', '.').replace("\u00A0", "NBSP")}",
            )
        }

        assertTrue(PhraseNormalization.hasControlCharacter("a\u0001b"), "C0 controls are rejected")
        assertTrue(PhraseNormalization.hasControlCharacter("a\u009Fb"), "C1 controls including U+009F are rejected")
        assertTrue(PhraseNormalization.hasControlCharacter("a\u0085b"), "NEL is control *and* whitespace: it collapses, and it is still rejected")
        assertEquals("a b", PhraseNormalization.normalize("a\u0085b"), "the control check and normalization stay separate rules")
        assertTrue(!PhraseNormalization.hasControlCharacter("a\u00A0b"), "NBSP is whitespace, not a control character")
    }

    // ── request validation and the canonical key ────────────────────────────

    @Test
    fun requestValidationAcceptsTheFixtureAndDerivesTheCanonicalKey() {
        val wire = fixtureText("wire/lookup-request.json")
        val request = mapper.readValue(wire, LookupRequest::class.java)
        assertEquals("делать из мухи слона", request.phrase)
        assertEquals(SourceLanguage.RU, request.sourceLanguage)
        assertEquals(listOf(TargetLanguage.DE, TargetLanguage.EN), request.targetLanguages)
        assertEquals(DomainJson.readDocument(wire), mapper.valueToTree<JsonNode>(request), "the request must round-trip")

        val result = RequestValidator.validate(request)
        assertTrue(result is RequestValidator.Result.Valid, "the fixture request must be valid, got $result")
        val valid = result as RequestValidator.Result.Valid
        assertEquals(LookupKey(SourceLanguage.RU, "делать из мухи слона"), valid.key)

        // 160 *characters* means 160 code points, the same unit §4 pins
        val edge = request.copy(phrase = "a".repeat(100) + "🙂".repeat(60))
        assertTrue(RequestValidator.validate(edge) is RequestValidator.Result.Valid, "160 code points must be valid")

        val restated = request.copy(phrase = "Делать\u00A0из\u00A0мухи\u00A0слона")
        val restatedResult = RequestValidator.validate(restated)
        assertTrue(restatedResult is RequestValidator.Result.Valid, "a restated submission must still be valid, got $restatedResult")
        assertEquals(
            "делать из мухи слона",
            (restatedResult as RequestValidator.Result.Valid).key.normalizedPhrase,
            "case and NBSP must not change the key",
        )
    }

    /**
     * Architect round 1: submitting `J` + U+030C caron (the only way to spell
     * capital J-with-caron) used to die inside [LookupKey] construction — the
     * phrase normalized to decomposed `j` + U+030C, the key's
     * already-normalized check renormalized that to composed U+01F0, and the
     * mismatch failed the requirement. A valid lookup may not throw on the way
     * to a key: with the normalization's final NFC pass both spellings reach
     * the composed form up front, the check passes, and the two submissions
     * share one key.
     */
    @Test
    fun composedAndDecomposedSpellingsDeriveOneLookupKey() {
        val decomposed = "J̌opiti"
        val composed = "ǰopiti"
        assertTrue(decomposed != composed, "the premise: the two spellings differ code-point-wise")
        val targets = listOf(TargetLanguage.DE, TargetLanguage.EN)

        val decomposedValid = RequestValidator.validate(LookupRequest(decomposed, SourceLanguage.RU, targets)) as RequestValidator.Result.Valid
        val composedValid = RequestValidator.validate(LookupRequest(composed, SourceLanguage.RU, targets)) as RequestValidator.Result.Valid
        assertEquals(
            LookupKey(SourceLanguage.RU, "ǰopiti"),
            decomposedValid.key,
            "the key is the composed lowercase form, so the store has one text to match",
        )
        assertEquals(composedValid.key, decomposedValid.key, "one search under either spelling is one key")
    }

    @Test
    fun requestValidationRejectsWhatMustNotReachTheProvider() {
        val base = LookupRequest("делать из мухи слона", SourceLanguage.RU, listOf(TargetLanguage.DE, TargetLanguage.EN))

        fun violationsOf(request: LookupRequest): List<String> =
            (RequestValidator.validate(request) as RequestValidator.Result.Invalid).violations

        assertEquals(listOf("phrase: must contain 1-160 characters"), violationsOf(base.copy(phrase = "")), "an empty phrase")
        assertEquals(
            listOf("phrase: contains 161 characters, above the 160 limit"),
            violationsOf(base.copy(phrase = "a".repeat(100) + "🙂".repeat(61))),
            "161 code points",
        )
        assertEquals(
            listOf("phrase: contains control characters"),
            violationsOf(base.copy(phrase = "делать\u0085из мухи слона")),
            "NEL inside the phrase, even though it would normalize away",
        )
        assertEquals(
            listOf("phrase: empty after normalization"),
            violationsOf(base.copy(phrase = " \u00A0\u00A0 ")),
            "a whitespace-only phrase, even though it is within the length limits",
        )
        assertEquals(
            listOf("targetLanguages: must be de, en in that order"),
            violationsOf(base.copy(targetLanguages = listOf(TargetLanguage.EN, TargetLanguage.DE))),
            "reversed targets",
        )
        assertEquals(
            listOf("targetLanguages: must be de, en in that order"),
            violationsOf(base.copy(targetLanguages = listOf(TargetLanguage.DE))),
            "one target",
        )
    }

    @Test
    fun malformedRequestDocumentsFailToParse() {
        val wire = fixtureText("wire/lookup-request.json")
        val cases = listOf(
            "unknown property" to wire.replaceFirst("\"phrase\":", "\"sense\": \"literal\", \"phrase\":"),
            "numeric phrase" to wire.replaceFirst("\"делать из мухи слона\"", "42"),
            "wrong source language" to wire.replaceFirst("\"ru\"", "\"en\""),
            "unknown target language" to wire.replaceFirst("\"en\"", "\"fr\""),
            "targets as a scalar" to wire.replaceFirst("""["de", "en"]""", "\"de\""),
            // §4 "invalid language selection": the contract labels are exact
            // strings, and surrounding spaces are part of a submitted label,
            // not decoration to trim away.
            "padded source language" to wire.replaceFirst("\"ru\"", "\" ru \""),
            "padded first target language" to wire.replaceFirst("\"de\"", "\" de \""),
            "padded second target language" to wire.replaceFirst("\"en\"", "\" en \""),
            "trailing document" to "$wire{}",
        )
        for ((label, text) in cases) {
            assertThrows(JacksonException::class.java, {
                mapper.readValue(text, LookupRequest::class.java)
            }, "$label must not parse as a lookup request")
        }
    }

    // ── source equality ─────────────────────────────────────────────────────

    @Test
    fun generatedContentMustCarryTheSearchedPhraseNormalizedEqual() {
        val fake = mapper.convertValue(fixture("fake/make-mountain.json"), CardContent::class.java)
        val key = LookupKey.of(SourceLanguage.RU, "делать из мухи слона")
        assertEquals(
            emptyList<String>(),
            CardContentValidator.validateGeneratedContent(fake, key),
            "the fake provider's output must satisfy its own key",
        )

        // the key may have been submitted with different case or spacing; the stored
        // display form only has to be normalized-equal to it
        val restatedKey = LookupKey.of(SourceLanguage.RU, "Делать\u00A0из\u00A0мухи\u00A0слона")
        assertEquals(
            emptyList<String>(),
            CardContentValidator.validateGeneratedContent(fake, restatedKey),
            "a restated submission is the same search",
        )

        assertEquals(
            listOf("source.phrase: normalized text does not match the searched phrase"),
            CardContentValidator.validateGeneratedContent(fake, LookupKey.of(SourceLanguage.RU, "делать из муху слона")),
            "a different inflection is a different search",
        )
    }

    @Test
    fun editsMustCarryTheStoredSourceVerbatim() {
        val stored = mapper.convertValue(fixture("fake/make-mountain.json"), CardContent::class.java)
        val storedSource = stored.source.copy(phrase = "Делать из мухи слона") // display form as filed
        val current = stored.copy(source = storedSource)

        assertEquals(
            emptyList<String>(),
            CardContentValidator.validateEditContent(current, storedSource),
            "the verbatim phrase must be accepted",
        )

        assertEquals(
            listOf("source.phrase: must equal the stored card's phrase verbatim"),
            CardContentValidator.validateEditContent(stored, storedSource),
            "normalization has no role in an edit: the card's stored casing is not the editor's to fix",
        )

        val nbsp = stored.copy(source = storedSource.copy(phrase = "Делать\u00A0из\u00A0мухи\u00A0слона"))
        assertEquals(
            listOf("source.phrase: must equal the stored card's phrase verbatim"),
            CardContentValidator.validateEditContent(nbsp, storedSource),
            "swapped NBSP is not the stored phrase",
        )
    }

    // ── canonical UTC timestamps ────────────────────────────────────────────

    // ── wire exactness: labels, required fields, and scalar types ──────────

    /**
     * Architect round 1: `" ru "` and `[" de ","en"]` decoded into valid
     * language selections because Jackson's built-in enum lookup trims the
     * incoming text before matching and no feature turns that off. [DomainJson]
     * now installs exact-label deserializers, and this pins it for every wire
     * enum, not just the request languages: only the written contract label
     * parses, everything padded, miscased, numeric, or null is rejected.
     */
    @Test
    fun wireEnumsAcceptOnlyTheirExactContractLabels() {
        val contractLabels: List<Pair<Class<*>, List<Pair<String, Any>>>> = listOf(
            SourceLanguage::class.java to listOf("ru" to SourceLanguage.RU),
            TargetLanguage::class.java to listOf("de" to TargetLanguage.DE, "en" to TargetLanguage.EN),
            OriginStatus::class.java to listOf("imagery" to OriginStatus.IMAGERY, "unknown" to OriginStatus.UNKNOWN),
            ServedFrom::class.java to listOf("stored" to ServedFrom.STORED, "generated" to ServedFrom.GENERATED),
            ApiErrorCode::class.java to ApiErrorCode.entries.map { it.wireValue to it as Any },
            LookupStreamErrorCode::class.java to LookupStreamErrorCode.entries.map { it.wireValue to it as Any },
        )
        for ((contractClass, labels) in contractLabels) {
            val name = contractClass.simpleName
            assertEquals(labels.size, contractClass.enumConstants!!.size, "$name: the label list must cover the enum")
            for ((label, value) in labels) {
                assertEquals("\"$label\"", mapper.writeValueAsString(value), "$name: must be written with the contract label")
                assertEquals(value, mapper.readValue("\"$label\"", contractClass), "$name: the exact label must parse")
                for (bad in listOf("\" $label \"", "\"$label \"", "\" $label\"", "\"${label.uppercase()}\"", "\"\"", "42", "null")) {
                    assertThrows(JacksonException::class.java, {
                        mapper.readValue(bad, contractClass)
                    }, "$name: $bad must not parse as a $name value")
                }
            }
        }
    }

    /**
     * Architect round 1: the mapper accepted a missing, `null`, numeric, or
     * quoted `retryable` on the `invalid_request` envelope, a history page with
     * no `nextBefore`, and a Base64 `requestId`. §4 fixes the envelope as
     * `{code,message,retryable}`, a page as `{items,nextBefore}` (explicit null
     * at the end), IDs as decimal and UUID *strings* — presence and JSON type
     * are part of the contract, so every one of these deviations is now a parse
     * failure while the fixtures themselves keep decoding.
     */
    @Test
    fun wireDocumentsMustCarryTheirRequiredFieldsWithTheirExactJsonTypes() {
        fun envelopeCopy(): ObjectNode = DomainJson.readDocument(fixtureText("wire/error.json")).deepCopy<ObjectNode>()

        for ((label, mutate) in listOf(
            "retryable missing" to { n: ObjectNode -> n.remove("retryable") },
            "retryable null" to { n: ObjectNode -> n.set<JsonNode>("retryable", NullNode.getInstance()) },
            "retryable numeric" to { n: ObjectNode -> n.put("retryable", 0) },
            "retryable quoted" to { n: ObjectNode -> n.put("retryable", "false") },
            "code missing" to { n: ObjectNode -> n.remove("code") },
            "message missing" to { n: ObjectNode -> n.remove("message") },
        )) {
            val doc = envelopeCopy()
            mutate(doc)
            assertThrows(JacksonException::class.java, {
                mapper.readValue(mapper.writeValueAsString(doc), ApiError::class.java)
            }, "an invalid_request envelope with $label must not parse")
        }
        assertEquals(
            false,
            mapper.readValue(fixtureText("wire/error.json"), ApiError::class.java).retryable,
            "the envelope with a real boolean keeps parsing",
        )

        for ((label, text) in listOf(
            "retryable missing" to """{"code":"busy","message":"Server busy"}""",
            "retryable null" to """{"code":"busy","message":"Server busy","retryable":null}""",
            "retryable quoted" to """{"code":"busy","message":"Server busy","retryable":"true"}""",
            "retryable numeric" to """{"code":"busy","message":"Server busy","retryable":1}""",
        )) {
            assertThrows(JacksonException::class.java, {
                mapper.readValue(text, LookupStreamError::class.java)
            }, "a lookup_error frame with $label must not parse")
        }

        fun pageCopy(): ObjectNode = DomainJson.readDocument(fixtureText("wire/history-page.json")).deepCopy<ObjectNode>()

        // nextBefore is required on the wire: §4 ends history with an explicit
        // `nextBefore: null`, so omitting the field is a partial document, not
        // the end — while explicit null must keep parsing and keep being
        // written back out.
        val noCursor = pageCopy().also { it.remove("nextBefore") }
        assertThrows(JacksonException::class.java, {
            mapper.readValue(mapper.writeValueAsString(noCursor), HistoryPage::class.java)
        }, "a page without nextBefore must not parse")
        val endOfHistory = pageCopy().also { it.set<JsonNode>("nextBefore", NullNode.getInstance()) }
        val endPage = mapper.readValue(mapper.writeValueAsString(endOfHistory), HistoryPage::class.java)
        assertEquals(null, endPage.nextBefore, "explicit nextBefore: null parses as the end of history")
        val endPageWire = mapper.writeValueAsString(endPage)
        assertTrue("\"nextBefore\":null" in endPageWire, "and the end of history must write the field back out: $endPageWire")
        val numericCursor = pageCopy().also { it.put("nextBefore", 42) }
        assertThrows(JacksonException::class.java, {
            mapper.readValue(mapper.writeValueAsString(numericCursor), HistoryPage::class.java)
        }, "a numeric nextBefore is a type violation")
        val noItems = pageCopy().also { it.remove("items") }
        assertThrows(JacksonException::class.java, {
            mapper.readValue(mapper.writeValueAsString(noItems), HistoryPage::class.java)
        }, "a page without items must not parse")

        // ID fields are contract UUID strings — the dashed hex form of the
        // contract's UUID_PATTERN — never the Base64 encoding Jackson's stock
        // UUID reader would invent a different UUID from.
        assertThrows(JacksonException::class.java, {
            mapper.readValue("""{"requestId":"ZYSJsn822AWKAmxfHpu0Jw=="}""", LookupAccepted::class.java)
        }, "a Base64 requestId must not decode as a UUID")
        assertThrows(JacksonException::class.java, {
            mapper.readValue("""{"requestId":" a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27 "}""", LookupAccepted::class.java)
        }, "a padded requestId must not decode as a UUID")
        assertEquals(
            UUID.fromString("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"),
            mapper.readValue("""{"requestId":"A1E4C9B2-7F36-4D85-8A02-6C5F1E9B4D27"}""", LookupAccepted::class.java).requestId,
            "the contract's UUID_PATTERN is [0-9a-fA-F], so letter case is not a rejection",
        )
        val base64IdCard = mapper.createObjectNode()
        base64IdCard.put("id", "ZYSJsn822AWKAmxfHpu0Jw==")
        base64IdCard.put("revision", 1)
        base64IdCard.put("updatedAt", "2026-12-11T10:05:00.412377Z")
        base64IdCard.set<JsonNode>("provenance", DomainJson.readDocument("""{"origin":"seed"}"""))
        base64IdCard.set<JsonNode>("content", fixture("fake/make-mountain.json"))
        assertThrows(JacksonException::class.java, {
            decodeCard(base64IdCard)
        }, "the card id is a contract UUID string too")
    }

    @Test
    fun onlyTheCanonicalUtcShapeIsAcceptedAndEmitted() {
        val accepted = listOf(
            "2026-12-11T10:05:00.412377Z", // updatedAt in both .sse fixtures
            "2026-12-11T10:06:12.089154Z", // lookedUpAt in the history fixture
            "2026-12-11T09:00:00Z",
            "2026-12-11T09:00:00.5Z",
            "2026-12-11T09:00:00.123456789Z",
            "2028-02-29T00:00:00.5Z",
        )
        for (text in accepted) {
            assertEquals(text, CanonicalUtc.format(CanonicalUtc.parse(text)), "$text must round-trip unchanged")
        }

        val rejected = listOf(
            "2026-12-11T09:00:00z", // lowercase Z
            "2026-12-11T09:00:00.25z",
            "2026-12-11t09:00:00Z", // lowercase T
            "2026-12-11 09:00:00Z", // space instead of T
            "2026-12-11T09:00:00", // no designator
            "2026-12-11T09:00:00.Z", // a dot is not a fraction
            "2026-12-11", // date only
            "2026-12-11T09:00:00+00:00", // numeric offset even when it denotes UTC
            "2026-12-11T09:00:00+01:00",
            "2026-02-30T00:00:00Z", // calendar-impossible
            "2027-02-29T00:00:00Z", // February on a common year
            "2026-13-01T00:00:00Z",
            "2026-12-11T24:00:00Z", // midnight carried as 24:00
            "2026-12-11T09:60:00Z",
            "2026-12-11T09:00:61Z", // leap second
            "2026-12-11T09:00:00.1234567890Z", // ten fraction digits
        )
        for (text in rejected) {
            assertThrows(DateTimeException::class.java, { CanonicalUtc.parse(text) }, "$text must be rejected")
        }

        // the serializer writes the canonical form: uppercase Z, a fraction only
        // when nonzero, trailing fraction zeros dropped
        assertEquals("\"2026-12-11T09:00:00Z\"", mapper.writeValueAsString(Instant.parse("2026-12-11T09:00:00Z")))
        assertEquals("\"2026-12-11T10:05:00.412377Z\"", mapper.writeValueAsString(CanonicalUtc.parse("2026-12-11T10:05:00.4123770Z")))
    }

    /**
     * `utcDateTime` allows a fraction of 1 to 9 digits — `[0-9]{1,9}` in the
     * schema, nanosecond precision or coarser — and a whole second carries none,
     * so 0 to 9 digits is the accepted range, and it must be accepted on *both*
     * time fields: `updatedAt` on a card and `lookedUpAt` on a history row.
     * Nothing finer is truncated into a nanosecond: `.1234567890Z` is rejected by
     * the schema and by this JVM alike, so a document that passes the shared
     * contract is never refused here for a form the backend could represent.
     */
    @Test
    fun bothTimeFieldsAcceptEveryFractionUpToNanosecondsAndRejectFinerStamps() {
        val contentJson = mapper.writeValueAsString(fixture("fake/make-mountain.json"))
        fun cardWireWith(updatedAt: String): String =
            """{"id":"6f7a2b1c-9d8e-4f0a-8b6c-2d1e0f9a8b7c","revision":1,""" +
                """"updatedAt":"$updatedAt","provenance":{"origin":"seed"},"content":$contentJson}"""

        fun pageWithLookedUpAt(lookedUpAt: String): ObjectNode {
            val page = DomainJson.readDocument(fixtureText("wire/history-page.json")).deepCopy<ObjectNode>()
            (page.get("items").get(0) as ObjectNode).put("lookedUpAt", lookedUpAt)
            return page
        }

        // None of these fractions ends in a zero, so an accepted stamp must also
        // print back exactly as it arrived, on both fields.
        val significantDigits = "123456789"
        val accepted = listOf("2026-12-11T09:00:00Z") + (1..9).map { "2026-12-11T09:00:00.${significantDigits.take(it)}Z" }
        assertEquals(10, accepted.size, "the sweep must cover 0 through 9 fraction digits")
        for (stamp in accepted) {
            val instant = CanonicalUtc.parse(stamp)
            assertEquals(stamp, CanonicalUtc.format(instant), "$stamp must round-trip unchanged")

            val card = mapper.readValue(cardWireWith(stamp), Card::class.java)
            assertEquals(instant, card.updatedAt, "a card with updatedAt $stamp must decode as that instant")
            val cardWire = mapper.writeValueAsString(card)
            assertTrue("\"updatedAt\":\"$stamp\"" in cardWire, "and must be written back as $stamp: $cardWire")

            val pageWire = mapper.writeValueAsString(pageWithLookedUpAt(stamp))
            val page = mapper.readValue(pageWire, HistoryPage::class.java)
            assertEquals(instant, page.items[0].lookedUpAt, "a history row with lookedUpAt $stamp must decode as that instant")
            val pageOut = mapper.writeValueAsString(page)
            assertTrue("\"lookedUpAt\":\"$stamp\"" in pageOut, "and must be written back as $stamp: $pageOut")
        }

        // inside the limit, trailing zeros are legal input and carry no precision:
        // the instant is the same one, so it prints without them
        assertEquals("2026-12-11T09:00:00.5Z", CanonicalUtc.format(CanonicalUtc.parse("2026-12-11T09:00:00.500000000Z")))
        assertEquals("2026-12-11T09:00:00Z", CanonicalUtc.format(CanonicalUtc.parse("2026-12-11T09:00:00.000000000Z")))

        for (stamp in listOf(
            "2026-12-11T09:00:00.1234567890Z", // ten digits: finer than an Instant can hold
            "2026-12-11T09:00:00.1234567890123456789Z",
            "2026-12-11T09:00:00.0000000000Z", // ten zeros are still ten digits
        )) {
            assertThrows(DateTimeException::class.java, { CanonicalUtc.parse(stamp) }, "$stamp is finer than a nanosecond")
            assertThrows(JacksonException::class.java, {
                mapper.readValue(cardWireWith(stamp), Card::class.java)
            }, "a card with updatedAt $stamp must not decode")
            val pageWire = mapper.writeValueAsString(pageWithLookedUpAt(stamp))
            assertThrows(JacksonException::class.java, {
                mapper.readValue(pageWire, HistoryPage::class.java)
            }, "a history row with lookedUpAt $stamp must not decode")
        }
    }

    // ── shared API and stream error types ───────────────────────────────────

    @Test
    fun apiErrorCodesCarryTheContractStatusesAndRetryability() {
        data class CodeCase(val code: ApiErrorCode, val wire: String, val status: Int, val retryable: Boolean)
        val table = listOf(
            CodeCase(ApiErrorCode.INVALID_REQUEST, "invalid_request", 400, false),
            CodeCase(ApiErrorCode.MISSING_IDEMPOTENCY_KEY, "missing_idempotency_key", 400, false),
            CodeCase(ApiErrorCode.INVALID_EVENT_CURSOR, "invalid_event_cursor", 400, false),
            CodeCase(ApiErrorCode.UNAUTHORIZED, "unauthorized", 401, false),
            CodeCase(ApiErrorCode.JOB_UNAUTHORIZED, "job_unauthorized", 401, false),
            CodeCase(ApiErrorCode.FORBIDDEN_ORIGIN, "forbidden_origin", 403, false),
            CodeCase(ApiErrorCode.ADMIN_REQUIRED, "admin_required", 403, false),
            CodeCase(ApiErrorCode.TERMS_REQUIRED, "terms_required", 403, false),
            CodeCase(ApiErrorCode.JOB_FORBIDDEN, "job_forbidden", 403, false),
            CodeCase(ApiErrorCode.NOT_FOUND, "not_found", 404, false),
            CodeCase(ApiErrorCode.ACCOUNT_DELETION_PENDING, "account_deletion_pending", 409, false),
            CodeCase(ApiErrorCode.IDEMPOTENCY_CONFLICT, "idempotency_conflict", 409, false),
            CodeCase(ApiErrorCode.LOOKUP_IN_PROGRESS, "lookup_in_progress", 409, true),
            CodeCase(ApiErrorCode.STALE_BASE, "stale_base", 409, false),
            CodeCase(ApiErrorCode.PROPOSAL_ALREADY_DECIDED, "proposal_already_decided", 409, false),
            CodeCase(ApiErrorCode.REPORT_ALREADY_DECIDED, "report_already_decided", 409, false),
            CodeCase(ApiErrorCode.SENSE_REMOVED, "sense_removed", 409, false),
            CodeCase(ApiErrorCode.RATE_LIMITED, "rate_limited", 429, true),
            CodeCase(ApiErrorCode.STALE_REVISION, "stale_revision", 412, false),
            CodeCase(ApiErrorCode.PAYLOAD_TOO_LARGE, "payload_too_large", 413, false),
            CodeCase(ApiErrorCode.UNSUPPORTED_MEDIA_TYPE, "unsupported_media_type", 415, false),
            CodeCase(ApiErrorCode.PRECONDITION_REQUIRED, "precondition_required", 428, false),
            CodeCase(ApiErrorCode.BUSY, "busy", 503, true),
            CodeCase(ApiErrorCode.STORAGE_FAILURE, "storage_failure", 503, true),
        )
        assertEquals(table.size, ApiErrorCode.entries.size, "the envelope code set is closed")
        for (case in table) {
            assertEquals(case.wire, case.code.wireValue, "wire label")
            assertEquals(case.status, case.code.status, "HTTP status for ${case.wire}")
            assertEquals(case.retryable, case.code.retryable, "retryable for ${case.wire}")
        }

        val wire = fixtureText("wire/error.json")
        val error = mapper.readValue(wire, ApiError::class.java)
        assertEquals(ApiErrorCode.INVALID_REQUEST, error.code)
        assertEquals("Phrase must contain 1-160 characters, sourceLanguage must be ru, and targetLanguages must be de, en in that order.", error.message)
        assertEquals(false, error.retryable)
        assertEquals(DomainJson.readDocument(wire), mapper.valueToTree<JsonNode>(error), "the envelope must round-trip")

        assertThrows(JacksonException::class.java, {
            mapper.readValue(wire.replace("\"invalid_request\"", "\"teapot\""), ApiError::class.java)
        }, "an unknown envelope code must not parse")
        assertThrows(IllegalArgumentException::class.java, {
            ApiError(ApiErrorCode.BUSY, "message", false)
        }, "retryable must agree with the code")
        assertThrows(IllegalArgumentException::class.java, {
            ApiError(ApiErrorCode.NOT_FOUND, " ", false)
        }, "a blank message is not an error message")
        assertThrows(IllegalArgumentException::class.java, {
            ApiError(ApiErrorCode.NOT_FOUND, "🙂".repeat(501), false)
        }, "501 code points exceeds the message cap")
    }

    @Test
    fun streamErrorCodesCarryTheContractRetryability() {
        data class CodeCase(val code: LookupStreamErrorCode, val wire: String, val retryable: Boolean)
        val table = listOf(
            CodeCase(LookupStreamErrorCode.UNSUPPORTED_PHRASE, "unsupported_phrase", false),
            CodeCase(LookupStreamErrorCode.INVALID_PROVIDER_OUTPUT, "invalid_provider_output", false),
            CodeCase(LookupStreamErrorCode.LOOKUP_IN_PROGRESS, "lookup_in_progress", true),
            CodeCase(LookupStreamErrorCode.BUSY, "busy", true),
            CodeCase(LookupStreamErrorCode.PROVIDER_TIMEOUT, "provider_timeout", true),
            CodeCase(LookupStreamErrorCode.PROVIDER_UNAVAILABLE, "provider_unavailable", true),
            CodeCase(LookupStreamErrorCode.STORAGE_FAILURE, "storage_failure", true),
            CodeCase(LookupStreamErrorCode.PROVIDER_UNCERTAIN, "provider_uncertain", true),
        )
        assertEquals(table.size, LookupStreamErrorCode.entries.size, "the stream code set is closed")
        for (case in table) {
            assertEquals(case.wire, case.code.wireValue, "wire label")
            assertEquals(case.retryable, case.code.retryable, "retryable for ${case.wire}")
        }

        assertThrows(IllegalArgumentException::class.java, {
            LookupStreamError(LookupStreamErrorCode.BUSY, "message", false)
        }, "a retryable code may not claim retryable=false")
        assertThrows(IllegalArgumentException::class.java, {
            LookupStreamError(LookupStreamErrorCode.UNSUPPORTED_PHRASE, "message", true)
        }, "a non-retryable code may not claim retryable=true")
    }

    // ── history types ───────────────────────────────────────────────────────

    @Test
    fun historyPagesKeepBigintIdsAsExactDecimalStringsAndPhraseTextAsSubmitted() {
        val wire = fixtureText("wire/history-page.json")
        val page = mapper.readValue(wire, HistoryPage::class.java)

        assertEquals(2, page.items.size)
        val newest = page.items[0]
        assertEquals("9007199254740997", newest.id, "ids above 2^53-1 are decimal strings, never floats")
        assertEquals("делать из мухи слона", newest.phrase, "each row keeps its phrase exactly as submitted")
        assertEquals(0, page.items[1].phrase.indexOf('Д'), "including capitalization — history rows show submissions, not keys")
        assertEquals(CanonicalUtc.parse("2026-12-11T10:06:12.089154Z"), newest.lookedUpAt)
        assertEquals("9007199254740993", page.nextBefore, "the cursor is the last returned id")

        val reSerialized = mapper.writeValueAsString(page)
        assertTrue("\"9007199254740997\"" in reSerialized, "ids must be quoted strings on the wire: $reSerialized")
        assertEquals(DomainJson.readDocument(wire), mapper.valueToTree<JsonNode>(page), "the page must round-trip")

        val ok = HistoryItem(
            id = "42",
            cardId = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45",
            phrase = "делать из мухи слона",
            sourceLanguage = "ru",
            lookedUpAt = Instant.parse("2026-12-11T09:00:00Z"),
            outcome = "completed",
        )
        assertThrows(IllegalArgumentException::class.java, { ok.copy(id = "0x2a") }, "a history id is a decimal string")
        assertThrows(IllegalArgumentException::class.java, { ok.copy(cardId = "not-a-uuid") }, "a card id is a UUID string")
        assertThrows(IllegalArgumentException::class.java, { ok.copy(phrase = "") }, "an empty phrase cannot be a history row")
        assertThrows(IllegalArgumentException::class.java, { ok.copy(phrase = "🙂".repeat(161)) }, "161 code points exceed the phrase cap")
        assertThrows(IllegalArgumentException::class.java, { ok.copy(outcome = "complete") }, "outcome must be in the contract's vocabulary")
        assertThrows(IllegalArgumentException::class.java, { ok.copy(cardId = null) }, "a completed item must carry its card")
        assertThrows(IllegalArgumentException::class.java, { ok.copy(outcome = "invalid_request") }, "a refused item must carry no card")
        assertThrows(IllegalArgumentException::class.java, { page.copy(nextBefore = "9007199254740993x") }, "a cursor must be a decimal string")
        assertEquals(HistoryPage(page.items, null), page.copy(nextBefore = null), "null means the end of the log")
    }

    // ── SSE streams ─────────────────────────────────────────────────────────

    private data class Frame(val event: String, val data: String)

    /**
     * Strict reader for the contract's frame rule (quoted from the fixtures):
     * "each frame is one `event:` line and one `data:` line (a single UTF-8
     * JSON object on one line), followed by a blank line" — and "`: ` lines
     * are SSE comments; a client must ignore them anywhere."
     */
    private fun parseFrames(name: String, text: String): List<Frame> {
        require(text.endsWith("\n\n")) { "$name: the last frame must be followed by a blank line" }
        val frames = mutableListOf<Frame>()
        for (block in text.split("\n\n")) {
            val lines = block.lines().filterNot { it.isBlank() || it.startsWith(":") }
            if (lines.isEmpty()) continue // comment-only preamble
            require(lines.size == 2) { "$name: a frame is exactly one event: line and one data: line, got $lines" }
            require(lines[0].startsWith("event:")) { "$name: expected an event: line, got ${lines[0]}" }
            require(lines[1].startsWith("data:")) { "$name: expected a data: line, got ${lines[1]}" }
            frames += Frame(lines[0].substring(6).trim(), lines[1].substring(5).trim())
        }
        return frames
    }

    private fun readStream(name: String, path: String): List<Pair<String, JsonNode>> {
        val frames = parseFrames(name, fixtureText(path))
        assertTrue(frames.isNotEmpty() && frames[0].event == "accepted", "$name: a stream starts with accepted, got ${frames.map { it.event }}")
        val terminalIndexes = frames.indices.filter { frames[it].event == "complete" || frames[it].event == "lookup_error" }
        assertEquals(1, terminalIndexes.size, "$name: exactly one terminal event")
        assertEquals(frames.size - 1, terminalIndexes[0], "$name: the terminal event must be last")
        return frames.map { frame ->
            assertTrue(frame.event in setOf("accepted", "preview", "complete", "lookup_error"), "$name: unknown event ${frame.event}")
            frame.event to DomainJson.readDocument(frame.data)
        }
    }

    @Test
    fun sseFixturesDecodeIntoTypedStreamEvents() {
        val fakeContent = mapper.convertValue(fixture("fake/make-mountain.json"), CardContent::class.java)
        val wireCard = Card(
            id = UUID.fromString("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"),
            revision = 1L,
            updatedAt = CanonicalUtc.parse("2026-12-11T10:05:00.412377Z"),
            provenance = GeneratedProvenance("fake", "fake-deterministic", "poc-1"),
            content = fakeContent,
        )

        // generated.sse: accepted -> preview -> complete
        val generated = readStream("generated.sse", "wire/generated.sse")
        assertEquals(listOf("accepted", "preview", "complete"), generated.map { it.first })
        assertEquals(
            UUID.fromString("a1e4c9b2-7f36-4d85-8a02-6c5f1e9b4d27"),
            mapper.convertValue(generated[0].second, LookupAccepted::class.java).requestId,
        )
        assertEquals(
            LookupPreview(fakeContent.meaning, TargetLanguage.DE, fakeContent.targets[0].variants[0]),
            mapper.convertValue(generated[1].second, LookupPreview::class.java),
            "the preview mirrors the first German variant of the fake fixture",
        )
        val generatedComplete = mapper.convertValue(generated[2].second, LookupComplete::class.java)
        assertEquals(wireCard, generatedComplete.card, "the complete card is the fake fixture in the card envelope")
        assertEquals(ServedFrom.GENERATED, generatedComplete.servedFrom)

        // stored.sse: accepted -> complete; the complete card equals the
        // generated one as JSON values (the two fixtures agree on its content)
        val stored = readStream("stored.sse", "wire/stored.sse")
        assertEquals(listOf("accepted", "complete"), stored.map { it.first }, "a stored hit skips the preview")
        assertEquals(
            UUID.fromString("b7d3f2c8-5a91-4e6b-9c74-1f8d2a3b6e05"),
            mapper.convertValue(stored[0].second, LookupAccepted::class.java).requestId,
        )
        val storedComplete = mapper.convertValue(stored[1].second, LookupComplete::class.java)
        assertEquals(ServedFrom.STORED, storedComplete.servedFrom)
        assertEquals(wireCard, storedComplete.card, "the stored complete carries the same envelope, generated provenance included")

        // error.sse: accepted -> lookup_error
        val errored = readStream("error.sse", "wire/error.sse")
        assertEquals(listOf("accepted", "lookup_error"), errored.map { it.first })
        assertEquals(
            LookupStreamError(LookupStreamErrorCode.UNSUPPORTED_PHRASE, "Phrase is not in the seed data — no provider output was available for it.", false),
            mapper.convertValue(errored[1].second, LookupStreamError::class.java),
        )
    }

    @Test
    fun malformedSseFramesFailTheFrameRule() {
        val stored = fixtureText("wire/stored.sse")
        val firstFrameEnd = stored.indexOf("\n\n")
        fun inject(line: String): String = stored.substring(0, firstFrameEnd) + "\n" + line + stored.substring(firstFrameEnd)

        // comments may appear anywhere — including inside a frame — and change nothing
        val commented = parseFrames("stored.sse", inject(": keep-alive"))
        assertEquals(2, commented.size, "an in-frame comment must be ignored")
        assertEquals(listOf("accepted", "complete"), commented.map { it.event })

        val cases = listOf(
            "a duplicate field line" to inject("data: {}"),
            "a foreign field line" to inject("id: 1"),
            "a missing data line" to stored.replace("data: {\"requestId\":\"b7d3f2c8-5a91-4e6b-9c74-1f8d2a3b6e05\"}\n", ""),
            "no blank line at the end" to stored.removeSuffix("\n"),
        )
        for ((label, text) in cases) {
            assertThrows(IllegalArgumentException::class.java, {
                parseFrames("stored.sse", text)
            }, "$label must fail the frame rule")
        }
    }

    // ── the packaged contract itself ────────────────────────────────────────

    @Test
    fun thePackagedSchemaIsSelfContainedDraft202012SoNothingResolvesRemotely() {
        val schemaText = checkNotNull(javaClass.classLoader.getResourceAsStream(CardContentSchema.CONTENT_CLASSPATH)) {
            "${CardContentSchema.CONTENT_CLASSPATH} is not on the test classpath — backend/build.gradle.kts packages contract/ from the repository root"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
        val schema = DomainJson.readDocument(schemaText)

        assertEquals("https://json-schema.org/draft/2020-12/schema", schema.get("\$schema").asText(), "the validator dialect and the document must agree")
        assertEquals(CardContentSchema.CONTENT_IRI, schema.get("\$id").asText(), "the document must carry the IRI the loader answers")

        // every reference is an internal pointer: nothing in the document can
        // send the validator to the network, whatever its loaders are configured to
        val refs = mutableListOf<String>()
        fun walk(node: JsonNode) {
            when {
                node is ObjectNode -> node.fields().forEach { (key, value) ->
                    if (key == "\$ref") refs += value.asText()
                    walk(value)
                }
                node is ArrayNode -> node.forEach { walk(it) }
            }
        }
        walk(schema)
        assertTrue(refs.isNotEmpty(), "the document shares definitions, so internal refs are expected")
        for (ref in refs) {
            assertTrue(ref.startsWith("#/"), "$ref must be an internal pointer")
        }

        assertTrue(schema.get("properties").has("targets"), "the packaged document is the content schema")
        assertEquals(false, schema.path("additionalProperties").asBoolean(true), "the root must forbid unknown properties")
    }

    /**
     * Architect round 1: with only the allowlist loader configured, a `$ref`
     * to an external IRI *reached the network* — in NetworkNT 1.5.9 a null
     * from a custom loader falls through to the factory's default URI loader
     * (verified: it fails with an UnknownHostException). The denying loader
     * behind the allowlist must refuse such a reference before any connection
     * is attempted. A dead HTTPS proxy is configured for the duration: had the
     * factory opened a connection, the failure would read as a connection
     * error; the denial message proves the chain stopped at the loader.
     */
    @Test
    fun anExternalReferenceIsDeniedByTheLoaderBeforeAnyConnectionAttempt() {
        val schemaText = checkNotNull(javaClass.classLoader.getResourceAsStream(CardContentSchema.CONTENT_CLASSPATH)) {
            "${CardContentSchema.CONTENT_CLASSPATH} is not on the test classpath"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
        val external = "https://schema.invalid/other.json" // a host under the RFC 2606 .invalid TLD, never resolvable
        val externalRefSchema = DomainJson.readDocument(schemaText).deepCopy<ObjectNode>()
        val refParent = externalRefSchema.findParents("\$ref").first() as ObjectNode
        refParent.put("\$ref", external)
        val content = fixture("fake/make-mountain.json")

        val previousHost = System.setProperty("https.proxyHost", "127.0.0.1")
        val previousPort = System.setProperty("https.proxyPort", "1") // closed port: any real fetch would trip it
        try {
            val failure = assertThrows(Throwable::class.java, {
                CardContentSchema.compiledSchema(externalRefSchema).validate(content)
            }, "a \$ref pointing outside the packaged document must not resolve")
            val chain = generateSequence<Throwable>(failure) { it.cause }
                .mapNotNull { it.message }
                .joinToString("; ")
            assertTrue("not allowed to be loaded" in chain, "the denying loader must be the one that answers, got: $chain")
            assertTrue(external in chain, "the denial must name the IRI it refused, got: $chain")
            assertTrue("UnknownHost" !in chain && "connect" !in chain.lowercase(), "no connection may have been attempted, got: $chain")
        } finally {
            if (previousHost == null) System.clearProperty("https.proxyHost") else System.setProperty("https.proxyHost", previousHost)
            if (previousPort == null) System.clearProperty("https.proxyPort") else System.setProperty("https.proxyPort", previousPort)
        }
    }
}
