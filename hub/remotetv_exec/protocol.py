"""Executor wire protocol (plan 8.4): framing, error codes, delivery classes.

Frame = 4-byte big-endian length + UTF-8 JSON, at most 16 KiB.
Stdlib only: this module is duplicated (same constants) by the brain-side
client in remotetv.execclient so neither package imports the other.
"""
from __future__ import annotations

import asyncio
import json
import struct
import time
from typing import Any

PROTO_VERSION = 1
SUPPORTED_PROTOS = (1,)
MAX_FRAME = 16 * 1024

# Error codes (plan 8.4)
E_PROTO = "E_PROTO"
E_BAD_ARG = "E_BAD_ARG"
E_EXPIRED = "E_EXPIRED"
E_SEQ = "E_SEQ"
E_BUSY = "E_BUSY"
E_RATE = "E_RATE"
E_UNSUPPORTED = "E_UNSUPPORTED"
E_USB_DOWN = "E_USB_DOWN"
E_USB_TIMEOUT = "E_USB_TIMEOUT"
E_CEC_NACK = "E_CEC_NACK"
E_CEC_BUSY = "E_CEC_BUSY"
E_CEC_UNCONFIGURED = "E_CEC_UNCONFIGURED"
E_IR = "E_IR"
E_PRIV = "E_PRIV"
E_INTERNAL = "E_INTERNAL"

# Delivery provably did not happen: another channel may be tried even for
# relative actions (plan 4.6). Everything else is ambiguous.
NOT_DELIVERED = frozenset({
    E_PROTO, E_BAD_ARG, E_EXPIRED, E_SEQ, E_BUSY, E_RATE, E_UNSUPPORTED,
    E_USB_DOWN, E_CEC_UNCONFIGURED, E_PRIV,
})


class ExecError(Exception):
    """Raised by backends/handlers; becomes an error reply."""

    def __init__(self, code: str, msg: str = "") -> None:
        super().__init__(f"{code}: {msg}")
        self.code = code
        self.msg = msg


class FrameError(Exception):
    pass


def now_us() -> int:
    return time.monotonic_ns() // 1000


def encode_frame(obj: dict[str, Any]) -> bytes:
    body = json.dumps(obj, separators=(",", ":")).encode("utf-8")
    if len(body) > MAX_FRAME:
        raise FrameError(f"frame too large ({len(body)} bytes)")
    return struct.pack(">I", len(body)) + body


async def read_frame(reader: asyncio.StreamReader) -> dict[str, Any] | None:
    """Return the next frame, or None on clean EOF. Raises FrameError on garbage."""
    try:
        hdr = await reader.readexactly(4)
    except asyncio.IncompleteReadError as e:
        if not e.partial:
            return None
        raise FrameError("truncated header") from e
    (n,) = struct.unpack(">I", hdr)
    if n == 0 or n > MAX_FRAME:
        raise FrameError(f"bad frame length {n}")
    try:
        body = await reader.readexactly(n)
    except asyncio.IncompleteReadError as e:
        raise FrameError("truncated body") from e
    try:
        obj = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as e:
        raise FrameError(f"bad json: {e}") from e
    if not isinstance(obj, dict):
        raise FrameError("frame is not an object")
    return obj
