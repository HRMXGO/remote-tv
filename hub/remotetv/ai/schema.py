"""Closed tool set published to LLM providers (plan 8.3).

Every argument is required; "optional" arguments are required and nullable.
No additional properties. The JSON produced here is byte-stable (sorted,
deterministic) so provider-side prompt caches can hit (plan 6.10).
"""
from __future__ import annotations

import copy
import json
from typing import Any

# Keys the model may name in press_keys. Samsung WSS key names (plan 8.1).
NAV_KEYS = ("KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT")
SELECT_KEYS = ("KEY_ENTER",)
SAFE_KEYS = (
    "KEY_RETURN", "KEY_HOME", "KEY_EXIT", "KEY_INFO", "KEY_GUIDE", "KEY_MENU",
    "KEY_VOLUP", "KEY_VOLDOWN", "KEY_MUTE", "KEY_CHUP", "KEY_CHDOWN",
    "KEY_PLAY", "KEY_PAUSE", "KEY_STOP", "KEY_REWIND", "KEY_FF",
    "KEY_SOURCE", "KEY_TOOLS",
)
DIGIT_KEYS = tuple(f"KEY_{i}" for i in range(10))
ALLOWED_KEYS = NAV_KEYS + SELECT_KEYS + SAFE_KEYS + DIGIT_KEYS

# Matches the brain validator (core/validator.py).
MEDIA_ACTIONS = ("play", "pause", "play_pause", "stop", "rewind", "fast_forward")

_STR = {"type": "string"}
_NSTR = {"type": ["string", "null"]}


def _obj(props: dict[str, Any]) -> dict[str, Any]:
    return {
        "type": "object",
        "properties": props,
        "required": list(props.keys()),
        "additionalProperties": False,
    }


# name -> (description, JSON schema, risk class)
TOOLS: dict[str, tuple[str, dict[str, Any], str]] = {
    "power": (
        "Turn the TV on or off.",
        _obj({"state": {"type": "string", "enum": ["on", "off"]}}),
        "low",
    ),
    "set_volume": (
        "Set the TV volume to an absolute level 0-100.",
        _obj({"level": {"type": "integer", "minimum": 0, "maximum": 100}}),
        "low",
    ),
    "adjust_volume": (
        "Change the volume by a relative number of steps (positive = louder, negative = quieter).",
        _obj({"delta": {"type": "integer", "minimum": -50, "maximum": 50}}),
        "low",
    ),
    "mute": (
        "Mute (true), unmute (false) or toggle mute.",
        _obj({"on": {"anyOf": [{"type": "boolean"}, {"type": "string", "enum": ["toggle"]}]}}),
        "low",
    ),
    "switch_input": (
        "Switch the TV input source. Use a name from the inputs list.",
        _obj({"source": _STR}),
        "low",
    ),
    "launch_app": (
        "Open an app. `app` must be an app from the catalog (name or id). `content` is reserved: always null.",
        _obj({"app": _STR, "content": {"type": "null"}}),
        "low",
    ),
    "list_apps": ("List the installed apps.", _obj({}), "low"),
    "search_app": (
        "Open an app and search inside it for `query`.",
        _obj({"app": _STR, "query": _STR}),
        "medium",
    ),
    "type_text": (
        "Type text into the TV's focused text field; submit=true presses Enter afterwards.",
        _obj({"text": _STR, "submit": {"type": "boolean"}}),
        "medium",
    ),
    "press_keys": (
        "Press remote keys, only when the user asked for specific keys. "
        "`repeat` repeats the whole sequence (1-20, null = 1); `interval_ms` null = default.",
        _obj({
            "keys": {"type": "array", "items": {"type": "string", "enum": list(ALLOWED_KEYS)}},
            "repeat": {"type": ["integer", "null"], "minimum": 1, "maximum": 20},
            "interval_ms": {"type": ["integer", "null"], "minimum": 0, "maximum": 2000},
        }),
        "medium",
    ),
    "navigate_menu": (
        "Run a stored settings path by name (from the paths list only). `value` null if none.",
        _obj({"target": _STR, "value": _NSTR}),
        "path",
    ),
    "media_control": (
        "Playback control.",
        _obj({"action": {"type": "string", "enum": list(MEDIA_ACTIONS)}}),
        "low",
    ),
    "set_channel": (
        "Change channel: either a channel `number` or a `direction` (up/down); the other is null.",
        _obj({
            "number": {"type": ["integer", "null"], "minimum": 1, "maximum": 9999},
            "direction": {"type": ["string", "null"], "enum": ["up", "down", None]},
        }),
        "low",
    ),
    "run_macro": (
        "Run a stored macro by name (from the macros list only).",
        _obj({"name": _STR}),
        "path",
    ),
    "get_state": ("Report the TV's current state (for questions about it).", _obj({}), "low"),
    "ask_user": (
        "Ask the user a short question when the request is ambiguous, unknown, unsafe or out of scope. "
        "`options` may be empty.",
        _obj({"question": _STR, "options": {"type": "array", "items": _STR}}),
        "low",
    ),
}

TOOL_NAMES = tuple(TOOLS.keys())


def tool_schema(name: str) -> dict[str, Any]:
    return copy.deepcopy(TOOLS[name][1])


def anthropic_tools(*, strict: bool = True) -> list[dict[str, Any]]:
    out = []
    for name, (desc, schema, _risk) in TOOLS.items():
        t: dict[str, Any] = {"name": name, "description": desc, "input_schema": copy.deepcopy(schema)}
        if strict:
            t["strict"] = True
        out.append(t)
    return out


def openai_tools(*, strict: bool = False) -> list[dict[str, Any]]:
    out = []
    for name, (desc, schema, _risk) in TOOLS.items():
        fn: dict[str, Any] = {"name": name, "description": desc, "parameters": copy.deepcopy(schema)}
        if strict:
            fn["strict"] = True
        out.append({"type": "function", "function": fn})
    return out


def stable_json(obj: Any) -> str:
    """Deterministic JSON for cache-stable prompt prefixes."""
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
