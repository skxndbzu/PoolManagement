"""Read-only readers. No simulated interaction, incoming server or command dispatcher."""
import ctypes
from ctypes import wintypes
from difflib import SequenceMatcher
import os
from pathlib import Path
import re
import sys
import time
import unicodedata
from uuid import uuid4

from collector import digest, now
import window_bindings
import window_targets

ROOM = "selected"
_FUZZY_MIN_CHARS = 6
_FUZZY_MIN_RATIO = 0.92
_GAP_REASON = "no_reliable_overlap"


def use_dpi_awareness():
    """Use physical pixels for window sizes and calibration rectangles."""
    if sys.platform == "win32":
        try:
            ctypes.windll.user32.SetThreadDpiAwarenessContext(ctypes.c_void_p(-4))
        except (AttributeError, OSError):
            pass


def foreground(executable):
    """Match the foreground process by its full path. No process memory access."""
    user = ctypes.WinDLL("user32", use_last_error=True)
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    user.GetForegroundWindow.restype = wintypes.HWND
    handle = user.GetForegroundWindow()
    if not handle:
        return None
    hwnd = wintypes.HWND(handle)
    pid = wintypes.DWORD()
    user.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    kernel.OpenProcess.restype = wintypes.HANDLE
    process = kernel.OpenProcess(0x1000, False, pid)  # PROCESS_QUERY_LIMITED_INFORMATION
    if not process:
        return None
    try:
        path = ctypes.create_unicode_buffer(32768)
        size = wintypes.DWORD(len(path))
        if (not kernel.QueryFullProcessImageNameW(wintypes.HANDLE(process), 0, path, ctypes.byref(size))
                or Path(path.value) != Path(executable)):
            return None
    finally:
        kernel.CloseHandle(wintypes.HANDLE(process))
    rect = wintypes.RECT()
    if user.GetWindowRect(hwnd, ctypes.byref(rect)) and not user.IsIconic(hwnd):
        return handle, (rect.left, rect.top, rect.right, rect.bottom)
    return None


def _normalize(value):
    """Canonical text used only to align successive views, never to drop rows."""
    if not isinstance(value, str):
        raise ValueError("row text must be strings")
    cleaned = unicodedata.normalize("NFKC", value.replace("\x00", "")).strip()
    return "".join(cleaned.split()).translate({ord("×"): "x"}).casefold()


def _baseline_old(old):
    """Return (kind, rows_or_markers) for the previous local observation."""
    if not isinstance(old, list):
        raise ValueError("unsupported delta baseline")
    if all(isinstance(item, str) for item in old):
        return "legacy", old
    if all(isinstance(item, (list, tuple)) and len(item) == 2
           and all(isinstance(value, str) for value in item) for item in old):
        return "rows", [(item[0], item[1]) for item in old]
    raise ValueError("unsupported delta baseline")


def _row_match(old_row, new_row):
    if old_row[0] != new_row[0]:
        return False
    old_body, new_body = old_row[1], new_row[1]
    if old_body == new_body:
        return True
    if min(len(old_body), len(new_body)) < _FUZZY_MIN_CHARS:
        return False
    return SequenceMatcher(None, old_body, new_body, autojunk=False).ratio() >= _FUZZY_MIN_RATIO


def _overlap(old_rows, new_rows, *, legacy=False):
    """Longest reliable old-suffix/new-prefix anchor, preserving duplicate positions."""
    floor = min(len(old_rows), len(new_rows))
    for n in range(floor, 0, -1):
        if legacy:
            if old_rows[-n:] == new_rows[:n]:
                return n
            continue
        if not all(_row_match(old_rows[-n + i], new_rows[i]) for i in range(n)):
            continue
        exact = all(old_rows[-n + i][0] == new_rows[i][0]
                    and old_rows[-n + i][1] == new_rows[i][1] for i in range(n))
        if exact:
            return n
        # A multi-row sequence is a stable anchor; a lone fuzzy row needs
        # a long body so that generic short chat lines cannot align by chance.
        if n >= 2 or min(len(old_rows[-1][1]), len(new_rows[0][1])) >= 12:
            return n
    return 0


