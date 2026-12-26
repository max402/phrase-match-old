# MVP lookup job contract

Status: proposed contract, settled by this document for implementation. Scope: the durable
lookup job lifecycle — submit, status, and replay — so that job execution and SSE subscriptions
agree about retries and ownership.

Out of scope, like the ticket: schema migration, runtime code, and publishing production routes.

## 1. Route strategy and settled defaults

**Routes (owner decision 2026-12-24).** The durable job
routes — `POST /api/v1/lookup-jobs`, `GET /api/v1/lookup-jobs/{jobId}` and
`GET /api/v1/lookup-jobs/{jobId}/events` — replace `POST /api/v1/lookups` in place. That route,
its request-tied stream and the cancellation tied to that request are removed; the macOS, web,
iOS and Android clients move to the job routes in the same work, because nothing has been
released. The lookup surface is not served twice: the job routes keep the `/api/v1` prefix and
replace the lookup route instead of being added beside it. The JSON style (UTF-8, camelCase,
unknown request properties rejected, 32 KiB body cap), the error envelope `{code,message,retryable}` and the
event names keep the meaning they have in the current lookup contract (poc-plan §4) wherever the
meanings match.

**Settled defaults:**

1. The route strategy above, approved by the owner on 2026-12-24.
2. Job ownership for local anonymous callers: each installation owns the jobs it submits, proven
   by a client-generated device token it sends on every call (§4). No accounts are needed.
3. Replay data is retained for 24 hours after the job's terminal event (§6).
4. A provider call with an unknown outcome after worker death terminally fails the job with an
   explicit resubmission error. Recovery does not require a provider that contractually
   deduplicates calls (§7).

## 2. Routes

| Method and path | Result |
|---|---|
| `POST /api/v1/lookup-jobs` | `201` a new job, `200` an idempotent replay of an existing job, or a pre-admission error (§3). |
| `GET /api/v1/lookup-jobs/{jobId}` | `200` the job's current status document, or `401`/`403`/`410` (§4). |
| `GET /api/v1/lookup-jobs/{jobId}/events` | `200 text/event-stream` the events after the cursor, then live tail, or `400`/`401`/`403`/`410` before the body (§5). |

All paths sit under `/api/v1`, served by the same loopback backend, and these three routes are
the only lookup endpoints: `POST /api/v1/lookups` is removed (§1). Job IDs and event IDs are
decimal or UUID strings that a JSON client can keep intact: `jobId` is a UUID; event IDs are
decimal strings in the SSE `id:` field, never JSON numbers.

## 3. Submit — `POST /api/v1/lookup-jobs`

Request body, identical to the request of the current lookup contract (poc-plan §4):

```json
{ "phrase": "делать из мухи слона", "sourceLanguage": "ru", "targetLanguages": ["de", "en"] }
```

Target order is fixed in requests and responses, as in the current lookup contract (poc-plan §4).
Validation errors are the same set (wrong type, empty input, more than 160 Unicode code points,
invalid language selection) using the same pre-admission codes.

Required headers:

- `Authorization: Bearer <deviceToken>` — the caller's device token (§4). Missing it is `401`
  `{"code":"job_unauthorized","message":"Provide the caller's device token.","retryable":false}`,
  and it creates no job and binds no key.
