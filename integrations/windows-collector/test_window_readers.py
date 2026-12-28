"""Offline per-window reader tests using fabricated windows, frames and UIA."""
import asyncio
from contextlib import ExitStack
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from PIL import Image, ImageDraw
import readers
from collector import Spool
from window_targets import WindowTarget

QQ = r"C:\Program Files\Tencent\QQNT\QQ.exe"
WX = r"D:\weichat\Weixin\Weixin.exe"


def make_target(hwnd, executable, class_name, rect):
    return WindowTarget(hwnd=hwnd, executable=executable, class_name=class_name,
                        rect=rect, dpi=120, visible=True, minimized=False, cloaked=False,
                        pid=hwnd)


class FakeHeader:
    def __init__(self, name, exists=True):
        self.Name = name
        self.exists = exists

    def Exists(self, *_args):
        return self.exists


class FakePane:
    def __init__(self, rows):
        self.rows = rows
        self.checked = 0

    def Exists(self, *_args):
        self.checked += 1
        return True


class FakeRoot:
    def __init__(self, name, rows):
        self.header = FakeHeader(name)
        self.pane = FakePane(rows)
        self.pane_calls = 0

    def ButtonControl(self, **_kwargs):
        return self.header

    def PaneControl(self, **_kwargs):
        self.pane_calls += 1
        return self.pane


class WindowReaderTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.spool = Spool(str(Path(temp.name) / "spool.sqlite"))
        self.addCleanup(self.spool.db.close)

    def test_two_authorized_qq_windows_route_without_foreground(self):
        source = dict(platform="qq", executable=QQ, groups=[
            dict(id="r", name="群甲"), dict(id="s", name="群乙")])
        targets = {
            101: make_target(101, QQ, "Chrome_WidgetWin_1", (10, 20, 650, 420)),
            202: make_target(202, QQ, "Chrome_WidgetWin_1", (700, 20, 1340, 420)),
        }
        roots = {101: FakeRoot("群甲", []), 202: FakeRoot("群乙", [])}
        with ExitStack() as stack:
            stack.enter_context(patch.object(readers, "use_dpi_awareness"))
            stack.enter_context(patch.object(readers, "use_control_view"))
            stack.enter_context(patch.object(readers, "foreground",
                                             side_effect=AssertionError("foreground used")))
            stack.enter_context(patch.object(readers, "_qq_window_root",
                                             side_effect=lambda hwnd: roots[hwnd]))
            stack.enter_context(patch.object(readers, "qq_rows",
                                             side_effect=lambda pane: list(pane.rows)))
            stack.enter_context(patch.object(readers.window_targets, "window_target",
                                             side_effect=lambda hwnd: targets[hwnd]))
            roots[101].pane.rows.append(("张", "甲一"))
            roots[202].pane.rows.append(("李", "乙一"))
            for hwnd in (101, 202):
                self.assertEqual(asyncio.run(readers.read_window_target(
                    source, self.spool, {"r", "s"}, targets[hwnd])), "ready")
            self.assertEqual(self.spool.batch({"r", "s"})[0], [])
            roots[101].pane.rows.append(("张", "甲二"))
            roots[202].pane.rows.append(("李", "乙二"))
            for hwnd in (101, 202):
                self.assertEqual(asyncio.run(readers.read_window_target(
                    source, self.spool, {"r", "s"}, targets[hwnd])), "ready")
            events = self.spool.batch({"r", "s"})[1]
            by_room = {}
            for event in events:
                by_room.setdefault(event["room"], []).append(event["body"])
            self.assertEqual(by_room, {"r": ["甲二"], "s": ["乙二"]})
            self.assertEqual(self.spool.gaps("r") + self.spool.gaps("s"), [])
            self.assertIsNotNone(self.spool.get("last_read:r"))

    def test_qq_unlisted_window_never_reads_pane(self):
        source = dict(platform="qq", executable=QQ, groups=[dict(id="r", name="群甲")])
        target = make_target(101, QQ, "Chrome_WidgetWin_1", (10, 20, 650, 420))
        root = FakeRoot("其它群", [("张", "不应读取")])
        with ExitStack() as stack:
            stack.enter_context(patch.object(readers, "use_dpi_awareness"))
            stack.enter_context(patch.object(readers, "use_control_view"))
            stack.enter_context(patch.object(readers, "foreground",
                                             side_effect=AssertionError("foreground used")))
            stack.enter_context(patch.object(readers, "_qq_window_root", return_value=root))
            stack.enter_context(patch.object(readers, "qq_rows",
                                             side_effect=lambda pane: list(pane.rows)))
            stack.enter_context(patch.object(readers.window_targets, "window_target",
                                             return_value=target))
            self.assertEqual(readers.read_qq_target(target, source, self.spool, {"群甲": "r"}),
                             "waiting")
        self.assertEqual(root.pane_calls, 0)
        self.assertEqual(self.spool.batch({"r"})[0], [])

    def test_qq_metadata_change_discards_the_sample(self):
        source = dict(platform="qq", executable=QQ, groups=[dict(id="r", name="群甲")])
        target = make_target(101, QQ, "Chrome_WidgetWin_1", (10, 20, 650, 420))
        moved = make_target(101, QQ, "Chrome_WidgetWin_1", (11, 20, 651, 420))
        root = FakeRoot("群甲", [("张", "不应提交")])
        with ExitStack() as stack:
            stack.enter_context(patch.object(readers, "use_dpi_awareness"))
            stack.enter_context(patch.object(readers, "use_control_view"))
            stack.enter_context(patch.object(readers, "_qq_window_root", return_value=root))
            stack.enter_context(patch.object(readers, "qq_rows",
                                             side_effect=lambda pane: list(pane.rows)))
            stack.enter_context(patch.object(readers.window_targets, "window_target",
                                             side_effect=[target, moved]))
            self.assertEqual(readers.read_qq_target(target, source, self.spool, {"群甲": "r"}),
                             "waiting")
        self.assertEqual(self.spool.batch({"r"})[0], [])

    def test_two_authorized_wechat_windows_route_without_foreground(self):
        source = dict(platform="wechat", executable=WX, window_size=[640, 400],
                      chat_box=[10, 10, 600, 350], title_height=60, incoming_x_max=120,
                      groups=[dict(id="r", name="群甲"), dict(id="s", name="群乙")])
        targets = {
            101: make_target(101, WX, "Qt51514QWindowIcon", (10, 20, 650, 420)),
            202: make_target(202, WX, "Qt51514QWindowIcon", (700, 20, 1340, 420)),
        }
        red, blue = (255, 0, 0), (0, 0, 255)
        bodies = {red: ["甲一"], blue: ["乙一"]}

        def frame(marker):
            image = Image.new("RGB", (590, 340), "white")
            image.putpixel((0, 0), marker)
            image.putpixel((0, 60), marker)
            return image

        def grab(*, bbox, all_screens=True):
            if bbox == (20, 30, 610, 370):
                return frame(red)
            if bbox == (710, 30, 1300, 370):
                return frame(blue)
            raise AssertionError(f"unexpected grab box {bbox}")

        async def recognize(image):
            marker = image.getpixel((0, 0))
            if image.height == source["title_height"]:
                text = "群甲（12）" if marker == red else "群乙（7）"
                return [(text, SimpleNamespace(x=0, y=0, width=200, height=30))]
            if marker not in (red, blue):
                raise AssertionError("unknown frame")
            return [(text, SimpleNamespace(x=20, y=20 + 40 * i, width=100, height=20))
                    for i, text in enumerate(bodies[marker])]

        with ExitStack() as stack:
            stack.enter_context(patch.object(readers, "use_dpi_awareness"))
            stack.enter_context(patch.object(readers, "foreground",
                                             side_effect=AssertionError("foreground used")))
            stack.enter_context(patch.object(readers, "visible_area", return_value=True))
            stack.enter_context(patch.object(readers.window_targets, "window_target",
                                             side_effect=lambda hwnd: targets[hwnd]))
            stack.enter_context(patch.object(readers, "recognize", side_effect=recognize))
            stack.enter_context(patch("PIL.ImageGrab.grab", side_effect=grab))
            for hwnd in (101, 202):
                self.assertEqual(asyncio.run(readers.read_window_target(
                    source, self.spool, {"r", "s"}, targets[hwnd])), "ready")
            self.assertEqual(self.spool.batch({"r", "s"})[0], [])
            bodies[red].append("甲二")
            bodies[blue].append("乙二")
            for hwnd in (101, 202):
                self.assertEqual(asyncio.run(readers.read_window_target(
                    source, self.spool, {"r", "s"}, targets[hwnd])), "ready")
            events = self.spool.batch({"r", "s"})[1]
            by_room = {}
            for event in events:
                by_room.setdefault(event["room"], []).append(event["body"])
            self.assertEqual(by_room, {"r": ["甲二"], "s": ["乙二"]})
            self.assertEqual(self.spool.gaps("r") + self.spool.gaps("s"), [])
            self.assertIsNotNone(self.spool.get("last_read:r"))

    def test_wechat_groups_multiline_bubbles_and_extracts_ocr_nicknames(self):
        source = dict(platform="wechat", title_height=60, incoming_x_max=130,
                      groups=[dict(id="r", name="群甲")])
        image = Image.new("RGB", (590, 340), (238, 238, 238))
        draw = ImageDraw.Draw(image)
        for box in ((40, 30, 320, 100), (40, 130, 320, 190), (40, 220, 300, 260)):
            draw.rounded_rectangle((box[0], box[1] + 60, box[2], box[3] + 60),
                                   radius=10, fill=(255, 255, 255))
        draw.rounded_rectangle((380, 180, 560, 240), radius=10, fill=(149, 236, 105))
        lines = [
            ("张三", (45, 10, 40, 16)),
            ("需要 GPT", (60, 40, 100, 20)),
            ("API 服务", (60, 72, 100, 20)),
            ("李四", (45, 110, 40, 16)),
            ("多少钱", (60, 145, 80, 20)),
            ("无昵称消息", (60, 232, 100, 20)),
            ("12:00", (220, 300, 90, 16)),
            ("自己发送", (390, 130, 80, 20)),
        ]

        async def recognize(image):
            if image.height == source["title_height"]:
                return [("群甲（12）", SimpleNamespace(x=0, y=0, width=200, height=30))]
            return [(text, SimpleNamespace(x=x, y=y, width=w, height=h))
                    for text, (x, y, w, h) in lines]

        with patch.object(readers, "recognize", side_effect=recognize):
            room, rows = asyncio.run(readers._wechat_frame_parse(
                image, source, {"群甲": "r"}))
        self.assertEqual(room, "r")
        self.assertEqual(rows, [
            ("张三", "需要 GPT\nAPI 服务"),
            ("李四", "多少钱"),
            ("微信 OCR（发言人未知）", "无昵称消息"),
        ])

    def test_wechat_grouping_handles_darker_bubbles(self):
        source = dict(platform="wechat", title_height=60, incoming_x_max=130,
                      groups=[dict(id="r", name="群甲")])
        image = Image.new("RGB", (590, 340), (250, 250, 250))
        draw = ImageDraw.Draw(image)
        draw.rounded_rectangle((40, 150, 320, 220), radius=10, fill=(238, 238, 240))
        lines = [("王五", (45, 70, 40, 16)), ("需要 API", (60, 100, 100, 20))]

        async def recognize(image):
            if image.height == source["title_height"]:
                return [("群甲（12）", SimpleNamespace(x=0, y=0, width=200, height=30))]
            return [(text, SimpleNamespace(x=x, y=y, width=w, height=h))
                    for text, (x, y, w, h) in lines]

        with patch.object(readers, "recognize", side_effect=recognize):
            room, rows = asyncio.run(readers._wechat_frame_parse(
                image, source, {"群甲": "r"}))
        self.assertEqual(room, "r")
        self.assertEqual(rows, [("王五", "需要 API")])

    def test_wechat_wrong_title_never_reads_body(self):
        source = dict(platform="wechat", executable=WX, window_size=[640, 400],
                      chat_box=[10, 10, 600, 350], title_height=60, incoming_x_max=120,
                      groups=[dict(id="r", name="群甲")])
        target = make_target(101, WX, "Qt51514QWindowIcon", (10, 20, 650, 420))
        calls = []

        async def recognize(image):
            calls.append(image.height)
            if image.height == source["title_height"]:
                return [("其它群（12）", SimpleNamespace(x=0, y=0, width=200, height=30))]
            raise AssertionError("body must not be read")
        with ExitStack() as stack:
            stack.enter_context(patch.object(readers, "use_dpi_awareness"))
            stack.enter_context(patch.object(readers, "visible_area", return_value=True))
            stack.enter_context(patch.object(readers.window_targets, "window_target",
                                             return_value=target))
            stack.enter_context(patch.object(readers, "recognize", side_effect=recognize))
            stack.enter_context(patch("PIL.ImageGrab.grab",
                                      return_value=Image.new("RGB", (590, 340), "white")))
            self.assertEqual(asyncio.run(readers.read_wechat_target(
                target, source, self.spool, {"群甲": "r"})), "waiting")
        self.assertEqual(calls, [source["title_height"]])
        self.assertEqual(self.spool.batch({"r"})[0], [])


if __name__ == "__main__":
    unittest.main()
