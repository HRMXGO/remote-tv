"""Hub clock (4.8): monotonic milliseconds anchored to wall time at start, so `hub_ms` never
jumps when NTP sets the clock on a Pi without a battery clock."""
from __future__ import annotations

import time

_BASE = int(time.time() * 1000) - int(time.monotonic() * 1000)


def hub_ms() -> int:
    return _BASE + int(time.monotonic() * 1000)
