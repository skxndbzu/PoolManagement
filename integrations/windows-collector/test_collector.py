import asyncio
from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import sqlite3
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from collector import (BadBatch, Conflict, Ingest, LocalError, RateLimited, Spool, cycle, demo_reader,
                       digest, now, retry_after_seconds, validate)
from readers import desktop_delta, qq_rows, wechat_name
import local_protection

SOURCE = dict(enabled=True, platform="qq", account="tester", groups=[dict(id="r", name="群")])
ENV = {"COLLECTOR_TOKEN": "z" * 32, "COLLECTOR_DEVICE_ID": "unit"}


class Endpoint:
    def __init__(self):
        self.selected = ["r", "unlisted"]
        self.cursor = 0
        self.items = {}
        self.gaps = {}
        self.fail = False
        self.lose_ack = False
        self.lose_gap_ack = False
        self.rate_heartbeat = False
        self.rate_messages = False
        self.conflict_heartbeat = False
        self.conflict_messages = False
        self.conflict_gaps = False
        self.paused = False
        self.credential = "unit-credential"
        self.post_count = 0
        self.healths = []
        self.epochs = {}
        self.selection_version = 0
        self.lease_seconds = 3600
        self.bad_message_receipt = False
        self.bad_gap_receipt = False
        self.bad_message_batches = 0
        self.bad_gap_batches = 0

    def sync_epochs(self):
        current = set(self.selected)
        epochs = {room: token for room, token in self.epochs.items() if room in current}
        for room in sorted(current):
            if room not in epochs:
                self.selection_version += 1
                epochs[room] = f"epoch-{self.selection_version}-{room}"
        self.epochs = epochs

    def post(self, payload):
        self.post_count += 1
        if "health" in payload:
            self.healths.append(payload["health"])
        if self.conflict_heartbeat and not payload.get("messages") and not payload.get("gaps"):
            raise Conflict()
        if self.conflict_messages and payload.get("messages"):
            raise Conflict()
        if self.conflict_gaps and payload.get("gaps"):
            raise Conflict()
        if self.fail:
            raise ConnectionError()
        if payload.get("messages") and self.rate_messages:
            raise RateLimited(30)
        if payload.get("messages") and self.bad_message_batches:
            self.bad_message_batches -= 1
            raise BadBatch(400)
        if payload.get("gaps") and self.bad_gap_batches:
            self.bad_gap_batches -= 1
            raise BadBatch(400)
        if not payload.get("messages") and not payload.get("gaps") and self.rate_heartbeat:
            raise RateLimited(30)
        if not payload.get("messages") and not self.paused:
            self.sync_epochs()
        accepted = 0
        rejected = []
        if payload["messages"]:
            assert payload["cursor"] == self.cursor + 1
            self.cursor += 1
            for row in payload["messages"]:
                assert row["room"] in self.selected
                token = self.epochs.get(row["room"])
                if row.get("epoch") and token and row["epoch"] != token:
                    rejected.append(row["id"])
                    continue
                if row["id"] not in self.items:
                    self.items[row["id"]] = row
                    accepted += 1
            if self.lose_ack:
                raise ConnectionError()
        gap_accepted = 0
        gaps_rejected = []
        gaps = payload.get("gaps", [])
        if gaps:
            assert not payload["messages"]
            for gap in gaps:
                assert gap["room"] in self.selected
                token = self.epochs.get(gap["room"])
                if not token or gap.get("epoch") != token:
                    gaps_rejected.append(gap["id"])
                    continue
                if gap["id"] not in self.gaps:
                    self.gaps[gap["id"]] = gap
                    gap_accepted += 1
            if self.lose_gap_ack:
                raise ConnectionError()
        if self.bad_message_receipt and len(payload.get("messages", [])) >= 2:
            rejected = [payload["messages"][0]["id"]] * 2
            accepted = 0
        if self.bad_gap_receipt and len(gaps) >= 2:
            gaps_rejected = [gaps[0]["id"]] * 2
            gap_accepted = 0
        return dict(cursor=self.cursor, selected=[] if self.paused else self.selected, accepted=accepted,
                    duplicates=len(payload["messages"]) - accepted - len(rejected),
                    rejected=rejected,
                    epochs=dict(self.epochs),
                    gaps_accepted=gap_accepted,
                    gaps_duplicates=len(gaps) - gap_accepted - len(gaps_rejected),
                    gaps_rejected=gaps_rejected,
                    lease_seconds=self.lease_seconds)


class CollectorTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "spool.sqlite"
        self.db = Spool(self.path)
        self.addCleanup(self.db.db.close)
        self.api = Endpoint()

    def poll(self, reader=demo_reader):
        return asyncio.run(cycle(self.api, SOURCE, self.db, reader))

    def test_examples_disabled_and_ambiguous_rooms_rejected(self):
        example = json.loads(Path(__file__).with_name("config.example.json").read_text("utf-8-sig"))
        for source in example["sources"]:
            with self.assertRaises(ValueError):
                validate(source)
            validate(dict(source, enabled=True))
        for rooms in ([], [dict(id="r", name="A B"), dict(id="s", name="AB")]):
            with self.assertRaises(ValueError):
                validate(dict(SOURCE, groups=rooms))

    def test_transport(self):
        for endpoint in ("http://localhost/api/groups/ingest", "https://a:b@host/api/groups/ingest",
                         "https://example.org/login", "http://example.org/huoke/api/groups/ingest"):
            with patch.dict(os.environ, dict(ENV, COLLECTOR_ENDPOINT=endpoint), clear=True):
                with self.assertRaises(ValueError):
                    Ingest(True)
        with patch.dict(os.environ, dict(ENV, COLLECTOR_ENDPOINT="http://127.0.0.1/api/groups/ingest"), clear=True):
            with self.assertRaises(ValueError):
                Ingest(True)
            with self.assertRaises(ValueError):
                Ingest(False)
            with patch.dict(os.environ, COLLECTOR_DEVICE_ID="windows-preview"):
                self.assertIsNone(Ingest(True).context)
                with self.assertRaises(ValueError):
                    Ingest(False)
        with patch.dict(os.environ, dict(ENV, COLLECTOR_ENDPOINT="https://example.org/api/groups/ingest"), clear=True):
            self.assertTrue(Ingest(False).context.check_hostname)
            with self.assertRaises(ValueError):
                Ingest(True)

    def test_offline_title_change_invalidates_permission(self):
        self.poll()
        self.api.fail = True
        changed = dict(SOURCE, groups=[dict(id="r", name="另一个群")])
        async def forbidden(*args):
            self.fail("must not read")
        self.assertFalse(asyncio.run(cycle(self.api, changed, self.db, forbidden)))
        self.assertEqual(self.db.get("selected"), [])

    def test_unselected_no_reads(self):
        self.api.selected = ["unlisted"]
        self.assertTrue(self.poll())
        self.assertFalse(self.api.items)
        self.assertEqual(self.db.pending(), 0)
        self.assertIsNone(self.db.get("last:r"))

    def test_lost_receipt_after_commit_then_restart(self):
        self.api.lose_ack = True
        with patch("collector.time.time", return_value=1000.0):
            self.assertFalse(self.poll())
        self.assertEqual(self.db.pending(), 1)
        self.assertEqual(self.db.get("transient_failures"), 1)
        self.assertEqual(self.db.get("retry_until"), 1030.0)
        self.db.db.close()
        self.db = Spool(self.path)
        self.addCleanup(self.db.db.close)
        self.api.lose_ack = False
        with patch("collector.time.time", return_value=1031.0):
            self.assertTrue(self.poll())
        self.assertEqual(self.db.pending(), 0)
        self.assertEqual(len(self.api.items), 1)
        self.assertEqual(self.db.get("transient_failures"), 0)
        self.assertEqual(self.db.get("retry_until"), 0)

    def test_transient_upload_backoff_grows_and_resets(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.db.append("r", [dict(id="backoff-1", room="r", sender="u", label="n",
                                  body="retry me", published=now())], True)
        self.api.lose_ack = True
        with patch("collector.time.time", return_value=1000.0):
            self.assertFalse(self.poll(waiting))
        self.assertEqual(self.db.get("transient_failures"), 1)
        self.assertEqual(self.db.get("retry_until"), 1030.0)
        before = self.api.post_count
        with patch("collector.time.time", return_value=1020.0):
            self.assertFalse(self.poll(waiting))
        self.assertEqual(self.api.post_count, before)
        with patch("collector.time.time", return_value=1031.0):
            self.assertFalse(self.poll(waiting))
        self.assertEqual(self.db.get("transient_failures"), 2)
        self.assertEqual(self.db.get("retry_until"), 1091.0)
        self.api.lose_ack = False
        with patch("collector.time.time", return_value=1092.0):
            self.assertTrue(self.poll(waiting))
        self.assertEqual(self.db.get("transient_failures"), 0)
        self.assertEqual(self.db.get("retry_until"), 0)
        self.assertEqual(self.db.pending(), 0)

    def test_duplicate_rejected_message_ids_do_not_ack_batch(self):
        async def waiting(*args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        events = [
            dict(id="a", room="r", sender="s", label="张", body="甲", published=now()),
            dict(id="b", room="r", sender="s", label="张", body="乙", published=now()),
        ]
        self.db.append("r", events, [])
        self.api.bad_message_receipt = True
        with self.assertRaises(ValueError):
            self.poll(waiting)
        self.assertEqual(self.db.pending(), 2)

    def test_duplicate_rejected_gap_ids_do_not_ack_batch(self):
        async def waiting(*args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.assertTrue(desktop_delta(self.db, "r", [("张", "甲")]))
        self.assertTrue(desktop_delta(self.db, "r", [("张", "乙")]))
        self.assertTrue(desktop_delta(self.db, "r", [("张", "丙")]))
        self.assertEqual(len(self.db.gaps()), 2)
        self.api.bad_gap_receipt = True
        with self.assertRaises(ValueError):
            self.poll(waiting)
        self.assertEqual(len(self.db.gaps()), 2)

    def test_reselect_rejects_stale_batch_and_clears_queue(self):
        async def waiting(*args):
            return "waiting"

        self.api.fail = True
        with patch("collector.time.time", return_value=1000.0):
            self.assertFalse(self.poll())
        self.assertEqual(self.db.pending(), 0)
        self.api.fail = False
        with patch("collector.time.time", return_value=1031.0):
            self.poll(waiting)
        old_token = self.db.get("epochs")["r"]
        self.api.fail = True
        with patch("collector.time.time", return_value=2000.0):
            self.assertFalse(self.poll())
        self.assertEqual(self.db.pending(), 1)
        self.api.fail = False
        self.api.selected = []
        with patch("collector.time.time", return_value=2031.0):
            self.poll()
        self.assertEqual(self.db.pending(), 1)
        self.api.selected = ["r"]
        with patch("collector.time.time", return_value=2062.0):
            self.poll()
        self.assertEqual(self.db.pending(), 0)
        self.assertEqual(self.api.items, {})
        new_token = self.db.get("epochs")["r"]
        self.assertNotEqual(new_token, old_token)
        self.assertEqual(self.api.epochs["r"], new_token)

    def test_offline_reading_stops_at_authorization_lease(self):
        calls = []

        async def reader(*args):
            calls.append(1)
            return "waiting"

        with patch("collector.time.time", return_value=1000.0):
            self.assertTrue(self.poll(reader))
        self.assertEqual(len(calls), 1)
        self.assertEqual(self.db.get("lease_until"), 4600.0)
        self.api.fail = True
        with patch("collector.time.time", return_value=4599.0):
            self.assertFalse(asyncio.run(cycle(self.api, SOURCE, self.db, reader)))
        self.assertEqual(len(calls), 2)
        with patch("collector.time.time", return_value=4600.0):
            self.assertFalse(asyncio.run(cycle(self.api, SOURCE, self.db, reader)))
        self.assertEqual(len(calls), 2)

    def test_heartbeat_transient_backoff_grows_and_resets(self):
        self.api.fail = True
        with patch("collector.time.time", return_value=1000.0):
            self.assertFalse(self.poll())
        self.assertEqual(self.db.get("transient_failures"), 1)
        self.assertEqual(self.db.get("retry_until"), 1030.0)
        self.api.fail = False
        before = self.api.post_count
        with patch("collector.time.time", return_value=1020.0):
            self.assertFalse(self.poll())
        self.assertEqual(self.api.post_count, before)
        with patch("collector.time.time", return_value=1031.0):
            self.assertTrue(self.poll())
        self.assertEqual(self.db.get("transient_failures"), 0)
        self.assertEqual(self.db.get("retry_until"), 0)

    def test_cycle_exposes_the_lease_deadline_to_the_reader(self):
        seen = []

        async def reader(source, spool, selected):
            seen.append(spool.lease_until)
            return "waiting"

        with patch("collector.time.time", return_value=1000.0):
            self.assertTrue(self.poll(reader))
        self.assertEqual(seen, [4600.0])

    def test_desktop_delta_refuses_writes_after_lease_expiry(self):
        self.assertTrue(desktop_delta(self.db, "r", [("张", "甲")]))
        before = self.db.get("last:r")
        self.db.lease_until = 100.0
        with patch("collector.time.time", return_value=101.0):
            self.assertFalse(desktop_delta(self.db, "r", [("张", "乙")]))
        self.assertEqual(self.db.get("last:r"), before)
        self.assertEqual(self.db.pending(), 0)
        self.assertEqual(self.db.gaps(), [])

    def test_missing_authorization_lease_fails_closed(self):
        self.api.lease_seconds = None

        async def forbidden(*args):
            self.fail("must not read without a server lease")

        self.assertTrue(self.poll(forbidden))
        self.assertEqual(self.db.get("lease_until"), 0)
        self.assertEqual(self.db.pending(), 0)

    def test_permission_failure_invalidates_offline_read_selection(self):
        self.poll()
        with patch.object(self.api, "post", side_effect=PermissionError()):
            with self.assertRaises(PermissionError):
                self.poll()
        self.assertEqual(self.db.get("selected"), [])

    def test_snapshot_alignment_and_no_history(self):
        for view in ("ab", "ab", "bcc", "bcc", "xyz"):
            desktop_delta(self.db, "r", [("张", body) for body in view])
        _, rows = self.db.batch({"r"})
        self.assertEqual([r["body"] for r in rows], ["c", "c"])
        self.assertNotEqual(rows[0]["id"], rows[1]["id"])

    def test_first_snapshot_only_establishes_baseline(self):
        self.db.set("last_at:r", None)
        desktop_delta(self.db, "r", [("张", "甲乙丙"), ("张", "丁戊己")])
        self.assertEqual(self.db.batch({"r"}), ([], []))
        self.assertEqual(self.db.gaps("r"), [])
        self.assertIsNotNone(self.db.get("last_at:r"))
        self.assertEqual(len(self.db.get("last:r")), 2)

    def test_equal_bodies_remain_separate_utterances(self):
        desktop_delta(self.db, "r", [("张", "重复")])
        desktop_delta(self.db, "r", [("张", "重复"), ("张", "重复"), ("张", "重复")])
        _, events = self.db.batch({"r"})
        self.assertEqual([event["body"] for event in events], ["重复", "重复"])
        self.assertEqual(len({event["id"] for event in events}), 2)
        self.assertEqual(self.db.gaps("r"), [])

    def test_ocr_noise_can_anchor_without_losing_new_suffix(self):
        old = [("Alice", "这是一条很长的测试消息"), ("Alice", "第二条消息同样很长需要比对")]
        new = [("alice", "这是一条很长的测试消息"), ("ALICE", "第二条消息同样很长需要比对！"),
               ("Alice", "新增消息")]
        desktop_delta(self.db, "r", old)
        desktop_delta(self.db, "r", new)
        _, events = self.db.batch({"r"})
        self.assertEqual([event["body"] for event in events], ["新增消息"])
        self.assertEqual(self.db.gaps("r"), [])

    def test_no_overlap_records_gap_and_resets_baseline(self):
        desktop_delta(self.db, "r", [("张", "旧一"), ("张", "旧二")])
        first_seen = self.db.get("last_at:r")
        desktop_delta(self.db, "r", [("张", "全新一"), ("张", "全新二")])
        self.assertEqual(self.db.batch({"r"}), ([], []))
        gaps = self.db.gaps("r")
        self.assertEqual(len(gaps), 1)
        gap = gaps[0]
        self.assertEqual(gap["reason"], "no_reliable_overlap")
        self.assertEqual(gap["previous_observed"], first_seen)
        self.assertEqual(gap["detail"], {"previous_rows": 2, "current_rows": 2,
                                         "legacy_baseline": False})
        self.assertNotIn("旧一", repr(gap))
        desktop_delta(self.db, "r", [("张", "全新一"), ("张", "全新二"), ("张", "新消息")])
        _, events = self.db.batch({"r"})
        self.assertEqual([event["body"] for event in events], ["新消息"])
        self.assertEqual(len(self.db.gaps("r")), 1)

    def test_retraction_or_rollback_is_a_gap_not_a_new_message(self):
        desktop_delta(self.db, "r", [("张", "甲"), ("张", "乙"), ("张", "丙")])
        desktop_delta(self.db, "r", [("张", "甲"), ("张", "丙")])
        desktop_delta(self.db, "r", [("张", "甲")])
        self.assertEqual(self.db.batch({"r"}), ([], []))
        self.assertEqual(len(self.db.gaps("r")), 2)

    def test_local_crop_with_overlap_emits_only_the_suffix(self):
        desktop_delta(self.db, "r", [("张", "甲"), ("张", "乙"), ("张", "丙"), ("张", "丁")])
        desktop_delta(self.db, "r", [("张", "丙"), ("张", "丁"), ("张", "戊")])
        _, events = self.db.batch({"r"})
        self.assertEqual([event["body"] for event in events], ["戊"])
        self.assertEqual(self.db.gaps("r"), [])

    def test_legacy_hash_baseline_still_aligns_once(self):
        self.db.set("last:r", [digest(("张", "甲乙丙")), digest(("张", "丁戊己"))])
        desktop_delta(self.db, "r", [("张", "甲乙丙"), ("张", "丁戊己"), ("张", "庚辛")])
        _, events = self.db.batch({"r"})
        self.assertEqual([event["body"] for event in events], ["庚辛"])
        self.assertEqual(self.db.gaps("r"), [])

    def test_single_short_fuzzy_row_is_not_a_reliable_anchor(self):
        desktop_delta(self.db, "r", [("张", "今天天气真不错啊")])
        desktop_delta(self.db, "r", [("张", "今天天气真不错啊！"), ("张", "新消息")])
        self.assertEqual(self.db.batch({"r"}), ([], []))
        self.assertEqual(len(self.db.gaps("r")), 1)

    def test_rate_limit_parser(self):
        self.assertEqual(retry_after_seconds(None), 30)
        self.assertEqual(retry_after_seconds("7"), 7)
        self.assertEqual(retry_after_seconds("0"), 1)
        self.assertEqual(retry_after_seconds("9999"), 300)
        self.assertEqual(retry_after_seconds("bad"), 30)

    def test_ingest_maps_http_429_with_retry_after(self):
        class Response:
            status = 429

            def getheader(self, name):
                self.assert_header = name
                return "17"

            def read(self, _size):
                return b""

        class Connection:
            def __init__(self, *_args, **_kwargs):
                pass

            def request(self, *_args, **_kwargs):
                pass

            def getresponse(self):
                return Response()

            def close(self):
                pass

        environment = dict(ENV, COLLECTOR_ENDPOINT="http://127.0.0.1/api/groups/ingest",
                           COLLECTOR_DEVICE_ID="windows-preview")
        with patch.dict(os.environ, environment, clear=True), \
                patch("collector.http.client.HTTPConnection", Connection):
            with self.assertRaises(RateLimited) as raised:
                Ingest(True).post({"messages": [], "cursor": 0})
        self.assertEqual(raised.exception.retry_after, 17)

    def test_ingest_maps_http_400_to_bad_batch(self):
        class Response:
            status = 400

            def read(self, _size):
                return b""

        class Connection:
            def __init__(self, *_args, **_kwargs):
                pass

            def request(self, *_args, **_kwargs):
                pass

            def getresponse(self):
                return Response()

            def close(self):
                pass

        environment = dict(ENV, COLLECTOR_ENDPOINT="http://127.0.0.1/api/groups/ingest",
                           COLLECTOR_DEVICE_ID="windows-preview")
        with patch.dict(os.environ, environment, clear=True), \
                patch("collector.http.client.HTTPConnection", Connection):
            with self.assertRaises(BadBatch) as raised:
                Ingest(True).post({"messages": [], "cursor": 0})
        self.assertEqual(str(raised.exception), "ingest 400")

    def test_rate_limit_keeps_selection_and_local_sampling(self):
        async def waiting(*_args):
            return "waiting"

        produced = []

        async def produce(source, spool, selected):
            if not produced:
                spool.append("r", [dict(id="rate-1", room="r", sender="u", label="访客",
                                        body="本地待传", published=now())], True)
                produced.append(True)
            return "ready"

        self.assertTrue(self.poll(waiting))
        self.assertEqual(self.db.get("selected"), ["r"])
        self.api.rate_heartbeat = True
        with patch("collector.time.time", return_value=1000.0):
            self.assertFalse(self.poll(produce))
        self.assertEqual(self.db.get("selected"), ["r"])
        self.assertEqual(self.db.get("retry_until"), 1030.0)
        self.assertEqual(self.db.pending(), 1)
        before = self.api.post_count
        with patch("collector.time.time", return_value=1020.0):
            self.assertFalse(self.poll(waiting))
        self.assertEqual(self.api.post_count, before)
        self.assertEqual(self.db.pending(), 1)
        self.api.rate_heartbeat = False
        with patch("collector.time.time", return_value=1031.0):
            self.assertTrue(self.poll(waiting))
        self.assertEqual(self.db.pending(), 0)
        self.assertEqual(self.db.get("retry_until"), 0)

    def test_rate_limit_on_message_push_keeps_pending(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.db.append("r", [dict(id="rate-2", room="r", sender="u", label="访客",
                                  body="本地待传", published=now())], True)
        self.api.rate_messages = True
        with patch("collector.time.time", return_value=2000.0):
            self.assertFalse(self.poll(waiting))
        self.assertEqual(self.db.pending(), 1)
        self.assertEqual(self.api.cursor, 0)
        self.assertEqual(self.db.get("selected"), ["r"])
        self.assertEqual(self.db.get("retry_until"), 2030.0)
        self.api.rate_messages = False
        with patch("collector.time.time", return_value=2031.0):
            self.assertTrue(self.poll(waiting))
        self.assertEqual(self.db.pending(), 0)

    def test_bad_message_batch_is_quarantined_and_later_batch_uploads(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        events = [dict(id=f"bad-{i}", room="r", sender="s", label="n",
                       body=f"body-{i}", published=now()) for i in range(1, 52)]
        self.db.append("r", events, True)
        self.api.bad_message_batches = 1
        output = io.StringIO()
        with redirect_stdout(output):
            self.poll(waiting)
        self.assertEqual(self.api.items, {})
        self.assertEqual(self.db.pending(), 51)
        self.assertEqual(self.db.quarantined_rooms(), {"r"})
        self.assertEqual(self.db.db.execute(
            "SELECT count(*) FROM queue WHERE quarantined=1").fetchone()[0], 50)
        remaining, rows = self.db.batch({"r"})
        self.assertEqual([row["id"] for row in rows], ["bad-51"])
        self.assertIn("quarantine messages 50 http_400", output.getvalue())
        with redirect_stdout(io.StringIO()):
            self.assertTrue(self.poll(waiting))
        self.assertEqual([item["id"] for item in self.api.items.values()], ["bad-51"])
        self.assertEqual(self.db.pending(), 50)
        room = {item["room"]: item for item in self.api.healths[-1]["rooms"]}["r"]
        self.assertEqual(room["status"], "error")
        self.assertEqual(room["fault"], "upload_rejected")

    def test_quarantine_survives_restart_and_keeps_rows_hidden_from_batches(self):
        event = dict(id="persist-q", room="r", sender="s", label="n",
                     body="kept locally", published=now())
        self.db.append("r", [event], True)
        ids, _ = self.db.batch({"r"})
        self.db.quarantine("messages", ids, "http_400")
        self.db.db.close()
        self.db = Spool(self.path)
        self.addCleanup(self.db.db.close)
        self.assertEqual(self.db.pending(), 1)
        self.assertEqual(self.db.quarantined_rooms(), {"r"})
        self.assertEqual(self.db.batch({"r"}), ([], []))
        self.assertEqual(self.db.db.execute(
            "SELECT quarantine_reason FROM queue WHERE mid='persist-q'").fetchone()[0], "http_400")

    def test_requeue_quarantine_restores_message_and_gap_rows(self):
        event = dict(id="requeue-msg", room="r", sender="s", label="n",
                     body="retry after operator fix", published=now())
        gap = dict(id="requeue-gap", room="r", observed=now(), previous_observed=None,
                   reason="no_overlap", detail={"source": "test"})
        self.db.append("r", [event], True, gap=gap)
        ids, _ = self.db.batch({"r"})
        gids, _ = self.db.batch_gaps({"r"})
        self.db.quarantine("messages", ids, "http_400")
        self.db.quarantine("gaps", gids, "http_413")
        self.assertEqual(self.db.quarantined_rooms(), {"r"})
        self.assertEqual(self.db.requeue_quarantine(), 2)
        self.assertEqual(self.db.quarantined_rooms(), set())
        self.assertEqual([row["id"] for row in self.db.batch({"r"})[1]], ["requeue-msg"])
        self.assertEqual([row["id"] for row in self.db.batch_gaps({"r"})[1]], ["requeue-gap"])

    def test_bad_gap_batch_is_quarantined_and_keeps_gap_rows(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.assertTrue(desktop_delta(self.db, "r", [("张", "甲")]))
        self.assertTrue(desktop_delta(self.db, "r", [("张", "乙")]))
        self.assertTrue(desktop_delta(self.db, "r", [("张", "丙")]))
        self.assertEqual(len(self.db.gaps("r")), 2)
        self.api.bad_gap_batches = 1
        output = io.StringIO()
        with redirect_stdout(output):
            self.poll(waiting)
        self.assertEqual(self.api.gaps, {})
        self.assertEqual(self.db.batch_gaps({"r"}), ([], []))
        self.assertEqual(len(self.db.gaps("r")), 2)
        self.assertEqual(self.db.quarantined_rooms(), {"r"})
        self.assertEqual(self.db.db.execute(
            "SELECT count(*) FROM gaps WHERE quarantined=1").fetchone()[0], 2)
        self.assertIn("quarantine gaps 2 http_400", output.getvalue())

    def test_heartbeat_conflict_stops_without_reads_or_ack(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.db.append("r", [dict(id="conflict-1", room="r", sender="u", label="n",
                                  body="secret-body", published=now())], True)
        self.db.append("r", [], True, observed=now(),
                       gap=dict(id="conflict-gap", room="r", observed=now(),
                                previous_observed=None, reason="no_overlap", detail={}))
        selected = self.db.get("selected")
        epochs = self.db.get("epochs")
        self.api.conflict_heartbeat = True
        calls = []

        async def reader(*_args):
            calls.append(1)
            return "waiting"

        output = io.StringIO()
        with redirect_stdout(output):
            self.assertFalse(self.poll(reader))
        self.assertEqual(calls, [])
        self.assertEqual(self.db.pending(), 1)
        self.assertEqual(len(self.db.gaps("r")), 1)
        self.assertEqual(self.db.get("selected"), selected)
        self.assertEqual(self.db.get("epochs"), epochs)
        self.assertEqual(self.db.get("lease_until"), 0)
        self.assertEqual(self.db.get("status"), "error")
        conflict = self.db.get("conflict")
        self.assertEqual(conflict["code"], "source_binding_conflict")
        self.assertEqual(conflict["operation"], "heartbeat")
        self.assertEqual(conflict["action"], "rotate_credential")
        self.assertEqual(conflict["credential"], self.api.credential)
        self.assertEqual(self.api.items, {})
        self.assertNotIn("secret-body", output.getvalue())
        self.assertNotIn(self.api.credential, output.getvalue())
        before = self.api.post_count
        with patch("collector.time.time", return_value=10**12):
            for _ in range(3):
                self.assertFalse(self.poll(reader))
        self.assertEqual(self.api.post_count, before)
        self.assertEqual(calls, [])
        self.assertEqual(self.db.pending(), 1)
        self.assertEqual(len(self.db.gaps("r")), 1)

    def test_message_conflict_backs_off_without_latch_and_keeps_queue(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.db.append("r", [dict(id="conflict-2", room="r", sender="u", label="n",
                                  body="secret-body", published=now())], True)
        self.db.append("r", [], True, observed=now(),
                       gap=dict(id="conflict-gap-2", room="r", observed=now(),
                                previous_observed=None, reason="no_overlap", detail={}))
        selected = self.db.get("selected")
        epochs = self.db.get("epochs")
        self.api.conflict_messages = True
        calls = []

        async def reader(*_args):
            calls.append(1)
            return "waiting"

        output = io.StringIO()
        with patch("collector.time.time", return_value=1000.0), redirect_stdout(output):
            self.assertFalse(self.poll(reader))
        self.assertEqual(calls, [1])
        self.assertEqual(self.db.pending(), 1)
        self.assertEqual(len(self.db.gaps("r")), 1)
        self.assertEqual(self.api.items, {})
        self.assertEqual(self.api.gaps, {})
        self.assertEqual(self.api.cursor, 0)
        self.assertEqual(self.db.get("selected"), selected)
        self.assertEqual(self.db.get("epochs"), epochs)
        self.assertEqual(self.db.get("lease_until"), 0)
        self.assertEqual(self.db.get("retry_until"), 1030.0)
        self.assertIsNone(self.db.get("conflict"))
        self.assertNotIn("secret-body", output.getvalue())
        self.assertNotIn(self.api.credential, output.getvalue())
        before = self.api.post_count
        with patch("collector.time.time", return_value=1010.0):
            self.assertFalse(self.poll(reader))
        self.assertEqual(self.api.post_count, before)
        self.assertEqual(calls, [1])
        self.assertEqual(self.db.pending(), 1)
        self.assertEqual(len(self.db.gaps("r")), 1)

    def test_message_conflict_then_paused_heartbeat_stops_upload_until_resume(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.db.append("r", [dict(id="conflict-pause", room="r", sender="u", label="n",
                                  body="secret-body", published=now())], True)
        self.api.conflict_messages = True
        calls = []

        async def reader(*_args):
            calls.append(1)
            return "waiting"

        with patch("collector.time.time", return_value=1000.0), redirect_stdout(io.StringIO()):
            self.assertFalse(self.poll(reader))
        self.assertIsNone(self.db.get("conflict"))
        self.assertEqual(self.db.get("retry_until"), 1030.0)
        self.assertEqual(calls, [1])

        self.api.conflict_messages = False
        self.api.paused = True
        with patch("collector.time.time", return_value=1010.0):
            self.assertFalse(self.poll(reader))
        self.assertEqual(calls, [1])
        self.assertEqual(self.db.pending(), 1)

        before = self.api.post_count
        with patch("collector.time.time", return_value=1031.0):
            self.assertTrue(self.poll(reader))
        self.assertEqual(self.api.post_count, before + 1)
        self.assertEqual(calls, [1])
        self.assertEqual(self.db.get("selected"), [])
        self.assertEqual(self.db.pending(), 1)
        self.assertEqual(self.api.items, {})
        self.assertEqual(self.db.get("retry_until"), 0)
        self.assertIsNone(self.db.get("conflict"))

        # A paused read keeps returning 200/empty selected: no upload/read loop.
        before = self.api.post_count
        with patch("collector.time.time", return_value=1046.0):
            self.assertTrue(self.poll(reader))
        self.assertEqual(self.api.post_count, before + 1)
        self.assertEqual(calls, [1])
        self.assertEqual(self.db.pending(), 1)

        self.api.paused = False
        with patch("collector.time.time", return_value=1061.0):
            self.assertTrue(self.poll(reader))
        self.assertEqual(len(calls), 2)
        self.assertEqual(self.db.pending(), 0)
        self.assertEqual(self.api.items["conflict-pause"]["body"], "secret-body")

    def test_message_conflict_then_heartbeat_conflict_latches_binding(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.db.append("r", [dict(id="conflict-binding", room="r", sender="u", label="n",
                                  body="secret-body", published=now())], True)
        selected = self.db.get("selected")
        epochs = self.db.get("epochs")
        self.api.conflict_messages = True
        calls = []

        async def reader(*_args):
            calls.append(1)
            return "waiting"

        with patch("collector.time.time", return_value=3000.0), redirect_stdout(io.StringIO()):
            self.assertFalse(self.poll(reader))
        self.assertIsNone(self.db.get("conflict"))
        self.assertEqual(self.db.get("retry_until"), 3030.0)

        self.api.conflict_messages = False
        self.api.conflict_heartbeat = True
        with patch("collector.time.time", return_value=3031.0), redirect_stdout(io.StringIO()):
            self.assertFalse(self.poll(reader))
        conflict = self.db.get("conflict")
        self.assertEqual(conflict["code"], "source_binding_conflict")
        self.assertEqual(conflict["operation"], "heartbeat")
        self.assertEqual(self.db.pending(), 1)
        self.assertEqual(self.api.items, {})
        self.assertEqual(calls, [1])
        self.assertEqual(self.db.get("selected"), selected)
        self.assertEqual(self.db.get("epochs"), epochs)
        self.assertEqual(self.db.get("lease_until"), 0)

    def test_gap_conflict_backs_off_without_latch_and_keeps_gap(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.assertTrue(desktop_delta(self.db, "r", [("张", "甲")]))
        self.assertTrue(desktop_delta(self.db, "r", [("张", "乙")]))
        self.assertEqual(len(self.db.gaps("r")), 1)
        selected = self.db.get("selected")
        epochs = self.db.get("epochs")
        self.api.conflict_gaps = True
        calls = []

        async def reader(*_args):
            calls.append(1)
            return "waiting"

        with patch("collector.time.time", return_value=2000.0), redirect_stdout(io.StringIO()):
            self.assertFalse(self.poll(reader))
        self.assertEqual(calls, [1])
        self.assertEqual(self.db.pending(), 0)
        self.assertEqual(len(self.db.gaps("r")), 1)
        self.assertEqual(self.api.gaps, {})
        self.assertEqual(self.db.get("selected"), selected)
        self.assertEqual(self.db.get("epochs"), epochs)
        self.assertEqual(self.db.get("lease_until"), 0)
        self.assertEqual(self.db.get("retry_until"), 2030.0)
        self.assertIsNone(self.db.get("conflict"))
        before = self.api.post_count
        with patch("collector.time.time", return_value=2010.0):
            self.assertFalse(self.poll(reader))
        self.assertEqual(self.api.post_count, before)
        self.assertEqual(calls, [1])
        self.assertEqual(len(self.db.gaps("r")), 1)

    def test_ingest_maps_http_409_to_conflict_and_403_fail_closed(self):
        class Response:
            def getheader(self, _name):
                return None

            def read(self, _size):
                return b""

        class Connection:
            def __init__(self, *_args, **_kwargs):
                pass

            def request(self, *_args, **_kwargs):
                pass

            def getresponse(self):
                return Response()

            def close(self):
                pass

        environment = dict(ENV, COLLECTOR_ENDPOINT="http://127.0.0.1/api/groups/ingest",
                           COLLECTOR_DEVICE_ID="windows-preview")
        for status, expected in ((409, Conflict), (403, PermissionError), (401, PermissionError)):
            Response.status = status
            with self.subTest(status=status), patch.dict(os.environ, environment, clear=True), \
                    patch("collector.http.client.HTTPConnection", Connection):
                with self.assertRaises(expected):
                    Ingest(True).post({"messages": [], "cursor": 0})

    def test_rotated_credential_clears_conflict_but_keeps_queue(self):
        async def waiting(*_args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        self.db.append("r", [dict(id="conflict-3", room="r", sender="u", label="n",
                                  body="secret-body", published=now())], True)
        self.api.conflict_heartbeat = True
        with redirect_stdout(io.StringIO()):
            self.assertFalse(self.poll(waiting))
        self.assertIsNotNone(self.db.get("conflict"))
        self.api.conflict_heartbeat = False
        self.api.credential = "rotated-credential"
        self.assertTrue(self.poll(waiting))
        self.assertIsNone(self.db.get("conflict"))
        self.assertEqual(self.db.pending(), 0)
        self.assertEqual(self.db.get("selected"), ["r"])
        self.assertEqual(self.api.items["conflict-3"]["body"], "secret-body")

    def test_spool_payloads_and_checkpoints_are_sealed(self):
        self.db.append(
            "r", [dict(id="s1", room="r", sender="u", label="nick", body="secret-body", published=now())],
            [["nick", "secret-body"]], observed=now(),
            gap=dict(id="g1", room="r", observed=now(), previous_observed=None,
                     reason="no_overlap", detail={"secret": "gap-body"}))
        queue = self.db.db.execute("SELECT payload FROM queue").fetchone()[0]
        state = self.db.db.execute("SELECT v FROM state WHERE k='last:r'").fetchone()[0]
        gap = self.db.db.execute("SELECT detail FROM gaps").fetchone()[0]
        for raw, secret in ((queue, "secret-body"), (state, "secret-body"), (gap, "gap-body")):
            self.assertTrue(local_protection.is_sealed_text(raw))
            self.assertNotIn(secret, raw)
        self.assertEqual(self.db.batch({"r"})[1][0]["body"], "secret-body")
        self.assertEqual(self.db.gaps("r")[0]["detail"]["secret"], "gap-body")

    def test_spool_migrates_legacy_plaintext_rows(self):
        self.db.db.close()
        conn = sqlite3.connect(self.path)
        conn.execute("INSERT OR REPLACE INTO state VALUES('legacy', ?)",
                     (json.dumps([["n", "legacy-body"]]),))
        conn.execute("INSERT INTO queue(room,mid,payload) VALUES('r','legacy-id',?)",
                     (json.dumps(dict(id="legacy-id", room="r", sender="u", label="n",
                                      body="legacy-body", published=now())),))
        conn.execute("INSERT INTO gaps(gid,room,observed,previous_observed,reason,detail)"
                     " VALUES('lg','r',?,NULL,'no_overlap',?)",
                     (now(), json.dumps({"secret": "legacy-gap"})))
        conn.commit()
        conn.close()
        reopened = Spool(self.path)
        self.addCleanup(reopened.db.close)
        self.assertEqual(reopened.get("legacy"), [["n", "legacy-body"]])
        for table, column, key, secret in (
                ("state", "v", "k", "legacy-body"), ("queue", "payload", "mid", "legacy-body"),
                ("gaps", "detail", "gid", "legacy-gap")):
            raw = reopened.db.execute(f"SELECT {column} FROM {table}").fetchone()[0]
            self.assertTrue(local_protection.is_sealed_text(raw))
            self.assertNotIn(secret, raw)
        self.assertEqual(reopened.batch({"r"})[1][0]["body"], "legacy-body")
        self.assertEqual(reopened.gaps("r")[0]["detail"]["secret"], "legacy-gap")

    def test_spool_adds_epoch_column_to_legacy_gap_schema(self):
        path = self.path.with_name("legacy-gap-schema.sqlite")
        conn = sqlite3.connect(path)
        conn.executescript("""
            CREATE TABLE state (k TEXT PRIMARY KEY, v TEXT NOT NULL);
            CREATE TABLE queue (
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                room TEXT NOT NULL, mid TEXT NOT NULL, payload TEXT NOT NULL,
                UNIQUE(room, mid)
            );
            CREATE TABLE gaps (
                gid TEXT PRIMARY KEY,
                room TEXT NOT NULL,
                observed TEXT NOT NULL,
                previous_observed TEXT,
                reason TEXT NOT NULL,
                detail TEXT NOT NULL
            );
        """)
        conn.execute(
            "INSERT INTO gaps(gid,room,observed,previous_observed,reason,detail)"
            " VALUES('legacy','r',?,NULL,'no_overlap',?)",
            (now(), json.dumps({"secret": "old-gap"})))
        conn.commit()
        conn.close()
        reopened = Spool(path)
        self.addCleanup(reopened.db.close)
        columns = {row[1] for row in reopened.db.execute("PRAGMA table_info(gaps)")}
        self.assertIn("epoch", columns)
        self.assertIn("quarantined", columns)
        self.assertIn("quarantine_reason", columns)
        queue_columns = {row[1] for row in reopened.db.execute("PRAGMA table_info(queue)")}
        self.assertIn("quarantined", queue_columns)
        self.assertIn("quarantine_reason", queue_columns)
        self.assertEqual(reopened.gaps("r")[0]["epoch"], None)
        self.assertEqual(reopened.gaps("r")[0]["detail"]["secret"], "old-gap")

    def test_spool_pending_quota_requires_ack_before_more_reads(self):
        path = self.path.with_name("quota.sqlite")
        small = Spool(path, max_pending=1)
        self.addCleanup(small.db.close)
        first = dict(id="s1", room="r", sender="u", label="n", body="one", published=now())
        second = dict(id="s2", room="r", sender="u", label="n", body="two", published=now())
        small.append("r", [first], [["n", "one"]])
        with self.assertRaises(LocalError):
            small.append("r", [second], [["n", "two"]])
        self.assertEqual(small.pending(), 1)
        ids, rows = small.batch({"r"})
        self.assertEqual(rows[0]["id"], "s1")
        small.ack(ids)
        small.append("r", [second], [["n", "two"]])
        self.assertEqual(small.pending(), 1)

    def test_new_event_is_stamped_with_current_selection_epoch(self):
        async def waiting(*args):
            return "waiting"

        self.poll(waiting)
        token = self.db.get("epochs")["r"]
        self.poll()
        self.assertEqual(self.api.items["demo-v1"]["epoch"], token)

    def test_heartbeat_reports_per_room_health_and_binding(self):
        observed = now()
        self.db.append(
            "r", [dict(id="h1", room="r", sender="u", label="n", body="b", published=observed)],
            [["n", "b"]], observed=observed)
        with self.db.db:
            self.db.set("last_read:r", observed)
            self.db.set("binding", {"mode": "bound", "rooms": ["r"]})
            self.db.set("room_health:r", {"status": "waiting", "fault": "not_foreground", "at": observed})
        self.poll()
        self.assertTrue(self.api.healths)
        health = self.api.healths[0]
        self.assertEqual(health["binding_mode"], "bound")
        self.assertEqual(health["bound_rooms"], ["r"])
        rooms = {row["room"]: row for row in health["rooms"]}
        self.assertEqual(rooms["r"], {
            "room": "r", "last_read": observed, "last_new": observed,
            "baseline": True, "pending": 1,
            "last_attempt": observed, "status": "waiting", "fault": "not_foreground",
        })

    def test_local_gap_upload_heartbeat_and_ack(self):
        async def waiting(*args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        desktop_delta(self.db, "r", [("张", "甲")])
        desktop_delta(self.db, "r", [("张", "乙")])
        self.assertEqual(len(self.db.gaps("r")), 1)
        self.assertTrue(self.poll(waiting))
        self.assertEqual(len(self.api.gaps), 1)
        self.assertEqual(self.db.gaps(), [])

    def test_gap_upload_retries_after_lost_receipt(self):
        async def waiting(*args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        desktop_delta(self.db, "r", [("张", "甲")])
        desktop_delta(self.db, "r", [("张", "乙")])
        self.api.lose_gap_ack = True
        with patch("collector.time.time", return_value=2000.0):
            self.assertFalse(self.poll(waiting))
        self.assertEqual(len(self.db.gaps("r")), 1)
        self.assertEqual(len(self.api.gaps), 1)
        self.assertEqual(self.db.get("transient_failures"), 1)
        self.assertEqual(self.db.get("retry_until"), 2030.0)
        self.api.lose_gap_ack = False
        with patch("collector.time.time", return_value=2031.0):
            self.assertTrue(self.poll(waiting))
        self.assertEqual(self.db.gaps("r"), [])
        self.assertEqual(len(self.api.gaps), 1)

    def test_legacy_gap_without_epoch_is_rejected_and_removed(self):
        async def waiting(*args):
            return "waiting"

        # These gaps were created before a selection epoch was obtained.
        desktop_delta(self.db, "r", [("张", "甲")])
        desktop_delta(self.db, "r", [("张", "乙")])
        self.assertIsNone(self.db.gaps("r")[0]["epoch"])
        self.assertTrue(self.poll(waiting))
        self.assertEqual(self.api.gaps, {})
        self.assertEqual(self.db.gaps(), [])

    def test_gap_retains_creation_epoch_after_reselection(self):
        async def waiting(*args):
            return "waiting"

        self.assertTrue(self.poll(waiting))
        old_epoch = self.db.get("epochs")["r"]
        desktop_delta(self.db, "r", [("张", "甲")])
        desktop_delta(self.db, "r", [("张", "乙")])
        gap = self.db.gaps("r")[0]
        self.assertEqual(gap["epoch"], old_epoch)

        self.api.selected = []
        self.assertTrue(self.poll(waiting))
        self.api.selected = ["r"]
        self.assertTrue(self.poll(waiting))
        self.assertEqual(self.db.gaps(), [])
        self.assertEqual(self.api.gaps, {})

    def test_qq_skips_self_and_messages_without_sender(self):
        def node(cls, name="", children=(), kind="GroupControl"):
            return SimpleNamespace(ClassName=cls, Name=name, GetChildren=lambda: children, ControlTypeName=kind)
        text = node("", "测试消息", kind="TextControl")
        body = node("message-content__wrapper", children=[text])
        sender = node("avatar-span", "用户")
        pane = node("pane", children=[node("message", children=[body]),
                                      node("message", children=[sender, body, node("message-container--self")]),
                                      node("message", children=[sender, body])])
        self.assertEqual(list(qq_rows(pane)), [("用户", "测试消息")])

    def test_qq_current_message_classes_and_self_container(self):
        def node(cls, name="", children=(), kind="GroupControl"):
            return SimpleNamespace(ClassName=cls, Name=name, GetChildren=lambda: children, ControlTypeName=kind)
        text = node("", "当前消息", kind="TextControl")
        body = node("msg-content-container container--others mix-message__container", children=[text])
        sender = node("avatar-span", "用户")
        own = node("msg-content-container container--self mix-message__container", children=[text])
        pane = node("pane", children=[node("message", children=[sender, body]),
                                      node("message", children=[sender, own])])
        self.assertEqual(list(qq_rows(pane)), [("用户", "当前消息")])

    def test_collector_never_activates_windows(self):
        folder = Path(__file__).parent
        for name in ("collector.py", "readers.py", "window_targets.py", "window_bindings.py", "window_bind.py"):
            text = (folder / name).read_text("utf-8")
            for api in ("SetForegroundWindow", "ShowWindow(", "BringWindowToTop",
                        "AttachThreadInput", "SetWindowPos(", "SendInput", "mouse_event"):
                self.assertNotIn(api, text, f"{name} must not activate windows ({api})")

    def test_ocr_requires_exact_group_and_member_count(self):
        self.assertEqual(wechat_name("测 试 群 （ 12 ）", {"测试群": "r"}), "r")
        self.assertEqual(wechat_name("测 试 × 群 （ 12 ）", {"测试x群": "r"}), "r")
        for title in ("测试群", "其它群（12）", "测试群（12）其他"):
            self.assertIsNone(wechat_name(title, {"测试群": "r"}))


if __name__ == "__main__":
    unittest.main()
