package app.phrasematch.community

import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.identity.SessionPrincipal
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service

/**
 * #161: the change-proposal service — a signed-in writer proposes a
 * correction to one sense's label, and a moderator reviews it before
 * publication (part of #3; approving, rejecting and applying the proposals
 * are #164's).
 *
 * The policy this service settles on, recorded as the owner's 2026-12-25
 * answer on #161 (option A) restated in the ticket:
 *
 * - A writer proposes the sense's label — the sense's stored gloss is its
 *   published label — 1 to [MAX_LABEL_CODE_POINTS] Unicode code points after
 *   trimming, plus an optional note of at most [MAX_NOTE_CODE_POINTS] code
 *   points after trimming, against the sense's current revision. Both texts
 *   are trimmed before they are validated or stored, and a note that trims
 *   to nothing is no note at all.
 * - The gates are #160's, reused and not reinvented: a proposal from an
 *   absent or anonymous (non-account) session is [NotAnAccountException] —
 *   the route's 401 — and an account without an accepted terms row is
 *   [TermsRequiredException] — the route's 403 `terms_required`. Both run
 *   before any text is read, so a refused proposal stores nothing.
 * - A proposal never changes published knowledge: the sense's label and
 *   revision are untouched by a submission. An id no sense carries is
 *   [UnknownSenseException] — the route's 404 — and a [baseRevision][ProposalDraft.baseRevision]
 *   that is not the sense's current revision is [StaleBaseRevisionException] —
 *   the route's 409 — with nothing stored.
 * - The same proposer, sense, base revision, label and note while the
 *   earlier proposal is still `pending` is not a second proposal: the store
 *   answers the stored row and the route answers 200 with it. Anything else
 *   — the same text against a newer sense revision included — is a new
 *   proposal and answers 201.
 *
 * Every stored instant is taken from the injected [Clock] and truncated to
 * the microseconds `timestamptz` keeps, the same rule [CommunityService] and
 * `SessionService` follow, so a read-back never differs from the stored
 * value.
 *
 * The persistence seam is [ProposalStore], implemented by `JooqProposalStore`
 * in the style of [CommunityStore]: the store answers stored facts — the
 * sense's existence and revision, the duplicate check, and the insert — and
 * the verdicts above are this service's, raised before any write.
 */

/**
 * One stored change proposal. [id] is the store's increasing numeric
 * identity; [status] is `pending` for every row this ticket writes;
 * [createdAt] is the stored instant, truncated to microseconds.
 */
data class Proposal(
    val id: Long,
    val senseId: UUID,
    val baseRevision: Long,
    val label: String,
    val note: String?,
    val status: String,
    val createdAt: Instant,
) {
    companion object {
        /** The one status #161 writes: a proposal awaiting moderator review. */
        const val STATUS_PENDING = "pending"
    }
}

/**
 * One validated proposal draft the service hands the store: both texts are
 * already trimmed, the note is `null` when it trims to nothing, and
 * [createdAt] is the service's truncated instant.
 */
data class ProposalDraft(
    val proposerPrincipalId: UUID,
    val senseId: UUID,
    val baseRevision: Long,
    val label: String,
    val note: String?,
    val createdAt: Instant,
)

/**
 * The stored facts one submit is decided from, in the ticket's order:
 * a draft whose sense id no row carries never reaches this result — the
 * seam answers `null` for it and the service raises
 * [UnknownSenseException]. [StaleBase] carries the sense's current
 * revision; [Duplicate] carries the stored pending row the draft repeats;
 * [Created] carries the row the store filed.
 */
sealed interface SubmitProposalResult {
    /** A new pending row was stored. */
    data class Created(val proposal: Proposal) : SubmitProposalResult

    /** The same proposer, sense, base revision, label and note is already pending: the stored row. */
    data class Duplicate(val proposal: Proposal) : SubmitProposalResult

    /** The sense has moved on: its current revision, not the draft's base. */
    data class StaleBase(val currentRevision: Long) : SubmitProposalResult
}

/**
 * The persistence seam [ProposalService] works through, implemented by
 * `JooqProposalStore`. It answers stored facts and values only — the
 * account and terms gates are [CommunityStore]'s reads, and the verdicts
 * are the service's.
 */
interface ProposalStore {
    /**
     * Files [draft] as a pending proposal, or answers the stored fact the
     * verdict is made from: `null` when no sense is filed under the draft's
     * sense id — nothing is written; [SubmitProposalResult.StaleBase] when
     * the sense's current revision differs from the draft's base;
     * [SubmitProposalResult.Duplicate] with the stored pending row the same
     * proposer, sense, base revision, label and note already holds; otherwise
     * [SubmitProposalResult.Created] with the filed row.
     */
    fun submit(draft: ProposalDraft): SubmitProposalResult?