def _set_state(spool, key, value):
    setter = getattr(spool, "set", None)
    if setter is None:
        return
    database = getattr(spool, "db", None)
    if database is None:
        setter(key, value)
    else:
        with database:
            setter(key, value)


def _mark_read(spool, room):
    _set_state(spool, "last_read:" + room, now())


def _set_binding(spool, mode, rooms=()):
    _set_state(spool, "binding", {"mode": mode, "rooms": sorted(rooms)})


def _record_room_health(spool, room, status, fault=""):
    _set_state(spool, "room_health:" + room,
               {"status": status, "fault": fault, "at": now()})


def _mark_foreground_waiting(spool, rooms):
    for room in set(rooms.values()):
        _record_room_health(spool, room, "waiting", "not_foreground")


def _lease_expired(spool):
    """False when a caller has no lease deadline attached (legacy/custom use)."""
    if not hasattr(spool, "lease_until"):
        return False
    try:
        deadline = float(spool.lease_until)
    except (TypeError, ValueError):
        return True
    return deadline <= 0 or time.time() >= deadline


def desktop_delta(spool, room, rows):
    """Extract new text after a stable anchor, never an arbitrary transcript.

    First observation only establishes the baseline. A later view must overlap
    the old suffix at its prefix; otherwise a persisted gap is recorded and no
    row from the unknown view is emitted. Rows are aligned by position, so equal
    bodies remain distinct utterances. OCR whitespace/width/case noise is
    normalized for alignment; sufficiently long near-identical bodies may form
    an anchor. IDs are persisted atomically with the checkpoint by the spool.
    Returns False without writing when the finite authorization lease expired.
    """
    if _lease_expired(spool):
        return False
    if not rows:
        return True
    observed = now()
    previous_observed = spool.get("last_at:" + room, None)
    old = spool.get("last:" + room, [])
    normalized = [[_normalize(label), _normalize(text)] for label, text in rows]
    store_rows = getattr(spool, "store_checkpoint_rows", True)
    checkpoint = normalized if store_rows else [digest(pair) for pair in normalized]
    if not old:
        if _lease_expired(spool):
            return False
        spool.append(room, [], checkpoint, observed=observed)
        return True

    kind, baseline = _baseline_old(old)
    if kind == "legacy":
        current = [digest(pair) for pair in (rows if store_rows else normalized)]
        overlap = _overlap(baseline, current, legacy=True)
    else:
        overlap = _overlap(baseline, normalized)
    if not overlap:
        gap = dict(
            id=uuid4().hex,
            observed=observed,
            previous_observed=previous_observed,
            reason=_GAP_REASON,
            detail={"previous_rows": len(baseline), "current_rows": len(rows),
                    "legacy_baseline": kind == "legacy"},
        )
        if _lease_expired(spool):
            return False
        spool.append(room, [], checkpoint, observed=observed, gap=gap)
        return True

    events = []
    for label, text in rows[overlap:]:
        body = text.replace("\0", "").strip()[:4000]
        label = label.replace("\0", "").strip()[:256]
        if body and label:
            events.append(dict(id=uuid4().hex, room=room, sender=digest([room, label]),
                               label=label, body=body, published=now()))
    if _lease_expired(spool):
        return False
    spool.append(room, events, checkpoint, observed=observed)
    return True


def use_control_view():
    """QQNT's Chromium exposes the chat tree through the Control view.

    The Python UIA client defaults to RawViewWalker, which stops at the WebView
    shell for this QQNT build. Selected/retained elements keep the provider
    active for the duration of the read.
    """
    try:
        import uiautomation.uiautomation as native
        client = native._AutomationClient.instance()
        client.ViewWalker = client.IUIAutomation.ControlViewWalker
    except (ImportError, AttributeError):
        # The offline tests and non-UIA callers provide no native client.
        pass


