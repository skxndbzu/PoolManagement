"""Offline tests for per-room Telegram health reporting and failure isolation."""
import asyncio
from contextlib import redirect_stderr
from datetime import datetime, timezone
from io import StringIO
import os
from pathlib import Path
import sys
import tempfile
import types as pytypes
from types import SimpleNamespace
import unittest
from unittest.mock import patch

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import readers
from collector import Spool, health_payload

ROOM_A = "-1001000000001"
ROOM_B = "-1001000000002"
ROOM_C = "-1001000000003"


class FakeChat:
    def __init__(self, peer_id, megagroup=False):
        self.peer_id = peer_id
        self.megagroup = megagroup


class FakeMessage:
    def __init__(self, mid, text, sender_id=7, sender=None, out=False, reply_to=None):
        self.id = mid
        self.raw_text = text
        self.sender_id = sender_id
        self.sender = sender
        self.out = out
        self.reply_to_msg_id = reply_to
        self.date = datetime(2026, 1, 1, tzinfo=timezone.utc)


class FakeTelegram:
    """Configurable stand-in for the Telethon module used by the reader."""

    def __init__(self, account_id=12345):
        self.account_id = account_id
        self.entities = {}
        self.entity_errors = {}
        self.latest = {}
        self.messages = {}
        self.message_errors = {}
        self.entity_calls = []
        self.message_calls = []
        self.clients = []
        self.connected = 0
        self.disconnected = 0
        self.after_entity = None

    def entity(self, room, entity):
        self.entities[int(room)] = entity

    def entity_error(self, room, error):
        self.entity_errors[int(room)] = error

    def latest_message(self, room, *messages):
        self.latest[int(room)] = list(messages)

    def history(self, room, *messages):
        self.messages[int(room)] = list(messages)

    def history_error(self, room, error):
        self.message_errors[int(room)] = error

    def module(self):
        harness = self
        module = pytypes.ModuleType("telethon")

        class TelegramClient:
            def __init__(self, session, api_id, api_hash, **options):
                self.session = session
                self.api_id = api_id
                self.api_hash = api_hash
                self.options = options
                harness.clients.append(self)

            async def connect(self):
                harness.connected += 1

            async def disconnect(self):
                harness.disconnected += 1

            async def get_me(self):
                return SimpleNamespace(id=harness.account_id, bot=False)

            async def get_entity(self, room_id):
                harness.entity_calls.append(room_id)
                error = harness.entity_errors.get(room_id)
                if error is not None:
                    raise error
                if harness.after_entity is not None:
                    harness.after_entity(room_id)
                return harness.entities[room_id]

            async def get_messages(self, entity, limit=1):
                harness.message_calls.append(("get_messages", entity.peer_id, limit))
                return harness.latest.get(entity.peer_id, [])

            async def iter_messages(self, entity, **options):
                harness.message_calls.append(("iter_messages", entity.peer_id, options))
                error = harness.message_errors.get(entity.peer_id)
                if error is not None:
                    raise error
                for message in harness.messages.get(entity.peer_id, []):
                    yield message

        module.TelegramClient = TelegramClient
        module.types = SimpleNamespace(Chat=FakeChat)
        module.utils = SimpleNamespace(
            get_peer_id=lambda entity: entity.peer_id,
            get_display_name=lambda sender: getattr(sender, "name", "") if sender else "")
        return module


class TelegramReaderTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        directory = Path(temp.name)
        session = directory / "reader.session"
        session.write_text("", encoding="utf-8")
        self.spool = Spool(str(directory / "spool.sqlite"))
        self.addCleanup(self.spool.db.close)
        self.telegram = FakeTelegram()
        env = patch.dict(os.environ, {
            "TELEGRAM_SESSION_FILE": str(session),
            "TELEGRAM_API_ID": "1234567",
            "TELEGRAM_API_HASH": "test-hash",
        })
        env.start()
        self.addCleanup(env.stop)
        modules = patch.dict(sys.modules, {"telethon": self.telegram.module()})
        modules.start()
        self.addCleanup(modules.stop)
        self.source = dict(platform="telegram", account="12345", groups=[
            dict(id=ROOM_A, name="群甲"),
            dict(id=ROOM_B, name="群乙"),
            dict(id=ROOM_C, name="群丙"),
        ])

    def read(self, *rooms):
        return asyncio.run(readers.read_telegram(self.source, self.spool, set(rooms)))

    def test_failed_group_does_not_block_later_group(self):
        self.telegram.entity_error(ROOM_A, RuntimeError("secret-body"))
        self.telegram.entity(ROOM_B, FakeChat(int(ROOM_B)))
        self.telegram.latest_message(ROOM_B, FakeMessage(41, "ignored"))
        error = StringIO()
        with redirect_stderr(error):
            status = self.read(ROOM_A, ROOM_B)
        self.assertEqual(status, "error")
        self.assertEqual(self.telegram.entity_calls, [int(ROOM_A), int(ROOM_B)])
        self.assertIsNone(self.spool.get("last:" + ROOM_A))
        self.assertEqual(self.spool.get("last:" + ROOM_B), 41)
        health = self.spool.get("room_health:" + ROOM_A)
        self.assertEqual(set(health), {"status", "fault", "at"})
        self.assertEqual(health["status"], "error")
        self.assertEqual(health["fault"], "group_inaccessible")
        self.assertIsNotNone(health["at"])
        self.assertEqual(self.spool.get("room_health:" + ROOM_B)["status"], "ready")
        self.assertEqual(self.spool.get("room_health:" + ROOM_B)["fault"], "")
        self.assertNotIn("secret-body", error.getvalue())
        self.assertIn("RuntimeError", error.getvalue())

    def test_healthy_group_reports_health_and_ingests_new_messages(self):
        self.telegram.entity(ROOM_C, FakeChat(int(ROOM_C), megagroup=True))
        self.telegram.history(
            ROOM_C,
            FakeMessage(11, "第一条", sender_id=7),
            FakeMessage(12, "第二条", sender_id=8, reply_to=11),
            FakeMessage(13, "", sender_id=9),
        )
        self.spool.set("last:" + ROOM_C, 10)
        self.assertEqual(self.read(ROOM_C), "ready")
        health = self.spool.get("room_health:" + ROOM_C)
        self.assertEqual(set(health), {"status", "fault", "at"})
        self.assertEqual(health["status"], "ready")
        self.assertEqual(health["fault"], "")
        self.assertIsNotNone(health["at"])
        self.assertEqual(self.spool.get("last:" + ROOM_C), 13)
        _, messages = self.spool.batch({ROOM_C})
        self.assertEqual([message["id"] for message in messages], ["11", "12"])
        self.assertEqual([message["body"] for message in messages], ["第一条", "第二条"])
        self.assertEqual(messages[1]["reply_to"], "11")
        rows = {row["room"]: row for row in health_payload(self.spool, self.source)["rooms"]}
        self.assertEqual(rows[ROOM_C]["status"], "ready")
        self.assertEqual(rows[ROOM_C]["fault"], "")
        self.assertEqual(rows[ROOM_C]["last_attempt"], health["at"])

    def test_malformed_wrong_type_and_wrong_peer_are_isolated(self):
        malformed = "not-a-room"
        self.telegram.entity(ROOM_A, SimpleNamespace(peer_id=int(ROOM_A)))
        self.telegram.entity(ROOM_B, FakeChat(int(ROOM_C)))
        self.telegram.entity(ROOM_C, FakeChat(int(ROOM_C)))
        self.telegram.latest_message(ROOM_C, FakeMessage(7, ""))
        error = StringIO()
        with redirect_stderr(error):
            status = self.read(ROOM_A, ROOM_B, ROOM_C, malformed, None)
        self.assertEqual(status, "error")
        self.assertEqual(self.spool.get("room_health:" + ROOM_A)["fault"], "wrong_group_type")
        self.assertEqual(self.spool.get("room_health:" + ROOM_B)["fault"], "wrong_peer")
        self.assertEqual(self.spool.get("room_health:" + ROOM_C)["status"], "ready")
        self.assertEqual(self.spool.get("room_health:" + malformed)["fault"], "malformed_room")
        self.assertEqual(self.spool.get("room_health:None")["fault"], "malformed_room")
        self.assertEqual(self.telegram.entity_calls,
                         [int(ROOM_A), int(ROOM_B), int(ROOM_C)])
        self.assertEqual(self.spool.get("last:" + ROOM_C), 7)

    def test_exception_message_is_not_logged_and_later_group_still_reads(self):
        self.telegram.entity(ROOM_A, FakeChat(int(ROOM_A)))
        self.telegram.history_error(ROOM_A, RuntimeError("secret-body"))
        self.telegram.entity(ROOM_B, FakeChat(int(ROOM_B)))
        self.telegram.latest_message(ROOM_B, FakeMessage(5, "ignored"))
        self.spool.set("last:" + ROOM_A, 4)
        error = StringIO()
        with redirect_stderr(error):
            status = self.read(ROOM_A, ROOM_B)
        self.assertEqual(status, "error")
        self.assertEqual(self.spool.get("room_health:" + ROOM_A)["status"], "error")
        self.assertEqual(self.spool.get("room_health:" + ROOM_A)["fault"], "reader_exception")
        self.assertEqual(self.spool.get("room_health:" + ROOM_B)["status"], "ready")
        self.assertEqual(self.spool.get("last:" + ROOM_A), 4)
        self.assertEqual(self.spool.get("last:" + ROOM_B), 5)
        self.assertNotIn("secret-body", error.getvalue())
        self.assertIn("RuntimeError", error.getvalue())

    def test_lease_expiry_stops_before_next_group(self):
        self.telegram.entity(ROOM_A, FakeChat(int(ROOM_A)))
        self.telegram.latest_message(ROOM_A, FakeMessage(1, ""))
        self.telegram.entity(ROOM_B, FakeChat(int(ROOM_B)))
        self.telegram.latest_message(ROOM_B, FakeMessage(2, ""))
        self.spool.lease_until = 100.0
        clock = [99.0]
        record = readers._record_room_health

        def record_and_expire(spool, room, status, fault=""):
            record(spool, room, status, fault)
            if room == ROOM_A:
                clock[0] = 101.0

        with patch.object(readers, "_record_room_health", new=record_and_expire), \
                patch.object(readers.time, "time", side_effect=lambda: clock[0]):
            status = self.read(ROOM_A, ROOM_B)
        self.assertEqual(status, "waiting")
        self.assertEqual(self.telegram.entity_calls, [int(ROOM_A)])
        self.assertEqual(self.spool.get("room_health:" + ROOM_A)["status"], "ready")
        self.assertIsNone(self.spool.get("room_health:" + ROOM_B))
        self.assertEqual(self.spool.get("last:" + ROOM_A), 1)
        self.assertIsNone(self.spool.get("last:" + ROOM_B))

    def test_lease_expiry_during_group_lookup_writes_nothing(self):
        self.telegram.entity(ROOM_A, FakeChat(int(ROOM_A)))
        self.telegram.entity(ROOM_B, FakeChat(int(ROOM_B)))
        self.spool.lease_until = 100.0
        clock = [99.0]
        self.telegram.after_entity = lambda _room: clock.__setitem__(0, 101.0)
        with patch.object(readers.time, "time", side_effect=lambda: clock[0]):
            status = self.read(ROOM_A, ROOM_B)
        self.assertEqual(status, "waiting")
        self.assertEqual(self.telegram.entity_calls, [int(ROOM_A)])
        self.assertIsNone(self.spool.get("room_health:" + ROOM_A))
        self.assertIsNone(self.spool.get("last:" + ROOM_A))
        self.assertEqual(self.telegram.message_calls, [])


if __name__ == "__main__":
    unittest.main()
