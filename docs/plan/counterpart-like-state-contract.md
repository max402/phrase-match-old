# Counterpart-like state contract

Status: settled contract, implemented by this document's routes. Scope: the account-scoped read of
a signed-in account's existing counterpart likes (#380, part of #3 and #4), so an Android writer
can show an existing like and offer to remove it when a sense reopens.

Out of scope, like the ticket: the PUT and DELETE like writes and their terms gate, the public
sense projection, and the view-model and screen integration, which belong to the resumed #262.

## 1. Route

`GET /api/v1/senses/{senseId}/counterpart-likes` — one route, no request body and no query
parameters, behind the same API request guards as every other `/api/v1` route.

`Authorization: Bearer <account credential>` is required. The route resolves the bearer session
and requires an account before it tests whether a well-formed sense exists. No development-terms
acceptance is required for this read: an account that has never contributed can still read its
like states.

## 2. Response

A successful answer is `200 application/json` with `Cache-Control: no-store` — the like states
are the caller's, and a cached answer would outlive the account's next write:

```json
{"items":[{"variantId":"<canonical UUID>","liked":true,"count":1}]}
```

- `items` is required and may be empty.
- Every entry has a unique `variantId` — the canonical dashed UUID of the directed variant
  assertion, the same id Android receives as `assertionId` and passes to the existing like
  writes — a required boolean `liked`, and a nonnegative signed-64-bit integer `count`.
- `liked` is the caller's own membership; `count` is the directed variant's total like count.
  Both are read for every eligible variant from one database snapshot, so one read gives the
  client a consistent state for all of the sense's toggles without partial failures.
- The response carries the accepted outgoing variant assertions for the non-removed source
  sense, across both approved target languages (`de` and `en`), excluding removed targets and
  using the same stored eligibility predicates as the sense projection: a `variant`-kind,
  `accepted` assertion. Entries are sorted by `variantId` for a deterministic response.

## 3. Status table

| Status | Code | When |
|---|---|---|
| 200 | — | A visible stored sense, including an empty `items` array. |
| 400 | `invalid_request` | A malformed `senseId` UUID, through the controller's path binding. |
| 401 | `unauthorized` | Absent, unknown, expired or anonymous credentials on a well-formed path. |
| 404 | `not_found` | An unknown or removed sense, after the account check. |
| 503 | `storage_failure` | A storage failure, `retryable: true`. |

Existing API request guards also apply: the loopback authority and origin rule and the 32 KiB
body cap answer as they do for every other `/api/v1` route.

## 4. Android client

Android reads the route through a separate `CounterpartLikeReader` interface that
`OkHttpCommunityClient` also implements, so comment-only fakes keep their current
`CommunityClient` interface:

```kotlin
interface CounterpartLikeReader {
    suspend fun readCounterpartLikes(senseId: String): Map<String, LikeState>
}
```

The client sends one path-prefix-preserving authenticated GET with the current account
credential and keeps the existing invalidate-on-401 behavior: a 401 answer invalidates the
credential the request used and no second request is made. A signed-in caller refreshes account
state before calling. The required fields are decoded strictly and returned as an ID-keyed map
of existing `LikeState` values; a missing `liked` field, a duplicate `variantId`, or a negative
count in a 200 body is `ClientFailure.InvalidResponse`.