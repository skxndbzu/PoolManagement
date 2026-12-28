"""Interactive local window binding for a source's allowlist.

Run once per platform while the authorized group windows are visible. Only
window metadata and titles are read; no chat content is sampled or stored.
"""
from __future__ import annotations

import argparse
import ctypes
from ctypes import wintypes
import json
from pathlib import Path
import sys

from collector import validate
import window_bindings
import window_targets


def window_title(hwnd):
    user = ctypes.WinDLL("user32", use_last_error=True)
    user.GetWindowTextLengthW.argtypes = [wintypes.HWND]
    user.GetWindowTextLengthW.restype = ctypes.c_int
    user.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
    user.GetWindowTextW.restype = ctypes.c_int
    length = user.GetWindowTextLengthW(wintypes.HWND(hwnd))
    if length <= 0:
        return ""
    buffer = ctypes.create_unicode_buffer(length + 1)
    user.GetWindowTextW(wintypes.HWND(hwnd), buffer, length + 1)
    return " ".join("".join(ch if ch.isprintable() else " " for ch in buffer.value).split())[:160]


def choose_source(config, platform, account):
    matches = [row for row in config.get("sources", [])
               if row.get("platform") == platform and (account is None or row.get("account") == account)]
    if len(matches) != 1:
        raise ValueError("选择唯一匹配的平台/账号源，或使用 --account")
    source = matches[0]
    validate(dict(source, enabled=True))
    return source


def show_candidates(candidates):
    for number, target in enumerate(candidates, 1):
        title = window_title(target.hwnd) or "(无标题)"
        print(f"  {number}. {title} | {target.class_name} | {target.width}x{target.height} | pid {target.pid}")


def bind(source, candidates, ask=None):
    ask = ask or input
    bindings = []
    selected_numbers = set()
    print("允许名单：")
    for row in source["groups"]:
        print(f"  - [{row['id']}] {row['name']}")
    print("输入窗口编号绑定；直接回车跳过。一个窗口只能绑定一个群。")
    for row in source["groups"]:
        while True:
            answer = ask(f"绑定 {row['name']} 到窗口编号（回车跳过）: ").strip()
            if not answer:
                break
            try:
                number = int(answer)
            except ValueError:
                print("请输入数字编号或直接回车。")
                continue
            if not 1 <= number <= len(candidates):
                print("窗口编号超出范围。")
                continue
            if number in selected_numbers:
                print("该窗口已绑定其他群，请选择另一个窗口。")
                continue
            selected_numbers.add(number)
            bindings.append(window_bindings.WindowBinding(
                room_id=row["id"], room_name=row["name"],
                target=candidates[number - 1], confirmed_by_user=True))
            break
    if not bindings:
        raise ValueError("至少绑定一个群")
    print("即将保存：")
    for binding in bindings:
        print(f"  {binding.room_name} -> 窗口 hwnd {binding.target.hwnd}")
    confirmation = ask(
        f"确认当前官方客户端登录的是账号 {source['account']}，且以上群窗口绑定正确？(yes/no): "
    ).strip().lower()
    if confirmation not in ("y", "yes", "是"):
        raise ValueError("未确认，取消保存")
    return bindings


def run(argv=None):
    parser = argparse.ArgumentParser(description="只读列出官方客户端窗口并人工绑定群窗口")
    parser.add_argument("--config", type=Path, required=True, help="本机 collector JSON 配置")
    parser.add_argument("--platform", choices=("qq", "wechat"), required=True)
    parser.add_argument("--account", help="平台账号别名；配置中只有一个匹配源时可省略")
    args = parser.parse_args(argv)
    try:
        config = json.loads(args.config.read_text(encoding="utf-8-sig"))
        source = choose_source(config, args.platform, args.account)
        destination = window_bindings.binding_path(source)
        if destination.exists():
            print(f"将覆盖现有绑定文件：{destination}")
        print("警告：会列出该官方客户端可见窗口的标题；只显示元数据，不读取或保存群消息正文。")
        print("请只打开已授权测试群窗口；不要绑定私聊或其他群。")
        candidates = window_targets.usable_windows(source["executable"])
        if not candidates:
            print("没有发现可见且未最小化的官方客户端窗口。", file=sys.stderr)
            return 2
        show_candidates(candidates)
        bindings = bind(source, candidates)
        saved = window_bindings.save_bindings(source, bindings, account_confirmed=True)
        print(f"已保存绑定：{saved}")
        print("窗口需保持原位置和大小；移动/重建/重登后应重新运行本工具。")
        return 0
    except (OSError, ValueError, EOFError, KeyboardInterrupt) as exc:
        print(f"窗口绑定未完成：{exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(run())
