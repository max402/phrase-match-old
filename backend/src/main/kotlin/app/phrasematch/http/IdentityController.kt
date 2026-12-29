package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.AccountDeletionPendingException
import app.phrasematch.identity.GoogleAccountExchange
import app.phrasematch.identity.GoogleTokenRejectedException
import app.phrasematch.identity.SessionPrincipal
import app.phrasematch.identity.SessionService
import java.time.Instant
import java.util.UUID
import org.springframework.dao.DataAccessException
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * GH-155: the anonymous session routes — the MVP's first session surface,
 * served under `/api/v1` like the rest of the API since #288.
 *
 * - `POST /api/v1/sessions/anonymous` issues one anonymous session and
 *   answers 201 with the opaque credential and its expiry. This is the only
 *   moment the credential exists outside the client: the response is its one
 *   and only appearance on the wire.
 * - `GET /api/v1/sessions/current` resolves the presented credential to its
 *   principal. The header convention is `Authorization: Bearer <credential>`;
 *   an absent header, a wrong scheme, an unknown credential, and an expired
 *   session all answer 401 `unauthorized` with one identical envelope, so a
 *   refused caller cannot tell which failure it hit.
 * - `POST /api/v1/sessions/google/nonce` (#159) mints one short-lived sign-in
 *   nonce for the caller's current session, so that the sign-in below can prove
 *   it is presenting something this server just issued to this installation.
 * - `POST /api/v1/sessions/google` (#159) exchanges the caller's session and a
 *   Google ID token for an account session. The credential it returns resolves
 *   through the current route like any other, and its `principalId` is the
 *   account principal the verified subject belongs to. GH-290 adds one answer:
 *   an account still awaiting deletion inside its 30-day recovery window is
 *   the 409 `account_deletion_pending` restore offer, with nothing written.
 * - `POST /api/v1/sessions/google/restore` (#290) is the user's confirmation:
 *   the same headers, body, validation, and responses as the exchange route,
 *   calling the same exchange with `restore = true`. Inside the window it
 *   answers 201 like any sign-in and clears the pending deletion; once the
 *   window has closed it is the exchange route's 401, as is an unconfirmed
 *   sign-in's — the route changes nothing about *what* signs in, only about
 *   what the pending account answers.
 *
 * The session routes sit behind the same [ApiRequestGuard] registration as the
 * rest of `/api/v1`:
 * the loopback Host/Origin check and the request-body cap stay a network
 * boundary of their own (the ticket keeps the loopback check "a separate
 * network boundary"), so a disallowed origin is refused before a session is
 * issued, exchanged, or resolved. Session authentication is the credential this
 * controller checks on top of that boundary, not a replacement for it.
 */
@RestController
@RequestMapping("/api/v1/sessions")
class IdentityController(
    private val sessions: SessionService,
    private val googleAccounts: GoogleAccountExchange,
) {

    /** Issues one anonymous session; 201 with the credential, once. */
    @PostMapping("/anonymous")
    fun createAnonymousSession(): ResponseEntity<String> {
        val issued = sessions.createAnonymous()
        return issuedSessionResponse(issued.principalId, issued.credential, issued.expiresAt)
    }

    /**
     * Resolves the presented `Authorization: Bearer` credential, or 401. The
     * `Bearer` scheme is required: a credential presented bare, or under any
     * other scheme, gets the same 401 envelope as an unknown or expired one —
     * there is exactly one authentication convention at this boundary.
     */
    @GetMapping("/current")
    fun currentSession(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
    ): ResponseEntity<String> {
        val principal = bearerPrincipal(authorization)
            ?: return apiErrorEnvelope(
                ApiErrorCode.UNAUTHORIZED,
                "this route needs an anonymous session credential in the Authorization: Bearer header",
            )
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(CurrentSessionWire(principal.principalId, principal.expiresAt)))
    }

    /**
     * GH-159: mints one sign-in nonce for the caller's current session,
     * answering 201 with `{"nonce", "expiresAt"}`. The nonce is the exchange
     * route's proof that this installation is the one signing in: the client
     * signs in with the Google account and gets the ID token back with this
     * exact value in its `nonce` claim, and only the token carrying it is
     * accepted. It is spendable once, for the principal it was issued to, for
     * [GoogleAccountExchange.NONCE_TTL] — the value, not its digest, appears on
     * the wire exactly once here. No body.
     *
     * - 201 `{"nonce", "expiresAt"}`.
     * - 401 `unauthorized` — the same envelope and the same condition as the
     *   exchange route: no current session credential in the Bearer header.
     * - 503 `storage_failure` — the nonce could not be recorded.
     */
    @PostMapping("/google/nonce")
    fun issueGoogleSignInNonce(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
    ): ResponseEntity<String> {
        val installation = bearerPrincipal(authorization)
            ?: return apiErrorEnvelope(
                ApiErrorCode.UNAUTHORIZED,
                "this route needs the signing-in installation's session credential in the Authorization: Bearer header",
            )
        val issued = try {
            googleAccounts.issueNonce(installation)
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return ResponseEntity
            .status(201)
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(IssuedNonceWire(issued.nonce, issued.expiresAt)))
    }

    /**
     * GH-159: exchanges the caller's session for an account session belonging
     * to the account the submitted Google ID token is verified for.
     *
     * The caller must already hold a current session — an anonymous one from
     * the route above, or any session the installation is signed into — because
     * the exchange migrates the data that session's principal owns, and the ID
     * token must carry the nonce that session was just issued above: a token
     * without it, or with somebody else's, is refused like any other bad
     * credential.
     *
     * The body is `{"idToken": "…"}`: one `idToken` string, no more and no
     * other property ([DomainJson]'s strict rules refuse the rest), concrete
     * JSON media type, and at most [MAX_ID_TOKEN_CHARACTERS] characters — a
     * Google ID token is roughly 1–2 KB and the cap refuses anything larger
     * before the token is verified or any row is written.
     *
     * - 201 `{"principalId", "credential", "expiresAt"}` — the same success
     *   body as an anonymous creation, with the account principal. A repeat for
     *   one verified subject answers 201 the same way with the same
     *   `principalId` and a new credential.
     * - 401 `unauthorized` — no session credential; a token the verifier
     *   refused: bad signature, wrong audience or issuer, expired, no subject;
     *   or a nonce that is absent from the token, never issued, issued to
     *   another principal, expired, or already spent. The same envelope the
     *   session routes already use, with the check that refused, never the
     *   token. GH-290: an account whose 30-day recovery window has closed is
     *   this 401 on this route as on the restore route.
     * - 409 `account_deletion_pending` — GH-290: the account the token names
     *   is confirmed for deletion and still inside its recovery window. This
     *   is the restore offer: nothing is written, the request's nonce rolls
     *   back with the exchange, and the client confirms by posting the same
     *   request to [restoreGoogleAccount].
     * - 400 `invalid_request`, 415 `unsupported_media_type` — the §4 envelope
     *   for a body this route cannot read.
     * - 503 `storage_failure` — the exchange's transaction failed; nothing was
     *   committed.
     *
     * #399: an optional `X-Device-Token` header names the signing-in
     * installation's device token. A present value that is empty or over
     * 200 characters is a `400` before anything is written; a valid one
     * attaches that token's unattached history rows to the account in the
     * exchange's transaction. Absent, nothing is attached.
     *
     * [ApiErrorHandler] is scoped to the card and history controllers, so this
     * route answers its own failures, the way `currentSession` and
     * `PrincipalDataController` do.
     */
    @PostMapping("/google")
    fun exchangeGoogleIdentity(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestHeader(name = DEVICE_TOKEN_HEADER, required = false) deviceToken: String?,
        @RequestBody(required = false) body: String?,
    ): ResponseEntity<String> = googleExchange(authorization, contentType, deviceToken, body, restore = false)

    /**
     * GH-290: the user's confirmation of a pending deletion — the same
     * headers, body, validation, and responses as [exchangeGoogleIdentity],
     * calling the same exchange with `restore = true`. Inside the recovery
     * window it answers 201 like any sign-in and clears
     * `deletion_requested_at` in the exchange's transaction; with the window
     * closed, or the account not awaiting deletion at all, it is the same
     * answer the sign-in route gives — a plain sign-in for an active account,
     * the 401 for a closed window. The 409 restore offer never answers here:
     * this route *is* the confirmation.
     */
    @PostMapping("/google/restore")
    fun restoreGoogleAccount(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestHeader(name = DEVICE_TOKEN_HEADER, required = false) deviceToken: String?,
        @RequestBody(required = false) body: String?,
    ): ResponseEntity<String> = googleExchange(authorization, contentType, deviceToken, body, restore = true)

    /**
     * The one exchange handler behind both routes: everything the ticket's
     * "same headers, body, validation and responses" means, with the only
     * difference being the `restore` flag the exchange's recovery judgment
     * reads.
     */
    private fun googleExchange(
        authorization: String?,
        contentType: String?,
        deviceToken: String?,
        body: String?,
        restore: Boolean,
    ): ResponseEntity<String> {
        val installation = bearerPrincipal(authorization)
            ?: return apiErrorEnvelope(
                ApiErrorCode.UNAUTHORIZED,
                "this route needs the signing-in installation's session credential in the Authorization: Bearer header",
            )
        // #399: the optional X-Device-Token, validated before the content
        // type and body so a bad one writes nothing — not even the nonce
        // consumption the exchange would spend. Absent is fine; present but
        // empty or over-long is a 400.
        val deviceTokenValue = deviceToken?.trim()
        if (deviceTokenValue != null &&
            (deviceTokenValue.isEmpty() || deviceTokenValue.length > MAX_DEVICE_TOKEN_CHARACTERS)
        ) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "X-Device-Token must be 1-$MAX_DEVICE_TOKEN_CHARACTERS characters",
            )
        }
        val deviceOwner = deviceTokenValue?.let { DeviceTokenOwner.of(it) }
        if (!isConcreteJson(contentType)) {
            return apiErrorEnvelope(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
        val submitted = try {
            DomainJson.mapper.readValue(body, GoogleExchangeRequest::class.java)
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid {\"idToken\": …} document: ${clipMessage(failure.message)}",
            )
        }
        val idToken = submitted.idToken.trim()
        if (idToken.isEmpty()) {
            return apiErrorEnvelope(ApiErrorCode.INVALID_REQUEST, "idToken must not be blank")
        }
        if (idToken.length > MAX_ID_TOKEN_CHARACTERS) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "idToken must be at most $MAX_ID_TOKEN_CHARACTERS characters, got ${idToken.length}",
            )
        }

        val issued = try {
            googleAccounts.exchangeGoogle(installation, idToken, restore, deviceOwner)
        } catch (failure: AccountDeletionPendingException) {
            // GH-290: the restore offer — the account is awaiting deletion
            // inside its recovery window, and this route only offers it on
            // the sign-in route (the restore route *is* the confirmation).
            return apiErrorEnvelope(
                ApiErrorCode.ACCOUNT_DELETION_PENDING,
                "this account is scheduled for deletion; confirm to restore it",
            )
        } catch (failure: GoogleTokenRejectedException) {
            // The refusal reason is this service's own fixed wording; the
            // credential the caller submitted is never echoed back.
            return apiErrorEnvelope(
                ApiErrorCode.UNAUTHORIZED,
                "the Google credential was not accepted: ${clipMessage(failure.message)}",
            )
        } catch (failure: DataAccessException) {
            return storageFailure()
        } catch (failure: TransactionException) {
            return storageFailure()
        }
        return issuedSessionResponse(issued.principalId, issued.credential, issued.expiresAt)
    }

    /**
     * The caller's resolved session, or `null` for every refusal: the `Bearer`
     * scheme is required and an unknown or expired credential is
     * indistinguishable from an absent one, exactly as
     * [PrincipalDataController] pins for the other principal-scoped routes.
     */
    private fun bearerPrincipal(authorization: String?): SessionPrincipal? {
        val credential = authorization
            ?.takeIf { it.startsWith(BEARER_PREFIX) }
            ?.removePrefix(BEARER_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return credential?.let { sessions.resolve(it) }
    }

    /** The one issued-session body: 201, the credential's only appearance on the wire. */
    private fun issuedSessionResponse(principalId: UUID, credential: String, expiresAt: Instant): ResponseEntity<String> =
        ResponseEntity
            .status(201)
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(IssuedSessionWire(principalId, credential, expiresAt)))

    /** The storage verdict, worded as [ApiErrorHandler] words it for the card and history routes. */
    private fun storageFailure(): ResponseEntity<String> =
        apiErrorEnvelope(ApiErrorCode.STORAGE_FAILURE, "the storage layer failed; the request can be retried")

    /**
     * A concrete JSON media type — `application/json` or a structured
     * `application/<subtype>+json` — the check [CardController] and
     * [PrincipalDataController] make of their bodies; a missing or unparseable
     * Content-Type is as unsupported as a wrong one.
     */
    private fun isConcreteJson(contentType: String?): Boolean {
        val parsed = try {
            contentType?.let { MediaType.parseMediaType(it) }
        } catch (failure: InvalidMediaTypeException) {
            null
        }
        val subtype = parsed?.subtype?.lowercase()
        return parsed != null &&
            parsed.isConcrete &&
            parsed.type.equals("application", ignoreCase = true) &&
            (subtype == "json" || (subtype?.endsWith("+json") == true && !subtype.contains('*')))
    }

    private data class IssuedSessionWire(val principalId: UUID, val credential: String, val expiresAt: Instant)

    private data class CurrentSessionWire(val principalId: UUID, val expiresAt: Instant)

    /** The nonce route's body: the value, once, and how long it is spendable. */
    private data class IssuedNonceWire(val nonce: String, val expiresAt: Instant)

    /** The exchange route's request body: one ID token, nothing else. */
    private data class GoogleExchangeRequest(val idToken: String)

    companion object {
        private const val BEARER_PREFIX = "Bearer "

        /** The submitted ID token's length cap, in characters. */
        const val MAX_ID_TOKEN_CHARACTERS = 4096

        /** #399's optional header naming the signing-in installation's device token. */
        const val DEVICE_TOKEN_HEADER = "X-Device-Token"

        /** The `X-Device-Token` length cap, in characters. */
        const val MAX_DEVICE_TOKEN_CHARACTERS = 200
    }
}
