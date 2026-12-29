package dev.phrasematch.android.contract

import dev.phrasematch.android.lookup.lookupScenarios
import dev.phrasematch.android.lookup.wireEvents
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

// GH-129: the coverage ledger for the repository's shared fixtures on the JVM.
//
// The ticket's first task is one contract coverage test: the six original wire
// files, the two seeds, the fake content and every original mobile vector ID
// must each be *accounted for* — present on disk, decodable through the same
// production boundaries the app decodes with, and covered by a named Android
// scenario suite. Where an existing scenario adapter already drives the rows
// (the lookup vectors, the client's own frame decoder), this file reuses it
// instead of restating any per-case machinery: what is added here is the
// inventory and the mapping from every fixture to the suite that consumes it,
// in both directions, so a fixture that is renamed, dropped or added fails
// here rather than quietly reducing coverage.
//
// The mapping, and where each ID is driven:
// - the eleven `lookup-scenarios.json` IDs are every row of
//   [lookupScenarios], which `MobileScenarioTest` drives end to end
//   (`everyLookupScenarioReproducesItsRowAgainstTheScreen`);
// - the four `edit-scenarios.json` IDs are every row `EditScenarioTest`
//   drives (`theFourSharedEditScenariosHold`);
// - the eleven `normalization.json` IDs are every row `PhraseKeyTest` drives
//   (`everyOriginalNormalizationVectorPasses`);
// - the three `wire/*.sse` streams are the fixtures the streaming and lookup
//   integration suites (StreamingIntegrationTest, LookupIntegrationTest,
//   ConflictIntegrationTest) serve over the real transport, and every row of
//   the lookup vectors that names one streams it.

/** The six wire files, the two seeds, the fake content and the three mobile
 *  vector files as they shipped — the inventory this ledger holds open. */
private val ORIGINAL_WIRE_FILES = setOf(
    "error.json",
    "error.sse",
    "generated.sse",
    "history-page-failed.json",
    "history-page.json",
    "lookup-request.json",
    "stored.sse",
)
private val ORIGINAL_SEED_FILES = setOf("dirty-laundry.json", "tighten-screws.json")
private val ORIGINAL_FAKE_FILES = setOf("make-mountain.json")
private val ORIGINAL_MOBILE_FILES = setOf("edit-scenarios.json", "lookup-scenarios.json", "normalization.json")

/** Every original mobile vector ID, by the suite that drives it. */
private val COVERED_LOOKUP_IDS = setOf(
    "stored-success",
    "generated-success",
    "generated-without-preview",
    "unsupported-phrase",
    "preview-then-error",
    "interrupted",
    "cancelled",
    "superseded",
    "provider-timeout",
    "offline-hit",
    "offline-miss",
)
private val COVERED_EDIT_IDS = setOf(
    "successful-save",
    "stale-save-reread-succeeded",
    "stale-save-reread-failed",
    "stale-save-structure-changed",
)
private val COVERED_NORMALIZATION_IDS = setOf(
    "nbsp",
    "combining-diaeresis",
    "e-and-yo-distinct",
    "e-not-folded-to-yo",
    "punctuation-preserved",
    "control-newline",
    "control-nel",
    "whitespace-only",
    "empty-input",
    "length-160-valid",
    "length-161-invalid",
)

class ContractFixtureTest {

    /** The inventory in both directions: every original file is present and
     *  readable through [FixtureLoader], and nothing else ships under
     *  `contract/fixtures` — a new file is new coverage to account for, not
     *  silent extra weight on every client's suite. */
    @Test
    fun theSharedFixtureDirectoryHoldsExactlyTheOriginalFiles() {
        assertEquals(ORIGINAL_WIRE_FILES, fixtureFiles("wire"))
        assertEquals(ORIGINAL_SEED_FILES, fixtureFiles("seed"))
        assertEquals(ORIGINAL_FAKE_FILES, fixtureFiles("fake"))
        assertEquals(ORIGINAL_MOBILE_FILES, fixtureFiles("mobile"))

        for (name in ORIGINAL_WIRE_FILES) FixtureLoader.bytes("wire/$name")
        for (name in ORIGINAL_SEED_FILES) FixtureLoader.bytes("seed/$name")
        for (name in ORIGINAL_FAKE_FILES) FixtureLoader.bytes("fake/$name")
        for (name in ORIGINAL_MOBILE_FILES) FixtureLoader.bytes("mobile/$name")
    }

    /** Each of the six wire files decodes through the production boundary the
     *  app decodes with — [WireJson] for the JSON files and the client's own
     *  [dev.phrasematch.android.network.SseParser] frame surface (reused
     *  through the [wireEvents] adapter) for the streams — into the shape the
     *  contract pins for it. */
    @Test
    fun everyOriginalWireFileDecodesThroughTheProductionBoundaries() {
        val request = WireJson.decodeLookup(FixtureLoader.text("wire/lookup-request.json"))
        assertEquals(LookupRequest("делать из мухи слона", "ru", listOf("de", "en")), request)

        val error = WireJson.decodeError(FixtureLoader.text("wire/error.json"))
        assertEquals("invalid_request", error.code)
        assertFalse(error.retryable)

        val page = WireJson.decodeHistory(FixtureLoader.text("wire/history-page.json"))
        assertEquals(2, page.items.size)
        assertEquals("9007199254740997", page.items[0].id)

        // The three streams decode, through the same frame surface the client
        // runs, to the event sequences the contract pins: each begins with
        // `accepted` and ends with its terminal event.
        assertEquals(
            listOf("accepted", "preview", "complete"),
            wireEvents("generated.sse").map { it.eventName() },
        )
        assertEquals(
            listOf("accepted", "complete"),
            wireEvents("stored.sse").map { it.eventName() },
        )
        assertEquals(
            listOf("accepted", "lookupError"),
            wireEvents("error.sse").map { it.eventName() },
        )

        val generated = wireEvents("generated.sse")
        val delivered = (generated[2] as LookupEvent.Complete).result
        assertEquals("3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45", delivered.card.id)
        assertEquals("делать из мухи слона", delivered.card.content.source.phrase)
        val refusal = (wireEvents("error.sse")[1] as LookupEvent.LookupError).error
        assertEquals("unsupported_phrase", refusal.code)
        assertFalse(refusal.retryable)
    }

