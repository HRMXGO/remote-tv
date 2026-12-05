"""Brain-side knowledge the executor deliberately lacks (plan 4.2): logical key ->
HID usage (Samsung's documented keyboard map, plan 5.6), US keyboard layout for
`hid_typing` (6.9), Samsung32 IR codes (5.7), CEC opcodes (5.4, 6.6).

Values marked [U] are unverified on the owner's TV and tested in the morning.
"""
from __future__ import annotations

from typing import Any

SHIFT = 0x02
GUI = 0x08

# logical key -> (iface, usage, mods). Keyboard map per Samsung [V R4]; the
# F9/F10 direction (down/up) and consumer-page keys are [U].
HID_KEYS: dict[str, tuple[str, int, int]] = {
    "up": ("kbd", 0x52, 0), "down": ("kbd", 0x51, 0),
    "left": ("kbd", 0x50, 0), "right": ("kbd", 0x4F, 0),
    "ok": ("kbd", 0x28, 0), "enter": ("kbd", 0x28, 0),
    "back": ("kbd", 0x29, 0), "esc": ("kbd", 0x29, 0),
    "backspace": ("kbd", 0x2A, 0), "delete": ("kbd", 0x2A, 0),
    "tab": ("kbd", 0x2B, 0), "space": ("kbd", 0x2C, 0),
    "settings": ("kbd", 0xE3, 0),            # Windows/GUI key -> settings
    "red": ("kbd", 0x3A, 0), "green": ("kbd", 0x3B, 0),        # F1..F4 colour keys
    "yellow": ("kbd", 0x3C, 0), "blue": ("kbd", 0x3D, 0),
    "home": ("kbd", 0x3E, 0),                # F5
    "source": ("kbd", 0x3F, 0),              # F6
    "channel_list": ("kbd", 0x40, 0),        # F7
    "mute": ("kbd", 0x41, 0),                # F8
    "volume_down": ("kbd", 0x42, 0),         # F9 [U direction]
    "volume_up": ("kbd", 0x43, 0),           # F10 [U direction]
    "channel_down": ("kbd", 0x44, 0),        # F11 [U direction]
    "channel_up": ("kbd", 0x45, 0),          # F12 [U direction]
    # Consumer page [U on Samsung]
    "play_pause": ("consumer", 0xCD, 0), "play": ("consumer", 0xB0, 0),
    "pause": ("consumer", 0xB1, 0), "stop": ("consumer", 0xB7, 0),
    "next": ("consumer", 0xB5, 0), "previous": ("consumer", 0xB6, 0),
    "fast_forward": ("consumer", 0xB3, 0), "rewind": ("consumer", 0xB4, 0),
}

# Samsung WebSocket key names -> logical key (so a router can fall back from samsung_ws).
SAMSUNG_TO_LOGICAL = {
    "KEY_UP": "up", "KEY_DOWN": "down", "KEY_LEFT": "left", "KEY_RIGHT": "right",
    "KEY_ENTER": "ok", "KEY_RETURN": "back", "KEY_HOME": "home", "KEY_SOURCE": "source",
    "KEY_MUTE": "mute", "KEY_VOLUP": "volume_up", "KEY_VOLDOWN": "volume_down",
    "KEY_CHUP": "channel_up", "KEY_CHDOWN": "channel_down", "KEY_CH_LIST": "channel_list",
    "KEY_MENU": "settings", "KEY_RED": "red", "KEY_GREEN": "green", "KEY_YELLOW": "yellow",
    "KEY_CYAN": "blue", "KEY_PLAY": "play", "KEY_PAUSE": "pause", "KEY_STOP": "stop",
    "KEY_FF": "fast_forward", "KEY_REWIND": "rewind", "KEY_PLAY_BACK": "play_pause",
}

# Samsung32 IR codes (community list [V R18 that the list has them; U for this TV]).
IR_CODES: dict[str, str] = {
    "power_on": "0xE0E09966", "power_off": "0xE0E019E6", "power": "0xE0E040BF",
    "source": "0xE0E0807F",
    "volume_up": "0xE0E0E01F", "volume_down": "0xE0E0D02F", "mute": "0xE0E0F00F",
    "up": "0xE0E006F9", "down": "0xE0E08679", "left": "0xE0E0A659", "right": "0xE0E046B9",
    "ok": "0xE0E016E9", "back": "0xE0E01AE5", "home": "0xE0E09E61",
    "channel_up": "0xE0E048B7", "channel_down": "0xE0E008F7",
    "play": "0xE0E0E21D", "pause": "0xE0E052AD", "stop": "0xE0E0629D",
    "fast_forward": "0xE0E012ED", "rewind": "0xE0E0A25D",
}

