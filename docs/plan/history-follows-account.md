# History follows the account

Story: "A writer's lookup history follows their account". Part of #3.

## Features and build order

1. #399 (built): the server keeps every lookup with its outcome, rate-limits anonymous use and attaches device history at sign-in.
2. #398 (built): every client saves signed-in lookups to the account and sends its device token at sign-in.
3. #404: web and Android history. Writes the story end-to-end test.
4. #405: iPhone and Mac history.

1 and 2 come first. 3 and 4 share no file and may be built in parallel. Then all four are merged, reviewed once as a whole and fixed in one run.

## Shared rules

1. Signed out: the device's own list only, no history request. Signed in: server history only.
2. No upload or merge of local rows; they stay on disk (owner decision 322 A). Lookups that never reached the server stay only on that device.
3. Every finished lookup is kept, also a wrong one; cancelled or superseded ones are not. The server writes no row without a device token or for an empty or over-long phrase (owner decisions 317).
4. Local outcome: the server's history outcome code, or `no_response` when the client got none.
5. Failed rows show `Failed: <outcome>`, open no card and never resubmit by themselves.
6. A rejected history credential is cleared and the device list is shown.
7. Sign-in moves this device's anonymous server rows to the account.
8. Cached server rows are deleted when history opens signed out and after sign-in.

## End-to-end test

Written by feature 3 (#404), not by this ticket.

- Files: `backend/src/test/kotlin/app/phrasematch/http/HistoryFollowsAccountEndToEndTest.kt` (`lookupHistoryFollowsTheAccount`) and `web/e2e/story-journey.mjs`.
- Command (Docker, JDK 21, Node 24; no npm install, Google account or live provider): `cd backend && ./gradlew test --tests app.phrasematch.http.HistoryFollowsAccountEndToEndTest`
- Fixtures: Testcontainers PostgreSQL with the seeded cards; fixture knowledge provider (knows `делать из мухи слона`); lookup worker enabled; a fake `@Primary GoogleTokenVerifier` reading `story:<subject>:<nonce>`; the real web proxy and `bindLookupPage` over a DOM double with memory storage per device and client id `story-client`.
- The JUnit test boots the app on a random port, runs `node ../web/e2e/story-journey.mjs http://127.0.0.1:<port>` (120 s limit) and requires exit 0. Each step waits at most 30 s and prints `step N ok`.

| Step | Action | Expected |
|---|---|---|
| 1 | Device A opens the page | empty list, no history request |
| 2 | Look up `делать из мухи слона` | `Lookup complete.` |
| 3 | Look up `небывалая фраза` | status contains `unsupported_phrase` |
| 4 | Read the list | failed `небывалая фраза`, completed `делать из мухи слона`; no history request |
| 5 | A signs in as `writer-1` | exchange carries `x-device-token`; server list shows the same two rows and outcomes |
| 6 | Look up `Закручивание гаек` | stored card; three rows, this one first |
| 7 | New device B signs in as `writer-1` | empty before sign-in, then the same three rows |
| 8 | Device C signs in as `writer-2` | empty list |
