#!/usr/bin/env python3
"""Unit tests for the pieces of `scripts/poc-smoke.py` that need no backend.

Run:

    python3 scripts/tests/test_poc_smoke.py

Six things get tested here, because all six decide a smoke verdict from data that arrives
in awkward shapes — or decide what a run is allowed to touch at all:

- **Incremental parsing.** §4 requires a client to cope with "arbitrary byte
  chunking", so the parser is driven with the shared `contract/fixtures/wire` streams
  cut at chunk boundaries that a real socket would produce — including one byte at a
  time, which is every boundary there is — and must produce the same events as the
  whole stream. CRLF, a bare CR, comments and field names this contract does not
  define all have to come out the same way.
- **Incomplete frames.** The difference between "the lookup is over" and "the
  transport broke" is a blank line, so `close()` has to report a frame that never
  dispatched, a line that never terminated, and a character cut in half by the end of
  the stream — and stay silent for a stream that really did end at a frame boundary.
- **Scenario evidence.** A scenario's exit status and the evidence line it prints are
  two independent claims about the same run. The audit refuses the cases where they
  disagree, where one is missing, or where the log after the claim contradicts it.
- **Scenario checks without a backend.** Several verdicts are decided from canned streams,
  because each has more than one passing shape and the smoke has to accept all of them:
  the frame order that counts as recovering from a lookup the client hung up on — the
  stored hit `accepted → complete` when the interrupted attempt persisted, or the cold
  retry `accepted → preview → complete` when it aborted before persistence — and the
  unauthenticated history read, which must answer 401 `unauthorized` and nothing else
  (GH-289 replaced the unscoped history page with that refusal).
- **The cold path, read before it is spent.** Only one phrase is generatable here and the
  interruption spends its next cold lookup, so the uninterrupted cold completion is checked
  first — and the case it exists to catch, a cold card the server committed while its
  terminal frame went unsent, is tested here as a failure rather than argued about.
- **§6's fixture-only reset.** The delete that makes the interrupted lookup cold again is
  addressed by card id and by compose project name, and it is only evidence once the card it
  named is gone and the seed card it never named is still there. The command construction and
  each of those outcomes are checked without docker or a backend.
- **The shell half's scenario argument guard.** The harness runs a custom scenario from a
  canonical path inside the checkout, so `..`, a linked directory and a linked file that all
  resolve outside it are refused, while a nested file and a link that stays inside are
  accepted. The guard is sourced out of `scripts/poc-smoke.sh` and run with no lock, no build
  and no Docker, so it is checked on any machine.
"""

from __future__ import annotations

import importlib.util
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

# The script is named poc-smoke.py because poc-plan §7 pins that path, and a hyphen
# is not legal in a module name — so the module is loaded from its path rather than
# imported by name.
SMOKE_PATH = pathlib.Path(__file__).resolve().parent.parent / "poc-smoke.py"
_spec = importlib.util.spec_from_file_location("poc_smoke", SMOKE_PATH)
poc_smoke = importlib.util.module_from_spec(_spec)
sys.modules["poc_smoke"] = poc_smoke
_spec.loader.exec_module(poc_smoke)

WIRE_FIXTURES = poc_smoke.REPO_ROOT / "contract" / "fixtures" / "wire"
# The shell half, sourced rather than executed so its argument guard can be run alone.
SH_SCRIPT = poc_smoke.REPO_ROOT / "scripts" / "poc-smoke.sh"
CHUNK_SIZES = (1, 2, 3, 5, 7, 11, 13, 17, 23, 29, 31, 64, 127, 9973)


def drive(chunks) -> tuple[list, object]:
    """Feed every chunk and close: the parser's whole life on one stream."""
    parser = poc_smoke.SseParser()
    events: list = []
    for chunk in chunks:
        events.extend(parser.feed(chunk))
    at_close, tail = parser.close()
    return events + at_close, tail


def as_pairs(events) -> list:
    return [(event.name, event.data) for event in events]


def chunked(payload: bytes, size: int):
    for offset in range(0, len(payload), size):
        yield payload[offset : offset + size]


def fixture(name: str) -> bytes:
    path = WIRE_FIXTURES / name
    if not path.is_file():
        raise AssertionError(f"the shared wire fixture {path} is missing")
    return path.read_bytes()


# The card id the shared generated wire fixture carries, so a canned stream and the card
# id the smoke records from it can be compared without either being read twice.
CARD_ID = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45"


def frames(*pairs) -> bytes:
    """§4's frames for canned (event name, payload) pairs, in the form the client parses."""
    return b"".join(
        b"event: " + name.encode("ascii")
        + b"\ndata: " + json.dumps(data, ensure_ascii=False).encode("utf-8")
        + b"\n\n"
        for name, data in pairs
    )


def reading(payload: bytes):
    """One lookup stream as the client hands it over: parsed frames, read to its end."""
    events, tail = drive([payload])
    return poc_smoke.StreamReading(events, tail, "eof")


def hung_up_reading(payload: bytes):
    """The same frames as far as `preview`, with the hang-up the client chose recorded.

    `stopped_on` is what the client reports rather than what the bytes say: the frames it did
    read are complete, and the interruption is the terminal frame it never waited for.
    """
    events, tail = drive([payload])
    return poc_smoke.StreamReading(events, tail, "preview")


def fixture_frames(name: str) -> list:
    """The (event name, payload) pairs one shared wire fixture carries."""
    events, tail = drive([fixture(name)])
    assert tail is None, f"the shared fixture {name} ends incomplete"
    return [(event.name, event.data) for event in events]


def smoke_with_client(client) -> object:
    """The checks, pointed at canned responses instead of a backend."""
    smoke = poc_smoke.Smoke("http://127.0.0.1:18081")
    smoke.client = client
    return smoke


class RecoveryClient:
    """The one route the recovery check uses, answering with canned streams."""

    def __init__(self, readings) -> None:
        self.readings = list(readings)
        self.lookups: list = []

    def lookup(self, phrase: str, *, stop_after=None):
        self.lookups.append((phrase, stop_after))
        return self.readings.pop(0)


class HistoryClient:
    """The one route the unauthenticated history check uses, from a canned answer."""

    def __init__(self, response) -> None:
        self.response = response
        self.requests: list = []

    def request_json(self, method: str, path: str, **kwargs):
        self.requests.append((method, path))
        return self.response


def seed_card(card_id: str = CARD_ID) -> dict:
    """§3's envelope around a curated seed, as `GET /api/v1/cards/<id>` serves it."""
    return {
        "id": card_id,
        "revision": 1,
        "updatedAt": "2026-12-14T09:59:00Z",
        "provenance": {"origin": "seed"},
        "content": poc_smoke.load_fixture(poc_smoke.SEED_TIGHTEN_FIXTURE),
    }


SEED_CARD_ID = "11111111-2222-3333-4444-555555555555"


