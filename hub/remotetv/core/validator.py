"""Validator (plan 6.1, 6.3, 6.7, 6.11): checks a WHOLE plan before any step runs."""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any

from ..interfaces import ToolCall
from .keys import normalize_key
from .router import TOOLS, Catalog

MAX_STEPS = 10
STORE_APPS = {"samsung apps", "apps", "store", "galaxy store", "smart hub"}


@dataclass
class Verdict:
    ok: bool
    errors: list[str] = field(default_factory=list)
    confirm: list[str] = field(default_factory=list)      # reasons that need a phone confirmation
    calls: list[ToolCall] = field(default_factory=list)   # normalized calls


def _user_asked_for_ok(text: str) -> bool:
    return bool(re.search(r"\b(ok|okay|enter|select|confirm|press ok|click)\b", text.lower()))


MAX_CONTENT = 512


def content_errors(i: int, a: dict[str, Any], origin: str) -> list[str]:
    """launch_app.content (deep-link launch data, sent as the WebSocket metaTag) is opt-in: only a
    direct call from a phone or the API may set it. Tier 1 and the AI never do; theirs is dropped."""
    c = a.get("content")
    if c is None:
        return []
    if origin in ("tier1", "tier2"):
        a["content"] = None
        return []
    if not isinstance(c, str) or not c or len(c) > MAX_CONTENT or any(ord(ch) < 32 for ch in c):
        return [f"step {i}: launch_app.content must be a non-empty line of at most {MAX_CONTENT} characters"]
    return []

def validate(calls: list[ToolCall], *, origin: str, text: str, catalog: Catalog, current_volume: int | None,
             power: str | None, inputs_known: set[str] | None = None) -> Verdict:
    v = Verdict(ok=True)
    if not calls:
        return Verdict(False, ["empty plan"])
    if len(calls) > MAX_STEPS:
        return Verdict(False, [f"plan has {len(calls)} steps (max {MAX_STEPS})"])
    vol = current_volume
    for i, c in enumerate(calls, 1):
        if not isinstance(c, ToolCall) or c.name not in TOOLS:
            v.errors.append(f"step {i}: unknown tool {getattr(c, 'name', c)!r}")
            continue
        a = dict(c.args or {})
        n = c.name
        if n == "power":
            if a.get("state") not in ("on", "off"):
                v.errors.append(f"step {i}: power.state must be on/off")
        elif n == "set_volume":
            lvl = a.get("level")
            if not isinstance(lvl, (int, float)) or isinstance(lvl, bool) or not 0 <= lvl <= 100:
                v.errors.append(f"step {i}: set_volume.level must be 0-100")
            else:
                a["level"] = int(lvl)
                # Loudness guard (6.7): spoken/typed only.
                if origin in ("tier1", "tier2") and (lvl > 60 or (vol is not None and lvl - vol > 30)):
                    v.confirm.append(f"Set volume to {int(lvl)}" + (f" (now {vol})" if vol is not None else "") + "?")
                vol = int(lvl)
        elif n == "adjust_volume":
            d = a.get("delta")
            if not isinstance(d, (int, float)) or isinstance(d, bool) or d == 0 or abs(d) > 50:
                v.errors.append(f"step {i}: adjust_volume.delta must be a nonzero integer within ±50")
            else:
                a["delta"] = int(d)
                if origin in ("tier1", "tier2") and (d > 30 or (vol is not None and vol + d > 60 and d > 0)):
                    v.confirm.append(f"Raise volume by {int(d)}" + (f" (now {vol})" if vol is not None else "") + "?")
                if vol is not None:
                    vol = max(0, min(100, vol + int(d)))
        elif n == "mute":
            if a.get("on") not in (True, False, "toggle"):
                v.errors.append(f"step {i}: mute.on must be true/false/toggle")
        elif n == "switch_input":
            if not isinstance(a.get("source"), str) or not a["source"].strip():
                v.errors.append(f"step {i}: switch_input.source required")
        elif n in ("launch_app", "search_app"):
            app = a.get("app")
            app_id = catalog.resolve(app) if isinstance(app, str) else None
            if not app_id:
                v.errors.append(f"step {i}: unknown app {app!r}")
            else:
                a["app"] = app_id
                if origin == "tier2" and catalog.name(app_id).lower() in STORE_APPS:
                    v.confirm.append(f"Open {catalog.name(app_id)} (a store)?")
            if n == "search_app" and not isinstance(a.get("query"), str):
                v.errors.append(f"step {i}: search_app.query required")
            if n == "launch_app":
                v.errors.extend(content_errors(i, a, origin))
        elif n == "type_text":
            if not isinstance(a.get("text"), str) or not a["text"]:
                v.errors.append(f"step {i}: type_text.text required")
            a["submit"] = bool(a.get("submit"))
        elif n == "press_keys":
            keys = a.get("keys")
            if not isinstance(keys, list) or not keys or len(keys) > 20:
                v.errors.append(f"step {i}: press_keys.keys must be 1-20 keys")
                continue
            norm = [normalize_key(k) for k in keys]
            if any(k is None for k in norm):
                v.errors.append(f"step {i}: unknown key in {keys}")
                continue
            if "power" in norm:
                v.errors.append(f"step {i}: use the power tool, not the power key")
            rep = a.get("repeat") or 1
            if not isinstance(rep, int) or not 1 <= rep <= 20:
                v.errors.append(f"step {i}: repeat must be 1-20")
            a["keys"], a["repeat"] = norm, rep
            if origin == "tier2":
                # 6.11 rule 2: the model may not press OK unless the user's words asked for it.
                if "ok" in norm and not _user_asked_for_ok(text):
                    v.confirm.append("The plan presses OK, which may confirm something on screen. Go ahead?")
                # 6.11 rule 3: unknown state => model key sequences need confirmation.
                elif power is None and len(norm) * rep > 1:
                    v.confirm.append("I can't see the TV's state. Send these keys anyway?")
        elif n == "media_control":
            if a.get("action") not in ("play", "pause", "play_pause", "toggle", "stop", "rewind", "fast_forward", "ff"):
                v.errors.append(f"step {i}: unknown media action {a.get('action')!r}")
        elif n == "set_channel":
            num, d = a.get("number"), a.get("direction")
            if (num is None) == (d is None):
                v.errors.append(f"step {i}: set_channel needs exactly one of number/direction")
            elif num is not None and (not isinstance(num, int) or not 0 <= num <= 9999):
                v.errors.append(f"step {i}: bad channel number")
            elif d is not None and d not in ("up", "down"):
                v.errors.append(f"step {i}: direction must be up/down")
        elif n == "ask_user":
            if not isinstance(a.get("question"), str):
                v.errors.append(f"step {i}: ask_user.question required")
            if len(calls) > 1:
                v.errors.append("ask_user must be the only step")
        v.calls.append(ToolCall(n, a))
    v.ok = not v.errors
    return v
