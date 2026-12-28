"""Current-user Windows DPAPI helpers for local collector data.

Only the same Windows user can unprotect values. The collector calls these
helpers before writing message bodies/checkpoints and binding metadata to disk.
Legacy plaintext strings remain readable until the owning store migrates them.
"""
from __future__ import annotations

import base64
import ctypes
from ctypes import wintypes
import sys

MAGIC = "dpapi:v1:"
_UI_FORBIDDEN = 0x1


class _DataBlob(ctypes.Structure):
    _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]


def _blob(data):
    raw = bytes(data)
    size = max(1, len(raw))
    buffer = ctypes.create_string_buffer(raw, size)
    return _DataBlob(len(raw), ctypes.cast(buffer, ctypes.POINTER(ctypes.c_char))), buffer


def _libraries():
    if sys.platform != "win32":
        raise RuntimeError("Windows DPAPI is required")
    crypt32 = ctypes.WinDLL("crypt32", use_last_error=True)
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    crypt32.CryptProtectData.argtypes = [
        ctypes.POINTER(_DataBlob), wintypes.LPCWSTR, ctypes.POINTER(_DataBlob),
        ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(_DataBlob)]
    crypt32.CryptProtectData.restype = wintypes.BOOL
    crypt32.CryptUnprotectData.argtypes = [
        ctypes.POINTER(_DataBlob), ctypes.c_void_p, ctypes.POINTER(_DataBlob),
        ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(_DataBlob)]
    crypt32.CryptUnprotectData.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    kernel32.LocalFree.restype = ctypes.c_void_p
    return crypt32, kernel32


def _call(operation, value, entropy):
    data_blob, data_buffer = _blob(value)
    entropy_blob = entropy_buffer = None
    entropy_ptr = None
    if entropy:
        entropy_blob, entropy_buffer = _blob(entropy)
        entropy_ptr = ctypes.byref(entropy_blob)
    output = _DataBlob()
    crypt32, kernel32 = _libraries()
    function = getattr(crypt32, operation)
    if not function(
            ctypes.byref(data_blob), None, entropy_ptr, None, None,
            _UI_FORBIDDEN, ctypes.byref(output)):
        error = ctypes.get_last_error()
        raise OSError(f"Windows DPAPI failed ({error})")
    try:
        return ctypes.string_at(output.pbData, output.cbData)
    finally:
        kernel32.LocalFree(ctypes.cast(output.pbData, ctypes.c_void_p))
        data_buffer = entropy_buffer = None


def protect(data: bytes, entropy: bytes | None = None) -> bytes:
    return _call("CryptProtectData", bytes(data), entropy)


def unprotect(data: bytes, entropy: bytes | None = None) -> bytes:
    return _call("CryptUnprotectData", bytes(data), entropy)


def seal_text(value: str, entropy: bytes | None = None) -> str:
    return MAGIC + base64.b64encode(protect(value.encode("utf-8"), entropy)).decode("ascii")


def is_sealed_text(value) -> bool:
    return isinstance(value, str) and value.startswith(MAGIC)


def unseal_text(value: str, entropy: bytes | None = None) -> str:
    if not is_sealed_text(value):
        return value
    try:
        raw = base64.b64decode(value[len(MAGIC):].encode("ascii"), validate=True)
    except (ValueError, UnicodeEncodeError):
        raise ValueError("invalid sealed text") from None
    return unprotect(raw, entropy).decode("utf-8")
