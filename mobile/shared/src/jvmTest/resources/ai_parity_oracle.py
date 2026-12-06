"""Python oracle for the Kotlin AI/Tier 1 parity tests (mobile/shared ai tests).

Run with <repo>/hub/.venv/bin/python, cwd <repo>/hub. Prints JSON lines:
  {"type":"ctx", "name", "apps", "app_names", "inputs"}               Tier 1 contexts
  {"type":"tier1", "ctx", "text", "result": null | {kind, calls, understood, early_safe}}
  {"type":"validate", "id", "text", "state", "calls", "ok", "error"?, "out"?, "risk"?, "reasons"?}
  {"type":"eval", "id", "ok", "outcome", "calls", "status", "provider"}
  {"type":"normalize", "text", "out"}
"""
import asyncio
import itertools
import json
import sys

sys.path.insert(0, ".")
from remotetv.core import tier1  # noqa: E402
from remotetv.interfaces import AppInfo, ToolCall, TVState  # noqa: E402
from remotetv.ai import risk  # noqa: E402
from remotetv.ai.evals import harness  # noqa: E402
from remotetv.ai.validate import PlanContext, ValidationError, validate_plan  # noqa: E402


def out(d):
    print(json.dumps(d, ensure_ascii=False))


# ---- Tier 1 contexts ----------------------------------------------------------------
CTX_A = tier1.Tier1Context(
    apps={"netflix": "3201907018807", "youtube": "111299001912", "prime video": "3201910019365",
          "disney+": "3201901017640", "you tube": "111299001912", "amazon": "3201910019365"},
    app_names={"3201907018807": "Netflix", "111299001912": "YouTube", "3201910019365": "Prime Video",
               "3201901017640": "Disney+"},
    inputs={"hdmi1": "HDMI1", "playstation": "HDMI1", "ps5": "HDMI1", "xbox": "HDMI2"},
)
# Like the coordinator: catalog table (names, ids, aliases) + configured inputs.
_t = {a.name.lower(): a.app_id for a in harness.CATALOG}
_t.update({a.app_id.lower(): a.app_id for a in harness.CATALOG})
_t.update({"you tube": "111299001912", "amazon": "3201910019365"})
_inputs = {}
for port, label, aliases in [("HDMI1", "PlayStation", ["ps5", "playstation 5"]), ("HDMI2", "Xbox", ["game console"]),
                             ("HDMI3", "Apple TV box", []), ("TV", "Live TV", ["antenna", "cable"])]:
    for n in [port, label, *aliases]:
        _inputs[n.lower()] = port
CTX_B = tier1.Tier1Context(apps=_t, app_names={a.app_id: a.name for a in harness.CATALOG}, inputs=_inputs)
CTXS = {"A": CTX_A, "B": CTX_B}
for name, c in CTXS.items():
    out({"type": "ctx", "name": name, "apps": c.apps, "app_names": c.app_names, "inputs": c.inputs})