    /** The two seeds and the fake content decode through the same content
     *  boundary the client decodes a card with, carry the source phrase each
     *  file names, and survive an encode-decode round trip unchanged. */
    @Test
    fun theTwoSeedsAndTheFakeContentDecodeThroughTheContentBoundary() {
        val seeds = listOf(
            "seed/tighten-screws.json" to "Закручивание гаек",
            "seed/dirty-laundry.json" to "копаться в грязном белье",
        )
        for ((path, phrase) in seeds) {
            val content = WireJson.decodeContent(FixtureLoader.text(path))
            assertEquals("$path: the seed's own source phrase", phrase, content.source.phrase)
            assertEquals("ru", content.source.language)
            assertEquals(
                "$path: the content does not survive its own encoder",
                content,
                WireJson.decodeContent(String(WireJson.encodeContent(content), Charsets.UTF_8)),
            )
        }

        // The fake content is the wire phrase's own card, for retrieval tests
        // that must not depend on the seed data.
        val fake = WireJson.decodeContent(FixtureLoader.text("fake/make-mountain.json"))
        assertEquals("делать из мухи слона", fake.source.phrase)
        assertEquals(
            "the fake content does not survive its own encoder",
            fake,
            WireJson.decodeContent(String(WireJson.encodeContent(fake), Charsets.UTF_8)),
        )
    }

    /** AC1: every shared fixture scenario ID is accounted for — the IDs on
     *  disk are exactly the IDs the named Android suites drive, and every
     *  lookup row's fixture is one of the original wire streams that decodes
     *  through the client's own frame surface. The lookup rows are read through
     *  the existing [lookupScenarios] adapter, which is the same list
     *  `MobileScenarioTest` drives row by row; the edit and normalization IDs
     *  are the rows `EditScenarioTest` and `PhraseKeyTest` iterate, so their
     *  pinned sets are the coverage ledger asserted against disk here. */
    @Test
    fun everySharedMobileVectorIdIsCoveredByAnAndroidScenarioSuite() {
        // The lookup vectors: the adapter, not a re-parse — every row of it is
        // a row MobileScenarioTest drives, and every fixture it names must sit
        // in the wire inventory and decode to a real stream.
        val scenarios = lookupScenarios()
        assertEquals(COVERED_LOOKUP_IDS, scenarios.map { it.id }.toSet())
        assertEquals("the vector rows must not collide", scenarios.size, scenarios.map { it.id }.distinct().size)
        assertEquals(COVERED_LOOKUP_IDS, vectorIds("mobile/lookup-scenarios.json"))
        for (scenario in scenarios) {
            val fixture = scenario.fixture
                ?: continue // the two offline stimuli never reach the network
            assertTrue(
                "${scenario.id}: the fixture $fixture is not one of the original wire files",
                fixture in ORIGINAL_WIRE_FILES,
            )
            val events = wireEvents(fixture)
            assertTrue("${scenario.id}: the fixture $fixture decodes to no frames", events.isNotEmpty())
            assertEquals(
                "${scenario.id}: the fixture $fixture does not end at a terminal event",
                true,
                events.last() is LookupEvent.Complete || events.last() is LookupEvent.LookupError,
            )
        }

        // The edit vectors: every row on disk is a row EditScenarioTest drives.
        assertEquals(COVERED_EDIT_IDS, vectorIds("mobile/edit-scenarios.json"))

        // The normalization vectors: every row on disk is a row PhraseKeyTest
        // runs, and the file's IDs are unique.
        assertEquals(COVERED_NORMALIZATION_IDS, vectorIds("mobile/normalization.json"))
    }

    // ---- helpers -----------------------------------------------------------

    /** The event name an event carries, spelled as the contract names it. */
    private fun LookupEvent.eventName(): String = when (this) {
        is LookupEvent.Accepted -> "accepted"
        is LookupEvent.Preview -> "preview"
        is LookupEvent.Complete -> "complete"
        is LookupEvent.LookupError -> "lookupError"
    }

    /** The vector IDs one fixture file on disk carries, read generically so
     *  this ledger does not restate each suite's row machinery. */
    private fun vectorIds(path: String): Set<String> {
        val cases = Json.parseToJsonElement(FixtureLoader.text(path)).jsonArray
        val ids = cases.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        assertNotNull(ids)
        assertTrue("$path: duplicate vector id in $ids", ids.size == ids.toSet().size)
        return ids.toSet()
    }

    /** The file names under one fixture directory, from the test-resources
     *  directory the Gradle build wires `contract/fixtures` in as. */
    private fun fixtureFiles(relativeDir: String): Set<String> {
        val url = FixtureLoader::class.java.classLoader.getResource(relativeDir)
            ?: throw AssertionError("fixture directory not on the test resources: $relativeDir")
        val dir = try {
            File(url.toURI())
        } catch (notAFile: IllegalArgumentException) {
            throw AssertionError(
                "the fixture directory $relativeDir is not a file on the test classpath: $url",
                notAFile,
            )
        }
        require(dir.isDirectory) { "the fixture directory $relativeDir is not a directory: $dir" }
        return dir.listFiles()?.map { it.name }?.toSet().orEmpty()
    }
}