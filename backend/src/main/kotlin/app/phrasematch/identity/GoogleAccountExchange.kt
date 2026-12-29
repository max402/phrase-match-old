package app.phrasematch.identity

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.springframework.stereotype.Service

/**
 * GH-159: exchanging a verified Google identity for an account session —
 * sign-in, in one call.
 *
 * The installation-to-account policy this ticket settles on, recorded as the
 * answers to its open questions (owner decision 2026-12-20, "all defaults" —
 * the simplest reading, restated in the public issue), together with the
 * owner's 2026-12-23 decision on this PR that the sign-in must carry a
 * server-issued nonce:
 *
 * - **Nonce.** `POST /api/v1/sessions/google/nonce` mints one for the
 *   caller's current session: [NONCE_TTL] of life, [SessionService.newCredential]'s
 *   credential format, stored as a SHA-256 digest and bound to the caller's
 *   principal. The exchange accepts the ID token only together with exactly
 *   that nonce, and consumes its row as the transaction's first statement. A
 *   missing, wrong, foreign, expired or already-used nonce matches no row, so
 *   the sign-in is the 401 the route already uses with nothing written — which
 *   is why a nonce the client merely sends along with the token would not be
 *   enough, and why a captured token cannot be replayed against another
 *   installation.
 * - **A caller that is already an account migrates no data.** History and
 *   preferences move from an anonymous installation to the account it signs
 *   into, and from nowhere else: when the calling principal is itself a
 *   `google_accounts` row, both migrations are skipped. A repeat sign-in — the
 *   account refreshing its own session, or signing in again on the same device
 *   — keeps the account's saved preferences and its own history, and signing
 *   into a different Google account from an account session gives the new
 *   account an empty one rather than moving the first account's lookups and
 *   settings into it. The nonce and the session rotation still apply, since
 *   they are about the calling session, not about the migration.
 * - **Linking.** The link is the verified provider subject alone. One subject
 *   has one account: a repeat sign-in — same subject, different display name,
 *   different installation, or both — returns that account's principal id, and
 *   a different subject never lands on another subject's account. There is no
 *   account merge, no administrator enrollment, and no way to move an account
 *   to a different subject, because nothing here can tell whether two subjects
 *   are the same person.
 * - **History.** Every `lookup_history` row the installation owns moves to the
 *   account, so signing in keeps the writer's lookups. The legacy unscoped
 *   rows (V4's NULL `principal_id`, the local PoC path's) transfer to nobody:
 *   #156 settled that they stay on the v1 path, and an exchange does not
 *   re-open it.
 * - **Preferences.** An account without a stored preferences row takes the
 *   installation's row — the first sign-in is when a new account gets its
 *   settings. An account that already has a row keeps its own and the
 *   installation's row is dropped: two installations signing into one account
 *   cannot both be the account's settings, and last-write-wins would let a
 *   second device silently overwrite the first.
 * - **Sessions.** The exchange rotates the installation's session: the row the
 *   caller authenticated with belongs to the installation principal and stops
 *   resolving, along with any other live session for that principal, and the
 *   new row — same credential lifetime, [SessionService.SESSION_TTL], the same
 *   expiry check and the same table — names the account principal. The
 *   installation's principal is not repurposed as the account's, so a caller
 *   cannot keep an installation identity and an account identity alive at once,
 *   and a row written after sign-in cannot silently belong to the anonymous
 *   principal. This is the only place a session ends before its expiry.
 *   Another installation's sessions, and another account's, are untouched.
 * - **Failure.** A token the verifier refuses is answered before any row is
 *   written, and everything the exchange does is one transaction: a refusal
 *   leaves no account and no session, and a failure halfway through the
 *   migration leaves the account, the transferred rows, the expired
 *   installation sessions, the new session row, and the consumed nonce row all
 *   unwritten — so a sign-in that failed on storage can be retried with the
 *   nonce it already holds.
 *
 * `POST /api/v1/sessions/google/nonce` and `POST /api/v1/sessions/google` are
 * the only routes here; the anonymous-session routes, their credential format,
 * and their 401 convention stay as #155 left them, and the account session this
 * issues resolves through them.
 *
 * GH-290 adds the recovery half of #171's soft delete: signing in to an
 * account whose `deletion_requested_at` is set and whose
 * [RECOVERY_WINDOW] has not closed answers [AccountDeletionPendingException]
 * — the route's 409 restore offer — with nothing written, because the throw
 * rolls the exchange's transaction, nonce consumption included, back. The
 * client confirms by posting the same request to the restore route, which
 * calls this exchange with `restore = true`: inside the window the sign-in
 * proceeds and clears `deletion_requested_at`; once the window has closed
 * ([RECOVERY_WINDOW] or more past the request) the sign-in is the ordinary
 * [GoogleTokenRejectedException] 401 on either route. The window's cutoff is
 * computed here and handed to the store, so the storage tree never learns the
 * window's length — only that the exchange refused.
 */
