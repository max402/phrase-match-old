#!/usr/bin/env bash
# Disposable automated PoC smoke (poc-plan §7–§8, GH-38).
#
# This file owns the stack; scripts/poc-smoke.py owns what runs against it.
# The sequence here is fixed:
#
#   1. check that the HTTP and DB ports this run wants are free — a port held by
#      anyone else fails the run immediately, and the listener is left exactly
#      where it was found;
#   2. build the backend and select the executable Boot JAR from backend/build/libs;
#   3. take the lock on a compose project name and refuse it when it already owns
#      containers, networks or volumes — free ports say nothing about the data a
#      stopped stack kept — and only then start the project, under a name nothing
#      has used, so its `phrasematch-db` volume is created fresh;
#   4. start the backend against that database with the matching JDBC URL and poll
#      /health with a bounded wait;
#   5. either run the default two phases — phase one, a real restart of the backend
#      process against the same volume, then phase two, which reads the card id and
#      revision phase one left in a temporary state file — or, given a
#      repository-relative scenario, run that script once with the backend URL as
#      its argv[1] in place of both phases;
#   6. audit every captured log against the exit status its run ended with, so a
#      run cannot report a pass the log does not record; and
#   7. tear down: the backend process and the Compose project *this invocation
#      started*, with its volume — never another project, never a listener it did
#      not create. `down -v` and the check that it worked are retried, and Docker's
#      exit status is kept apart from its output, so a service that blinks during
#      teardown is reported as unverified instead of as "no volume remains"; the
#      project lock is released last, after the volume is accounted for.
#
# Usage:  ./scripts/poc-smoke.sh [repository-relative-python-scenario]
#
# A scenario is resolved to a canonical regular file *inside this checkout* and then run
# once with the backend URL as its argv[1]. A path that traverses out of the repository,
# and a link that resolves outside it, are refused before the project name is claimed, the
# ports are probed or the build spends its minutes.
#
# The backend is launched with an allowlisted environment — the OS variables a JVM needs
# and nothing else — with spring.config.location pinned to the packaged
# classpath:/application.yml and the selected port and JDBC URL named on its own command
# line, so neither an inherited SPRING_DATASOURCE_URL nor SPRING_FLYWAY_URL nor
# JAVA_TOOL_OPTIONS can move a disposable run off the database this run created. Both
# launches, the first and the one that follows the restart, go through that path.
#
# Ports default to HTTP 18081 and DB 55433 — the disposable pair, offset from the
# everyday 8080/55432 of poc-plan §7 so this harness can run next to a developer's
# own stack. PHRASEMATCH_PORT and PHRASEMATCH_DB_PORT override them;
# PHRASEMATCH_SMOKE_COMPOSE_PROJECT names the stack, defaulting to a unique name
# per invocation, which is what makes the volume fresh and the teardown precise. A
# name that already owns containers, networks or this project's database volume is
# refused rather than removed, and one invocation at a time may hold a name: a
# second run with the same name fails its lock instead of racing the first for the
# same volume.
#
# A setup failure, a failed scenario, a scenario that passed while its teardown or
# the check that the teardown worked did not, and evidence that disagrees with the
# status that printed it all exit nonzero. The run's logs, backend logs and state
# file are kept in a directory printed at the start and end of the run.

set -euo pipefail

# `pwd -P`: the scenario guard compares the scenario's canonical path against this, and
# a root that still carried a symlinked ancestor would look like an outside path.
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
HTTP_PORT="${PHRASEMATCH_PORT:-18081}"
DB_PORT="${PHRASEMATCH_DB_PORT:-55433}"
PROJECT="${PHRASEMATCH_SMOKE_COMPOSE_PROJECT:-phrasematch-smoke-$(date +%s)-$$}"
BASE_URL="http://127.0.0.1:${HTTP_PORT}"
DB_URL="jdbc:postgresql://127.0.0.1:${DB_PORT}/phrasematch"
COMPOSE_FILE="$REPO_ROOT/compose.yaml"
SCENARIO="${1:-}"

