"""Read-only top-level window metadata for per-window collector work.

This module never activates, restores, moves, clicks or types into a window,
and deliberately does not read window titles or client content. It exists so
multiple visible client windows can be discovered and identified by a later,
explicitly confirmed binding without relying on the foreground window.
"""
from __future__ import annotations

import ctypes
from ctypes import wintypes
from dataclasses import asdict, dataclass
import os
import sys


_DWMWA_CLOAKED = 14
_PROCESS_QUERY_LIMITED_INFORMATION = 0x1000


@dataclass(frozen=True)
class WindowTarget:
    hwnd: int
    executable: str
    class_name: str
    rect: tuple[int, int, int, int]
    dpi: int
    visible: bool
    minimized: bool
    cloaked: bool
    pid: int

    @property
    def width(self) -> int:
        return self.rect[2] - self.rect[0]

    @property
    def height(self) -> int:
        return self.rect[3] - self.rect[1]


def use_dpi_awareness() -> None:
    """Return physical-pixel window rectangles on DPI-scaled displays."""
    if sys.platform == "win32":
        try:
            ctypes.windll.user32.SetThreadDpiAwarenessContext(ctypes.c_void_p(-4))
        except (AttributeError, OSError):
            pass


def _normal_path(value: str) -> str:
    return os.path.normcase(os.path.abspath(value))


def _process_id(hwnd: int) -> int:
    user = ctypes.WinDLL("user32", use_last_error=True)
    user.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user.GetWindowThreadProcessId.restype = wintypes.DWORD
    pid = wintypes.DWORD()
    if not user.GetWindowThreadProcessId(wintypes.HWND(hwnd), ctypes.byref(pid)) or not pid.value:
        return 0
    return int(pid.value)


def _process_path(hwnd: int) -> str:
    user = ctypes.WinDLL("user32", use_last_error=True)
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    user.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user.GetWindowThreadProcessId.restype = wintypes.DWORD
    pid = wintypes.DWORD()
    if not user.GetWindowThreadProcessId(wintypes.HWND(hwnd), ctypes.byref(pid)) or not pid.value:
        return ""
    kernel.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    kernel.OpenProcess.restype = wintypes.HANDLE
    process = kernel.OpenProcess(_PROCESS_QUERY_LIMITED_INFORMATION, False, pid.value)
    if not process:
        return ""
    kernel.QueryFullProcessImageNameW.argtypes = [
        wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)]
    kernel.QueryFullProcessImageNameW.restype = wintypes.BOOL
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel.CloseHandle.restype = wintypes.BOOL
    try:
        path = ctypes.create_unicode_buffer(32768)
        length = wintypes.DWORD(len(path))
        if not kernel.QueryFullProcessImageNameW(process, 0, path, ctypes.byref(length)):
            return ""
        return path.value
    finally:
        kernel.CloseHandle(process)


def _class_name(hwnd: int) -> str:
    user = ctypes.WinDLL("user32", use_last_error=True)
    user.GetClassNameW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
    user.GetClassNameW.restype = ctypes.c_int
    name = ctypes.create_unicode_buffer(256)
    user.GetClassNameW(wintypes.HWND(hwnd), name, len(name))
    return name.value


def _is_cloaked(hwnd: int) -> bool:
    """DWM-cloaked windows are not on the visible desktop."""
    try:
        dwm = ctypes.WinDLL("dwmapi", use_last_error=True)
        dwm.DwmGetWindowAttribute.argtypes = [
            wintypes.HWND, wintypes.DWORD, ctypes.c_void_p, wintypes.DWORD]
        dwm.DwmGetWindowAttribute.restype = ctypes.c_long
        value = wintypes.DWORD()
        result = dwm.DwmGetWindowAttribute(
            wintypes.HWND(hwnd), _DWMWA_CLOAKED, ctypes.byref(value), ctypes.sizeof(value))
        return result == 0 and bool(value.value)
    except (AttributeError, OSError):
        return False


def _window_dpi(hwnd: int) -> int:
    user = ctypes.WinDLL("user32", use_last_error=True)
    try:
        user.GetDpiForWindow.argtypes = [wintypes.HWND]
        user.GetDpiForWindow.restype = wintypes.UINT
        return int(user.GetDpiForWindow(wintypes.HWND(hwnd)))
    except (AttributeError, OSError):
        return 0


def window_target(hwnd: int) -> WindowTarget:
    """Return metadata for one top-level HWND; never reads title or content."""
    use_dpi_awareness()
    user = ctypes.WinDLL("user32", use_last_error=True)
    user.GetWindowRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
    user.GetWindowRect.restype = wintypes.BOOL
    user.IsWindowVisible.argtypes = [wintypes.HWND]
    user.IsWindowVisible.restype = wintypes.BOOL
    user.IsIconic.argtypes = [wintypes.HWND]
    user.IsIconic.restype = wintypes.BOOL
    rect = wintypes.RECT()
    if not user.GetWindowRect(wintypes.HWND(hwnd), ctypes.byref(rect)):
        raise OSError("window no longer exists")
    return WindowTarget(
        hwnd=int(hwnd),
        executable=_process_path(hwnd),
        class_name=_class_name(hwnd),
        rect=(rect.left, rect.top, rect.right, rect.bottom),
        dpi=_window_dpi(hwnd),
        visible=bool(user.IsWindowVisible(wintypes.HWND(hwnd))),
        minimized=bool(user.IsIconic(wintypes.HWND(hwnd))),
        cloaked=_is_cloaked(hwnd),
        pid=_process_id(hwnd),
    )


def _enumerate_top_level() -> list[int]:
    user = ctypes.WinDLL("user32", use_last_error=True)
    callback_type = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    handles: list[int] = []

    def callback(hwnd, _lparam):
        handles.append(int(hwnd))
        return True

    user.EnumWindows.argtypes = [callback_type, wintypes.LPARAM]
    user.EnumWindows.restype = wintypes.BOOL
    callback = callback_type(callback)
    user.EnumWindows(callback, 0)
    return handles


def process_windows(executable: str) -> list[WindowTarget]:
    """All top-level windows belonging to the executable, including hidden ones."""
    wanted = _normal_path(executable)
    targets: list[WindowTarget] = []
    for hwnd in _enumerate_top_level():
        try:
            target = window_target(hwnd)
        except OSError:
            continue
        if target.executable and _normal_path(target.executable) == wanted:
            targets.append(target)
    return targets


def usable_windows(executable: str, min_size: tuple[int, int] = (300, 200)) -> list[WindowTarget]:
    """Visible, unminimized, uncloaked windows large enough to be chat windows."""
    min_width, min_height = min_size
    return [
        target for target in process_windows(executable)
        if target.visible and not target.minimized and not target.cloaked
        and target.width >= min_width and target.height >= min_height
    ]


def main(argv=None) -> int:
    import argparse
    import json

    parser = argparse.ArgumentParser(description="List read-only metadata for client windows")
    parser.add_argument("executable")
    parser.add_argument("--all", action="store_true", help="include hidden, minimized and cloaked windows")
    parser.add_argument("--min-width", type=int, default=300)
    parser.add_argument("--min-height", type=int, default=200)
    args = parser.parse_args(argv)
    targets = (process_windows(args.executable) if args.all
               else usable_windows(args.executable, (args.min_width, args.min_height)))
    for target in targets:
        print(json.dumps(asdict(target), ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
