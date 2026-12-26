package app.phrasematch.domain

import com.fasterxml.jackson.annotation.JsonProperty

/**
 * The before-the-stream error envelope (§4): every non-SSE failure — a bad
 * request body, a disallowed origin, an absent session credential, a missing
 * administrator grant, a missing card, a stale or absent edit precondition, an
 * oversized or wrong-type body, overload, or a storage failure — answers with
 * exactly this JSON shape and one of these codes.
 * The code carries its own HTTP [status] and default [retryable] behavior,
 * so no route can accidentally promise a retry the contract forbids.
 * "Never include SQL, stack traces, or provider responses in user-facing
 * messages" is the composing task's job; this type only fixes the shape.
 */
data class ApiError(val code: ApiErrorCode, val message: String, val retryable: Boolean) {
    init {
        require(retryable == code.retryable) {
            "code ${code.wireValue} is ${if (code.retryable) "retryable" else "not retryable"}, so retryable=$retryable contradicts it"
        }
        require(message.isNotBlank()) { "message must not be blank" }
        val length = PhraseNormalization.codePointLength(message)
        require(length in 1..MAX_MESSAGE_CODE_POINTS) {
            "message must be 1-$MAX_MESSAGE_CODE_POINTS characters, got $length"
        }
    }

    companion object {
        private const val MAX_MESSAGE_CODE_POINTS = 500
    }
}

/** Envelope codes with their HTTP status and retry behavior from §4's table. */
enum class ApiErrorCode(val wireValue: String, val status: Int, val retryable: Boolean) {
    @JsonProperty("invalid_request")
    INVALID_REQUEST("invalid_request", 400, false),

    // #170: `POST /api/v1/lookup-jobs` without the `Idempotency-Key` header —
    // §3's admission rule, refused before admission so nothing is created and
    // the key stays unused. §8's table, outside §4's older v1 table because no
    // v1 route had an idempotency rule to refuse.
    @JsonProperty("missing_idempotency_key")
    MISSING_IDEMPOTENCY_KEY("missing_idempotency_key", 400, false),

    // #170: a `Last-Event-ID` that is not a decimal event number on the job
    // event route (§5). Refused before the stream opens, so the answer is this
    // envelope rather than a frame, and the client starts over with no cursor.
    @JsonProperty("invalid_event_cursor")
    INVALID_EVENT_CURSOR("invalid_event_cursor", 400, false),

    // GH-155: the v2 anonymous-session routes answer an absent, unknown, or
    // expired credential with this code — the envelope's 401, which the v1
    // §4 table never needed because v1 has no authenticated route.
    @JsonProperty("unauthorized")
    UNAUTHORIZED("unauthorized", 401, false),

    // #170: the durable job routes' missing device token — §4's first ordered
    // check, which submit performs alone because it has no job id yet. A
    // session credential is not this code's subject: `unauthorized` above and
    // `admin_required` below answer that question, and a device token is a
    // different caller that proves nothing about a session.
    @JsonProperty("job_unauthorized")
    JOB_UNAUTHORIZED("job_unauthorized", 401, false),

    @JsonProperty("forbidden_origin")
    FORBIDDEN_ORIGIN("forbidden_origin", 403, false),

    // GH-163: the administrator authorization refusal — a caller whose session
    // resolved and whose principal holds no current administrator grant. §4's
    // table had no 403 for a credential at all: `forbidden_origin` answers the
    // network boundary's Host and Origin rule, which is a different permission
    // question from this one and stays separate from it. Like GH-155's
    // `unauthorized`, this code belongs to the authenticated surface and is
    // therefore not in §4's v1 table as the shared contract's `envelopeError`
    // schema lists it — PoC mode answers its v1 routes with §4's codes alone.
    @JsonProperty("admin_required")
    ADMIN_REQUIRED("admin_required", 403, false),

    // GH-160: the community contribution refusal — a signed-in account whose
    // `google_accounts` row exists but whose terms acceptance does not. Likes,
    // unlikes, and comments all require the accepted development terms, and §4's
    // table had no code for a credential that is valid but not yet contributed
    // to; like `admin_required` above, this code belongs to the authenticated
    // surface.
    @JsonProperty("terms_required")
    TERMS_REQUIRED("terms_required", 403, false),

    // #170: the job ownership refusal — a device token that does not match the
    // job the path names, which §4 makes indistinguishable from a mistyped id,
    // any token against an unknown id, and a token against a purged tombstone.
    // It is the only answer those cases get, so the job routes leak no existence
    // and never use `not_found`.
    @JsonProperty("job_forbidden")
    JOB_FORBIDDEN("job_forbidden", 403, false),

