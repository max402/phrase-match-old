# phrase-match backend

The local PoC backend: the loopback HTTP API of `docs/plan/poc-plan.md` (§4's
contract, §5's lookup flow), one Spring Boot service over PostgreSQL.

## Clean-checkout development run

Reproducing migrations, the test suites and a fixture-backed lookup from a
bare checkout (#173); the verification record with the commands CI checks
lives in `docs/plan/mvp-backend-verification.md`.

**Prerequisites.** A Temurin JDK 21 — the JVM Gradle runs on targets 21, and
a newer, unsupported `java` on the `PATH` can fail the build before the project
compiles — and a running Docker daemon: the integration suites start PostgreSQL
through Testcontainers, `generateJooq` starts a disposable PostgreSQL, and the
disposable smoke below starts its own Compose project. The smoke also needs
`docker compose`, `curl`, `lsof`, `python3` and `unzip`.

**Build and test.** From this directory, on a clean checkout:

```sh
./gradlew clean test bootJar
```

- `test` runs every suite, including Flyway's named migration tests
  (#146): `CardStoreIntegrationTest`'s `cleanDatabaseInstallsVector`
  (clean install) and
  `vectorMigrationPreservesExistingCardsAndHistory` (upgrade), plus the
  durable lookup job suites (`LookupJobStoreIntegrationTest`,
  `LookupJobWorkerIntegrationTest`, `LookupJobReplayIntegrationTest`,
  `JobResultCommitIntegrationTest`). Their JUnit XML lands under
  `build/test-results/test`, which the CI / Backend job reads to confirm
  the named migration tests executed.
- `bootJar` packages the executable `build/libs/backend-0.1.0.jar`.
- `./gradlew generateJooq` regenerates the jOOQ models from a disposable
  Docker database (below); a separate invocation is not needed, because
  every compile regenerates them first when they are out of date.

**Disposable stack and cleanup.** From the repository root:

```sh
./scripts/poc-smoke.sh
```

The command owns its whole stack: it claims a unique Compose project name,
starts a fresh PostgreSQL and the Boot JAR against it (HTTP 18081, DB 55433;
`PHRASEMATCH_PORT` and `PHRASEMATCH_DB_PORT` override), runs the two-phase
fixture smoke — including a backend restart against the same volume — and
then stops the backend process and removes the Compose project with its
volume, verifying each. Nothing survives a run: no container, network or
volume remains, and no separate cleanup command exists. The run keeps its
logs and one evidence line per phase in a printed run directory; the
evidence format and the observed record are in `docs/plan/poc-acceptance.md`.

**Development mode switches and fixture input.** There is no Spring profile
to activate: every mode is an environment setting `application.yml` binds,
and every demonstrated mode is served entirely from the repository's
curated fixtures with no inference credential.

| Mode | The actual switch | Fixture input |
| --- | --- | --- |
| Default PoC — what `bootRun`, the smoke and every client run | unset; `PHRASEMATCH_DEVELOPMENT_MODE=poc` and `PHRASEMATCH_LOOKUP_MODE=poc` are the defaults, and all five `PHRASEMATCH_LIVE_*` settings unset selects the deterministic fixture provider | the seed fixtures `contract/fixtures/seed/tighten-screws.json` (`Закручивание гаек`) and `contract/fixtures/seed/dirty-laundry.json` (`копаться в грязном белье`), loaded at startup by `SeedCards`, plus the fake-only cold fixture `contract/fixtures/fake/make-mountain.json` (`делать из мухи слона`). A demonstrated lookup is one `POST /api/v1/lookups` request such as `{"phrase":"Закручивание гаек","sourceLanguage":"ru","targetLanguages":["de","en"]}` |
| Reviewed-only (the web slice, #34) | `PHRASEMATCH_LOOKUP_MODE=reviewed-only` | the same seed fixtures: a lookup is answered only from an authored reference card, anything else ends in the coverage error, and the provider is never invoked |
| Shared development deployment (#163) | `PHRASEMATCH_DEVELOPMENT_MODE=shared`, plus a comma-separated `PHRASEMATCH_ADMIN_PRINCIPAL_IDS` list of account principal ids a sign-in returned (Google sign-in needs `PHRASEMATCH_GOOGLE_CLIENT_IDS` configured) | the same fixtures; the direct-correction and unscoped-history routes require an administrator |

## Running

- `docker compose up --wait db` from the repository root starts the local
  PostgreSQL (loopback `127.0.0.1:55432`, credentials matching
  `src/main/resources/application.yml`).
- `./gradlew bootRun` starts the API on `127.0.0.1:8080`.
- `./gradlew test` runs the suites; the integration suites start their own
  PostgreSQL through Testcontainers.

## Database

Every card and lookup history row lives in one local PostgreSQL database. The
compose service in `compose.yaml` provides it; `PHRASEMATCH_DB_URL` overrides
the JDBC URL (default
`jdbc:postgresql://127.0.0.1:55432/phrasematch`), and `PHRASEMATCH_DB_PORT`
moves the compose service's published port. Flyway migrates the schema at
startup (`src/main/resources/db/migration`), so every start either migrates a
blank database or finds its schema current.

### jOOQ model generation

`./gradlew generateJooq` regenerates the jOOQ models of the migrated schema —
package `app.phrasematch.storage.jooq` under `build/generated-src/jooq` —
from a disposable database:

- **Prerequisite: a running Docker daemon.** The task starts the same
  `pgvector/pgvector:1.0.0-pg18` image that `compose.yaml` names, on a random
  loopback port, applies the Flyway migrations from
  `src/main/resources/db/migration` to it, generates the sources, and removes
  the container again — all within the one invocation, on success or failure.
- The generator configuration is separate from the runtime datasource
  properties: it always connects to its own disposable instance's JDBC URL
  and never reads `PHRASEMATCH_DB_URL`, so the environment cannot redirect
  generation at the long-running database.
- The generated root is a main source root, so `compileKotlin`/`compileJava`
  — and everything built on them, `test` included — regenerate the models
  first whenever they are out of date. A clean checkout therefore only needs
  Docker to build.
- The jOOQ and Flyway versions come from the Spring Boot bill of materials
  like every other dependency here; the generator's tool jars live on their
  own `jooqGenerator` configuration and never change with the runtime
  classpath.

### The web slice's separate database

The browser companion slice runs this same backend in reviewed-only mode
(`PHRASEMATCH_LOOKUP_MODE=reviewed-only`, #34): a lookup is answered only
from an authored reference card, and a miss, a generated card, or a corrected
seed ends in the coverage error, so the web slice can be used with clear
coverage limits and never invokes the provider.

Run that backend against its own database, separate from the one the native
PoC clients use — poc-plan §2's "one local workspace per backend/database".
From the repository root, start the web database:

```sh
PHRASEMATCH_DB_PORT=55433 docker compose -p phrasematch-web up -d --wait db
```

The distinct Compose project gives the web database its own volume. Set
`PHRASEMATCH_DB_URL=jdbc:postgresql://127.0.0.1:55433/phrasematch` for the
reviewed-only backend.

## Owner draft attempts

`provider/live/FlashNextDraftAdapter.kt` makes one explicit draft attempt
(#40): a `LookupRequest` in, and either the validated compact draft JSON with
the provenance of the run that produced it, or one failure code. Nothing starts
an attempt by itself — no HTTP route, no `application.yml` setting, and no
ordinary lookup does — so a draft exists only because someone asked for one, and
a draft becomes servable to lookups only after review and a separate catalog
step. Ordinary lookups, the reviewed-only web slice, and the PoC smoke all run
with none of the settings below present.

**The five settings.** An attempt reads exactly these, all of them required:

| Setting | Meaning |
| --- | --- |
| `PHRASEMATCH_DRAFT_BASE_URL` | the endpoint's absolute `http`/`https` URL with an explicit port (1–65535) and no credentials, query, or fragment; `/chat/completions` is appended to its raw path |
| `PHRASEMATCH_DRAFT_MODEL` | the model named in the request body and reported on the draft's provenance |
| `PHRASEMATCH_DRAFT_PROMPT_FILE` | absolute path to the external system prompt: a regular file, strict UTF-8, at most 65,537 bytes |
| `PHRASEMATCH_DRAFT_PROMPT_VERSION` | the prompt's version, reported on the draft's provenance |
| `PHRASEMATCH_DRAFT_API_KEY` | the bearer key, sent as `Authorization: Bearer <key>` |

Any missing, blank, or malformed setting — and an unreadable, non-regular,
blank, or oversized prompt file — is one `DraftConfigurationException` before a
transport exists. Its message is fixed and it carries no cause, so the failure
report names the configuration as wrong without naming which setting was wrong
or what value it held; `DraftConfig`'s string representation says only how many
bytes the prompt is.

**Effective provenance.** An accepted draft reports `runtime=mac-studio` — the
owner's Mac Studio LAN runtime the approved policy names — the configured
`PHRASEMATCH_DRAFT_MODEL`, and the configured `PHRASEMATCH_DRAFT_PROMPT_VERSION`
(what this ticket's example calls `v1`). The prompt text itself reaches the
model and appears in no result.

**Limits, per attempt.** One attempt at a time per OS account, and at most one
`POST` per attempt: redirects are never followed, the connection is direct, the
client has no authenticator, and there is no application-level retry. The
request body is capped at 65,536 UTF-8 bytes and the response body at
1,048,576 bytes (1 MiB); `max_tokens` is 16,000 completion tokens with reasoning
and answer counted together, so reasoning stays on. The whole attempt runs under
one ten-minute budget of elapsed time, measured by subtracting a single
monotonic `System.nanoTime()` reading — taken after admission and before
encoding — from each later reading rather than against an absolute deadline, so
a clock reading near the `Long` ceiling cannot report a fresh budget as spent.

**The lock.** Admission is an exclusive, nonblocking file lock on
`<user.home>/.phrasematch-draft/draft.lock`: the directory is created 0700 and
the file 0600, both owned by this account and never written, and a second
attempt while one is held is refused instead of queued. The lease covers request
encoding, the POST, decoding, and cleanup, and is released when the attempt
returns; a crashed holder costs nothing, because the operating system drops the
lock when the holder's last descriptor closes.

**The codes an attempt can end with.** A failure is its code and nothing else —
no message, no response body, no endpoint, no key, no prompt:

| Code | The attempt ended because |
| --- | --- |
| `INVALID_INPUT` | the submitted lookup request breaks a `POST /lookups` rule; refused before admission, so no lock and no connection |
| `BUSY` | another draft holds the owner's attempt lock |
| `REQUEST_TOO_LARGE` | the encoded body would pass 65,536 UTF-8 bytes |
| `RESPONSE_TOO_LARGE` | the response passed 1,048,576 bytes, so it was never buffered whole |
| `TIMEOUT` | the ten-minute budget was spent before a validated draft could be published |
| `INTERRUPTED` | the calling thread was interrupted; its interrupt flag is set on return |
| `OUTPUT_LIMIT` | the run hit the 16,000-token ceiling, so the answer was truncated |
| `RATE_LIMITED` | the endpoint answered 429 |
| `UNSUPPORTED_PHRASE` | the model's clean "this is not a set phrase" verdict |
| `INVALID_OUTPUT` | the response could not become a draft: malformed, truncated, or refused |
| `UNAVAILABLE` | nothing answered as this endpoint: the connection failed, a status other than 2xx or 429 arrived, the endpoint redirected, or the lock path was unusable |

`backend/src/test/kotlin/app/phrasematch/provider/LiveLookupProviderTest.kt`
runs the adapter against a loopback endpoint and pins each of those outcomes, the
single POST and its headers, both byte caps, the deadline, the lease, and what
may and may not appear in a result.

## The `draft` command

The explicit owner entry point (#90): `draft generate --allow-model` and
`draft approve <id>` are dispatched from the application entry point before
Spring starts, so neither command boots the application context, the database,
or the HTTP server. Every other invocation starts the API exactly as before.

**Generating.** `generate` accepts exactly the `--allow-model` flag — without
it, no model attempt happens — and reads one strict `LookupRequest` JSON
object from stdin under an 8 KiB byte cap:

```sh
./gradlew bootJar
echo '{"phrase":"привет","sourceLanguage":"ru","targetLanguages":["de","en"]}' |
  java -jar build/libs/backend-0.1.0.jar draft generate --allow-model
```

Approval is run the same way, `java -jar build/libs/backend-0.1.0.jar draft approve <id>`; do not use `bootRun`, which does not forward stdin or the exit status.

The request is judged before any queue, configuration, or model work:
malformed JSON, duplicate fields, trailing tokens, invalid UTF-8, unknown
fields, and requests outside the `POST /lookups` rules are all
`invalid_input`, and an unsafe or unusable queue is `queue_error` — each
before the adapter runs, so a refused input never costs a model attempt. The
queue directory comes from `PHRASEMATCH_DRAFT_QUEUE_DIR` (an absolute path
outside the checkout, under your own account's control; the same rules
`DraftReviewQueue` enforces), and it is validated before the adapter is
invoked. On success the store persists the complete artifact under
`pending/<uuid>.json` first, and only then does the command print exactly one
line naming the pending draft:

```json
{"draftId":"…","status":"pending"}
```

**Approving.** `approve <canonical-lowercase-uuid>` calls the queue directly:
it reads no model settings and touches no database, so it works with every
`PHRASEMATCH_DRAFT_*` setting unset. The pending artifact moves byte for byte
to `approved/<id>.json`, and the command prints
`{"draftId":"…","status":"approved"}`. An unknown id is `queue_error`.

**Reviewing the queue.** The queue directory holds every draft as one JSON
artifact: `pending/` for drafts waiting for review, `approved/` for the ones
you promoted, each file a complete `{schemaVersion, draftId, createdAt,
request, card, provenance}` document with owner-only permissions. An
artifact leaves `pending/` only through `draft approve`.

**Exit statuses and redaction.** Success is exit 0 with the one JSON line on
stdout. Every failure writes exactly one code to stderr and leaves stdout
empty: `invalid_usage` or `invalid_input` (exit 2), `invalid_configuration`
(exit 3), a lowercase adapter failure code such as `timeout` or `busy`
(exit 4), or `queue_error` (exit 5). Only those fixed codes reach the
streams — the endpoint, the bearer key, the prompt, and the card text never
appear in the command's output.
