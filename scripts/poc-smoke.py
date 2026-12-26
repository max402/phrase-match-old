#!/usr/bin/env python3
"""The scripted scenarios of the disposable PoC smoke (poc-plan §8, GH-38).

This file is the Python half of `./scripts/poc-smoke.sh`. The shell half owns the
disposable stack — ports, the Compose project and its fresh volume, the Boot JAR,
the backend process, the restart and the cleanup — and this file owns what runs
against a backend that is already listening: the §4 requests, the incremental
reading of the §4 SSE frames, and the assertions that say whether the stack
behaved as the plan requires.

Three invocations, in the order the harness uses them:

    poc-smoke.py http://127.0.0.1:18081
        Scenario mode. `argv[1]` is the backend's base URL — this is the shape a
        custom scenario receives from the harness, so this file is itself a
        runnable scenario. It runs the whole no-restart check set once against
        one fresh database and prints the evidence line. That check set makes one
        §6 fixture-only delete (see the reset note below), so the harness's
        `PHRASEMATCH_SMOKE_COMPOSE_PROJECT` has to name the stack it is run
        against — the harness exports it, and running this file against some other
        backend fails that check instead of writing to a database it does not own.

    poc-smoke.py --phase one --base-url URL --state FILE
    poc-smoke.py --phase two --base-url URL --state FILE
        Default phases. Phase one runs the same check set and then writes the
        card id and revision the harness carries across the backend restart;
        phase two verifies the corrected snapshot against the same database after
        the process has actually been replaced.

    poc-smoke.py --check-evidence FILE --scenario-status N
        Audit of a captured scenario log against the status the scenario exited
        with. It is how the harness refuses a scenario that reported success it
        did not earn, or that never recorded anything at all.

The interruption check needs a cold phrase, and only one phrase is generatable here, so
the cold path is read twice with §6's fixture-only reset between the two reads: first the
uninterrupted `accepted → preview → complete` with `servedFrom: generated` on the fresh
database — which is what proves the cold result really delivered its terminal frame, since
a committed-but-undelivered cold card makes every later read a stored hit — then the
designated card and its linked history are deleted inside the Compose database this harness
owns, so the interrupted lookup starts cold too and §4's two legal recoveries are both still
possible.

Every mode ends by printing one evidence line — `poc-smoke-evidence: {"checks":
[{"name": ...,"outcome":"pass"|"fail"}...]}` — as its last line, so a caller that
only has the captured output can still tell which checks ran and how each ended.
A setup failure or a failed assertion exits nonzero; the harness treats nonzero as
"this run did not verify what it claimed".
"""

from __future__ import annotations

import codecs
import copy
import datetime as datetime_module
import http.client
import json
import os
import re
import socket
import subprocess
import sys
import time
import urllib.parse
import uuid
from pathlib import Path
from typing import Any, Callable, Optional, Sequence

REPO_ROOT = Path(__file__).resolve().parent.parent

# The curated documents are the expected answers. Reading them from the repository
# means a smoke pass says "the backend served these curated cards", not "the
# backend served something that looks plausible".
SEED_TIGHTEN_FIXTURE = REPO_ROOT / "contract" / "fixtures" / "seed" / "tighten-screws.json"
SEED_DIRTY_LAUNDRY_FIXTURE = REPO_ROOT / "contract" / "fixtures" / "seed" / "dirty-laundry.json"
FAKE_GENERATED_FIXTURE = REPO_ROOT / "contract" / "fixtures" / "fake" / "make-mountain.json"

# The corpus §8 names: two seeds, the one phrase the fake provider can generate,
# and a miss the fake reports as unsupported input.
PHRASE_SEED_TIGHTEN = "Закручивание гаек"
PHRASE_SEED_DIRTY_LAUNDRY = "копаться в грязном белье"
PHRASE_FAKE_GENERATED = "делать из мухи слона"
PHRASE_UNSUPPORTED = "кот наплакал"

# The correction phase one saves and the two strings phase two must still find.
# Both are constants so the expected snapshot after a restart is reproducible from
# the file alone, without reading anything back out of the previous run.
EDITED_MEANING = "Corrected by the automated smoke: treating a small problem as if it were huge."
STALE_SAVE_MEANING = "This save carries a superseded If-Match and must never reach the database."

EVIDENCE_MARKER = "poc-smoke-evidence:"

# §6's fixture-only reset, and the one spelling that names the stack it may write to. §6
# removes "only the designated generated fixture card and its linked history … in a
# disposable acceptance database", and the database this run may write to is the one its
# Compose project owns — so the reset is addressed by project name, which the harness
# exports, and it runs inside the service rather than through a route §4 does not define.
COMPOSE_PROJECT_ENV = "PHRASEMATCH_SMOKE_COMPOSE_PROJECT"
COMPOSE_FILE = REPO_ROOT / "compose.yaml"
COMPOSE_DB_SERVICE = "db"
DATABASE_NAME = "phrasematch"
DATABASE_USER = "phrasematch"
RESET_TIMEOUT_SECONDS = 30.0

# §6's twelve-second client budget for one lookup request, and the short bounds on
# the plain JSON routes.
STREAM_DEADLINE_SECONDS = 12.0
REQUEST_TIMEOUT_SECONDS = 5.0
READ_CHUNK_BYTES = 65536

# The client that gives up on an interrupted lookup right after it closes the first
# attempt's socket: the first attempt may still hold the key's generation slot or
# still be writing, and §4 answers that with a *retryable* stream error.
RECOVERY_ATTEMPTS = 20
RECOVERY_RETRY_SECONDS = 0.25

LOOPBACK_HOSTS = frozenset({"127.0.0.1", "localhost", "::1"})
CARD_ID_PATTERN = re.compile(r"^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$")
UTC_TIMESTAMP_PATTERN = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$")
DECIMAL_PATTERN = re.compile(r"^[0-9]+$")
TERMINAL_EVENTS = frozenset({"complete", "lookup_error"})

# The non-breaking space §3 folds away as whitespace. Spelled with chr() so the
# character that makes the normalized-submission check worth running is visible to a
# reader rather than sitting invisibly inside a string.
NON_BREAKING_SPACE = chr(0xA0)

# The exact spelling phase one submits for the first seed: the curated phrase folded to
# lower case and padded with spaces that read as one non-breaking space. §3 keys the
# curated card from it while §5 stores the text as typed. A module constant so the check
# and the unit tests that pin §3's folding rule name the same bytes from one definition.
SEED_TIGHTEN_SUBMISSION = "  " + PHRASE_SEED_TIGHTEN.lower().replace(" ", NON_BREAKING_SPACE) + "  "


class SmokeFailure(Exception):
    """A check's verdict: what the stack did disagrees with the contract."""


def require(condition: bool, message: str) -> None:
    if not condition:
        raise SmokeFailure(message)


def clip(text: str, limit: int = 240) -> str:
    return text if len(text) <= limit else text[: limit - 1] + "…"


def load_fixture(path: Path) -> dict[str, Any]:
    try:
        document = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as failure:
        raise SmokeFailure(f"cannot read the curated fixture {path.relative_to(REPO_ROOT)}: {failure}") from failure
    require(isinstance(document, dict), f"{path.relative_to(REPO_ROOT)} is not a JSON object")
    return document


# --------------------------------------------------------------------------------------
# §4's SSE framing, read incrementally
# --------------------------------------------------------------------------------------


class SseProtocolError(Exception):
    """A stream whose framing or frame payload disagrees with §4."""


class SseEvent:
    """One dispatched §4 frame: its event name and its one JSON object."""

    __slots__ = ("name", "data")

    def __init__(self, name: str, data: dict[str, Any]) -> None:
        self.name = name
        self.data = data

    def __repr__(self) -> str:  # pragma: no cover - diagnostics only
        return f"SseEvent(name={self.name!r}, data={self.data!r})"