@Service
class GoogleAccountExchange(
    private val sessions: SessionService,
    private val verifier: GoogleTokenVerifier,
    private val store: GoogleAccountStore,
    private val clock: Clock,
) {

    /**
     * Mints one sign-in nonce for [installation]: a fresh opaque value in
     * [SessionService.newCredential]'s format, valid [NONCE_TTL] past the
     * injected clock, stored as a digest and bound to [installation]'s
     * principal so it can only be spent by the session that asked for it. The
     * nonce is returned exactly once, here, and only the exchange spends it.
     *
     * The insert also clears every nonce whose expiry has passed, so a client
     * that asked and never signed in leaves one dead row behind it for at most
     * [NONCE_TTL] rather than a growing backlog.
     */
    fun issueNonce(installation: SessionPrincipal): IssuedNonce {
        val nonce = SessionService.newCredential()
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val expiresAt = now.plus(NONCE_TTL)
        store.insertNonce(SessionService.verifierOf(nonce), installation.principalId, now, expiresAt)
        return IssuedNonce(nonce, expiresAt)
    }

    /**
     * Verifies [idToken] and issues a session for the account its verified
     * subject belongs to, applying the policy above to [installation] in one
     * transaction. Verification runs first: a refused token is the caller's
     * [GoogleTokenRejectedException] with nothing written, and the raw token
     * itself is never stored — only the claims it verified to, as
     * [VerifiedGoogleIdentity].
     *
     * The token's nonce is checked next, inside the transaction, against the
     * nonce [issueNonce] issued to [installation]: a token carrying none, or a
     * nonce this principal has not currently issued, is the same refusal.
     *
     * GH-290: [restore] is the user's confirmation of the pending deletion.
     * When the account's `deletion_requested_at` is set, the exchange refuses
     * the sign-in as [AccountDeletionPendingException] unless [restore] is
     * set, and refuses it as [GoogleTokenRejectedException] once
     * [RECOVERY_WINDOW] has run past the deletion request — on either route,
     * whatever [restore] says. A confirmed restore inside the window clears
     * the column in the same transaction that issues the session. The cutoff
     * is computed here from [RECOVERY_WINDOW] and passed to the store, which
     * holds no knowledge of the window's length.
     *
     * The returned [IssuedSession.principalId] is the account principal, which
     * is stable for that subject; the credential is new on every call and is
     * returned exactly once, here.
     */
    fun exchangeGoogle(
        installation: SessionPrincipal,
        idToken: String,
        restore: Boolean = false,
        deviceOwner: LookupOwnerId? = null,
    ): IssuedSession {
        val identity = verifier.verify(idToken)
        val nonce = identity.nonce ?: throw GoogleTokenRejectedException("the ID token carries no nonce")

        val credential = SessionService.newCredential()
        val sessionRowId = UUID.randomUUID()
        // Microsecond truncation, as SessionService does for anonymous
        // sessions: timestamptz keeps microseconds, and a caller that compares
        // its issued expiry with the one it reads back after a restart gets the
        // same string either way.
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val expiresAt = now.plus(SessionService.SESSION_TTL)

        val accountPrincipalId = store.linkInstallation(
            installationPrincipalId = installation.principalId,
            identity = identity,
            sessionRowId = sessionRowId,
            credentialVerifier = SessionService.verifierOf(credential),
            createdAt = now,
            expiresAt = expiresAt,
            nonceVerifier = SessionService.verifierOf(nonce),
            restore = restore,
            // The window's cutoff, computed here so the storage tree never
            // learns the window's length: the account is recoverable while
            // its deletion request is after this instant, and the sign-in is
            // refused as the closed-window 401 at or before it.
            recoveryCutoff = now.minus(RECOVERY_WINDOW),
            // #399: the signing-in installation's device-token owner, when the
            // route carried one. The store attaches that owner's unattached
            // history rows to the account in this transaction; `null` attaches
            // nothing.
            deviceOwner = deviceOwner,
        )
        return IssuedSession(accountPrincipalId, credential, expiresAt)
    }

    companion object {
        /** How long an issued sign-in nonce stays spendable: five minutes. */
        val NONCE_TTL: Duration = Duration.ofMinutes(5)

        /**
         * GH-290: how long after `deletion_requested_at` a deleted account
         * stays recoverable — 30 days, #171's window. A deletion request at
         * or before `now - RECOVERY_WINDOW` has closed it: the sign-in is the
         * ordinary 401 on both the sign-in and the restore route, and the
         * purge after it is #291.
         */
        val RECOVERY_WINDOW: Duration = Duration.ofDays(30)
    }
}

