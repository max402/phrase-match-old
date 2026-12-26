package app.phrasematch.lookup

import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.SourceLanguage
import app.phrasematch.domain.TargetLanguage
import app.phrasematch.identity.LookupOwnerId
import java.util.UUID
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper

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
 * The two beans carry the approved operation deadline through the [JobClaim] they
 * pass to the pipeline: the claim is issued by [LookupJobStore.claimNext] on the
 * injected clock, so its lease expiry is the operation deadline and its token fences
 * every write the pipeline makes. [PipelineJobProcessor] reads the claimed row's own
 * admission record — the pair [GenerationPipeline] needs and the ledger's claim does
 * not return — and hands the job to the pipeline outside any transaction of its own.
 */
@Configuration(proxyBeanMethods = false)
class LookupWorkerConfiguration {

    /** The worker bean: present only when the worker is enabled, so its lifecycle never runs by default. */
    @Bean
    @Conditional(LookupWorkerEnabledCondition::class)
    fun lookupJobWorker(
        jobStore: LookupJobStore,
        commit: JobResultCommit,
        processor: JobProcessor,
        clock: java.time.Clock,
    ): LookupJobWorker = LookupJobWorker(jobStore, commit, processor, clock)

    /** The processing port: [GenerationPipeline] adapted to the worker's single-argument claim call. */
    @Bean
    @Conditional(LookupWorkerEnabledCondition::class)
    fun pipelineJobProcessor(pipeline: GenerationPipeline, jdbc: JdbcTemplate): JobProcessor =
        PipelineJobProcessor(pipeline, jdbc)

    companion object {
        /** The setting that selects whether the worker beans exist at all; default off. */
        internal const val ENABLED_PROPERTY = "phrasematch.lookup-worker.enabled"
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
 * [LookupJobStore.claimNext] does not return — and drives the pipeline with the claim
 * that fenced the row. The read is a single statement outside any pipeline
 * transaction, and the pipeline opens its own transactions from there, so no provider
 * or persistence call is nested inside another. A claimed row that is gone before the
 * read is a storage failure the claim can survive; §7's sweep re-drives it.
 */
private class PipelineJobProcessor(
    private val pipeline: GenerationPipeline,
    private val jdbc: JdbcTemplate,
) : JobProcessor {

    override fun process(claim: JobClaim): JobExecutionOutcome {
        val work = jdbc.query(
            "SELECT owner_id, phrase, source_language, target_languages FROM lookup_jobs WHERE id = ?",
            JOB_WORK_MAPPER,
            claim.jobId,
        ).singleOrNull() ?: return JobExecutionOutcome.StorageFailure
        return pipeline.process(claim, work)
    }

    private companion object {
        private val JOB_WORK_MAPPER: RowMapper<JobWork> = RowMapper { rs, _ ->
            val sourceWire = rs.getString("source_language")
            val targetWire = (rs.getArray("target_languages")?.array as? Array<Any>) ?: emptyArray()
            val targets = targetWire.map { targetOf(it.toString()) }
            JobWork(
                owner = LookupOwnerId(rs.getObject("owner_id", UUID::class.java)),
                request = LookupRequest(
                    phrase = rs.getString("phrase"),
                    sourceLanguage = sourceOf(sourceWire),
                    targetLanguages = targets,
                ),
            )
        }

        private fun sourceOf(wire: String): SourceLanguage =
            SourceLanguage.entries.firstOrNull { it.wireValue == wire }
                ?: error("job row carries unknown source language \"$wire\"")

        private fun targetOf(wire: String): TargetLanguage =
            TargetLanguage.entries.firstOrNull { it.wireValue == wire }
                ?: error("job row carries unknown target language \"$wire\"")
    }
}