class SseParser:
    """§4's frames decoded from an arbitrary byte split.

    The client is fed bytes, never lines: a chunk boundary can land inside a
    multibyte Cyrillic character, inside a field name, or between the two characters
    of a CRLF, and §4 requires the client to cope. Bytes are decoded with an
    incremental UTF-8 decoder for exactly that reason — decoding each chunk on its
    own would corrupt a character that straddles the boundary — and lines are
    released to the frame state machine only once their terminator has actually
    arrived. A bare CR ends a line too, so a CR at the very end of the buffer is not
    a verdict: the next byte decides whether it was CRLF or a lone CR, and the
    parser waits for it instead of guessing.

    Per the frame state machine §4 and the SSE framing rules agree on: a `:` line is
    a comment and is ignored anywhere, `event:` names the next dispatch, consecutive
    `data:` lines join with a newline, `id:`/`retry:` and any field name this
    contract does not define are ignored for forward compatibility, and a blank line
    dispatches. `data:` alone with no field is what §4 never sends, and the
    constructor's `strict` flag says whether that is a protocol error (it is, on the
    real client) or something to keep reading past.
    """

    def __init__(self) -> None:
        self._decoder = codecs.getincrementaldecoder("utf-8")("strict")
        self._buffer = ""
        self._event_name: Optional[str] = None
        self._data_lines: list[str] = []

    def feed(self, chunk: bytes) -> list[SseEvent]:
        """Decode what arrived and dispatch every frame the bytes completed."""
        try:
            self._buffer += self._decoder.decode(chunk)
        except UnicodeDecodeError as failure:
            raise SseProtocolError(f"the stream carries bytes that are not UTF-8: {failure}") from failure

        dispatched: list[SseEvent] = []
        while True:
            line = self._next_line()
            if line is None:
                return dispatched
            self._apply_line(line, dispatched)

    def close(self) -> tuple[list[SseEvent], Optional[str]]:
        """End the stream: dispatch what its last bytes completed, report the rest.

        The pair is `(events, tail)`. A `tail` of `None` means every byte arrived
        inside a dispatched frame — the stream ended exactly where §4 says a terminal
        frame ends. Anything else describes what never made it into a frame: a
        character cut in half by the end of the stream, a partial line, or a frame that
        reached its data but never its dispatching blank line. §4's "EOF before terminal
        is an interrupted lookup" is that value, and a caller that wants a terminal
        frame must not accept it.

        A carriage return is the one terminator still ambiguous at EOF: it might have
        been the first half of a CRLF and no byte can now say which. With the stream
        over, the CR is taken as the terminator it might have been, so a frame its final
        CR closes is dispatched here rather than reported as undelivered — which is why
        this returns events as well as a tail.
        """
        dispatched: list[SseEvent] = []
        tail = ""
        try:
            tail = self._decoder.decode(b"", final=True)
        except UnicodeDecodeError:
            # A character cut in half by the end of the stream: the frame it was part
            # of is as undelivered as a missing blank line.
            tail = "<truncated UTF-8 sequence>"
        self._buffer += tail

        if self._buffer.endswith("\r"):
            line = self._buffer[:-1]
            self._buffer = ""
            self._apply_line(line, dispatched)

        parts: list[str] = []
        if self._data_lines or self._event_name is not None:
            pending = " ".join(self._data_lines) if self._data_lines else ""
            parts.append(f"frame {self._event_name or 'message'} never terminated: {clip(pending)}")
        if self._buffer:
            parts.append(f"partial line: {self._buffer!r}")
        return dispatched, ("; ".join(parts) if parts else None)

    def _next_line(self) -> Optional[str]:
        """Pop one complete line, or `None` while its terminator has not arrived."""
        buffer = self._buffer
        for index, character in enumerate(buffer):
            if character == "\n":
                line = buffer[:index]
                self._buffer = buffer[index + 1 :]
                return line
            if character == "\r":
                if index + 1 == len(buffer):
                    return None
                step = 2 if buffer[index + 1] == "\n" else 1
                line = buffer[:index]
                self._buffer = buffer[index + step :]
                return line
        return None

    def _apply_line(self, line: str, dispatched: list[SseEvent]) -> None:
        if line == "":
            if not self._data_lines:
                # No data means nothing to dispatch (§4 sends a data line with every
                # event); a stray event name is dropped and the next frame starts clean.
                self._event_name = None
                return
            payload = "\n".join(self._data_lines)
            name = self._event_name or "message"
            self._event_name = None
            self._data_lines = []
            dispatched.append(SseEvent(name, self._decode_payload(name, payload)))
            return

        if line.startswith(":"):
            return

        field, separator, value = line.partition(":")
        if separator:
            value = value[1:] if value.startswith(" ") else value
        else:
            value = ""

        if field == "event":
            self._event_name = value
        elif field == "data":
            self._data_lines.append(value)
        # id:, retry: and unknown field names carry nothing this contract reads.

    @staticmethod
    def _decode_payload(name: str, payload: str) -> dict[str, Any]:
        try:
            document = json.loads(payload)
        except ValueError as failure:
            raise SseProtocolError(f"event {name} carries a data line that is not JSON: {clip(payload)}") from failure
        if not isinstance(document, dict):
            raise SseProtocolError(f"event {name} carries {type(document).__name__}, not one JSON object")
        return document


# --------------------------------------------------------------------------------------
# The scenario evidence
# --------------------------------------------------------------------------------------


def format_evidence(records: Sequence[tuple[str, str]]) -> str:
    """Render recorded outcomes as the one evidence line a caller reads back."""
    document = {"checks": [{"name": name, "outcome": outcome} for name, outcome in records]}
    return f"{EVIDENCE_MARKER} {json.dumps(document, ensure_ascii=False, separators=(',', ':'), sort_keys=True)}"


def check_scenario_evidence(captured_output: str, scenario_status: int) -> list[str]:
    """Compare a captured scenario log with the status the scenario exited with.

    The scenario's exit status is its own claim about the run; the evidence line is
    its record of what it observed. Both readings are needed, and this function
    exists to refuse the cases where they disagree or where one of them is missing:

    - no evidence line at all, so nothing records which checks ran;
    - more than one, or an evidence line followed by trailing output — a crash after
      the claim, or a script that printed its verdict twice;
    - a payload that is not the documented object, or a check list that is empty or
      holds an entry that is not a unique `{name, outcome}` pair with `outcome` of
      `pass` or `fail`;
    - exit 0 with a recorded failure, or a nonzero exit whose evidence reports no
      failure, which is a scenario that asserts something the log does not support.

    Returns the problems found; an empty list means the two readings agree.
    """
    lines = [line for line in captured_output.splitlines() if line.strip() != ""]
    marked = [line for line in lines if line.startswith(EVIDENCE_MARKER)]

    if not marked:
        return ["no evidence line was printed, so nothing records which checks the scenario ran"]

    problems: list[str] = []
    if len(marked) > 1:
        problems.append(f"{len(marked)} evidence lines were printed, expected exactly one")
    if lines[-1] not in marked:
        problems.append(f"the last line of output is not the evidence line: {clip(lines[-1])}")

    payload = marked[-1][len(EVIDENCE_MARKER) :].lstrip()
    try:
        document = json.loads(payload)
    except ValueError as failure:
        problems.append(f"the evidence line is not JSON: {failure}")
        return problems

    if not isinstance(document, dict):
        problems.append(f"the evidence document is {type(document).__name__}, not an object with a checks list")
        return problems
    if set(document) != {"checks"}:
        problems.append(f"the evidence document's keys are {sorted(document)}, expected exactly ['checks']")
        return problems

    checks = document["checks"]
    if not isinstance(checks, list):
        problems.append(f"evidence checks is {type(checks).__name__}, not a list")
        return problems

    if not checks:
        problems.append("the scenario recorded no checks, so its evidence proves nothing about the run")
        return problems

    seen: set[str] = set()
    failures: list[str] = []
    readable = True
    for entry in checks:
        if not isinstance(entry, dict) or set(entry) != {"name", "outcome"}:
            keys = sorted(entry) if isinstance(entry, dict) else type(entry).__name__
            problems.append(f"an evidence check entry is {keys}, expected exactly ['name', 'outcome']")
            readable = False
            continue
        name = entry["name"]
        outcome = entry["outcome"]
        if not isinstance(name, str) or name.strip() == "":
            problems.append(f"an evidence check has no usable name: {entry!r}")
            readable = False
            continue
        if outcome not in ("pass", "fail"):
            problems.append(f"check {name} reports outcome {outcome!r}, expected pass or fail")
            readable = False
            continue
        if name in seen:
            problems.append(f"check {name} is reported twice, so its outcome is not a verdict")
            readable = False
            continue
        seen.add(name)
        if outcome == "fail":
            failures.append(name)

    # The status and the record are only comparable once the record is readable; a
    # malformed entry has already been reported and does not also get a verdict.
    if readable:
        if scenario_status == 0 and failures:
            problems.append(f"the scenario exited 0 while {len(failures)} check(s) reported fail: {', '.join(failures)}")
        elif scenario_status != 0 and not failures:
            problems.append(f"the scenario exited {scenario_status} while every check its evidence recorded passed")
    return problems


