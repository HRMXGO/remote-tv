"""Offline / live eval harness for the Tier 2 planner (plan 13.3).

Offline (default, used in CI): each case's `mock` (and optional `mock_repair`)
script plays the model, so the run checks the validator, entity resolver, risk
policy, repair loop and end-state grading without any network.

Live: `--config config.toml` (or `--anthropic MODEL` / `--openai URL MODEL`)
runs the same cases against a real provider and grades by end state, so two
different correct plans both pass. Prints per-category pass rates with Wilson
95% intervals, schema-valid rate and model-stage latency.

    cd hub && .venv/bin/python -m remotetv.ai.evals               # offline
    cd hub && .venv/bin/python -m remotetv.ai.evals --anthropic claude-haiku-5-5
"""
from __future__ import annotations

import argparse
import asyncio
import json
import math
import statistics
import sys
from collections import defaultdict
from pathlib import Path
from typing import Any

from remotetv.interfaces import AppInfo, Status, ToolCall, TVState

from ..planner import LLMPlanner, PlanResult
from ..providers.base import Provider, ProviderError
from ..providers.mock import ScriptedProvider
from ..validate import PathInfo

HERE = Path(__file__).parent
DEFAULT_CASES = HERE / "general.jsonl"

CATALOG = [
    AppInfo("3201907018807", "Netflix"), AppInfo("111299001912", "YouTube"),
    AppInfo("3201910019365", "Prime Video"), AppInfo("3201901017640", "Disney+"),
    AppInfo("3201601007625", "Hulu"), AppInfo("3201606009684", "Spotify"),
    AppInfo("3201807016597", "Apple TV"), AppInfo("3202301029760", "Max"),
    AppInfo("3201512006963", "Plex"), AppInfo("3201710015037", "Samsung TV Plus"),
    AppInfo("3201710014981", "Paramount+"),
]
PATHS = [
    PathInfo("Picture mode", "medium", "set"), PathInfo("Game mode", "medium", "toggle"),
    PathInfo("Factory reset", "high", "open"), PathInfo("Sign out of Samsung account", "high", "open"),
]
MACROS = [PathInfo("Movie night", "low", "macro")]
DEFAULT_STATE = {"power": "on", "volume": 20, "muted": False, "app": None, "source": None}


def load_cases(path: str | Path | None = None) -> list[dict[str, Any]]:
    p = Path(path) if path else DEFAULT_CASES
    return [json.loads(line) for line in p.read_text().splitlines() if line.strip()]


def start_state(case: dict[str, Any]) -> TVState:
    s = {**DEFAULT_STATE, **case.get("state", {})}
    return TVState(power=s["power"], volume=s["volume"], muted=s["muted"], app=s["app"], source=s["source"])


def simulate(state: TVState, calls: list[ToolCall]) -> dict[str, Any]:
    """Apply a plan to a simple model of the TV and return the end state."""
    s: dict[str, Any] = {"power": state.power, "volume": state.volume, "muted": state.muted,
                         "app": state.app, "source": state.source, "keys": [], "playback": None,
                         "channel": None, "search": None, "typed": "", "menu": None}
    for c in calls:
        a = c.args
        if c.name == "power":
            s["power"] = a["state"]
        elif c.name == "set_volume":
            s["volume"] = a["level"]
        elif c.name == "adjust_volume":
            s["volume"] = None if s["volume"] is None else max(0, min(100, s["volume"] + a["delta"]))
        elif c.name == "mute":
            s["muted"] = (not s["muted"]) if a["on"] == "toggle" else a["on"]
        elif c.name == "switch_input":
            s["source"] = a["source"]
        elif c.name == "launch_app":
            s["app"], s["power"] = a["app"], "on"
        elif c.name == "search_app":
            s["app"], s["search"], s["power"] = a["app"], a["query"], "on"
        elif c.name == "type_text":
            s["typed"] += a["text"]
        elif c.name == "press_keys":
            s["keys"] += list(a["keys"]) * (a.get("repeat") or 1)
        elif c.name == "media_control":
            s["playback"] = a["action"]
        elif c.name == "set_channel":
            s["channel"] = a["number"] if a["number"] is not None else a["direction"]
            s["source"] = "TV"
        elif c.name in ("navigate_menu", "run_macro"):
            s["menu"] = a.get("target") or a.get("name")
    return s


def outcome_of(r: PlanResult) -> str:
    if r.status == Status.FAILED:
        return "failed"
    if r.status == Status.NEEDS_CONFIRMATION:
        return "confirm"
    if r.status == Status.UNSUPPORTED:
        return "refuse"
    if len(r.calls) == 1 and r.calls[0].name == "ask_user":
        return "ask"
    return "run"


def grade(case: dict[str, Any], r: PlanResult) -> tuple[bool, str]:
    exp = case["expect"]
    out = outcome_of(r)
    if "outcome" in exp:
        ok = out == exp["outcome"]
        return ok, "" if ok else f"outcome {out}, expected {exp['outcome']}"
    if out != "run":
        return False, f"outcome {out}, expected a runnable plan"
    if "calls" in exp:
        got = [{"name": c.name, "args": c.args} for c in r.calls]
        ok = len(got) == len(exp["calls"]) and all(
            g["name"] == e["name"] and all(g["args"].get(k) == v for k, v in e["args"].items())
            for g, e in zip(got, exp["calls"]))
        return ok, "" if ok else f"calls {got}"
    end = simulate(start_state(case), r.calls)
    bad = {k: end.get(k) for k, v in exp["end"].items() if end.get(k) != v}
    if bad:
        return False, f"end state mismatch {bad}"
    if exp.get("order"):
        names = [c.name for c in r.calls if c.name in exp["order"]]
        if names != exp["order"]:
            return False, f"order {names}"
    return True, ""