    /** [proposerPrincipalId]'s proposals, newest first. */
    fun listFor(proposerPrincipalId: UUID): List<Proposal>
}

/**
 * The submission verdict the route turns into its answer: 201 for a
 * [Created] proposal, 200 for an [Existing] one — the stored row a repeat
 * submission answered.
 */
sealed interface ProposalSubmission {
    /** A new pending proposal was stored: the route's 201. */
    data class Created(val proposal: Proposal) : ProposalSubmission

    /** The stored pending row the repeat submission answered: the route's 200. */
    data class Existing(val proposal: Proposal) : ProposalSubmission
}

/** A proposal text outside the owner's bounds after trimming: the route's 400. */
class ProposalTextRejectedException(message: String) : RuntimeException(message)

/**
 * A [baseRevision][ProposalDraft.baseRevision] that is not the sense's
 * current revision: the route's 409. [currentRevision] is what the sense
 * holds, so the refusal can name it.
 */
class StaleBaseRevisionException(val currentRevision: Long) : RuntimeException(
    "the proposal's base revision is not the sense's current revision",
)

/**
 * The proposal policy: the account and terms gates #160 fixes, the label and
 * note bounds the owner's 2026-12-25 answer sets, and the verdicts the
 * proposal routes turn into their envelopes. Every gate runs before any
 * write, so a refused proposal stores nothing.
 */
@Service
class ProposalService(
    private val proposals: ProposalStore,
    private val community: CommunityStore,
    private val clock: Clock,
) {

    /**
     * Files [actor]'s proposal against the sense [senseId]: [label] and
     * [note] are trimmed, the label must then hold 1 to
     * [MAX_LABEL_CODE_POINTS] code points and the note at most
     * [MAX_NOTE_CODE_POINTS], or the draft is
     * [ProposalTextRejectedException] with nothing stored. The gates run in
     * the route's stated order — account, terms, texts — an id no sense
     * carries is [UnknownSenseException], a stale base is
     * [StaleBaseRevisionException], and a repeat of a still-pending
     * proposal answers [ProposalSubmission.Existing] with the stored row.
     */
    fun propose(
        actor: SessionPrincipal,
        senseId: UUID,
        baseRevision: Long,
        label: String,
        note: String?,
    ): ProposalSubmission {
        requireAccount(actor)
        requireTerms(actor)

        val trimmedLabel = label.trim()
        val labelLength = PhraseNormalization.codePointLength(trimmedLabel)
        if (labelLength < 1 || labelLength > MAX_LABEL_CODE_POINTS) {
            throw ProposalTextRejectedException(
                "a proposal label must be 1-$MAX_LABEL_CODE_POINTS characters after trimming, got $labelLength",
            )
        }
        val trimmedNote = note?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmedNote != null) {
            val noteLength = PhraseNormalization.codePointLength(trimmedNote)
            if (noteLength > MAX_NOTE_CODE_POINTS) {
                throw ProposalTextRejectedException(
                    "a proposal note must be at most $MAX_NOTE_CODE_POINTS characters after trimming, got $noteLength",
                )
            }
        }

        val draft = ProposalDraft(
            proposerPrincipalId = actor.principalId,
            senseId = senseId,
            baseRevision = baseRevision,
            label = trimmedLabel,
            note = trimmedNote,
            createdAt = now(),
        )
        val result = proposals.submit(draft) ?: throw UnknownSenseException()
        return when (result) {
            is SubmitProposalResult.Created -> ProposalSubmission.Created(result.proposal)
            is SubmitProposalResult.Duplicate -> ProposalSubmission.Existing(result.proposal)
            is SubmitProposalResult.StaleBase -> throw StaleBaseRevisionException(result.currentRevision)
        }
    }

    /** [actor]'s proposals, newest first — only the caller's own rows. */
    fun list(actor: SessionPrincipal): List<Proposal> = proposals.listFor(actor.principalId)

    /**
     * The write gate: [actor] must be an account `google_accounts` carries.
     * The proposal route calls this before it reads a body, so a non-account
     * session answers 401 even when that body is unreadable.
     */
    fun requireAccount(actor: SessionPrincipal) {
        if (!community.isAccount(actor.principalId)) throw NotAnAccountException()
    }

    private fun requireTerms(actor: SessionPrincipal) {
        if (!community.hasAcceptedTerms(actor.principalId, CommunityService.DEVELOPMENT_TERMS_ID)) {
            throw TermsRequiredException()
        }
    }

    /** The stored instant: the clock's, truncated to the microseconds timestamptz keeps. */
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    companion object {
        /** The owner's label ceiling, in Unicode code points. */
        const val MAX_LABEL_CODE_POINTS = 200

        /** The owner's note ceiling, in Unicode code points. */
        const val MAX_NOTE_CODE_POINTS = 1000
    }
}