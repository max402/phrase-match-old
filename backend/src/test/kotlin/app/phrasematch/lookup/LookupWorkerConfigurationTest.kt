package app.phrasematch.lookup

import app.phrasematch.domain.LookupRequest
import app.phrasematch.identity.LookupOwnerId
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment

/**
 * GH-169: the worker's own startup guard, proved without a Spring context. The
 * [LookupJobWorker] bean is built while the fixture provider is the selected one —
 * every `phrasematch.provider.live.*` setting blank or blank-valued, the shipped
 * default — and the start is refused when the worker is enabled beside a selected
 * ordinary live adapter, because §7's dispatch/outcome records and lease renewal do
 * not exist yet: a slow live call would outlast its lease and lose its result at the
 * commit, and nothing settles such a job without paying for a second call. The guard
 * reads the provider configuration's own selection rule
 * ([app.phrasematch.provider.OrdinaryLiveProviderCondition]'s), so the two can never
 * disagree about what the environment says.
 */
class LookupWorkerConfigurationTest {

    private val configuration = LookupWorkerConfiguration()

    @Test
    fun workerBeanIsBuiltWhileTheFixtureProviderIsSelected() {
        val worker = buildWorker(MockEnvironment())
        assertNotNull(worker) { "the fixture-provider configuration still starts the enabled worker" }

        // A blank-valued live setting is the fixture provider's default too — the same
        // reading OrdinaryLiveProviderCondition applies.
        assertNotNull(
            buildWorker(MockEnvironment().withProperty("phrasematch.provider.live.api-key", "   ")),
        ) { "a blank-valued live setting must not refuse the worker" }
    }

    @Test
    fun workerBeanIsRefusedBesideTheOrdinaryLiveProvider() {
        val environment = MockEnvironment().withProperty("phrasematch.provider.live.model", "a-live-model")
        val failure = assertFailsWith<IllegalStateException> { buildWorker(environment) }
        val message = checkNotNull(failure.message)
        assertTrue(message.contains("phrasematch.provider.live")) {
            "the refusal names the settings it is about, got \"$message\""
        }
        assertTrue(message.contains(LookupWorkerConfiguration.ENABLED_PROPERTY)) {
            "the refusal names the setting the owner can turn off instead, got \"$message\""
        }
    }

    /** The worker bean method exactly as Spring calls it, over stub seams and [environment]. */
    private fun buildWorker(environment: MockEnvironment): LookupJobWorker =
        configuration.lookupJobWorker(EmptyJobStore, LostClaimCommit, { JobExecutionOutcome.StorageFailure }, Clock.systemUTC(), environment)

    private object EmptyJobStore : LookupJobStore {
        override fun submit(owner: LookupOwnerId, key: String, request: LookupRequest, accountPrincipal: UUID?): SubmitJobResult =
            SubmitJobResult.LookupInProgress(null)

        override fun claimNext(now: Instant): JobClaim? = null

        override fun readAdmittedWork(jobId: UUID): JobWork? = null

        override fun append(claim: JobClaim, event: LookupJobEventData): AppendEventResult =
            AppendEventResult.ClaimLost

        override fun findJob(jobId: UUID): LookupJob? = null

        override fun findReplay(owner: LookupOwnerId, key: String, request: LookupRequest): LookupJob? = null

        override fun readEvents(jobId: UUID, after: Long): List<LookupJobEvent> = emptyList()
    }

    private object LostClaimCommit : JobResultCommit {
        override fun commit(claim: JobClaim, result: ValidatedLookupResult): CommittedLookup =
            CommittedLookup.ClaimLost
    }
}