class StackClient:
    """The routes the cold read, the reset and the interruption use, from canned answers.

    `get_card` answers 404 with §4's envelope for any id missing from `cards`, so a card the
    run deleted has to leave `cards` for the reset's own follow-up read to report it gone:
    "psql exited 0" is not the evidence, the read afterwards is.
    """

    def __init__(self, readings, cards) -> None:
        self.readings = list(readings)
        self.cards = dict(cards)
        self.lookups: list = []

    def lookup(self, phrase: str, *, stop_after=None):
        self.lookups.append((phrase, stop_after))
        return self.readings.pop(0)

    def get_card(self, card_id: str):
        card = self.cards.get(card_id)
        if card is None:
            message = f"no card is stored under the id \"{card_id}\""
            return poc_smoke.Response(404, {}, {"code": "not_found", "message": message, "retryable": False}, message)
        return poc_smoke.Response(200, {"etag": f'"{card["revision"]}"'}, card, "")


class RecordingResetRunner:
    """§6's reset as a stand-in for the docker call, recording what it was asked to remove.

    With `cards` it does what the SQL does to the canned store — remove that one card — so
    the reset check's own follow-up reads see the same database the delete left. Without it
    the card survives, which is the case the follow-up read exists to catch.
    """

    def __init__(self, cards=None, *, exit_status: int = 0, also_remove=()) -> None:
        self.calls: list = []
        self.cards = cards
        self.exit_status = exit_status
        self.also_remove = list(also_remove)

    def __call__(self, project: str, card_id: str) -> None:
        self.calls.append((project, card_id))
        if self.exit_status != 0:
            raise poc_smoke.SmokeFailure(f"the fixture-only reset for card {card_id} exited {self.exit_status}: psql: error")
        if self.cards is not None:
            for removed in [card_id, *self.also_remove]:
                self.cards.pop(removed, None)


class IncrementalParsingTest(unittest.TestCase):
    """§4's frames arrive as bytes, not as lines."""

    def test_the_shared_wire_fixtures_parse_whole_and_chunked(self) -> None:
        expected_orders = {
            "stored.sse": ["accepted", "complete"],
            "generated.sse": ["accepted", "preview", "complete"],
            "error.sse": ["accepted", "lookup_error"],
        }
        for name, expected_names in expected_orders.items():
            with self.subTest(fixture=name):
                payload = fixture(name)
                whole, tail = drive([payload])
                self.assertEqual([event.name for event in whole], expected_names)
                self.assertIsNone(tail, "a fixture that ends on a dispatched frame must report no undelivered tail")

                for size in CHUNK_SIZES:
                    with self.subTest(chunk_size=size):
                        split, split_tail = drive(chunked(payload, size))
                        self.assertEqual(as_pairs(split), as_pairs(whole))
                        self.assertIsNone(split_tail)

    def test_the_stored_hit_card_is_the_shared_fixture_content(self) -> None:
        """The parser hands over the payload objects, so the smoke can compare them."""
        events, tail = drive([fixture("generated.sse")])
        complete = events[-1].data
        self.assertEqual(complete["servedFrom"], "generated")
        fixture_content = poc_smoke.load_fixture(poc_smoke.FAKE_GENERATED_FIXTURE)
        self.assertEqual(complete["card"]["content"], fixture_content)
        self.assertIsNone(tail)

    def test_line_endings_are_interchangeable_including_a_bare_carriage_return(self) -> None:
        lf = b"event: accepted\ndata: {\"requestId\":\"a\"}\n\nevent: complete\ndata: {\"card\":{},\"servedFrom\":\"stored\"}\n\n"
        crlf = lf.replace(b"\n", b"\r\n")
        lone_cr = lf.replace(b"\n", b"\r")
        mixed = b"event: accepted\rdata: {\"requestId\":\"a\"}\n\nevent: complete\r\ndata: {\"card\":{},\"servedFrom\":\"stored\"}\r\n\r\n"

        reference, reference_tail = drive([lf])
        for spelling in (crlf, lone_cr, mixed):
            with self.subTest(ending=repr(spelling[:24])):
                events, tail = drive([spelling])
                self.assertEqual(as_pairs(events), as_pairs(reference))
                self.assertIsNone(tail)

    def test_a_carriage_return_at_the_chunk_edge_is_not_treated_as_a_line_end(self) -> None:
        """Splitting between CR and LF must not dispatch a line one byte early."""
        frame = b"event: accepted\r\ndata: {\"requestId\":\"a\"}\r\n\r\n"
        split = frame.index(b"\r\n") + 1
        events, tail = drive([frame[:split], frame[split:]])
        self.assertEqual([event.name for event in events], ["accepted"])
        self.assertIsNone(tail)

    def test_comments_and_unknown_fields_are_ignored_anywhere_in_a_frame(self) -> None:
        payload = (
            b": a comment before any frame\n"
            b"event: accepted\n"
            b": a comment inside a frame\n"
            b"id: 17\n"
            b"retry: 3000\n"
            b"something-the-contract-does-not-define: whatever\n"
            b"data: {\"requestId\":\"a\"}\n"
            b"\n"
            b": a comment between frames\n"
            b"event: complete\n"
            b"data: {\"card\":{\"id\":\"x\"},\"servedFrom\":\"stored\"}\n"
            b"\n"
        )
        events, tail = drive([payload])
        self.assertEqual([event.name for event in events], ["accepted", "complete"])
        self.assertEqual(events[1].data["servedFrom"], "stored")
        self.assertIsNone(tail)

    def test_an_unknown_event_name_is_kept_for_the_caller_to_ignore(self) -> None:
        """Forward compatibility: an unknown event is dispatched, not swallowed."""
        payload = (
            b"event: accepted\ndata: {\"requestId\":\"a\"}\n\n"
            b"event: heartbeat\ndata: {\"queued\":1}\n\n"
            b"event: complete\ndata: {\"card\":{\"id\":\"x\"},\"servedFrom\":\"stored\"}\n\n"
        )
        events, tail = drive([payload])
        self.assertEqual([event.name for event in events], ["accepted", "heartbeat", "complete"])
        self.assertIsNone(tail)

    def test_consecutive_data_lines_join_with_a_newline_before_the_frame_is_decoded(self) -> None:
        payload = b"event: accepted\ndata: {\"requestId\":\ndata: \"a\"}\n\n"
        events, tail = drive([payload])
        self.assertEqual([event.name for event in events], ["accepted"])
        self.assertEqual(events[0].data, {"requestId": "a"})
        self.assertIsNone(tail)

    def test_a_multibyte_payload_split_at_every_byte_still_decodes_to_the_same_events(self) -> None:
        """Feeding one byte at a time crosses every split point there is."""
        text = (
            "event: preview\n"
            "data: {\"meaning\":\"Изображение: слон и муха — преувеличение.\","
            "\"language\":\"de\",\"variant\":{\"phrase\":\"aus einer Mücke einen Elefanten machen\","
            "\"register\":\"idiomatisch\",\"closenessNote\":\"genau — mit einem Bindestrich\","
            "\"example\":\"Ständig machen sie aus einer Mücke einen Elefanten.\"}}\n"
            "\n"
        ).encode("utf-8")
        whole, whole_tail = drive([text])
        self.assertEqual(len(whole), 1)
        self.assertIsNone(whole_tail)
        for size in (1, 2, 3, 5, 8, 13):
            with self.subTest(chunk_size=size):
                events, tail = drive(chunked(text, size))
                self.assertEqual(as_pairs(events), as_pairs(whole))
                self.assertIsNone(tail)
        self.assertEqual(whole[0].data["variant"]["example"], "Ständig machen sie aus einer Mücke einen Elefanten.")

    def test_a_payload_that_is_not_json_or_not_an_object_is_a_protocol_error(self) -> None:
        for frame in (b"event: accepted\ndata: not json\n\n", b"event: accepted\ndata: [1,2]\n\n", b"data: \n\n"):
            with self.subTest(frame=frame):
                with self.assertRaises(poc_smoke.SseProtocolError):
                    drive([frame])


