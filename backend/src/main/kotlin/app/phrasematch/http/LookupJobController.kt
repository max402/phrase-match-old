package app.phrasematch.http

import app.phrasematch.domain.ApiErrorCode
import app.phrasematch.domain.DomainJson
import app.phrasematch.domain.LookupKey
import app.phrasematch.domain.LookupRequest
import app.phrasematch.domain.PhraseNormalization
import app.phrasematch.domain.RequestValidator
import app.phrasematch.identity.AccountDeletion
import app.phrasematch.identity.LookupOwnerId
import app.phrasematch.identity.SessionService
import app.phrasematch.lookup.LookupJob
import app.phrasematch.lookup.LookupJobEvent
import app.phrasematch.lookup.LookupJobEventKind
import app.phrasematch.lookup.LookupJobStatus
import app.phrasematch.lookup.LookupJobStore
import app.phrasematch.lookup.SubmitJobResult
import app.phrasematch.storage.CardStore
import app.phrasematch.storage.LookupRateLimit
import app.phrasematch.storage.RateLimitDecision
import com.fasterxml.jackson.databind.JsonNode
import jakarta.servlet.http.HttpServletRequest
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpHeaders
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter

/**
 * The three durable lookup-job routes of
 * `docs/plan/mvp-lookup-job-contract.md` §3, §4 and §5: submit, status, and the
 * replayable event stream. They are the only routes that admit or report a job;
 * executing one belongs to #169's worker, so **nothing here claims, appends,
 * finalizes, or renews anything** — submit hands the ledger its admission
 * decision, status reads the row, and the event stream tails the log through
 * [LookupJobEventStream]. The old `POST /api/v1/lookups` stays exactly as it was
 * (#170 adds routes rather than replacing this one, which the client tickets
 * will do).
 *
 * **§4's one ordered ownership check, in code once.** Both read routes ask the
 * same two questions in the same order — is there a device token, and does it
 * match this job — and the answers are `401 job_unauthorized` and
 * `403 job_forbidden`, with no third answer: an id that is not a UUID, an id no
 * row carries, and another owner's row all arrive as the same `403`, so the
 * routes leak no existence and never use `404`. §6's `410 job_expired` is
 * #281's step 3 and is not here, which is why a purged job is simply a row that
 * is not there. Submit performs only step 1, because it has no job id yet.
 *
 * **The device token, and what it becomes.** Each installation generates its own
 * token and sends `Authorization: Bearer <deviceToken>` on all three routes; the
 * server issues nothing and stores no token, only the id it derives
 * ([DeviceTokenOwner], below). That header is read exactly as
 * [AdminAccessFilter] reads its credential — the `Bearer ` scheme required, the
 * value trimmed, an empty value indistinguishable from an absent header — but it
 * proves a different thing: [AdminAccessFilter] and [SessionService] ask *which
 * signed-in principal is this*, and this route asks *which installation's job is
 * this*. In shared mode the administrator boundary still stands ahead of these
 * routes for everything it guards, so a device token never becomes an
 * administrator grant and a stranger's session never becomes a job owner.
 *
 * **Everything refuses before the stream and before admission.** The Host and
 * Origin guard and the 32 KiB body cap run in [ApiRequestGuard], ahead of this
 * class. Here the order is §3's and §8's: the device token, the concrete-JSON
 * media type, the strict UTF-8 decode and §3's body validation, then the
 * `Idempotency-Key` — present, non-empty, and at most
 * [LookupJobStore.MAX_KEY_CODE_POINTS] code points. A submit that reaches the
 * ledger and comes back refused bound nothing: §3 keeps every refusal before
 * admission unbound, so the caller's next submit may spend the same key, and no
 * job, event, or history row exists behind `400`, `401`, `403`, `409`, `415`,
 * `429`, or `503 storage_failure`. The two `409`s are §8's named conflicts and
 * are the submit route's only answers that name a job, and only when the caller
 * owns it.
 *
 * **#309's anonymous rate limits sit inside that order, and only for
 * anonymous callers.** After the device token and #297's `X-Session-Credential`
 * — the two answers about *who the caller is* — a caller with no account behind
 * it is charged one unit of its token's and its address's submit allowance
 * before the media type, the body or the key are even read, because a submit is
 * counted when it is made and not when it succeeds. Once the body is valid, a
 * submit whose canonical lookup key holds no stored card is charged one unit of
 * the same two scopes' *generation* allowance, which is the work that costs a
 * provider call; a stored hit consumes nothing. Either limit answers §8's `429
 * rate_limited`, retryable, before admission, with no job and the key unused.
 * A signed-in account skips all of it (the owner's Q2 B on #309), and an
 * idempotent replay of a bound key is not charged a second slot either.
 *
 * **No `503 busy` at submit.** §3 lists a full queue among the pre-admission
 * refusals, but this ticket sets no job-queue capacity limit — the queue *is*
 * the set of `queued` rows — so the busy answer belongs to the event stream's
 * bounded pool ([LookupJobEventStream]) and not to admission.
 *
 * The media-type check is made here rather than with a `consumes` condition for
 * [LookupController]'s reason, copied rather than shared because this ticket
 * does not change that class: a `consumes` refusal answers with an empty body,
 * and §8's `unsupported_media_type` is an envelope.
 */