class EvidenceRecorder:
    """Prints each verdict as it happens and the evidence line at the end."""

    def __init__(self, mode: str) -> None:
        self.mode = mode
        self.records: list[tuple[str, str]] = []

    def note(self, text: str) -> None:
        print(f"{self.mode}: note {text}", flush=True)

    def record(self, name: str, outcome: str, detail: str = "") -> None:
        self.records.append((name, outcome))
        suffix = f" — {detail}" if detail else ""
        print(f"{self.mode}: check {name} outcome={outcome}{suffix}", flush=True)

    def emit(self, ok: bool) -> None:
        print(f"{self.mode}: result={'pass' if ok else 'fail'} checks={len(self.records)}", flush=True)
        print(format_evidence(self.records), flush=True)


# --------------------------------------------------------------------------------------
# The §4 HTTP client
# --------------------------------------------------------------------------------------


class Response:
    __slots__ = ("status", "headers", "document", "text")

    def __init__(self, status: int, headers: dict[str, str], document: Any, text: str) -> None:
        self.status = status
        self.headers = headers
        self.document = document
        self.text = text

    def header(self, name: str) -> Optional[str]:
        return self.headers.get(name.lower())


class StreamReading:
    """One lookup stream read to its end, or to the point it was interrupted."""

    __slots__ = ("events", "tail", "stopped_on")

    def __init__(self, events: list[SseEvent], tail: Optional[str], stopped_on: str) -> None:
        self.events = events
        self.tail = tail
        self.stopped_on = stopped_on

    def names(self) -> list[str]:
        return [event.name for event in self.events]

    def payload(self, name: str) -> dict[str, Any]:
        for event in self.events:
            if event.name == name:
                return event.data
        raise SmokeFailure(f"the stream carried no {name} event, only {self.names()}")


class BackendClient:
    """§4's routes on stdlib `http.client`.

    `http.client` rather than `urllib.request` on purpose: §2 puts this service on
    loopback only, and `urllib` would happily route a loopback request through an
    `http_proxy` from the environment, which is a different server answering the
    smoke. The one request that must not be buffered — the lookup stream — needs
    `read1`, and reading through `urllib`'s wrapper hides it.
    """

    def __init__(self, base_url: str) -> None:
        parts = urllib.parse.urlsplit(base_url)
        if parts.scheme != "http" or parts.hostname is None or parts.port is None or parts.path not in ("", "/"):
            raise SmokeFailure(
                "expected a base URL of the form http://127.0.0.1:<port>, got " + repr(base_url)
            )
        if parts.hostname not in LOOPBACK_HOSTS:
            raise SmokeFailure(
                f"the base URL names {parts.hostname!r}; the smoke talks to the loopback backend only (§2)"
            )
        self.base_url = base_url
        self.host = parts.hostname
        self.port = parts.port

    def _request(
        self,
        method: str,
        path: str,
        *,
        body: Optional[bytes],
        headers: dict[str, str],
        timeout: float,
    ) -> tuple[http.client.HTTPConnection, http.client.HTTPResponse]:
        connection = http.client.HTTPConnection(self.host, self.port, timeout=timeout)
        try:
            connection.request(method, path, body=body, headers=headers)
            return connection, connection.getresponse()
        except Exception:
            connection.close()
            raise

    def request_json(
        self,
        method: str,
        path: str,
        *,
        body: Optional[dict[str, Any]] = None,
        headers: Optional[dict[str, str]] = None,
        timeout: float = REQUEST_TIMEOUT_SECONDS,
    ) -> Response:
        payload = None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
        request_headers = dict(headers or {})
        request_headers.setdefault("Accept", "application/json")
        if payload is not None:
            request_headers["Content-Type"] = "application/json"
        connection, response = self._request(method, path, body=payload, headers=request_headers, timeout=timeout)
        try:
            status = response.status
            received_headers = {name.lower(): value for name, value in response.getheaders()}
            raw = response.read()
        finally:
            connection.close()

        text = raw.decode("utf-8", errors="replace")
        try:
            document = json.loads(text)
        except ValueError:
            document = None
        return Response(status, received_headers, document, text)

    def get_card(self, card_id: str) -> Response:
        return self.request_json("GET", f"/api/v1/cards/{card_id}")

    def lookup(self, phrase: str, *, stop_after: Optional[str] = None) -> StreamReading:
        """POST one lookup and read its frames as they arrive.

        `stop_after` is the interrupted-lookup case §4 describes: the name of an
        event after which the client hangs up without draining the response, so the
        server's next write hits a closed socket. Without it the read runs to the end
        of the response, which is what proves the stream carried *exactly* one
        terminal event rather than one terminal event and a silence the client simply
        stopped watching.
        """
        body = json.dumps(
            {"phrase": phrase, "sourceLanguage": "ru", "targetLanguages": ["de", "en"]},
            ensure_ascii=False,
        ).encode("utf-8")
        headers = {
            "Accept": "text/event-stream",
            "Content-Type": "application/json",
            "Content-Length": str(len(body)),
        }
        deadline = time.monotonic() + STREAM_DEADLINE_SECONDS
        connection, response = self._request(
            "POST", "/api/v1/lookups", body=body, headers=headers, timeout=STREAM_DEADLINE_SECONDS
        )
        try:
            self._require_event_stream(response, phrase)
            parser = SseParser()
            events: list[SseEvent] = []
            stopped_on = "eof"
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    stopped_on = "deadline"
                    break
                if connection.sock is not None:
                    connection.sock.settimeout(remaining)
                try:
                    chunk = response.read1(READ_CHUNK_BYTES)
                except (TimeoutError, socket.timeout):
                    stopped_on = "deadline"
                    break
                if not chunk:
                    break
                fresh = parser.feed(chunk)
                events.extend(fresh)
                if stop_after is not None and any(event.name == stop_after for event in fresh):
                    stopped_on = stop_after
                    break
            dispatched_at_end, tail = parser.close()
            events.extend(dispatched_at_end)
            return StreamReading(events, tail, stopped_on)
        finally:
            # Closing here is the interruption: an aborted read leaves the response
            # unread, and the connection close is what §4's broken transport means.
            connection.close()

    @staticmethod
    def _require_event_stream(response: http.client.HTTPResponse, phrase: str) -> None:
        if response.status != 200:
            body = response.read().decode("utf-8", errors="replace")
            raise SmokeFailure(
                f"POST /api/v1/lookups for {phrase!r} answered {response.status} before the stream: {clip(body)}"
            )
        content_type = response.getheader("Content-Type") or ""
        if not content_type.lower().startswith("text/event-stream"):
            raise SmokeFailure(f"the lookup response is {content_type!r}, not text/event-stream (§4)")
        cache_control = (response.getheader("Cache-Control") or "").lower()
        if "no-cache" not in cache_control:
            raise SmokeFailure(f"the lookup stream is missing §4's no-cache headers, got {cache_control!r}")