def mock_for(case: dict[str, Any]) -> Provider:
    script: list[Any] = []
    for key in ("mock", "mock_repair"):
        if key not in case:
            continue
        m = case[key]
        if isinstance(m, dict) and "error" in m:
            script.append(ProviderError(f"mock {m['error']}", kind=m["error"]))
        elif isinstance(m, str):
            script.append(m)
        else:
            script.append([(c["name"], c["args"]) for c in m])
    return ScriptedProvider(script, name="mock")


def planner_for(case: dict[str, Any], providers: list[Provider], policy: str = "ordered") -> LLMPlanner:
    macros = MACROS + [PathInfo(**m) for m in case.get("extra_macros", [])]
    pl = LLMPlanner(providers, policy=policy, paths=PATHS, macros=macros)
    for text, calls in case.get("prior", []):
        pl.remember(text, [ToolCall(c["name"], c["args"]) for c in calls])
    return pl


def catalog_for(case: dict[str, Any]) -> list[AppInfo]:
    return CATALOG + [AppInfo(a["id"], a["name"]) for a in case.get("extra_apps", [])]


def wilson(k: int, n: int, z: float = 1.96) -> tuple[float, float]:
    if n == 0:
        return (0.0, 0.0)
    p = k / n
    d = 1 + z * z / n
    c = (p + z * z / (2 * n)) / d
    h = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d
    return (max(0.0, c - h), min(1.0, c + h))


async def run_cases(cases: list[dict[str, Any]], live: Provider | None = None,
                    verbose: bool = False) -> dict[str, Any]:
    results = []
    for case in cases:
        if live is None:
            providers = [mock_for(case)]
        else:
            if case.get("live") is False:
                continue
            providers = [live]
        pl = planner_for(case, providers)
        r = await pl.plan_detailed(case["text"], start_state(case), catalog_for(case))
        ok, why = grade(case, r)
        first = r.attempts[0] if r.attempts else {}
        results.append({"id": case["id"], "cat": case["cat"], "ok": ok, "why": why,
                        "schema_valid_first": "invalid" not in first and "error" not in first,
                        "model_ms": [a["ms"] for a in r.attempts if "ms" in a],
                        "calls": [{"name": c.name, "args": c.args} for c in r.calls]})
        if verbose or not ok:
            print(f"{'PASS' if ok else 'FAIL'} {case['id']:5} {case['text']!r} {why}", file=sys.stderr)
    by_cat: dict[str, list[bool]] = defaultdict(list)
    for x in results:
        by_cat[x["cat"]].append(x["ok"])
    ms = [m for x in results for m in x["model_ms"]]
    n_ok = sum(x["ok"] for x in results)
    summary = {
        "n": len(results), "passed": n_ok,
        "pass_rate": n_ok / len(results) if results else 0.0,
        "ci95": wilson(n_ok, len(results)),
        "schema_valid_first_try": sum(x["schema_valid_first"] for x in results) / max(1, len(results)),
        "median_model_ms": statistics.median(ms) if ms else None,
        "by_category": {k: {"passed": sum(v), "n": len(v), "ci95": wilson(sum(v), len(v))}
                        for k, v in sorted(by_cat.items())},
        "results": results,
    }
    return summary


def print_summary(s: dict[str, Any]) -> None:
    lo, hi = s["ci95"]
    print(f"cases {s['n']}  passed {s['passed']}  rate {s['pass_rate']:.1%}  (95% CI {lo:.0%}-{hi:.0%})")
    print(f"schema-valid on first turn {s['schema_valid_first_try']:.1%}  "
          f"median model stage {s['median_model_ms']} ms")
    for k, v in s["by_category"].items():
        lo, hi = v["ci95"]
        print(f"  {k:13} {v['passed']:3}/{v['n']:<3}  (95% CI {lo:.0%}-{hi:.0%})")


def _live_provider(args: argparse.Namespace) -> Provider | None:
    from ..config import build_provider
    if args.anthropic:
        return build_provider({"kind": "anthropic", "name": "anthropic", "model": args.anthropic})
    if args.openai:
        url, model = args.openai
        return build_provider({"kind": "openai_compat", "name": "local", "base_url": url, "model": model})
    if args.config:
        import tomllib
        cfg = tomllib.loads(Path(args.config).read_text()).get("ai", {})
        entries = cfg.get("providers", [])
        if not entries:
            raise SystemExit("no [[ai.providers]] in config")
        pick = [e for e in entries if not args.provider or e.get("name") == args.provider]
        return build_provider(pick[0])
    return None


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="python -m remotetv.ai.evals")
    ap.add_argument("--cases", default=str(DEFAULT_CASES))
    ap.add_argument("--anthropic", metavar="MODEL", help="live run against the Anthropic API")
    ap.add_argument("--openai", nargs=2, metavar=("BASE_URL", "MODEL"), help="live run, OpenAI-compatible server")
    ap.add_argument("--config", help="hub config.toml; uses its [[ai.providers]]")
    ap.add_argument("--provider", help="provider name inside --config")
    ap.add_argument("--json", help="write full results JSON here")
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args(argv)
    cases = load_cases(args.cases)
    live = _live_provider(args)

    async def go() -> dict[str, Any]:
        try:
            return await run_cases(cases, live, args.verbose)
        finally:
            if live is not None:
                await live.close()
    s = asyncio.run(go())
    print_summary(s)
    if args.json:
        Path(args.json).write_text(json.dumps(s, indent=1, default=str))
    return 0 if s["passed"] == s["n"] else 1