@RestController
@RequestMapping("/api/v1")
class LookupJobController(
    private val jobStore: LookupJobStore,
    private val eventStreams: LookupJobEventStream,
    private val sessions: SessionService,
    private val accounts: AccountDeletion,
    private val rateLimits: LookupRateLimit,
    private val cards: CardStore,
    private val clock: Clock,
) {

    /**
     * §3's submit-or-find. §3's own order: the device token first, so a caller
     * with no token never spends a body or a key; then the media type, the
     * decode and the body rules the current lookup route already owns; then the
     * `Idempotency-Key`. Only after all four does the ledger decide anything,
     * which is what makes every answer above it a refusal that created nothing.
     *
     * The answers are §3's status table: a new key gives `201` with §4's status
     * document and the `Location` of the job it created; a known key with an
     * equivalent request gives `200` with that job's *current* document, which is
     * why a replay after the job finished reports the finished job rather than
     * re-reporting the admission, and why it costs no second provider call and no
     * second history row; a known key with changed content gives §8's
     * `idempotency_conflict`; and an unused key whose canonical lookup key is
     * already held by a live job gives §3's `lookup_in_progress`, retryable, with
     * that job's id only for the caller who can follow it.
     *
     * #297's `X-Session-Credential` is checked right after the device token,
     * while both are still answers about *who the caller is*: a present header
     * that is not a current account session is `401 unauthorized` before any
     * body is read and before the ledger runs, so it creates no job and leaves
     * the key unused, and a valid one admits the job under the caller's account
     * principal ([accountOwner], below). An absent header admits the job under
     * the device-token owner alone.
     *
     * #309's rate limits are the two questions that follow, and they are asked
     * of an anonymous caller only — a signed-in account skips every one of them
     * (the owner's Q2 B) and keeps only #154's generation quota. The submit
     * budget is asked before anything that can answer `400`, because a submit
     * is counted when it is made and not when it succeeds; the generation
     * budget is asked after the body is valid, where the canonical lookup key
     * exists, and only for a phrase no stored card answers. Both answers are
     * `429 rate_limited` before admission, with no job and the key unused. See
     * [limitAnonymousSubmit] and [limitAnonymousGeneration].
     */
    @PostMapping("/lookup-jobs")
    fun submit(
        @RequestHeader(name = "Content-Type", required = false) contentType: String?,
        @RequestHeader(name = IDEMPOTENCY_KEY_HEADER, required = false) idempotencyKey: String?,
        @RequestHeader(name = SESSION_CREDENTIAL_HEADER, required = false) sessionCredential: String?,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val token = requireDeviceToken(request)
        val owner = DeviceTokenOwner.of(token)
        val accountPrincipal = accountOwner(sessionCredential)

        // #309: only an anonymous caller is ever charged, and a key this owner
        // has already spent is a replay or a conflict — the ledger, not this
        // route, decides which by comparing digests — so neither is charged a
        // second slot.
        val anonymous = accountPrincipal == null
        val chargesThisSubmit = anonymous && !keyIsSpent(owner, idempotencyKey)
        if (chargesThisSubmit) {
            limitAnonymousSubmit(token, request)
        }

        requireJsonContentType(contentType)
        val validated = validatedRequest(readBody(request))
        val key = requireIdempotencyKey(idempotencyKey)

        if (chargesThisSubmit) {
            limitAnonymousGeneration(token, request, validated.request)
        }

        return when (val decision = jobStore.submit(owner, key, validated.request, accountPrincipal)) {
            is SubmitJobResult.Created ->
                ResponseEntity
                    .created(URI.create("$JOB_ROUTE${decision.job.id}"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(statusDocument(decision.job))

            is SubmitJobResult.Replay -> jsonOk(statusDocument(decision.job))

            is SubmitJobResult.IdempotencyConflict ->
                apiErrorEnvelope(ApiErrorCode.IDEMPOTENCY_CONFLICT, CONFLICT_MESSAGE)

            is SubmitJobResult.LookupInProgress -> inProgress(decision)
        }
    }

    /**
     * §4's status document for [rawJobId]'s job, after §4's ordered check: no
     * token `401`, a token that does not own the job `403`, and the same `403`
     * for an id that is not a UUID or names no row. The document is the row plus
     * the payloads of the job's one terminal event, which the row does not carry
     * (§4: `terminalAt`, `result` and `error` come from the log, not the row).
     */
    @GetMapping("/lookup-jobs/{jobId}")
    fun status(
        @PathVariable(name = "jobId") rawJobId: String,
        request: HttpServletRequest,
    ): ResponseEntity<String> {
        val job = ownedJob(rawJobId, deviceOwner(request))
        return jsonOk(statusDocument(job))
    }

    /**
     * §5's replay-and-tail of [rawJobId]'s event log: §4's ordered check first,
     * because a stranger with a bad cursor is a stranger and gets `403`, not the
     * cursor's `400`; then the cursor, whose only legal spellings are absent
     * (the whole log) and decimal digits, refused as §8's `invalid_event_cursor`
     * **before any stream body exists** — a refusal this route makes as the plain
     * envelope, never as a half-open event stream.
     *
     * After that the answer is [LookupJobEventStream]'s: §5's frames, replay and
     * live tail alike, on that class's own bounded pool and its own timeout, and
     * §8's retryable `busy` if every tail is occupied. The `Last-Event-ID` a
     * client sends back is the `id:` of the last frame it saw, and the ledger's
     * cursor read is exclusive of it, so everything through the cursor is never
     * sent twice.
     */
    @GetMapping("/lookup-jobs/{jobId}/events")
    fun events(
        @PathVariable(name = "jobId") rawJobId: String,
        @RequestHeader(name = LAST_EVENT_ID_HEADER, required = false) lastEventId: String?,
        request: HttpServletRequest,
    ): ResponseEntity<ResponseBodyEmitter> {
        val job = ownedJob(rawJobId, deviceOwner(request))
        val cursor = eventCursor(lastEventId)
        return ResponseEntity.ok()
            .headers(streamHeaders())
            .body(eventStreams.open(job.id, cursor))
    }

    // --- §4's ownership and §3's headers -------------------------------------

    /**
     * §4's step 1 for this route: the caller's device token, or §8's
     * `job_unauthorized`.
     */
    private fun requireDeviceToken(request: HttpServletRequest): String =
        bearerCredential(request)
            ?: throw ApiException(ApiErrorCode.JOB_UNAUTHORIZED, DEVICE_TOKEN_MESSAGE)

    /** §4's step 1 for the two read routes: the id [token] derives to. */
    private fun deviceOwner(request: HttpServletRequest): LookupOwnerId =
        DeviceTokenOwner.of(requireDeviceToken(request))

    // --- #309's anonymous rate limits ----------------------------------------

    /**
     * #309's first question: may this anonymous installation make one more
     * submit right now? The check and the count are one transaction in
     * [LookupRateLimit], so an admitted submit is counted before the next one
     * can be judged, and a `Limited` answer writes nothing.
     *
     * It is asked before the media type, the body and the `Idempotency-Key`
     * rules, because a submit is counted when it is made and not when it
     * succeeds: an anonymous caller that then answers `400` or `409` has still
     * spent its slot, and one that answers `401` has not been asked yet. The
     * address is [HttpServletRequest.getRemoteAddr] — the servlet container's
     * own answer — and never `X-Forwarded-For`, which a caller writes itself.
     */
    private fun limitAnonymousSubmit(token: String, request: HttpServletRequest) {
        if (rateLimits.checkSubmit(tokenDigest(token), remoteAddrOf(request), clock.instant()) == RateLimitDecision.Limited) {
            throw rateLimited()
        }
    }

    /**
     * #309's second question: may this anonymous installation buy one more
     * *generation* today? A generation is a submit whose canonical lookup key
     * holds no stored card — the lookups that reach a provider and cost money —
     * so the card store answers the question first and a stored hit consumes
     * nothing. The canonical key is derived exactly the way the job ledger
     * derives it, so the phrase this route judges is the phrase the job runs.
     *
     * A limited generation answers the same `429` before admission, and the
     * submit counters [limitAnonymousSubmit] already charged stay charged: the
     * request was made whether or not the work behind it is allowed.
     */
    private fun limitAnonymousGeneration(token: String, request: HttpServletRequest, lookup: LookupRequest) {
        val key = LookupKey.of(lookup.sourceLanguage, lookup.phrase)
        if (cards.findCard(key) != null) {
            return
        }
        if (rateLimits.checkGeneration(tokenDigest(token), remoteAddrOf(request), clock.instant()) == RateLimitDecision.Limited) {
            throw rateLimited()
        }
    }

    /** §8's `429 rate_limited`, a refusal before admission like every one of them. */
    private fun rateLimited(): ApiException =
        ApiException(ApiErrorCode.RATE_LIMITED, RATE_LIMITED_MESSAGE)

    /** Whether [owner] has already spent [rawKey] on this route — a spent key is a replay or a conflict. */
    private fun keyIsSpent(owner: LookupOwnerId, rawKey: String?): Boolean {
        val key = rawKey?.takeIf { it.isNotEmpty() } ?: return false
        return jobStore.findBoundJob(owner, key) != null
    }

    /**
     * The subject the rate-limit ledger counts this token under: the SHA-256 of
     * its UTF-8 bytes, the same digest [DeviceTokenOwner] derives the owner id
     * from. The token itself goes no further than here.
     */
    private fun tokenDigest(token: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))

    /** The client address the container reports for this request, never a header. */
    private fun remoteAddrOf(request: HttpServletRequest): String = request.remoteAddr.orEmpty()

    /**
     * #297: the account behind an `X-Session-Credential` header, or `null` when
     * the header is absent — the anonymous submit, whose job is owned by the
     * device-token digest alone.
     *
     * A present header must name a **current account session**: the credential
     * resolves through [SessionService.resolve] like every session route reads
     * one, and the resolved principal must be an account — a principal
     * `google_accounts` carries, the read-only check [AccountDeletion]
     * already answers for the account routes. An unknown credential, an expired
     * one, and one that resolves to an anonymous installation are one answer,
     * `401 unauthorized`, the session surface's own convention: the job submit
     * creates nothing and binds no key, so the caller's key is still spendable.
     * The credential itself is used to resolve the principal and is then dropped,
     * exactly as the device token is: the job row carries only the principal id
     * derived from it.
     */
    private fun accountOwner(rawCredential: String?): UUID? {
        val credential = rawCredential?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val principal = sessions.resolve(credential)
            ?: throw ApiException(ApiErrorCode.UNAUTHORIZED, SESSION_CREDENTIAL_MESSAGE)
        if (!accounts.isAccount(principal)) {
            // The credential resolved, but its principal is an anonymous
            // installation, not an account: the same refusal as an unknown or
            // expired one, before any body is read and before admission.
            throw ApiException(ApiErrorCode.UNAUTHORIZED, SESSION_CREDENTIAL_MESSAGE)
        }
        return principal.principalId
    }

    /**
     * §4's steps 2 through 4 with step 3 left to #281: the id the path names, as
     * the job row holds it, for a caller whose device token owns it.
     *
     * Three different inputs are one answer here, on purpose: an id that is not
     * a UUID string, an id no row carries, and a row under another device token.
     * A `404` would tell a caller which of them it had, and §4's whole point is
     * that a mistyped id and a stranger's token look exactly alike. A UUID the
     * ledger cannot answer for at all — storage down — stays the storage failure
     * the ledger reported rather than becoming a `403`, so a database outage
     * never looks like a permission answer.
     */
    private fun ownedJob(rawJobId: String, owner: LookupOwnerId): LookupJob {
        val jobId = parseJobId(rawJobId)
        val job = jobId?.let { jobStore.findJob(it) }
        if (job == null || job.owner != owner) {
            throw ApiException(ApiErrorCode.JOB_FORBIDDEN, JOB_FORBIDDEN_MESSAGE)
        }
        return job
    }

    /** The path value as a job id, or `null` for a spelling that is not one. */
    private fun parseJobId(rawJobId: String): UUID? =
        try {
            UUID.fromString(rawJobId)
        } catch (@Suppress("SwallowedException") notAJobId: IllegalArgumentException) {
            null
        }

    /**
     * §3's `Idempotency-Key` rule: the header must be present and non-empty, and
     * at most [LookupJobStore.MAX_KEY_CODE_POINTS] code points — measured in code
     * points, as every other length in this contract is, so a key built from
     * supplementary characters is not refused for the wrong reason. A missing
     * header is §8's `missing_idempotency_key`; an over-long one is the plain
     * `invalid_request`, since the contract gives the length a code of its own
     * only for absence. The key itself is compared byte-exactly by the ledger and
     * scoped to the caller, so nothing here trims or rewrites it.
     */
    private fun requireIdempotencyKey(rawKey: String?): String {
        if (rawKey.isNullOrEmpty()) {
            throw ApiException(ApiErrorCode.MISSING_IDEMPOTENCY_KEY, MISSING_KEY_MESSAGE)
        }
        val length = PhraseNormalization.codePointLength(rawKey)
        if (length > LookupJobStore.MAX_KEY_CODE_POINTS) {
            throw ApiException(
                ApiErrorCode.INVALID_REQUEST,
                "the Idempotency-Key must be 1-${LookupJobStore.MAX_KEY_CODE_POINTS} characters, got $length",
            )
        }
        return rawKey
    }

    /**
     * §5's cursor: absent means the whole log from 0, and the only accepted
     * spelling is decimal digits that fit a `Long` — the type the ledger's cursor
     * read takes. Anything else, including a sign, spacing, a name copied from
     * another job's frame, or a number too wide for a `Long`, is §8's
     * `invalid_event_cursor`, and the caller's own contract remedy is to start
     * over with no cursor.
     */
    private fun eventCursor(rawLastEventId: String?): Long {
        if (rawLastEventId == null) {
            return 0L
        }
        if (!rawLastEventId.matches(DECIMAL_CURSOR)) {
            throw ApiException(ApiErrorCode.INVALID_EVENT_CURSOR, CURSOR_MESSAGE)
        }
        return rawLastEventId.toLongOrNull()
            ?: throw ApiException(ApiErrorCode.INVALID_EVENT_CURSOR, CURSOR_MESSAGE)
    }

    // --- §3's and §4's bodies -------------------------------------------------

    /**
     * §3's `lookup_in_progress` for one refused submit, with §3's asymmetry: the
     * active job's id rides along only when the ledger found the caller's own row
     * and can name it. Naming another device token's job would leak a job this
     * caller cannot read — §4's ordered check answers its token `403` on the very
     * id the refusal gave it — so the body is the plain envelope in that case and
     * the caller waits and resubmits with a new key, which the stored card then
     * answers as a stored hit.
     */
    private fun inProgress(decision: SubmitJobResult.LookupInProgress): ResponseEntity<String> {
        val jobId = decision.jobId
        if (jobId == null) {
            return apiErrorEnvelope(ApiErrorCode.LOOKUP_IN_PROGRESS, IN_PROGRESS_MESSAGE)
        }
        return ResponseEntity
            .status(ApiErrorCode.LOOKUP_IN_PROGRESS.status)
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                wireBody(
                    ApiErrorWithJobId(
                        ApiErrorCode.LOOKUP_IN_PROGRESS,
                        IN_PROGRESS_MESSAGE,
                        ApiErrorCode.LOOKUP_IN_PROGRESS.retryable,
                        jobId.toString(),
                    ),
                ),
            )
    }

    /**
     * §4's status document for [job]: the row's own fields, plus the three that
     * come from the job's one terminal event and live nowhere on the row. They
     * are filled only once the row is terminal — `completed` and `failed` are the
     * terminal statuses, and a `queued` or `running` job has no terminal event to
     * read — and every member is always present, so a non-terminal job and a
     * completed one differ in values and never in shape. `result` holds the
     * `complete` payload and `error` the `lookup_error` payload as stored text
     * turned back into a tree, which is how §4's `result` stays equal to the
     * terminal frame's data instead of an approximation of it.
     */
    private fun statusDocument(job: LookupJob): String {
        val terminal = if (job.status == LookupJobStatus.COMPLETED || job.status == LookupJobStatus.FAILED) {
            terminalEvent(job.id)
        } else {
            null
        }
        return wireBody(
            JobStatusDocument(
                jobId = job.id.toString(),
                status = job.status.wireValue,
                attempt = job.attempt,
                createdAt = job.createdAt,
                updatedAt = job.updatedAt,
                terminalAt = terminal?.recordedAt,
                result = terminal?.payloadIf(LookupJobEventKind.COMPLETE),
                error = terminal?.payloadIf(LookupJobEventKind.LOOKUP_ERROR),
            ),
        )
    }

    /** The job log's one terminal event, or `null` for a job that has not reached one. */
    private fun terminalEvent(jobId: UUID) =
        jobStore.readEvents(jobId, 0L).firstOrNull { event -> event.kind.terminal }

    /** The event's stored payload as a tree, when the event is [kind]; `null` otherwise. */
    private fun LookupJobEvent.payloadIf(kind: LookupJobEventKind): JsonNode? =
        if (this.kind == kind) DomainJson.readDocument(payload) else null

    private fun jsonOk(body: String): ResponseEntity<String> =
        ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body)

    /** §5's headers for an admitted stream, applied by MVC as it starts the async exchange. */
    private fun streamHeaders(): HttpHeaders =
        HttpHeaders().apply {
            contentType = EVENT_STREAM_MEDIA_TYPE
            set(HttpHeaders.CACHE_CONTROL, "no-cache")
        }

    /**
     * §8's `unsupported_media_type` check, made here for the reason
     * [LookupController] documents for the lookup route — a `consumes` refusal
     * carries no body, and §8's body-type code is an envelope. Same concrete-JSON
     * rule: a foreign type, a missing type, or a wildcard that merely might be
     * JSON is refused.
     */
    private fun requireJsonContentType(contentType: String?) {
        val parsed = try {
            contentType?.let { MediaType.parseMediaType(it) }
        } catch (@Suppress("SwallowedException") unparseable: InvalidMediaTypeException) {
            null
        }
        val subtype = parsed?.subtype?.lowercase()
        val concreteJson =
            parsed != null &&
            parsed.isConcrete &&
            parsed.type.equals("application", ignoreCase = true) &&
            (subtype == "json" || (subtype?.endsWith("+json") == true && !subtype.contains('*')))
        if (!concreteJson) {
            throw ApiException(
                ApiErrorCode.UNSUPPORTED_MEDIA_TYPE,
                "this endpoint accepts application/json request bodies, got: ${clipMessage(contentType)}",
            )
        }
    }

    /**
     * The request body as text, decoded strictly as UTF-8, exactly as
     * [LookupController] reads its lookup body: a malformed sequence is refused
     * rather than replaced, and the read is bounded by [ApiRequestGuard]'s 32 KiB
     * cap, which capped and buffered the bytes on the way in.
     */
    private fun readBody(request: HttpServletRequest): String =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(request.inputStream.readAllBytes()))
                .toString()
        } catch (failure: CharacterCodingException) {
            throw ApiException(ApiErrorCode.INVALID_REQUEST, "the request body is not valid UTF-8 text")
        }

    /**
     * The body as a validated lookup: [DomainJson]'s strict wire rules, then
     * [RequestValidator], which owns the phrase rules and the fixed `de, en`
     * target pair. These are the §3 rules the job submit shares with the current
     * lookup route, and §3's §8 codes for them are the same codes, so the same
     * validator decides both routes rather than a copy of its rules.
     *
     * A body of `null` is refused here for [LookupController]'s reason: Jackson
     * reads the `null` token as a null [LookupRequest] without reporting a
     * failure, and a refusal raised after this point would answer a malformed
     * body with a 500.
     */
    private fun validatedRequest(body: String): RequestValidator.Result.Valid {
        val request: LookupRequest? =
            try {
                DomainJson.mapper.readValue(body, LookupRequest::class.java)
            } catch (failure: Exception) {
                throw ApiException(
                    ApiErrorCode.INVALID_REQUEST,
                    "the request body is not one valid lookup request: ${clipMessage(failure.message)}",
                )
            }
        if (request == null) {
            throw ApiException(ApiErrorCode.INVALID_REQUEST, "the request body must be a lookup request object")
        }
        return when (val result = RequestValidator.validate(request)) {
            is RequestValidator.Result.Valid -> result
            is RequestValidator.Result.Invalid ->
                throw ApiException(
                    ApiErrorCode.INVALID_REQUEST,
                    "the lookup request does not satisfy the contract: ${result.violations.joinToString("; ")}",
                )
        }
    }

    private companion object {
        /** §3's required header naming the caller's idempotency key. */
        const val IDEMPOTENCY_KEY_HEADER: String = "Idempotency-Key"

        /** §5's replay cursor header, whose value is a frame's `id:`. */
        const val LAST_EVENT_ID_HEADER: String = "Last-Event-ID"

        /** #297's optional header naming the caller's account session credential. */
        const val SESSION_CREDENTIAL_HEADER: String = "X-Session-Credential"

        /** The route a submit's `Location` names, and the tree both reads hang under. */
        const val JOB_ROUTE: String = "/api/v1/lookup-jobs/"

        /** §5's cursor shape: decimal digits only, and nothing else. */
        val DECIMAL_CURSOR: Regex = Regex("^[0-9]+$")

        /** The media type §5's stream answers with, UTF-8 stated as the contract states it. */
        val EVENT_STREAM_MEDIA_TYPE: MediaType = LookupJobEventStream.SSE_MEDIA_TYPE

        /** §8's fixed, user-safe messages, worded as §3, §4 and §8 word them. */
        const val DEVICE_TOKEN_MESSAGE: String = "Provide the caller's device token."

        /** #297's fixed refusal for an `X-Session-Credential` that is not a current account session. */
        const val SESSION_CREDENTIAL_MESSAGE: String =
            "The X-Session-Credential header must name a current account session credential."
        const val MISSING_KEY_MESSAGE: String = "Idempotency-Key header is required."

        /** #309's fixed refusal for a submit or a generation over an anonymous allowance. */
        const val RATE_LIMITED_MESSAGE: String = "Too many lookups. Try again later."
        const val JOB_FORBIDDEN_MESSAGE: String = "This caller does not own the job."
        const val CONFLICT_MESSAGE: String = "This Idempotency-Key was already used for a different lookup request."
        const val IN_PROGRESS_MESSAGE: String = "A lookup job for this phrase is already running."
        const val CURSOR_MESSAGE: String = "Last-Event-ID must be a decimal event number."
    }
}