# The disposable stack's own names, and the wall-clock bounds every wait here uses.
# A count of sleeps is not a bound: a JVM that accepts connections but never answers
# /health gets one probe per iteration however long each probe and each sleep takes.
HEALTH_TIMEOUT_SECONDS=90
HEALTH_PROBE_SECONDS=2
STOP_TIMEOUT_SECONDS=30
TEARDOWN_ATTEMPTS=3
TEARDOWN_RETRY_SECONDS=2

# Compose derives both names from the project name, and the volume is the one thing a
# stopped stack keeps while its ports are already free. compose.yaml declares exactly
# one named volume, `phrasematch-db`; the network is compose's own project default.
DB_VOLUME_NAME="phrasematch-db"
DB_NETWORK_NAME="default"

# Everything the preflight and the teardown may touch is initialised before the trap
# is armed, so a failure in the earliest step still runs a cleanup that references
# only set vars.
RUN_DIR=""
BOOT_JAR=""
BACKEND_PID=""
BACKEND_LAUNCHES=0
COMPOSE_STARTED=0
COMPOSE_LOCK=""
COMPOSE_LOCK_HELD=0
STATE_FILE=""
SCENARIO_PATH=""

log() { printf 'poc-smoke: %s\n' "$*"; }
die() { printf 'poc-smoke: error: %s\n' "$*" >&2; exit 1; }

require_tools() {
  local missing=()
  for tool in docker java curl lsof python3 unzip; do
    command -v "$tool" >/dev/null 2>&1 || missing+=("$tool")
  done
  [ "${#missing[@]}" -eq 0 ] || die "this harness needs ${missing[*]}, none of which is on PATH"
  docker compose version >/dev/null 2>&1 || die "docker compose is not available"
}

port_listeners() {
  # The LISTEN sockets on one port, as "command (pid)" — empty when the port is free.
  lsof -nP -iTCP:"$1" -sTCP:LISTEN 2>/dev/null | awk 'NR > 1 {print $1 " (pid " $2 ")"}' | sort -u | paste -sd ', ' -
}

check_port() {
  local listeners
  listeners="$(port_listeners "$1" || true)"
  if [ -n "$listeners" ]; then
    die "port $1 is already served by ${listeners}; this run wants it free and leaves that listener alone"
  fi
}

stop_backend() {
  # Asks the process this script started to exit, then ends it if it would not.
  # Nothing else on the machine is ever sent a signal here.
  local pid="$1" waited=0
  kill -TERM "$pid" 2>/dev/null || return 0
  while kill -0 "$pid" 2>/dev/null && [ "$waited" -lt "$((STOP_TIMEOUT_SECONDS * 2))" ]; do
    sleep 0.5
    waited=$((waited + 1))
  done
  if kill -0 "$pid" 2>/dev/null; then
    log "backend pid $pid ignored SIGTERM after ${STOP_TIMEOUT_SECONDS}s; sending SIGKILL"
    kill -9 "$pid" 2>/dev/null || true
    sleep 0.5
  fi
  wait "$pid" 2>/dev/null || true
}

check_project_name() {
  # The generated default satisfies this on its own; an override has to as well,
  # because the lock path, the expected volume name and the expected network name are
  # all built from the project name, and compose itself refuses anything else.
  case "$PROJECT" in
    [a-z0-9]*) ;;
    *) die "the compose project name must start with a lowercase letter or digit, got '$PROJECT'" ;;
  esac
  case "$PROJECT" in
    *[!a-z0-9_-]*) die "the compose project name may contain only a-z, 0-9, '-' and '_', got '$PROJECT'" ;;
  esac
}

