package app.phrasematch.knowledge

import app.phrasematch.domain.TargetLanguage
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service

/**
 * #151: the stored sense-navigation read model — the MVP projection served
 * by `GET /api/v2/senses/{senseId}`, its ranking rule, and the port a store
 * implements to answer an exact sense request from stored directed
 * assertions.
 *
 * The legacy CardContent schema requires de then en and uses array position
 * as rank; this projection is deliberately a separate contract
 * (`contract/mvp/counterpart-projection.schema.json`) that keeps the V1 card
 * untouched:
 *
 * - the request names one exact stored sense and one requested target
 *   language; the store filters a sense's outgoing assertions by that target
 *   *before* the projection is built, so a candidate in another language is
 *   never even a candidate;
 * - only approved candidates are ranked: assertions a review has accepted,
 *   of kind `variant` (#108's vocabularies, the same two values V7's CHECK
 *   constraints pin). Unreviewed and rejected claims stay invisible;
 * - every projected counterpart carries the stable directed edge it was
 *   projected through ([RankedCounterpart.assertionId]) and the sense it
 *   points at ([RankedCounterpart.targetSenseId]) — the ids a following
 *   navigation request uses to resolve the destination against its *own*
 *   outgoing assertions;
 * - the served order is the counterpart array's order: array position is
 *   rank, the same convention V1 uses, and [CounterpartRanker] is the only
 *   thing that decides it.
 */

/** One navigation request: an exact stored sense and the target language to filter by. */
data class StoredLookupRequest(
    val senseId: UUID,
    val targetLanguage: TargetLanguage,
)

/**
 * One approved candidate before ranking: what the store's filtered query
 * found on the sense's outgoing assertions. [storedRank] is the
 * reviewer-assigned position (1 = best) the accepted edge carries, null
 * while no reviewer has set it.
 */
data class CounterpartCandidate(
    val assertionId: UUID,
    val targetSenseId: UUID,
    val language: String,
    val displayText: String,
    val gloss: String,
    val storedRank: Int?,
)

/**
 * One ranked counterpart in the projection. [assertionId] is the stable
 * directed edge and [targetSenseId] the sense that edge points at; both are
 * stored ids, so a response repeats them exactly on every request. The
 * served rank is the counterpart's position in the projection array — no
 * separate rank field travels on the wire.
 */
data class RankedCounterpart(
    val assertionId: UUID,
    val targetSenseId: UUID,
    val language: String,
    val displayText: String,
    val gloss: String,
)

/**
 * The versioned projection document. [schemaVersion] is the projection
 * contract's version — 2 for this shape — and travels on the wire so a
 * client can tell shapes apart instead of guessing from fields. [revision]
 * and [gloss] are the requested sense's stored facts: the revision a
 * proposal's `baseRevision` is filed against (#353, for #264), and the
 * sense's published one-sentence meaning.
 */
data class CounterpartProjection(
    val schemaVersion: Int,
    val senseId: UUID,
    val targetLanguage: TargetLanguage,
    val revision: Long,
    val gloss: String,
    val counterparts: List<RankedCounterpart>,
) {
    companion object {
        /** The version of the MVP counterpart-projection contract. */
        const val SCHEMA_VERSION: Int = 2
    }
}

/** What the stored probe answered: the projection, or no stored sense at all. */
sealed interface StoredLookupResult {
    /** The sense exists; [projection] is its served, target-filtered counterpart list. */
    data class Found(val projection: CounterpartProjection) : StoredLookupResult

    /** No sense is stored under the requested id. */
    data object NotFound : StoredLookupResult
}

/**
 * The stored lookup port (#151): an exact sense in, its ranked projection
 * out. [JooqKnowledgeStore](app.phrasematch.storage.JooqKnowledgeStore) is
 * the production implementation — it filters the sense's outgoing accepted
 * variant assertions by the requested target language in the query itself,
 * so an exact usable hit costs one read and never reaches a provider.
 */
interface StoredLookupPort {
    fun find(request: StoredLookupRequest): StoredLookupResult
}

/**
 * Suggests candidate counterparts for a request the stored probe could not
 * fully answer — the embedding seam of the navigation flow. Vector-based
 * candidate *retrieval* is out of #151's scope; this is the seam it will
 * arrive through, consulted only when the stored probe found a sense but
 * no counterpart for the requested target language (#353).
 */
fun interface CounterpartEmbeddingProvider {
    fun suggest(request: StoredLookupRequest): List<CounterpartCandidate>
}

/**
 * Materializes a projection from the candidates an embedder suggested — the
 * generation seam of the navigation flow, likewise consulted only when the
 * stored probe found the sense but no counterpart to serve.
 */
fun interface CounterpartGenerationProvider {
    fun generate(request: StoredLookupRequest, suggestions: List<CounterpartCandidate>): StoredLookupResult
}

/**
 * #151's default embedding seam: nothing is suggested until the
 * vector-retrieval work lands. A stored sense with no counterpart therefore
 * keeps its empty stored projection.
 */
@Component
class NoSuggestionCounterpartEmbedder : CounterpartEmbeddingProvider {
    override fun suggest(request: StoredLookupRequest): List<CounterpartCandidate> = emptyList()
}

/**
 * #151's default generation seam: with no suggestions to materialize there
 * is nothing to generate, so it answers [StoredLookupResult.NotFound].
 */
@Component
class NotFoundCounterpartGenerator : CounterpartGenerationProvider {
    override fun generate(
        request: StoredLookupRequest,
        suggestions: List<CounterpartCandidate>,
    ): StoredLookupResult = StoredLookupResult.NotFound
}

/**
 * The navigation read the route serves: the stored probe first, the two
 * provider seams only for what the stored probe could not answer (#353
 * corrected the order).
 *
 * - a sense id no row carries answers [StoredLookupResult.NotFound] with
 *   neither provider consulted, not once — the id itself is missing, so
 *   there is nothing to suggest against;
 * - a stored sense whose accepted, target-filtered assertions project at
 *   least one counterpart is served entirely from storage: neither
 *   [CounterpartGenerationProvider] nor [CounterpartEmbeddingProvider] is
 *   called;
 * - a stored sense with **no** counterpart for the requested target language
 *   consults [CounterpartEmbeddingProvider] once — the stored walk ran and
 *   found nothing, which is exactly what an embedder can fill. No
 *   suggestions returns the stored [StoredLookupResult.Found] untouched;
 *   suggestions in hand reach [CounterpartGenerationProvider], whose result
 *   is served as-is.
 */
@Service
class StoredLookupService(
    private val stored: StoredLookupPort,
    private val generation: CounterpartGenerationProvider,
    private val embedding: CounterpartEmbeddingProvider,
) {

    fun find(request: StoredLookupRequest): StoredLookupResult {
        val hit = stored.find(request)
        if (hit is StoredLookupResult.NotFound) {
            // The id itself is unknown: neither provider is consulted.
            return StoredLookupResult.NotFound
        }
        val found = hit as StoredLookupResult.Found
        if (found.projection.counterparts.isNotEmpty()) {
            return found
        }
        val suggestions = embedding.suggest(request)
        if (suggestions.isEmpty()) {
            return found
        }
        return generation.generate(request, suggestions)
    }
}
