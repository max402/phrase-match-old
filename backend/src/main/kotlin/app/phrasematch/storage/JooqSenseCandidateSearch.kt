package app.phrasematch.storage

import app.phrasematch.knowledge.APPROVED_CANDIDATE_LANGUAGES
import app.phrasematch.knowledge.CANDIDATE_LIMIT
import app.phrasematch.knowledge.EmbeddingVector
import app.phrasematch.knowledge.SIMILARITY_CUTOFF
import app.phrasematch.knowledge.SenseCandidate
import app.phrasematch.knowledge.SenseCandidateSearch
import app.phrasematch.storage.jooq.tables.Expressions
import app.phrasematch.storage.jooq.tables.SenseEmbeddings
import app.phrasematch.storage.jooq.tables.Senses
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource
import org.jooq.Field
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * #167's PostgreSQL implementation of the vector candidate-retrieval seam:
 * V15's `sense_embeddings` table on jOOQ, using the same generated models
 * (#147) and the same `DSL.using(dataSource)` pattern as
 * [JooqKnowledgeStore].
 *
 * Retrieval is one statement and nothing else: it answers "which stored
 * senses are near this query vector" — the approved scope is filters inside
 * that statement, and the served order is decided later, by
 * [app.phrasematch.knowledge.CounterpartRanker], over directed assertions.
 * A near vector with no assertion is a candidate here and never a published
 * counterpart from here.
 *
 * The approved scope, every clause of #167 Default A made literal:
 *
 * - **model version compatibility** — `model_version = the query's version`;
 *   a row another model wrote is invisible, however near;
 * - **approved language and catalog scope** — the query joins
 *   `sense_embeddings -> senses -> expressions`, so only senses of the V7
 *   directed-knowledge catalog exist here at all (the V1 card catalog has no
 *   embeddings), and only expressions whose language is one of
 *   [APPROVED_CANDIDATE_LANGUAGES] are candidates;
 * - **cutoff** — cosine similarity `1 - (embedding <=> query)` must be at
 *   least [SIMILARITY_CUTOFF]; pgvector's `<=>` is cosine distance, the
 *   distance #167 Default A approves;
 * - **not removed** (GH-165) — `senses.removed_at` must be null, so a
 *   tombstoned sense with a stored vector cannot take a bounded result's
 *   slots ahead of the visibility filter in projection.
 *
 * The order is the retrieval rule: similarity descending, then the sense id
 * ascending as the deterministic tie-break — the #151 default's ordering
 * rule, applied to retrieval. The bound is [SenseCandidateSearch]'s
 * `limit`, so a caller asking for the approved maximum passes
 * [app.phrasematch.knowledge.CANDIDATE_LIMIT].
 *
 * The generated model types the `vector` column as `Object` (pgvector's type
 * is outside jOOQ's built-in mappings), so the embedding column is bound
 * through a String field cast to `vector` — pgvector's own text form
 * `[v1,v2,...]` — on both the write and the query side.
 */
@Repository
class JooqSenseCandidateSearch(dataSource: DataSource) : SenseCandidateSearch {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val senseEmbeddings = SenseEmbeddings.SENSE_EMBEDDINGS

    private val senses = Senses.SENSES

    private val expressions = Expressions.EXPRESSIONS

    /** The `embedding` column as a String field, for writes cast to `vector`. */
    private val embeddingText: Field<String> = DSL.field(DSL.name("embedding"), String::class.java)

    /**
     * Files one sense's vector under the model version that produced it,
     * replacing an earlier vector of the same sense under the same version —
     * re-embedding under the *same* model corrects a row, while a new model
     * files a new row beside it (V15's key is the pair).
     */
    internal fun store(senseId: UUID, vector: EmbeddingVector) {
        translatingFailures("store sense embedding") {
            dsl.insertInto(senseEmbeddings)
                .set(senseEmbeddings.SENSE_ID, senseId)
                .set(senseEmbeddings.MODEL_VERSION, vector.modelVersion)
                .set(embeddingText, vectorLiteral(vector))
                .onConflict(senseEmbeddings.SENSE_ID, senseEmbeddings.MODEL_VERSION)
                .doUpdate()
                .set(embeddingText, vectorLiteral(vector))
                .execute()
        }
    }

    /**
     * The retrieval: compatible-model, approved-scope, above-cutoff,
     * not-tombstoned senses ordered by similarity descending with the
     * stable sense-id tie-break, truncated to [limit], which must be within
     * `1..CANDIDATE_LIMIT`. One statement, no ranking, no projection.
     */
    override fun findCandidates(query: EmbeddingVector, limit: Int): List<SenseCandidate> {
        require(limit in 1..CANDIDATE_LIMIT) { "candidate limit $limit is outside 1..$CANDIDATE_LIMIT" }
        return translatingFailures("sense candidate retrieval") {
            val queryText = vectorText(query)
            // Cosine similarity: 1 minus pgvector's cosine distance. The
            // binding is pgvector's text form, cast to the column's type.
            // The explicit Kotlin type keeps the platform-typed jOOQ return
            // out of the query chain's generic inference.
            val similarity: Field<Double> = DSL.field(
                "1 - (embedding <=> CAST({0} AS vector))",
                SQLDataType.DOUBLE,
                queryText,
            )

            dsl.select(senseEmbeddings.SENSE_ID, similarity)
                .from(senseEmbeddings)
                .join(senses).on(senseEmbeddings.SENSE_ID.eq(senses.ID))
                .join(expressions).on(senses.EXPRESSION_ID.eq(expressions.ID))
                .where(senseEmbeddings.MODEL_VERSION.eq(query.modelVersion))
                .and(expressions.LANGUAGE.`in`(APPROVED_CANDIDATE_LANGUAGES))
                .and(similarity.ge(SIMILARITY_CUTOFF))
                // GH-165: a tombstoned sense leaves the bounded results
                // here too — before ordering and limiting — so a removed
                // sense with a stored vector cannot crowd out live
                // candidates ahead of the visibility filter in projection.
                .and(senses.REMOVED_AT.isNull)
                .orderBy(similarity.desc(), senseEmbeddings.SENSE_ID.asc())
                .limit(limit)
                .fetch { record ->
                    SenseCandidate(
                        senseId = record.get(senseEmbeddings.SENSE_ID),
                        similarity = record.get(similarity),
                    )
                }
        }
    }

    /** One vector in pgvector's text form, `[v1,v2,...]`. */
    private fun vectorText(vector: EmbeddingVector): String =
        vector.values.joinToString(prefix = "[", postfix = "]")

    /**
     * One vector as a bound `vector` expression: pgvector parses its text
     * form, and the CAST is what lets PostgreSQL bind the parameter as the
     * column's own type.
     */
    private fun vectorLiteral(vector: EmbeddingVector): Field<String> =
        DSL.field("CAST({0} AS vector)", String::class.java, vectorText(vector))

    /**
     * The same jOOQ-to-Spring failure translation [JooqKnowledgeStore] makes:
     * jOOQ reports a failed statement as its own `DataAccessException`,
     * outside Spring's DAO hierarchy, so the route's 503 `storage_failure`
     * verdict would never see it unless this boundary translates it.
     */
    private fun <T> translatingFailures(task: String, statements: () -> T): T =
        try {
            statements()
        } catch (failure: JooqDataAccessException) {
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException(task, "", sql)
        }
}