docker_names() {
  # `docker volume ls` / `docker network ls` listing names, optionally by label. `-q` is
  # not the same thing across kinds — it prints ids for networks — and every comparison
  # below, including the exact volume and network names, is by name.
  local kind="$1" filter="${2:-}"
  if [ -n "$filter" ]; then
    docker "$kind" ls --format '{{.Name}}' --filter "$filter" 2>/dev/null
  else
    docker "$kind" ls --format '{{.Name}}' 2>/dev/null
  fi
}

project_resources() {
  # Every Docker resource still owned by $PROJECT, as one line, or nothing at all.
  # The exit status is the answer that matters, so the three cases stay apart: 0 when
  # Docker answered and the name is free, 1 when it answered and named what is there,
  # 2 when Docker refused to answer at all — which is not the same as answering "none",
  # both in the preflight and in the teardown check.
  #
  # The label filter is what compose writes on everything it creates. The two exact
  # names are checked as well because data can outlive its labels: a stack whose
  # containers were removed by hand keeps ${PROJECT}_${DB_VOLUME_NAME}, and that volume
  # is still somebody's database even though nothing labels it now.
  local found="" listings listings_one kind name listed
  for kind in volume network; do
    listings="$(docker_names "$kind" "label=com.docker.compose.project=${PROJECT}")" || return 2
    if [ -n "$listings" ]; then
      listings_one="$(printf '%s\n' "$listings" | paste -sd ', ' -)"
      found="${found:+${found}; }${kind} ${listings_one}"
    fi
  done
  # `docker ps` has no `ls` subcommand for the helper above to wrap, so its name template
  # goes on the command itself: an id alone would make the refusal unreadable.
  listings="$(docker ps -a --filter "label=com.docker.compose.project=${PROJECT}" --format '{{.Names}}' 2>/dev/null)" || return 2
  if [ -n "$listings" ]; then
    listings_one="$(printf '%s\n' "$listings" | paste -sd ', ' -)"
    found="${found:+${found}; }container ${listings_one}"
  fi
  for listed in "volume ${PROJECT}_${DB_VOLUME_NAME}" "network ${PROJECT}_${DB_NETWORK_NAME}"; do
    kind="${listed%% *}"
    name="${listed#* }"
    # The label filter above already names this resource when it still carries labels;
    # reporting it twice would only make the refusal and the cleanup log harder to read.
    case "$found" in
      *"$name"*) continue ;;
    esac
    listings="$(docker_names "$kind")" || return 2
    if printf '%s\n' "$listings" | grep -qxF "$name"; then
      found="${found:+${found}; }${kind} ${name}"
    fi
  done
  if [ -n "$found" ]; then
    printf '%s' "$found"
    return 1
  fi
  return 0
}

acquire_project_lock() {
  # The preflight and the teardown are one critical section. Without a lock two
  # invocations naming the same project could both pass the preflight — the second
  # seeing nothing, because the first has created nothing yet — and then share one
  # volume and race each other's teardown. mkdir is the atomic test-and-set here.
  # A run killed by a signal it never caught leaves the directory behind, and the
  # message says who appears to hold it.
  COMPOSE_LOCK="/tmp/poc-smoke-project-${PROJECT}.lock"
  local holder=""
  if ! mkdir "$COMPOSE_LOCK" 2>/dev/null; then
    [ -f "$COMPOSE_LOCK/pid" ] && holder=" held by pid $(head -n 1 "$COMPOSE_LOCK/pid" 2>/dev/null || true)"
    die "compose project $PROJECT is already claimed by another smoke run (lock $COMPOSE_LOCK${holder}); remove that directory only when no run with this name is still going"
  fi
  COMPOSE_LOCK_HELD=1
  printf '%s\n' "$$" >"$COMPOSE_LOCK/pid"
  log "claimed compose project $PROJECT (lock $COMPOSE_LOCK)"
}

