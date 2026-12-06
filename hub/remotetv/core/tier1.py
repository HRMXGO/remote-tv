"""Tier 1 deterministic matcher (plan 6.3). Pure function: text + context -> match or None.

It never guesses: conjunctions, negations and unmatched trailing words decline (return None),
so the request falls through to Tier 2.
"""
from __future__ import annotations

import difflib
import re
from dataclasses import dataclass, field
from typing import Any

from ..interfaces import ToolCall

_NUM_WORDS = {
    "zero": 0, "oh": 0, "one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6, "seven": 7,
    "eight": 8, "nine": 9, "ten": 10, "eleven": 11, "twelve": 12, "thirteen": 13, "fourteen": 14,
    "fifteen": 15, "sixteen": 16, "seventeen": 17, "eighteen": 18, "nineteen": 19, "twenty": 20,
    "thirty": 30, "forty": 40, "fifty": 50, "sixty": 60, "seventy": 70, "eighty": 80, "ninety": 90,
    "hundred": 100, "a": 1, "an": 1, "once": 1, "twice": 2,
}
_TENS = {"twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"}
_FILLER_PREFIX = re.compile(r"^(?:(?:hey|ok|okay)\s+(?:tv|remote)\s+)?(?:please\s+|can you\s+|could you\s+|would you\s+)*")
_FILLER_SUFFIX = re.compile(r"(?:\s+please|\s+for me|\s+now|\s+thanks|\s+thank you)+$")
_CONJ = re.compile(r"\b(and|then|but|also|after|before|unless|except|while|if)\b")
_NEG = re.compile(r"\b(not|don't|dont|never|no|stop doing|without)\b")


@dataclass
class Tier1Context:
    apps: dict[str, str] = field(default_factory=dict)     # lowercase name/alias -> app_id
    app_names: dict[str, str] = field(default_factory=dict)  # app_id -> display name
    inputs: dict[str, str] = field(default_factory=dict)   # lowercase label/alias/port -> port ("HDMI1")


@dataclass
class Match:
    kind: str                       # "tools" | "again" | "undo" | "state_question"
    calls: list[ToolCall]
    understood: str
    early_safe: bool = False
    data: dict[str, Any] = field(default_factory=dict)


def _words_to_numbers(text: str) -> str:
    toks = text.split()
    out: list[str] = []
    i = 0
    while i < len(toks):
        t = toks[i]
        if t in _NUM_WORDS and not (t in ("a", "an", "oh") and (i + 1 >= len(toks) or toks[i + 1] not in ("hundred",))):
            val = _NUM_WORDS[t]
            j = i + 1
            if t in _TENS and j < len(toks) and toks[j] in _NUM_WORDS and _NUM_WORDS[toks[j]] < 10 and toks[j] not in ("a", "an", "oh"):
                val += _NUM_WORDS[toks[j]]
                j += 1
            if j < len(toks) and toks[j] == "hundred":
                val = (val or 1) * 100
                j += 1
            out.append(str(val))
            i = j
        else:
            out.append(t)
            i += 1
    return " ".join(out)


def normalize(text: str) -> str:
    t = text.lower().strip()
    t = t.replace("’", "'").replace("%", " percent")
    t = re.sub(r"\b(twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)-(one|two|three|four|five|six|seven|eight|nine)\b", r"\1 \2", t)
    t = re.sub(r"[^\w\s'+\-]", " ", t)
    t = re.sub(r"\s+", " ", t).strip()
    t = _FILLER_PREFIX.sub("", t)
    t = _FILLER_SUFFIX.sub("", t)
    t = _words_to_numbers(t)
    t = re.sub(r"\bthe\b\s*", "", t).strip()
    t = re.sub(r"\s+", " ", t)
    return t


