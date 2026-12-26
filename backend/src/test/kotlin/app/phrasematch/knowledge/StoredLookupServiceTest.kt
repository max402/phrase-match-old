package app.phrasematch.knowledge

import app.phrasematch.domain.TargetLanguage
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * #353's unit suite for [StoredLookupService] with fakes for the stored
 * port and both provider seams: which branch the navigation read takes, and
 * what each provider is asked, decided without a database.
 *
 * The ticket's provider verdicts, each on the live service:
 *
 * - AC2: a `NotFound` from the store answers `NotFound` with neither
 *   provider consulted, not once; a `Found` with counterparts is returned
 *   untouched with neither provider consulted either;
 * - AC2: a `Found` with no counterparts consults the embedder exactly once;
 *   with no suggestions the original `Found` is returned;
 * - AC3: a `Found` with no counterparts and non-empty suggestions returns
 *   the generator's result — the exact object the generator answers, with
 *   the request and the embedder's suggestions passed through unchanged.
 */
class StoredLookupServiceTest {

    private val senseId = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val otherSenseId = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val request = StoredLookupRequest(senseId, TargetLanguage.DE)

    /** Counts every call each fake receives, with the arguments recorded. */
    private class Fakes(
        var storedAnswer: StoredLookupResult = StoredLookupResult.NotFound,
        var suggestions: List<CounterpartCandidate> = emptyList(),
        var generatedAnswer: StoredLookupResult = StoredLookupResult.NotFound,
    ) {
        var storedCalls = 0
        var embeddingCalls = 0
        var generationCalls = 0
        var lastSuggestRequest: StoredLookupRequest? = null
        var lastGenerateRequest: StoredLookupRequest? = null
        var lastSuggestions: List<CounterpartCandidate>? = null

        val port = object : StoredLookupPort {
            override fun find(request: StoredLookupRequest): StoredLookupResult {
                storedCalls++
                return storedAnswer
            }
        }

        val embedder = CounterpartEmbeddingProvider { request ->
            embeddingCalls++
            lastSuggestRequest = request
            suggestions
        }

        val generator = CounterpartGenerationProvider { request, suggestions ->
            generationCalls++
            lastGenerateRequest = request
            lastSuggestions = suggestions
            generatedAnswer
        }

        fun service() = StoredLookupService(stored = port, generation = generator, embedding = embedder)
    }

    private fun counterpart(targetSenseId: UUID) = CounterpartCandidate(
        assertionId = UUID.randomUUID(),
        targetSenseId = targetSenseId,
        language = "de",
        displayText = "Ein deutscher Ausdruck",
        gloss = "eine Bedeutung",
        storedRank = null,
    )

    private fun foundWithCounterparts() = StoredLookupResult.Found(
        CounterpartProjection(
            schemaVersion = CounterpartProjection.SCHEMA_VERSION,
            senseId = senseId,
            targetLanguage = TargetLanguage.DE,
            revision = 1L,
            gloss = "eine gespeicherte Bedeutung",
            counterparts = listOf(
                RankedCounterpart(
                    assertionId = UUID.randomUUID(),
                    targetSenseId = otherSenseId,
                    language = "de",
                    displayText = "Ein deutscher Ausdruck",
                    gloss = "eine Bedeutung",
                ),
            ),
        ),
    )

    private fun foundEmpty() = StoredLookupResult.Found(
        CounterpartProjection(
            schemaVersion = CounterpartProjection.SCHEMA_VERSION,
            senseId = senseId,
            targetLanguage = TargetLanguage.DE,
            revision = 1L,
            gloss = "eine gespeicherte Bedeutung",
            counterparts = emptyList(),
        ),
    )

    /** AC2: an unknown sense id consults neither provider, not once. */
    @Test
    fun unknownSenseConsultsNeitherProvider() {
        val fakes = Fakes(storedAnswer = StoredLookupResult.NotFound)

        val result = fakes.service().find(request)

        assertSame(StoredLookupResult.NotFound, result)
        assertEquals(1, fakes.storedCalls)
        assertEquals(0, fakes.embeddingCalls, "an unknown id never consults the embedder")
        assertEquals(0, fakes.generationCalls, "an unknown id never consults the generator")
    }

    /** AC2: a stored hit with counterparts is served from storage alone. */
    @Test
    fun storedHitWithCounterpartsConsultsNeitherProvider() {
        val stored = foundWithCounterparts()
        val fakes = Fakes(storedAnswer = stored)

        val result = fakes.service().find(request)

        assertSame(stored, result, "the stored hit is returned untouched")
        assertEquals(1, fakes.storedCalls)
        assertEquals(0, fakes.embeddingCalls)
        assertEquals(0, fakes.generationCalls)
    }

    /** AC2: a sense without counterparts consults the embedder once, and
     *  no suggestions returns the original stored `Found`. */
    @Test
    fun senseWithoutCounterpartsConsultsTheEmbedderOnceAndKeepsTheStoredAnswerWhenNothingIsSuggested() {
        val stored = foundEmpty()
        val fakes = Fakes(storedAnswer = stored, suggestions = emptyList())

        val result = fakes.service().find(request)

        assertSame(stored, result, "with no suggestions the original stored answer is served")
        assertEquals(1, fakes.storedCalls)
        assertEquals(1, fakes.embeddingCalls, "the embedder is consulted exactly once")
        assertSame(request, fakes.lastSuggestRequest, "the embedder receives the original request")
        assertEquals(0, fakes.generationCalls, "with no suggestions the generator stays untouched")
    }

    /** AC3: non-empty suggestions reach the generator, and the generator's
     *  result is served as-is. */
    @Test
    fun senseWithoutCounterpartsReturnsTheGeneratedResult() {
        val suggestion = counterpart(otherSenseId)
        val generated = StoredLookupResult.Found(
            CounterpartProjection(
                schemaVersion = CounterpartProjection.SCHEMA_VERSION,
                senseId = senseId,
                targetLanguage = TargetLanguage.DE,
                revision = 1L,
                gloss = "eine gespeicherte Bedeutung",
                counterparts = listOf(
                    RankedCounterpart(
                        assertionId = UUID.randomUUID(),
                        targetSenseId = otherSenseId,
                        language = "de",
                        displayText = suggestion.displayText,
                        gloss = suggestion.gloss,
                    ),
                ),
            ),
        )
        val fakes = Fakes(
            storedAnswer = foundEmpty(),
            suggestions = listOf(suggestion),
            generatedAnswer = generated,
        )

        val result = fakes.service().find(request)

        assertSame(generated, result, "the generator's result is served unchanged")
        assertTrue(result is StoredLookupResult.Found)
        assertEquals(1, fakes.embeddingCalls)
        assertEquals(1, fakes.generationCalls)
        assertSame(request, fakes.lastGenerateRequest, "the generator receives the original request")
        assertEquals(listOf(suggestion), fakes.lastSuggestions, "the generator receives the embedder's suggestions")
    }
}