preflight_project() {
  # Nothing here belongs to this run yet, so nothing here may be removed: a saved
  # PHRASEMATCH_SMOKE_COMPOSE_PROJECT can name a stopped stack whose volume still
  # holds a database, and both smoke ports being free says nothing about it. The
  # run's fresh volume comes from this refusal, not from a `down -v` over a stack
  # this invocation did not start.
  local resources rc=0
  resources="$(project_resources)" || rc=$?
  if [ "$rc" -eq 0 ]; then
    log "compose project $PROJECT owns no container, network or volume; its volume will be created fresh"
    return 0
  fi
  if [ "$rc" -eq 1 ]; then
    die "compose project $PROJECT already owns ${resources}; this run removes only what it created — unset PHRASEMATCH_SMOKE_COMPOSE_PROJECT or pick a name nothing owns (compose would name this project's volume ${PROJECT}_${DB_VOLUME_NAME})"
  fi
  die "docker did not answer while checking compose project $PROJECT; refusing to start a stack whose state is unknown"
}

teardown_compose() {
  # One attempt is not a teardown: removing the project and proving it is gone both
  # talk to the same Docker service that can be briefly unavailable right after a
  # scenario fails. Each attempt keeps compose's exit status apart from its output,
  # and only a query that actually answered may report the project clean.
  local attempt=1 status=0 out="" remaining="" rc=0
  while :; do
    log "cleanup: attempt $attempt of $TEARDOWN_ATTEMPTS: compose -p $PROJECT down -v --remove-orphans"
    status=0
    out="$(docker compose -p "$PROJECT" -f "$COMPOSE_FILE" down -v --remove-orphans 2>&1)" || status=$?
    [ -n "$out" ] && printf '%s\n' "$out" | sed 's/^/poc-smoke: cleanup: /'
    if [ "$status" -ne 0 ]; then
      log "cleanup: compose down for project $PROJECT exited $status"
    fi
    rc=0
    remaining="$(project_resources)" || rc=$?
    if [ "$rc" -eq 0 ]; then
      log "cleanup: no container, network or volume remains for project $PROJECT"
      return 0
    fi
    if [ "$rc" -eq 1 ]; then
      log "cleanup: project $PROJECT still holds ${remaining}"
    else
      log "cleanup: docker did not answer while checking project $PROJECT, so its contents are unverified"
    fi
    if [ "$attempt" -ge "$TEARDOWN_ATTEMPTS" ]; then
      break
    fi
    attempt=$((attempt + 1))
    sleep "$TEARDOWN_RETRY_SECONDS"
  done
  log "cleanup: project $PROJECT is not verified clean after $TEARDOWN_ATTEMPTS attempts"
  return 1
}

release_project_lock() {
  # Last, after the volume is accounted for, so a second run naming the same project
  # cannot pass its preflight while this one is still taking the stack down.
  [ "$COMPOSE_LOCK_HELD" = 1 ] || return 0
  COMPOSE_LOCK_HELD=0
  rm -f "$COMPOSE_LOCK/pid" 2>/dev/null || true
  if ! rmdir "$COMPOSE_LOCK" 2>/dev/null; then
    log "cleanup: could not remove the project lock $COMPOSE_LOCK"
    return 1
  fi
  return 0
}

cleanup() {
  # $? is the scenario's verdict and must be the first thing read here: everything
  # below overwrites it, and a cleanup failure may neither turn a failed scenario into
  # a pass nor hide which of the two went wrong.
  local scenario_status=$?
  local cleanup_status=0
  if [ -n "$BACKEND_PID" ]; then
    stop_backend "$BACKEND_PID" || true
    if kill -0 "$BACKEND_PID" 2>/dev/null; then
      log "cleanup: backend pid $BACKEND_PID is still running"
      cleanup_status=1
    else
      log "cleanup: backend pid $BACKEND_PID started by this invocation is stopped"
    fi
    BACKEND_PID=""
  fi
  if [ "$COMPOSE_STARTED" = 1 ]; then
    log "cleanup: removing Compose project $PROJECT and its volumes"
    teardown_compose || cleanup_status=1
    COMPOSE_STARTED=0
  fi
  release_project_lock || cleanup_status=1
  if [ "$scenario_status" -ne 0 ]; then
    if [ "$cleanup_status" -ne 0 ]; then
      log "cleanup: this run failed its scenario *and* its cleanup; reporting the scenario's exit status $scenario_status"
    fi
    exit "$scenario_status"
  fi
  if [ "$cleanup_status" -ne 0 ]; then
    log "the scenario passed but its cleanup did not: a backend process or a project volume may still be behind $PROJECT"
    exit 1
  fi
}
trap cleanup EXIT

