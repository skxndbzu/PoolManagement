"""Offline tests for read-only per-window metadata discovery."""
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from window_targets import WindowTarget, process_windows, usable_windows


def target(hwnd, executable, rect=(0, 0, 900, 800), *, visible=True, minimized=False, cloaked=False):
    return WindowTarget(hwnd=hwnd, executable=executable, class_name="Chrome_WidgetWin_1",
                        rect=rect, dpi=120, visible=visible, minimized=minimized, cloaked=cloaked,
                        pid=hwnd)


class WindowTargetTests(unittest.TestCase):
    def test_process_filter_matches_executable_and_ignores_case(self):
        executable = r"C:\Apps\QQ.exe"
        rows = {
            1: target(1, executable.lower()),
            2: target(2, r"C:\Apps\Weixin.exe"),
            3: target(3, executable.upper()),
        }
        with patch("window_targets._enumerate_top_level", return_value=[1, 2, 3]), \
                patch("window_targets.window_target", side_effect=lambda hwnd: rows[hwnd]):
            found = process_windows(executable)
        self.assertEqual([row.hwnd for row in found], [1, 3])

    def test_disappeared_window_is_skipped(self):
        executable = r"C:\Apps\QQ.exe"
        valid = target(2, executable)
        with patch("window_targets._enumerate_top_level", return_value=[1, 2]), \
                patch("window_targets.window_target", side_effect=[OSError("gone"), valid]):
            found = process_windows(executable)
        self.assertEqual([row.hwnd for row in found], [2])

    def test_usable_windows_requires_visible_unminimized_uncloaked_and_large_enough(self):
        executable = r"C:\Apps\QQ.exe"
        rows = [
            target(1, executable),
            target(2, executable, visible=False),
            target(3, executable, minimized=True),
            target(4, executable, cloaked=True),
            target(5, executable, rect=(0, 0, 299, 800)),
            target(6, executable, rect=(0, 0, 900, 199)),
        ]
        with patch("window_targets.process_windows", return_value=rows):
            found = usable_windows(executable)
        self.assertEqual([row.hwnd for row in found], [1])
        self.assertEqual(found[0].width, 900)
        self.assertEqual(found[0].height, 800)

    def test_metadata_reader_does_not_read_titles_or_activate(self):
        for name in ("window_targets.py", "window_bindings.py"):
            source = (Path(__file__).parent / name).read_text("utf-8")
            for forbidden in ("GetWindowText", "GetWindowTextLength", "SetForegroundWindow",
                              "ShowWindow(", "BringWindowToTop", "SetWindowPos(", "SendInput", "mouse_event"):
                self.assertNotIn(forbidden, source, f"{name}: {forbidden}")


if __name__ == "__main__":
    unittest.main()
