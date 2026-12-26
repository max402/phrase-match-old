package app.phrasematch.community

import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.identity.SessionPrincipal
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service

/**
 * #160: the community contribution service — terms acceptance, likes on
 * directed variants, and sense discussion threads (part of #3).
 *
 * The policy this service settles on, recorded as the owner's 2026-12-20
 * "all defaults" answers restated in the ticket:
 *
 * - The development terms id is [DEVELOPMENT_TERMS_ID] (`dev-1`). The
 *   acceptance route carries that one id; any other `termsId` is the 400
 *   [UnknownTermsException], and a repeat acceptance stores no second row and
 *   answers 204 again.
 * - A like attaches to a directed variant — #151's directed edge, the
 *   `directed_assertions` row — and at most one like exists per account and
 *   directed variant. The reverse direction of a claim is its own edge with
 *   its own count; liking A->B never touches B->A.
 * - A comment is trimmed, then must hold 1 to [MAX_COMMENT_CODE_POINTS]
 *   Unicode code points — the owner's bounds, counted in code points (the
 *   contract's own length unit), never UTF-16 units. Comments carry an
 *   increasing numeric cursor id and thread pages of [CommentPage.PAGE_SIZE]
 *   (the owner's 20), newest first, under an exclusive `before` cursor.
 * - Writes need a signed-in account that accepted the terms: a principal is
 *   an account when `google_accounts` carries its id, so a write from an
 *   absent or anonymous (non-account) session is [NotAnAccountException] —
 *   the route's 401 — and an account without an acceptance is
 *   [TermsRequiredException] — the route's 403 `terms_required`. Accepting
 *   the terms is required for likes, unlikes, and comments alike. Anonymous
 *   readers may read: [readThread] takes no credential at all.
 * - #380's counterpart-like read is the account-only exception to the terms
 *   gate: [readCounterpartLikes] requires an account but no accepted terms,
 *   so an account that never contributed can still read its like states.
 *
 * Every stored instant is taken from the injected [Clock] and truncated to
 * the microseconds `timestamptz` keeps, the same rule [app.phrasematch.storage.JooqKnowledgeStore]'s
 * callers and `SessionService` follow, so a read-back never differs from the
 * stored value.
 *
 * The persistence seam is [CommunityStore], implemented by
 * `JooqCommunityStore` in the style of the session and job seams: the store
 * answers stored facts (including `null` for an id no row carries) and the
 * verdicts above are this service's, raised before any write.
 */

/**
 * The like route's answer: whether the caller's like is stored and how many
 * likes the directed variant now carries in total.
 */
data class LikeState(val liked: Boolean, val count: Long)

/**
 * #380: one existing counterpart like on the account's read of a sense —
 * whether the caller's like is stored on the directed variant [variantId]
 * and how many likes the variant carries in total, read together from one
 * database snapshot.
 */
data class CounterpartLike(val variantId: UUID, val liked: Boolean, val count: Long)

/**
 * One stored comment. [id] is the thread's increasing numeric cursor; the
 * rest is what the thread read serves back for it.
 */
data class Comment(
    val id: Long,
    val senseId: UUID,
    val authorPrincipalId: UUID,
    val body: String,
    val createdAt: Instant,
)

/**
 * One page of a sense's thread, newest first. [nextBefore] is the exclusive
 * cursor for the page after this one — the oldest id on a full page — or
 * null when this page reached the end of the thread.
 */
data class CommentPage(val items: List<Comment>, val nextBefore: Long?) {
    companion object {
        /** The owner's default: twenty comments per page. */
        const val PAGE_SIZE = 20
    }
}

/** A write from a principal `google_accounts` does not carry: the route's 401. */
class NotAnAccountException : RuntimeException("the session's principal is not an account")

/** An account without an accepted terms row: the route's 403 `terms_required`. */
class TermsRequiredException : RuntimeException("the account has not accepted the terms")

/** A terms id the service does not offer: the route's 400 `invalid_request`. */
class UnknownTermsException : RuntimeException("the terms id is not one this service offers")

/** A directed variant id no `directed_assertions` row carries: the route's 404. */
class UnknownVariantException : RuntimeException("no directed variant is filed under the id")

/** A sense id no `senses` row carries: the route's 404. */
class UnknownSenseException : RuntimeException("no stored sense is filed under the id")

/** A comment body outside the owner's bounds after trimming: the route's 400. */
class CommentBodyRejectedException(message: String) : RuntimeException(message)

/**
 * The persistence seam [CommunityService] works through, implemented by
 * `JooqCommunityStore`. It answers stored facts and values only — the
 * account and terms checks are reads of `google_accounts` and
 * `terms_acceptances`, and a write whose subject id no row carries answers
 * `null` rather than raising, so the verdicts stay this service's.
 */
interface CommunityStore {
    /** Whether `google_accounts` carries [principalId]: the V5 rule that a principal is an account. */
    fun isAccount(principalId: UUID): Boolean

    /** Whether `terms_acceptances` carries [principalId]'s acceptance of [termsId]. */
    fun hasAcceptedTerms(principalId: UUID, termsId: String): Boolean

    /** Files one acceptance; a principal who already holds one keeps the stored row. */
    fun acceptTerms(principalId: UUID, termsId: String, acceptedAt: Instant)

