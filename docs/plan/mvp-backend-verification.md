# MVP backend clean-checkout verification

Status: the verification procedure for #173, part of #3. This page names the exact clean-checkout
commands, what the CI / Backend job records from them, and where the evidence goes. The commands
and the disposable stack follow the component CI and the Gradle wrapper; the disposable smoke and
its evidence format are #38's (`scripts/poc-smoke.sh`, recorded in [poc-acceptance.md](poc-acceptance.md));
the reviewed-only instructions of #34 live beside them in [`backend/README.md`](../../backend/README.md).

## Preconditions

- **JDK 21.** The Gradle toolchain targets Java 21 (`backend/build.gradle.kts`), and a newer,
  unsupported default `java` can fail the build before the project compiles. Point `JAVA_HOME`
  and the `PATH` at a Temurin 21 for the build and the launch.
- **Docker.** Three things need it: the integration suites (PostgreSQL through Testcontainers),
  `generateJooq` (its disposable database), and the smoke below (its Compose project).
- **Smoke tools.** The smoke also needs `docker compose`, `curl`, `lsof`, `python3` and `unzip`.

## Clean-checkout commands

From a clean checkout of this repository:

```console
$ cd backend && ./gradlew clean test bootJar
$ ./scripts/poc-smoke.sh
```

`clean test bootJar` is the full verification run: `test` executes every backend suite and
`bootJar` packages `backend/build/libs/backend-0.1.0.jar`, which the smoke then launches. No
separate `generateJooq` invocation is needed — every compile regenerates the jOOQ models from a
disposable Docker database first when they are out of date.

`./scripts/poc-smoke.sh` starts and cleans up its own development stack in one invocation: it
claims a unique Compose project name, starts a fresh PostgreSQL and the Boot JAR against it
(HTTP 18081, DB 55433 by default; `PHRASEMATCH_PORT`, `PHRASEMATCH_DB_PORT` and
`PHRASEMATCH_SMOKE_COMPOSE_PROJECT` override), runs the two-phase fixture smoke — a backend
restart against the same volume included — and then stops the backend process and removes the
Compose project with its volume, verifying each. Its evidence lines and the observed record are
documented in [poc-acceptance.md](poc-acceptance.md).

## What a passing run records

1. **A passing clean Gradle run.** `BUILD SUCCESSFUL` from
   `cd backend && ./gradlew clean test bootJar`, with the JUnit XML of that run under
   `backend/build/test-results/test`.
2. **The named migration tests executed.** #146's two named cases in
   `app.phrasematch.storage.CardStoreIntegrationTest` — `cleanDatabaseInstallsVector` (clean
   install: a blank database migrated by every shipped migration) and
   `vectorMigrationPreservesExistingCardsAndHistory` (upgrade: a database left at V1 brought
   current with its cards and history preserved) — each appear exactly once in that XML,
   executed and passing.
3. **Nonempty durable lookup results.** The durable lookup job suites —
   `LookupJobStoreIntegrationTest`, `LookupJobWorkerIntegrationTest`,
   `LookupJobReplayIntegrationTest`, `JobResultCommitIntegrationTest` — appear in the same fresh
   XML with executed cases, none skipped.
4. **A successful disposable fixture smoke.** `./scripts/poc-smoke.sh` exits 0, each phase's
   evidence line audits consistent with its status, and the run's cleanup is verified.

## What the CI / Backend job records

The job keeps the full Gradle test run (`.github/scripts/run-backend-tests.sh`, unchanged) and
then asserts from the fresh XML it wrote:

- `python3 -m unittest discover -s .github/scripts -p test_check_migration_tests.py -v` — the
  checker's offline cases, one named outcome per case in the job log.
- `python3 .github/scripts/check-migration-tests.py backend/build/test-results/test` — fails
  unless each named migration case above appears exactly once, executed and passing. Gradle
  records a Kotlin method's testcase name with a trailing `()`; the checker strips that suffix
  before matching. An empty results directory, a missing case, or a skipped, failed or duplicated
  case fails the job: a green Gradle step alone does not distinguish a suite that ran from one
  that was filtered out or never executed.

Gradle rewrites `backend/build/test-results/test` on every test task run, so the XML the checker
reads belongs to the run that just finished on that runner.

No separate smoke command is added to the backend job: the deterministic fixture smoke is
already its own selected job, CI / Smoke, which runs `./scripts/poc-smoke.sh` against a fresh
PostgreSQL with the fixture provider — no inference credential — and audits its evidence with
`.github/scripts/report-smoke.py`.

## Evidence

The command output and the check evidence — the clean Gradle run's build result, the checker's
per-case outcomes from the worker's own run of the commands above, and the smoke's exit status
and evidence lines — are attached to the worker's pull request, per the ticket. This page records
the procedure, not any one run's result.