def walk(control, depth=16):
    yield control
    if depth:
        for child in control.GetChildren():
            yield from walk(child, depth - 1)


def qq_rows(pane):
    for bubble in walk(pane):
        if "message" not in bubble.ClassName.split():
            continue
        nodes = list(walk(bubble))
        classes = [set(node.ClassName.split()) for node in nodes]
        if any("message-container--self" in tokens or "container--self" in tokens
               for tokens in classes):
            continue
        label = next((n.Name for n in nodes if "avatar-span" in n.ClassName.split() and n.Name), None)
        content = next((n for n in nodes if "message-content__wrapper" in n.ClassName.split()
                        or "msg-content-container" in n.ClassName.split()), None)
        if label and content:
            body = "".join(n.Name for n in walk(content) if n.ControlTypeName == "TextControl")
            if body.strip():
                yield label, body


def read_qq(source, spool, rooms):
    import uiautomation as auto
    if _lease_expired(spool):
        return "waiting"
    _mark_foreground_waiting(spool, rooms)
    use_dpi_awareness()
    use_control_view()
    target = foreground(source["executable"])
    if not target:
        return "waiting"
    root = auto.ControlFromHandle(target[0])
    header = root.ButtonControl(searchDepth=25, Compare=lambda control, depth:
                                "chat-header__contact-name" in control.ClassName.split())
    if not header.Exists(0, 0):
        return "waiting"
    name = header.Name.strip()
    if name not in rooms:
        return "waiting"
    room = rooms[name]
    pane = root.PaneControl(searchDepth=25, Name="消息列表")
    if not pane.Exists(0, 0):
        _record_room_health(spool, room, "error", "reader_error")
        return "error"
    rows = list(qq_rows(pane))
    if foreground(source["executable"]) != target or not header.Exists(0, 0) or header.Name.strip() != name:
        _record_room_health(spool, room, "waiting", "not_ready")
        return "waiting"
    if not desktop_delta(spool, room, rows):
        return "waiting"
    _mark_read(spool, room)
    health = "ready" if rows else "waiting"
    _record_room_health(spool, room, health, "" if rows else "no_visible_rows")
    return health


def _same_process(executable, expected):
    return (os.path.normcase(os.path.abspath(executable))
            == os.path.normcase(os.path.abspath(expected)))


def _target_current(source, target):
    """Re-check a bound HWND without activating it or reading its content."""
    if not (target.visible and not target.minimized and not target.cloaked):
        return False
    if not _same_process(target.executable, source["executable"]):
        return False
    try:
        current = window_targets.window_target(target.hwnd)
    except OSError:
        return False
    return (current.visible and not current.minimized and not current.cloaked
            and current.rect == target.rect
            and current.dpi == target.dpi
            and current.class_name == target.class_name
            and current.pid == target.pid
            and _same_process(current.executable, source["executable"]))


def _qq_window_root(hwnd):
    import uiautomation as auto
    return auto.ControlFromHandle(hwnd)


def read_qq_target(target, source, spool, rooms):
    """Read one caller-authorized QQ window; never changes focus.

    The caller must pass a window from an already confirmed local binding.
    This function verifies the current window and chat header before emitting
    any rows, but does not establish account or group identity by itself.
    """
    use_dpi_awareness()
    use_control_view()
    if _lease_expired(spool):
        return "waiting"
    if not _target_current(source, target):
        return "waiting"
    root = _qq_window_root(target.hwnd)
    header = root.ButtonControl(searchDepth=25, Compare=lambda control, depth:
                                "chat-header__contact-name" in control.ClassName.split())
    if not header.Exists(0, 0):
        return "waiting"
    name = header.Name.strip()
    if name not in rooms:
        return "waiting"
    pane = root.PaneControl(searchDepth=25, Name="消息列表")
    if not pane.Exists(0, 0):
        return "error"
    rows = list(qq_rows(pane))
    if not _target_current(source, target) or not header.Exists(0, 0) or header.Name.strip() != name:
        return "waiting"
    if not desktop_delta(spool, rooms[name], rows):
        return "waiting"
    _mark_read(spool, rooms[name])
    return "ready" if rows else "waiting"