/**
 * The device token as the job ledger needs it: an id that says nothing about the
 * token it came from, so a copied database row cannot be presented as the token
 * and a leaked row cannot be replayed as its owner (§4).
 *
 * The id is the first sixteen bytes of SHA-256 over the token's UTF-8 bytes,
 * stamped as a version 8 UUID — byte 6 to `(b and 0x0F) or 0x80` and byte 8 to
 * `(b and 0x3F) or 0x80`, which sets the version nibble to 8 and the variant to
 * the RFC 4122 one. The stamp is what the durable job owners need and a plain
 * digest would not give: session and account principals are random version 4
 * UUIDs, and the job owner shares the `lookup_history.principal_id` column with
 * them, so the version nibble is what lets `GET /api/v1/history` show this
 * installation's own lookups — job and legacy alike — while a signed-in
 * principal's rows stay hidden behind the administrator boundary (see
 * [app.phrasematch.storage.JdbcCardLibrary]). Version 8 is also the UUID version
 * ISO 4122 reserves for a name-based digest, which is exactly what this is, and
 * no migration is needed because the column was already a UUID.
 *
 * The derivation is deterministic, so the same token always names the same
 * owner and a lost token loses exactly its own jobs (§4), and it is cheap, so no
 * route needs to store a digest column of its own: the id is recomputed per
 * request from a header the caller already sends. The token itself never leaves
 * here — not into the ledger, not into a log line, not into a response.
 */