class IncompleteFrameTest(unittest.TestCase):
    """§4's interrupted lookup is what the parser reports, not what it hides."""

    def test_a_frame_without_its_dispatching_blank_line_is_never_dispatched(self) -> None:
        payload = b"event: accepted\ndata: {\"requestId\":\"a\"}\n"
        events, tail = drive([payload])
        self.assertEqual(events, [])
        self.assertIsNotNone(tail)
        self.assertIn("never terminated", tail)

    def test_a_partial_line_is_reported_rather_than_dispatched_early(self) -> None:
        payload = b"event: accepted\ndata: {\"requestId\":\"a\"}\n\nevent: complete\ndata: {\"card\""
        events, tail = drive([payload])
        self.assertEqual([event.name for event in events], ["accepted"])
        self.assertIsNotNone(tail)
        self.assertIn("partial line", tail)

    def test_a_character_cut_by_the_end_of_the_stream_is_reported(self) -> None:
        frame = "event: preview\ndata: {\"meaning\":\"слон\"}\n\n".encode("utf-8")
        # Stop after the first byte of the last "н": the stream ends inside a two-byte
        # character rather than at a line boundary.
        stops_inside_a_character = frame[: frame.index("н".encode("utf-8")) + 1]
        events, tail = drive([stops_inside_a_character])
        self.assertEqual(events, [])
        self.assertIsNotNone(tail)
        self.assertIn("truncated UTF-8", tail)

    def test_bytes_that_are_not_utf_8_are_a_protocol_error_not_a_replacement_character(self) -> None:
        parser = poc_smoke.SseParser()
        with self.assertRaises(poc_smoke.SseProtocolError):
            parser.feed(b"event: accepted\ndata: {\"requestId\":\"a\xffb\"}\n\n")

    def test_a_clean_stream_reports_nothing_undelivered(self) -> None:
        for name in ("stored.sse", "generated.sse", "error.sse"):
            with self.subTest(fixture=name):
                _, tail = drive([fixture(name)])
                self.assertIsNone(tail)

    def test_hanging_up_after_the_preview_leaves_no_terminal_event_to_mistake_for_an_end(self) -> None:
        """What the smoke's interrupted lookup sees: a preview, and no terminal frame.

        The client's hang-up cuts the stream at a frame boundary, so the bytes it did
        read are not truncated — the interruption is that the terminal frame is simply
        absent. A caller that requires one must therefore look at the events, not at the
        tail, which is exactly how `poc-smoke.py` decides the lookup was interrupted.
        """
        payload = fixture("generated.sse")
        preview_end = payload.index(b"\n\n", payload.index(b"event: preview")) + 2
        events, _ = drive([payload[:preview_end]])
        names = [event.name for event in events]
        self.assertEqual(names, ["accepted", "preview"])
        self.assertTrue(poc_smoke.TERMINAL_EVENTS.isdisjoint(names), names)


class InterruptedStreamRecoveryTest(unittest.TestCase):
    """§4's two legal recoveries from the lookup the client hung up on.

    The attempt whose client went away may commit or it may abort before persistence,
    and §4 pairs the retry's frame order with where its card came from rather than
    allowing either order under either value: a committed attempt makes the retry a
    stored hit — `accepted → complete`, no preview — while an aborted one makes the retry
    a cold miss, which §4 answers with `accepted → preview → complete`. A smoke that
    accepted only the stored shape would fail a backend that behaved exactly as the PoC
    contract says it may, so both shapes are tested here, plus the orders that disagree
    with the `servedFrom` value they arrive under and the ends that are not a recovery.
    """

    @staticmethod
    def served_from(pairs, value: str) -> list:
        return [(name, dict(payload, servedFrom=value) if name == "complete" else payload) for name, payload in pairs]

    def setUp(self) -> None:
        self.generated = fixture_frames("generated.sse")
        self.assertEqual([name for name, _ in self.generated], ["accepted", "preview", "complete"])

    def test_the_cold_retry_is_a_preview_and_a_generated_complete(self) -> None:
        """The interrupted attempt persisted nothing, so the retry regenerates."""
        client = RecoveryClient([reading(frames(*self.generated))])
        smoke = smoke_with_client(client)
        smoke.check_interrupted_stream_recovery()
        self.assertEqual(client.lookups, [(poc_smoke.PHRASE_FAKE_GENERATED, None)])
        self.assertEqual(smoke.generated_card_id, CARD_ID)

    def test_a_committed_first_attempt_makes_the_retry_a_stored_hit(self) -> None:
        pairs = self.served_from(self.generated, "stored")
        without_preview = [(name, payload) for name, payload in pairs if name != "preview"]
        client = RecoveryClient([reading(frames(*without_preview))])
        smoke = smoke_with_client(client)
        smoke.check_interrupted_stream_recovery()
        self.assertEqual(len(client.lookups), 1)
        self.assertEqual(smoke.generated_card_id, CARD_ID)

    def test_a_retry_after_a_retryable_error_is_allowed_and_counted(self) -> None:
        error = {"code": "provider_unavailable", "message": "the provider is busy right now", "retryable": True}
        client = RecoveryClient(
            [
                reading(frames(("accepted", {"requestId": "a"}), ("lookup_error", error))),
                reading(frames(*self.generated)),
            ]
        )
        smoke_with_client(client).check_interrupted_stream_recovery()
        self.assertEqual(len(client.lookups), 2)

    def test_a_retryable_storage_failure_after_preview_retries_to_generated_completion(self) -> None:
        error = {"code": "storage_failure", "message": "the card could not be saved", "retryable": True}
        client = RecoveryClient(
            [
                reading(frames(*self.generated[:2], ("lookup_error", error))),
                reading(frames(*self.generated)),
            ]
        )
        smoke = smoke_with_client(client)
        smoke.check_interrupted_stream_recovery()
        self.assertEqual(len(client.lookups), 2)
        self.assertEqual(smoke.generated_card_id, CARD_ID)

    def test_a_stored_hit_may_not_carry_a_preview(self) -> None:
        pairs = self.served_from(self.generated, "stored")
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke_with_client(RecoveryClient([reading(frames(*pairs))])).check_interrupted_stream_recovery()
        self.assertIn("served the stored card", str(caught.exception))

    def test_a_generated_card_may_not_arrive_without_its_preview(self) -> None:
        without_preview = [(name, payload) for name, payload in self.generated if name != "preview"]
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke_with_client(RecoveryClient([reading(frames(*without_preview))])).check_interrupted_stream_recovery()
        self.assertIn("regenerated the card", str(caught.exception))

    def test_a_non_retryable_error_ends_the_recovery_instead_of_being_retried(self) -> None:
        error = {"code": "unsupported_phrase", "message": "the provider cannot serve this phrase", "retryable": False}
        client = RecoveryClient([reading(frames(("accepted", {"requestId": "a"}), ("lookup_error", error)))])
        with self.assertRaises(poc_smoke.SmokeFailure):
            smoke_with_client(client).check_interrupted_stream_recovery()
        self.assertEqual(len(client.lookups), 1)

    def test_a_recovery_stream_that_ends_incomplete_is_not_a_recovery(self) -> None:
        """The retry hung up too: no terminal frame, and an undelivered tail."""
        payload = frames(("accepted", {"requestId": "a"}), ("preview", self.generated[1][1]))
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke_with_client(RecoveryClient([reading(payload[:-1])])).check_interrupted_stream_recovery()
        self.assertIn("ended incomplete", str(caught.exception))


