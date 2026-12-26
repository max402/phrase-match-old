package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.identity.PrincipalDataStore
import app.phrasematch.identity.SessionPrincipal
import app.phrasematch.identity.SessionService
import app.phrasematch.identity.UserPreferences
import app.phrasematch.storage.CardLibrary
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * GH-156's principal-scoped MVP data routes — `GET /api/v1/history` and
 * `GET /api/v1/preferences` / `PUT /api/v1/preferences`. The preferences
 * routes moved to `/api/v1` in #288, and GH-289 moved the history route off
 * `/api/v2` and deleted the unscoped `HistoryController` read: after that
 * ticket there is one history read route, `GET /api/v1/history`, and it
 * answers account sessions only.
 *
 * The principal is bound from the session on every request: the same
 * `Authorization: Bearer <credential>` convention as
 * [IdentityController.currentSession], resolved through
 * [SessionService.resolve], and an absent header, a wrong scheme, an unknown
 * credential, and an expired session all answer the same 401 `unauthorized`
 * envelope. No route takes an owner parameter — a client cannot read or
 * write a row that does not belong to the principal its credential resolves
 * to.
 *
 * `GET /api/v1/history` serves the caller's own rows only — rows whose
 * `principal_id` is the caller's account, so an anonymous installation never
 * sees another's lookups, and a digest-owned anonymous row that has not been
 * attached to the account yet is absent too (attaching is a later ticket).
 * The credential must resolve to an **account**: a principal the
 * `google_accounts` table carries, the read-only check
 * [PrincipalDataStore.isAccount] answers. A credential that resolves to an
 * anonymous installation — and every refusal of an unresolvable one — is the
 * same 401 `unauthorized` envelope, before any row is read. The route keeps
 * the v1 history contract's parsing and its decimal cursor representation:
 * default limit 20, range 1–100, an exclusive decimal `before`, and
 * `nextBefore` on the wire. `GET/PUT /api/v1/preferences` read and write the
 * typed [UserPreferences] value: a GET for a principal that never saved
 * answers the approved defaults, and a PUT stores the whole document (both
 * fields are required on the wire) and answers with the stored result.
 *
 * Failures are answered as envelopes returned from the handlers, the
 * [IdentityController] convention for the principal-scoped routes: wrong-typed
 * `limit` or `before`, a non-JSON media type on the PUT, and an unreadable
 * or invalid preferences body are all `400 invalid_request`; the request
 * guard's origin and body-cap refusals stay upstream of this controller.
 */
@RestController
@RequestMapping("/api")
class PrincipalDataController(
    private val sessions: SessionService,
    private val data: PrincipalDataStore,
) {

    /**
     * The caller's own history page, for a signed-in account only: the
     * account check ([PrincipalDataStore.isAccount]) runs before any row is
     * read, and the owner filtering, cursor and limit follow it.
     */
    @GetMapping("/v1/history")
    fun getHistory(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestParam(name = "limit", required = false) limit: String?,
        @RequestParam(name = "before", required = false) before: String?,
    ): ResponseEntity<String> {
        val principal = principalOf(authorization) ?: return unauthorized()
        if (!data.isAccount(LookupOwnerId(principal.principalId))) return unauthorized()
        val limitValue = try {
            parseLimit(limit)
        } catch (failure: ApiException) {
            return apiErrorEnvelope(failure.code, failure.message)
        }
        val beforeValue = try {
            before?.let { parseCursor(it) }
        } catch (failure: ApiException) {
            return apiErrorEnvelope(failure.code, failure.message)
        }
        val page = data.pageHistory(LookupOwnerId(principal.principalId), limitValue, beforeValue)
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(page))
    }

    /** The caller's stored preferences, or the approved defaults. */
    @GetMapping("/v1/preferences")
    fun getPreferences(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
    ): ResponseEntity<String> {
        val principal = principalOf(authorization) ?: return unauthorized()
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(data.getPreferences(principal)))
    }

    /**
     * Stores the whole [UserPreferences] document as the caller's own and
     * answers with the stored result. The body is one JSON document with
     * both approved fields — [DomainJson]'s strict rules refuse unknown,
     * missing, or wrong-typed properties — and the write touches only this
     * principal's row.
     */
    @PutMapping("/v1/preferences")
    fun putPreferences(
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestBody(required = false) body: String?,
    ): ResponseEntity<String> {
        val principal = principalOf(authorization) ?: return unauthorized()
        if (!isConcreteJson(contentType)) {
            return apiErrorEnvelope(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
        val preferences = try {
            DomainJson.mapper.readValue(body, UserPreferences::class.java)
        } catch (failure: Exception) {
            return apiErrorEnvelope(
                ApiErrorCode.INVALID_REQUEST,
                "the request body is not one valid UserPreferences document: ${clipMessage(failure.message)}",
            )
        }
        return ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_JSON)
            .body(wireBody(data.updatePreferences(principal, preferences)))
    }

    /**
     * The principal behind a presented credential, or `null` for every
     * refusal — the same single 401 convention [IdentityController] pins:
     * the `Bearer` scheme is required and an unknown or expired credential
     * is indistinguishable from an absent one.
     */
    private fun principalOf(authorization: String?): SessionPrincipal? {
        val credential = authorization
            ?.takeIf { it.startsWith(BEARER_PREFIX) }
            ?.removePrefix(BEARER_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return credential?.let { sessions.resolve(it) }
    }

    private fun unauthorized() = apiErrorEnvelope(
        ApiErrorCode.UNAUTHORIZED,
        "this route needs a signed-in account session credential in the Authorization: Bearer header",
    )

    /** The v1 history contract's limit rule, unchanged from the route it moved with. */
    private fun parseLimit(limit: String?): Int {
        if (limit == null) return CardLibrary.DEFAULT_HISTORY_LIMIT
        val value = DECIMAL.matchEntire(limit)?.groupValues?.get(1)?.toIntOrNull()
            ?: throw invalid("limit must be a whole number from ${CardLibrary.MIN_HISTORY_LIMIT} to ${CardLibrary.MAX_HISTORY_LIMIT}, got: ${clipMessage(limit)}")
        if (value !in CardLibrary.MIN_HISTORY_LIMIT..CardLibrary.MAX_HISTORY_LIMIT) {
            throw invalid("limit must be a whole number from ${CardLibrary.MIN_HISTORY_LIMIT} to ${CardLibrary.MAX_HISTORY_LIMIT}, got: ${clipMessage(limit)}")
        }
        return value
    }

    /** The exclusive cursor: one decimal history id, exactly as the wire spells it. */
    private fun parseCursor(before: String): Long =
        DECIMAL.matchEntire(before)?.groupValues?.get(1)?.toLongOrNull()
            ?: throw invalid("before must be a decimal history id, got: ${clipMessage(before)}")

    private fun invalid(message: String) = ApiException(ApiErrorCode.INVALID_REQUEST, message)

    /**
     * A concrete JSON media type — `application/json` or a structured
     * `application/<subtype>+json` — the same check [CardController] makes
     * of its PUT body; a missing or unparseable Content-Type is as
     * unsupported as a wrong one.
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

    private companion object {
        private const val BEARER_PREFIX = "Bearer "
        val DECIMAL = Regex("([0-9]+)")
    }
}
