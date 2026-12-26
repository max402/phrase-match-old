package dev.phrasematch.android.community

// #261: the community contribution surface — the merged #160 routes of
// backend http/CommunityController.kt as one interface, part of #4:
//
// - POST /api/v1/terms/acceptance      -> 204 (Bearer)
// - PUT  /api/v1/variants/{id}/like    -> 200 {"liked","count"} (Bearer)
// - DELETE /api/v1/variants/{id}/like  -> 200 {"liked","count"} (Bearer)
// - POST /api/v1/senses/{id}/comments  -> 201 the stored comment (Bearer)
// - GET  /api/v1/senses/{id}/comments  -> 200 {"items","nextBefore"} (no credential)
//
// Every method ends either as its decoded value or as a
// [dev.phrasematch.android.network.ClientFailure]: OkHttp, Okio, and
// serialization exceptions never reach the caller. The writes carry the
// session credential the caller's [dev.phrasematch.android.account.AccountSessionManager]
// holds; the thread read is anonymous by design — the route takes no
// credential at all. Timestamps travel and are returned as the exact strings
// the backend sent — this client neither parses nor reformats them.

/** The like route's answer: whether the caller's like is stored on the
 *  directed variant, and how many likes the variant now carries in total. */
data class LikeState(val liked: Boolean, val count: Long)

/** One stored comment. [id] is the thread's increasing numeric cursor;
 *  [createdAt] stays the exact canonical UTC string the backend sent. */
data class Comment(
    val id: Long,
    val senseId: String,
    val authorPrincipalId: String,
    val body: String,
    val createdAt: String,
)

/** One page of a sense's comment thread, in the server's order — newest
 *  first. [nextBefore] is the exclusive cursor for the page after this one,
 *  or null when this page reached the end of the thread. */
data class CommentThread(val items: List<Comment>, val nextBefore: Long?)

/** The kind of thing a report is filed against, with the wire value the
 *  #162 route reads (#265, part of #4). */
enum class ReportTargetType(val wire: String) {
    COMMENT("comment"),
    SENSE("sense"),
}

/** What a report is filed against: the target's kind and its id — a comment
 *  by its decimal cursor, a sense by its dashed UUID, as opaque wire text. */
data class ReportTarget(val type: ReportTargetType, val id: String)

/** Why a target is reported, with the wire value the #162 route reads. */
enum class ReportReason(val wire: String) {
    SPAM("spam"),
    ABUSE("abuse"),
    OTHER("other"),
}

/** Contributes to the community over the #160 routes and the #162 report
 *  route: accepts the development terms, sets or removes the caller's like
 *  on a directed variant, reads a sense's comment thread, files a comment,
 *  and reports a target. Failures
 *  surface as [dev.phrasematch.android.network.ClientFailure] — a
 *  non-success status as [dev.phrasematch.android.network.ClientFailure.Http],
 *  a success that does not carry the route's exact shape as
 *  [dev.phrasematch.android.network.ClientFailure.InvalidResponse].
 *
 *  Precondition for acceptTerms, setLike and addComment: the caller is
 *  signed in ([dev.phrasematch.android.account.AccountSessionManager.state]
 *  is [dev.phrasematch.android.account.AccountState.SignedIn], after
 *  [dev.phrasematch.android.account.AccountSessionManager.refresh]). Callers
 *  must offer sign-in instead of calling these methods while the state is
 *  [dev.phrasematch.android.account.AccountState.Anonymous], because
 *  [dev.phrasematch.android.account.AccountSessionManager.session] would
 *  otherwise create an anonymous session that an account-only route refuses
 *  with 401. */
interface CommunityClient {

    /** POST /api/v1/terms/acceptance: files the caller's acceptance of the
     *  development terms. Answers 204; a repeat acceptance answers 204 again. */
    suspend fun acceptTerms()

    /** PUT (when [liked]) or DELETE (otherwise)
     *  /api/v1/variants/{variantId}/like: sets or removes the caller's like
     *  on the directed variant and answers the stored like state. */
    suspend fun setLike(variantId: String, liked: Boolean): LikeState

    /** GET /api/v1/senses/{senseId}/comments: the sense's thread page, in
     *  the server's order. The route takes no credential — anonymous readers
     *  may read — so this method authenticates as nobody. */
    suspend fun thread(senseId: String): CommentThread

    /** POST /api/v1/senses/{senseId}/comments: files [text] as the caller's
     *  comment on the sense's thread and answers the stored comment. */
    suspend fun addComment(senseId: String, text: String): Comment

    /** POST /api/v1/reports (#265, the #162 route): files the caller's report
     *  of [target] for [reason]. A new report answers 201 and the same account
     *  reporting the same target again answers 200 with the stored row — both
     *  are success, and the route's answer carries no fact the caller acts on,
     *  so this method ends without a value.
     *
     *  The route is account-only: the implementation resolves a live account
     *  credential from the session owner with no anonymous fallback, and ends
     *  as [dev.phrasematch.android.network.ClientFailure.Http] with status
     *  401 — without sending any request — when there is no live account. */
    suspend fun report(target: ReportTarget, reason: ReportReason)
}

/** #380: the account's existing counterpart likes on one sense — the read
 *  that shows an existing like and offers to remove it when a sense reopens.
 *
 *  Deliberately a separate interface from [CommunityClient]: comment-only
 *  fakes keep their current interface, and the read joins the client that
 *  also writes the likes only where a caller needs both. */
interface CounterpartLikeReader {

    /** GET /api/v1/senses/{senseId}/counterpart-likes: the caller's like
     *  state for every eligible outgoing variant of the sense, keyed by the
     *  directed variant (assertion) id the like writes carry — the same ids
     *  [CommunityClient.setLike] takes. The route is account-only: a signed-in
     *  caller refreshes account state before calling, and the implementation
     *  sends the account bearer with the existing invalidate-on-401 behavior.
     *
     *  The map holds one [LikeState] per variant the server returned; a
     *  visible sense with no eligible variants answers an empty map. A
     *  missing `liked` field, a duplicate variant id, or a negative count in
     *  a 200 body is [dev.phrasematch.android.network.ClientFailure.InvalidResponse]. */
    suspend fun readCounterpartLikes(senseId: String): Map<String, LikeState>
}