class ColdGenerationTest(unittest.TestCase):
    """The one generatable phrase is read to its end before the interruption spends it.

    Only `PHRASE_FAKE_GENERATED` is generatable on this stack, and the interruption check
    consumes its next cold lookup — so the cold path has to be verified while the database is
    still fresh, and it cannot be verified afterwards. What the check exists to catch is the
    cold card the server *committed* while its terminal frame went unsent: from the next read
    onwards every lookup of that phrase is an ordinary stored hit carrying a complete card, so
    the recovery, the repeat, the snapshot and the edit all pass and only the cold
    read can say the frame was ever sent.
    """

    def setUp(self) -> None:
        self.generated = fixture_frames("generated.sse")
        self.assertEqual([name for name, _ in self.generated], ["accepted", "preview", "complete"])

    def test_the_uninterrupted_generated_completion_passes_and_records_the_card(self) -> None:
        client = RecoveryClient([reading(frames(*self.generated))])
        smoke = smoke_with_client(client)
        smoke.check_cold_generated_completion()
        self.assertEqual(client.lookups, [(poc_smoke.PHRASE_FAKE_GENERATED, None)])
        self.assertEqual(smoke.generated_card_id, CARD_ID)

    def test_a_committed_cold_card_that_never_sent_its_terminal_frame_is_a_failure(self) -> None:
        """Saved to storage, `complete` never sent: preview, a clean end, and no verdict."""
        committed_but_undelivered = frames(*self.generated[:2])
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke_with_client(RecoveryClient([reading(committed_but_undelivered)])).check_cold_generated_completion()
        self.assertIn("terminal frame", str(caught.exception))

    def test_a_cold_lookup_served_from_storage_is_a_failure(self) -> None:
        """Something already stored means the interruption below would not start cold."""
        stored = [
            (name, dict(payload, servedFrom="stored") if name == "complete" else payload)
            for name, payload in self.generated
        ]
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke_with_client(RecoveryClient([reading(frames(*stored))])).check_cold_generated_completion()
        self.assertIn("expected 'generated'", str(caught.exception))

    def test_a_generated_completion_that_carried_no_preview_is_a_failure(self) -> None:
        without_preview = [(name, payload) for name, payload in self.generated if name != "preview"]
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke_with_client(RecoveryClient([reading(frames(*without_preview))])).check_cold_generated_completion()
        self.assertIn("['accepted', 'preview', 'complete']", str(caught.exception))

    def test_a_cold_stream_that_ends_before_its_last_frame_dispatches_is_a_failure(self) -> None:
        payload = frames(*self.generated)
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke_with_client(RecoveryClient([reading(payload[:-1])])).check_cold_generated_completion()
        self.assertIn("ended incomplete", str(caught.exception))

    def test_the_cold_read_and_its_reset_run_before_the_interruption(self) -> None:
        """The order is the whole point: the cold read is not the interruption's own."""
        names = [name for name, _ in smoke_with_client(RecoveryClient([])).phase_one_checks()]
        for first, second in (
            ("cold-generated-completion", "cold-fixture-reset"),
            ("cold-fixture-reset", "interrupted-stream-abort"),
            ("interrupted-stream-abort", "interrupted-stream-recovery"),
        ):
            with self.subTest(pair=(first, second)):
                self.assertLess(names.index(first), names.index(second))


