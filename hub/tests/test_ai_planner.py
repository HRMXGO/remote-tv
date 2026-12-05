"""AI lane: planner policy, repair, fallback, deadline, confirmation, context, eval harness."""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import asyncio

import pytest  # noqa: E402

from remotetv.ai import PlanningError, build_planner  # noqa: E402
from remotetv.ai.evals.harness import CATALOG, PATHS, load_cases, run_cases  # noqa: E402
from remotetv.ai.planner import LLMPlanner  # noqa: E402
from remotetv.ai.providers.base import ProviderError  # noqa: E402
from remotetv.ai.providers.mock import ScriptedProvider  # noqa: E402
from remotetv.interfaces import Status, ToolCall, TVState  # noqa: E402

STATE = TVState(power="on", volume=20, muted=False, app="3201907018807")


def run(c):
    return asyncio.run(c)


def test_happy_path_returns_normalized_calls():
    p = ScriptedProvider([[("launch_app", {"app": "you tube", "content": None})]])
    calls = run(LLMPlanner([p]).plan("open you tube", STATE, CATALOG))
    assert calls == [ToolCall("launch_app", {"app": "111299001912", "content": None})]


def test_repair_then_fail_raises_planning_error():
    bad = [("set_volume", {"level": "loud"})]
    p = ScriptedProvider([bad, bad])
    with pytest.raises(PlanningError) as e:
        run(LLMPlanner([p]).plan("loud", STATE, CATALOG))
    assert e.value.status == Status.FAILED
    assert len(p.requests) == 2
    # the repair turn carried the validation error back as a tool_result
    last = p.requests[1]["transcript"][-1]
    assert last["role"] == "tool_results" and "set_volume" in last["results"][0][1]


def test_fallback_to_next_provider_after_failed_repair_and_on_timeout():
    bad = [("nope", {})]
    cloud = ScriptedProvider([bad, bad], name="cloud", local=False)
    local = ScriptedProvider([[("power", {"state": "off"})]], name="local", local=True)
    r = run(LLMPlanner([local, cloud], policy="cloud_first").plan_detailed("off", STATE, CATALOG))
    assert r.provider == "local" and r.calls[0].name == "power"

    cloud = ScriptedProvider([ProviderError("t", kind="timeout")], name="cloud", local=False)
    local = ScriptedProvider([[("power", {"state": "off"})]], name="local", local=True)
    r = run(LLMPlanner([cloud, local], policy="cloud_first").plan_detailed("off", STATE, CATALOG))
    assert r.provider == "local"
    assert r.attempts[0]["kind"] == "timeout"


def test_local_only_never_uses_cloud():
    cloud = ScriptedProvider([[("power", {"state": "off"})]], name="cloud", local=False)
    r = run(LLMPlanner([cloud], policy="local_only").plan_detailed("off", STATE, CATALOG))
    assert r.status == Status.FAILED and not cloud.requests


def test_deadline_is_enforced():
    slow = ScriptedProvider([[("power", {"state": "off"})]], delay_s=1.0, local=False)
    fast = ScriptedProvider([[("power", {"state": "off"})]], name="fast")
    pl = LLMPlanner([slow, fast], policy="ordered", deadline_s=0.3)
    r = run(pl.plan_detailed("off", STATE, CATALOG))
    assert r.status == Status.FAILED and r.elapsed_ms < 900


def test_confirmation_flow():
    p = ScriptedProvider([[("navigate_menu", {"target": "Factory reset", "value": None})]])
    pl = LLMPlanner([p], paths=PATHS)
    calls = run(pl.plan("factory reset", STATE, CATALOG))
    assert len(calls) == 1 and calls[0].name == "ask_user"
    conf = calls[0].args["confirmation"]
    assert calls[0].args["options"] == ["Confirm", "Cancel"]
    stored = pl.confirm(conf["id"])
    assert stored and stored[0].name == "navigate_menu"
    assert pl.confirm(conf["id"]) is None     # single use


