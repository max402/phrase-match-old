package dev.phrasematch.android.lookup

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.LookupEvent
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

// The shared lookup vectors, run against the Android screen.
//
// Every row of `contract/fixtures/mobile/lookup-scenarios.json` is driven here
// through the same seams the behavioural tests use — a stream the test feeds frame
// by frame, a store that counts the two collections separately, a connectivity flag,
// a pinned clock — so a row is reproduced without a backend, without a device and
// without a clock anyone has to wait on (AC1).
//
// The comparison is the ADR's own. A row lists the states a user of that stimulus
// passes through, and the screen's published states are collapsed by name before
// being compared: `accepted` and a repeated snapshot are progress, not a state, so
// they never appear (item 3). A row's `failureCode` and `retryable` are read back
// off the failure on screen — the server's own code when an envelope is behind the
// failure, null for the ones this device classified — and its two write counts are
// read off the store, which counts a cache snapshot and a device-history row
// separately and refuses a completion that would downgrade a newer snapshot.
//
// Two stimuli name a frame the transport would still have sent: `cancelled` and
// `superseded` are driven by handing the retired stream the `complete` its own
// fixture carries *after* the user acted, because a harness that dropped the frame
// itself would test nothing. The driver records the refusal, so "the late frame
// arrived and changed nothing" is a comparison and not an assumption.

/** One row of `contract/fixtures/mobile/lookup-scenarios.json`. */
@Serializable
internal data class LookupScenario(
    val id: String,
    /** The wire fixture this stimulus streams, or null for the two stimuli that
     *  never reach the network. */
    val fixture: String?,
    /** The ADR 0001 stimulus this row describes. */
    val stimulus: String,
    /** The collapsed state names this delivery is expected to produce. */
    val states: List<String>,
    /** The server's own code, or null when this device classified the failure. */
    val failureCode: String?,
    /** The flag the screen must carry, or null when there is no failure. */
    val retryable: Boolean?,
    /** Cached card snapshots this delivery owes. */
    val cacheWrites: Int,
    /** Device-history insertions this delivery owes. */
    val deviceHistoryWrites: Int,
)

/** The vectors, decoded from the contract rather than restated here. */
internal fun lookupScenarios(): List<LookupScenario> =
    Json.decodeFromString(FixtureLoader.text("mobile/lookup-scenarios.json"))

/** Every stimulus ADR 0001 names, and the one thing each one is about. */
internal val scenarioStimuli = listOf(
    "normal",
    "omit-preview",
    "error-after-preview",
    "eof-after-preview",
    "cancel-after-preview",
    "supersede-after-preview",
    "provider-timeout",
    "offline-cached",
    "offline-empty",
)

/** The two stimuli that keep the lookup on the device. */
private val OFFLINE_STIMULI = setOf("offline-cached", "offline-empty")

/** The rows whose stimulus is a second submission retiring the one under test. */
private const val SUPERSEDE = "supersede-after-preview"

/** The refusal `error.sse` carries, which is the envelope the
 *  `error-after-preview` stimulus hands to a stream that already showed a preview. */
private fun errorEnvelope(): ApiError =
    wireEvents("error.sse").filterIsInstance<LookupEvent.LookupError>().single().error

/** The `preview` frame a fixture carries, when it carries one. */
private fun previewOf(events: List<LookupEvent>): LookupEvent.Preview? =
    events.filterIsInstance<LookupEvent.Preview>().firstOrNull()

class MobileScenarioTest {