# --------------------------------------------------------------------------------------
# §3 and §4 shape checks
# --------------------------------------------------------------------------------------


def is_text(value: Any) -> bool:
    return isinstance(value, str) and value.strip() != "" and not any(ord(character) < 32 for character in value)


def parse_card_id(value: Any) -> str:
    require(isinstance(value, str) and CARD_ID_PATTERN.match(value) is not None, f"{value!r} is not a canonical UUID string")
    require(str(uuid.UUID(value)) == value, f"{value!r} is not a canonical UUID string")
    return value


def parse_utc_timestamp(value: Any, context: str) -> str:
    require(isinstance(value, str) and UTC_TIMESTAMP_PATTERN.match(value) is not None, f"{context} is not an RFC 3339 UTC timestamp with Z: {value!r}")
    try:
        datetime_module.datetime.strptime(value, "%Y-%m-%dT%H:%M:%S.%fZ" if "." in value else "%Y-%m-%dT%H:%M:%SZ")
    except ValueError as failure:
        raise SmokeFailure(f"{context} is not a real UTC timestamp: {failure}") from failure
    return value


def require_valid_content(content: Any, context: str) -> None:
    """§3's card content, field by field.

    A generated card is written and read back through JSONB, so this is also the
    "nothing partially saved" test: every required field is present, every note is a
    real string, and both targets carry their ranked variants.
    """
    require(isinstance(content, dict), f"{context}: content is {type(content).__name__}, not an object")
    require(
        set(content) == {"source", "meaning", "targets", "usageNotes", "origin"},
        f"{context}: content fields are {sorted(content)}, expected ['meaning', 'origin', 'source', 'targets', 'usageNotes']",
    )

    source = content["source"]
    require(isinstance(source, dict) and set(source) == {"phrase", "language"}, f"{context}: source is {source!r}")
    require(is_text(source["phrase"]), f"{context}: source.phrase is {source['phrase']!r}")
    require(source["language"] == "ru", f"{context}: source.language is {source['language']!r}, expected 'ru'")
    require(is_text(content["meaning"]), f"{context}: meaning is {content['meaning']!r}")

    targets = content["targets"]
    require(isinstance(targets, list) and len(targets) == 2, f"{context}: targets is {targets!r}")
    for index, expected_language in enumerate(("de", "en")):
        target = targets[index]
        require(
            isinstance(target, dict) and set(target) == {"language", "variants", "warnings"},
            f"{context}: targets[{index}] fields are {sorted(target) if isinstance(target, dict) else target!r}",
        )
        require(
            target["language"] == expected_language,
            f"{context}: targets[{index}].language is {target['language']!r}, expected {expected_language!r}",
        )
        variants = target["variants"]
        require(
            isinstance(variants, list) and 1 <= len(variants) <= 3,
            f"{context}: targets[{index}] carries {variants!r}, expected 1 to 3 ranked variants",
        )
        for variant_index, variant in enumerate(variants):
            require(
                isinstance(variant, dict) and set(variant) == {"phrase", "register", "closenessNote", "example"},
                f"{context}: targets[{index}].variants[{variant_index}] fields are "
                f"{sorted(variant) if isinstance(variant, dict) else variant!r}",
            )
            for field in ("phrase", "register", "closenessNote", "example"):
                require(is_text(variant[field]), f"{context}: targets[{index}].variants[{variant_index}].{field} is {variant[field]!r}")
        warnings = target["warnings"]
        require(isinstance(warnings, list) and len(warnings) <= 3, f"{context}: targets[{index}].warnings is {warnings!r}")
        for warning_index, warning in enumerate(warnings):
            require(
                isinstance(warning, dict) and set(warning) == {"phrase", "note"},
                f"{context}: targets[{index}].warnings[{warning_index}] fields are "
                f"{sorted(warning) if isinstance(warning, dict) else warning!r}",
            )
            require(is_text(warning["phrase"]) and is_text(warning["note"]), f"{context}: targets[{index}].warnings[{warning_index}] is {warning!r}")

    usage_notes = content["usageNotes"]
    require(isinstance(usage_notes, list) and len(usage_notes) <= 4, f"{context}: usageNotes is {usage_notes!r}")
    for note_index, note in enumerate(usage_notes):
        require(is_text(note), f"{context}: usageNotes[{note_index}] is {note!r}")

    origin = content["origin"]
    require(isinstance(origin, dict) and set(origin) == {"status", "note"}, f"{context}: origin is {origin!r}")
    require(origin["status"] in ("imagery", "unknown"), f"{context}: origin.status is {origin['status']!r}")
    require(is_text(origin["note"]), f"{context}: origin.note is {origin['note']!r}")


def require_valid_card(card: Any, context: str) -> dict[str, Any]:
    """§3's `Card` envelope: `{id, revision, updatedAt, provenance, content}`."""
    require(isinstance(card, dict), f"{context}: card is {type(card).__name__}, not an object")
    require(
        set(card) == {"id", "revision", "updatedAt", "provenance", "content"},
        f"{context}: card fields are {sorted(card)}, expected ['content', 'id', 'provenance', 'revision', 'updatedAt']",
    )
    parse_card_id(card["id"])
    revision = card["revision"]
    require(isinstance(revision, int) and not isinstance(revision, bool) and revision >= 1, f"{context}: revision is {revision!r}")
    parse_utc_timestamp(card["updatedAt"], f"{context}: updatedAt")

    provenance = card["provenance"]
    require(isinstance(provenance, dict), f"{context}: provenance is {provenance!r}")
    if provenance.get("origin") == "seed":
        require(set(provenance) == {"origin"}, f"{context}: seed provenance carries {sorted(provenance)}")
    else:
        require(
            set(provenance) == {"origin", "provider", "model", "promptVersion"} and provenance["origin"] == "generated",
            f"{context}: provenance is {provenance!r}, expected seed or generated with its provider, model and prompt version",
        )
        for field in ("provider", "model", "promptVersion"):
            require(is_text(provenance[field]), f"{context}: provenance.{field} is {provenance[field]!r}")

    require_valid_content(card["content"], context)
    return card


def require_valid_preview(preview: Any) -> dict[str, Any]:
    """§4's first useful content: a meaning, one target, and one ranked variant."""
    require(isinstance(preview, dict), f"preview is {type(preview).__name__}, not an object")
    require(
        set(preview) == {"meaning", "language", "variant"},
        f"preview fields are {sorted(preview)}, expected ['language', 'meaning', 'variant']",
    )
    require(is_text(preview["meaning"]), f"preview meaning is {preview['meaning']!r}")
    require(preview["language"] == "de", f"preview language is {preview['language']!r}, expected 'de'")
    variant = preview["variant"]
    require(isinstance(variant, dict) and set(variant) == {"phrase", "register", "closenessNote", "example"}, f"preview variant fields are {sorted(variant) if isinstance(variant, dict) else variant!r}")
    for field in ("phrase", "register", "closenessNote", "example"):
        require(is_text(variant[field]), f"preview variant {field} is {variant[field]!r}")
    return preview


def require_error_envelope(envelope: Any, context: str) -> dict[str, Any]:
    require(isinstance(envelope, dict), f"{context}: the error body is {clip(repr(envelope))}")
    require(
        set(envelope) == {"code", "message", "retryable"},
        f"{context}: error fields are {sorted(envelope)}, expected ['code', 'message', 'retryable']",
    )
    require(is_text(envelope["code"]), f"{context}: error code is {envelope['code']!r}")
    require(is_text(envelope["message"]), f"{context}: error message is {envelope['message']!r}")
    require(isinstance(envelope["retryable"], bool), f"{context}: error retryable is {envelope['retryable']!r}")
    return envelope


