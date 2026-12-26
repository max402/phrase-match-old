package app.phrasematch.storage

import app.phrasematch.audit.AuditEntry
import app.phrasematch.storage.jooq.tables.ModerationAudit
import java.time.ZoneOffset
import org.jooq.DSLContext

/**
 * #351: the one writer of a `moderation_audit` row. Call with the
 * transaction DSL of the action being audited, so the insert joins that
 * action's transaction: a failed audit insert rolls the audited change back
 * with it, and a committed decision always has its audit row.
 *
 * Every column the V14/V15 shape holds is written: exactly one of the
 * bigint and uuid target names is set — the bigint identity a comment or
 * report carries, or the dashed UUID a sense carries — and V15's shape CHECK
 * pins it. The instant is written as a UTC offset; callers arrive already
 * truncated to the microseconds `timestamptz` keeps.
 */
internal fun insertAuditEntry(context: DSLContext, entry: AuditEntry) {
    val audits = ModerationAudit.MODERATION_AUDIT
    context.insertInto(audits)
        .set(audits.ACTOR_PRINCIPAL_ID, entry.actorPrincipalId)
        .set(audits.ACTION, entry.action)
        .set(audits.TARGET_KIND, entry.targetKind)
        .set(audits.TARGET_ID, entry.targetId)
        .set(audits.TARGET_UUID, entry.targetUuid)
        .set(audits.REASON, entry.reason)
        .set(audits.CREATED_AT, entry.createdAt.atOffset(ZoneOffset.UTC))
        .execute()
}