package app.phrasematch.storage

import app.phrasematch.identity.AccountDeletionPendingException
import app.phrasematch.identity.AccountDeletionStore
import app.phrasematch.identity.GoogleAccountStore
import app.phrasematch.identity.GoogleTokenRejectedException
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.identity.SessionStore
import app.phrasematch.identity.StoredSession
import app.phrasematch.identity.VerifiedGoogleIdentity
import app.phrasematch.storage.jooq.tables.AnonymousSessions
import app.phrasematch.storage.jooq.tables.GoogleAccounts
import app.phrasematch.storage.jooq.tables.GoogleSignInNonces
import app.phrasematch.storage.jooq.tables.LookupHistory
import app.phrasematch.storage.jooq.tables.PrincipalPreferences
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.exception.DataAccessException as JooqDataAccessException
import org.jooq.impl.DSL
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.stereotype.Repository

/**
 * GH-155: the [SessionStore] on jOOQ against PostgreSQL (#147's generated
 * models), stored in the V3 `anonymous_sessions` table.
 *
 * The store writes and reads verifiers and instants and nothing else: neither
 * a session credential nor a sign-in nonce ever crosses this boundary in the
 * clear, so the column set is the proof of AC2 — there is no field a bearer
 * value could land in. The DSL context is built from the application's own
 * [DataSource]; there is no second connection source, and the only unit of
 * work wider than one statement is [linkInstallation]. The one two-statement
 * operation, [insertNonce], needs no transaction either: its sweep of expired
 * rows and its insert do not depend on each other's outcome, so the worst a
 * concurrent issue can cost is one dead row surviving to the next sweep.
 *
 * GH-159 adds [GoogleAccountStore] to the same class because the sign-in
 * exchange needs the session rows, their principal, and the caller's nonce in
 * the same unit of work as the account and the transferred rows:
 * [linkInstallation] is one place in this store that opens a transaction, and
 * it is the only way an account principal ever appears. GH-171 adds
 * [AccountDeletionStore] for the same reason in reverse: the soft delete needs
 * the account row and the account's session rows in one transaction
 * ([requestDeletion]), and the route's earlier 401 for a non-account session
 * is the read-only [isAccount] check on the same `google_accounts` table.
 */
@Repository
class JooqSessionStore(dataSource: DataSource) : SessionStore, GoogleAccountStore, AccountDeletionStore {

    private val dsl = DSL.using(dataSource, SQLDialect.POSTGRES)

    private val sessions = AnonymousSessions.ANONYMOUS_SESSIONS

    private val accounts = GoogleAccounts.GOOGLE_ACCOUNTS

    private val history = LookupHistory.LOOKUP_HISTORY

    private val preferences = PrincipalPreferences.PRINCIPAL_PREFERENCES

    private val nonces = GoogleSignInNonces.GOOGLE_SIGN_IN_NONCES

    override fun insert(
        principalId: UUID,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
    ) {
        insertSession(dsl, principalId, sessionRowId, credentialVerifier, createdAt, expiresAt)
    }

    override fun findByVerifier(credentialVerifier: String): StoredSession? =
        translatingFailures("the session lookup failed") {
            dsl.select(sessions.PRINCIPAL_ID, sessions.EXPIRES_AT)
                .from(sessions)
                .where(sessions.CREDENTIAL_VERIFIER.eq(credentialVerifier))
                .fetchOne()
                ?.let { row ->
                    StoredSession(
                        principalId = row[sessions.PRINCIPAL_ID],
                        expiresAt = row.get(sessions.EXPIRES_AT, Instant::class.java),
                    )
                }
        }

