"""Validator: schema, entity existence and capability checks on a whole plan (plan 6.1, 8.3).

Model output is untrusted. Every call is checked and normalized here; any error
invalidates the whole plan (the planner then makes one repair attempt).
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

from remotetv.interfaces import AppInfo, ToolCall

from . import schema
from .entities import DEFAULT_INPUTS, resolve_app, resolve_input

MAX_PLAN_STEPS = 8
MAX_TEXT = 200


@dataclass
class PathInfo:
    """A stored path, recipe or macro. kind: set | toggle | open | macro."""
    name: str
    risk: str = "medium"            # low | medium | high
    kind: str = "open"


@dataclass
class PlanContext:
    apps: list[AppInfo] = field(default_factory=list)
    inputs: tuple[str, ...] = DEFAULT_INPUTS
    paths: dict[str, PathInfo] = field(default_factory=dict)
    macros: dict[str, PathInfo] = field(default_factory=dict)
    app_aliases: dict[str, str] = field(default_factory=dict)


class ValidationError(ValueError):
    pass


def _is_int(v: Any) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def _check_keys(name: str, args: dict[str, Any]) -> None:
    props = schema.TOOLS[name][1]["properties"]
    extra = set(args) - set(props)
    if extra:
        raise ValidationError(f"{name}: unknown argument(s) {sorted(extra)}")
    missing = set(props) - set(args)
    if missing:
        raise ValidationError(f"{name}: missing argument(s) {sorted(missing)} (pass null if not used)")


def _nonempty_str(name: str, field_: str, v: Any, maxlen: int = MAX_TEXT) -> str:
    if not isinstance(v, str) or not v.strip():
        raise ValidationError(f"{name}: `{field_}` must be a non-empty string")
    if len(v) > maxlen:
        raise ValidationError(f"{name}: `{field_}` longer than {maxlen} characters")
    return v.strip()


def validate_call(call: ToolCall, ctx: PlanContext) -> ToolCall:
    """Return a normalized copy of `call` or raise ValidationError."""
    name = call.name
    if name not in schema.TOOLS:
        raise ValidationError(f"unknown tool `{name}`; use only the provided tools")
    args = dict(call.args or {})
    # Tolerate omitted nullable fields from lax local servers.
    for k, spec in schema.TOOLS[name][1]["properties"].items():
        t = spec.get("type")
        if k not in args and (t == "null" or (isinstance(t, list) and "null" in t)):
            args[k] = None
    _check_keys(name, args)

    if name == "power":
        if args["state"] not in ("on", "off"):
            raise ValidationError("power: `state` must be 'on' or 'off'")
    elif name == "set_volume":
        lv = args["level"]
        if not _is_int(lv) or not 0 <= lv <= 100:
            raise ValidationError("set_volume: `level` must be an integer 0-100")
    elif name == "adjust_volume":
        d = args["delta"]
        if not _is_int(d) or d == 0 or not -50 <= d <= 50:
            raise ValidationError("adjust_volume: `delta` must be a non-zero integer -50..50")
    elif name == "mute":
        if args["on"] not in (True, False, "toggle"):
            raise ValidationError("mute: `on` must be true, false or 'toggle'")
    elif name == "switch_input":
        src = resolve_input(str(args["source"]), ctx.inputs)
        if src is None:
            raise ValidationError(f"switch_input: unknown source {args['source']!r}; inputs are {list(ctx.inputs)}")
        args["source"] = src
    elif name in ("launch_app", "search_app"):
        app = resolve_app(str(args["app"]), ctx.apps, ctx.app_aliases)
        if app is None:
            raise ValidationError(
                f"{name}: app {args['app']!r} is not in the catalog; use ask_user to ask which app")
        args["app"] = app.app_id
        if name == "launch_app":
            args["content"] = None
        else:
            args["query"] = _nonempty_str(name, "query", args["query"], 100)
    elif name == "list_apps" or name == "get_state":
        pass
    elif name == "type_text":
        if not isinstance(args["text"], str) or not args["text"]:
            raise ValidationError("type_text: `text` must be a non-empty string")
        if len(args["text"]) > MAX_TEXT:
            raise ValidationError(f"type_text: `text` longer than {MAX_TEXT}")
        if not isinstance(args["submit"], bool):
            raise ValidationError("type_text: `submit` must be boolean")
    elif name == "press_keys":
        keys = args["keys"]
        if not isinstance(keys, list) or not keys or len(keys) > 20:
            raise ValidationError("press_keys: `keys` must be a list of 1-20 keys")
        for k in keys:
            if k not in schema.ALLOWED_KEYS:
                raise ValidationError(f"press_keys: key {k!r} not allowed")
        rep = args["repeat"]
        if rep is None:
            args["repeat"] = 1
        elif not _is_int(rep) or not 1 <= rep <= 20:
            raise ValidationError("press_keys: `repeat` must be 1-20 or null")
        iv = args["interval_ms"]
        if iv is not None and (not _is_int(iv) or not 0 <= iv <= 2000):
            raise ValidationError("press_keys: `interval_ms` must be 0-2000 or null")
        if len(keys) * args["repeat"] > 40:
            raise ValidationError("press_keys: more than 40 presses in total")
    elif name == "navigate_menu":
        tgt = args["target"]
        if tgt not in ctx.paths:
            raise ValidationError(
                f"navigate_menu: no stored path named {tgt!r}; use ask_user (the user can teach one)")
        if args["value"] is not None and not isinstance(args["value"], str):
            raise ValidationError("navigate_menu: `value` must be a string or null")
    elif name == "media_control":
        if args["action"] not in schema.MEDIA_ACTIONS:
            raise ValidationError(f"media_control: `action` must be one of {list(schema.MEDIA_ACTIONS)}")
    elif name == "set_channel":
        num, dirn = args["number"], args["direction"]
        if (num is None) == (dirn is None):
            raise ValidationError("set_channel: give exactly one of `number` or `direction`")
        if num is not None and (not _is_int(num) or not 1 <= num <= 9999):
            raise ValidationError("set_channel: `number` must be 1-9999")
        if dirn is not None and dirn not in ("up", "down"):
            raise ValidationError("set_channel: `direction` must be 'up' or 'down'")
    elif name == "run_macro":
        if args["name"] not in ctx.macros:
            raise ValidationError(f"run_macro: no stored macro named {args['name']!r}")
    elif name == "ask_user":
        args["question"] = _nonempty_str(name, "question", args["question"], 300)
        opts = args["options"]
        if not isinstance(opts, list) or len(opts) > 6 or not all(isinstance(o, str) and o for o in opts):
            raise ValidationError("ask_user: `options` must be a list of up to 6 strings")
    return ToolCall(name=name, args=args)


def validate_plan(calls: list[ToolCall], ctx: PlanContext) -> list[ToolCall]:
    if not calls:
        raise ValidationError("no tool call returned; every answer must be a tool call (ask_user for questions)")
    if len(calls) > MAX_PLAN_STEPS:
        raise ValidationError(f"plan has {len(calls)} steps; the maximum is {MAX_PLAN_STEPS}")
    out = [validate_call(c, ctx) for c in calls]
    if any(c.name == "ask_user" for c in out) and len(out) > 1:
        raise ValidationError("ask_user must be the only call in a plan")
    return out
