package app.phrasematch.knowledge

import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.PhraseNormalization
import java.util.UUID

/**
 * #150: the approved seed input for the directed knowledge tables, and the
 * rule that turns it into stored identity.
 *
 * The shape is #108's reviewed ontology sketch, reduced to what the seed
 * carries: meaning-knot keys, expression keys with their senses, and
 * directed assertions between named source and target senses with the
 * evidence locators behind them. Everything is keyed by a fixture-local key
 * string; [KnowledgeSeed.problems] is the validation gate the import runs
 * before it writes anything, in the same spirit as the seed-card fixtures'
 * contract validation — a curated seed that names a sense nobody declared
 * fails loudly rather than importing half a graph.
 *
 * Identity is derived, never random: every stored row's uuid is a
 * name-based UUID of the record's own key ([seedExpressionId] and friends),
 * the [seedCardId](app.phrasematch.storage.seedCardId) decision applied to
 * the knowledge tables. Importing the same fixture twice therefore files the
 * same records under the same ids on every database, which is what makes the
 * import repeatable and "the same sense and assertion IDs" checkable.
 */

/** One language-independent meaning knot the senses can be compared around. */
data class SeedMeaningKnot(val key: String, val label: String)

/** One conventional meaning of one expression, classified under a meaning knot. */
data class SeedSense(val key: String, val gloss: String, val meaningKnot: String)

/** One surface phrase in one language, with the senses it carries. */
data class SeedExpression(
    val key: String,
    val language: String,
    val displayText: String,
    val senses: List<SeedSense>,
) {
    /**
     * The stored normalized form: [PhraseNormalization.normalize] of the
     * display text, the same canonical form V1's keys take. Deriving it
     * here — not accepting it in the fixture — keeps the fixture and the
     * stored identity from disagreeing about what a phrase normalizes to.
     */
    val normalizedText: String
        get() = PhraseNormalization.normalize(displayText)
}

/** One source-and-locator pair; the same pair cited twice is one row. */
data class SeedEvidence(val source: String, val locator: String)

/** A sense named by its expression's key and the sense's key within it. */
data class SeedSenseRef(val expression: String, val sense: String)

/**
 * One directed claim: [source] is claimed as a counterpart of [target].
 * Direction is data — the reverse claim, if it exists, is its own record.
 * [rank] is the reviewer-assigned position (1 = best) and stays null until
 * a reviewer sets it.
 */
data class SeedDirectedAssertion(
    val source: SeedSenseRef,
    val target: SeedSenseRef,
    val kind: String,
    val reviewStatus: String,
    val rank: Int?,
    val evidence: List<SeedEvidence>,
)

/**
 * The whole approved seed: meaning knots, expressions with their senses,
 * and the directed assertions between them. [parse] reads it with the
 * contract's one strict JSON configuration, so an unknown property, a wrong
 * type, or a missing field is a rejection, never a silent default;
 * [problems] then checks what the shape cannot express — dangling references
 * and duplicate keys — before any insert runs.
 */