# CEC (plan 5.4, 6.6)
CEC_TV = 0
CEC_BROADCAST = 15
CEC_IMAGE_VIEW_ON = 0x04
CEC_STANDBY = 0x36
CEC_USER_CONTROL_PRESSED = 0x44
CEC_USER_CONTROL_RELEASED = 0x45
CEC_GIVE_POWER_STATUS = 0x8F
CEC_REPORT_POWER_STATUS = 0x90
CEC_GIVE_AUDIO_STATUS = 0x71
CEC_REPORT_AUDIO_STATUS = 0x7A
CEC_SET_STREAM_PATH = 0x86
CEC_POWER_STATUS = {0x00: "on", 0x01: "standby", 0x02: "on", 0x03: "standby"}  # transitions mapped to target

# US layout: char -> (mods, usage). Anything absent is rejected before sending (6.9).
US_LAYOUT: dict[str, tuple[int, int]] = {}
for _i, _c in enumerate("abcdefghijklmnopqrstuvwxyz"):
    US_LAYOUT[_c] = (0, 0x04 + _i)
    US_LAYOUT[_c.upper()] = (SHIFT, 0x04 + _i)
for _i, _c in enumerate("1234567890"):
    US_LAYOUT[_c] = (0, 0x1E + _i)
for _i, _c in enumerate("!@#$%^&*()"):
    US_LAYOUT[_c] = (SHIFT, 0x1E + _i)
for _c, _u, _s in [(" ", 0x2C, None), ("-", 0x2D, "_"), ("=", 0x2E, "+"), ("[", 0x2F, "{"),
                   ("]", 0x30, "}"), ("\\", 0x31, "|"), (";", 0x33, ":"), ("'", 0x34, '"'),
                   ("`", 0x35, "~"), (",", 0x36, "<"), (".", 0x37, ">"), ("/", 0x38, "?"),
                   ("\n", 0x28, None)]:
    US_LAYOUT[_c] = (0, _u)
    if _s:
        US_LAYOUT[_s] = (SHIFT, _u)
BACKSPACE = (0, 0x2A)


def hid_key(name: str) -> dict[str, Any] | None:
    """Args for `hid.key` tap for a logical or Samsung key name, or None if unmapped."""
    logical = SAMSUNG_TO_LOGICAL.get(name, name)
    m = HID_KEYS.get(logical)
    if not m:
        return None
    iface, usage, mods = m
    return {"iface": iface, "usage": usage, "mods": mods, "action": "tap"}


def ir_code(name: str) -> str | None:
    return IR_CODES.get(SAMSUNG_TO_LOGICAL.get(name, name))


def unsupported_chars(text: str) -> set[str]:
    return {c for c in text if c not in US_LAYOUT}


def text_keys(text: str) -> list[list[int]]:
    """[[mods, usage], ...] for `hid.seq`. Raises ValueError on unsupported characters."""
    bad = unsupported_chars(text)
    if bad:
        raise ValueError(f"characters not on the TV keyboard layout: {''.join(sorted(bad))!r}")
    return [list(US_LAYOUT[c]) for c in text]


def typing_edit(typed: str, new: str) -> tuple[int, str]:
    """Plan 6.9 hid_typing rule: keep the longest common prefix, Backspace the rest
    of what was typed, type the remainder. Returns (backspaces, to_type)."""
    p = 0
    for a, b in zip(typed, new):
        if a != b:
            break
        p += 1
    return len(typed) - p, new[p:]


def typing_batches(typed: str, new: str, *, batch: int = 64) -> list[list[list[int]]]:
    """`hid.seq` key batches (at most `batch` keys each) that turn `typed` into `new`."""
    back, rest = typing_edit(typed, new)
    keys = [list(BACKSPACE)] * back + text_keys(rest)
    return [keys[i:i + batch] for i in range(0, len(keys), batch)]