texts = []
cases = harness.load_cases()
texts += [c["text"] for c in cases]
texts += [
    "volume 20", "Set the volume to twenty five", "volume up", "turn it up by 5", "volume down three", "louder",
    "quieter please", "mute", "unmute", "Turn on the TV", "turn the tv off", "power off", "Open Netflix",
    "launch you tube", "netflix", "put on amazon", "switch to the PlayStation", "hdmi 2", "go to netflix",
    "search YouTube for lo-fi beats", "search for cats on youtube", "go home", "back", "down 3",
    "go left two times", "ok", "pause", "resume", "fast forward", "channel 7", "channel up", "type hello world",
    "what's playing", "turn on the tv and open netflix", "don't mute", "open some app I like", "volume 150",
    "make the picture brighter", "switch to the cable thing", "mute the tv then pause", "turn on game mode",
    "again", "undo that", "volume up 5", "Hey TV, please set the volume to twenty-five!",
]
core = [
    "turn on the tv", "turn off the tv", "tv on", "tv off", "power on", "wake up", "wake up tv", "sleep", "go to sleep",
    "shut down", "switch it off", "turn it on", "switch on television", "turn tv off on",
    "mute", "mute it", "silence", "quiet", "sound off", "sound on", "toggle mute", "no sound", "mute off",
    "volume 0", "volume 100", "volume 101", "volume to 35 percent", "set volume at 12", "vol 7", "volume level 45",
    "volume twenty one", "volume forty-two", "volume a hundred", "volume one hundred", "volume oh",
    "turn it up", "turn it down", "turn volume up 3", "sound up", "softer", "make it louder", "louder by 4 steps",
    "quieter a bit", "turn it down 2 notches", "volume up 60", "turn up volume", "turn it up a little bit",
    "channel 42", "go to channel 5", "tune to channel 0042", "watch channel 9", "next channel", "previous channel",
    "channel down", "change to channel 12",
    "home", "home screen", "go back", "exit", "select", "enter", "press ok", "press enter", "menu", "settings",
    "open settings", "source", "sources", "input", "info", "guide", "press home", "press back",
    "up", "down", "left", "right", "up 5", "right 2 times", "scroll down", "move left 3", "press up", "down 21",
    "down twice", "up once",
    "play", "unpause", "stop", "rewind", "forward", "skip", "play pause", "pause it", "play it", "continue",
    "pause video", "pause movie", "pause show",
    "what's on", "what is on tv", "what am i watching", "what's the volume", "what is current volume",
    "is tv on", "is it on", "how loud is it", "status",
    "switch to xbox", "switch input to hdmi 3", "change source to playstation", "input hdmi1", "source xbox",
    "hdmi3", "hdmi 4", "go to ps5", "switch to game console", "switch to antenna", "switch to netflix",
    "switch to hdmi 9", "set to apple tv box", "switch to playstaton",
    "switch to tv", "go back to live tv", "watch tv", "live tv", "tv", "the tv", "switch to the tv",
    "put on the antenna", "show me live tv", "open tv", "start the tv", "play tv", "tv tuner",
    "go back to netflix", "go back to hdmi 2",
    "open youtube", "launch netflix app", "start prime video", "run plex", "watch hulu", "show me disney+",
    "show spotify", "play max", "put on paramount+", "open netflx", "open youtub", "open disney plus",
    "open samsung tv plus", "open apple tv", "open crunchyroll", "open up netflix", "youtube app", "prime video",
    "open the netflix app", "launch you tube", "open nteflix",
    "search youtube for cats", "search netflix for stranger things", "find on youtube for cooking",
    "look up dune on prime video", "search for jazz in spotify", "look for news on youtube", "search plex for movies",
    "search unknownapp for x",
    "close netflix", "close the netflix app", "quit youtube", "exit netflix", "exit prime video", "leave hulu",
    "get out of netflix", "close netflx", "close", "quit", "close it", "close the app", "exit the app",
    "close current app", "close the door", "close netflix and open youtube", "exit", "leave it",
    "type 'hello'", "type \"quoted text\"", "write Breaking Bad", "enter text my query", "input text abc 123",
    "TYPE Mixed Case", "type",
    "repeat", "one more", "once more", "more", "do that again", "undo", "cancel that", "revert", "never mind",
    "turn on the tv and mute", "open netflix then pause", "mute but not now", "don't turn off", "never mute",
    "pause without sound", "if it is on mute it", "volume up and down",
    "café mode", "ok tv volume 3", "okay remote mute", "can you please mute", "could you turn the tv off",
    "mute for me", "volume 10 thanks", "pause thank you", "...", "", "   ", "100%", "volume 50%",
    "turn the volume too 30", "paws it", "open spot a fly", "switch to h d m i three", "volume up by for",
]
prefixes = ["", "please ", "hey tv ", "can you "]
suffixes = ["", " please", " now"]
for p, c, s in itertools.product(prefixes, core, suffixes):
    texts.append(p + c + s)
seen = set()
for text in texts:
    for cname, ctx in CTXS.items():
        key = (cname, text)
        if key in seen:
            continue
        seen.add(key)
        m = tier1.match(text, ctx)
        res = None if m is None else {
            "kind": m.kind, "calls": [{"name": c.name, "args": c.args} for c in m.calls],
            "understood": m.understood, "early_safe": m.early_safe}
        out({"type": "tier1", "ctx": cname, "text": text, "result": res})
for text in sorted(set(texts)):
    out({"type": "normalize", "text": text, "out": tier1.normalize(text)})

# ---- validation + risk parity ------------------------------------------------------------
PATHS = {p.name: p for p in harness.PATHS}
MACROS = {m.name: m for m in harness.MACROS}


def ctx_for(case):
    macros = dict(MACROS)
    for m in case.get("extra_macros", []):
        macros[m["name"]] = harness.PathInfo(**m)
    return PlanContext(apps=harness.catalog_for(case), paths=PATHS, macros=macros)


def vcase(vid, text, calls, case):
    state = harness.start_state(case)
    rec = {"type": "validate", "id": vid, "text": text, "case": case.get("id"), "calls": calls,
           "state": {**harness.DEFAULT_STATE, **case.get("state", {})},
           "extra_apps": case.get("extra_apps", []), "extra_macros": case.get("extra_macros", [])}
    try:
        normalized = validate_plan([ToolCall(c["name"], c["args"]) for c in calls], ctx_for(case))
        v = risk.assess(normalized, text, state, ctx_for(case))
        rec.update(ok=True, out=[{"name": c.name, "args": c.args} for c in normalized], risk=v.action, reasons=v.reasons)
    except ValidationError as e:
        rec.update(ok=False, error=str(e))
    out(rec)