internal object DeviceTokenOwner {

    /** The owner id [token] derives to: SHA-256 of its UTF-8 bytes, first sixteen, as a version 8 UUID. */
    fun of(token: String): LookupOwnerId {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        val bytes = digest.copyOfRange(0, OWNER_BYTES)
        bytes[VERSION_BYTE] = ((bytes[VERSION_BYTE].toInt() and VERSION_NIBBLE_MASK) or VERSION_EIGHT).toByte()
        bytes[VARIANT_BYTE] = ((bytes[VARIANT_BYTE].toInt() and VARIANT_BITS_MASK) or RFC_4122_VARIANT).toByte()
        // A UUID's two halves are read most-significant-bits-first and the
        // digest's bytes are its most significant prefix, so big-endian is the
        // order that makes byte 0 the id's leading byte.
        val asBigEndian = ByteBuffer.wrap(bytes)
        return LookupOwnerId(UUID(asBigEndian.long, asBigEndian.long))
    }

    // The bytes a UUID is made from.
    private const val OWNER_BYTES: Int = 16

    // The byte carrying the version nibble, and the nibble mask and value that set it to 8.
    private const val VERSION_BYTE: Int = 6
    private const val VERSION_NIBBLE_MASK: Int = 0x0F
    private const val VERSION_EIGHT: Int = 0x80

