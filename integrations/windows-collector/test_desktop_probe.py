"""Offline tests: fabricated UIA trees and synthetic images. No desktop access."""
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import desktop_probe
from desktop_probe import CLIENTS, CountOnly, calibration, readers, sample


TARGET = (123, (10, 20, 650, 420))
POINTS = [(10, 10), (600, 350), (130, 70)]
NAME = "模拟测试群"


class DesktopProbeTests(unittest.TestCase):
    def setUp(self):
        self.counter = CountOnly()
        self.qq = dict(platform="qq", executable=CLIENTS["qq"])
        self.wx = dict(platform="wechat", executable=CLIENTS["wechat"],
                       **calibration(TARGET[1], POINTS))
        for key in ["foreground", "visible_area"]:
            guard = patch.object(readers, key, return_value=TARGET if key == "foreground" else True)
            setattr(self, key, guard.start())
            self.addCleanup(guard.stop)
        grab = patch("PIL.ImageGrab.grab", side_effect=AssertionError("no desktop access"))
        self.grab = grab.start()
        self.addCleanup(grab.stop)
        self.root = Mock()
        self.header = self.root.ButtonControl.return_value
        self.header.Name = NAME
        self.pane = self.root.PaneControl.return_value
        self.pane.ClassName = "panel"
        provider = SimpleNamespace(ControlFromHandle=lambda _: self.root)
        stub = patch.dict(sys.modules, {"uiautomation": provider})
        stub.start()
        self.addCleanup(stub.stop)

    def test_calibration_bounds(self):
        self.assertEqual(self.wx["window_size"], [640, 400])
        self.assertEqual(self.wx["title_height"], 60)
        self.assertEqual(self.wx["incoming_x_max"], 120)
        for points in [[(-1, 10), *POINTS[1:]], [(30, 20), (641, 350), (130, 70)],
                       [*POINTS[:2], (500, 70)], [*POINTS[:2], (120, 0)]]:
            with self.assertRaises(ValueError):
                calibration(TARGET[1], points)

    @unittest.skipUnless(sys.platform == "win32", "Windows UI")
    def test_hidden_picker_idle_and_cancel(self):
        # Construct real Tk widgets without showing them or touching other apps.
        tk, ttk = desktop_probe.tk, desktop_probe.ttk
        root = tk.Tk()
        root.withdraw()
        self.addCleanup(root.destroy)
        callbacks = []
        with (patch.object(tk, "Tk", return_value=root),
              patch.object(root, "mainloop"), patch.object(root, "deiconify"),
              patch.object(root, "lift"), patch.object(root, "after", side_effect=lambda ms, fn: callbacks.append(fn))):
            desktop_probe.run()
            controls = root.winfo_children()[0].winfo_children()
            entry = next(w for w in controls if isinstance(w, ttk.Entry))
            buttons = next(w for w in controls if isinstance(w, ttk.Frame)).winfo_children()
            buttons[0].invoke()
            self.assertFalse(callbacks)
            self.foreground.assert_not_called()
            self.foreground.return_value = None
            for button in buttons[:2]:
                entry.insert(0, NAME)
                button.invoke()
                self.assertEqual(entry.get(), "")
                self.assertEqual(len(callbacks), 1)
                callbacks.pop()()
                self.assertTrue(entry.instate(["!disabled"]))
            self.grab.assert_not_called()
            self.root.ButtonControl.assert_not_called()

    def test_wrong_client_or_covered_area_never_grabbed(self):
        self.foreground.return_value = None
        for source in (self.qq, self.wx):
            self.assertEqual(sample(source, NAME, TARGET, self.counter), "waiting")
        self.foreground.return_value = TARGET
        self.visible_area.return_value = False
        self.assertEqual(sample(self.wx, NAME, TARGET, self.counter), "waiting")
        self.grab.assert_not_called()
        self.root.ButtonControl.assert_not_called()

    def test_wrong_qq_title_never_opens_message_pane(self):
        self.header.Name = NAME + "2"
        self.assertEqual(sample(self.qq, NAME, TARGET, self.counter), "waiting")
        self.root.PaneControl.assert_not_called()

    def test_qq_visible_text_deltas_and_focus_loss(self):
        def node(cls, name="", children=(), kind="GroupControl"):
            return SimpleNamespace(ClassName=cls, Name=name, GetChildren=lambda: children, ControlTypeName=kind)

        def bubble(text, own=False):
            content = node("message-content__wrapper", children=[node("", text, kind="TextControl")])
            members = [node("avatar-span", "fixture-member"), content]
            if own:
                members.append(node("message-container--self"))
            return node("message", children=members)

        rows = [bubble("synthetic-one"), bubble("self", True)]
        self.pane.GetChildren.return_value = rows
        self.assertEqual(sample(self.qq, NAME, TARGET, self.counter), "ready")
        self.assertEqual((len(self.counter.previous), self.counter.added), (1, 0))
        rows.append(bubble("synthetic-two"))
        self.assertEqual(sample(self.qq, NAME, TARGET, self.counter), "ready")
        self.assertEqual((len(self.counter.previous), self.counter.added), (2, 1))
        self.assertTrue(self.counter.overlap)
        self.assertNotIn("synthetic", repr(vars(self.counter)))
        self.assertNotIn("fixture-member", repr(vars(self.counter)))
        rows[:] = [bubble("unrelated")]
        self.assertEqual(sample(self.qq, NAME, TARGET, self.counter), "ready")
        self.assertFalse(self.counter.overlap)
        self.assertEqual(self.counter.added, 0)
        self.foreground.side_effect = [TARGET, TARGET, None]
        self.assertEqual(sample(self.qq, NAME, TARGET, self.counter), "waiting")

    @unittest.skipUnless(sys.platform == "win32", "Windows OCR")
    def test_red_marker_required_before_body_ocr(self):
        from PIL import Image, ImageDraw, ImageFont
        font = ImageFont.truetype("C:/Windows/Fonts/msyh.ttc", 24)
        title = "测试" + NAME

        def frame(color, square=False):
            image = Image.new("RGB", (590, 340), "white")
            draw = ImageDraw.Draw(image)
            mark = draw.rectangle if square else draw.ellipse
            mark((16, 18, 40, 42), fill=color)
            draw.text((45, 12), title + " (12)", font=font, fill="black")
            draw.text((48, 88), "模拟文本", font=font, fill="black")
            return image

        self.grab.side_effect = [frame("blue"), frame("red", True), frame("red"), frame("red")]
        for name in ["🔴" + title, "🔴" + title, "🔴其他群"]:
            self.assertEqual(sample(self.wx, name, TARGET, self.counter), "title")
            self.assertFalse(self.counter.previous)
        self.assertEqual(sample(self.wx, "🔴" + title, TARGET, self.counter), "ready")
        self.assertEqual(len(self.counter.previous), 1)

    @unittest.skipUnless(sys.platform == "win32", "Windows OCR")
    def test_real_windows_ocr_synthetic_frames(self):
        from PIL import Image, ImageDraw, ImageFont
        font = ImageFont.truetype("C:/Windows/Fonts/msyh.ttc", 24)

        def frame(title, lines):
            image = Image.new("RGB", (590, 340), "white")
            draw = ImageDraw.Draw(image)
            draw.text((18, 10), title, font=font, fill="black")
            for i, body in enumerate(lines):
                draw.text((48, 84 + 65*i), body, font=font, fill="black")
            draw.text((390, 265), "本人发送", font=font, fill="black")
            return image

        self.grab.side_effect = [frame(NAME, ["模拟文本"]),
                                 frame(NAME + " (12)", ["模拟文本"]),
                                 frame(NAME + " (12)", ["模拟文本", "新增信息"])]
        self.assertEqual(sample(self.wx, NAME, TARGET, self.counter), "waiting")
        self.assertEqual(self.counter.previous, [])
        self.assertEqual(sample(self.wx, NAME, TARGET, self.counter), "ready")
        self.assertEqual((len(self.counter.previous), self.counter.added), (1, 0))
        self.assertEqual(sample(self.wx, NAME, TARGET, self.counter), "ready")
        self.assertEqual((len(self.counter.previous), self.counter.added), (2, 1))
        self.assertTrue(self.counter.overlap)
        self.assertNotIn("模拟文本", repr(vars(self.counter)))


if __name__ == "__main__":
    unittest.main()
