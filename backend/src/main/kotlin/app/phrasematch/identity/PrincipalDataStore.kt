package app.phrasematch.identity

import app.phrasematch.domain.HistoryPage
import app.phrasematch.domain.SourceLanguage
import java.time.Instant
import java.util.UUID

/**
 * GH-156's principal-scoped MVP data path and GH-289's account-only history
 * read: the persistence seam `JooqPrincipalDataStore` implements, named after
 * the seam itself the way this ticket does. [LookupOwnerId] and
 * [UserPreferences] stay in [UserPreferences.kt], the identity home of the
 * principal-data types.
 *
 * Every method is bound to one principal: history reads and the history write
 * interface for durable jobs take a [LookupOwnerId], and the preference reads
 * and writes take the resolved [SessionPrincipal] — the owner is never a
 * caller-supplied parameter a client could point at another principal's rows.
 *
 * [pageHistory] applies owner filtering before cursor filtering and limit:
 * a cursor copied from another principal's history selects that owner's id
 * range but still returns only this owner's rows, and the page's
 * `nextBefore` is derived from this owner's rows alone, so walking one
 * principal's history never visits or reports another's.
 */
interface PrincipalDataStore {

    /**
     * One page of the owner's history: at most [limit] items, id descending,
     * exclusive of [before] when given, each item exactly as recorded.
     * [HistoryPage.nextBefore] is the last returned item's id as a decimal
     * string when more of *this owner's* rows exist beyond the page, and
     * `null` at the end — the v1 decimal cursor representation, preserved
     * for existing clients.
     */
    fun pageHistory(owner: LookupOwnerId, limit: Int, before: Long?): HistoryPage

    /**
     * #399: one page of a device owner's *unattached* history — rows whose
     * `principal_id` is still the device-owner id itself (`principal_id =
     * device_owner_id`), so sign-in attachment has not moved them to an
     * account yet. Same cursor, limit and card filter as [pageHistory], but
     * scoped by the device owner alone: a row already attached to an account
     * is the account's, not the device's. No route calls this yet; it is the
     * read the attachment decision is made from.
     */
    fun pageAnonymousHistory(deviceOwner: LookupOwnerId, limit: Int, before: Long?): HistoryPage

    /**
     * Records one completed lookup into the owner's history. This is the
     * history write interface the durable lookup jobs write through: the
     * row carries the owner from the first insert, so a job's history is
     * scoped without a later backfill.
     */
    fun recordLookup(
        owner: LookupOwnerId,
        cardId: UUID,
        phrase: String,
        sourceLanguage: SourceLanguage,
        lookedUpAt: Instant,
    )

    /**
     * The principal's stored preferences, or [UserPreferences.DEFAULT] when
     * the principal has never saved any — reading never creates a row.
     */
    fun getPreferences(principal: SessionPrincipal): UserPreferences

    /**
     * Stores [preferences] as the principal's own, replacing any earlier
     * value, and answers with the stored result re-read from storage. Only
     * the authenticated principal's row is touched: another principal's
     * stored preferences (or absence of one) are unaffected.
     */
    fun updatePreferences(principal: SessionPrincipal, preferences: UserPreferences): UserPreferences

    /**
     * GH-289: whether [owner] names a signed-in account — a principal the
     * `google_accounts` table carries — so the history read route can answer
     * `401 unauthorized` to an anonymous installation before it reads any
     * row. A read-only existence check on the account table; it grants
     * nothing and changes nothing.
     */
    fun isAccount(owner: LookupOwnerId): Boolean
}