class ColdFixtureResetTest(unittest.TestCase):
    """§6's fixture-only reset: what it deletes, where it is allowed to delete it, and how
    the run knows it happened.

    The reset exists so the interrupted lookup starts cold after the cold read consumed the
    phrase, so it is checked from both ends: the command has to name the Compose project the
    harness claimed and only the generated card it is designated for, and the two reads after
    it have to report the generated card gone and the seed card the reset never named still
    stored. A delete that quietly hit a different database, or that took a seed with it, is a
    smoke failure rather than a cleaner database.
    """

    def setUp(self) -> None:
        self.saved_project = os.environ.pop(poc_smoke.COMPOSE_PROJECT_ENV, None)
        os.environ[poc_smoke.COMPOSE_PROJECT_ENV] = "phrasematch-smoke-1797270427-43471"
        self.generated = fixture_frames("generated.sse")
        self.generated_card = self.generated[-1][1]["card"]

    def tearDown(self) -> None:
        os.environ.pop(poc_smoke.COMPOSE_PROJECT_ENV, None)
        if self.saved_project is not None:
            os.environ[poc_smoke.COMPOSE_PROJECT_ENV] = self.saved_project

    def smoke_with_reset(self, client, runner) -> object:
        smoke = smoke_with_client(client)
        smoke.generated_card_id = CARD_ID
        smoke.seed_tighten_card_id = SEED_CARD_ID
        smoke.reset_runner = runner
        return smoke

    def test_the_reset_command_names_the_owned_project_and_the_repo_compose_file(self) -> None:
        argv = poc_smoke.fixture_reset_command("phrasematch-smoke-1797270427-43471", CARD_ID)
        self.assertEqual(
            argv[:6],
            ["docker", "compose", "-p", "phrasematch-smoke-1797270427-43471", "-f", str(poc_smoke.COMPOSE_FILE)],
        )
        self.assertEqual(argv[6:10], ["exec", "-T", "db", "psql"])
        self.assertIn("ON_ERROR_STOP=1", argv)
        # The project names the database; no host port or JDBC URL appears, because either
        # one could point the delete at a stack this run did not create.
        self.assertFalse([part for part in argv if "jdbc" in part or "55433" in part or "18081" in part], argv)

    def test_the_sql_removes_the_generated_card_and_only_its_own_history(self) -> None:
        sql = poc_smoke.fixture_reset_command("gh38probe", CARD_ID)[-1]
        self.assertEqual(
            sql,
            f"DELETE FROM lookup_history WHERE card_id = '{CARD_ID}'; "
            f"DELETE FROM card_documents WHERE id = '{CARD_ID}' AND origin = 'generated'",
        )
        self.assertEqual(sql.count("DELETE FROM"), 2)
        self.assertNotIn("TRUNCATE", sql.upper())
        self.assertNotIn("phrasematch-smoke", sql)

    def test_a_card_id_that_is_not_a_canonical_uuid_never_reaches_the_database(self) -> None:
        for card_id in ("1; DROP TABLE card_documents", "nope", "", "3F9B1C7D-2A64-4E5F-9C8B-7A0D1E2F3C45"):
            with self.subTest(card_id=card_id):
                with self.assertRaises(poc_smoke.SmokeFailure):
                    poc_smoke.fixture_reset_command("gh38probe", card_id)

    def test_the_reset_reports_a_statement_the_database_refused(self) -> None:
        saved = poc_smoke.subprocess

        class FakeSubprocess:
            TimeoutExpired = subprocess.TimeoutExpired

            def __init__(self, outcome) -> None:
                self.outcome = outcome
                self.calls: list = []

            def run(self, argv, **kwargs):
                self.calls.append((list(argv), kwargs))
                if isinstance(self.outcome, BaseException):
                    raise self.outcome
                return self.outcome

        refused = FakeSubprocess(
            subprocess.CompletedProcess(
                args=["docker"],
                returncode=3,
                stdout="",
                stderr="psql: error: ERROR:  permission denied for table card_documents\nDETAIL:  row is locked\n",
            )
        )
        poc_smoke.subprocess = refused
        try:
            with self.assertRaises(poc_smoke.SmokeFailure) as caught:
                poc_smoke.run_fixture_reset("gh38probe", CARD_ID)
            self.assertIn("exited 3", str(caught.exception))
            self.assertIn("permission denied", str(caught.exception))
            # The verdict this failure becomes is one line of the captured evidence, so the
            # database's multi-line complaint has to arrive as one line.
            self.assertNotIn("\n", str(caught.exception))
            argv, kwargs = refused.calls[0]
            self.assertTrue(kwargs["capture_output"] and kwargs["text"], kwargs)
            self.assertEqual(kwargs["timeout"], poc_smoke.RESET_TIMEOUT_SECONDS)
            self.assertLess(kwargs["timeout"], poc_smoke.STREAM_DEADLINE_SECONDS * 4)

            timed_out = FakeSubprocess(subprocess.TimeoutExpired(cmd=argv, timeout=poc_smoke.RESET_TIMEOUT_SECONDS))
            poc_smoke.subprocess = timed_out
            with self.assertRaises(poc_smoke.SmokeFailure) as caught:
                poc_smoke.run_fixture_reset("gh38probe", CARD_ID)
            self.assertIn("did not answer within", str(caught.exception))

            missing_docker = FakeSubprocess(FileNotFoundError("docker: not found"))
            poc_smoke.subprocess = missing_docker
            with self.assertRaises(poc_smoke.SmokeFailure) as caught:
                poc_smoke.run_fixture_reset("gh38probe", CARD_ID)
            self.assertIn("could not run docker", str(caught.exception))
        finally:
            poc_smoke.subprocess = saved

    def test_the_generated_card_is_gone_and_the_seed_the_reset_never_named_is_not(self) -> None:
        client = StackClient([], {CARD_ID: self.generated_card, SEED_CARD_ID: seed_card()})
        runner = RecordingResetRunner(cards=client.cards)
        smoke = self.smoke_with_reset(client, runner)
        smoke.check_cold_fixture_reset()
        self.assertEqual(runner.calls, [(os.environ[poc_smoke.COMPOSE_PROJECT_ENV], CARD_ID)])
        self.assertNotIn(CARD_ID, client.cards)
        self.assertIn(SEED_CARD_ID, client.cards)
        # The deleted card is not this run's answer any more: the recovery records the one
        # the interrupted lookup regenerates.
        self.assertIsNone(smoke.generated_card_id)

    def test_a_generated_card_that_survived_the_reset_fails_the_check(self) -> None:
        """The database the backend reads still holds it, so the interruption would be a
        stored hit with no preview to hang up on."""
        client = StackClient([], {CARD_ID: self.generated_card, SEED_CARD_ID: seed_card()})
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            self.smoke_with_reset(client, RecordingResetRunner()).check_cold_fixture_reset()
        self.assertIn("would not start cold", str(caught.exception))

    def test_a_reset_that_also_took_a_seed_card_fails_the_check(self) -> None:
        client = StackClient([], {CARD_ID: self.generated_card, SEED_CARD_ID: seed_card()})
        runner = RecordingResetRunner(cards=client.cards, also_remove=[SEED_CARD_ID])
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            self.smoke_with_reset(client, runner).check_cold_fixture_reset()
        self.assertIn("curated seed card", str(caught.exception))

    def test_a_seed_card_moved_off_revision_1_by_the_reset_fails_the_check(self) -> None:
        edited_seed = dict(seed_card(), revision=2)
        client = StackClient([], {CARD_ID: self.generated_card, SEED_CARD_ID: edited_seed})
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            self.smoke_with_reset(client, RecordingResetRunner(cards=client.cards)).check_cold_fixture_reset()
        self.assertIn("revision 2", str(caught.exception))

    def test_the_reset_needs_the_project_name_the_harness_exported(self) -> None:
        os.environ.pop(poc_smoke.COMPOSE_PROJECT_ENV, None)
        client = StackClient([], {CARD_ID: self.generated_card, SEED_CARD_ID: seed_card()})
        runner = RecordingResetRunner(cards=client.cards)
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            self.smoke_with_reset(client, runner).check_cold_fixture_reset()
        self.assertIn(poc_smoke.COMPOSE_PROJECT_ENV, str(caught.exception))
        self.assertEqual(runner.calls, [])

    def test_the_reset_refuses_to_run_before_any_cold_card_exists(self) -> None:
        client = StackClient([], {CARD_ID: self.generated_card, SEED_CARD_ID: seed_card()})
        runner = RecordingResetRunner(cards=client.cards)
        smoke = self.smoke_with_reset(client, runner)
        smoke.generated_card_id = None
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke.check_cold_fixture_reset()
        self.assertIn("recorded no card id", str(caught.exception))
        self.assertEqual(runner.calls, [])

    def test_a_failed_reset_is_reported_to_the_caller_of_the_check(self) -> None:
        client = StackClient([], {CARD_ID: self.generated_card, SEED_CARD_ID: seed_card()})
        smoke = self.smoke_with_reset(client, RecordingResetRunner(exit_status=127))
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke.check_cold_fixture_reset()
        self.assertIn("exited 127", str(caught.exception))
        # The card it could not remove is still this run's answer, so a later check that
        # needs a card id still has one.
        self.assertEqual(smoke.generated_card_id, CARD_ID)

    def test_the_reset_makes_the_next_lookup_a_cold_one_in_the_order_the_checks_run(self) -> None:
        """Cold read, reset, hang-up, recovery — the sequence phase one actually walks."""
        stored = [
            (name, dict(payload, servedFrom="stored") if name == "complete" else payload)
            for name, payload in self.generated
        ]
        without_preview = [(name, payload) for name, payload in stored if name != "preview"]
        client = StackClient(
            [
                reading(frames(*self.generated)),
                hung_up_reading(frames(*self.generated[:2])),
                reading(frames(*without_preview)),
            ],
            {CARD_ID: self.generated_card, SEED_CARD_ID: seed_card()},
        )
        smoke = self.smoke_with_reset(client, RecordingResetRunner(cards=client.cards))
        smoke.reset_runner = RecordingResetRunner(cards=client.cards)
        for check in (
            smoke.check_cold_generated_completion,
            smoke.check_cold_fixture_reset,
            smoke.check_interrupted_stream_abort,
            smoke.check_interrupted_stream_recovery,
        ):
            check()
        self.assertEqual(
            client.lookups,
            [
                (poc_smoke.PHRASE_FAKE_GENERATED, None),
                (poc_smoke.PHRASE_FAKE_GENERATED, "preview"),
                (poc_smoke.PHRASE_FAKE_GENERATED, None),
            ],
        )
        self.assertEqual(smoke.generated_card_id, CARD_ID)


