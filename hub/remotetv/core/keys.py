"""Logical key table (plan 8.5 profile `keys`). Samsung key names are the community's [U];
HID usages are USB HID Usage Tables; IR codes are community Samsung32 codes [U]."""
from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class KeyDef:
    samsung: str | None
    hid: tuple[str, int] | None = None   # (iface, usage)  iface: "kbd" | "consumer"
    ir: str | None = None                # samsung32 code


KEYS: dict[str, KeyDef] = {
    "power":        KeyDef("KEY_POWER", None, "0xE0E040BF"),
    "volume_up":    KeyDef("KEY_VOLUP", ("kbd", 67), "0xE0E0E01F"),     # F10 [U on Samsung]
    "volume_down":  KeyDef("KEY_VOLDOWN", ("kbd", 66), "0xE0E0D02F"),   # F9
    "mute":         KeyDef("KEY_MUTE", ("consumer", 0xE2), "0xE0E0F00F"),
    "home":         KeyDef("KEY_HOME", None, "0xE0E09E61"),
    "back":         KeyDef("KEY_RETURN", ("kbd", 41), "0xE0E01AE5"),    # Esc
    "exit":         KeyDef("KEY_EXIT", None, "0xE0E0B44B"),
    "ok":           KeyDef("KEY_ENTER", ("kbd", 40), "0xE0E016E9"),
    "up":           KeyDef("KEY_UP", ("kbd", 82), "0xE0E006F9"),
    "down":         KeyDef("KEY_DOWN", ("kbd", 81), "0xE0E08679"),
    "left":         KeyDef("KEY_LEFT", ("kbd", 80), "0xE0E0A659"),
    "right":        KeyDef("KEY_RIGHT", ("kbd", 79), "0xE0E046B9"),
    "menu":         KeyDef("KEY_MENU", None, "0xE0E058A7"),
    "settings":     KeyDef("KEY_MENU", None, "0xE0E058A7"),
    "tools":        KeyDef("KEY_TOOLS", None, "0xE0E0D22D"),
    "source":       KeyDef("KEY_SOURCE", ("kbd", 63), "0xE0E0807F"),    # F6 [V R4]
    "info":         KeyDef("KEY_INFO", None, "0xE0E0F807"),
    "guide":        KeyDef("KEY_GUIDE", None, "0xE0E0F20D"),
    "play":         KeyDef("KEY_PLAY", ("consumer", 0xB0), "0xE0E0E21D"),
    "pause":        KeyDef("KEY_PAUSE", ("consumer", 0xB1), "0xE0E052AD"),
    "play_pause":   KeyDef(None, ("consumer", 0xCD), None),             # resolved to play/pause by the router
    "stop":         KeyDef("KEY_STOP", ("consumer", 0xB7), "0xE0E0629D"),
    "rewind":       KeyDef("KEY_REWIND", ("consumer", 0xB4), "0xE0E0A25D"),
    "fast_forward": KeyDef("KEY_FF", ("consumer", 0xB3), "0xE0E012ED"),
    "channel_up":   KeyDef("KEY_CHUP", None, "0xE0E048B7"),
    "channel_down": KeyDef("KEY_CHDOWN", None, "0xE0E008F7"),
    "hdmi":         KeyDef("KEY_HDMI", None, None),
    "hdmi1":        KeyDef("KEY_HDMI1", None, None),
    "hdmi2":        KeyDef("KEY_HDMI2", None, None),
    "hdmi3":        KeyDef("KEY_HDMI3", None, None),
    "hdmi4":        KeyDef("KEY_HDMI4", None, None),
    "backspace":    KeyDef(None, ("kbd", 42), None),
    "tv":           KeyDef("KEY_TV", None, None),
}
_DIGIT_HID = {str(d): 30 + (d - 1) if d else 39 for d in range(10)}
_DIGIT_IR = ["0xE0E08877", "0xE0E020DF", "0xE0E0A05F", "0xE0E0609F", "0xE0E010EF",
             "0xE0E0906F", "0xE0E050AF", "0xE0E030CF", "0xE0E0B04F", "0xE0E0708F"]
for _d in range(10):
    KEYS[str(_d)] = KeyDef(f"KEY_{_d}", ("kbd", _DIGIT_HID[str(_d)]), _DIGIT_IR[_d])

# Keys that change what the TV UI shows / that "leave a screen" (used by risk rule 6.11.2).
CONFIRM_KEYS = {"ok"}
OPPOSITE = {"up": "down", "down": "up", "left": "right", "right": "left",
            "volume_up": "volume_down", "volume_down": "volume_up"}

ALIASES = {
    "enter": "ok", "select": "ok", "return": "back", "vol_up": "volume_up", "vol_down": "volume_down",
    "volumeup": "volume_up", "volumedown": "volume_down", "ff": "fast_forward", "chup": "channel_up",
    "chdown": "channel_down", "playpause": "play_pause",
}


def normalize_key(name: str) -> str | None:
    """Accept logical names, aliases or raw Samsung KEY_* names."""
    if not isinstance(name, str):
        return None
    k = name.strip().lower().replace("-", "_").replace(" ", "_")
    k = ALIASES.get(k, k)
    if k in KEYS:
        return k
    if name.upper().startswith("KEY_"):
        up = name.upper()
        for logical, d in KEYS.items():
            if d.samsung == up:
                return logical
    return None