    /**
     * Records one issued sign-in nonce: the digest of the client's value, the
     * principal allowed to spend it, and its lifetime. Rows whose expiry has
     * already passed are deleted first, which is what keeps the table the size
     * of the outstanding sign-ins rather than the size of every sign-in ever
     * attempted.
     */
    override fun insertNonce(nonceVerifier: String, principalId: UUID, createdAt: Instant, expiresAt: Instant) {
        translatingFailures("the sign-in nonce was not stored") {
            dsl.deleteFrom(nonces)
                .where(nonces.EXPIRES_AT.le(createdAt.atOffset(ZoneOffset.UTC)))
                .execute()
            dsl.insertInto(nonces)
                .set(nonces.NONCE_VERIFIER, nonceVerifier)
                .set(nonces.PRINCIPAL_ID, principalId)
                .set(nonces.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
                .set(nonces.EXPIRES_AT, expiresAt.atOffset(ZoneOffset.UTC))
                .execute()
        }
    }

    /**
     * The whole GH-159 exchange in one jOOQ-managed transaction on one
     * connection: every statement below runs against the transaction's own
     * [DSL] context, so a failure anywhere rolls back the consumed nonce row,
     * the account row, the transferred rows, the deleted installation sessions,
     * and the new session row together — which is what lets a sign-in that
     * failed on storage be retried with the nonce it already holds. The instants
     * arrive already truncated to the microsecond
     * `timestamptz` keeps ([GoogleAccountExchange] truncates them, as
     * [SessionService] does) and are written as UTC offsets.
     *
     * The statements, in the order the exchange's policy states them:
     *
     * 1. Consume the nonce. A single `DELETE` on the digest, the caller's
     *    principal, and an expiry still in the future: exactly one matching row
     *    is the whole replay defense, and anything else — unknown, already
     *    spent, issued to another principal, or expired — deletes nothing and
     *    refuses the exchange as [GoogleTokenRejectedException], which the route
     *    answers with its 401. Being first is what makes the refuse-nothing rule
     *    hold: an exchange that never spent its nonce has also written nothing
     *    else. The delete is atomic against a concurrent sign-in with the same
     *    nonce — one of the two gets the row, the other gets zero and is
     *    refused — and the exception leaves the transaction before any of the
     *    statements below runs.
     * 2. Insert the account for the verified subject, `ON CONFLICT DO NOTHING`
     *    on the subject's unique index. Against a concurrent first sign-in of
     *    the same subject the conflict target makes this wait for that
     *    transaction and then skip, so the read in step 3 always finds the one
     *    account row and two installations can never create two accounts for
     *    one subject. That read locks the row (`FOR UPDATE`) and holds the
     *    lock through the session issuance in step 7, so a concurrent
     *    [requestDeletion] cannot mark the account and revoke its sessions
     *    between the read and the new credential: the delete waits for this
     *    transaction, or the sign-in judges the deletion the delete
     *    committed.
     * 3. Refresh the display profile from the newest verified claims. Only
     *    `email` and `display_name` move: `principal_id` and `created_at` are
     *    the account's stable part, and the profile is whatever the token in
     *    hand says.
     *
     * GH-290 inserts the recovery-window judgment between steps 2 and 3: a
     * non-null `deletion_requested_at` at or before `recoveryCutoff` is the
     * closed window and refuses the exchange as [GoogleTokenRejectedException]
     * on either route; a non-null value after the cutoff refuses an
     * unconfirmed sign-in (`!restore`) as [AccountDeletionPendingException],
     * the route's 409 restore offer; and a confirmed one (`restore`) is set
     * to NULL in this transaction, which is the restore. Either refusal
     * throws out of the transaction, so the consumed nonce row and every
     * statement above roll back with it — which is what keeps the offer's
     * nonce spendable by the confirming request.
     *
     * Steps 4 and 5 are the migration, and they run only when the calling
     * principal is not itself an account: `google_accounts` carrying its
     * `principal_id` is exactly what "this caller has already signed in" means.
     * A repeat sign-in therefore keeps the account's own history and saved
     * preferences instead of deleting them, and a sign-in into a different
     * Google account from an account session leaves the first account's rows
     * where they are instead of moving them to the new one.
     *
     * 4. Move every `lookup_history` row this installation owns to the account.
     *    The legacy unscoped rows carry a NULL owner and match neither
     *    predicate, which is exactly #156's decision that they transfer to
     *    nobody.
     * 5. Preferences: the installation's row moves when the account has none,
     *    and is deleted when the account already has one. The `principal_id`
     *    swap is checked by the table's primary key — the account row and the
     *    installation row cannot both exist after this statement — so the
     *    account's stored settings win over a second installation's, and no
     *    row is left owned by a principal that has signed in.
     * 6. Delete this principal's session rows. Every one of them, live or
     *    already expired: deleting rather than back-dating `expires_at` avoids
     *    a row that would violate the V3 expiry CHECK when the exchange runs in
     *    the same microsecond the session was created, and it matches #155's
     *    rule that a refused credential says nothing about whether a session
     *    once existed. Deleting by principal — not by session row id — is what
     *    rotates an installation that holds more than one live session, and it
     *    reaches only this principal's rows: another installation's sessions,
     *    and another account's, are untouched.
     * 7. Insert the new session row naming the account principal, through
     *    [insertSession] — the same statement the anonymous [insert] uses — so
     *    the two session kinds share one column set and one write.
     */
    override fun linkInstallation(
        installationPrincipalId: UUID,
        identity: VerifiedGoogleIdentity,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
        nonceVerifier: String,
        restore: Boolean,
        recoveryCutoff: Instant,
        deviceOwner: LookupOwnerId?,
    ): UUID =
        translatingFailures("the sign-in exchange failed") {
            exchangeInOneTransaction(
                installationPrincipalId,
                identity,
                sessionRowId,
                credentialVerifier,
                createdAt,
                expiresAt,
                nonceVerifier,
                restore,
                recoveryCutoff,
                deviceOwner,
            )
        }

    /**
     * GH-171: whether `google_accounts` carries [principalId]. Read-only, so
     * the route can refuse a non-account session with its 401 before it
     * reads the confirm body; the same `fetchExists` the sign-in exchange
     * already uses to tell an account caller from an installation.
     */
    override fun isAccount(principalId: UUID): Boolean =
        translatingFailures("the account lookup failed") {
            dsl.fetchExists(dsl.selectOne().from(accounts).where(accounts.PRINCIPAL_ID.eq(principalId)))
        }

    /**
     * GH-171: the soft delete in one jOOQ-managed transaction on one
     * connection, in the style of [linkInstallation]. The account update is
     * the transaction's first statement and its verdict: a principal
     * `google_accounts` does not carry updates no row, so the transaction
     * commits having written and revoked nothing and the answer is `false` —
     * the anonymous case, which must leave the installation's live sessions
     * live. Only a matched account row reaches the session delete, which
     * removes every `anonymous_sessions` row of that principal, live or
     * already expired: after a confirmed delete no credential of the account
     * resolves, while another account's rows are untouched because both
     * statements are scoped to [principalId]. The instant arrives already
     * truncated to the microsecond `timestamptz` keeps ([AccountDeletion]
     * truncates it, as [SessionService] and [GoogleAccountExchange] do) and
     * is written as a UTC offset, like every other instant here.
     */
    override fun requestDeletion(principalId: UUID, requestedAt: Instant): Boolean =
        translatingFailures("the account deletion was not recorded") {
            dsl.transactionResult { configuration ->
                val tx = DSL.using(configuration)

                val updated = tx.update(accounts)
                    .set(accounts.DELETION_REQUESTED_AT, requestedAt.atOffset(ZoneOffset.UTC))
                    .where(accounts.PRINCIPAL_ID.eq(principalId))
                    .execute()
                if (updated == 0) {
                    // Not an account: no google_accounts row to mark, and the
                    // session rows below must not run, so the anonymous
                    // caller keeps its live session.
                    false
                } else {
                    tx.deleteFrom(sessions)
                        .where(sessions.PRINCIPAL_ID.eq(principalId))
                        .execute()
                    true
                }
            }
        }

    /**
     * jOOQ reports a failed statement as its own `DataAccessException` (after
     * its own rollback, inside a transaction), outside Spring's DAO hierarchy.
     * The sign-in routes' storage verdict — 503 `storage_failure` — is decided
     * on that hierarchy, so the failure is translated at this boundary rather
     * than leaking a jOOQ type into the HTTP layer.
     */
    private fun <T> translatingFailures(task: String, statements: () -> T): T =
        try {
            statements()
        } catch (failure: JooqDataAccessException) {
            val sql = failure.getCause(SQLException::class.java)
                ?: SQLException(failure.message, failure.sqlState(), failure)
            throw UncategorizedSQLException(task, "", sql)
        }

    /** The exchange's statements, all on the transaction's own DSL context. */
    private fun exchangeInOneTransaction(
        installationPrincipalId: UUID,
        identity: VerifiedGoogleIdentity,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
        nonceVerifier: String,
        restore: Boolean,
        recoveryCutoff: Instant,
        deviceOwner: LookupOwnerId?,
    ): UUID =
        dsl.transactionResult { configuration ->
            val tx = DSL.using(configuration)

            val consumed = tx.deleteFrom(nonces)
                .where(nonces.NONCE_VERIFIER.eq(nonceVerifier))
                .and(nonces.PRINCIPAL_ID.eq(installationPrincipalId))
                .and(nonces.EXPIRES_AT.gt(createdAt.atOffset(ZoneOffset.UTC)))
                .execute()
            if (consumed != 1) {
                throw GoogleTokenRejectedException("the ID token's nonce is unknown, expired or already used")
            }

            tx.insertInto(accounts)
                .set(accounts.PRINCIPAL_ID, UUID.randomUUID())
                .set(accounts.PROVIDER_SUBJECT, identity.subject)
                .set(accounts.EMAIL, identity.email)
                .set(accounts.DISPLAY_NAME, identity.displayName)
                .set(accounts.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
                .onConflict(accounts.PROVIDER_SUBJECT)
                .doNothing()
                .execute()

            // GH-290: the account's principal id and pending deletion are
            // read in one `SELECT ... FOR UPDATE`, and the row lock it takes
            // is held through the session issuance below. A transaction
            // alone does not serialize these operations: `requestDeletion`
            // marks the account and revokes its sessions in its own
            // transaction, so an unlocked read here could take a NULL
            // snapshot just before a concurrent delete committed and then
            // issue a fresh credential on an account already pending
            // deletion. With the lock, one of the two orders always holds:
            // the delete lands first and the locked read judges the request
            // it committed, or the delete's update waits for this
            // transaction to commit and marks the account afterwards.
            //
            // The cutoff arrives from the identity side, so this store never
            // learns the window's length — only that the exchange refused.
            // Both refusals throw out of the transaction, which rolls the
            // consumed nonce row and the account insert-or-refresh above
            // back: the offer leaves the nonce spendable, and the closed
            // window leaves everything untouched.
            val accountRow = tx.select(accounts.PRINCIPAL_ID, accounts.DELETION_REQUESTED_AT)
                .from(accounts)
                .where(accounts.PROVIDER_SUBJECT.eq(identity.subject))
                .forUpdate()
                .fetchOne()
                ?: error("no account row for verified subject \"${identity.subject}\" after the exchange's insert")

            val accountPrincipalId = accountRow[accounts.PRINCIPAL_ID]
            val deletionRequestedAt = accountRow.get(accounts.DELETION_REQUESTED_AT, Instant::class.java)
            if (deletionRequestedAt != null) {
                if (!deletionRequestedAt.isAfter(recoveryCutoff)) {
                    // The window closed at or before this instant: neither
                    // the sign-in route nor the confirming restore recovers
                    // it, and the ordinary 401 refusal writes nothing.
                    throw GoogleTokenRejectedException(
                        "the account's 30-day recovery window has closed"
                    )
                }
                if (!restore) {
                    // The restore offer: 409 account_deletion_pending, with
                    // the nonce rolled back so the same token can confirm.
                    throw AccountDeletionPendingException()
                }
                // The user confirmed inside the window: this is the restore,
                // in the same transaction that issues the session.
                tx.update(accounts)
                    .setNull(accounts.DELETION_REQUESTED_AT)
                    .where(accounts.PRINCIPAL_ID.eq(accountPrincipalId))
                    .execute()
            }

            tx.update(accounts)
                .set(accounts.EMAIL, identity.email)
                .set(accounts.DISPLAY_NAME, identity.displayName)
                .where(accounts.PRINCIPAL_ID.eq(accountPrincipalId))
                .execute()

            // This caller has already signed in: its principal is an account.
            // Nothing of any account's moves in that case — not on a repeat
            // sign-in for its own subject, which would otherwise delete the
            // account's saved preferences, and not on a sign-in into another
            // subject from this session, which would otherwise hand this
            // account's history and settings to that new account.
            val callerIsAccount =
                tx.fetchExists(tx.selectOne().from(accounts).where(accounts.PRINCIPAL_ID.eq(installationPrincipalId)))

            if (!callerIsAccount) {
                tx.update(history)
                    .set(history.PRINCIPAL_ID, accountPrincipalId)
                    .where(history.PRINCIPAL_ID.eq(installationPrincipalId))
                    .execute()

                // #399: the signing-in installation's device-token history,
                // attached in the same transaction: only rows still unattached
                // (`principal_id = device_owner_id`) move, and `device_owner_id`
                // itself never changes, so a row that already belongs to an
                // account stays there. A caller that is itself an account
                // moves nothing, exactly like the session-principal transfer.
                if (deviceOwner != null) {
                    tx.update(history)
                        .set(history.PRINCIPAL_ID, accountPrincipalId)
                        .where(history.DEVICE_OWNER_ID.eq(deviceOwner.value))
                        .and(history.PRINCIPAL_ID.eq(deviceOwner.value))
                        .execute()
                }

                val accountHasPreferences = tx.selectOne()
                    .from(preferences)
                    .where(preferences.PRINCIPAL_ID.eq(accountPrincipalId))
                    .fetchAny() != null
                if (accountHasPreferences) {
                    tx.deleteFrom(preferences)
                        .where(preferences.PRINCIPAL_ID.eq(installationPrincipalId))
                        .execute()
                } else {
                    tx.update(preferences)
                        .set(preferences.PRINCIPAL_ID, accountPrincipalId)
                        .where(preferences.PRINCIPAL_ID.eq(installationPrincipalId))
                        .execute()
                }
            }

            tx.deleteFrom(sessions)
                .where(sessions.PRINCIPAL_ID.eq(installationPrincipalId))
                .execute()

            insertSession(tx, accountPrincipalId, sessionRowId, credentialVerifier, createdAt, expiresAt)

            accountPrincipalId
        }

    /**
     * The one session-row statement, shared by the anonymous [insert] and step
     * 6 of [linkInstallation] so the two session kinds cannot drift apart in
     * their columns. [context] is the caller's: the store's own DSL for an
     * anonymous session, the transaction's DSL inside [linkInstallation].
     */
    private fun insertSession(
        context: DSLContext,
        principalId: UUID,
        sessionRowId: UUID,
        credentialVerifier: String,
        createdAt: Instant,
        expiresAt: Instant,
    ) {
        context.insertInto(sessions)
            .set(sessions.ID, sessionRowId)
            .set(sessions.PRINCIPAL_ID, principalId)
            .set(sessions.CREDENTIAL_VERIFIER, credentialVerifier)
            .set(sessions.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
            .set(sessions.EXPIRES_AT, expiresAt.atOffset(ZoneOffset.UTC))
            .execute()
    }
}