class HistoryUnauthorizedTest(unittest.TestCase):
    """GH-289's smoke check: the unauthenticated history read is a 401 refusal.

    The unscoped history page is gone and the single history route answers
    account sessions only, which the smoke client cannot present — so the
    check verifies the refusal side: 401, the `unauthorized` envelope, and no
    history row in the body. A backend that still serves the old open page,
    or that refuses with another code, fails the check.
    """

    UNAUTHORIZED = poc_smoke.Response(
        401,
        {},
        {"code": "unauthorized", "message": "this route needs a signed-in account session credential", "retryable": False},
        "",
    )

    def smoke_with(self, response):
        client = HistoryClient(response)
        return smoke_with_client(client), client

    def test_the_401_unauthorized_refusal_passes_the_check(self) -> None:
        smoke, client = self.smoke_with(self.UNAUTHORIZED)
        smoke.check_history_unauthenticated()
        self.assertEqual(client.requests, [("GET", "/api/v1/history")])

    def test_the_old_open_history_page_fails_the_check(self) -> None:
        """A backend that still serves the unscoped page has not made the move."""
        opened = poc_smoke.Response(200, {}, {"items": [], "nextBefore": None}, "")
        smoke, _ = self.smoke_with(opened)
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke.check_history_unauthenticated()
        self.assertIn("expected 401", str(caught.exception))

    def test_another_refusal_code_fails_the_check(self) -> None:
        """The refusal must be the session surface's own, whatever else it is."""
        forbidden = poc_smoke.Response(
            403, {}, {"code": "admin_required", "message": "an administrator is required", "retryable": False}, "",
        )
        smoke, _ = self.smoke_with(forbidden)
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke.check_history_unauthenticated()
        self.assertIn("expected 401", str(caught.exception))

    def test_a_retryable_unauthorized_fails_the_check(self) -> None:
        """Signing in resolves the refusal; retrying the same read cannot."""
        retryable = poc_smoke.Response(
            401, {}, {"code": "unauthorized", "message": "sign in", "retryable": True}, "",
        )
        smoke, _ = self.smoke_with(retryable)
        with self.assertRaises(poc_smoke.SmokeFailure) as caught:
            smoke.check_history_unauthenticated()
        self.assertIn("not retrying", str(caught.exception))