    /** The vectors are the contract, so this suite runs *them*: the rows are read
     *  out of `contract/fixtures/mobile/lookup-scenarios.json`, every stimulus the
     *  ADR names must be among them, every stimulus among them must be one this
     *  suite knows how to drive, and every fixture named must parse through the same
     *  frame decoder the client uses. A row renamed, dropped or invented fails here
     *  instead of quietly reducing the coverage below. */
    @Test
    fun theVectorsAreTheStimuliTheContractNamesAndEveryOneIsDrivable() {
        val scenarios = lookupScenarios()

        assertEquals("the vectors changed row count", 11, scenarios.size)
        assertEquals(
            "the vectors renamed or dropped a row",
            setOf(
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
            ),
            scenarios.map { it.id }.toSet(),
        )
        assertEquals("two rows share an id, so a failure would name the wrong case", scenarios.size, scenarios.map { it.id }.distinct().size)
        assertEquals(
            "the vectors no longer cover exactly the stimuli ADR 0001 names",
            scenarioStimuli.toSet(),
            scenarios.map { it.stimulus }.toSet(),
        )

        for (scenario in scenarios) {
            val id = scenario.id
            assertEquals(
                "$id: only the two stimuli that never reach the network may go without a fixture",
                scenario.stimulus in OFFLINE_STIMULI,
                scenario.fixture == null,
            )
            scenario.fixture?.let { fixture ->
                val events = wireEvents(fixture)
                assertTrue("$id streams a fixture with no frames", events.isNotEmpty())
                assertTrue("$id streams a fixture that never reaches a terminal event", events.last() is LookupEvent.Complete || events.last() is LookupEvent.LookupError)
                assertTrue("$id streams a fixture whose first frame is not `accepted`", events.first() is LookupEvent.Accepted)
            }

            // A row lists the *collapsed* sequence, so it may not repeat a name it
            // just had: the comparison this suite makes is the ADR's, and a vector
            // holding two consecutive equal names would describe a state the screen
            // is not allowed to publish twice.
            assertEquals(
                "$id lists a state sequence that is not collapsed",
                collapse(scenario.states),
                scenario.states,
            )
            assertEquals("$id does not begin where a submission begins", "submitting", scenario.states.first())
            assertTrue("$id does not end where a delivery ends: ${scenario.states}", scenario.states.last() in setOf("complete", "failed", "idle", "provisional"))

            // A row that ends failed says at least one of the two: an interrupted
            // lookup and an offline verdict carry a flag with no code, because no
            // envelope is behind them, and a verdict the backend stated carries both.
            // A row that does not end failed carries neither.
            assertEquals(
                "$id ends as it says it does not, or reports a flag it does not need",
                scenario.states.last() == "failed",
                scenario.retryable != null,
            )
            assertFalse(
                "$id names a failure code with no flag to carry it",
                scenario.failureCode != null && scenario.retryable == null,
            )
            val expectsWrites = scenario.states.last() == "complete"
            assertEquals("$id counts writes its own state sequence rules out", expectsWrites, scenario.deviceHistoryWrites > 0)
            assertEquals("$id owes a snapshot without a history row", scenario.cacheWrites > 0, scenario.deviceHistoryWrites > 0)
        }
    }

    /** AC1, AC5, AC7, AC8, AC17 and AC18 read off the vectors: each of the eleven
     *  stimuli reproduces its row exactly — the states, the failure's code and flag,
     *  and the two write counts — against fakes, with no backend and no local copy.
     *
     *  The counts that are not in the file are checked alongside them, because the
     *  row is only reproducible if the screen got there the way the ADR says: exactly
     *  one request per submission that leaves the device and none for the stimuli that
     *  do not, one snapshot read per submission, a spinner that agrees with what the
     *  screen is doing, and the frame a live transport would still have sent handed to
     *  the two retired streams and refused. */
    @Test
    fun everyLookupScenarioReproducesItsRowAgainstTheScreen() {
        for (scenario in lookupScenarios()) {
            runScenario(scenario)
        }
    }