# --------------------------------------------------------------------------------------
# §6's fixture-only reset
# --------------------------------------------------------------------------------------


def fixture_reset_sql(card_id: str) -> str:
    """The reset as SQL: the designated card, and only the history linked to it.

    The id comes from this run's own cold lookup and is required to be a canonical UUID
    before it is interpolated, so each statement can name at most one row; `origin =
    'generated'` is what keeps even that one row from being an authored reference card. The
    history rows go first so the delete does not depend on §5's cascade, which matters here
    because "and its linked history" is part of what §6 asks for, not a detail of the
    schema that happens to provide it.
    """
    parse_card_id(card_id)
    return (
        f"DELETE FROM lookup_history WHERE card_id = '{card_id}'; "
        f"DELETE FROM card_documents WHERE id = '{card_id}' AND origin = 'generated'"
    )


def fixture_reset_command(project: str, card_id: str) -> list[str]:
    """psql inside the owned Compose service: the host port and URL never enter here.

    `exec -p <project>` reaches the container of the project named on this command line,
    which is the only database this run is allowed to write to, and `ON_ERROR_STOP` turns a
    refused statement into a nonzero exit instead of a warning psql shrugs off. The
    credentials are the compose service's own fixed local workspace user, over the
    container's socket — the same identity the backend's datasource uses.
    """
    return [
        "docker", "compose", "-p", project, "-f", str(COMPOSE_FILE),
        "exec", "-T", COMPOSE_DB_SERVICE,
        "psql", "-v", "ON_ERROR_STOP=1", "-q", "-U", DATABASE_USER, "-d", DATABASE_NAME,
        "-c", fixture_reset_sql(card_id),
    ]


def run_fixture_reset(project: str, card_id: str) -> None:
    """Run the reset, and report whatever docker or the database answered badly."""
    try:
        completed = subprocess.run(
            fixture_reset_command(project, card_id), capture_output=True, text=True, timeout=RESET_TIMEOUT_SECONDS
        )
    except FileNotFoundError as failure:
        raise SmokeFailure(f"the fixture-only reset could not run docker: {failure}") from failure
    except subprocess.TimeoutExpired:
        # Bounded like every other wait here: a container that is stopping, or a database
        # that is not answering, cannot hold the smoke open indefinitely.
        raise SmokeFailure(f"the fixture-only reset for card {card_id} did not answer within {RESET_TIMEOUT_SECONDS}s")
    if completed.returncode != 0:
        # One line, because the verdict this failure becomes is one line of the scenario's
        # captured evidence: docker and psql write their complaints across as many lines as
        # they like, and the evidence line still has to be the last thing in the log.
        detail = clip(" ".join((completed.stderr or completed.stdout).split()))
        raise SmokeFailure(f"the fixture-only reset for card {card_id} exited {completed.returncode}: {detail}")


# --------------------------------------------------------------------------------------
# The scenarios
# --------------------------------------------------------------------------------------