class ScenarioEvidenceTest(unittest.TestCase):
    """The exit status and the evidence line must say the same thing about the run."""

    @staticmethod
    def log(*records) -> str:
        lines = [f"scenario: check {name} outcome={outcome}" for name, outcome in records]
        lines.append(poc_smoke.format_evidence(records))
        return "\n".join(lines) + "\n"

    def test_all_passing_checks_and_exit_zero_agree(self) -> None:
        self.assertEqual(poc_smoke.check_scenario_evidence(self.log(("a", "pass"), ("b", "pass")), 0), [])

    def test_a_failed_check_and_a_nonzero_exit_agree(self) -> None:
        self.assertEqual(poc_smoke.check_scenario_evidence(self.log(("a", "pass"), ("b", "fail")), 1), [])

    def test_success_claimed_with_a_failed_check_is_a_mismatch(self) -> None:
        problems = poc_smoke.check_scenario_evidence(self.log(("a", "pass"), ("b", "fail")), 0)
        self.assertEqual(len(problems), 1)
        self.assertIn("check(s) reported fail", problems[0])
        self.assertIn("b", problems[0])

    def test_failure_claimed_with_only_passing_checks_is_a_mismatch(self) -> None:
        problems = poc_smoke.check_scenario_evidence(self.log(("a", "pass"), ("b", "pass")), 3)
        self.assertEqual(len(problems), 1)
        self.assertIn("every check its evidence recorded passed", problems[0])

    def test_a_scenario_that_recorded_no_checks_proves_nothing(self) -> None:
        empty = poc_smoke.format_evidence([]) + "\n"
        for status in (0, 1):
            with self.subTest(status=status):
                problems = poc_smoke.check_scenario_evidence(empty, status)
                self.assertEqual(len(problems), 1)
                self.assertIn("recorded no checks", problems[0])

    def test_a_log_with_no_evidence_line_records_nothing(self) -> None:
        captured = "scenario: check a outcome=pass\nscenario: result=pass checks=1\n"
        problems = poc_smoke.check_scenario_evidence(captured, 0)
        self.assertEqual(len(problems), 1)
        self.assertIn("no evidence line", problems[0])

    def test_an_evidence_line_printed_twice_is_a_mismatch(self) -> None:
        captured = self.log(("a", "pass")) + poc_smoke.format_evidence([("a", "pass")]) + "\n"
        problems = poc_smoke.check_scenario_evidence(captured, 0)
        self.assertIn("2 evidence lines", problems[0])

    def test_output_after_the_evidence_line_undermines_the_claim(self) -> None:
        captured = self.log(("a", "pass")) + "Traceback (most recent call last): ...\n"
        problems = poc_smoke.check_scenario_evidence(captured, 0)
        self.assertEqual(len(problems), 1)
        self.assertIn("not the evidence line", problems[0])

    def test_blank_lines_and_diagnostic_output_around_the_evidence_are_fine(self) -> None:
        captured = "warming up\n\n\n" + self.log(("a", "pass")) + "\n\n"
        self.assertEqual(poc_smoke.check_scenario_evidence(captured, 0), [])

    def test_a_payload_that_is_not_the_documented_object_is_refused(self) -> None:
        cases = {
            "poc-smoke-evidence: nope\n": "not JSON",
            "poc-smoke-evidence: []\n": "not an object",
            "poc-smoke-evidence: {\"checks\": {}}\n": "not a list",
            "poc-smoke-evidence: {\"checks\": [{\"name\": \"a\"}]}\n": "expected exactly ['name', 'outcome']",
            "poc-smoke-evidence: {\"checks\": [{\"name\": \"a\", \"outcome\": \"ok\"}]}\n": "expected pass or fail",
            "poc-smoke-evidence: {\"checks\": [{\"name\": \"\", \"outcome\": \"pass\"}]}\n": "no usable name",
            "poc-smoke-evidence: {\"checks\": [{\"name\": \"a\", \"outcome\": \"pass\", \"extra\": 1}]}\n": "expected exactly ['name', 'outcome']",
        }
        for captured, expected_fragment in cases.items():
            with self.subTest(evidence=captured):
                problems = poc_smoke.check_scenario_evidence(captured, 0)
                self.assertTrue(problems, captured)
                self.assertTrue(
                    any(expected_fragment in problem for problem in problems),
                    f"{problems} does not mention {expected_fragment!r}",
                )

    def test_a_check_reported_twice_is_not_a_verdict(self) -> None:
        captured = poc_smoke.format_evidence([("a", "pass"), ("a", "fail")]) + "\n"
        problems = poc_smoke.check_scenario_evidence(captured, 1)
        self.assertTrue(any("reported twice" in problem for problem in problems), problems)

    def test_an_evidence_document_with_stray_top_level_keys_is_refused(self) -> None:
        captured = "poc-smoke-evidence: {\"checks\": [{\"name\": \"a\", \"outcome\": \"pass\"}], \"ran\": true}\n"
        problems = poc_smoke.check_scenario_evidence(captured, 0)
        self.assertTrue(any("expected exactly ['checks']" in problem for problem in problems), problems)

    def test_the_formatter_and_the_audit_are_agreeing_halves_of_the_same_contract(self) -> None:
        for records in ((("a", "pass"), ("b", "pass")), (("a", "pass"), ("b", "fail")), (("a", "fail"),)):
            with self.subTest(records=records):
                status = 0 if all(outcome == "pass" for _, outcome in records) else 1
                self.assertEqual(poc_smoke.check_scenario_evidence(self.log(*records), status), [])


def run_scenario_guard(scenario: str, *, script: pathlib.Path):
    """Ask the harness's scenario argument guard about one argument, and nothing else.

    `scripts/poc-smoke.sh` is sourced rather than executed — its
    `if [ "${BASH_SOURCE[0]}" = "${0}" ]` line keeps `main` from running when it is sourced —
    and its EXIT trap is cleared right after, so this reaches `check_scenario_argument` with
    no tool probe, no project lock, no Docker preflight, no port check and no build. The
    repository the guard measures against is the one `script` sits in, which is how a copy of
    the harness inside a sandbox gets a sandbox repository of its own.
    """
    driver = (
        'source "$1"\n'
        "trap - EXIT\n"
        'SCENARIO="$2"\n'
        "check_scenario_argument\n"
        'printf \'%s\\n\' "$SCENARIO_PATH"\n'
    )
    return subprocess.run(
        ["/bin/bash", "-c", driver, "scenario-guard", str(script), scenario], capture_output=True, text=True
    )


class ScenarioArgumentTest(unittest.TestCase):
    """Which scenario arguments the harness is allowed to execute.

    A ticket documents a custom scenario as *repository-relative*, and both spellings that
    only look repository-relative are a file from outside the checkout: `../other/probe.py`,
    and anything reached through a link that leaves it. Executing one of those would run code
    the harness never validated and would report it as this repository's smoke. The accepted
    side is checked too, including a link that stays inside — the guard canonicalises the path
    rather than banning links.
    """

    def setUp(self) -> None:
        self._temporary = tempfile.TemporaryDirectory(prefix="poc-smoke-scenario-")
        work = pathlib.Path(self._temporary.name)
        # macOS hands out a `/var` symlink to `/private/var`, and the guard compares canonical
        # paths, so every expectation here is compared the same way: after resolve().
        self.work = work.resolve()
        self.root = self.work / "checkout"
        (self.root / "scripts" / "nested").mkdir(parents=True)
        (self.work / "outside").mkdir()
        runnable = "import sys\nprint('poc-smoke-evidence: {\"checks\":[{\"name\":\"probe\",\"outcome\":\"pass\"}]}')\n"
        (self.root / "top.py").write_text(runnable, encoding="utf-8")
        (self.root / "scripts" / "nested" / "inner.py").write_text(runnable, encoding="utf-8")
        (self.work / "outside" / "inner.py").write_text(runnable, encoding="utf-8")
        os.symlink("../outside", self.root / "escape")
        os.symlink("../outside/inner.py", self.root / "link.py")
        os.symlink("nested", self.root / "scripts" / "inside")
        os.symlink("link.py", self.root / "chained.py")
        os.symlink("loop.py", self.root / "loop.py")
        # The guard is asked about the copy, so the copy's own directory is "the repository".
        self.script = self.root / "scripts" / "poc-smoke.sh"
        shutil.copyfile(SH_SCRIPT, self.script)

    def tearDown(self) -> None:
        self._temporary.cleanup()

    def ask(self, scenario: str, *, script=None):
        return run_scenario_guard(scenario, script=script or self.script)

    def test_a_nested_repository_file_is_accepted_at_its_canonical_path(self) -> None:
        outcome = self.ask("scripts/nested/inner.py")
        self.assertEqual(outcome.returncode, 0, outcome.stderr)
        self.assertEqual(
            pathlib.Path(outcome.stdout.strip()), self.root / "scripts" / "nested" / "inner.py"
        )

    def test_a_file_at_the_top_of_the_checkout_is_accepted(self) -> None:
        outcome = self.ask("top.py")
        self.assertEqual(outcome.returncode, 0, outcome.stderr)
        self.assertEqual(pathlib.Path(outcome.stdout.strip()), self.root / "top.py")

    def test_a_link_that_stays_inside_the_checkout_is_accepted_at_where_it_resolves(self) -> None:
        outcome = self.ask("scripts/inside/inner.py")
        self.assertEqual(outcome.returncode, 0, outcome.stderr)
        self.assertEqual(
            pathlib.Path(outcome.stdout.strip()), self.root / "scripts" / "nested" / "inner.py"
        )

    def test_a_relative_path_that_traverses_out_of_the_checkout_is_refused(self) -> None:
        outcome = self.ask("../outside/inner.py")
        self.assertNotEqual(outcome.returncode, 0)
        self.assertIn("outside this repository", outcome.stderr)

    def test_a_linked_directory_that_leaves_the_checkout_is_refused(self) -> None:
        outcome = self.ask("escape/inner.py")
        self.assertNotEqual(outcome.returncode, 0)
        self.assertIn("outside this repository", outcome.stderr)

    def test_a_linked_file_that_leaves_the_checkout_is_refused(self) -> None:
        for scenario in ("link.py", "chained.py"):
            with self.subTest(scenario=scenario):
                outcome = self.ask(scenario)
                self.assertNotEqual(outcome.returncode, 0, outcome.stdout)
                self.assertIn("outside this repository", outcome.stderr)

    def test_a_link_that_never_settles_is_refused(self) -> None:
        outcome = self.ask("loop.py")
        self.assertNotEqual(outcome.returncode, 0)
        self.assertIn("loops", outcome.stderr)

    def test_an_absolute_path_is_refused_as_not_repository_relative(self) -> None:
        outcome = self.ask("/etc/hosts")
        self.assertNotEqual(outcome.returncode, 0)
        self.assertIn("repository-relative", outcome.stderr)

    def test_an_argument_that_names_nothing_here_is_refused(self) -> None:
        for scenario in ("scripts/gone.py", "scripts/nested", "scripts/inside/gone.py"):
            with self.subTest(scenario=scenario):
                outcome = self.ask(scenario)
                self.assertNotEqual(outcome.returncode, 0)
                self.assertIn("not found", outcome.stderr)

    def test_the_real_checkout_still_accepts_the_smoke_itself_as_a_scenario(self) -> None:
        """`./scripts/poc-smoke.sh scripts/poc-smoke.py`, as the acceptance record runs it."""
        outcome = self.ask("scripts/poc-smoke.py", script=SH_SCRIPT)
        self.assertEqual(outcome.returncode, 0, outcome.stderr)
        self.assertEqual(
            pathlib.Path(outcome.stdout.strip()), (poc_smoke.REPO_ROOT / "scripts" / "poc-smoke.py").resolve()
        )

    def test_the_guard_was_asked_and_not_the_whole_harness(self) -> None:
        """No project was claimed, no stack started, no backend built, on any machine."""
        outcome = self.ask("../outside/inner.py")
        for marker in ("claimed compose project", "building the backend", "starting disposable PostgreSQL"):
            with self.subTest(marker=marker):
                self.assertNotIn(marker, outcome.stdout + outcome.stderr)