def resolve_name(name: str, table: dict[str, str], cutoff: float = 0.82) -> str | None:
    """Entity resolver: exact, then space-insensitive, then a strict fuzzy match."""
    n = name.strip().lower()
    if not n:
        return None
    if n in table:
        return table[n]
    squash = {k.replace(" ", "").replace("+", "plus"): v for k, v in table.items()}
    ns = n.replace(" ", "").replace("+", "plus")
    if ns in squash:
        return squash[ns]
    m = difflib.get_close_matches(ns, list(squash), n=1, cutoff=cutoff)
    return squash[m[0]] if m else None


def _count(s: str | None, default: int = 1) -> int:
    if not s:
        return default
    m = re.search(r"\d+", s)
    return int(m.group()) if m else default


_DIRS = {"up": "up", "down": "down", "left": "left", "right": "right"}
_SIMPLE_KEYS = {
    "home": "home", "go home": "home", "home screen": "home", "back": "back", "go back": "back",
    "exit": "exit", "ok": "ok", "okay": "ok", "select": "ok", "enter": "ok", "press ok": "ok",
    "press enter": "ok", "menu": "menu", "settings": "settings", "open settings": "settings",
    "source": "source", "sources": "source", "input": "source", "info": "info", "guide": "guide",
    "press home": "home", "press back": "back",
}
_MEDIA = {
    "play": "play", "resume": "play", "unpause": "play", "pause": "pause", "stop": "stop",
    "rewind": "rewind", "fast forward": "fast_forward", "forward": "fast_forward",
    "skip": "fast_forward", "play pause": "play_pause", "pause it": "pause", "play it": "play",
    "continue": "play", "pause video": "pause", "pause movie": "pause", "pause show": "pause",
}


# Closing an app: the hub has no proven close for this TV (REST DELETE and KEY_EXIT are untested),
# so it goes Home, which leaves the app on every Samsung set. Bare "exit" stays the Exit key.
_CLOSE_BARE = {"close", "quit", "close it", "quit it", "close this", "close app", "quit app", "exit app",
               "close the app", "quit the app", "exit the app", "close this app", "close current app",
               "close the current app"}
_CLOSE = re.compile(r"(?:close|quit|exit|leave|get out of)(?: the)? (.+?)(?: app)?")
_CLOSE_UNDERSTOOD = "Close {} (back to Home)"


def _home(understood: str) -> Match:
    return Match("tools", [ToolCall("press_keys", {"keys": ["home"], "repeat": 1, "interval_ms": None})], understood)


# The TV's own tuner (router source "TV", sent as KEY_TV). Configured input names win over these;
# a bare "tv" stays ambiguous (power? input?) and is left to Tier 2.
_TUNER = {"tv", "live tv", "tv tuner", "tuner", "antenna", "regular tv", "normal tv", "broadcast tv",
          "over the air"}


def _is_tuner(target: str) -> bool:
    return target.strip().removeprefix("the ").strip() in _TUNER


def _tuner_match() -> Match:
    return Match("tools", [ToolCall("switch_input", {"source": "TV"})], "Switch to live TV")