- `Idempotency-Key`, a non-empty caller-chosen string of at most 200 characters (UUIDv4
  recommended, compared byte-exact). It is scoped to the device token that submits it ("Idempotency
  scope" below), so no caller can spend another caller's key, and it is never returned in a
  response body. It still must not be derived from the phrase, so that two different lookups never
  collide on it. Missing it is `400` with
  `{"code":"missing_idempotency_key","message":"Idempotency-Key header is required.","retryable":false}`.

Optional header (#297):

- `X-Session-Credential: <account session credential>` — a signed-in writer's account session
  credential, read exactly as the session routes read one. When the header is present it must name
  a **current account session**: a credential that resolves to a session whose principal `google_accounts`
  carries. An unknown credential, an expired one, or one that resolves to an anonymous (non-account)
  session is refused `401 {"code":"unauthorized","message":"The X-Session-Credential header must name a current account session credential.","retryable":false}`
  before admission — no job, no events, and the `Idempotency-Key` stays unused. When the header is
  present and valid, the job stores that account's `principal_id` beside the device-token owner it
  already carries, and the job's one `lookup_history` row takes the same owner, so a signed-in
  writer's lookups come back from the server as the account's. When the header is absent or its
  value is blank, the job and its history row are owned by the device-token digest alone:
  `lookup_jobs.principal_id` stays null, while `lookup_history.principal_id` holds the version-8
  owner id derived from the device token, which is the value sign-in attachment must match on.
  Attaching those digest-owned rows to an account at sign-in is a separate ticket. The credential
  is used to resolve the principal and is never stored.

### Rate limits — anonymous callers only (#309)

Device tokens are free to mint, so a token limit alone would not cap a flood. An
**anonymous** submit — one with no valid `X-Session-Credential` — is therefore
measured against two scopes, the caller's device token and the client address the
server sees (`remoteAddr`; `X-Forwarded-For` is a header the caller writes and is
never trusted), and against two kinds of usage:

| Usage | Per device token | Per client address | Window |
|---|---|---|---|
| Submits | 30 | 60 | rolling hour |
| Generations — submits whose canonical lookup key has no stored card | 10 | 20 | UTC day |

- **A submit is counted when it is made.** The submit allowance is spent before
  the body, the media type or the `Idempotency-Key` is even read, so a submit
  that later answers `400` or `409` has still spent its slot. A submit refused
  `401` — a missing device token or a #297 `401` — was never asked, and spends
  nothing.
- **A replay spends nothing.** An idempotent `200` replay of a bound key creates
  no job and reaches no provider, so it consumes no second slot either.
- **A generation is a miss.** A submit whose canonical lookup key holds a stored
  card never reaches a provider and spends no generation; only a miss is charged,
  and it is charged after the body is valid and before admission. A limited
  generation leaves the submit counters above already spent.
- **Over the limit** the answer is `429`
  `{"code":"rate_limited","message":"Too many lookups. Try again later.","retryable":true}`,
  a refusal **before** admission: no job, no events, and the `Idempotency-Key`
  stays unused, so the same submit may be repeated once the window moves.
- **Signed-in writers are not limited here.** A submit that presents a valid
  account `X-Session-Credential` skips all four limits and keeps only #154's
  per-job generation quota. The owner accepted that a stolen account session can
  still flood lookups.

The four numbers are settings bound once at backend startup
(`phrasematch.lookup.rate-limit.*`), so a change takes effect at the next
restart, never per request.

### Idempotency scope

The key is scoped to the caller and this route — the triple (device token, route
`POST /api/v1/lookup-jobs`, key string) — and it lives as long as the job it created: from submit
until that job is purged with its replay data 24 hours after its terminal event (§6). Within that
window the key always resolves to the same job. After the purge the same string is a fresh key and creates a new job.
A resubmission after a terminal failure therefore uses a **new** key; the old key keeps pointing
at the failed job until the purge, so a blind retry of the original request replays the failure
instead of silently starting a second provider call. An idempotent replay keeps the first submit's
owner (#297): a replay writes nothing, so it never rewrites the job's stored `principal_id` or
device-token owner, whatever credential the replaying submit presents.

### Equivalent-request comparison

The server stores a canonical digest of the accepted request with the job. Two requests are
equivalent when their canonical digests are equal. The digest compares, field by field:

- `phrase`, after the canonical lookup-key normalization from poc-plan (NFC → collapse Unicode
  White_Space → trim → lowercase(ROOT) → NFC);
- `sourceLanguage`, exact wire value;
- `targetLanguages`, exact wire values, order-sensitive.

Byte-level differences that survive parsing — whitespace, JSON member order — are equivalent
because the comparison is on parsed fields. Any other difference is **changed content**,
because unknown properties were already rejected at validation. Reordered target languages are
changed content: target order is part of the request.

### Admission: the transaction that creates the job

**Admission** is the single transaction that inserts the `queued` job row and binds the
`Idempotency-Key` to it, together with the device-token digest and the canonical request digest.
A refusal **before** it — `400`, `401`, `403`, `409`, `413`, `415`, `429` `rate_limited`,
`503` `busy` for a full queue, `503` `storage_failure` — creates no job and no events, and the
key stays unused, so the caller may reuse that key on a later submit with the same device token.
**After** it, submit has answered `201`, and every failure is a terminal `lookup_error` event on
that job (§5); status then returns `200` with `status:"failed"`, and the key stays bound until the
purge (§6, §8). There is no queue outside that row — the queue **is** the set of `queued` job rows
— so a full queue is always a refusal before admission, never a job that failed to start. The job
ledger stays admission-only, but a refused submit is not invisible: every submit that passed the
host/Origin guard (`ApiRequestGuard`) writes exactly one `lookup_history` row carrying the
attempt's outcome, except in the no-row cases §3 History below lists.

### History — one row per lookup attempt

**Every `POST /api/v1/lookup-jobs` that passed the host/Origin guard (`ApiRequestGuard`) writes
exactly one `lookup_history` row, carrying the attempt's outcome, except in the no-row cases
listed below** (owner decision on #308, 2026-12-25: "lookup history should keep all lookups
(even wrong)"). A failed lookup is never treated as if it never happened. This replaces the current lookup contract's rule that a failed or
invalid generation "leaves no card or history" (poc-plan §4); ownership, replay, retention, and
events are otherwise unchanged.

The history item — the poc-plan §4 history item plus `outcome`, with a nullable `cardId`:

```json
{ "id": "12", "cardId": "2d9e…", "phrase": "делать из мухи слона", "sourceLanguage": "ru", "lookedUpAt": "2026-12-20T12:00:00Z", "outcome": "completed" }
```

- `id`, `phrase`, `sourceLanguage`, `lookedUpAt` — the increasing decimal-string id and the submit
  as sent (the submitted spelling, the submitted time), exactly as in poc-plan §4. `sourceLanguage`
  is the submitted string when the body carried a string, even an unsupported one, and `null` when
  it was missing or not a string. `null` is possible only with `outcome` `invalid_request`,
  `missing_idempotency_key`, `job_unauthorized`, or a `rate_limited` that #309's submit allowance
  refused before the body was read. Body validation therefore runs before the `409` and `503`
  checks and before the generation half of the `429`; the submit half of it runs first, because a
  submit is counted when it is made and not when it succeeds ("Rate limits — anonymous callers
  only" above). Clients must accept a `null` or unknown `sourceLanguage`.
- `outcome` is `completed` or the attempt's error code. The vocabulary is fixed: `completed`,
  `invalid_request`, `missing_idempotency_key`, `unauthorized`, `job_unauthorized`,
  `lookup_in_progress`, `idempotency_conflict`, `rate_limited`, `busy`, `storage_failure`,
  `unsupported_phrase`, `invalid_provider_output`, `provider_timeout`, `provider_unavailable`,
  `provider_uncertain`.
- `cardId` is the winning card's UUID when `outcome` is `completed`, and `null` otherwise. Clients
  must accept a `null` `cardId`.

**The row is written exactly once per attempt**, in the transaction that produces the attempt's
final answer:

- A refused submit writes its row in its own short refusal transaction; for a `503`
  `storage_failure` the history write is its own transaction and is independent of the admission
  rollback. The refused submit still creates no job and leaves the `Idempotency-Key` unused.
  The refusal's history write is attempted once. If that write itself fails, the caller still
  receives the original refusal status and code, the server logs the failure without the phrase,
  and no row exists for that attempt. This is the only exception to the one-row rule outside the
  no-row cases.
- An admitted job writes its row in the transaction that commits its terminal event: the
  stored-match transaction on a stored hit, the persistence transaction on a generated hit, or the
  terminal `lookup_error` append on a typed failure — including an append the sweep writes while
  recovering a recorded outcome or an expired lease (§7). Recovery replays transactions, not
  submits, so a crashed attempt leaves its row unwritten and the recovery writes it exactly once.
- An idempotent `200` replay writes no second row: the row belongs to the job the key resolves
  to, and the replay creates no job.

Exactly these cases write no row (owner decision on this PR, 2026-12-25, confirming the #308
answer A):

- The guard refuses the request (`403` `forbidden_origin`, §8): it never passed the guard.
- The body is `413` over the cap or `415` non-JSON: there is nothing to parse.
- `phrase` is missing, not a string, empty, or over 160 Unicode code points: there is no usable
  submitted phrase to record. An empty or over-long phrase is still answered `400`
  `invalid_request`.

Those cases create no job and leave the `Idempotency-Key` unused. Every other submit that passed
`ApiRequestGuard` writes exactly one row, including a refused submit whose `phrase` is a valid
1–160 code-point string: an invalid language selection, a missing `Idempotency-Key`, `401`,
`409`, `429`, or `503` all record the submit as sent.

History rows are not job rows and are not part of a job's replay data: the §6 purge removes the
job row, the event log, and the key, and leaves every history row in place.

Examples:

- A stored hit of `делать из мухи слона` → one row, `outcome` `completed`, `cardId` the card's UUID.
- An empty phrase → `400` `invalid_request`, no history row, no job, key unused.
- An invalid language selection with a valid 1–160 code-point phrase → `400` `invalid_request`, one row, `cardId` `null`, no job, key unused.
- A job that ends `provider_timeout` → one row, `outcome` `provider_timeout`, `cardId` `null`.
- The same `Idempotency-Key` replayed → `200`, still one row.

### Statuses

| Situation | Status and body |
|---|---|
| New key. | `201`, `Location: /api/v1/lookup-jobs/{jobId}` (§4 shape, `status:"queued"`). |
| Known key, equivalent request. | `200`, the same job's current §4 document. No new job, no new provider call, and no second `lookup_history` row (§3 History). |
| Known key, changed request. | `409` — AC2 example in §8. |
| Unknown key, and another job for the same canonical lookup key is `queued` or `running` under the caller's own device token. | `409 {"code":"lookup_in_progress","message":"A lookup job for this phrase is already running.","retryable":true,"jobId":"<active job id>"}` — `jobId` is present because this caller owns that job and can follow it with the same token. |
| Unknown key, and the active job for that canonical lookup key belongs to another device token. | `409 {"code":"lookup_in_progress","message":"A lookup job for this phrase is already running.","retryable":true}` with **no** `jobId`, because naming it would leak a job this caller cannot reach. The caller waits and resubmits with a new key; the stored card then answers it as a stored hit. |
| Invalid body or missing `Idempotency-Key`. | `400`, §8 envelope; one history row only when `phrase` is a valid 1–160 code-point string (§3 History). |
| Missing `Authorization`. | `401 {"code":"job_unauthorized",…}`, §4 — no job, key unused; one history row only when `phrase` is a valid 1–160 code-point string (§3 History). |
| `X-Session-Credential` present but not a current account session. | `401 {"code":"unauthorized",…}`, §3 — no job, key unused; one history row only when `phrase` is a valid 1–160 code-point string (§3 History). |
| Anonymous submit over the rate limit of "Rate limits — anonymous callers only" above: the device token's or the client address's submit allowance, or — for a miss whose canonical lookup key holds no stored card — its generation allowance. A signed-in account submit is never this row. | `429 {"code":"rate_limited","message":"Too many lookups. Try again later.","retryable":true}`, refused before admission: no job, no events, key unused; one history row only when `phrase` is a valid 1–160 code-point string (§3 History). |
| Overload (queue full; refused before admission). | `503 {"code":"busy",…,"retryable":true}`. No job, no events, key unused; one history row only when `phrase` is a valid 1–160 code-point string (§3 History). |
| Storage failure: the admission transaction rolls back. | `503 {"code":"storage_failure",…,"retryable":true}`. No job, no events, key unused; one history row only when `phrase` is a valid 1–160 code-point string (§3 History). |

## 4. Ownership and status — `GET /api/v1/lookup-jobs/{jobId}`

**Device token.** Each client generates one random token of at least 128 bits per installation,
keeps it locally, and sends `Authorization: Bearer <deviceToken>` on submit, on status and on
replay. The server never issues or rotates it and stores only a digest of it — with the job row,
with the idempotency-key binding and with the tombstone (§6) — so a copied database row cannot be
presented as the token. An installation owns exactly the jobs whose stored digest matches the token
it presents; no accounts are needed. An installation that loses the token loses access to its own
jobs, which age out like anyone else's, and simply generates a new one.

**Account ownership (#297).** A job submitted under a valid `X-Session-Credential` (§3) additionally
carries that account's `principal_id`, and its history row is scoped to the account as well, so a
signed-in writer gets those lookups back from the server. The ordered check below is unchanged and
still runs on the device token alone — the account is an owner recorded beside it, not a second way
to read a job — and an anonymous submit leaves the job's account `principal_id` null.

**One ordered check, shared by this status route and the replay route (§5), where `token` means
the device token that submitted the job.** Evaluate in this order and stop at the first match;
§6 and the §8 table state the same rule:

1. Missing `Authorization` → `401 {"code":"job_unauthorized","message":"Provide the caller's device token.","retryable":false}`.
   Submit performs only this step, since it has no job ID yet: a missing header is `401` and
   creates no job and no key binding.
2. The device token does not match this job — a token from another installation, a mistyped token,
   any token against an unknown ID, or a purged tombstone whose stored digest does not match →
   `403`, the wrong-owner example in §8. A mismatch is `403` even when the job ID is unknown or
   purged, so the check never leaks existence to a stranger. This step does not fire when the
   presented token matches a live job or a purged tombstone.
3. The token matches and the job is purged → `410`, §6.
4. The token matches and the job is live → `200`.

Neither route ever answers `404` for a job ID: a mistyped UUID and a stranger's token look
exactly alike (`403`), and `410` is only reached after the caller has proved ownership.

Status document, `200`:

```json
{
  "jobId": "0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4",
  "status": "running",
  "attempt": 1,
  "createdAt": "2026-12-20T12:00:00Z",
  "updatedAt": "2026-12-20T12:00:04Z",
  "terminalAt": null,
  "result": null,
  "error": null
}
```

- `status` is `queued | running | completed | failed`. `completed` and `failed` are terminal.
- `attempt` counts worker claims, that is the job's provider-attempt budget (never more than 2,
  §7). Finalizing a recorded outcome does not increment it (§7).
- When terminal: `result` is the §5 `complete` payload (`{"card":…,"servedFrom":…}`) for a
  `completed` job and `error` is the §5 `lookup_error` payload for a `failed` job; the other
  field stays `null`. `terminalAt` is the UTC time of the terminal event.
- Timestamps are canonical UTC (`Z`, no forced fractional digits), as in the current lookup
  contract (poc-plan §4).

Non-`200` results are exactly the four steps above: `410`, §6, for a purged job whose device token
matches, and `403` for a purged or unknown ID under any other token.

## 5. Replay — `GET /api/v1/lookup-jobs/{jobId}/events`

`200 text/event-stream`, `Cache-Control: no-cache`, frames exactly as in the current lookup
contract (poc-plan §4) (`event:` line, one `data:` JSON object on a single line, blank line,
flushed), plus the SSE `id:` line: every event frame carries `id: <n>` with that event's number.
Heartbeats are SSE comments (`:` lines) and carry no id. Unknown event names may be ignored, as in
the current lookup contract (poc-plan §4).

**Ownership** uses §4's ordered check unchanged, and it runs first: missing device token → `401`,
mismatched token → `403` even when the job ID is unknown or already purged, purged job with a
matching token → `410` (§6), matching token on a live job → `200`. This route never answers `404`
for a job ID. The `400` invalid-cursor error below is only reached after ownership passes.

**Sequence numbering.** Events are persisted before they are flushed. Each append assigns the
job's next number — decimal, starting at 1, no gaps — inside the same short transaction that
writes the event, so the log order and the number order always agree. Numbers are per job; they
restart at 1 for every job. A transport failure after a flush never unnumbers an event: it stays
in the log and replays later, possibly visibly twice to one caller across a reconnect.

**Cursor.** `Last-Event-ID: <n>`, decimal digits only, means "I have everything through n; send
n+1 onward". An absent header replays the whole log. The response first replays the stored
events after the cursor, then stays open as a live tail of events appended while connected;
replay and live delivery use the same frames and numbers. If the job is already terminal and the
cursor is at or past its terminal event, the body contains no events and closes. A cursor that
is not digits is `400 {"code":"invalid_event_cursor","message":"Last-Event-ID must be a decimal event number.","retryable":false}`
— a client that cannot parse its own cursor starts over with no header.

**Exactly one terminal frame** (`complete` or `lookup_error`) appears in the log of every job that
was admitted and reached a decision, and nothing after it, as in the current lookup contract
(poc-plan §4). A stream that ends without a terminal frame is that contract's interrupted-lookup
case: reconnect, or read status. A job that was never admitted (§3) has no log at all, so its
answer is the HTTP status alone.

### Public events and stage mapping

The epic's pipeline stages map onto exactly five event names. Each row is the stage's payload
contract; concrete frames appear in §9.

| Pipeline stage | Public event and payload |
|---|---|
| Admission | `accepted` — `{"jobId":"…"}`. First event of every admitted job. The current lookup contract's `requestId` becomes `jobId`: the same started lookup under a new identifier. A submit refused before admission (§3) emits no event at all, because it created no job. |
| Stored match | `progress` — `{"phase":"stored_match","attempt":1}`. Stored hit only. The outcome also shows in `complete.servedFrom:"stored"`. |
| Generation | `progress` — `{"phase":"generating","attempt":1}`. Generated hit only. |
| Validation | `progress` — `{"phase":"validating","attempt":1}`. Generated hit only. |
| Persistence | `progress` — `{"phase":"persisting","attempt":1}`. Generated hit only: the one transaction that commits the winning card, the job's history row, and the terminal event (§7). On a stored hit the stage has no event: its only write, the history row, commits in the stored-match transaction, and the card already exists. |
| Ranking | `progress` — `{"phase":"ranking","attempt":1}`. Generated hit only: orders the validated variants (at most three per target, matching the card schema in `contract/card-content.schema.json`) before the card projection. |
| Optional partial card | `preview` — `{"meaning":"…","language":"de","variant":{"phrase":"…","register":"…","closenessNote":"…","example":"…"}}`, the same preview shape as the current lookup contract (poc-plan §4). At most once, generated hit only, never before the job's `generating` event and never after the terminal event. The fields already satisfy poc-plan §3's field rules, but the client still labels it provisional. |
| Completion | `complete` — `{"card":{"id":"…","revision":1,"updatedAt":"…","provenance":{"origin":"generated","provider":"…","model":"…","promptVersion":"…"},"content":{…}},"servedFrom":"generated"}`, the same payload as the current lookup contract's `complete` frame (poc-plan §4). Terminal. |
| Typed failure | `lookup_error` — `{"code":"provider_timeout","message":"…","retryable":true}`. Terminal; the code set is §8. The same transaction writes the job's one `lookup_history` row with the typed failure's outcome and a `null` `cardId` (§3 History). |

### Stage order by serving path

- **Stored hit:** admission → stored match (history row commits here) → completion. Events:
  `accepted`, `progress stored_match`, `complete`. No generation, validation, ranking,
  persistence event, or preview.
- **Generated hit:** admission → generation → validation → ranking → persistence (card +
  history + terminal event in one transaction) → completion. Events: `accepted`, `progress
  generating`, optionally `preview`, `progress validating`, `progress ranking`, `progress
  persisting`, `complete`. The optional `preview` sits between `generating` and `validating` —
  it is the first valid interim interpretation, not a validated final card.
- **Failure:** the job's `lookup_error` is terminal wherever the stage that failed sits; stages
  after it never emit. A failure after admission but before the first provider dispatch — for
  example a storage failure while the worker claims the job — fails after `accepted` with no other
  `progress` frames. A submit refused before admission (§3) emits nothing at all: no job, no event,
  no key binding — but it still writes its `lookup_history` row unless the attempt is one of §3
  History's no-row cases.

## 6. Retention and expired cursors

A job row and its complete event log live 24 hours past the terminal event; an abandoned
non-terminal job is driven terminal by the lease sweep (§7) and then follows the same clock.
The sweep purges the job row, the event log, and the idempotency key together, so replay can
never see a gap: the log is intact for the whole life of the job, and a cursor into purged
history means the job itself is gone. It keeps only a tombstone — the job ID and the stored digest
of the device token that submitted it (§4), nothing else — for 24 hours after that purge, so the
former owner can still prove ownership and learn that its replay data is gone. Once even the
tombstone is gone the ID is indistinguishable from one that never existed: §4's ordered check
answers `401` when the token is missing and `403` for any presented token, because no stored digest
can match.

- Status and replay on a purged job whose device token digest matches the tombstone → `410 {"code":"job_expired","message":"This job's replay data has been removed. Look up the phrase again.","retryable":false}`. On a purged job under any other token — or no token at all, for a caller who never owned it — §4's ordered check answers first: `403` (`401` when the header is missing). Existence is never leaked either way.
- The lookup result itself is not lost: the card (if the job completed) stays in the catalog and
  history. Recovery from `410` is a normal lookup — a new job with a new key — which is cheap
  because the stored card answers it.
- A `Last-Event-ID` from a purged job is also `410` once the token matches; the client drops the
  cursor and starts fresh on its next lookup.

## 7. Claim, lease, and the crash matrix

A worker **claims** a job by moving it `queued → running`, incrementing `attempt`, and taking a
lease, all in one transaction. `attempt` is the job's provider-attempt budget: at most 2 claims and
therefore at most 2 provider calls per job. Before dispatching to the provider the worker persists
a dispatch record in its own short transaction; after the provider call returns it persists the
outcome (validated output, or a typed failure) in its own transaction. The final persistence
transaction commits the card insert (winner-takes-all, preserving any card that already won the
canonical key), the job's one `lookup_history` row (`outcome` `completed`, `cardId` the winning
card), the terminal event, and the terminal job status together. A failed or invalid generation
leaves no card, but its terminal `lookup_error` append commits the job's one `lookup_history` row
with the typed failure's outcome and a `null` `cardId` (§3 History) — this replaces the current
lookup contract's "leaves no card or history" rule (poc-plan §4). External provider work happens
outside database transactions.

**Lease ownership.** Each claim writes a new random `leaseId` and an expiry to the job row. The
owning worker renews the expiry while it works. Every worker write (dispatch record, outcome, event
append, final commit) succeeds only if the job row still holds that `leaseId` and the lease has not
expired; otherwise the worker writes nothing and stops, so a worker whose lease lapsed during a
slow provider call can never append to or finalize a job another worker has taken. The sweep acts
only on expired leases and clears the `leaseId` in the same transaction, which is what makes the
next claim a different owner. A lease lasts 60 seconds; the owning worker renews it at least every
20 seconds, so a live worker is never preempted while it is making progress and a dead worker's
lease lapses within a minute. The sweep runs every 30 seconds.

The dispatch record is a **per-job reservation**: a job holds at most one dispatch record, it is
written under the writing claim's `leaseId`, and it names that `leaseId`, so no second worker can
reserve the same job while another worker's call is in flight, and a worker whose `leaseId` is no
longer on the job row cannot reserve or dispatch at all.

The provider is called **at most once per claimed attempt**. A job is re-dispatched only if its
previous attempt recorded no dispatch; a new claim after a recorded dispatch never calls the
provider again. This is what makes the matrix below decidable from stored state alone.

**Recovering a recorded outcome takes no claim.** If the sweep finds an expired lease on a job that
already holds a recorded outcome — validated output or a typed failure — the sweep finalizes the job
itself: ranking and the final persistence transaction for validated output, or the terminal
`lookup_error` carrying the recorded code for a typed failure. This happens even when `attempt` is
already 2, because it needs no new claim, spends no part of the provider-attempt budget, and makes
no provider call. If that commit fails, the next sweep tries again. A job whose provider outcome is
known therefore never stays non-terminal, so retention cleanup (§6) always has a terminal time to
count from.

| # | Crash point | What the database says | Recovery action | Provider calls permitted during recovery | Provider idempotency guarantee required? |
|---|---|---|---|---|---|
| 1 | Before claim | `queued`, `attempt` unchanged, no lease. | Lease sweep leaves it `queued`; the next worker claims it and proceeds normally. | 1 (that claim's single dispatch). | No. |
| 2 | Claimed, before provider dispatch | `running`, lease expired and its `leaseId` cleared, `attempt` incremented, **no dispatch record**. | Sweep re-queues within the 2-claim budget (`running → queued`); the new claim finds no dispatch record and dispatches exactly once. If the budget is spent, the job fails with `{"code":"provider_uncertain","retryable":true}` even though no call was made — safer than risking two paid calls. | 1 if a claim remains, otherwise 0. | No. |
| 3 | Dispatch with unknown outcome | `running` (lease expired), **dispatch record present, no outcome**. | Cannot know whether the provider answered or billed. Sweep drives the job terminal: `failed` with `lookup_error {"code":"provider_uncertain","message":"The lookup provider's outcome is unknown. Resubmit the lookup with a new Idempotency-Key.","retryable":true}`. The client resubmits a new job with a new key. No automatic redispatch. | 0. | This is the one point where a provider that contractually deduplicates calls would be required — an automatic second dispatch is the only other option. MVP1 chooses terminal failure instead, so MVP1 requires **no** provider deduplication guarantee; the guarantee is a precondition for upgrading this row to automatic retry. |
| 4 | After validated output — or after a recorded typed failure — before the database commit | Outcome record present: validated output, or a typed failure with its code. Job still `running` with an expired lease, `attempt` 1 or 2. | The sweep finalizes the recorded outcome itself, with no new claim ("Recovering a recorded outcome takes no claim" above): validated output goes through ranking and the persistence transaction and commits; a recorded typed failure appends its terminal `lookup_error` with that code, marks the job `failed`, and commits the job's one `lookup_history` row with that outcome and a `null` `cardId` (§3 History). Nothing before the outcome is re-run — no admission, no provider call, no re-validation — and this holds when `attempt` is already 2. A card that another job meanwhile committed for the same canonical key wins the insert, and this job completes with that winning card — its terminal event records the winner and says `servedFrom:"stored"`. Recovery appends a `progress` event only when that phase is not already in the job's event log; it never appends a second `preview` or a second terminal frame. If the commit fails, the next sweep repeats it. | 0, in every case, including when the 2-claim budget is already spent. | No. |
| 5 | After the database commit | Job already `completed`/`failed` with its terminal event: the commit wrote card, history, terminal event, and status as one unit. | Nothing to repair. The worker may have died before acking; the sweep sees a terminal job and does nothing. Connected subscribers reconnect with their cursor and read the terminal frame from the log. | 0. | No. |

Exactly one `lookup_history` row is written per submit that passed the guard and is not one of
§3 History's no-row cases (or a refusal whose history write failed, §3 History): a refused submit
writes its row in its own refusal transaction, and an
admitted job's row rides inside the transaction that commits its terminal event — the stored-match
transaction, the persistence transaction, or the terminal `lookup_error` append — so history rides
inside those transactions and recovery replays transactions, not submits. A crashed attempt that
never committed leaves its row unwritten, and the recovery that drives the job terminal writes it
exactly once; a key replay writes no second row.

## 8. Error envelope and the two named conflicts

HTTP errors use the envelope `{code,message,retryable}` of the current lookup contract
(poc-plan §4) — never SQL, stack traces, or provider responses in the message. On status and
replay the host/Origin guard runs before the §4 ownership check, which runs before the cursor and
retention rules. Every code below sits on one side of admission (§3). At submit, a `400`, `401`,
`403`, `409`, `413`, `415`, `429` or `503` answer is a refusal **before** admission: no job row,
no events, key unused — and a refusal writes its one `lookup_history` row only when `phrase` is a
valid 1–160 code-point string, except the guard's own `403`, which never writes a row; §3 History
lists the no-row cases. On status and replay, which admit nothing, the same codes refuse a request
about an existing job and change nothing. After admission the only failures are terminal `lookup_error`
events on the admitted job (§5). Codes, with their statuses:

| Code | Status | Retryable | Where |
|---|---|---|---|
| `invalid_request` | 400 | false | Body validation (§3), as in the current lookup contract (poc-plan §4). No job is created; one history row only when `phrase` is a valid 1–160 code-point string (§3 History). |
| `missing_idempotency_key` | 400 | false | Submit without the header. No job is created; one history row only when `phrase` is a valid 1–160 code-point string (§3 History). |
| `invalid_event_cursor` | 400 | false | `Last-Event-ID` that is not decimal. |
| `payload_too_large` | 413 | false | Body over 32 KiB, as in the current lookup contract (poc-plan §4). |
| `unsupported_media_type` | 415 | false | Non-JSON submit, as in the current lookup contract (poc-plan §4). |
| `lookup_in_progress` | 409 | true | Submit with an unused key while another job for the same canonical lookup key is queued or running (§3). Body gains one extra member, `jobId`, naming the active job only when that job belongs to the caller's own device token (§3). |
| `idempotency_conflict` | 409 | false | Reuse of a key already bound to this device token and route, with a changed request (§3). |
| `forbidden_origin` | 403 | false | Host or Origin refused by the existing loopback guard, as in the current lookup contract (poc-plan §4). Runs before the device-token checks. |
| `job_unauthorized` | 401 | false | Missing `Authorization` device token on submit, status or replay; first access check after the guard (§4). At submit it creates no job and leaves the key unused. |
| `unauthorized` | 401 | false | Submit whose `X-Session-Credential` is not a current account session (§3). No job is created and the key stays unused; one history row only when `phrase` is a valid 1–160 code-point string (§3 History). |
| `job_forbidden` | 403 | false | Owner device token that does not match this job — a token from another installation, a mistyped token, any token against an unknown ID, or a token that does not match a purged tombstone. The only answer for those cases, so the routes leak no existence and never use `404`. A matching token on a purged job is `job_expired` (`410`). |
| `job_expired` | 410 | false | Purged job whose device token digest matched the tombstone (§6). |
| `rate_limited` | 429 | true | Anonymous submit over the rate limit of §3 — the device token's or the client address's submit or generation allowance — refused before admission: no job, no events, key unused (§3), one history row only when `phrase` is a valid 1–160 code-point string (§3 History). Retryable: the refusal is a window, not a verdict about the request, so the same submit may be repeated once it moves. A signed-in account submit is never limited by this code. |
| `busy` | 503 | true | Queue full at submit, refused before admission: no job, no events, key unused (§3), one history row only when `phrase` is a valid 1–160 code-point string (§3 History), as in the current lookup contract (poc-plan §4). |
| `storage_failure` | 503 | true | Storage failure that rolls back the admission transaction: no job, no events, key unused (§3), one history row only when `phrase` is a valid 1–160 code-point string, written in its own transaction (§3 History). After admission the same condition is a terminal `lookup_error` with this code (§5). |

Terminal-event codes — the only failures a job can die of, because every one of them happens after
admission — are the current lookup contract's stream codes (poc-plan §4):
`unsupported_phrase` and `invalid_provider_output` (non-retryable), `provider_timeout`,
`provider_unavailable`, `storage_failure` (retryable) — plus the new `provider_uncertain`
(retryable, §7 row 3). `busy` is never a terminal code: a full queue is refused before admission
(§3), so no job exists to fail. `lookup_in_progress` no longer appears as a stream code: two
submissions for one phrase resolve at submit against the durable store, not at a mid-stream
collision.

The two conflicts the contract must state exactly:

**Wrong-owner access** — a caller uses job `0f6c1c2b-…`'s URL with its own device token while the
job belongs to another installation (or with no token at all → `401` instead). The same body answers
a mistyped job ID, any token against an unknown ID, and a mismatched token against a purged ID,
because those cases are indistinguishable by design (§4). A matching device token on a purged job is
`410`, not this body (§6):

```json
{ "code": "job_forbidden", "message": "This caller does not own the job.", "retryable": false }
```

**Key reuse with a changed request** — the same `Idempotency-Key` submitted with a different
canonical request:

```json
{ "code": "idempotency_conflict", "message": "This Idempotency-Key was already used for a different lookup request.", "retryable": false }
```

Neither body changes the job, starts work, or consumes a provider budget.

## 9. Transcripts

All four transcripts are owner A's calls: `POST /api/v1/lookup-jobs` with
`Authorization: Bearer b1af4d…` (owner A's device token, §4) and
`Idempotency-Key: 5c0e7c8c-1f19-4a02-9e0b-2b3c65d1e0f0`,
`{"phrase":"делать из мухи слона","sourceLanguage":"ru","targetLanguages":["de","en"]}`, and
job `0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4`. Card contents are shortened; field names are exact.

### Stored hit

```http
POST /api/v1/lookup-jobs HTTP/1.1        →  201 Created
Authorization: Bearer b1af4d…
Idempotency-Key: 5c0e7c8c-1f19-4a02-9e0b-2b3c65d1e0f0
Location: /api/v1/lookup-jobs/0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4
Content-Type: application/json

{"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4","status":"queued","attempt":0,"createdAt":"2026-12-20T12:00:00Z","updatedAt":"2026-12-20T12:00:00Z","terminalAt":null,"result":null,"error":null}
```

```http
GET /api/v1/lookup-jobs/0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4/events HTTP/1.1  →  200 text/event-stream
Authorization: Bearer b1af4d…
Accept: text/event-stream

id: 1
event: accepted
data: {"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}

id: 2
event: progress
data: {"phase":"stored_match","attempt":1}

id: 3
event: complete
data: {"card":{"id":"2d9e…","revision":3,"updatedAt":"2026-12-19T09:14:02Z","provenance":{"origin":"seed"},"content":{"meaning":"to exaggerate enormously","targets":[{"language":"de","variants":[{"phrase":"aus einer Mücke einen Elefanten machen","register":"neutral","closenessNote":"same image and sense","example":"…"}]},{"language":"en","variants":[{"phrase":"to make a mountain out of a molehill","register":"neutral","closenessNote":"same sense","example":"…"}]}]}},"servedFrom":"stored"}
```

Three events: admission, stored match, completion — §5's stored-hit order. The worker's
stored-match transaction wrote this job's history row.

### Generated hit

```http
GET /api/v1/lookup-jobs/0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4/events HTTP/1.1  →  200 text/event-stream
Authorization: Bearer b1af4d…
Accept: text/event-stream
```

```
id: 1
event: accepted
data: {"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}

id: 2
event: progress
data: {"phase":"generating","attempt":1}

id: 3
event: preview
data: {"meaning":"to exaggerate enormously","language":"de","variant":{"phrase":"aus einer Mücke einen Elefanten machen","register":"neutral","closenessNote":"same image and sense","example":"Aus einer Mücke macht man einen Elefanten."}}

id: 4
event: progress
data: {"phase":"validating","attempt":1}

id: 5
event: progress
data: {"phase":"ranking","attempt":1}

id: 6
event: progress
data: {"phase":"persisting","attempt":1}

id: 7
event: complete
data: {"card":{"id":"2d9e…","revision":1,"updatedAt":"2026-12-20T12:00:06Z","provenance":{"origin":"generated","provider":"…","model":"…","promptVersion":"…"},"content":{"meaning":"to exaggerate enormously","targets":[{"language":"de","variants":[{"phrase":"aus einer Mücke einen Elefanten machen","register":"neutral","closenessNote":"same image and sense","example":"Aus einer Mücke macht man einen Elefanten."}]},{"language":"en","variants":[{"phrase":"to make a mountain out of a molehill","register":"neutral","closenessNote":"same sense","example":"…"}]}]}},"servedFrom":"generated"}
```

The persistence transaction committed card, history, frame 7, and `completed` together; a `GET`
status now returns `status:"completed"` with `result` equal to frame 7's data.

### Failure

```
id: 1
event: accepted
data: {"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}

id: 2
event: progress
data: {"phase":"generating","attempt":1}

id: 3
event: lookup_error
data: {"code":"provider_timeout","message":"The lookup provider did not answer in time.","retryable":true}
```

The job is `failed` with `retryable:true`, so the client may resubmit — **with a new
Idempotency-Key**, because the old key still resolves to this failed job until the purge (§3).
No card exists; the job's one `lookup_history` row records `outcome:"provider_timeout"` with a
`null` `cardId` (§3 History), so the failed lookup stays in history.

### Reconnect with a cursor

Owner A is streaming the generated-hit transcript above and disconnects after receiving event 3
(the `preview`). A reconnects mid-generation:

```http
GET /api/v1/lookup-jobs/0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4/events HTTP/1.1
Authorization: Bearer b1af4d…
Last-Event-ID: 3
Accept: text/event-stream
```

This request is a resume of that same submit: the path names owner A's job, owner A's device token
(the same one it submitted with) proves ownership of it, and the cursor `3` says everything through
the preview was already seen. The server replays from the log:

```
id: 4
event: progress
data: {"phase":"validating","attempt":1}

id: 5
event: progress
data: {"phase":"ranking","attempt":1}

id: 6
event: progress
data: {"phase":"persisting","attempt":1}

id: 7
event: complete
data: {"card":{"id":"2d9e…","revision":1,"updatedAt":"2026-12-20T12:00:06Z","provenance":{"origin":"generated","provider":"…","model":"…","promptVersion":"…"},"content":{"meaning":"to exaggerate enormously","targets":[{"language":"de","variants":[{"phrase":"aus einer Mücke einen Elefanten machen","register":"neutral","closenessNote":"same image and sense","example":"Aus einer Mücke macht man einen Elefanten."}]},{"language":"en","variants":[{"phrase":"to make a mountain out of a molehill","register":"neutral","closenessNote":"same sense","example":"…"}]}]}},"servedFrom":"generated"}
```

- **The request:** owner A's `GET …/events` on job `0f6c1c2b-…` with its device token and
  `Last-Event-ID: 3`.
- **First replayed frame:** the `id: 4` `progress validating` frame — exactly one past the
  cursor, matching the ticket's example (disconnect after event 3 → first replayed event is 4).
- **Terminal frame:** the `id: 7` `complete` frame, the same frame A would have seen online; the
  stream closes after it because it is the log's one terminal event.

Frames 4–7 are byte-identical to their live forms; replay never renumbers, reorders, or re-runs
anything — no provider call happens on reconnect.

## 10. Pointers

- The current lookup contract whose request, frame and error shapes this contract reuses, and whose
  route it replaces: poc-plan §4–§5 (`docs/plan/poc-plan.md`).
- The deferred durable-job note this contract answers: poc-plan §9
  (`docs/plan/poc-plan.md`), the "Durable jobs with SSE reconnect" row.