    /** Drive one row end to end and compare the screen against it. */
    private fun runScenario(scenario: LookupScenario) {
        val id = scenario.id
        val offline = scenario.stimulus in OFFLINE_STIMULI
        val superseded = scenario.stimulus == SUPERSEDE

        lookupTest(connected = !offline) { harness ->
            val events = scenario.fixture?.let { wireEvents(it) }
            val cached = cachedSnapshot()
            if (scenario.stimulus == "offline-cached") harness.store.seed(submittedPhrase, cached)

            harness.viewModel.submit(submittedPhrase)
            advanceUntilIdle()

            if (offline) {
                // Nothing left the device, so the local read has already answered this
                // submission by the time it returns. Its `submitting` step is in the
                // recorded sequence compared below.
                assertEquals("$id: an offline submission is still waiting on something", LookupState.Failed(MobileFailure.Offline), harness.state.lookup)
                assertFalse("$id: an offline submission is still showing progress", harness.state.isRefreshing)
            } else {
                assertEquals("$id: a submission published something other than submitting", LookupState.Submitting, harness.state.lookup)
                // A submission that may leave the device shows progress; one the device
                // refused itself has nothing outstanding to wait for.
                assertTrue("$id: a submission that may leave the device stopped showing progress", harness.state.isRefreshing)
                assertNull("$id: a submission still in progress reports a failure", harness.state.failure)
                assertNull("$id: a fresh submission still shows what the previous delivery left behind", harness.state.cachedCard)
            }

            when (scenario.stimulus) {
                "normal" -> {
                    harness.deliverAll(events!!)
                    harness.client.streams.single().finish()
                }
                "omit-preview" -> {
                    // The frame is simply absent: a provider may answer with `complete`
                    // alone, and the screen must treat that as a whole delivery.
                    harness.deliverAll(events!!.filterNot { it is LookupEvent.Preview })
                    harness.client.streams.single().finish()
                }
                "error-after-preview" -> {
                    harness.deliverAll(framesBeforeTerminal(events!!))
                    harness.client.streams.single().yield(LookupEvent.LookupError(errorEnvelope()))
                    harness.client.streams.single().finish()
                }
                "eof-after-preview" -> {
                    // An EOF where a terminal event belongs: nothing is thrown, the
                    // stream simply stops, and a delivery that stops mid-result has no
                    // result in it.
                    harness.deliverAll(framesBeforeTerminal(events!!))
                    harness.client.streams.single().finish()
                }
                "cancel-after-preview" -> {
                    harness.deliverAll(framesBeforeTerminal(events!!))
                    advanceUntilIdle()
                    harness.viewModel.cancel()
                }
                SUPERSEDE -> {
                    harness.deliverAll(framesBeforeTerminal(events!!))
                    advanceUntilIdle()
                    harness.viewModel.submit(replacementPhrase)
                }
                "provider-timeout" -> {
                    // The fixture's own envelope, with the code and flag this row names:
                    // the stimulus is the backend answering a *timeout*, and what the
                    // screen must do with it is what the row says.
                    harness.deliverAll(framesBeforeTerminal(events!!))
                    val envelope = errorEnvelope()
                    harness.client.streams.single().yield(
                        LookupEvent.LookupError(ApiError(scenario.failureCode!!, envelope.message, scenario.retryable!!)),
                    )
                    harness.client.streams.single().finish()
                }
                "offline-cached", "offline-empty" -> Unit
                else -> throw AssertionError("$id: nothing in this suite drives stimulus ${scenario.stimulus}")
            }

            // The frame a stream that was still connected would have sent, arriving
            // behind the retirement: both retirement stimuli are driven with it, so the
            // zero write counts below are a refusal rather than an absence.
            if (scenario.stimulus == "cancel-after-preview" || superseded) {
                val retired = harness.client.streams.first()
                retired.yield(LookupEvent.Complete(completeEvent(events!!)!!))
                retired.finish()
            }
            advanceUntilIdle()

            // ---- the states the screen moved through -----------------------
            val suffix = if (superseded) listOf("submitting") else emptyList()
            assertEquals(
                "$id: the screen moved through states this row does not name",
                listOf("idle") + scenario.states + suffix,
                harness.stateNames(),
            )
            assertEquals(
                "$id: the transitions the app reported differ from this row",
                scenario.states + suffix,
                harness.log.stateNames(),
            )

            // ---- the failure this row names, if any ------------------------
            val failure = harness.state.failure
            val lookup = harness.state.lookup
            assertEquals("$id: the vectors' failureCode differs from the screen's", scenario.failureCode, failure?.scenarioCode)
            assertEquals("$id: the vectors' retryable flag differs from the screen's", scenario.retryable, failure?.retryable)
            if (scenario.retryable == null) {
                assertNull("$id: a delivery with no failure reports one", failure)
            } else {
                assertTrue("$id: a delivery that failed did not end failed: $lookup", lookup is LookupState.Failed)
            }
            if (offline) {
                assertEquals("$id: an offline submission reported another kind of failure", MobileFailure.Offline, failure)
            }
            if (scenario.stimulus == "eof-after-preview") {
                assertEquals("$id: a stream that stopped before its result is not an interrupted lookup", MobileFailure.Interrupted, failure)
                assertTrue("$id: an interrupted lookup refused a retry", failure!!.retryable)
            }
            if (scenario.stimulus == "provider-timeout") {
                assertEquals(
                    "$id: a provider timeout is not the retryable verdict the vectors name",
                    MobileFailure.Generation("provider_timeout", true),
                    failure,
                )
            }
            if (scenario.id == "unsupported-phrase") {
                assertEquals(
                    "$id: a refusal the backend stated is not the non-retryable verdict it stated",
                    MobileFailure.Generation("unsupported_phrase", false),
                    failure,
                )
            }

            // ---- the two write collections ---------------------------------
            assertEquals("$id: the cached snapshots written differ from this row", scenario.cacheWrites, harness.store.cacheWrites)
            assertEquals("$id: the device-history rows written differ from this row", scenario.deviceHistoryWrites, harness.store.historyWrites)
            assertEquals(
                "$id: `recordCompletion`, the one transaction that writes both, was called a different number of times",
                scenario.deviceHistoryWrites,
                harness.store.completions.size,
            )
            assertEquals("$id: the lookup surface wrote a snapshot outside that transaction", 0, harness.store.upserted.size)
            for (completion in harness.store.completions) {
                assertEquals("$id: a completion wrote text other than what was submitted", submittedPhrase, completion.submittedPhrase)
            }
            // The clock is read once per row recorded — one per completion
            // claimed, plus one per failure recorded through recordFailure.
            assertEquals(
                "$id: the clock was read a different number of times than rows were recorded",
                harness.store.completions.size + harness.store.failureRecords.size,
                harness.clock.reads,
            )

            // ---- how the screen got there ----------------------------------
            val requests = if (offline) 0 else if (superseded) 2 else 1
            assertEquals("$id: the number of lookups sent differs from this stimulus", requests, harness.client.posts.size)
            assertEquals("$id: a lookup was called but never collected, or collected twice", requests, harness.client.calls.size)
            assertEquals("$id: a served stream was never collected", requests, harness.client.streams.count { it.collected })
            assertEquals(
                "$id: the text sent differs from what was submitted",
                if (offline) emptyList() else listOf(submittedPhrase) + if (superseded) listOf(replacementPhrase) else emptyList(),
                harness.client.posts,
            )
            // Every submission reads this scope's snapshot once, whether or not a
            // request leaves the device: for the two stimuli that do not, that read is
            // the whole answer.
            assertEquals(
                "$id: the snapshot reads differ from one per submission",
                if (superseded) 2 else 1,
                harness.store.reads,
            )

            // ---- what the screen shows when the delivery is over -----------
            val shown = harness.state
            assertEquals(
                "$id: the spinner disagrees with what the screen is doing",
                shown.lookup is LookupState.Submitting,
                shown.isRefreshing,
            )
            assertEquals("$id: the snapshot on screen is not the one in the store", shown.cachedCard, harness.store.snapshotFor(submittedPhrase))

            if ("provisional" in scenario.states) {
                val preview = previewOf(events!!)?.preview
                assertNotNull("$id: this delivery streams no preview to show", preview)
                val onScreen = harness.states.mapNotNull { (it.lookup as? LookupState.Provisional)?.preview }
                assertTrue("$id: the screen never showed the preview this delivery carried", onScreen.isNotEmpty())
                assertEquals("$id: the preview on screen is not the one the stream sent", preview, onScreen.first())
            }

            when {
                // The row that ends mid-delivery: the screen shows the request that
                // retired this one, and nothing the first request found is on it.
                superseded -> {
                    assertEquals("$id: the request that superseded this one is not what the screen is showing", LookupState.Submitting, lookup)
                    assertNull("$id: the retired request's snapshot replaced the newer request's screen", shown.cachedCard)
                }
                scenario.states.last() == "complete" -> {
                    assertTrue("$id: this delivery did not end on a completed card: $lookup", lookup is LookupState.Complete)
                    val completed = lookup as LookupState.Complete
                    val delivered = completeCard(events!!)!!
                    assertEquals("$id: the card on screen is not the one the stream delivered", delivered, completed.result.card)
                    assertEquals(
                        "$id: the delivery's own `servedFrom` was rewritten",
                        completeEvent(events!!)!!.servedFrom,
                        completed.result.servedFrom,
                    )
                    assertEquals("$id: the snapshot beside a completed result is not that result", delivered, shown.cachedCard)
                    assertEquals("$id: the screen shows a card the store does not hold", delivered, harness.store.snapshotFor(submittedPhrase))
                    val completion = harness.store.completions.single()
                    assertEquals("$id: the card saved differs from the card delivered", delivered, completion.card)
                    assertEquals("$id: the moment saved is not the injected clock's", harness.clock.fixedAt, completion.completedAt)
                    assertEquals("$id: the history row carries something other than the submitted phrase", submittedPhrase, harness.store.historyEntries().single().phrase)
                    assertEquals("$id: the history row's moment is not the completion's", completion.completedAt, harness.store.historyEntries().single().completedAt)
                }
                scenario.states.last() == "failed" -> {
                    assertTrue("$id: this delivery did not end failed: $lookup", lookup is LookupState.Failed)
                    val wanted = if (scenario.stimulus == "offline-cached") cached else null
                    assertEquals("$id: the snapshot beside the failure is not what this stimulus owes", wanted, shown.cachedCard)
                    if (wanted != null) {
                        assertSame("$id: the snapshot beside the failure was copied or replaced", cached, shown.cachedCard)
                    }
                    if ("provisional" in scenario.states) {
                        // The vectors' own reading of AC8: the preview this delivery
                        // showed is gone once its terminal refusal arrived, and nothing
                        // painted after that verdict.
                        assertTrue("$id: a terminal failure left preview content in place", shown.lookup !is LookupState.Provisional)
                        assertEquals("$id: the screen published a state after its own terminal verdict", "failed", harness.stateNames().last())
                    }
                }
                else -> {
                    assertEquals("$id: a cancelled lookup did not clear the delivery half", LookupState.Idle, lookup)
                    assertNull("$id: a cancelled lookup reports a failure", shown.failure)
                    assertNull("$id: a cancelled lookup kept a snapshot this stimulus never read", shown.cachedCard)
                }
            }

            // ---- the retired request, separately --------------------------
            if (scenario.stimulus == "cancel-after-preview" || superseded) {
                val retired = harness.client.streams.first()
                assertTrue("$id: the retired stream kept running", retired.abandoned)
                assertEquals(
                    "$id: the retired stream was never handed the frame a live transport would still have sent, so its zero writes proved nothing",
                    listOf<Delivery>(Delivery.Frame(LookupEvent.Complete(completeEvent(events!!)!!)), Delivery.End),
                    retired.late,
                )
                assertEquals("$id: the retired stream's frames were not the ones it was given", framesBeforeTerminal(events!!), retired.deliveredFrames)
                assertEquals("$id: the retired request's late completion wrote a history row", scenario.deviceHistoryWrites, harness.store.historyWrites)
                assertEquals("$id: the retired request's late completion wrote a snapshot", scenario.cacheWrites, harness.store.cacheWrites)
            }
            if (superseded) {
                // The request that retired this one is untouched by any of it: it is
                // still collecting, on the text the user submitted second.
                val replacement = harness.client.streams[1]
                assertTrue("$id: the submission that superseded this one was retired with it", replacement.collected && !replacement.abandoned)
            }
        }
    }
}