require_scenario_inside_repository() {
  # The argument's own path is only a name: `../other/probe.py` is relative yet leaves the
  # checkout, and a link inside it can resolve anywhere on the disk. Both spellings would
  # make this run execute a file from outside the repository the ticket documents its
  # scenarios as belonging to, so the candidate is resolved to its canonical self first —
  # every directory component through `cd -P`/`pwd -P`, and the file itself through
  # readlink — and only a canonical path under the canonical $REPO_ROOT is accepted.
  #
  # Prints the validated path and returns 1 when $SCENARIO names nothing runnable here.
  local dir name candidate target link_dir resolved guard=0
  dir="${SCENARIO%/*}"
  name="${SCENARIO##*/}"
  if [ "$dir" = "$SCENARIO" ]; then dir="."; fi
  candidate="$(cd -P "$REPO_ROOT/$dir" 2>/dev/null && pwd -P)" || {
    printf 'poc-smoke: error: scenario %s not found in this repository\n' "$SCENARIO" >&2
    return 1
  }
  candidate="$candidate/$name"
  # A link target is a path too, and it can carry `..` or be absolute: the target's own
  # directory is resolved physically before its basename is put back on it, so `$candidate`
  # stays canonical at every step and a link whose target reads its way back out of the
  # checkout is caught by the containment test below rather than looking like it passed.
  while [ -L "$candidate" ]; do
    guard=$((guard + 1))
    [ "$guard" -le 20 ] || {
      printf 'poc-smoke: error: the scenario link %s loops\n' "$SCENARIO" >&2
      return 1
    }
    target="$(readlink "$candidate")" || {
      printf 'poc-smoke: error: could not resolve the scenario link %s\n' "$SCENARIO" >&2
      return 1
    }
    if [ "${target#/}" = "$target" ]; then
      link_dir="$(cd -P "$(dirname "$candidate")" 2>/dev/null && pwd -P)" || {
        printf 'poc-smoke: error: could not resolve the scenario link %s\n' "$SCENARIO" >&2
        return 1
      }
      target="$link_dir/$target"
    fi
    resolved="$(cd -P "$(dirname "$target")" 2>/dev/null && pwd -P)" || {
      printf 'poc-smoke: error: scenario %s names a link whose target directory does not exist\n' "$SCENARIO" >&2
      return 1
    }
    candidate="$resolved/$(basename "$target")"
  done
  case "$candidate" in
    "$REPO_ROOT"/*) ;;
    *)
      printf 'poc-smoke: error: scenario %s resolves to %s, outside this repository (%s); the scenario must be a repository-relative path that stays inside the checkout\n' \
        "$SCENARIO" "$candidate" "$REPO_ROOT" >&2
      return 1
      ;;
  esac
  [ -f "$candidate" ] || {
    printf 'poc-smoke: error: scenario %s not found in this repository\n' "$SCENARIO" >&2
    return 1
  }
  printf '%s' "$candidate"
}

check_scenario_argument() {
  # A nonzero return here ends the run the same way `die` does: main calls this plainly,
  # so `set -e` stops it, and it is called before the project lock, the port probes and
  # the build — a rejected argument claims nothing and removes nothing.
  case "$SCENARIO" in
    "") return 0 ;;
    /*) die "the scenario must be repository-relative, got $SCENARIO" ;;
  esac
  SCENARIO_PATH="$(require_scenario_inside_repository)" || return 1
}

build_backend_jar() {
  log "building the backend Boot JAR (backend/gradlew bootJar)"
  (cd "$REPO_ROOT/backend" && ./gradlew bootJar --console=plain) || die "the backend build failed"
  local jar
  while IFS= read -r jar; do
    [ -f "$jar" ] || continue
    case "$jar" in *.original) continue ;; esac
    # The repackaged JAR is the one whose manifest launches through Spring Boot's
    # loader; the plain library jar and the .original copy are not executable.
    if unzip -p "$jar" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' |
      grep -q '^Main-Class: org.springframework.boot.loader'; then
      BOOT_JAR="$jar"
      break
    fi
  done < <(ls -t "$REPO_ROOT/backend/build/libs/"*.jar 2>/dev/null)
  [ -n "$BOOT_JAR" ] || die "bootJar left no executable Boot JAR under backend/build/libs"
  log "launching from $BOOT_JAR"
}

start_compose() {
  # The preflight proved no container, network or volume carries this project name,
  # so the volume compose creates here is a fresh one. Nothing between the preflight
  # and here touches the project: removing a stack this run did not start is what a
  # startup `down -v` used to do to a reused name and its data.
  #
  # COMPOSE_STARTED is set before the up, so a half-created stack is still torn down
  # by this run rather than left for someone else.
  COMPOSE_STARTED=1
  log "starting disposable PostgreSQL: project $PROJECT, host port $DB_PORT"
  PHRASEMATCH_DB_PORT="$DB_PORT" docker compose -p "$PROJECT" -f "$COMPOSE_FILE" up -d --wait db 2>&1 |
    sed 's/^/poc-smoke: compose: /' || die "compose up --wait db failed for project $PROJECT"
}

poll_health() {
  # A wall-clock deadline, not a count of sleeps. Counting iterations made the timeout
  # a floor rather than a bound: a JVM that accepts the connection and then never
  # answers /health got a two-second probe and a half-second sleep per iteration, so
  # the advertised 90s could run out to four or five minutes. Here the deadline is the
  # clock, every probe is capped to the time genuinely left, and the number reported is
  # the number of seconds actually waited.
  local started now remaining budget probes=0 elapsed
  started="$(date +%s)"
  while :; do
    now="$(date +%s)"
    remaining=$((HEALTH_TIMEOUT_SECONDS - (now - started)))
    [ "$remaining" -gt 0 ] || break
    budget="$HEALTH_PROBE_SECONDS"
    [ "$budget" -gt "$remaining" ] && budget="$remaining"
    probes=$((probes + 1))
    if curl -fsS --max-time "$budget" "$BASE_URL/health" >/dev/null 2>&1; then
      lsof -nP -a -p "$BACKEND_PID" -iTCP:"$HTTP_PORT" -sTCP:LISTEN >/dev/null 2>&1 ||
        die "GET $BASE_URL/health answered but backend pid $BACKEND_PID is not listening on port $HTTP_PORT"
      elapsed="$(($(date +%s) - started))"
      log "GET /health answered 200 after ${elapsed}s over ${probes} probes"
      return 0
    fi
    if [ -n "$BACKEND_PID" ] && ! kill -0 "$BACKEND_PID" 2>/dev/null; then
      log "the backend process exited while waiting for GET $BASE_URL/health"
      break
    fi
    sleep 0.5
  done
  elapsed="$(($(date +%s) - started))"
  local logf="$RUN_DIR/backend-${BACKEND_LAUNCHES}.log"
  [ -f "$logf" ] && tail -n 20 "$logf" | sed 's/^/poc-smoke: backend log: /' >&2
  die "the backend never answered GET $BASE_URL/health within ${HEALTH_TIMEOUT_SECONDS}s (waited ${elapsed}s over ${probes} probes; log: $logf)"
}

start_backend() {
  # A Boot JAR takes configuration from the environment it inherits, and a caller's shell
  # can hold Spring settings that would silently move a disposable run off the database
  # this run created: SPRING_DATASOURCE_URL overrides the packaged datasource property
  # outright, SPRING_FLYWAY_URL sends the migrations to another database while this log
  # line still prints the harness's own JDBC URL, SPRING_CONFIG_LOCATION and
  # SPRING_CONFIG_ADDITIONAL_LOCATION replace or add config files, and JAVA_TOOL_OPTIONS,
  # _JAVA_OPTIONS and JDK_JAVA_OPTIONS reach the JVM itself. A stray application.yml in the
  # working directory or in ./config is one of Boot's default search locations too.
  #
  # So the launch runs under `env -i`: nothing inherited, only the OS variables a JVM
  # needs plus the two application variables this harness selects. The rest of what the run
  # depends on is named on the java command line, where a command-line property outranks
  # every environment spelling and every config file: the packaged
  # classpath:/application.yml as the only config file, and the selected port and JDBC URL.
  # Flyway then keeps its packaged default of migrating the datasource it is given, and
  # nothing in the caller's environment can move it or switch it off. Both launches — the
  # first and the one after the restart — come through here.
  BACKEND_LAUNCHES=$((BACKEND_LAUNCHES + 1))
  local logf="$RUN_DIR/backend-${BACKEND_LAUNCHES}.log"
  local name
  local -a java_env=("PATH=$PATH")
  for name in HOME USER LOGNAME SHELL TMPDIR LANG LC_ALL LC_CTYPE TZ JAVA_HOME; do
    if [ -n "${!name-}" ]; then java_env+=("$name=${!name}"); fi
  done
  java_env+=("PHRASEMATCH_PORT=$HTTP_PORT" "PHRASEMATCH_DB_URL=$DB_URL")
  log "backend launch $BACKEND_LAUNCHES: $HTTP_PORT -> $DB_URL (log $logf)"
  # The job worker is enabled for this run only, on the command line where
  # nothing else can move it: the durable lookup job routes admit a job and
  # leave it to a claimed worker to produce its events, and the worker's
  # shipped default is off. Without the claimer an accepted job never
  # terminates, so the Android real-backend acceptance case — which now looks
  # its phrases up through the job routes — would wait out its lookup
  # deadline on an event stream no job ever writes to. The default two phases
  # use the request-tied `POST /api/v1/lookups`, which the running worker
  # never touches: it claims job rows, and that route writes none.
  env -i "${java_env[@]}" java -jar "$BOOT_JAR" \
    --spring.config.location=classpath:/application.yml \
    --server.port="$HTTP_PORT" \
    --spring.datasource.url="$DB_URL" \
    --phrasematch.lookup-worker.enabled=true \
    >"$logf" 2>&1 &
  BACKEND_PID=$!
  poll_health
}

restart_backend() {
  # The restart phase two exists to verify: a different process, the same volume.
  local previous="$BACKEND_PID"
  stop_backend "$previous"
  BACKEND_PID=""
  local waited=0
  while [ -n "$(port_listeners "$HTTP_PORT" || true)" ] && [ "$waited" -lt 40 ]; do
    sleep 0.25
    waited=$((waited + 1))
  done
  [ -z "$(port_listeners "$HTTP_PORT" || true)" ] ||
    die "port $HTTP_PORT is still served after the backend stopped; refusing to start a second backend beside it"
  start_backend
}

run_logged() {
  # Runs one command with its output captured, replays the capture, and audits the
  # capture against the status. A nonzero exit is only trusted when the evidence
  # line records a failed check, and a zero exit only when every check passed.
  local logf="$1"
  shift
  local status=0 audit_status=0
  "$@" >"$logf" 2>&1 || status=$?
  cat "$logf"
  python3 "$REPO_ROOT/scripts/poc-smoke.py" --check-evidence "$logf" --scenario-status "$status" || audit_status=$?
  if [ "$audit_status" -ne 0 ]; then
    die "the run exited $status but its captured evidence does not agree with that claim (log: $logf)"
  fi
  if [ "$status" -ne 0 ]; then
    log "the run exited $status with a recorded failure (log: $logf)"
    exit "$status"
  fi
}

run_default_phases() {
  STATE_FILE="$RUN_DIR/state.json"
  log "phase one against $BASE_URL"
  run_logged "$RUN_DIR/phase-one.log" \
    python3 "$REPO_ROOT/scripts/poc-smoke.py" --phase one --base-url "$BASE_URL" --state "$STATE_FILE"

  log "restarting the backend process against the same database volume"
  restart_backend

  log "phase two against $BASE_URL, reading $STATE_FILE"
  run_logged "$RUN_DIR/phase-two.log" \
    python3 "$REPO_ROOT/scripts/poc-smoke.py" --phase two --base-url "$BASE_URL" --state "$STATE_FILE"
}

run_scenario() {
  # The scenario replaces both default phases and gets the backend URL as argv[1],
  # the same contract scripts/poc-smoke.py documents for its scenario mode. It runs from
  # the canonical path the argument check settled on, not from a re-reading of the
  # argument, so the file that is executed is the one that was validated.
  log "running scenario $SCENARIO ($SCENARIO_PATH) once against $BASE_URL"
  case "$SCENARIO_PATH" in
    *.sh) run_logged "$RUN_DIR/scenario.log" bash "$SCENARIO_PATH" "$BASE_URL" ;;
    *) run_logged "$RUN_DIR/scenario.log" python3 "$SCENARIO_PATH" "$BASE_URL" ;;
  esac
}

main() {
  [ "$#" -le 1 ] || die "usage: ./scripts/poc-smoke.sh [repository-relative-python-scenario]"
  # The argument is checked before the tools are probed: a scenario that resolves outside
  # this checkout is a bad argument, and it is worth refusing before the run has gone
  # looking for Docker, a JDK and a free port.
  check_scenario_argument
  require_tools

  # Claimed before anything is created, and held until the stack is accounted for: the
  # name has to be refused before the build spends its minutes on a stack this run is
  # not allowed to remove, and a second run with the same name must not slip past the
  # same preflight while this one is still using it.
  check_project_name
  # Exported because the check set resets the one generated fixture inside this stack
  # between its cold completion and its interrupted lookup (§6), and it can only name the
  # database it is resetting by the project this harness claimed.
  export PHRASEMATCH_SMOKE_COMPOSE_PROJECT="$PROJECT"
  acquire_project_lock
  preflight_project

  check_port "$HTTP_PORT"
  check_port "$DB_PORT"

  RUN_DIR="$(mktemp -d "${TMPDIR:-/tmp}/poc-smoke.XXXXXX")"
  log "run directory (logs, state file and evidence are kept here): $RUN_DIR"

  build_backend_jar
  start_compose
  start_backend

  if [ -n "$SCENARIO" ]; then
    run_scenario
  else
    run_default_phases
  fi

  log "smoke passed; evidence kept in $RUN_DIR"
}

# Run the harness when this file is executed; define its functions and stop when it is
# sourced. scripts/tests/test_poc_smoke.py sources it to exercise check_scenario_argument
# on its own — a scenario that resolves outside the checkout is a bad argument, and the test
# that pins that must run on a machine with no Docker, no JDK and no free port. Every real
# invocation of this file, including `bash "$SCENARIO_PATH"` for a shell scenario, has
# ${BASH_SOURCE[0]} equal to $0 and runs main.
if [ "${BASH_SOURCE[0]}" = "${0}" ]; then
  main "$@"
fi