    // The byte carrying the variant bits, and the mask and value that set them to the RFC 4122 ones.
    private const val VARIANT_BYTE: Int = 8
    private const val VARIANT_BITS_MASK: Int = 0x3F
    private const val RFC_4122_VARIANT: Int = 0x80
}

/**
 * §4's status document: the job row's own fields plus §4's three
 * terminal-event-derived members, always all eight in this order. `status` and
 * the timestamps are the row's values, written in the contract's spellings —
 * [LookupJobStatus.wireValue] for the state and [DomainJson]'s canonical UTC for
 * the instants — while `terminalAt`, `result` and `error` are `null` until the
 * job reaches its terminal event, which is the row's own status decision rather
 * than the log's, so a job whose log closed early is reported as the row says.
 *
 * `jobId` is the UUID as its dashed string, never a JSON number, and `result`
 * and `error` carry the stored payload trees so a terminal job's `result` is the
 * `complete` frame's data rather than a re-rendering of it.
 */
private data class JobStatusDocument(
    val jobId: String,
    val status: String,
    val attempt: Int,
    val createdAt: Instant,
    val updatedAt: Instant,
    val terminalAt: Instant?,
    val result: JsonNode?,
    val error: JsonNode?,
)

/**
 * §8's `lookup_in_progress` body with the one extra member §3 gives that code:
 * the active job's id, present only when the caller owns that job. Everything
 * else about the envelope is §8's, including `retryable` coming from the code
 * itself.
 */
private data class ApiErrorWithJobId(
    val code: ApiErrorCode,
    val message: String,
    val retryable: Boolean,
    val jobId: String,
)

/**
 * The device token in the `Authorization` header, read exactly as
 * [AdminAccessFilter.bearerCredential] reads a session credential: the `Bearer `
 * scheme required, the value trimmed, and an absent header, a bare credential,
 * another scheme, or an empty value all one answer — `null`, which this route
 * answers §8's `job_unauthorized` with. Written here rather than shared, because
 * [AdminAccessFilter]'s is its own private rule and #170 changes neither class.
 */
private fun bearerCredential(request: HttpServletRequest): String? =
    request.getHeader("Authorization")
        ?.takeIf { it.startsWith(BEARER_PREFIX) }
        ?.removePrefix(BEARER_PREFIX)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

private const val BEARER_PREFIX = "Bearer "