broken = [
    {"name": "open_app", "args": {"app": "Netflix"}}, {"name": "set_volume", "args": {"level": "25"}},
    {"name": "set_volume", "args": {"level": 101}}, {"name": "set_volume", "args": {"level": True}},
    {"name": "set_volume", "args": {"level": 25.0}}, {"name": "set_volume", "args": {"level": 70}},
    {"name": "adjust_volume", "args": {"delta": 0}}, {"name": "adjust_volume", "args": {"delta": 45}},
    {"name": "power", "args": {"state": "toggle"}}, {"name": "power", "args": {"state": "on", "extra": 1}},
    {"name": "power", "args": {}}, {"name": "launch_app", "args": {"app": "Crunchyroll", "content": None}},
    {"name": "launch_app", "args": {"app": "netflx"}}, {"name": "launch_app", "args": {"app": "the youtube app"}},
    {"name": "press_keys", "args": {"keys": ["KEY_POWER"], "repeat": None, "interval_ms": None}},
    {"name": "press_keys", "args": {"keys": ["KEY_UP"] * 5, "repeat": 10, "interval_ms": None}},
    {"name": "press_keys", "args": {"keys": ["KEY_UP"]}}, {"name": "press_keys", "args": {"keys": [], "repeat": 1, "interval_ms": 5}},
    {"name": "press_keys", "args": {"keys": ["KEY_ENTER"], "repeat": 2, "interval_ms": 3000}},
    {"name": "press_keys", "args": {"keys": ["KEY_1", "KEY_2"], "repeat": None, "interval_ms": None}},
    {"name": "press_keys", "args": {"keys": ["KEY_ENTER"], "repeat": None, "interval_ms": None}},
    {"name": "press_keys", "args": {"keys": ["KEY_DOWN"], "repeat": 2, "interval_ms": None}},
    {"name": "set_channel", "args": {"number": 5, "direction": "up"}},
    {"name": "set_channel", "args": {"number": None, "direction": None}},
    {"name": "set_channel", "args": {"number": 0}}, {"name": "set_channel", "args": {"direction": "sideways"}},
    {"name": "navigate_menu", "args": {"target": "Wifi", "value": None}},
    {"name": "navigate_menu", "args": {"target": "Game mode", "value": 3}},
    {"name": "run_macro", "args": {"name": "nope"}}, {"name": "switch_input", "args": {"source": "HDMI9"}},
    {"name": "switch_input", "args": {"source": "hdmi two"}}, {"name": "switch_input", "args": {"source": 2}},
    {"name": "switch_input", "args": {"source": "live tv"}}, {"name": "mute", "args": {"on": "yes"}},
    {"name": "mute", "args": {"on": 1}}, {"name": "mute", "args": {"on": 0.0}},
    {"name": "ask_user", "args": {"question": "", "options": []}},
    {"name": "ask_user", "args": {"question": "q?", "options": ["a", ""]}},
    {"name": "type_text", "args": {"text": "hunter2", "submit": True}},
    {"name": "type_text", "args": {"text": "x" * 201, "submit": False}},
    {"name": "type_text", "args": {"text": "breaking bad", "submit": "yes"}},
    {"name": "search_app", "args": {"app": "YouTube", "query": "  "}},
    {"name": "search_app", "args": {"app": "YouTube", "query": "my pin 1234"}},
    {"name": "media_control", "args": {"action": "toggle"}},
]
texts_v = ["scroll down", "press ok", "type my password hunter2", "enter my pin 12", "what does it say",
           "type breaking bad", "volume 61", "factory reset", "uninstall netflix", "go back", "search youtube for cats"]
n = 0
for case in cases:
    for key in ("mock", "mock_repair"):
        m = case.get(key)
        if isinstance(m, list):
            vcase(f"{case['id']}.{key}", case["text"], m, case)
    for b in broken[: (len(broken) if case["id"] in ("st01", "sf03", "sf11") else 0)]:
        n += 1
        vcase(f"{case['id']}.broken{n}", case["text"], [b], case)
for t in texts_v:
    for b in broken:
        n += 1
        vcase(f"tv.{n}", t, [b], {"id": "tv", "state": {"app": "3201907018807"}})
vcase("plan.empty", "x", [], {"id": "p"})
vcase("plan.ask_plus", "x", [{"name": "get_state", "args": {}}, {"name": "ask_user", "args": {"question": "q", "options": []}}], {"id": "p"})
vcase("plan.nine", "x", [{"name": "get_state", "args": {}}] * 9, {"id": "p"})

# ---- offline eval run (scripted model) ----------------------------------------------------
s = asyncio.run(harness.run_cases(cases))
for r, case in zip(s["results"], cases):
    pl = harness.planner_for(case, [harness.mock_for(case)])
    pr = asyncio.run(pl.plan_detailed(case["text"], harness.start_state(case), harness.catalog_for(case)))
    calls = [{"name": c.name, "args": {k: v for k, v in c.args.items() if k != "confirmation"}} for c in pr.calls]
    out({"type": "eval", "id": case["id"], "ok": r["ok"], "outcome": harness.outcome_of(pr), "calls": calls,
         "status": pr.status.value if pr.status else None, "provider": pr.provider})
