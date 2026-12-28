import asyncio
import json
import os
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from collector import Ingest, Spool, cycle, demo_reader, validate
from readers import desktop_delta, qq_rows, wechat_name

SOURCE = dict(enabled=True, platform="qq", account="tester", groups=[dict(id="r", name="群")])
ENV = {"COLLECTOR_TOKEN": "z" * 32, "COLLECTOR_DEVICE_ID": "unit"}


class Endpoint:
    def __init__(self):
        self.selected = ["r", "unlisted"]
        self.cursor = 0
        self.items = {}
        self.fail = False
        self.lose_ack = False

    def post(self, payload):
        if self.fail:
            raise ConnectionError()
        accepted = 0
        if payload["messages"]:
            assert payload["cursor"] == self.cursor + 1
            self.cursor += 1
            for row in payload["messages"]:
                assert row["room"] in self.selected
                if row["id"] not in self.items:
                    self.items[row["id"]] = row
                    accepted += 1
            if self.lose_ack:
                raise ConnectionError()
        return dict(cursor=self.cursor, selected=self.selected, accepted=accepted,
                    duplicates=len(payload["messages"]) - accepted)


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
        with self.assertRaises(ConnectionError):
            self.poll()
        self.assertEqual(self.db.pending(), 1)
        self.db.db.close()
        self.db = Spool(self.path)
        self.addCleanup(self.db.db.close)
        self.api.lose_ack = False
        self.assertTrue(self.poll())
        self.assertEqual(self.db.pending(), 0)
        self.assertEqual(len(self.api.items), 1)

    def test_offline_then_deselection_holds_unsent_messages(self):
        async def waiting(*args):
            return "waiting"

        self.api.fail = True
        self.assertFalse(self.poll())
        self.assertEqual(self.db.pending(), 0)
        self.api.fail = False
        self.poll(waiting)
        self.api.fail = True
        self.assertFalse(self.poll())
        self.assertEqual(self.db.pending(), 1)
        self.api.fail = False
        self.api.selected = []
        self.poll()
        self.assertEqual(self.db.pending(), 1)
        self.api.selected = ["r"]
        self.poll()
        self.assertEqual(self.db.pending(), 0)
        self.assertEqual(len(self.api.items), 1)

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
        for name in ("collector.py", "readers.py", "window_targets.py"):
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
