"""Operator-confirmed, local-only window bindings for the Windows collector.

Bindings are intentionally outside the repository and do not contain window
titles or chat content.  The collector uses them only after an operator has
explicitly confirmed the mapping; missing or corrupt bindings fail closed.
"""
from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import tempfile

from local_protection import is_sealed_text, seal_text, unseal_text
import window_targets

BINDINGS_VERSION = 1
MAX_BINDINGS = 500
MAX_FILE_BYTES = 2 * 1024 * 1024
BINDING_ENTROPY = b"PoolGuardCollector/window-bindings/v1"


class BindingError(ValueError):
    pass


@dataclass(frozen=True)
class WindowBinding:
    room_id: str
    room_name: str
    target: window_targets.WindowTarget
    confirmed_by_user: bool = True


def _clean(value, limit, label):
    if not isinstance(value, str) or not 0 < len(value) <= limit or value.strip() != value or "\x00" in value:
        raise BindingError(f"invalid {label}")
    return value


def _same_path(left, right):
    if not isinstance(left, str) or not isinstance(right, str) or not left or not right:
        return False
    return os.path.normcase(os.path.abspath(left)) == os.path.normcase(os.path.abspath(right))


def bindings_dir():
    override = os.environ.get("COLLECTOR_BINDINGS_DIR")
    if override:
        path = Path(override).expanduser()
    else:
        local = os.environ.get("LOCALAPPDATA")
        if not local:
            raise BindingError("LOCALAPPDATA is unavailable")
        path = Path(local) / "PoolGuardCollector" / "bindings"
    if not path.is_absolute():
        raise BindingError("bindings directory must be absolute")
    return path


def binding_path(source):
    platform = source.get("platform")
    if platform not in ("qq", "wechat"):
        raise BindingError("window bindings support qq and wechat only")
    account = _clean(source.get("account"), 128, "account")
    fingerprint = hashlib.sha256(account.encode("utf-8")).hexdigest()[:32]
    return bindings_dir() / f"{platform}-{fingerprint}.json"


def _target_dict(target):
    if not isinstance(target, window_targets.WindowTarget):
        raise BindingError("invalid window target")
    return {
        "hwnd": target.hwnd,
        "executable": target.executable,
        "class_name": target.class_name,
        "rect": list(target.rect),
        "dpi": target.dpi,
        "pid": target.pid,
        "visible": target.visible,
        "minimized": target.minimized,
        "cloaked": target.cloaked,
    }


def _target_from(data):
    if not isinstance(data, dict) or set(data) != {
            "hwnd", "executable", "class_name", "rect", "dpi", "pid",
            "visible", "minimized", "cloaked"}:
        raise BindingError("invalid target schema")
    hwnd, dpi, pid = data["hwnd"], data["dpi"], data["pid"]
    rect = data["rect"]
    if (type(hwnd) is not int or hwnd <= 0 or type(dpi) is not int or dpi <= 0
            or type(pid) is not int or pid <= 0):
        raise BindingError("invalid target identity")
    if (not isinstance(rect, list) or len(rect) != 4
            or any(type(value) is not int for value in rect)):
        raise BindingError("invalid target rectangle")
    if rect[2] <= rect[0] or rect[3] <= rect[1]:
        raise BindingError("invalid target rectangle")
    if not isinstance(data["executable"], str) or not data["executable"]:
        raise BindingError("invalid target executable")
    if not isinstance(data["class_name"], str) or not data["class_name"]:
        raise BindingError("invalid target class")
    if any(type(data[flag]) is not bool for flag in ("visible", "minimized", "cloaked")):
        raise BindingError("invalid target flags")
    return window_targets.WindowTarget(
        hwnd=hwnd, executable=data["executable"], class_name=data["class_name"],
        rect=tuple(rect), dpi=dpi, pid=pid, visible=data["visible"],
        minimized=data["minimized"], cloaked=data["cloaked"])


def _document(source, bindings, account_confirmed):
    if not account_confirmed:
        raise BindingError("account confirmation is required")
    platform = source.get("platform")
    if platform not in ("qq", "wechat"):
        raise BindingError("window bindings support qq and wechat only")
    account = _clean(source.get("account"), 128, "account")
    allowed = {row["id"]: row["name"] for row in source.get("groups", [])}
    if len(bindings) > len(allowed) or len(bindings) > MAX_BINDINGS:
        raise BindingError("too many bindings")
    seen_rooms, seen_windows, rows = set(), set(), []
    for binding in bindings:
        if not isinstance(binding, WindowBinding) or not binding.confirmed_by_user:
            raise BindingError("binding must be explicitly confirmed")
        room_id = _clean(binding.room_id, 128, "room id")
        room_name = _clean(binding.room_name, 256, "room name")
        if room_id not in allowed or allowed[room_id] != room_name:
            raise BindingError("room is not in the local allowlist")
        if room_id in seen_rooms or binding.target.hwnd in seen_windows:
            raise BindingError("duplicate room or window")
        if not _same_path(binding.target.executable, source.get("executable", "")):
            raise BindingError("window executable does not match source")
        if binding.target.pid <= 0:
            raise BindingError("window process is unknown")
        seen_rooms.add(room_id)
        seen_windows.add(binding.target.hwnd)
        rows.append(dict(room_id=room_id, room_name=room_name,
                         target=_target_dict(binding.target), confirmed_by_user=True))
    if not rows:
        raise BindingError("at least one binding is required")
    return dict(version=BINDINGS_VERSION, platform=platform, account=account,
                account_confirmed=True,
                confirmed_at=datetime.now(timezone.utc).isoformat(), bindings=rows)