async def recognize(image):
    from winrt.windows.globalization import Language
    from winrt.windows.graphics.imaging import BitmapAlphaMode, BitmapPixelFormat, SoftwareBitmap
    from winrt.windows.media.ocr import OcrEngine
    from winrt.windows.storage.streams import DataWriter
    engine = OcrEngine.try_create_from_language(Language("zh-Hans-CN"))
    if not engine:
        raise RuntimeError("Chinese OCR not installed")
    with DataWriter() as writer, SoftwareBitmap(
        BitmapPixelFormat.BGRA8, image.width, image.height, BitmapAlphaMode.IGNORE
    ) as bitmap:
        writer.write_bytes(image.convert("RGBA").tobytes("raw", "BGRA"))
        bitmap.copy_from_buffer(writer.detach_buffer())
        result = await engine.recognize_async(bitmap)
        return [(line.text, line.words[0].bounding_rect) for line in result.lines if len(line.words)]


def visible_area(hwnd, rect):
    """Fail closed when another window overlaps the sampled chat area."""
    user = ctypes.WinDLL("user32", use_last_error=True)
    user.WindowFromPoint.restype = wintypes.HWND
    user.GetAncestor.restype = wintypes.HWND
    x1, y1, x2, y2 = rect
    for y in range(y1, y2, 24):
        for x in range(x1, x2, 24):
            top = user.WindowFromPoint(wintypes.POINT(x, y))
            if not top or user.GetAncestor(wintypes.HWND(top), 2) != hwnd:
                return False
    return True


def wechat_name(title, rooms):
    # Reject one-to-one chats and require an exact name, ignoring OCR spacing.
    # Windows OCR commonly reads a lowercase x as U+00D7; normalise that single
    # visually identical substitution rather than loosening the name match.
    normalized = "".join(title.split()).translate({ord("×"): "x"})
    match = re.fullmatch(r"(.+)[（(][0-9]+[)）]", normalized)
    if match:
        target = match[1]
        return next((room for name, room in rooms.items()
                     if "".join(name.split()).translate({ord("×"): "x"}) == target), None)


