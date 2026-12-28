"""Interactive, single-group Windows diagnostic. No database, ingest, or network.

Run with the existing preview Python and -IB. Nothing is sampled until the
operator confirms a group and brings its official client to the foreground.
"""
import asyncio
import ctypes
from pathlib import Path
import sys
import tkinter as tk
from tkinter import ttk

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import readers


CLIENTS = {
    "qq": r"C:\Program Files\Tencent\QQNT\QQ.exe",
    "wechat": r"D:\weichat\Weixin\Weixin.exe",
}
ROOM = "selected"


class CountOnly:
    """Minimal desktop_delta sink. Never retain event bodies or sender labels."""
    store_checkpoint_rows = False

    def __init__(self):
        self.previous = []
        self.added = 0
        self.overlap = False
        self.observed = None

    def get(self, key, default):
        if key == "last:" + ROOM:
            return self.previous or default
        if key == "last_at:" + ROOM:
            return self.observed or default
        raise ValueError("unexpected room")

    def append(self, room, events, checkpoint, *, observed=None, gap=None):
        if room != ROOM:
            raise ValueError("unexpected room")
        had_previous = bool(self.previous)
        self.overlap = had_previous and gap is None
        self.added = len(events)
        self.previous = checkpoint
        self.observed = observed


def calibration(rect, points):
    """Coordinates relative to a fixed client window. Never infer from other chats."""
    left, top, right, bottom = rect
    width, height = right - left, bottom - top
    (x1, y1), (x2, y2), (edge, divider) = points
    if not (0 <= x1 < edge < x2 <= width and 0 <= y1 < divider < y2 <= height
            and 18 <= divider - y1 <= 150 and 100 <= x2 - x1
            and 10 <= edge - x1 <= (x2 - x1) // 2 and y2 - divider >= 50):
        raise ValueError("invalid capture rectangle")
    return dict(window_size=[width, height], chat_box=[x1, y1, x2, y2],
                title_height=divider-y1, incoming_x_max=edge-x1)


async def marked_wechat(source, name, target, counter):
    """Use only the manually marked region. Title and body must share one frame."""
    from PIL import ImageGrab
    hwnd, (left, top, right, bottom) = target
    x1, y1, x2, y2 = source["chat_box"]
    edge = source["title_height"]
    if not (0 <= x1 < x2 <= right-left and 0 <= y1 < y1+edge < y2 <= bottom-top):
        return "waiting"
    box = left+x1, top+y1, left+x2, top+y2

    def visible():
        return readers.foreground(source["executable"]) == target and readers.visible_area(hwnd, box)

    if not visible():
        return "waiting"
    frame = ImageGrab.grab(bbox=box, all_screens=True)
    if not visible() or not await readers.red_circle_title(frame.crop((0, 0, frame.width, edge)), name):
        return "title"
    if not visible():
        return "waiting"
    body = frame.crop((0, edge, frame.width, frame.height)).convert("RGB")
    rows = []
    for text, rect in await readers.recognize(body):
        x, y = int(rect.x), int(rect.y + rect.height / 2)
        if 6 <= x <= source["incoming_x_max"] and min(body.getpixel((x-6, y))) >= 250:
            rows.append(("incoming", text))
    if not visible():
        return "waiting"
    readers.desktop_delta(counter, ROOM, rows)
    return "ready" if rows else "empty"


def sample(source, name, target, counter):
    if readers.foreground(source["executable"]) != target:
        return "waiting"
    if source["platform"] == "qq":
        return readers.read_qq(source, counter, {name: ROOM})
    if source["platform"] != "wechat":
        raise ValueError("unsupported platform")
    if name.startswith("🔴"):
        return asyncio.run(marked_wechat(source, name, target, counter))
    return asyncio.run(readers.read_wechat(source, counter, {name: ROOM}))


def run(presets=None, report=None):
    # Thread-local DPI context only. No changes to the system or the client.
    if not ctypes.windll.user32.SetThreadDpiAwarenessContext(ctypes.c_void_p(-4)):
        raise RuntimeError("DPI context unavailable")
    root = tk.Tk()
    root.title("塔台 · 单群只读验证")
    root.resizable(False, False)
    panel = ttk.Frame(root, padding=22)
    panel.pack()
    ttk.Label(panel, text="只检查一个已打开的群", font=("Microsoft YaHei UI", 14, "bold")).pack(anchor="w")
    prompt = ("先在官方客户端打开目标群，确认没有同名联系人或群。\n"
              "只在本机输入准确群名，不含人数。不会枚举群、发消息或写入工作台。")
    if presets:
        prompt = ("已限定两个目标群。请先在客户端核对群号和群名。\n"
                  f"QQ  {presets['qq']}（{presets['number']}）\n微信  {presets['wechat']}\n"
                  "逐个点击下方按钮，随即切回对应群。只计数，不上报。")
    ttk.Label(panel, text=prompt).pack(anchor="w", pady=10)
    entry = ttk.Entry(panel, width=46, show="●", exportselection=False)
    if not presets:
        entry.pack(anchor="w")
    status = tk.StringVar(value="点击后有 8 秒切换到目标群，请保持前台、无遮挡且不要滚动。\n"
                                "微信使用浅色模式，另需按提示标记聊天范围。两次取样间隔 8 秒。")
    ttk.Label(panel, textvariable=status, width=62, wraplength=435).pack(anchor="w", pady=12)
    controls = ttk.Frame(panel)
    controls.pack(anchor="w")
    buttons = []
    overlay = None
    pending = None
    data = {}

    def finish(message):
        nonlocal overlay, pending
        if pending is not None:
            root.after_cancel(pending)
            pending = None
        if overlay is not None:
            overlay.destroy()
            overlay = None
        if report and data:
            report(data["source"]["platform"], message)
        data.clear()
        status.set(message)
        entry.configure(state="normal")
        for button in buttons:
            button.configure(state="normal")
        root.deiconify()
        root.lift()

    def failure(*_):
        finish("验证已停止。请检查窗口、权限、QQ 辅助功能或微信标记范围。")

    root.report_callback_exception = failure  # never print UI text or exception details

    def observe():
        nonlocal pending
        pending = None
        counter = data["counter"]
        result = sample(data["source"], data["name"], data["target"], counter)
        if result == "title":
            finish("微信标题未通过红色圆形、完整群名及人数校验。未识别正文。")
        elif result == "empty":
            finish("微信群标题匹配，未识别到可计数的入站文本。")
        elif result != "ready" or not counter.previous:
            finish("未匹配指定群或未识别到可计数的入站文本。请检查窗口与群名。")
        elif "baseline" not in data:
            data["baseline"] = len(counter.previous)
            pending = root.after(8000, observe)
        else:
            unit = "条可见文本" if data["source"]["platform"] == "qq" else "行 OCR 候选文本"
            delta = f"新增 {counter.added} {unit}" if counter.overlap else "两次画面无重叠，无法判定新增量"
            finish(f"只读验证结束。首次 {data['baseline']} {unit}，再次 {len(counter.previous)} {unit}。\n"
                   f"{delta}。未保存或上报内容。")

    def calibrate():
        nonlocal overlay, pending
        rect = data["target"][1]
        left, top, right, bottom = rect
        width, height = right-left, bottom-top
        overlay = tk.Toplevel(root)
        overlay.overrideredirect(True)
        overlay.attributes("-topmost", True)
        overlay.attributes("-alpha", 0.48)
        overlay.geometry(f"{width}x{height}+0+0")
        canvas = tk.Canvas(overlay, bg="#092343", highlightthickness=0, cursor="crosshair")
        canvas.pack(fill="both", expand=True)
        steps = ["① 点击聊天区域左上角，包含群标题，排除左侧会话列表",
                 "② 点击消息区右下角，排除输入框与右侧成员栏",
                 "③ 点击标题栏下边缘，横向位于左侧气泡起点稍右处"]
        points = []
        tip = canvas.create_text(width//2, height//2, text=steps[0] + "   Esc 取消",
                                 fill="white", font=("Microsoft YaHei UI", 13, "bold"), width=width-30)

        def mark(e):
            nonlocal overlay, pending
            if (canvas.winfo_rootx(), canvas.winfo_rooty(), canvas.winfo_width(),
                    canvas.winfo_height()) != (left, top, width, height):
                finish("窗口坐标不一致，已取消。")
                return
            points.append((e.x, e.y))
            canvas.create_oval(e.x-5, e.y-5, e.x+5, e.y+5, fill="white")
            if len(points) < 3:
                canvas.itemconfigure(tip, text=steps[len(points)] + "   Esc 取消")
                return
            data["source"].update(calibration(rect, points))
            root.after_cancel(pending)
            overlay.destroy()
            overlay = None
            pending = root.after(2000, observe)

        canvas.bind("<Button-1>", mark)
        overlay.bind("<Escape>", lambda _: finish("已取消。"))
        overlay.update_idletasks()
        # SetWindowPos positions our overlay on monitors with negative coordinates.
        handle = ctypes.c_void_p(overlay.winfo_id())
        user = ctypes.windll.user32
        user.GetAncestor.restype = ctypes.c_void_p
        window = ctypes.c_void_p(user.GetAncestor(handle, 2))
        if not window.value or not user.SetWindowPos(window, 0, left, top, width, height, 0x0004):
            raise RuntimeError("overlay unavailable")
        overlay.focus_set()
        pending = root.after(60000, lambda: finish("标记超时，已取消。"))

    def identify():
        nonlocal pending
        pending = None
        target = readers.foreground(data["source"]["executable"])
        if not target:
            finish("未找到匹配的前台客户端，已停止。")
            return
        data["target"] = target
        if data["source"]["platform"] == "wechat":
            calibrate()
        else:
            import uiautomation as auto
            auto.Logger.SetLogFile("")
            observe()

    def start(platform):
        nonlocal pending
        name = presets[platform] if presets else entry.get().strip()
        entry.delete(0, "end")
        if not name or len(name) > 256:
            status.set("请输入一个准确的群名。")
            return
        entry.configure(state="disabled")
        for button in buttons:
            button.configure(state="disabled")
        data.update(name=name, source=dict(platform=platform, executable=CLIENTS[platform]), counter=CountOnly())
        root.withdraw()
        pending = root.after(8000, identify)

    for platform, label in [("qq", "验证 QQ 群"), ("wechat", "验证微信群")]:
        button = ttk.Button(controls, text=label, command=lambda p=platform: start(p))
        button.pack(side="left", padx=(0, 10))
        buttons.append(button)
    ttk.Button(controls, text="关闭", command=root.destroy).pack(side="left")
    if presets:
        root.lift()
        root.after(900000, root.destroy)
    root.mainloop()


if __name__ == "__main__":
    try:
        run()
    except Exception:
        sys.exit("无法启动本地单群验证，请检查桌面环境。")