class ModuleContractTest(unittest.TestCase):
    """The harness invokes this file the way the modes are documented."""

    def test_a_positional_base_url_selects_scenario_mode(self) -> None:
        options = poc_smoke.parse_args(["http://127.0.0.1:18081"])
        self.assertEqual(options, {"mode": "scenario", "base_url": "http://127.0.0.1:18081"})

    def test_the_default_phases_need_their_base_url_and_state_file(self) -> None:
        options = poc_smoke.parse_args(["--phase", "one", "--base-url", "http://127.0.0.1:18081", "--state", "/tmp/s.json"])
        self.assertEqual(options["mode"], "phase")
        self.assertEqual(options["phase"], "one")
        with self.assertRaises(SystemExit):
            poc_smoke.parse_args(["--phase", "two", "--base-url", "http://127.0.0.1:18081"])
        with self.assertRaises(SystemExit):
            poc_smoke.parse_args(["--phase", "three", "--base-url", "http://127.0.0.1:18081", "--state", "/tmp/s.json"])

    def test_the_audit_needs_the_status_it_is_auditing_against(self) -> None:
        options = poc_smoke.parse_args(["--check-evidence", "/tmp/x.log", "--scenario-status", "1"])
        self.assertEqual(options["mode"], "audit")
        self.assertEqual(options["scenario_status"], 1)
        with self.assertRaises(SystemExit):
            poc_smoke.parse_args(["--check-evidence", "/tmp/x.log"])
        with self.assertRaises(SystemExit):
            poc_smoke.parse_args(["--check-evidence", "/tmp/x.log", "--scenario-status", "not-a-number"])

    def test_a_non_loopback_base_url_is_refused_before_any_request(self) -> None:
        for base_url in ("http://example.invalid:18081", "http://127.0.0.1", "https://127.0.0.1:18081", "http://127.0.0.1:18081/api"):
            with self.subTest(base_url=base_url):
                with self.assertRaises(poc_smoke.SmokeFailure):
                    poc_smoke.BackendClient(base_url)

    def test_the_edit_expectation_differs_from_the_fixture_only_in_the_corrected_text(self) -> None:
        smoke = poc_smoke.Smoke("http://127.0.0.1:18081")
        edited = smoke.edited_content
        self.assertEqual(edited["meaning"], poc_smoke.EDITED_MEANING)
        for key in ("source", "targets", "usageNotes", "origin"):
            self.assertEqual(edited[key], smoke.fake_generated[key])
        poc_smoke.require_valid_content(edited, "the expected edit")

    def test_the_shape_helpers_accept_the_shared_fixtures_and_refuse_a_half_card(self) -> None:
        for path in (poc_smoke.SEED_TIGHTEN_FIXTURE, poc_smoke.SEED_DIRTY_LAUNDRY_FIXTURE, poc_smoke.FAKE_GENERATED_FIXTURE):
            with self.subTest(fixture=path.name):
                poc_smoke.require_valid_content(poc_smoke.load_fixture(path), "the curated fixture")

        half = poc_smoke.load_fixture(poc_smoke.FAKE_GENERATED_FIXTURE)
        half["targets"][0]["variants"][0]["example"] = ""
        with self.assertRaises(poc_smoke.SmokeFailure):
            poc_smoke.require_valid_content(half, "a half-written card")

        envelope = {
            "id": "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45",
            "revision": 1,
            "updatedAt": "2026-12-11T10:05:00.412377Z",
            "provenance": {"origin": "generated", "provider": "fake", "model": "fake-deterministic", "promptVersion": "poc-1"},
            "content": poc_smoke.load_fixture(poc_smoke.FAKE_GENERATED_FIXTURE),
        }
        self.assertEqual(poc_smoke.require_valid_card(envelope, "the shared fixture card"), envelope)
        for bad_timestamp in ("2026-12-11T10:05:00+01:00", "2026-12-11T10:05:00.1234567890Z", "2026-12-11 10:05:00Z"):
            with self.subTest(updatedAt=bad_timestamp):
                broken = dict(envelope, updatedAt=bad_timestamp)
                with self.assertRaises(poc_smoke.SmokeFailure):
                    poc_smoke.require_valid_card(broken, "a card with a wrong timestamp")


if __name__ == "__main__":
    unittest.main(verbosity=2)
