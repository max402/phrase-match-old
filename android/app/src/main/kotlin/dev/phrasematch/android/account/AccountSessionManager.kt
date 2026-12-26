package dev.phrasematch.android.account

import dev.phrasematch.android.network.ClientFailure
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// The per-backend session owner (GH-255, part of #4), on top of GH-253's
// SessionCredentialStore and GH-254's IdentityClient.
//
// One session per backend, kept in the store across restarts and turned into an
// account by the Google exchange — never a new visitor per app start. The
// session is created lazily: nothing here runs at app start, and lookup and
// reading work without a session at all. A backend session lasts the 30 days
// the backend gave it and is never renewed; once its `expiresAt` is not after
// "now", the next feature that needs a session gets a fresh anonymous one.
//
// Every failure is handed back to the caller as the [ClientFailure] the client
// produced and is never retried here: the app makes exactly the requests the
// named method makes.

/** Whose session this app is using on one backend.
 *
 *  [SignedIn] only ever names a stored, unexpired session whose principal is an
 *  account: an expired account session, a session that is this installation's
 *  anonymous one, and having no session at all are all [Anonymous]. */
sealed interface AccountState {

    /** The backend sees this installation's anonymous session, or none yet. */
    data object Anonymous : AccountState

    /** The backend sees the stored account session of a signed-in user. */
    data object SignedIn : AccountState
}

/** The request a confirmed restore replays (GH-299): the session credential
 *  the sign-in ran on and the ID token the exchange refused with the
 *  `account_deletion_pending` offer.
 *
 *  Deliberately not a data class — a generated `toString` would print the ID
 *  token, and a pending restore is never logged. It lives in memory only: it
 *  is never written to disk, and losing it with the process means the writer
 *  simply signs in again. */
class PendingRestore(val credential: String, val idToken: String)

/** GH-299: the exchange answered the 409 `account_deletion_pending` restore
 *  offer. Nothing was stored and nothing was retried; the caller asks the user
 *  whether to restore, and [AccountSessionManager.restore] carries out the
 *  answer. */
class AccountDeletionPending(val restore: PendingRestore) : Exception()

/** The one owner of this app's session on the backend named by [backendKey]
 *  (GH-255, part of #4).
 *
 *  ## What it guarantees
 *
 *  [session], [signIn] and [invalidate] all take one [Mutex], so concurrent
 *  callers cannot race into two sessions: the first [session] call on an empty
 *  store creates the one anonymous session and every other caller waits for it
 *  and gets that same credential from the store instead of POSTing again. The
 *  mutex is not reentrant, which is why [signIn] reaches the session through
 *  its own locked path rather than calling [session] from inside the lock.
 *
 *  A stored session is reused while it is still live — its `expiresAt` is after
 *  [clock]'s instant — and no request is made to reuse it. A session whose
 *  `expiresAt` equals the current instant is already gone: the backend's
 *  sessions are valid *until* that instant, so equality means replaced, and the
 *  next caller gets a fresh anonymous session stored with `isAccount = false`.
 *  A stored `expiresAt` this build cannot read as an instant is treated the
 *  same way, as expired, so an unreadable file is replaced rather than trusted.
 *
 *  ## Sign-in
 *
 *  [signIn] walks the backend's own route order on the session [session]
 *  settled on: mint a nonce, hand it to the Google SDK through [idToken],
 *  exchange the credential and the ID token for an account session, and store
 *  it with `isAccount = true`. A failure leaves the stored session exactly as
 *  it was — a rejected exchange keeps the session the user can still keep
 *  using — with one exception: a `401` from the nonce route means the backend no
 *  longer knows the credential this app holds, so that credential is cleared
 *  and the next [session] starts a new anonymous session. Nothing is retried
 *  automatically on any failure.
 *
 *  GH-299: an exchange that answers `409 account_deletion_pending` is the
 *  backend's restore offer, not a failure to report. It surfaces as
 *  [AccountDeletionPending] carrying the request a restore would replay, with
 *  the stored session unchanged and no request retried; [restore] runs that
 *  request once the user confirms.
 *
 *  ## State
 *
 *  [state] is recomputed from the session every method just settled on, so it
 *  can only describe a session that is actually stored and still live. It
 *  starts at [AccountState.Anonymous] — before anything has been read, the app
 *  has no session to call its own.
 *
 *  @param backendKey the normalized `BackendEndpoint.backendKey` whose session
 *      this instance owns; sessions are never mixed across backends.
 *  @param client the identity client of the same backend.
 *  @param store the session store, keyed by [backendKey].
 *  @param clock the source of "now" the expiry comparison runs against. */