    /**
     * Stores or removes [principalId]'s like on the directed variant
     * [variantId] and answers the variant's total like count. `null` when no
     * directed variant is filed under [variantId] — nothing is written.
     */
    fun setLike(principalId: UUID, variantId: UUID, liked: Boolean, now: Instant): LikeState?

    /**
     * Files one trimmed [body] as [principalId]'s comment on the sense
     * [senseId], with the increasing cursor id the store's identity column
     * assigns. `null` when no sense is filed under [senseId] — nothing is
     * written.
     */
    fun addComment(principalId: UUID, senseId: UUID, body: String, now: Instant): Comment?

    /**
     * One page of [senseId]'s thread, newest first, at most
     * [CommentPage.PAGE_SIZE] items, under the exclusive cursor [before].
     * `null` when no sense is filed under [senseId].
     */
    fun readThread(senseId: UUID, before: Long?): CommentPage?

    /**
     * #380: the accepted outgoing variant assertions of the non-removed
     * source sense [senseId], excluding removed targets, each with
     * [principalId]'s membership and the variant's total like count read
     * from one database snapshot, sorted by variant id. `null` when the
     * sense is absent or removed; an empty list when the sense is visible
     * and carries no eligible variants.
     */
    fun readCounterpartLikes(principalId: UUID, senseId: UUID): List<CounterpartLike>?
}

/**
 * The community contribution policy: the account and terms gates, the comment
 * body bounds, and the verdicts the community routes turn into their
 * envelopes. Every gate runs before any write, so a refused contribution
 * stores nothing.
 */
@Service
class CommunityService(
    private val store: CommunityStore,
    private val clock: Clock,
) {

    /**
     * Files [actor]'s acceptance of [DEVELOPMENT_TERMS_ID]. A non-account
     * principal is [NotAnAccountException]; any other terms id is
     * [UnknownTermsException]; a repeat acceptance stores no second row.
     */
    fun acceptTerms(actor: SessionPrincipal, termsId: String) {
        requireAccount(actor)
        if (termsId != DEVELOPMENT_TERMS_ID) throw UnknownTermsException()
        store.acceptTerms(actor.principalId, termsId, now())
    }

    /**
     * Adds or removes [actor]'s like on the directed variant [variantId],
     * gated on the account and the accepted terms, and answers the variant's
     * total like count. An id no directed variant carries is
     * [UnknownVariantException], with nothing written.
     */
    fun setLike(actor: SessionPrincipal, variantId: UUID, liked: Boolean): LikeState {
        requireAccount(actor)
        requireTerms(actor)
        return store.setLike(actor.principalId, variantId, liked, now())
            ?: throw UnknownVariantException()
    }

    /**
     * Files [actor]'s comment on the sense [senseId]: [body] is trimmed, then
     * must hold 1 to [MAX_COMMENT_CODE_POINTS] code points or be
     * [CommentBodyRejectedException] with nothing stored. The gates run in
     * the route's stated order — account, terms, body — and an id no sense
     * carries is [UnknownSenseException].
     */
    fun addComment(actor: SessionPrincipal, senseId: UUID, body: String): Comment {
        requireAccount(actor)
        requireTerms(actor)
        val trimmed = body.trim()
        val length = PhraseNormalization.codePointLength(trimmed)
        if (length < 1 || length > MAX_COMMENT_CODE_POINTS) {
            throw CommentBodyRejectedException(
                "a comment must be 1-$MAX_COMMENT_CODE_POINTS characters after trimming, got $length",
            )
        }
        return store.addComment(actor.principalId, senseId, trimmed, now())
            ?: throw UnknownSenseException()
    }

    /**
     * One page of [senseId]'s thread, newest first, under the exclusive
     * cursor [before]. No credential: anonymous readers may read. An id no
     * sense carries is [UnknownSenseException].
     */
    fun readThread(senseId: UUID, before: Long?): CommentPage =
        store.readThread(senseId, before) ?: throw UnknownSenseException()

    /**
     * #380: the caller's existing counterpart likes on the sense [senseId] —
     * every accepted outgoing variant across both approved target languages
     * with an explicit [CounterpartLike.liked] and total count. The account
     * gate runs first and an absent or removed sense is
     * [UnknownSenseException]; no terms acceptance is required for this read.
     */
    fun readCounterpartLikes(actor: SessionPrincipal, senseId: UUID): List<CounterpartLike> {
        requireAccount(actor)
        return store.readCounterpartLikes(actor.principalId, senseId) ?: throw UnknownSenseException()
    }

    /**
     * The write gate: [actor] must be an account `google_accounts` carries.
     * The community write routes call this before they read a body, so a
     * non-account session answers 401 even when that body is unreadable.
     */
    fun requireAccount(actor: SessionPrincipal) {
        if (!store.isAccount(actor.principalId)) throw NotAnAccountException()
    }

    private fun requireTerms(actor: SessionPrincipal) {
        if (!store.hasAcceptedTerms(actor.principalId, DEVELOPMENT_TERMS_ID)) throw TermsRequiredException()
    }

    /** The stored instant: the clock's, truncated to the microseconds timestamptz keeps. */
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    companion object {
        /** The owner's development terms id. */
        const val DEVELOPMENT_TERMS_ID = "dev-1"

        /** The owner's comment ceiling, in Unicode code points. */
        const val MAX_COMMENT_CODE_POINTS = 2000
    }
}
