"""Offline tests for confirmed window bindings and bound-window orchestration."""
import asyncio
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import AsyncMock, Mock, patch

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import local_protection
import readers
import window_bind
import window_bindings
from collector import Spool
from window_targets import WindowTarget

QQ = r"C:\Program Files\Tencent\QQNT\QQ.exe"
SOURCE = dict(platform="qq", account="qq-test", executable=QQ, groups=[
    dict(id="r", name="测试一群"), dict(id="s", name="测试二群")])


def make_target(hwnd, executable=QQ, rect=(10, 20, 900, 800), pid=100):
    return WindowTarget(hwnd=hwnd, executable=executable, class_name="Chrome_WidgetWin_1",
                        rect=rect, dpi=120, visible=True, minimized=False, cloaked=False,
                        pid=pid)


def binding(room_id, room_name, target, confirmed=True):
    return window_bindings.WindowBinding(room_id, room_name, target, confirmed)


class BindingStoreTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = temp.name
        env = patch.dict(os.environ, {"COLLECTOR_BINDINGS_DIR": self.directory})
        env.start()
        self.addCleanup(env.stop)

    def test_roundtrip_and_file_has_no_title_or_content(self):
        first = make_target(101, pid=201)
        second = make_target(202, pid=202)
        rows = [binding("r", "测试一群", first), binding("s", "测试二群", second)]
        saved = window_bindings.save_bindings(SOURCE, rows, account_confirmed=True)
        self.assertEqual(saved.parent, Path(self.directory))
        raw = saved.read_text("utf-8")
        self.assertTrue(raw.startswith(local_protection.MAGIC))
        self.assertNotIn("测试一群", raw)
        self.assertNotIn("title", raw)
        self.assertNotIn("body", raw)
        loaded = window_bindings.load_bindings(SOURCE)
        self.assertEqual(set(loaded), {"r", "s"})
        self.assertEqual(loaded["r"].target, first)
        self.assertEqual(loaded["s"].target, second)

    def test_legacy_plaintext_binding_still_loads(self):
        first = make_target(101, pid=201)
        saved = window_bindings.save_bindings(
            SOURCE, [binding("r", "测试一群", first)], account_confirmed=True)
        document = local_protection.unseal_text(
            saved.read_text("utf-8"), window_bindings.BINDING_ENTROPY)
        saved.write_text(document, encoding="utf-8")
        loaded = window_bindings.load_bindings(SOURCE)
        self.assertEqual(loaded["r"].target, first)
        self.assertTrue(saved.read_text("utf-8").startswith(local_protection.MAGIC))

    def test_missing_file_falls_back_but_invalid_file_errors(self):
        self.assertIsNone(window_bindings.load_bindings(SOURCE))
        path = window_bindings.binding_path(SOURCE)
        path.write_text("{not json", encoding="utf-8")
        with self.assertRaises(window_bindings.BindingError):
            window_bindings.load_bindings(SOURCE)

    def test_allowlist_change_invalidates_binding(self):
        window_bindings.save_bindings(
            SOURCE, [binding("r", "测试一群", make_target(101))], account_confirmed=True)
        changed = dict(SOURCE, groups=[dict(id="r", name="已改名"), dict(id="s", name="测试二群")])
        with self.assertRaises(window_bindings.BindingError):
            window_bindings.load_bindings(changed)

    def test_duplicate_windows_unknown_rooms_and_unconfirmed_are_rejected(self):
        target = make_target(101)
        with self.assertRaises(window_bindings.BindingError):
            window_bindings.save_bindings(
                SOURCE, [binding("r", "测试一群", target), binding("s", "测试二群", target)],
                account_confirmed=True)
        with self.assertRaises(window_bindings.BindingError):
            window_bindings.save_bindings(
                SOURCE, [binding("x", "未授权", make_target(102))], account_confirmed=True)
        with self.assertRaises(window_bindings.BindingError):
            window_bindings.save_bindings(
                SOURCE, [binding("r", "测试一群", target, confirmed=False)], account_confirmed=True)
        with self.assertRaises(window_bindings.BindingError):
            window_bindings.save_bindings(
                SOURCE, [binding("r", "测试一群", target)], account_confirmed=False)

    def test_target_identity_requires_same_process_geometry_and_dpi(self):
        target = make_target(101, pid=201)
        with patch("window_targets.window_target", return_value=target):
            self.assertTrue(window_bindings.target_is_current(SOURCE, target))
        for change in (
            dict(pid=202), dict(rect=(11, 20, 900, 800)), dict(dpi=96),
            dict(hwnd=303), dict(executable=r"C:\Apps\other.exe"),
        ):
            changed = make_target(change.get("hwnd", 101), change.get("executable", QQ),
                                  change.get("rect", (10, 20, 900, 800)),
                                  change.get("pid", 201))
            if "dpi" in change:
                from dataclasses import replace
                changed = replace(changed, dpi=change["dpi"])
            with patch("window_targets.window_target", return_value=changed):
                self.assertFalse(window_bindings.target_is_current(SOURCE, target), change)

    def test_bind_requires_user_mapping_and_account_confirmation(self):
        candidates = [make_target(101, pid=201), make_target(202, pid=202)]
        answers = iter(["1", "1", "2", "yes"])
        with redirect_stdout(StringIO()):
            rows = window_bind.bind(SOURCE, candidates, ask=lambda _prompt: next(answers))
        self.assertEqual([(row.room_id, row.target.hwnd) for row in rows], [("r", 101), ("s", 202)])
        self.assertEqual(len(rows), 2)
        answers = iter(["1", "2", "no"])
        with redirect_stdout(StringIO()):
            with self.assertRaises(ValueError):
                window_bind.bind(SOURCE, candidates, ask=lambda _prompt: next(answers))


class BoundReaderTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = temp.name
        env = patch.dict(os.environ, {"COLLECTOR_BINDINGS_DIR": self.directory})
        env.start()
        self.addCleanup(env.stop)

    def test_read_uses_bound_windows_and_checks_identity(self):
        first = make_target(101, pid=201)
        second = make_target(202, pid=202)
        window_bindings.save_bindings(
            SOURCE, [binding("r", "测试一群", first), binding("s", "测试二群", second)],
            account_confirmed=True)
        fake = AsyncMock(return_value="ready")
        with patch.object(readers.window_bindings, "target_is_current", return_value=True), \
                patch.object(readers, "read_window_target", fake):
            self.assertEqual(asyncio.run(readers.read(SOURCE, object(), {"r", "s"})), "ready")
        self.assertEqual(fake.await_count, 2)
        self.assertEqual({call.args[3].hwnd for call in fake.await_args_list}, {101, 202})

    def test_read_records_binding_health_mode_and_bound_rooms(self):
        first = make_target(101, pid=201)
        second = make_target(202, pid=202)
        window_bindings.save_bindings(
            SOURCE, [binding("r", "测试一群", first), binding("s", "测试二群", second)],
            account_confirmed=True)
        spool = Spool(str(Path(self.directory) / "spool.sqlite"))
        self.addCleanup(spool.db.close)
        fake = AsyncMock(return_value="ready")
        with patch.object(readers.window_bindings, "target_is_current", return_value=True), \
                patch.object(readers, "read_window_target", fake):
            self.assertEqual(asyncio.run(readers.read(SOURCE, spool, {"r", "s"})), "ready")
        self.assertEqual(spool.get("binding"), {"mode": "bound", "rooms": ["r", "s"]})
        self.assertEqual(spool.get("room_health:r")["status"], "ready")
        self.assertEqual(spool.get("room_health:s")["status"], "ready")
        self.assertEqual(spool.get("room_health:r")["fault"], "")
        self.assertIsNotNone(spool.get("room_health:r")["at"])

    def test_missing_binding_does_not_block_healthy_bound_window(self):
        window_bindings.save_bindings(
            SOURCE, [binding("r", "测试一群", make_target(101, pid=201))], account_confirmed=True)
        spool = Spool(str(Path(self.directory) / "spool.sqlite"))
        self.addCleanup(spool.db.close)
        fake = AsyncMock(return_value="ready")
        with patch.object(readers.window_bindings, "target_is_current", return_value=True), \
                patch.object(readers, "read_window_target", fake):
            self.assertEqual(asyncio.run(readers.read(SOURCE, spool, {"r", "s"})), "error")
        self.assertEqual(fake.await_count, 1)
        self.assertEqual(spool.get("room_health:r")["status"], "ready")
        self.assertEqual(spool.get("room_health:s"), {
            "status": "error", "fault": "binding_missing",
            "at": spool.get("room_health:s")["at"],
        })

    def test_unavailable_window_does_not_block_healthy_window(self):
        window_bindings.save_bindings(SOURCE, [
            binding("r", "测试一群", make_target(101, pid=201)),
            binding("s", "测试二群", make_target(202, pid=202)),
        ], account_confirmed=True)
        spool = Spool(str(Path(self.directory) / "spool.sqlite"))
        self.addCleanup(spool.db.close)
        fake = AsyncMock(return_value="ready")
        with patch.object(readers.window_bindings, "target_is_current",
                          side_effect=lambda source, target: target.hwnd == 101), \
                patch.object(readers, "read_window_target", fake):
            self.assertEqual(asyncio.run(readers.read(SOURCE, spool, {"r", "s"})), "error")
        self.assertEqual(fake.await_count, 1)
        self.assertEqual(fake.await_args.args[0], SOURCE)
        self.assertEqual(spool.get("room_health:r")["status"], "ready")
        self.assertEqual(spool.get("room_health:s")["status"], "error")
        self.assertEqual(spool.get("room_health:s")["fault"], "window_unavailable")

    def test_lease_expiry_stops_between_bound_windows(self):
        window_bindings.save_bindings(SOURCE, [
            binding("r", "测试一群", make_target(101, pid=201)),
            binding("s", "测试二群", make_target(202, pid=202)),
        ], account_confirmed=True)
        spool = Spool(str(Path(self.directory) / "spool.sqlite"))
        self.addCleanup(spool.db.close)
        spool.lease_until = 100.0
        calls, clock = [], [99.0]

        async def fake(source, spool, selected, target):
            calls.append(target.hwnd)
            clock[0] = 101.0
            return "ready"

        with patch.object(readers.window_bindings, "target_is_current", return_value=True), \
                patch.object(readers, "read_window_target", side_effect=fake), \
                patch.object(readers.time, "time", side_effect=lambda: clock[0]):
            self.assertEqual(asyncio.run(readers.read(SOURCE, spool, {"r", "s"})), "waiting")
        self.assertEqual(calls, [101])
        self.assertEqual(spool.get("room_health:r")["status"], "ready")
        self.assertIsNone(spool.get("room_health:s"))

    def test_reader_exception_is_isolated_and_does_not_log_message(self):
        window_bindings.save_bindings(SOURCE, [
            binding("r", "测试一群", make_target(101, pid=201)),
            binding("s", "测试二群", make_target(202, pid=202)),
        ], account_confirmed=True)
        spool = Spool(str(Path(self.directory) / "spool.sqlite"))
        self.addCleanup(spool.db.close)

        async def fake(source, spool, selected, target):
            if "r" in selected:
                raise RuntimeError("secret-body")
            return "ready"

        error = StringIO()
        with patch.object(readers.window_bindings, "target_is_current", return_value=True), \
                patch.object(readers, "read_window_target", side_effect=fake), \
                redirect_stderr(error):
            self.assertEqual(asyncio.run(readers.read(SOURCE, spool, {"r", "s"})), "error")
        self.assertNotIn("secret-body", error.getvalue())
        self.assertEqual(spool.get("room_health:r")["status"], "error")
        self.assertEqual(spool.get("room_health:r")["fault"], "reader_exception")
        self.assertEqual(spool.get("room_health:s")["status"], "ready")

    def test_read_fails_if_selected_group_is_not_bound(self):
        window_bindings.save_bindings(
            SOURCE, [binding("r", "测试一群", make_target(101, pid=201))], account_confirmed=True)
        fake = AsyncMock(return_value="ready")
        with patch.object(readers, "read_window_target", fake):
            self.assertEqual(asyncio.run(readers.read(SOURCE, object(), {"r", "s"})), "error")
        self.assertEqual(fake.await_count, 0)

    def test_corrupt_binding_does_not_fall_back_to_foreground(self):
        window_bindings.binding_path(SOURCE).write_text("{broken", encoding="utf-8")
        foreground = Mock(return_value="waiting")
        with patch.object(readers, "read_qq", foreground):
            self.assertEqual(asyncio.run(readers.read(SOURCE, object(), {"r"})), "error")
        self.assertEqual(foreground.call_count, 0)

    def test_absence_of_binding_falls_back_to_foreground(self):
        foreground = Mock(return_value="waiting")
        with patch.object(readers, "read_qq", foreground):
            self.assertEqual(asyncio.run(readers.read(SOURCE, object(), {"r"})), "waiting")
        self.assertEqual(foreground.call_count, 1)


if __name__ == "__main__":
    unittest.main()