    @JsonProperty("not_found")
    NOT_FOUND("not_found", 404, false),

    // GH-290: signing in to an account whose deletion is confirmed and still
    // inside its 30-day recovery window — the restore offer. The exchange
    // route answers this 409 and writes nothing; the client confirms by
    // posting the same request to the restore route. Like `admin_required`,
    // this code belongs to the authenticated surface and is not in §4's v1
    // table.
    @JsonProperty("account_deletion_pending")
    ACCOUNT_DELETION_PENDING("account_deletion_pending", 409, false),

    // #170: the key-reuse conflict of §3 and §8 — a key this device token
    // already spent on a different canonical request. Nothing is stored, the
    // key stays bound to the job it was bound to, and the caller's fix is a
    // new key, so it is not retryable on the same submission.
    @JsonProperty("idempotency_conflict")
    IDEMPOTENCY_CONFLICT("idempotency_conflict", 409, false),

    // #170: §3's other submit 409 — the canonical lookup key already names a
    // `queued` or `running` job, so admitting a second live job would pay the
    // provider twice for one phrase. Retryable: the refusal bound nothing, and
    // the stored card answers the resubmit once the active job is terminal. Its
    // body gains `jobId` only when the active job belongs to the caller.
    @JsonProperty("lookup_in_progress")
    LOOKUP_IN_PROGRESS("lookup_in_progress", 409, true),

    // GH-161: the stale-proposal conflict — the base revision a change
    // proposal names is not the sense's current revision, so nothing is
    // stored and the writer may resubmit against the revision the sense
    // actually holds. Like `account_deletion_pending`, this 409 belongs to
    // the authenticated surface and is not in §4's v1 table as the shared
    // contract's `envelopeError` schema lists it.
    @JsonProperty("stale_base")
    STALE_BASE("stale_base", 409, false),

    // GH-164: the repeated-decision conflict — the change proposal already
    // carries a verdict, so a decision on it is a conflict that writes
    // nothing and leaves the recorded verdict and its single audit entry
    // untouched. Like `stale_base`, this 409 belongs to the authenticated
    // surface and is not in §4's v1 table as the shared contract's
    // `envelopeError` schema lists it.
    @JsonProperty("proposal_already_decided")
    PROPOSAL_ALREADY_DECIDED("proposal_already_decided", 409, false),

    // GH-165: the repeated-decision conflict on a report — the report
    // already carries a verdict, so a decision on it is a conflict that
    // writes nothing and leaves the recorded verdict and its single audit
    // entry untouched, the way `proposal_already_decided` does for a
    // proposal. Like that code, this 409 belongs to the authenticated
    // surface and is not in §4's v1 table as the shared contract's
    // `envelopeError` schema lists it.
    @JsonProperty("report_already_decided")
    REPORT_ALREADY_DECIDED("report_already_decided", 409, false),

    // GH-165: the removed-sense conflict — a proposal's sense already
    // carries a tombstone, so an approval would publish to content every
    // read path hides: the conflict writes nothing and the proposal remains
    // pending, while a rejection stays available. Like `stale_base` above,
    // this 409 belongs to the authenticated surface and is not in §4's v1
    // table as the shared contract's `envelopeError` schema lists it.
    @JsonProperty("sense_removed")
    SENSE_REMOVED("sense_removed", 409, false),

    @JsonProperty("stale_revision")
    STALE_REVISION("stale_revision", 412, false),

    @JsonProperty("payload_too_large")
    PAYLOAD_TOO_LARGE("payload_too_large", 413, false),

    @JsonProperty("unsupported_media_type")
    UNSUPPORTED_MEDIA_TYPE("unsupported_media_type", 415, false),

    @JsonProperty("precondition_required")
    PRECONDITION_REQUIRED("precondition_required", 428, false),

    // #309: the anonymous rate-limit refusal — a device token or a client
    // address over its submit or generation allowance. Retryable, because the
    // refusal is a window and not a verdict about the request: it created no
    // job and left the Idempotency-Key unused, so the same submit may be
    // repeated once the window moves. Like the other job-route codes it is a
    // refusal before admission, so §8's table names it and the shared v1
    // `envelopeError` schema does not list it.
    @JsonProperty("rate_limited")
    RATE_LIMITED("rate_limited", 429, true),

    @JsonProperty("busy")
    BUSY("busy", 503, true),

    @JsonProperty("storage_failure")
    STORAGE_FAILURE("storage_failure", 503, true),
    ;
}