def save_bindings(source, bindings, *, account_confirmed=False, path=None):
    destination = path if path is not None else binding_path(source)
    if not isinstance(destination, Path):
        destination = Path(destination)
    if not destination.is_absolute():
        raise BindingError("binding path must be absolute")
    document = _document(source, list(bindings), account_confirmed)
    payload = json.dumps(document, ensure_ascii=False, indent=2)
    if len(payload.encode("utf-8")) > MAX_FILE_BYTES:
        raise BindingError("binding file too large")
    sealed = seal_text(payload, BINDING_ENTROPY)
    destination.parent.mkdir(parents=True, exist_ok=True)
    write_sealed(destination, sealed)
    return destination


def write_sealed(destination, sealed):
    fd, temporary = tempfile.mkstemp(prefix=destination.name + ".", suffix=".tmp",
                                     dir=str(destination.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(sealed)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, destination)
    finally:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass


def _read_document(path):
    if not path.is_file():
        raise BindingError("binding file is missing")
    if path.stat().st_size > MAX_FILE_BYTES * 2:
        raise BindingError("binding file too large")
    try:
        with path.open(encoding="utf-8-sig") as handle:
            raw = handle.read()
    except (OSError, UnicodeError):
        raise BindingError("binding file is not valid text") from None
    sealed = is_sealed_text(raw)
    try:
        if sealed:
            raw = unseal_text(raw, BINDING_ENTROPY)
        data = json.loads(raw)
    except BindingError:
        raise
    except (OSError, RuntimeError, ValueError, UnicodeError):
        raise BindingError("binding file is not valid JSON") from None
    if not isinstance(data, dict):
        raise BindingError("binding file has invalid structure")
    return data, sealed


def load_bindings(source, path=None):
    """Return room_id -> WindowBinding, or None when no binding file exists.

    Any existing but invalid binding file raises BindingError; callers must not
    silently fall back to foreground reading after an invalid explicit binding.
    """
    destination = path if path is not None else binding_path(source)
    if not isinstance(destination, Path):
        destination = Path(destination)
    if not destination.exists():
        return None
    data, was_sealed = _read_document(destination)
    expected = {"version", "platform", "account", "account_confirmed", "confirmed_at", "bindings"}
    if set(data) != expected or data.get("version") != BINDINGS_VERSION:
        raise BindingError("unsupported binding file")
    platform = source.get("platform")
    if platform not in ("qq", "wechat") or data.get("platform") != platform:
        raise BindingError("binding platform does not match")
    account = _clean(source.get("account"), 128, "account")
    if data.get("account") != account or data.get("account_confirmed") is not True:
        raise BindingError("binding account is not confirmed for this source")
    rows = data.get("bindings")
    if not isinstance(rows, list) or not rows or len(rows) > MAX_BINDINGS:
        raise BindingError("binding list is invalid")
    allowed = {row["id"]: row["name"] for row in source.get("groups", [])}
    result = {}
    seen_windows = set()
    for row in rows:
        if not isinstance(row, dict) or set(row) != {
                "room_id", "room_name", "target", "confirmed_by_user"}:
            raise BindingError("invalid binding entry")
        if row["confirmed_by_user"] is not True:
            raise BindingError("binding is not confirmed")
        room_id = _clean(row["room_id"], 128, "room id")
        room_name = _clean(row["room_name"], 256, "room name")
        if room_id not in allowed or allowed[room_id] != room_name:
            raise BindingError("binding room is not in the local allowlist")
        target = _target_from(row["target"])
        if not _same_path(target.executable, source.get("executable", "")):
            raise BindingError("binding executable does not match")
        if target.pid <= 0:
            raise BindingError("binding process is unknown")
        if room_id in result or target.hwnd in seen_windows:
            raise BindingError("duplicate binding room or window")
        result[room_id] = WindowBinding(room_id, room_name, target, True)
        seen_windows.add(target.hwnd)
    if len(result) != len(rows):
        raise BindingError("duplicate binding")
    if not was_sealed:
        payload = json.dumps(data, ensure_ascii=False, indent=2)
        try:
            write_sealed(destination, seal_text(payload, BINDING_ENTROPY))
        except OSError:
            raise BindingError("binding file could not be encrypted") from None
    return result


def target_is_current(source, target):
    """Check identity only; readability is checked separately by the reader."""
    if not isinstance(target, window_targets.WindowTarget):
        return False
    if not _same_path(target.executable, source.get("executable", "")):
        return False
    if target.pid <= 0:
        return False
    try:
        current = window_targets.window_target(target.hwnd)
    except OSError:
        return False
    return (current.hwnd == target.hwnd
            and current.pid == target.pid
            and current.class_name == target.class_name
            and current.rect == target.rect
            and current.dpi == target.dpi
            and _same_path(current.executable, source.get("executable", "")))