class AccountSessionManager(
    private val backendKey: String,
    private val client: IdentityClient,
    private val store: SessionCredentialStore,
    private val clock: Clock = Clock.systemUTC(),
) {

    private val _state = MutableStateFlow<AccountState>(AccountState.Anonymous)

    /** Whether this backend's session is the caller's account or this
     *  installation's anonymous one. */
    val state: StateFlow<AccountState> = _state.asStateFlow()

    /** Serializes every session decision for this backend, so concurrent
     *  callers share one session and one view of the store. */
    private val mutex = Mutex()

    /** Re-read the stored session and republish [state]. Makes no request.
     *  Like every other method it waits for the [Mutex], so a refresh can
     *  never publish a state older than an operation already in flight — at the
     *  cost of waiting behind a slow sign-in. */
    suspend fun refresh() {
        mutex.withLock {
            publish(store.read(backendKey))
        }
    }

    /** The session to authenticate as on this backend.
     *
     *  Returns the stored session when it is still live, making no request at
     *  all; otherwise creates one anonymous session, stores it as this
     *  installation's (`isAccount = false`), and returns it. Concurrent callers
     *  get the same session: only the first one creates it. */
    suspend fun session(): StoredSession = mutex.withLock { obtainSession() }

    /** The credential of a *live account* session, or null — with no
     *  anonymous fallback (#265's report route, which an anonymous session
     *  would be refused by).
     *
     *  Reads the store and republishes [state] under the [Mutex] exactly the
     *  way [refresh] does, making no request: an expired account session is
     *  published as [AccountState.Anonymous] before the caller learns there
     *  is no credential, and the credential is returned only while the stored
     *  session belongs to an account and its expiry still lies ahead. */
    suspend fun accountCredential(): String? = mutex.withLock {
        val stored = store.read(backendKey)
        publish(stored)
        stored?.takeIf { it.isAccount && isLive(it) }?.credential
    }

    /** Turn this backend's session into the caller's account session.
     *
     *  [session] first, then the nonce for that credential, then [idToken] with
     *  the nonce, then the exchange; the account session the backend answers
     *  with is stored with `isAccount = true` and [state] becomes
     *  [AccountState.SignedIn].
     *
     *  Any failure is rethrown as it came, with the stored session left alone —
     *  except a `401` from the nonce route, which clears the stored credential
     *  because the backend no longer recognizes it. A failure is never retried
     *  here: each route is called at most once per [signIn].
     *
     *  @param idToken hands the minted nonce to the identity provider and
     *      returns the Google ID token for it. */
    suspend fun signIn(idToken: suspend (nonce: String) -> String): StoredSession =
        mutex.withLock {
            val base = obtainSession()

            val nonce = try {
                client.googleNonce(base.credential)
            } catch (failure: ClientFailure.Http) {
                if (failure.status == HTTP_UNAUTHORIZED) {
                    // The backend does not know this credential any more, so it
                    // is dropped; the next session() mints a fresh anonymous one.
                    store.clear(backendKey)
                    publish(null)
                }
                throw failure
            }

            val token = idToken(nonce.nonce)
            // A failure here — a 401 included — keeps the session the caller
            // already has: only the nonce route's 401 clears anything, and the
            // exchange is not retried.
            val issued = try {
                client.exchangeGoogle(base.credential, token)
            } catch (failure: ClientFailure.Http) {
                if (failure.status == HTTP_CONFLICT && failure.error?.code == ACCOUNT_DELETION_PENDING) {
                    // GH-299: the restore offer. The stored session is the
                    // anonymous one the user still has, the exchange is not
                    // retried, and the decision belongs to the user — the
                    // caller asks and calls [restore] with the answer.
                    throw AccountDeletionPending(PendingRestore(base.credential, token))
                }
                throw failure
            }

            val account = StoredSession(
                principalId = issued.principalId,
                credential = issued.credential,
                expiresAt = issued.expiresAt,
                isAccount = true,
            )
            store.write(backendKey, account)
            publish(account)
            account
        }

    /** Carry out the user's confirmation of a pending deletion (GH-299).
     *
     *  Posts the refused exchange's own credential and ID token to the restore
     *  route, once, under the [Mutex], and stores the account session the
     *  backend answers with as `isAccount = true`, so [state] becomes
     *  [AccountState.SignedIn].
     *
     *  Any failure is rethrown as it came and leaves the stored session alone,
     *  never retried here: a failed restore is not tried again on its own.
     *
     *  @param pending the request the sign-in offered to restore. */
    suspend fun restore(pending: PendingRestore): StoredSession = mutex.withLock {
        val issued = client.restoreGoogle(pending.credential, pending.idToken)

        val account = StoredSession(
            principalId = issued.principalId,
            credential = issued.credential,
            expiresAt = issued.expiresAt,
            isAccount = true,
        )
        store.write(backendKey, account)
        publish(account)
        account
    }

    /** Send this credential to the deletion route (GH-258), once, under the
     *  [Mutex] — the deletion is a decision about this backend's session, so it
     *  runs through the session owner like every other identity route. Any
     *  failure is rethrown as it came and is never retried here.
     *
     *  @param credential the session credential the deletion is presented with. */
    suspend fun deleteAccount(credential: String) = mutex.withLock {
        client.deleteAccount(credential)
    }

    /** Drop the stored session, but only when [credential] is the one stored.
     *
     *  A credential from a session this backend no longer holds — a stale
     *  callback arriving after a newer session — changes nothing at all, not
     *  even [state]. */
    suspend fun invalidate(credential: String) {
        mutex.withLock {
            val stored = store.read(backendKey)
            if (stored != null && stored.credential == credential) {
                store.clear(backendKey)
                publish(null)
            } else {
                publish(stored)
            }
        }
    }

    // ---- the locked paths --------------------------------------------------

    /** The live stored session, or a fresh anonymous one. The caller must hold
     *  [mutex]; [signIn] uses this so its base session cannot be replaced by
     *  another caller between the read and the exchange. */
    private suspend fun obtainSession(): StoredSession {
        val now = clock.instant()
        val stored = store.read(backendKey)
        if (stored != null && isLive(stored, now)) {
            publish(stored)
            return stored
        }
        // Published before the request: if creation fails, an expired account
        // session must not stay SignedIn.
        publish(stored)
        val issued = client.createAnonymous()
        val created = StoredSession(
            principalId = issued.principalId,
            credential = issued.credential,
            expiresAt = issued.expiresAt,
            isAccount = false,
        )
        store.write(backendKey, created)
        publish(created)
        return created
    }

    /** Publish [state] for [session]: [AccountState.SignedIn] only for a stored,
     *  live session that belongs to an account. */
    private fun publish(session: StoredSession?) {
        _state.value = if (session != null && session.isAccount && isLive(session)) {
            AccountState.SignedIn
        } else {
            AccountState.Anonymous
        }
    }

    /** True while [session]'s expiry still lies ahead of the current instant.
     *  The backend's sessions are valid *until* `expiresAt`, so an instant
     *  equal to now is not live; an `expiresAt` that is not an instant this
     *  build can read is not live either. */
    private fun isLive(session: StoredSession, now: Instant = clock.instant()): Boolean {
        return try {
            Instant.parse(session.expiresAt).isAfter(now)
        } catch (unreadable: DateTimeException) {
            false
        }
    }

    private companion object {

        /** The status that says the credential this app held is no longer known. */
        const val HTTP_UNAUTHORIZED = 401

        /** GH-299: the status of the restore offer, which says the account
         *  exists, is pending deletion, and waits for the user. */
        const val HTTP_CONFLICT = 409

        /** GH-299: the envelope code that names that offer. */
        const val ACCOUNT_DELETION_PENDING = "account_deletion_pending"
    }
}