/**
 * GH-290: the exchange's restore offer — the account the sign-in names is
 * awaiting deletion and its [GoogleAccountExchange.RECOVERY_WINDOW] has not
 * closed. The route answers it with the 409 `account_deletion_pending`
 * envelope and writes nothing: the throw leaves the exchange's transaction,
 * nonce consumption included, to roll back, so the same ID token can be sent
 * again — to the restore route, as the user's confirmation.
 */
class AccountDeletionPendingException : RuntimeException("the account is scheduled for deletion")

/** A nonce this server has issued to one principal: the value, once, and its expiry. */
data class IssuedNonce(val nonce: String, val expiresAt: Instant)

/**
 * The persistence seam [GoogleAccountExchange] works through, implemented by
 * `JooqSessionStore` in the style of [SessionStore]: it sees verified values,
 * verifiers and instants, never a Google token and never a credential.
 *
 * One call is the whole exchange and it runs in one database transaction:
 * consume [nonceVerifier] for [installationPrincipalId] — the first statement,
 * and a nonce that matches no unexpired row of that principal fails the whole
 * exchange — then find or create the account for [identity]'s subject, judge
 * its pending deletion ([restore] and [recoveryCutoff], GH-290), refresh
 * its display profile, move [installationPrincipalId]'s history and preferences
 * rows to it unless that principal is itself already an account, end that
 * principal's live sessions, and insert the new session row naming the account
 * principal. It returns the account principal id, which is the same for every
 * call whose verified subject is the same.
 */
interface GoogleAccountStore {
    /**
     * Records one issued nonce: [nonceVerifier] is the digest of the value the
     * client holds, [principalId] is the principal allowed to spend it, and the
     * instants are its issue time and its expiry. Expired nonce rows are
     * cleared in the same statement's unit of work, so the table holds only
     * spendable nonces and their not-yet-swept dead rows.
     */
    fun insertNonce(nonceVerifier: String, principalId: UUID, createdAt: Instant, expiresAt: Instant)

    /**
     * GH-290: [restore] is the user's confirmation of the account's pending
     * deletion, and [recoveryCutoff] is `createdAt - RECOVERY_WINDOW`, the
     * instant from which the window has closed: a `deletion_requested_at` at
     * or before it refuses the exchange as [GoogleTokenRejectedException] on
     * either route, a later one refuses an unconfirmed sign-in as
     * [AccountDeletionPendingException], and a confirmed one is cleared in
     * this transaction. Either refusal rolls the whole transaction — the
     * nonce consumption included — back.
     */
    fun linkInstallation(
        installationPrincipalId: UUID,
        identity: VerifiedGoogleIdentity,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
        nonceVerifier: String,
        restore: Boolean,
        recoveryCutoff: Instant,
        deviceOwner: LookupOwnerId? = null,
    ): UUID
}