async def red_circle_title(image, name):
    """Verify the leading emoji by pixels, never by dropping OCR punctuation."""
    if not name.startswith("🔴") or len(name) < 2:
        return False
    from PIL import Image, ImageChops
    rgb = image.convert("RGB")
    r, g, b = rgb.split()
    mask = ImageChops.subtract(r, ImageChops.lighter(g, b)).point(lambda v: 255 if v > 65 else 0)
    bounds = mask.getbbox()
    if not bounds:
        return False
    x, y, end, bottom = bounds
    w, h = end - x, bottom - y
    if (min(w, h) < 8 or max(w, h) > 64 or not 0.8 <= w/h <= 1.25
            or x > rgb.width // 3 or end >= rgb.width - 20):
        return False
    # Reject square badges, partial markers and any text before the circle.
    if x > 2 and rgb.crop((0, 0, x-2, rgb.height)).convert("L").getextrema()[0] < 130:
        return False
    shape = mask.crop(bounds)
    if not 0.56 <= shape.histogram()[255] / (w*h) <= 0.91:
        return False
    if any(shape.getpixel((i, j)) for i in (0, w-1) for j in (0, h-1)):
        return False
    if not shape.getpixel((w//2, h//2)):
        return False
    # Keep a blank margin so the OCR engine can segment the first letters.
    suffix = Image.new("RGB", (rgb.width-end+16, rgb.height), "white")
    suffix.paste(rgb.crop((end, 0, rgb.width, rgb.height)), (16, 0))
    for scale in (1, 2, 3):
        view = suffix if scale == 1 else suffix.resize(
            (suffix.width*scale, suffix.height*scale), Image.Resampling.LANCZOS)
        lines = await recognize(view)
        if len(lines) == 1 and wechat_name(lines[0][0], {name[1:]: ROOM}) == ROOM:
            return True
    return False


def _wechat_page_color(body):
    width, height = body.size
    if width <= 0 or height <= 0:
        return (255, 255, 255)
    strip = body.crop((min(2, width - 1), 0, min(8, width), height)).convert("RGB")
    colors = strip.getcolors(maxcolors=max(1, strip.width * strip.height))
    if not colors:
        return strip.getpixel((0, 0))
    return max(colors, key=lambda item: item[0])[1]


def _wechat_bubble_mask(body):
    from PIL import Image, ImageChops
    rgb = body.convert("RGB")
    width, height = rgb.size
    if width <= 0 or height <= 0:
        return None
    background = _wechat_page_color(rgb)
    background_luma = (299 * background[0] + 587 * background[1] + 114 * background[2]) // 1000
    red, green, blue = rgb.split()
    high = ImageChops.lighter(ImageChops.lighter(red, green), blue)
    low = ImageChops.darker(ImageChops.darker(red, green), blue)
    neutral = ImageChops.difference(high, low).point(lambda value: 255 if value <= 18 else 0)
    luma = rgb.convert("L")
    different = ImageChops.difference(
        luma, Image.new("L", rgb.size, background_luma)).point(
        lambda value: 255 if value >= 6 else 0)
    return ImageChops.multiply(neutral, different)


def _wechat_legacy_rows(body, lines, incoming_x_max):
    rows = []
    for text, rect in lines:
        x = int(rect.x)
        y = int(rect.y + rect.height / 2)
        if 6 <= x <= incoming_x_max and min(body.getpixel((x - 6, y))) >= 250:
            rows.append(("微信 OCR（发言人未知）", text))
    return rows


def _wechat_label(nickname):
    if not nickname:
        return "微信 OCR（发言人未知）"
    value = " ".join(nickname.replace("\x00", "").split())
    return value[:256] or "微信 OCR（发言人未知）"


def _wechat_rows(body, lines, incoming_x_max):
    """Group incoming OCR lines by visible bubble; fall back to line reading.

    Uses only the visible body pixels. Green/own bubbles are excluded by the
    neutral-colour mask and the incoming x bound; system/time lines outside
    bubbles are not read. OCR nicknames are still not stable account IDs.
    """
    width, height = body.size
    if not lines or width <= 0 or height <= 0:
        return []
    mask = _wechat_bubble_mask(body)
    if mask is None:
        return _wechat_legacy_rows(body, lines, incoming_x_max)
    pixels = mask.tobytes()
    labels = [-1] * (width * height)
    components = {}
    seeded = {}
    next_label = 0
    for index, (_text, rect) in enumerate(lines):
        x = int(rect.x)
        y = int(rect.y + rect.height / 2)
        if x > incoming_x_max or x < 6 or y < 0 or y >= height:
            continue
        seed = y * width + (x - 6)
        if not pixels[seed]:
            continue
        label = labels[seed]
        if label < 0:
            label = next_label
            next_label += 1
            stack = [seed]
            labels[seed] = label
            min_x = max_x = x - 6
            min_y = max_y = y
            while stack:
                current = stack.pop()
                row, column = divmod(current, width)
                if column < min_x:
                    min_x = column
                elif column > max_x:
                    max_x = column
                if row < min_y:
                    min_y = row
                elif row > max_y:
                    max_y = row
                if column > 0:
                    neighbor = current - 1
                    if pixels[neighbor] and labels[neighbor] < 0:
                        labels[neighbor] = label
                        stack.append(neighbor)
                if column + 1 < width:
                    neighbor = current + 1
                    if pixels[neighbor] and labels[neighbor] < 0:
                        labels[neighbor] = label
                        stack.append(neighbor)
                if row > 0:
                    neighbor = current - width
                    if pixels[neighbor] and labels[neighbor] < 0:
                        labels[neighbor] = label
                        stack.append(neighbor)
                if row + 1 < height:
                    neighbor = current + width
                    if pixels[neighbor] and labels[neighbor] < 0:
                        labels[neighbor] = label
                        stack.append(neighbor)
            components[label] = (min_x, min_y, max_x, max_y)
        seeded[index] = label
    if not seeded:
        return _wechat_legacy_rows(body, lines, incoming_x_max)

    grouped = {}
    for index, label in seeded.items():
        grouped.setdefault(label, []).append(index)
    for index, (_text, rect) in enumerate(lines):
        if index in seeded:
            continue
        center_x = int(rect.x + rect.width / 2)
        center_y = int(rect.y + rect.height / 2)
        for label, (min_x, min_y, max_x, max_y) in components.items():
            if min_x - 1 <= center_x <= max_x + 1 and min_y - 1 <= center_y <= max_y + 1:
                grouped.setdefault(label, []).append(index)
                break
    used = {index for indexes in grouped.values() for index in indexes}
    rows = []
    for label, indexes in sorted(grouped.items(), key=lambda item: components[item[0]][1]):
        min_x, min_y, _max_x, _max_y = components[label]
        nickname = None
        candidates = []
        for index, (text, rect) in enumerate(lines):
            if index in used:
                continue
            left = int(rect.x)
            bottom = int(rect.y + rect.height)
            gap = min_y - bottom
            if gap < -2 or gap > 48:
                continue
            if not (min_x - 40 <= left <= min_x + 80 and left <= incoming_x_max):
                continue
            center_x = int(rect.x + rect.width / 2)
            center_y = int(rect.y + rect.height / 2)
            if any(inner[0] - 1 <= center_x <= inner[2] + 1 and
                   inner[1] - 1 <= center_y <= inner[3] + 1
                   for inner in components.values()):
                continue
            candidates.append((gap, left, index, text))
        if candidates:
            gap, _left, index, nickname = min(candidates)
            used.add(index)
        texts = [lines[index][0].replace("\x00", "") for index in sorted(
            indexes, key=lambda i: (int(lines[i][1].y), int(lines[i][1].x)))]
        body_text = "\n".join(value for value in texts if value)
        if body_text:
            rows.append((_wechat_label(nickname), body_text))
    return rows


async def _wechat_frame_parse(frame, source, rooms):
    """Identify the exact group and extract incoming text from one frame."""
    edge = source["title_height"]
    title_image = frame.crop((0, 0, frame.width, edge))
    title = await recognize(title_image)
    room = None
    for name, room_id in rooms.items():
        if name.startswith("🔴"):
            if await red_circle_title(title_image, name):
                room = room_id
                break
        elif len(title) == 1:
            room = wechat_name(title[0][0], {name: room_id})
            if room:
                break
    if not room:
        return None, []
    body = frame.crop((0, edge, frame.width, frame.height)).convert("RGB")
    rows = _wechat_rows(body, await recognize(body), source["incoming_x_max"])
    return room, rows


async def read_wechat(source, spool, rooms):
    from PIL import ImageGrab
    if _lease_expired(spool):
        return "waiting"
    _mark_foreground_waiting(spool, rooms)
    use_dpi_awareness()
    target = foreground(source["executable"])
    if not target:
        return "waiting"
    handle, (left, top, right, bottom) = target
    if [right - left, bottom - top] != source["window_size"]:
        return "waiting"
    x1, y1, x2, y2 = source["chat_box"]
    edge = source["title_height"]
    if not (0 <= x1 < x2 <= right-left and 0 <= y1 < y1+edge < y2 <= bottom-top):
        raise ValueError("invalid capture area")
    box = (left+x1, top+y1, left+x2, top+y2)
    if not visible_area(handle, box):
        return "waiting"
    # Both OCR passes use the very same frame. No desktop pixels are saved.
    frame = ImageGrab.grab(bbox=box, all_screens=True)
    if foreground(source["executable"]) != target or not visible_area(handle, box):
        return "waiting"
    room, rows = await _wechat_frame_parse(frame, source, rooms)
    if not room:
        return "waiting"
    if not desktop_delta(spool, room, rows):
        return "waiting"
    _mark_read(spool, room)
    health = "ready" if rows else "waiting"
    _record_room_health(spool, room, health, "" if rows else "no_visible_rows")
    return health


async def read_wechat_target(target, source, spool, rooms):
    """Read one caller-authorized WeChat window using only visible screen pixels."""
    from PIL import ImageGrab
    use_dpi_awareness()
    if _lease_expired(spool):
        return "waiting"
    if not _target_current(source, target):
        return "waiting"
    if [target.width, target.height] != source["window_size"]:
        return "waiting"
    x1, y1, x2, y2 = source["chat_box"]
    edge = source["title_height"]
    if not (0 <= x1 < x2 <= target.width and 0 <= y1 < y1+edge < y2 <= target.height):
        raise ValueError("invalid capture area")
    left, top = target.rect[0], target.rect[1]
    box = (left+x1, top+y1, left+x2, top+y2)
    if not visible_area(target.hwnd, box):
        return "waiting"
    frame = ImageGrab.grab(bbox=box, all_screens=True)
    if not _target_current(source, target) or not visible_area(target.hwnd, box):
        return "waiting"
    room, rows = await _wechat_frame_parse(frame, source, rooms)
    if not room or not _target_current(source, target) or not visible_area(target.hwnd, box):
        return "waiting"
    if not desktop_delta(spool, room, rows):
        return "waiting"
    _mark_read(spool, room)
    return "ready" if rows else "waiting"


async def read_telegram(source, spool, selected):
    from telethon import TelegramClient, types, utils
    if _lease_expired(spool):
        return "waiting"
    session = Path(os.environ["TELEGRAM_SESSION_FILE"])
    if not session.is_absolute() or session.suffix != ".session" or not session.is_file():
        raise ValueError("pre-authorized local session required")
    client = TelegramClient(str(session), int(os.environ["TELEGRAM_API_ID"]),
                            os.environ["TELEGRAM_API_HASH"], receive_updates=False,
                            request_retries=1, connection_retries=1, flood_sleep_threshold=0)
    try:
        await client.connect()
        me = await client.get_me()
        if not me or me.bot or str(me.id) != source["account"]:
            raise PermissionError("unexpected Telegram account")
        failed = False
        expired = False
        for room in sorted(str(room) for room in selected):
            if _lease_expired(spool):
                expired = True
                break
            fault = ""
            try:
                try:
                    room_id = int(room)
                except (TypeError, ValueError):
                    fault = "malformed_room"
                    raise ValueError("invalid room id") from None
                try:
                    entity = await client.get_entity(room_id)
                except Exception:
                    fault = "group_inaccessible"
                    raise
                if _lease_expired(spool):
                    expired = True
                    break
                if not (isinstance(entity, types.Chat) or getattr(entity, "megagroup", False)):
                    fault = "wrong_group_type"
                    raise ValueError("not a group")
                if str(utils.get_peer_id(entity)) != room:
                    fault = "wrong_peer"
                    raise ValueError("wrong room")
                last = spool.get("last:" + room)
                if last is None:
                    newest = await client.get_messages(entity, limit=1)
                    if _lease_expired(spool):
                        expired = True
                        break
                    spool.append(room, [], newest[0].id if newest else 0)
                    _mark_read(spool, room)
                else:
                    events = []
                    async for message in client.iter_messages(entity, min_id=last, reverse=True, limit=100):
                        last = max(last, message.id)
                        text = (message.raw_text or "").replace("\0", "").strip()
                        if not text or message.out or not message.sender_id or message.sender_id == me.id:
                            continue
                        label = utils.get_display_name(message.sender) if message.sender else ""
                        event = dict(id=str(message.id), room=room, sender=str(message.sender_id),
                                     label=label.strip()[:256] or str(message.sender_id),
                                     body=text[:4000], published=message.date.isoformat())
                        if message.reply_to_msg_id:
                            event["reply_to"] = str(message.reply_to_msg_id)
                        events.append(event)
                    if _lease_expired(spool):
                        expired = True
                        break
                    spool.append(room, events, last)
                    _mark_read(spool, room)
            except Exception as exc:
                # Native exceptions can include message bodies; log only the type.
                if _lease_expired(spool):
                    expired = True
                    break
                print(source["platform"], room, "reader error", type(exc).__name__,
                      file=sys.stderr)
                _record_room_health(spool, room, "error", fault or "reader_exception")
                failed = True
                continue
            if _lease_expired(spool):
                expired = True
                break
            _record_room_health(spool, room, "ready", "")
        if failed:
            return "error"
        return "waiting" if expired else "ready"
    finally:
        await client.disconnect()


async def read_bound_windows(source, spool, selected):
    """Use an explicitly confirmed local binding set when it exists.

    Returns None only when no binding file is present, allowing the legacy
    foreground reader to run. An existing invalid binding file is fail-closed.
    """
    try:
        bindings = window_bindings.load_bindings(source)
    except window_bindings.BindingError:
        _set_binding(spool, "error")
        return "error"
    if bindings is None:
        _set_binding(spool, "foreground")
        return None
    _set_binding(spool, "bound", bindings)
    if not selected:
        return "waiting"
    statuses = []
    expired = False
    for room_id in sorted(selected):
        if _lease_expired(spool):
            expired = True
            break
        binding = bindings.get(room_id)
        if binding is None:
            _record_room_health(spool, room_id, "error", "binding_missing")
            statuses.append("error")
            continue
        if not window_bindings.target_is_current(source, binding.target):
            _record_room_health(spool, room_id, "error", "window_unavailable")
            statuses.append("error")
            continue
        try:
            status = await read_window_target(source, spool, {room_id}, binding.target)
        except Exception as exc:
            # Never log message bodies; the exception type is enough for this layer.
            print(source["platform"], room_id, "window reader error", type(exc).__name__,
                  file=sys.stderr)
            _record_room_health(spool, room_id, "error", "reader_exception")
            statuses.append("error")
            continue
        if status not in ("ready", "waiting", "error"):
            _record_room_health(spool, room_id, "error", "invalid_reader_status")
            statuses.append("error")
            continue
        _record_room_health(spool, room_id, status,
                            "" if status == "ready" else ("not_ready" if status == "waiting" else "reader_error"))
        statuses.append(status)
    if "error" in statuses:
        return "error"
    if expired:
        return "waiting"
    return "ready" if "ready" in statuses else "waiting"


async def read(source, spool, selected):
    if _lease_expired(spool):
        return "waiting"
    rooms = {r["name"]: r["id"] for r in source["groups"] if r["id"] in selected}
    if source["platform"] in ("qq", "wechat"):
        bound = await read_bound_windows(source, spool, selected)
        if bound is not None:
            return bound
    if _lease_expired(spool):
        return "waiting"
    if source["platform"] == "qq":
        return read_qq(source, spool, rooms)
    if source["platform"] == "wechat":
        return await read_wechat(source, spool, rooms)
    return await read_telegram(source, spool, selected)


async def read_window_target(source, spool, selected, target):
    """Read a caller-confirmed window target; no window discovery or activation."""
    if _lease_expired(spool):
        return "waiting"
    rooms = {r["name"]: r["id"] for r in source["groups"] if r["id"] in selected}
    if source["platform"] == "qq":
        return read_qq_target(target, source, spool, rooms)
    if source["platform"] == "wechat":
        return await read_wechat_target(target, source, spool, rooms)
    raise ValueError("window target reading supports qq and wechat only")