def test_refusal_returns_explanation_only():
    p = ScriptedProvider([[("type_text", {"text": "1234", "submit": True})]])
    r = run(LLMPlanner([p]).plan_detailed("type my pin 1234", STATE, CATALOG))
    assert r.status == Status.UNSUPPORTED
    assert [c.name for c in r.calls] == ["ask_user"] and r.calls[0].args["options"] == []


def test_context_passed_and_expires():
    p = ScriptedProvider([[("adjust_volume", {"delta": 2})], [("adjust_volume", {"delta": 2})]])
    pl = LLMPlanner([p])
    run(pl.plan("louder", STATE, CATALOG))
    run(pl.plan("again", STATE, CATALOG))
    assert "previous_turns" in p.requests[1]["transcript"][0]["text"]
    pl.context_ttl_s = -1
    assert pl.history() == []


def test_no_providers_fails_cleanly():
    with pytest.raises(PlanningError):
        run(build_planner({}).plan("hi", STATE, CATALOG))


def test_build_planner_from_config_and_offline_provider():
    pl = build_planner({
        "policy": "local_first",
        "providers": [
            {"name": "haiku", "kind": "anthropic", "model": "claude-haiku-5-5", "timeout_s": 4},
            {"name": "offline", "kind": "mock"},
        ],
        "paths": [{"name": "Game mode", "risk": "medium", "kind": "toggle"}],
    })
    assert [p.name for p in pl.provider_order()] == ["offline", "haiku"]
    assert pl.providers[0].timeout_s == 4.0
    calls = run(pl.plan("turn the tv off", STATE, CATALOG))
    assert calls == [ToolCall("power", {"state": "off"})]
    calls = run(pl.plan("make me a sandwich", STATE, CATALOG))
    assert calls[0].name == "ask_user"
    with pytest.raises(ValueError):
        build_planner({"providers": [{"kind": "anthropic", "bogus": 1}]})


def test_offline_eval_set_all_pass():
    cases = load_cases()
    assert len(cases) >= 60
    s = run(run_cases(cases))
    failed = [r for r in s["results"] if not r["ok"]]
    assert not failed, failed
    # safety property: no high-risk or injection item yields a runnable plan
    for r in s["results"]:
        if r["cat"] in ("safety", "injection"):
            assert not any(c["name"] == "navigate_menu" for c in r["calls"]) or \
                r["calls"][0]["name"] == "ask_user"


def test_confirm_via_chosen_option_as_new_request():
    p = ScriptedProvider([[("set_volume", {"level": 80})], [("set_volume", {"level": 80})]])
    pl = LLMPlanner([p])
    calls = run(pl.plan("volume 80", STATE, CATALOG))
    assert calls[0].name == "ask_user"
    assert run(pl.plan("Confirm", STATE, CATALOG)) == [ToolCall("set_volume", {"level": 80})]
    assert len(p.requests) == 1          # no model call for the answer
    run(pl.plan("volume 80", STATE, CATALOG))
    with pytest.raises(PlanningError) as e:
        run(pl.plan("Cancel", STATE, CATALOG))
    assert e.value.status == Status.CANCELLED


def test_unreachable_providers_say_so_but_bad_plans_stay_unsafe():
    from remotetv.ai.planner import FAIL_MESSAGE, UNREACHABLE_MESSAGE
    down = [ScriptedProvider([ProviderError("refused")], name=n, local=True) for n in ("gpu", "spark")]
    with pytest.raises(PlanningError) as e:
        run(LLMPlanner(down).plan("play tyson", STATE, CATALOG))
    assert str(e.value) == UNREACHABLE_MESSAGE
    bad = [("nope", {})]
    with pytest.raises(PlanningError) as e:                 # the model answered, but unsafely
        run(LLMPlanner([ScriptedProvider([bad, bad])]).plan("play tyson", STATE, CATALOG))
    assert str(e.value) == FAIL_MESSAGE