def match(raw: str, ctx: Tier1Context) -> Match | None:
    t = normalize(raw)
    if not t:
        return None
    if t in ("again", "do that again", "repeat", "one more", "once more", "more"):
        return Match("again", [], "Repeat the last action")
    if t in ("undo", "undo that", "never mind", "nevermind", "cancel that", "revert"):
        return Match("undo", [], "Undo the last action")

    # Typing passes text through verbatim (after the verb), so check it before conjunctions.
    m = re.match(r"^(?:type|write|enter text|input text)\s+(.+)$", raw.strip(), re.I)
    if m:
        text = m.group(1).strip().strip('"').strip("'")
        if text:
            return Match("tools", [ToolCall("type_text", {"text": text, "submit": False})], f'Type "{text}"')

    # search {app} for {query} / search for {query} on {app}
    m = re.match(r"^(?:search|find|look up)\s+(?:on\s+)?(.+?)\s+for\s+(.+)$", t)
    if m:
        app_id = resolve_name(m.group(1), ctx.apps)
        if app_id:
            q = m.group(2).strip()
            return Match("tools", [ToolCall("search_app", {"app": app_id, "query": q})],
                         f'Search {ctx.app_names.get(app_id, m.group(1))} for "{q}"')
    m = re.match(r"^(?:search for|search|find|look up|look for)\s+(.+?)\s+(?:on|in)\s+(.+)$", t)
    if m:
        app_id = resolve_name(m.group(2), ctx.apps)
        if app_id:
            q = m.group(1).strip()
            return Match("tools", [ToolCall("search_app", {"app": app_id, "query": q})],
                         f'Search {ctx.app_names.get(app_id, m.group(2))} for "{q}"')

    if _CONJ.search(t):
        return None
    if _NEG.search(t) and t not in ("unmute", "no sound", "mute off"):
        return None

    # --- power --------------------------------------------------------------
    if re.fullmatch(r"(?:turn|switch|power) (?:on )?(?:tv|television|it)(?: on)?|(?:tv|television) on|power on|turn on|switch on|wake (?:up )?(?:tv|television)?|wake up", t) and not t.endswith("off"):
        if "off" not in t:
            return Match("tools", [ToolCall("power", {"state": "on"})], "Turn the TV on")
    if re.fullmatch(r"(?:turn|switch|power) (?:off )?(?:tv|television|it)(?: off)?|(?:tv|television) off|power off|turn off|switch off|shut (?:down|off)(?: tv| television)?|go to sleep|sleep", t):
        if "on" not in t.split():
            return Match("tools", [ToolCall("power", {"state": "off"})], "Turn the TV off")

    # --- mute ---------------------------------------------------------------
    if t in ("mute", "mute tv", "mute it", "mute sound", "mute audio", "silence", "quiet", "no sound", "sound off", "mute on"):
        return Match("tools", [ToolCall("mute", {"on": True})], "Mute", early_safe=True)
    if t in ("unmute", "unmute tv", "unmute it", "sound on", "mute off", "turn sound on", "turn sound back on"):
        return Match("tools", [ToolCall("mute", {"on": False})], "Unmute", early_safe=True)
    if t in ("toggle mute",):
        return Match("tools", [ToolCall("mute", {"on": "toggle"})], "Toggle mute")

    # --- volume -------------------------------------------------------------
    m = re.fullmatch(r"(?:set )?(?:volume|vol)(?: level)?(?: to| at)? (\d+)(?: percent)?|(?:set )?(?:volume|vol) (?:to|at) (\d+)(?: percent)?", t)
    if m:
        lvl = int(m.group(1) or m.group(2))
        if 0 <= lvl <= 100:
            return Match("tools", [ToolCall("set_volume", {"level": lvl})], f"Set volume to {lvl}")
        return None
    m = re.fullmatch(r"(?:turn (?:it |volume |sound )?(up|down)|(?:volume|vol|sound) (up|down)|(louder|quieter|softer)|turn (?:it )?(up|down) (?:volume|sound)|(?:make it )?(louder|quieter|softer))(?: (?:by )?(\d+)(?: steps?| notches?| points?| times?| percent)?)?(?: (?:a )?(?:bit|little|little bit))?", t)
    if m:
        word = next(g for g in m.groups()[:5] if g)
        up = word in ("up", "louder")
        n = _count(m.group(6), 1)
        if n < 1 or n > 50:
            return None
        delta = n if up else -n
        return Match("tools", [ToolCall("adjust_volume", {"delta": delta})],
                     f"Volume {'up' if up else 'down'}{'' if n == 1 else f' by {n}'}", early_safe=(n == 1))

    # --- channel ------------------------------------------------------------
    m = re.fullmatch(r"(?:change |switch |go |turn )?(?:to )?channel (\d+)|(?:tune to|watch) channel (\d+)", t)
    if m:
        num = m.group(1) or m.group(2)
        return Match("tools", [ToolCall("set_channel", {"number": int(num), "direction": None})], f"Channel {num}")
    m = re.fullmatch(r"channel (up|down)|(next|previous) channel", t)
    if m:
        d = "up" if (m.group(1) == "up" or m.group(2) == "next") else "down"
        return Match("tools", [ToolCall("set_channel", {"number": None, "direction": d})], f"Channel {d}")

    # --- simple keys and directions ------------------------------------------
    if t in _SIMPLE_KEYS:
        k = _SIMPLE_KEYS[t]
        return Match("tools", [ToolCall("press_keys", {"keys": [k], "repeat": 1, "interval_ms": None})], f"Press {k}")
    m = re.fullmatch(r"(?:go |move |press |scroll )?(up|down|left|right)(?: (\d+)(?: times?)?| (\d+) times?)?", t)
    if m:
        n = _count(m.group(2) or m.group(3), 1)
        if 1 <= n <= 20:
            k = _DIRS[m.group(1)]
            return Match("tools", [ToolCall("press_keys", {"keys": [k], "repeat": n, "interval_ms": None})],
                         f"{k.capitalize()}{'' if n == 1 else f' ×{n}'}")

    # --- media ----------------------------------------------------------------
    if t in _MEDIA:
        a = _MEDIA[t]
        return Match("tools", [ToolCall("media_control", {"action": a})], a.replace("_", " ").capitalize(),
                     early_safe=a in ("play", "pause"))

    # --- state questions ------------------------------------------------------
    if re.fullmatch(r"what(?:'s| is) (?:playing|on|on tv|on screen)|what am i watching|what(?:'s| is) (?:volume|current volume)|is (?:tv|it) on|how loud is it|status", t):
        return Match("state_question", [ToolCall("get_state", {})], "Report what the hub knows")

    # --- inputs ---------------------------------------------------------------
    m = re.fullmatch(r"(?:switch|change|go|turn|set)(?: back)?(?: input| source)? to (.+)|(?:input|source) (.+)|(hdmi ?\d)", t)
    if m:
        target = (m.group(1) or m.group(2) or m.group(3)).strip()
        target = re.sub(r"^(?:input|source)\s+", "", target)
        port = resolve_name(target, ctx.inputs)
        if port:
            return Match("tools", [ToolCall("switch_input", {"source": port})], f"Switch to {target}")
        if _is_tuner(target):
            return _tuner_match()
        hm = re.fullmatch(r"hdmi ?(\d)", target)
        if hm:
            p = f"HDMI{hm.group(1)}"
            return Match("tools", [ToolCall("switch_input", {"source": p})], f"Switch to {p}")
        app_id = resolve_name(target, ctx.apps)
        if app_id:
            return Match("tools", [ToolCall("launch_app", {"app": app_id, "content": None})],
                         f"Open {ctx.app_names.get(app_id, target)}")
        return None

    # --- apps -------------------------------------------------------------------
    if t in _CLOSE_BARE:
        return _home(_CLOSE_UNDERSTOOD.format("the app"))
    m = _CLOSE.fullmatch(t)
    if m:
        app_id = resolve_name(m.group(1), ctx.apps)
        return _home(_CLOSE_UNDERSTOOD.format(ctx.app_names.get(app_id, m.group(1)))) if app_id else None
    m = re.fullmatch(r"(open|launch|start|run|go to|put on|watch|show me|show|play)(?: up)? (.+?)(?: app)?", t)
    if m:
        app_id = resolve_name(m.group(2), ctx.apps)
        if app_id:
            return Match("tools", [ToolCall("launch_app", {"app": app_id, "content": None})],
                         f"Open {ctx.app_names.get(app_id, m.group(2))}")
        # "start/run/play the tv" could mean power: only these verbs mean the tuner
        if m.group(1) in ("open", "go to", "put on", "watch", "show me", "show") and _is_tuner(m.group(2)):
            return _tuner_match()
        return None
    app_id = ctx.apps.get(t) or ctx.apps.get(t.removesuffix(" app"))
    if app_id:
        return Match("tools", [ToolCall("launch_app", {"app": app_id, "content": None})],
                     f"Open {ctx.app_names.get(app_id, t)}")
    if t not in ("tv", "the tv") and _is_tuner(t):     # "live tv", "antenna"
        return _tuner_match()
    return None