class Smoke:
    """The checks, run against a backend the harness has already started."""

    def __init__(self, base_url: str) -> None:
        self.client = BackendClient(base_url)
        self.fake_generated = load_fixture(FAKE_GENERATED_FIXTURE)
        self.edited_content = self.expected_edited_content()
        # The reset is a subprocess rather than a request, so it is one attribute away
        # from a canned runner in the unit tests.
        self.reset_runner = run_fixture_reset
        self.state_path: Optional[Path] = None
        self.generated_card_id: Optional[str] = None
        self.edited_revision: Optional[int] = None
        self.seed_tighten_card_id: Optional[str] = None

    def expected_edited_content(self) -> dict[str, Any]:
        """The generated card with the one correction phase one saves.

        Derived from the same fixture the fake provider replays, so the PUT body
        carries the stored card's source verbatim and the fixed de/en target
        structure — §3's rules for an edit — while the text a writer would actually
        correct is the only thing that differs.
        """
        edited = copy.deepcopy(self.fake_generated)
        edited["meaning"] = EDITED_MEANING
        return edited

    # -- phase one --

    def phase_one_checks(self) -> tuple[tuple[str, Callable[[], None]], ...]:
        return (
            ("health-ok", self.check_health),
            ("seed-hit-tighten-screws", self.check_seed_hit_tighten_screws),
            ("seed-hit-tighten-screws-normalized", self.check_seed_hit_tighten_screws_normalized),
            ("seed-hit-dirty-laundry", self.check_seed_hit_dirty_laundry),
            ("unsupported-phrase", self.check_unsupported_phrase),
            ("cold-generated-completion", self.check_cold_generated_completion),
            ("cold-fixture-reset", self.check_cold_fixture_reset),
            ("interrupted-stream-abort", self.check_interrupted_stream_abort),
            ("interrupted-stream-recovery", self.check_interrupted_stream_recovery),
            ("generated-card-snapshot", self.check_generated_card_snapshot),
            ("repeat-hit-is-stored", self.check_repeat_hit_is_stored),
            ("history-unauthenticated-401", self.check_history_unauthenticated),
            ("edit-saves-revision-2", self.check_edit_saves_revision_2),
            ("stale-edit-rejected-412", self.check_stale_edit_rejected),
        )

    # -- phase two, after the backend process has been replaced --

    def phase_two_checks(self) -> tuple[tuple[str, Callable[[], None]], ...]:
        return (
            ("health-ok", self.check_health),
            ("restart-state-file", self.check_restart_state_file),
            ("corrected-card-after-restart", self.check_corrected_card_after_restart),
            ("corrected-card-served-from-storage", self.check_corrected_card_served_from_storage),
            ("seeds-still-served-after-restart", self.check_seeds_still_served_after_restart),
            ("unsupported-phrase-still-unsupported", self.check_unsupported_phrase_still_unsupported),
        )

    # -- shared --

    def check_health(self) -> None:
        response = self.client.request_json("GET", "/health")
        require(response.status == 200, f"/health answered {response.status}")
        require(response.document == {"status": "ok"}, f"/health body is {clip(response.text)}")

    def check_unsupported_phrase(self) -> None:
        """A miss the fake reports as unsupported input is a typed failure, not a card."""
        reading = self.client.lookup(PHRASE_UNSUPPORTED)
        require(
            reading.names() == ["accepted", "lookup_error"],
            f"the unsupported lookup carried {reading.names()}, expected ['accepted', 'lookup_error']",
        )
        require(reading.tail is None, f"the unsupported stream ended incomplete: {reading.tail}")
        error = require_error_envelope(reading.payload("lookup_error"), "the unsupported lookup")
        require(error["code"] == "unsupported_phrase", f"the unsupported lookup reported {error['code']!r}")
        require(error["retryable"] is False, f"unsupported_phrase must be non-retryable, got {error!r}")
        require(not any(ord(character) < 32 for character in error["message"]), f"the error message is not a single line: {error['message']!r}")

    def check_unsupported_phrase_still_unsupported(self) -> None:
        """Restarting changes nothing about input the provider cannot serve."""
        self.check_unsupported_phrase()

    def _check_seed_hit(self, phrase: str, fixture_path: Path, label: str) -> dict[str, Any]:
        """A seed answers from storage, byte-for-byte the curated fixture."""
        fixture = load_fixture(fixture_path)
        reading = self.client.lookup(phrase)
        require(
            reading.names() == ["accepted", "complete"],
            f"{label}: the seed lookup carried {reading.names()}, expected ['accepted', 'complete'] with no preview",
        )
        require(reading.tail is None, f"{label}: the seed stream ended incomplete: {reading.tail}")
        complete = reading.payload("complete")
        require(set(complete) == {"card", "servedFrom"}, f"{label}: complete fields are {sorted(complete)}")
        require(complete["servedFrom"] == "stored", f"{label}: the seed was served from {complete['servedFrom']!r}, expected 'stored'")
        card = require_valid_card(complete["card"], label)
        require(card["revision"] == 1, f"{label}: the seed card is at revision {card['revision']}, expected 1")
        require(card["provenance"] == {"origin": "seed"}, f"{label}: seed provenance is {card['provenance']!r}")
        require(
            card["content"] == fixture,
            f"{label}: the served content differs from the curated fixture {fixture_path.relative_to(REPO_ROOT)}",
        )
        return card

    def check_seed_hit_tighten_screws(self) -> None:
        card = self._check_seed_hit(PHRASE_SEED_TIGHTEN, SEED_TIGHTEN_FIXTURE, "seed tighten-the-screws")
        self.seed_tighten_card_id = parse_card_id(card["id"])

    def check_seed_hit_tighten_screws_normalized(self) -> None:
        """§3's canonical key end to end: the lowercased form serves the same card.

        §3 normalizes by case folding and whitespace collapsing while keeping the
        display form, so this is the lookup path's own proof of the rule: the
        padded lowercase spelling keys the same curated card the curated spelling
        does.
        """
        require(self.seed_tighten_card_id is not None, "the curated-spelling seed lookup did not record a card id")
        submitted = SEED_TIGHTEN_SUBMISSION
        reading = self.client.lookup(submitted)
        require(
            reading.names() == ["accepted", "complete"],
            f"the padded lowercase seed lookup carried {reading.names()}",
        )
        complete = reading.payload("complete")
        require(complete["servedFrom"] == "stored", f"the padded lowercase seed was served from {complete['servedFrom']!r}")
        card = require_valid_card(complete["card"], "padded lowercase seed tighten-the-screws")
        require(
            card["id"] == self.seed_tighten_card_id,
            f"the padded lowercase form served {card['id']!r}, expected the same card as the curated spelling ({self.seed_tighten_card_id})",
        )
        require(card["content"] == load_fixture(SEED_TIGHTEN_FIXTURE), "the padded lowercase form served different content")

    def check_seed_hit_dirty_laundry(self) -> None:
        """The second curated seed, served from storage."""
        self._check_seed_hit(PHRASE_SEED_DIRTY_LAUNDRY, SEED_DIRTY_LAUNDRY_FIXTURE, "seed dirty-laundry")

    # -- the interrupted generation --

    def _require_generated_complete(self, complete: Any, label: str) -> dict[str, Any]:
        """The fake provider's card out of a `complete` payload, at its first revision.

        The uninterrupted cold read and the recovery from an interrupted lookup expect the
        same card, so the card assertions live here; where the card *came from* differs
        between them, and that is the caller's `servedFrom` check, not this one.
        """
        require(set(complete) == {"card", "servedFrom"}, f"{label}: complete fields are {sorted(complete)}")
        card = require_valid_card(complete["card"], label)
        require(card["revision"] == 1, f"{label} is at revision {card['revision']}, expected a first revision of 1")
        require(
            card["provenance"]
            == {"origin": "generated", "provider": "fake", "model": "fake-deterministic", "promptVersion": "poc-1"},
            f"{label} carries provenance {card['provenance']!r}",
        )
        require(card["content"] == self.fake_generated, f"{label} is not the curated fake provider's card")
        return card

    def check_cold_generated_completion(self) -> None:
        """The one generatable phrase, read to its end on the fresh database.

        §4's cold path is `accepted → preview → complete` with `servedFrom: generated`, and
        this is the only point in the run that can tell that completion from one the server
        committed but never delivered a terminal frame for. The interruption below spends the
        phrase's next cold lookup, and from then on every read of it is a stored hit: a cold
        result that was saved while its `complete` frame went unsent therefore leaves the
        recovery, the repeat and the snapshot all carrying a complete card and a passing
        run. Reading it here, uninterrupted, is what closes that hole.
        """
        reading = self.client.lookup(PHRASE_FAKE_GENERATED)
        require(
            reading.tail is None,
            f"the cold generated stream ended incomplete: {reading.tail} (stopped on {reading.stopped_on})",
        )
        require(
            reading.names() == ["accepted", "preview", "complete"],
            f"the cold generated lookup carried {reading.names()}, expected "
            f"['accepted', 'preview', 'complete'] with its terminal frame delivered",
        )
        require_valid_preview(reading.payload("preview"))
        complete = reading.payload("complete")
        require(
            complete.get("servedFrom") == "generated",
            f"the cold lookup on a fresh database was served from {complete.get('servedFrom')!r}, expected 'generated'",
        )
        card = self._require_generated_complete(complete, "the cold generated card")
        self.generated_card_id = parse_card_id(card["id"])

    def check_cold_fixture_reset(self) -> None:
        """§6's fixture-only reset: the generatable phrase is cold again.

        The card removed here is the one the uninterrupted cold read just wrote, so the
        interrupted lookup that follows starts from a miss and §4's two legal recoveries stay
        open to it. The delete is addressed to that card id and runs inside the Compose
        database this harness owns, and the two reads after it are what turn "psql exited 0"
        into evidence: the card this run generated is gone where the interruption needs it
        gone, and the curated seed card the reset never named is still stored at revision 1.
        """
        require(self.generated_card_id is not None, "the cold generated lookup recorded no card id to reset")
        require(self.seed_tighten_card_id is not None, "the seed lookups recorded no card id to keep")
        project = os.environ.get(COMPOSE_PROJECT_ENV, "").strip()
        require(
            project != "",
            f"the fixture-only reset needs {COMPOSE_PROJECT_ENV}=<compose project> so it can name the "
            f"disposable database it may write to; ./scripts/poc-smoke.sh exports it",
        )
        self.reset_runner(project, self.generated_card_id)
        removed = self.client.get_card(self.generated_card_id)
        require(
            removed.status == 404,
            f"after the fixture reset GET /api/v1/cards/{self.generated_card_id} answered {removed.status}, "
            f"expected 404: the card this run generated is still stored, so the interrupted lookup "
            f"would not start cold",
        )
        kept = self.client.get_card(self.seed_tighten_card_id)
        require(
            kept.status == 200,
            f"the fixture reset removed the curated seed card {self.seed_tighten_card_id}: GET answers {kept.status}",
        )
        seed = require_valid_card(kept.document, "the curated seed card after the fixture reset")
        require(seed["revision"] == 1, f"the fixture reset moved the curated seed card to revision {seed['revision']}")
        # This run's answer is no longer the card it deleted: the interrupted lookup
        # regenerates the phrase, and the recovery check records the id that survives.
        self.generated_card_id = None

    def check_interrupted_stream_abort(self) -> None:
        """Hang up after the preview and before any terminal frame.

        The fake provider is the only generator on this path and it knows exactly one
        phrase, so the interruption has to land on that phrase's cold lookup: read the
        preview — the first useful content, and proof the frame really arrived before
        the hang-up — and close the connection without waiting for `complete`. The fixture
        reset above is what makes this lookup cold rather than a stored hit with no preview
        to hang up on.
        """
        reading = self.client.lookup(PHRASE_FAKE_GENERATED, stop_after="preview")
        require(
            reading.stopped_on == "preview",
            f"the cold lookup ended on {reading.stopped_on!r} before its preview frame arrived; events: {reading.names()}",
        )
        require(
            reading.names() == ["accepted", "preview"],
            f"the interrupted lookup carried {reading.names()}, expected ['accepted', 'preview'] and no terminal event",
        )
        require_valid_preview(reading.payload("preview"))

    def check_interrupted_stream_recovery(self) -> None:
        """The hang-up leaves nothing half-saved, and the same lookup recovers.

        §4 allows either outcome for the attempt whose client went away: the server
        may still commit, or the request may abort before persistence. What it may not
        leave is a partially saved card, a history entry with no card behind it, or a
        held generation slot. So this check retries while §4's retryable codes say to
        retry, requires a complete terminal card when it is done, and reads that card
        back from storage.

        The two outcomes are different streams, and §4 pairs the frame order with the
        `servedFrom` value rather than allowing either order with either value. A
        committed first attempt leaves a stored hit: `accepted → complete`, no preview.
        An attempt that aborted before persistence leaves a cold miss, and §4 answers a
        cold miss with the generated sequence: `accepted → preview → complete`. Both are
        a healthy recovery from the hang-up — rejecting the second one would fail the
        smoke on a backend that behaved exactly as the contract says it may. The fixture
        reset above is what keeps both readings open here: without it, whichever outcome the
        uninterrupted cold read produced, this lookup's shape would already be settled by the
        card that read wrote.
        """
        attempts = 0
        while True:
            attempts += 1
            reading = self.client.lookup(PHRASE_FAKE_GENERATED)
            names = reading.names()
            require(reading.tail is None, f"the recovery lookup ended incomplete: {reading.tail} (stopped on {reading.stopped_on})")
            require(
                names in (
                    ["accepted", "complete"],
                    ["accepted", "preview", "complete"],
                    ["accepted", "lookup_error"],
                    ["accepted", "preview", "lookup_error"],
                ),
                f"the recovery lookup carried {names}",
            )
            terminal = reading.events[-1]
            if terminal.name == "complete":
                break
            if "preview" in names:
                require_valid_preview(reading.payload("preview"))
            error = require_error_envelope(terminal.data, "the recovery lookup")
            require(
                error["retryable"] is True,
                f"recovery from the interrupted stream failed with non-retryable {error['code']!r}: {error['message']!r}",
            )
            require(attempts < RECOVERY_ATTEMPTS, f"recovery from the interrupted stream was still {error['code']} after {attempts} attempts")
            time.sleep(RECOVERY_RETRY_SECONDS)

        complete = terminal.data
        served_from = complete["servedFrom"]
        require(served_from in ("stored", "generated"), f"the recovered lookup reported {served_from!r}")
        if served_from == "generated":
            # The interrupted attempt never persisted anything: this retry is a cold
            # lookup, and the preview is what a cold lookup is required to carry.
            require(
                reading.names() == ["accepted", "preview", "complete"],
                f"the recovery regenerated the card but carried {reading.names()}, expected ['accepted', 'preview', 'complete']",
            )
            require_valid_preview(reading.payload("preview"))
        else:
            # The interrupted attempt did persist: the retry is a stored hit, and §4
            # sends a stored hit without a preview.
            require(
                reading.names() == ["accepted", "complete"],
                f"the recovery served the stored card but carried {reading.names()}, expected ['accepted', 'complete'] with no preview",
            )
        card = self._require_generated_complete(complete, "the recovered card")
        self.generated_card_id = parse_card_id(card["id"])

    def check_generated_card_snapshot(self) -> None:
        """Read the card the interrupted attempt left behind straight from storage."""
        require(self.generated_card_id is not None, "no generated card id was recorded by the recovery check")
        response = self.client.get_card(self.generated_card_id)
        require(response.status == 200, f"GET /api/v1/cards/{self.generated_card_id} answered {response.status}")
        require(response.header("etag") == '"1"', f"the new card's ETag is {response.header('etag')!r}, expected '\"1\"'")
        card = require_valid_card(response.document, "the stored generated card")
        require(card["id"] == self.generated_card_id, f"the card under {self.generated_card_id} reports id {card['id']!r}")
        require(card["revision"] == 1, f"the stored generated card is at revision {card['revision']}, expected 1")
        require(card["content"] == self.fake_generated, "the stored generated card is not the curated fake provider's card")

    def check_repeat_hit_is_stored(self) -> None:
        """The next lookup reuses the saved card and never invokes the provider again."""
        require(self.generated_card_id is not None, "no generated card id was recorded by the recovery check")
        reading = self.client.lookup(PHRASE_FAKE_GENERATED)
        require(
            reading.names() == ["accepted", "complete"],
            f"the repeat lookup carried {reading.names()}, expected ['accepted', 'complete'] with no preview",
        )
        require(reading.tail is None, f"the repeat stream ended incomplete: {reading.tail}")
        complete = reading.payload("complete")
        require(complete["servedFrom"] == "stored", f"the repeat was served from {complete['servedFrom']!r}, expected 'stored'")
        card = require_valid_card(complete["card"], "the repeated card")
        require(card["id"] == self.generated_card_id, f"the repeat served {card['id']!r}, expected the stored card {self.generated_card_id}")
        require(card["revision"] == 1, f"the repeated card is at revision {card['revision']}, expected 1")
        require(
            card["provenance"] == {"origin": "generated", "provider": "fake", "model": "fake-deterministic", "promptVersion": "poc-1"},
            f"the repeated card lost its provenance: {card['provenance']!r}",
        )

    # -- history --

    def check_history_unauthenticated(self) -> None:
        """GH-289: the single history read route answers account sessions only.

        The smoke client cannot sign in with Google, so the account-side reads
        belong to the integration suite; what the stack proves here is the
        refusal that replaced the unscoped page: an unauthenticated
        `GET /api/v1/history` answers 401 with the session surface's
        `unauthorized` envelope, and no history row travels with it.
        """
        response = self.client.request_json("GET", "/api/v1/history")
        require(response.status == 401, f"unauthenticated GET /api/v1/history answered {response.status}, expected 401: {clip(response.text)}")
        envelope = require_error_envelope(response.document, "the unauthenticated history read")
        require(
            envelope["code"] == "unauthorized",
            f"the unauthenticated history read reported {envelope['code']!r}, expected 'unauthorized': {envelope!r}",
        )
        require(envelope["retryable"] is False, f"unauthorized is resolved by signing in, not retrying: {envelope!r}")

    # -- corrections --

    def check_edit_saves_revision_2(self) -> None:
        require(self.generated_card_id is not None, "no generated card id was recorded by the recovery check")
        card_id = self.generated_card_id

        before = self.client.get_card(card_id)
        require(before.status == 200, f"GET /api/v1/cards/{card_id} answered {before.status}")
        require(before.header("etag") == '"1"', f"the card's ETag is {before.header('etag')!r} before the save")

        saved = self.client.request_json(
            "PUT",
            f"/api/v1/cards/{card_id}",
            body=self.edited_content,
            headers={"If-Match": '"1"'},
        )
        require(saved.status == 200, f"the save against revision 1 answered {saved.status}: {clip(saved.text)}")
        require(saved.header("etag") == '"2"', f"the saved card's ETag is {saved.header('etag')!r}, expected '\"2\"'")
        card = require_valid_card(saved.document, "the saved card")
        require(card["revision"] == 2, f"the save left revision {card['revision']}, expected 2")
        require(card["content"] == self.edited_content, "the saved card does not carry the correction that was put")
        require(
            card["provenance"] == {"origin": "generated", "provider": "fake", "model": "fake-deterministic", "promptVersion": "poc-1"},
            f"the save changed the card's provenance to {card['provenance']!r}",
        )

        after = self.client.get_card(card_id)
        require(after.status == 200, f"re-reading the saved card answered {after.status}")
        require(after.header("etag") == '"2"', f"the re-read card's ETag is {after.header('etag')!r}, expected '\"2\"'")
        require(require_valid_card(after.document, "the re-read card")["revision"] == 2, "the re-read card is not at revision 2")
        require(after.document["content"] == self.edited_content, "the re-read card does not carry the correction")
        self.edited_revision = card["revision"]

    def check_stale_edit_rejected(self) -> None:
        """A save against the superseded revision preserves the stored correction."""
        require(self.generated_card_id is not None, "no generated card id was recorded by the recovery check")
        card_id = self.generated_card_id

        stale_body = copy.deepcopy(self.edited_content)
        stale_body["meaning"] = STALE_SAVE_MEANING

        stale = self.client.request_json("PUT", f"/api/v1/cards/{card_id}", body=stale_body, headers={"If-Match": '"1"'})
        require(stale.status == 412, f"the stale save answered {stale.status}, expected 412: {clip(stale.text)}")
        envelope = require_error_envelope(stale.document, "the stale save")
        require(envelope["code"] == "stale_revision", f"the stale save reported {envelope['code']!r}, expected 'stale_revision'")
        require(envelope["retryable"] is False, f"stale_revision is resolved by reloading, not retrying: {envelope!r}")

        current = self.client.get_card(card_id)
        require(current.status == 200, f"re-reading after the stale save answered {current.status}")
        require(current.header("etag") == '"2"', f"the stale save moved the ETag to {current.header('etag')!r}")
        card = require_valid_card(current.document, "the card after the stale save")
        require(card["revision"] == 2, f"the stale save moved the card to revision {card['revision']}")
        require(card["content"] == self.edited_content, "the stale save replaced the stored correction")

    # -- phase two --

    def read_state(self, state_path: Path) -> dict[str, Any]:
        try:
            document = json.loads(state_path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as failure:
            raise SmokeFailure(f"cannot read the state file {state_path}: {failure}") from failure
        require(isinstance(document, dict) and set(document) == {"cardId", "revision"}, f"the state file holds {document!r}, expected cardId and revision")
        return document

    def check_restart_state_file(self) -> None:
        document = self.read_state(self.state_path)
        self.generated_card_id = parse_card_id(document["cardId"])
        revision = document["revision"]
        require(
            isinstance(revision, int) and not isinstance(revision, bool) and revision >= 1,
            f"the state file's revision is {revision!r}",
        )
        self.edited_revision = revision

    def check_corrected_card_after_restart(self) -> None:
        require(self.generated_card_id is not None, "the state file recorded no card id")
        require(self.edited_revision is not None, "the state file recorded no revision")
        response = self.client.get_card(self.generated_card_id)
        require(
            response.status == 200,
            f"after the restart GET /api/v1/cards/{self.generated_card_id} answered {response.status} — the card did not survive",
        )
        require(response.header("etag") == f'"{self.edited_revision}"', f"after the restart the ETag is {response.header('etag')!r}, expected {self.edited_revision}")
        card = require_valid_card(response.document, "the stored card after the restart")
        require(card["revision"] == self.edited_revision, f"after the restart the card is at revision {card['revision']}, the state file recorded {self.edited_revision}")
        require(card["content"] == self.edited_content, "after the restart the stored card is not the corrected snapshot")

    def check_corrected_card_served_from_storage(self) -> None:
        """A new lookup after the restart serves the correction, not the provider."""
        require(self.generated_card_id is not None, "the state file recorded no card id")
        reading = self.client.lookup(PHRASE_FAKE_GENERATED)
        require(reading.names() == ["accepted", "complete"], f"after the restart the lookup carried {reading.names()}")
        complete = reading.payload("complete")
        require(complete["servedFrom"] == "stored", f"after the restart the lookup was served from {complete['servedFrom']!r}, expected 'stored'")
        card = require_valid_card(complete["card"], "the lookup result after the restart")
        require(card["id"] == self.generated_card_id, f"after the restart the phrase served {card['id']!r}, expected {self.generated_card_id}")
        require(card["revision"] == self.edited_revision, f"after the restart the served card is at revision {card['revision']}")
        require(card["content"] == self.edited_content, "after the restart the served card is not the corrected snapshot")

    def check_seeds_still_served_after_restart(self) -> None:
        self._check_seed_hit(PHRASE_SEED_TIGHTEN, SEED_TIGHTEN_FIXTURE, "seed tighten-the-screws after the restart")
        self._check_seed_hit(PHRASE_SEED_DIRTY_LAUNDRY, SEED_DIRTY_LAUNDRY_FIXTURE, "seed dirty-laundry after the restart")

# --------------------------------------------------------------------------------------
# Running one mode
# --------------------------------------------------------------------------------------


def run_checks(smoke: Smoke, checks: Sequence[tuple[str, Callable[[], None]]], recorder: EvidenceRecorder) -> bool:
    for name, check in checks:
        try:
            check()
        except Exception as failure:  # a harness reports what it saw instead of dying by it
            recorder.record(name, "fail", f"{type(failure).__name__}: {failure}")
            return False
        recorder.record(name, "pass")
    return True


def parse_args(argv: Sequence[str]) -> dict[str, Any]:
    """The three invocation shapes documented at the top of this file."""
    if len(argv) == 1 and argv[0].startswith("http://"):
        return {"mode": "scenario", "base_url": argv[0]}

    options: dict[str, Any] = {}
    index = 0
    flags = {"--base-url": "base_url", "--phase": "phase", "--state": "state", "--check-evidence": "evidence_file", "--scenario-status": "scenario_status"}
    while index < len(argv):
        argument = argv[index]
        if argument not in flags:
            raise SystemExit(f"unexpected argument {argument!r}; see the usage at the top of {Path(__file__).name}")
        if index + 1 >= len(argv):
            raise SystemExit(f"{argument} needs a value")
        options[flags[argument]] = argv[index + 1]
        index += 2

    if "evidence_file" in options:
        if "scenario_status" not in options:
            raise SystemExit("--check-evidence needs --scenario-status")
        return {
            "mode": "audit",
            "evidence_file": options["evidence_file"],
            "scenario_status": parse_scenario_status(options["scenario_status"]),
        }

    if "base_url" not in options or options.get("phase") not in ("one", "two"):
        raise SystemExit(
            "usage: poc-smoke.py <http-base-url> | poc-smoke.py --phase one|two --base-url URL --state PATH "
            "| poc-smoke.py --check-evidence PATH --scenario-status N"
        )
    if "state" not in options:
        raise SystemExit("--phase needs --state PATH: phase one writes the card id and revision the next phase reads")
    return {"mode": "phase", "base_url": options["base_url"], "phase": options["phase"], "state": Path(options["state"])}


def parse_scenario_status(value: str) -> int:
    try:
        return int(value)
    except ValueError:
        raise SystemExit(f"--scenario-status must be an exit status, got {value!r}") from None


def main(argv: Sequence[str]) -> int:
    options = parse_args(argv)

    if options["mode"] == "audit":
        try:
            captured = Path(options["evidence_file"]).read_text(encoding="utf-8", errors="replace")
        except OSError as failure:
            print(f"evidence: cannot read {options['evidence_file']}: {failure}", flush=True)
            return 1
        problems = check_scenario_evidence(captured, options["scenario_status"])
        for problem in problems:
            print(f"evidence: {problem}", flush=True)
        if problems:
            return 1
        print(f"evidence: consistent with the scenario's exit status {options['scenario_status']}", flush=True)
        return 0

    smoke = Smoke(options["base_url"])
    if options["mode"] == "phase":
        smoke.state_path = options["state"]
        mode = f"phase {options['phase']}"
        checks = smoke.phase_one_checks() if options["phase"] == "one" else smoke.phase_two_checks()
    else:
        mode = "scenario"
        checks = smoke.phase_one_checks()

    recorder = EvidenceRecorder(mode)
    recorder.note(f"base URL {options['base_url']}")
    ok = run_checks(smoke, checks, recorder)

    if options["mode"] == "phase" and options["phase"] == "one" and ok:
        state = {"cardId": smoke.generated_card_id, "revision": smoke.edited_revision}
        try:
            options["state"].write_text(json.dumps(state) + "\n", encoding="utf-8")
        except OSError as failure:
            recorder.record("state-file-written", "fail", str(failure))
            ok = False
        else:
            recorder.record("state-file-written", "pass", f"{options['state']} holds cardId={state['cardId']} revision={state['revision']}")

    recorder.emit(ok)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