data class KnowledgeSeed(
    val meaningKnots: List<SeedMeaningKnot>,
    val expressions: List<SeedExpression>,
    val directedAssertions: List<SeedDirectedAssertion>,
) {

    /**
     * Every reason this seed cannot be imported, empty when it can. The list
     * is sorted so a failure reads the same way every run.
     */
    fun problems(): List<String> {
        val problems = mutableListOf<String>()

        fun requireNotBlank(what: String, value: String) {
            if (value.isBlank()) problems.add("$what is blank")
        }

        fun <T> requireUnique(what: String, values: List<T>) {
            values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.forEach {
                problems.add("$what \"$it\" appears more than once")
            }
        }

        val knotKeys = meaningKnots.map { it.key }
        requireUnique("meaning knot key", knotKeys)
        meaningKnots.forEach { knot ->
            requireNotBlank("meaning knot key \"${knot.key}\"", knot.key)
            requireNotBlank("meaning knot label \"${knot.key}\"", knot.label)
        }

        val expressionKeys = expressions.map { it.key }
        requireUnique("expression key", expressionKeys)
        requireUnique(
            "expression language and normalized text",
            expressions.map { it.language to it.normalizedText },
        )
        val senseRefs = mutableSetOf<SeedSenseRef>()
        expressions.forEach { expression ->
            requireNotBlank("expression key", expression.key)
            requireNotBlank("expression language \"${expression.key}\"", expression.language)
            requireNotBlank("expression display text \"${expression.key}\"", expression.displayText)
            // #353: the projection contract bounds the display text at 160
            // code points, so a seed that could never be served whole is
            // refused at the import.
            if (PhraseNormalization.codePointLength(expression.displayText) > DISPLAY_TEXT_MAX_CODE_POINTS) {
                problems.add(
                    "expression display text \"${expression.key}\" is ${PhraseNormalization.codePointLength(expression.displayText)} " +
                        "code points; at most $DISPLAY_TEXT_MAX_CODE_POINTS are allowed",
                )
            }
            requireUnique("sense key of expression \"${expression.key}\"", expression.senses.map { it.key })
            expression.senses.forEach { sense ->
                requireNotBlank("sense key \"${sense.key}\" of expression \"${expression.key}\"", sense.key)
                requireNotBlank("gloss of sense \"${sense.key}\"", sense.gloss)
                // #353: the projection contract bounds every gloss at 400
                // code points, the same import gate applied to the sense text.
                if (PhraseNormalization.codePointLength(sense.gloss) > GLOSS_MAX_CODE_POINTS) {
                    problems.add(
                        "gloss of sense \"${sense.key}\" of expression \"${expression.key}\" is ${PhraseNormalization.codePointLength(sense.gloss)} " +
                            "code points; at most $GLOSS_MAX_CODE_POINTS are allowed",
                    )
                }
                if (sense.meaningKnot !in knotKeys) {
                    problems.add("sense \"${sense.key}\" of expression \"${expression.key}\" names unknown meaning knot \"${sense.meaningKnot}\"")
                }
                senseRefs += SeedSenseRef(expression.key, sense.key)
            }
        }

        // The assertion id covers only the directed pair, so a seed carrying
        // the same source-and-target assertion twice would file the second
        // claim on a conflict skip while its evidence still linked — the
        // pair is rejected here instead.
        requireUnique("directed assertion source and target", directedAssertions.map { it.source to it.target })

        directedAssertions.forEach { assertion ->
            for ((side, ref) in listOf("source" to assertion.source, "target" to assertion.target)) {
                if (ref !in senseRefs) {
                    problems.add("assertion ${side} names undeclared sense \"${ref.expression}#${ref.sense}\"")
                }
            }
            if (assertion.source == assertion.target) {
                problems.add("assertion \"${assertion.source.expression}#${assertion.source.sense}\" claims a sense against itself")
            }
            if (assertion.kind !in ASSERTION_KINDS) {
                problems.add("assertion \"${assertion.source.expression}#${assertion.source.sense}\" has unknown kind \"${assertion.kind}\"")
            }
            if (assertion.reviewStatus !in REVIEW_STATUSES) {
                problems.add("assertion \"${assertion.source.expression}#${assertion.source.sense}\" has unknown review status \"${assertion.reviewStatus}\"")
            }
            val rank = assertion.rank
            if (rank != null && rank < 1) {
                problems.add("assertion \"${assertion.source.expression}#${assertion.source.sense}\" has rank $rank; ranks start at 1")
            }
            requireUnique(
                "evidence locator of assertion \"${assertion.source.expression}#${assertion.source.sense}\"",
                assertion.evidence.map { it.source to it.locator },
            )
            assertion.evidence.forEach { evidence ->
                requireNotBlank("evidence source \"${evidence.locator}\"", evidence.source)
                requireNotBlank("evidence locator of assertion \"${assertion.source.expression}#${assertion.source.sense}\"", evidence.locator)
            }
        }

        return problems.sorted()
    }

    companion object {
        /** The projection contract's display-text bound (#353). */
        const val DISPLAY_TEXT_MAX_CODE_POINTS = 160

        /** The projection contract's gloss bound (#353). */
        const val GLOSS_MAX_CODE_POINTS = 400

        /** #108's controlled vocabulary for what an assertion claims. */
        val ASSERTION_KINDS = setOf("variant", "warning")

        /** #108's controlled vocabulary for what review has decided. */
        val REVIEW_STATUSES = setOf("unreviewed", "accepted", "rejected")

        /**
         * Reads one seed document with the contract's strict JSON
         * configuration: unknown properties, wrong types and missing fields
         * are rejections. Reference and vocabulary checks are [problems]'
         * job and run before the import writes anything.
         */
        fun parse(text: String): KnowledgeSeed =
            DomainJson.mapper.convertValue(DomainJson.readDocument(text), KnowledgeSeed::class.java)
    }
}

private const val ID_NAMESPACE = "phrasematch-knowledge-v1"

/**
 * The name-based UUID of one knowledge row: namespace, the record kind, and
 * the record's own key parts, joined by the zero bytes a key part can never
 * contain (the same joiners [seedCardId](app.phrasematch.storage.seedCardId)
 * uses and why).
 */
internal fun knowledgeId(kind: String, vararg parts: String): UUID =
    UUID.nameUUIDFromBytes(
        (listOf(ID_NAMESPACE, kind) + parts).joinToString("\u0000")
            .toByteArray(Charsets.UTF_8),
    )

internal fun seedExpressionId(language: String, normalizedText: String): UUID =
    knowledgeId("expression", language, normalizedText)

internal fun seedMeaningKnotId(key: String): UUID =
    knowledgeId("meaning-knot", key)

internal fun seedSenseId(language: String, normalizedText: String, senseKey: String): UUID =
    knowledgeId("sense", language, normalizedText, senseKey)

internal fun seedAssertionId(sourceSenseId: UUID, targetSenseId: UUID): UUID =
    knowledgeId("assertion", sourceSenseId.toString(), targetSenseId.toString())

internal fun seedEvidenceId(source: String, locator: String): UUID =
    knowledgeId("evidence", source, locator)