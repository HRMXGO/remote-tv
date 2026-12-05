"""Samsung32 IR timing generator (plan 5.7). Pinned by unit tests.

Carrier 38 kHz, ~1/3 duty. Header 4480 mark + 4480 space, 32 bits MSB first
(560 mark + 1680 space for 1, 560 + 560 for 0), closing 560 mark: 67 durations.
"""
from __future__ import annotations

import re

SAMSUNG_CARRIER_HZ = 38_000
SAMSUNG_DUTY_PCT = 33
HDR_MARK = 4480
HDR_SPACE = 4480
BIT_MARK = 560
ONE_SPACE = 1680
ZERO_SPACE = 560
FRAME_PERIOD_US = 108_000   # repeat frames are re-sent on this period [U for this TV]
MIN_GAP_US = 20_000


def samsung32_frame(code: int) -> list[int]:
    if not 0 <= code <= 0xFFFFFFFF:
        raise ValueError("samsung32 code must be 32-bit")
    us = [HDR_MARK, HDR_SPACE]
    for i in range(31, -1, -1):
        us.append(BIT_MARK)
        us.append(ONE_SPACE if (code >> i) & 1 else ZERO_SPACE)
    us.append(BIT_MARK)
    return us


def samsung32(code: int, repeat: int = 0) -> list[int]:
    """Frame plus `repeat` extra copies, separated so each starts FRAME_PERIOD_US apart."""
    frame = samsung32_frame(code)
    gap = max(MIN_GAP_US, FRAME_PERIOD_US - sum(frame))
    out = list(frame)
    for _ in range(repeat):
        out.append(gap)
        out.extend(frame)
    return out


def parse_code(code: str | int) -> int:
    if isinstance(code, int):
        return code
    s = code.strip().lower()
    return int(s, 16) if s.startswith("0x") else int(s, 16)


def to_irctl_file(us: list[int], carrier_hz: int | None = None) -> str:
    """Text for `ir-ctl --send=FILE`: one carrier/pulse/space line per value."""
    lines = []
    if carrier_hz:
        lines.append(f"carrier {carrier_hz}")
    for i, d in enumerate(us):
        lines.append(f"{'pulse' if i % 2 == 0 else 'space'} {d}")
    return "\n".join(lines) + "\n"


def parse_irctl_receive(text: str) -> list[int]:
    """Parse `ir-ctl --receive` output (`pulse N`/`space N` or mode2 `+N -N`).

    Returns alternating mark/space durations starting and ending with a mark;
    consecutive values of the same kind are merged.
    """
    seq: list[tuple[bool, int]] = []
    for tok_kind, tok_val in re.findall(r"(pulse|space|\+|-)\s*(\d+)", text):
        mark = tok_kind in ("pulse", "+")
        v = int(tok_val)
        if seq and seq[-1][0] == mark:
            seq[-1] = (mark, seq[-1][1] + v)
        elif seq or mark:
            seq.append((mark, v))
    while seq and not seq[-1][0]:
        seq.pop()
    return [v for _, v in seq]
