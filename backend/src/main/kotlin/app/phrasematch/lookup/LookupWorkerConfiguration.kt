package app.phrasematch.lookup

import app.phrasematch.provider.KnowledgeProviderConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata

/**
 * GH-169: the wiring for the bounded job worker — the [LookupJobWorker] bean and the
 * [JobProcessor] that runs claimed jobs through [GenerationPipeline] — kept in the
 * lookup tree beside the worker they assemble.
 *
 * Both beans are registered only when `phrasematch.lookup-worker.enabled` is true,
 * and the default is off: a live provider must not run under this worker until §7's
 * dispatch/outcome records and lease renewal exist (the same precondition
 * [app.phrasematch.provider.KnowledgeProviderConfiguration] states for the ordinary
 * live adapter — a re-run after a storage failure would pay for a second call, and a
 * call longer than the 60-second lease loses its claim). Left off, the worker bean is
 * absent, its poll scheduler never starts, and no job is claimed on its behalf — which
 * is also what keeps a development or test start free of a background claimer racing
 * its own admitted rows.
 *
 * While those prerequisites are missing the worker refuses to be wired beside that
 * adapter rather than quietly overriding it: [lookupJobWorker] checks the live
 * provider's own selection rule ([ordinaryLiveProviderSelected], the rule
 * [app.phrasematch.provider.OrdinaryLiveProviderCondition] applies) and fails the
 * start when the worker is enabled and any `phrasematch.provider.live.*` setting is
 * set. A slow live call would otherwise occupy the worker beyond its lease and lose
 * its result at the commit, and nothing settles such a job without a second paid call.
 * The fixture provider — every one of those settings blank, the shipped default —
 * leaves the worker free to start when it is enabled.
 *
 * The two beans carry the approved operation deadline through the [JobClaim] they
 * pass to the pipeline: the claim is issued by [LookupJobStore.claimNext] on the
 * injected clock, so its lease expiry is the operation deadline and its token fences
 * every write the pipeline makes. [PipelineJobProcessor] reads the claimed row's own
 * admission record through [LookupJobStore.readAdmittedWork] — the pair
 * [GenerationPipeline] needs and the ledger's claim does not return — and hands the
 * job to the pipeline outside any transaction of its own.
 */
@Configuration(proxyBeanMethods = false)
class LookupWorkerConfiguration {

    /**
     * The worker bean: present only when the worker is enabled, so its lifecycle
     * never runs by default, and refused when the ordinary live provider is selected
     * alongside it — see this class's documentation for the precondition.
     */
    @Bean
    @Conditional(LookupWorkerEnabledCondition::class)
    fun lookupJobWorker(
        jobStore: LookupJobStore,
        commit: JobResultCommit,
        processor: JobProcessor,
        clock: java.time.Clock,
        environment: Environment,
    ): LookupJobWorker {
        check(!ordinaryLiveProviderSelected(environment)) {
            "the lookup job worker cannot run while an ordinary live provider is selected, because §7's " +
                "dispatch/outcome records and lease renewal do not exist yet — leave every " +
                "phrasematch.provider.live.* setting blank or set phrasematch.lookup-worker.enabled=false"
        }
        return LookupJobWorker(jobStore, commit, processor, clock)
    }

    /** The processing port: [GenerationPipeline] adapted to the worker's single-argument claim call. */
    @Bean
    @Conditional(LookupWorkerEnabledCondition::class)
    fun pipelineJobProcessor(pipeline: GenerationPipeline, jobStore: LookupJobStore): JobProcessor =
        PipelineJobProcessor(pipeline, jobStore)

    companion object {
        /** The setting that selects whether the worker beans exist at all; default off. */
        internal const val ENABLED_PROPERTY = "phrasematch.lookup-worker.enabled"

        /**
         * Whether the ordinary live provider is the selected one: exactly the rule
         * [app.phrasematch.provider.OrdinaryLiveProviderCondition] applies, over
         * #168's five `phrasematch.provider.live.*` settings — any one of them
         * non-blank selects it, all blank is the fixture provider. The worker's own
         * guard reads this so the two selections can never disagree about what the
         * environment says.
         */
        internal fun ordinaryLiveProviderSelected(environment: Environment): Boolean =
            KnowledgeProviderConfiguration.LIVE_PROPERTY_NAMES.any { name ->
                !environment.getProperty(name).isNullOrBlank()
            }
    }
}

/** The selection condition: the worker exists only when `phrasematch.lookup-worker.enabled` is set true. */
class LookupWorkerEnabledCondition : Condition {
    override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
        context.environment.getProperty(LookupWorkerConfiguration.ENABLED_PROPERTY).toBoolean()
}

/**
 * The [JobProcessor] the worker runs claimed jobs through: it reads the claimed job's
 * admission record — the owner and the request [GenerationPipeline] needs but
 * [LookupJobStore.claimNext] does not return — through the ledger's own
 * [LookupJobStore.readAdmittedWork], and drives the pipeline with the claim that
 * fenced the row. The read is the ledger's single statement outside any pipeline
 * transaction, and the pipeline opens its own transactions from there, so no provider
 * or persistence call is nested inside another. A claimed row that is gone before the
 * read is a storage failure the claim can survive; §7's sweep re-drives it.
 */
internal class PipelineJobProcessor(
    private val pipeline: GenerationPipeline,
    private val jobStore: LookupJobStore,
) : JobProcessor {

    override fun process(claim: JobClaim): JobExecutionOutcome {
        val work = jobStore.readAdmittedWork(claim.jobId) ?: return JobExecutionOutcome.StorageFailure
        return pipeline.process(claim, work)
    }
}
